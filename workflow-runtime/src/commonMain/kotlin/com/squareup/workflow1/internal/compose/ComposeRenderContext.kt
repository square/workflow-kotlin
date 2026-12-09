@file:OptIn(WorkflowExperimentalApi::class)

package com.squareup.workflow1.internal.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composer
import androidx.compose.runtime.ExperimentalComposeRuntimeApi
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.RecomposeScope
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.Stable
import androidx.compose.runtime.currentCompositeKeyHashCode
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.toString
import com.squareup.workflow1.ActionApplied
import com.squareup.workflow1.ActionProcessingResult
import com.squareup.workflow1.ActionsExhausted
import com.squareup.workflow1.BaseRenderContext
import com.squareup.workflow1.RenderContext
import com.squareup.workflow1.RuntimeConfig
import com.squareup.workflow1.RuntimeConfigOptions.PARTIAL_TREE_RENDERING
import com.squareup.workflow1.Sink
import com.squareup.workflow1.Snapshot
import com.squareup.workflow1.StatefulWorkflow
import com.squareup.workflow1.Workflow
import com.squareup.workflow1.WorkflowAction
import com.squareup.workflow1.WorkflowExperimentalApi
import com.squareup.workflow1.WorkflowExperimentalRuntime
import com.squareup.workflow1.WorkflowIdentifier
import com.squareup.workflow1.WorkflowInterceptor.WorkflowSession
import com.squareup.workflow1.WorkflowTracer
import com.squareup.workflow1.identifier
import com.squareup.workflow1.intercept
import com.squareup.workflow1.internal.compose.ComposeGroupKeys.RENDER_CONTEXT_CHILD_GROUP
import com.squareup.workflow1.internal.compose.TraceLabels.InitialState
import com.squareup.workflow1.internal.compose.TraceLabels.OnPropsChanged
import com.squareup.workflow1.internal.compose.TraceLabels.SendAction
import com.squareup.workflow1.internal.createId
import com.squareup.workflow1.internal.getValue
import com.squareup.workflow1.internal.setValue
import com.squareup.workflow1.internal.threadLocalOf
import com.squareup.workflow1.trace
import com.squareup.workflow1.traceNoFinally
import com.squareup.workflow1.workflowSessionToString
import kotlin.coroutines.CoroutineContext
import kotlin.reflect.KType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.Channel.Factory.UNLIMITED
import kotlinx.coroutines.selects.SelectBuilder

/**
 * The implementation of the [BaseRenderContext] that the workflow's `render` method sees when
 * running under the compose runtime.
 *
 * This class also holds most of the state and does most of the lifecycle management for the
 * workflow session.
 */
@OptIn(ExperimentalComposeRuntimeApi::class, WorkflowExperimentalRuntime::class)
@Stable
internal class ComposeRenderContext<P, O, R>
private constructor(
  workflow: Workflow<P, O, R>,
  snapshot: Snapshot?,
  initialProps: P,
  private val workflowScope: CoroutineScope,
  private val parentRecomposeScope: RecomposeScope,
  private val config: WorkflowComposableRuntimeConfig,
  override val parent: WorkflowSession?,
  override val renderKey: String,
  private val saveableStateRegistry: SaveableStateRegistry?,
  private val saveableStateKey: String,
) :
  BaseRenderContext<P, Any?, O>,
  Sink<WorkflowAction<P, Any?, O>>,
  WorkflowSession,
  RecomposeScope,
  RememberObserver {

  constructor(
    saveableStateRegistry: SaveableStateRegistry?,
    saveableStateKey: String,
    workflow: Workflow<P, O, R>,
    initialProps: P,
    workflowScope: CoroutineScope,
    parentRecomposeScope: RecomposeScope,
    config: WorkflowComposableRuntimeConfig,
    parent: WorkflowSession?,
    renderKey: String,
  ) : this(
    snapshot =
      saveableStateRegistry?.let { restoreFromRegistry(saveableStateRegistry, saveableStateKey) },
    saveableStateRegistry = saveableStateRegistry,
    saveableStateKey = saveableStateKey,
    workflow = workflow,
    initialProps = initialProps,
    workflowScope = workflowScope,
    parentRecomposeScope = parentRecomposeScope,
    config = config,
    parent = parent,
    renderKey = renderKey,
  )

  private var recomposeScope: RecomposeScope? = null
  private var stateRegistryEntry: SaveableStateRegistry.Entry? = null

  /**
   * The most recent instance of the workflow passed by the parent. Only its identity is tied to the
   * session, so a parent can render a new instance at any time (see [updateWorkflow]).
   */
  private var workflow: Workflow<P, O, R> = workflow
  private var interceptedWorkflow: StatefulWorkflow<P, Any?, O, R>

  /** Caches the public `RenderContext` that wraps this `BaseRenderContext`. */
  private val renderContext: StatefulWorkflow.RenderContext<P, Any?, O>

  /** Helper for calling into Compose code from non-compose code. */
  private var trapdoor: Trapdoor? by threadLocalOf { null }

  /**
   * Effectively a `MutableState` that holds not only the actual workflow state, but also the last-
   * seen `props`. See the docs on [WorkflowSnapshotState] for more info about why we're using a
   * custom state object.
   */
  private val state: WorkflowSnapshotState

  /**
   * Actions sent to this workflow's [actionSink] are queued here and applied one at a time by the
   * runtime's action loop, via [registerTreeActionSelectors] and [applyNextAvailableTreeAction].
   * This mirrors the traditional runtime's `StatefulWorkflowNode`, so actions are processed with
   * the same ordering, and are never applied while a render pass is in progress.
   */
  private val eventActionsChannel = Channel<WorkflowAction<P, Any?, O>>(capacity = UNLIMITED)

  /**
   * The parent workflow's session, if the parent is in the same composition. Null for the root
   * workflow of a composition, which reports to [emitAppliedActionToParent] instead.
   */
  private val parentContext: ComposeRenderContext<*, *, *>? =
    parent as? ComposeRenderContext<*, *, *>

  /**
   * The handler the parent passed to `renderChild` for this workflow, used by the parent to map
   * this workflow's outputs to its own actions (see [applyChildActionResult]). Null for the root
   * workflow of a composition.
   *
   * The parent passes a new instance on every render pass, so this is a plain property that
   * [renderWorkflow] sets directly, instead of something the child has to be recomposed to see.
   * Only touched on the runtime thread.
   */
  var outputHandler: ((O) -> WorkflowAction<*, *, *>)? = null

  /**
   * For the root workflow of a composition only: receives the result of every action applied to
   * this workflow that must be reported outside the composition. Set by [renderWorkflow], and only
   * touched on the runtime thread.
   */
  var emitAppliedActionToParent: ((ActionApplied<O>) -> ActionProcessingResult)? = null

  /**
   * The child sessions this workflow rendered during its last render pass, in render order. Rebuilt
   * on every render pass by [renderSelf] and [addChild], and only ever touched on the runtime
   * thread.
   *
   * Compose has a dedicated mechanism for building a tree like this out of a composition: emitting
   * nodes with `ComposeNode` and maintaining the tree with a custom `Applier`. We don't use it
   * because our benchmarks showed it to be significantly slower and to allocate more when workflows
   * are first rendered and torn down, since the composer does extra bookkeeping for every inserted
   * group that contains a node. It also wouldn't buy us what it buys Compose UI: there, a change in
   * one composable can be applied to the tree without recomposing anything else, but a workflow
   * still has to return its rendering up the call stack, so its ancestors have to recompose anyway.
   * We would only be using the tree to route actions.
   */
  private val children = ArrayList<ComposeRenderContext<*, *, *>>()

  override val actionSink: Sink<WorkflowAction<P, Any?, O>>
    get() = this

  // region WorkflowSession implementation
  override val identifier: WorkflowIdentifier
    get() = workflow.identifier

  override val sessionId: Long = config.idCounter.createId()
  override val runtimeConfig: RuntimeConfig
    get() = config.runtimeConfig

  override val runtimeContext: CoroutineContext
    get() = workflowScope.coroutineContext

  override val workflowTracer: WorkflowTracer?
    get() = config.workflowTracer

  override fun toString(): String = workflowSessionToString()

  // endregion

  init {
    config.workflowInterceptor?.onSessionStarted(workflowScope = workflowScope, session = this)
    interceptedWorkflow = interceptWorkflow(workflow)
    // interceptedWorkflow is only passed for type inference, the context does not actually use or
    // retain the instance for anything, so this wrapper does not need to be recreated by
    // updateWorkflow().
    renderContext = RenderContext(this, interceptedWorkflow)

    val initialState =
      config.workflowTracer.trace(InitialState) {
        interceptedWorkflow.initialState(
          props = initialProps,
          snapshot = snapshot,
          workflowScope = workflowScope,
        )
      }
    state = WorkflowSnapshotState(props = initialProps, state = initialState)
  }

  /**
   * Switches to [newWorkflow] if the parent rendered a different instance than last time, without
   * resetting the session. Analogous to `StatefulWorkflowNode.maybeUpdateCachedWorkflowInstance` in
   * the traditional runtime.
   */
  fun updateWorkflow(newWorkflow: Workflow<P, O, R>) {
    if (newWorkflow !== workflow) {
      workflow = newWorkflow
      interceptedWorkflow = interceptWorkflow(newWorkflow)
    }
  }

  private fun interceptWorkflow(workflow: Workflow<P, O, R>): StatefulWorkflow<P, Any?, O, R> {
    @Suppress("UNCHECKED_CAST")
    val statefulWorkflow = workflow.asStatefulWorkflow() as StatefulWorkflow<P, Any?, O, R>
    return config.workflowInterceptor?.intercept(
      workflow = statefulWorkflow,
      workflowSession = this,
    ) ?: statefulWorkflow
  }

  override fun onRemembered() {
    if (saveableStateRegistry != null) {
      // Saving and restoring from the registry manually, instead of using rememberSaveable, saves
      // a lot on allocations and is faster too (see
      // https://github.com/square/workflow-kotlin/pull/1572).
      check(stateRegistryEntry == null)
      stateRegistryEntry =
        saveableStateRegistry.registerProvider(saveableStateKey) {
          interceptedWorkflow.snapshotState(state.peekState())
        }
    }
  }

  override fun onForgotten() {
    if (saveableStateRegistry != null) {
      stateRegistryEntry?.unregister()
      stateRegistryEntry = null
    }

    onDisposed()
  }

  override fun onAbandoned() {
    onDisposed()
  }

  @Suppress("UNCHECKED_CAST")
  fun renderSelf(props: Any?, didPropsChange: Boolean?, composer: Composer): R {
    trapdoor = Trapdoor(composer)
    // Children re-register themselves as they're rendered, so the list ends up in render order.
    children.clear()
    val currentState =
      state.updateAndGetState(props, didPropsChange = didPropsChange) { oldProps, oldState ->
        workflowTracer.traceNoFinally(OnPropsChanged) {
          interceptedWorkflow.onPropsChanged(
            old = oldProps as P,
            new = props as P,
            state = oldState,
          )
        }
      }
    return interceptedWorkflow
      .render(renderProps = props as P, renderState = currentState, context = renderContext)
      .also { trapdoor = null }
  }

  override fun send(value: WorkflowAction<P, Any?, O>) {
    // Can't send actions from render thread during render pass.
    check(trapdoor == null) {
      "Expected sink to not be sent to until after the render pass. " +
        "Received action: ${value.debuggingName}"
    }
    workflowTracer.trace(SendAction) { eventActionsChannel.trySend(value) }
  }

  /**
   * Registers select clauses for the next action from this workflow or any of its children.
   * Children are registered first, in render order, to match the traditional runtime's
   * `SubtreeManager`.
   *
   * Must only be called between render passes, on the runtime thread.
   */
  fun registerTreeActionSelectors(selector: SelectBuilder<ActionProcessingResult>) {
    for (i in children.indices) {
      children[i].registerTreeActionSelectors(selector)
    }
    with(selector) { eventActionsChannel.onReceive { action -> applyAction(action) } }
  }

  /**
   * Applies the first action that is immediately available from this workflow or any of its
   * children, without suspending. Returns [ActionsExhausted] if there are none.
   *
   * Must only be called between render passes, on the runtime thread.
   */
  fun applyNextAvailableTreeAction(skipDirtyNodes: Boolean): ActionProcessingResult {
    // TODO(CLF-718): Track per-session dirtiness so skipDirtyNodes can skip this subtree like the
    //  traditional runtime does.
    for (i in children.indices) {
      val result = children[i].applyNextAvailableTreeAction(skipDirtyNodes)
      if (result != ActionsExhausted) return result
    }
    return eventActionsChannel.tryReceive().getOrNull()?.let { action -> applyAction(action) }
      ?: ActionsExhausted
  }

  override fun runningSideEffect(key: String, sideEffect: suspend CoroutineScope.() -> Unit) {
    // We pass the key as the movable data key instead of just passing it to LaunchedEffect since
    // we want this group to be movable, not just restartable.
    requireTrapdoor("runningSideEffect").inMovableGroup(RENDER_CONTEXT_CHILD_GROUP, key) {
      // Can't use sideEffect as key since it is allocated anew every render pass, so it will always
      // be different.
      LaunchedEffect(Unit, block = sideEffect)
    }
  }

  override fun <ResultT> remember(
    key: String,
    resultType: KType,
    vararg inputs: Any?,
    calculation: () -> ResultT,
  ): ResultT =
    requireTrapdoor("remember").inMovableGroup(RENDER_CONTEXT_CHILD_GROUP, key) {
      // RememberStore (the traditional runtime's implementation of this call) keys the lifetime of
      // the memoization off the result type and inputs in addition to the explicit key. The data
      // key is only used to keep the memoized state consistent as the order and number of calls to
      // this context change. The resultType and inputs only need to reset the state for this
      // particular remember call, so they don't need to be part of the data key. We use a separate
      // key call since it's simpler than correctly folding multiple objects into a single data key
      // (which requires calling Composer.joinKey).
      //
      // Don't collapse this into a single `remember(resultType, *inputs)`: mixing a regular
      // argument with a spread compiles to a SpreadBuilder, which allocates 4 objects per call.
      // This form allocates only 1 (the copy for `*inputs`), since the Compose compiler lowers key
      // calls without allocating. Benchmarks confirmed this form is faster and allocates less:
      // https://github.com/square/workflow-kotlin/pull/1585
      key(resultType, *inputs) { remember(*inputs, calculation = calculation) }
    }

  override fun <ChildPropsT, ChildOutputT, ChildRenderingT> renderChild(
    child: Workflow<ChildPropsT, ChildOutputT, ChildRenderingT>,
    props: ChildPropsT,
    key: String,
    handler: (ChildOutputT) -> WorkflowAction<P, Any?, O>,
  ): ChildRenderingT =
    requireTrapdoor("renderChild")
      // child.identifier is usually cached by Workflow so calling it on recomposition is cheap.
      .inMovableGroup(RENDER_CONTEXT_CHILD_GROUP, child.identifier, key) {
        renderWorkflow(
          workflow = child,
          props = props,
          outputHandler = handler,
          emitAppliedActionToParent = null,
          config = config,
          parentSession = this,
          renderKey = key,
          recomposeScope = this,
        )
      }

  /**
   * Adds this session to its parent's list of children. Must be called every time this workflow is
   * rendered by its parent, since the parent clears its list at the start of every render pass.
   */
  fun registerWithParent() {
    parentContext?.children?.add(this)
  }

  /**
   * Called by a child, on the runtime thread between render passes, with the result of an action
   * the child applied. Maps the child's output, if any, to an action for this workflow using the
   * handler this workflow passed to `renderChild`, and applies it.
   */
  @Suppress("UNCHECKED_CAST")
  private fun <ChildOutputT> applyChildActionResult(
    child: ComposeRenderContext<*, ChildOutputT, *>,
    childResult: ActionApplied<ChildOutputT>,
  ): ActionProcessingResult {
    val action =
      childResult.output?.let { output ->
        val handler = checkNotNull(child.outputHandler) { "Expected child to have output handler" }
        handler(output.value) as WorkflowAction<P, Any?, O>
      } ?: WorkflowAction.noAction()
    return applyAction(action, childResult)
  }

  /**
   * Updates the innermost recompose scope for this context. This must be called with the recompose
   * scope from inside the workflow's restartable group or [invalidate] won't actually trigger a
   * re-render.
   */
  fun updateRecomposeScope(recomposeScope: RecomposeScope) {
    this.recomposeScope = recomposeScope
  }

  override fun invalidate() {
    // When state changes, invalidate recompose scopes all the way up the tree in one shot because
    // trampolining compose scopes requires an extra frame per scope.
    parentRecomposeScope.invalidate()
    recomposeScope!!.invalidate()
  }

  private fun requireTrapdoor(operationName: String): Trapdoor =
    trapdoor ?: error("Cannot perform $operationName on RenderContext outside of render pass.")

  private fun onDisposed() {
    config.workflowInterceptor?.onSessionCancelled<P, Any?, O>(
      cause = null,
      // TODO(CLF-653): Close eventActionsChannel and report any queued actions here.
      droppedActions = emptyList(),
      session = this,
    )
  }

  /**
   * Applies [action] to this workflow's state and, if it produced an output, passes the result to
   * the parent via [emitAppliedActionToParent]. Mirrors the traditional runtime's
   * `StatefulWorkflowNode.applyAction`.
   *
   * @param childResult The result of the child action that produced the output [action] was created
   *   from, if any. Its `stateChanged` is aggregated into the returned result.
   */
  @Suppress("UNCHECKED_CAST")
  private fun applyAction(
    action: WorkflowAction<P, Any?, O>,
    childResult: ActionApplied<*>? = null,
  ): ActionProcessingResult {
    val actionApplied =
      state.applyAction(action as WorkflowAction<Any?, Any?, Any?>, onNewState = this::invalidate)
    // Changing state is sticky, we pass it up if it ever changed.
    val aggregateActionApplied =
      if (childResult?.stateChanged == true && !actionApplied.stateChanged) {
        actionApplied.copy(stateChanged = true)
      } else {
        actionApplied
      }
    return if (actionApplied.output != null || PARTIAL_TREE_RENDERING in runtimeConfig) {
      // An output always has to be passed to the parent, so the parent can map it to an action of
      // its own.
      //
      // Without an output, there's normally nothing more to do: nothing needs to be emitted from
      // the root of the runtime, since the action has propagated as far as it needs to, causing
      // all the corresponding state changes along the way. When partial tree rendering is enabled
      // however, we always pass the result to the parent, so that the fact that this subtree
      // changed is carried along the whole path to the root: the root, and every workflow on the
      // path down to the ones that changed, must re-render.
      emitToParent(aggregateActionApplied as ActionApplied<O>)
    } else {
      aggregateActionApplied
    }
  }

  private fun emitToParent(actionApplied: ActionApplied<O>): ActionProcessingResult {
    val parentContext = parentContext
    return if (parentContext != null) {
      parentContext.applyChildActionResult(this, actionApplied)
    } else {
      emitAppliedActionToParent?.invoke(actionApplied) ?: actionApplied
    }
  }

  companion object {
    @Composable
    fun <P, O, R> rememberComposeRenderContext(
      workflow: Workflow<P, O, R>,
      initialProps: P,
      config: WorkflowComposableRuntimeConfig,
      parentSession: WorkflowSession?,
      renderKey: String,
      callerRecomposeScope: RecomposeScope,
    ): ComposeRenderContext<P, O, R> {
      val workflowScope = rememberCoroutineScope()
      val saveableStateRegistry = LocalSaveableStateRegistry.current
      val saveableStateKey = currentCompositeKeyHashCode
      return remember(saveableStateRegistry) {
        // 36 taken from compose sources.
        val stringKey = saveableStateKey.toString(radix = 36)
        ComposeRenderContext(
          initialProps = initialProps,
          workflow = workflow,
          parentRecomposeScope = callerRecomposeScope,
          workflowScope = workflowScope,
          config = config,
          parent = parentSession,
          renderKey = renderKey,
          saveableStateRegistry = saveableStateRegistry,
          saveableStateKey = stringKey,
        )
      }
    }
  }
}

private fun restoreFromRegistry(
  saveableStateRegistry: SaveableStateRegistry,
  key: String,
): Snapshot? {
  val restored = saveableStateRegistry.consumeRestored(key) as Snapshot?
  return restored
}
