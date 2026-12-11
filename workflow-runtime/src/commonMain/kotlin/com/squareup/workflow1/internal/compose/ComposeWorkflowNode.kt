package com.squareup.workflow1.internal.compose

import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import app.cash.molecule.RecompositionMode
import app.cash.molecule.SnapshotNotifier
import app.cash.molecule.launchMolecule
import com.squareup.workflow1.ActionApplied
import com.squareup.workflow1.ActionProcessingResult
import com.squareup.workflow1.RuntimeConfig
import com.squareup.workflow1.TreeSnapshot
import com.squareup.workflow1.TreeSnapshot.Format.COMPOSE
import com.squareup.workflow1.Workflow
import com.squareup.workflow1.WorkflowInterceptor
import com.squareup.workflow1.WorkflowInterceptor.WorkflowSession
import com.squareup.workflow1.WorkflowTracer
import com.squareup.workflow1.internal.IdCounter
import com.squareup.workflow1.internal.WorkStealingDispatcher
import com.squareup.workflow1.internal.WorkflowNode
import com.squareup.workflow1.internal.WorkflowNodeId
import com.squareup.workflow1.internal.getValue
import com.squareup.workflow1.internal.setValue
import com.squareup.workflow1.internal.threadLocalOf
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.SelectBuilder

internal class ComposeWorkflowNode<P, O, R>(
  id: WorkflowNodeId,
  workflow: Workflow<P, O, R>,
  initialProps: P,
  snapshot: TreeSnapshot?,
  baseContext: CoroutineContext,
  // Providing default value so we don't need to specify in test.
  runtimeConfig: RuntimeConfig,
  workflowTracer: WorkflowTracer?,
  emitAppliedActionToParent: (ActionApplied<O>) -> ActionProcessingResult = { it },
  private val parent: WorkflowSession?,
  interceptor: WorkflowInterceptor,
  idCounter: IdCounter?,
) :
  WorkflowNode<P, O, R>(
    id = id,
    baseContext = baseContext,
    interceptor = interceptor,
    emitAppliedActionToParent = emitAppliedActionToParent,
  ),
  ComposeWorkflowParent {
  private val dispatcher =
    WorkStealingDispatcher(
      scope.coroutineContext[ContinuationInterceptor] ?: Dispatchers.Unconfined
    )
  private var workflow: Workflow<P, O, R> by mutableStateOf(workflow)

  // Can't use null as the "no rendering yet" sentinel since null is a valid value for R.
  private var rendering: Any? = NoRendering
  private val recomposeRequests = Channel<Unit>(capacity = 1)
  private val clock = BroadcastFrameClock(onNewAwaiters = ::onRecompositionRequested)
  private var props by mutableStateOf(initialProps)
  private val saveableStateRegistry = createSaveableStateRegistryForTreeSnapshot(snapshot)
  private var inRenderPass by threadLocalOf { false }

  /**
   * The root workflow's session. Set during the first render pass, which the runtime always
   * performs before asking for action selectors.
   */
  private lateinit var rootContext: ComposeRenderContext<P, O, R>

  override val session: WorkflowSession
    get() = rootContext

  // region ComposeWorkflowParent implementation
  // This node is the parent of the root workflow's session: it connects that session to the rest
  // of the runtime.

  override val sessionForChildren: WorkflowSession?
    get() = parent

  override fun onChildRendered(child: ComposeRenderContext<*, *, *>) {
    @Suppress("UNCHECKED_CAST")
    rootContext = child as ComposeRenderContext<P, O, R>
  }

  @Suppress("UNCHECKED_CAST")
  override fun onChildActionApplied(
    child: ComposeRenderContext<*, *, *>,
    result: ActionApplied<Any?>,
  ): ActionProcessingResult = emitAppliedActionToParent(result as ActionApplied<O>)

  // endregion

  init {
    val composableRuntimeConfig =
      WorkflowComposableRuntimeConfig(
        runtimeConfig = runtimeConfig,
        workflowTracer = workflowTracer,
        workflowInterceptor = interceptor,
        idCounter = idCounter,
      )

    scope.launchMolecule(
      mode = RecompositionMode.ContextClock,
      context = clock + dispatcher,
      snapshotNotifier = SnapshotNotifier.WhileActive,
      emitter = { rendering = it },
    ) {
      withCompositionLocals(LocalSaveableStateRegistry provides saveableStateRegistry) {
        renderWorkflow(
          workflow = this.workflow,
          props = props,
          outputHandler = null,
          renderKey = "",
          parent = this@ComposeWorkflowNode,
          config = composableRuntimeConfig,
        )
      }
    }
  }

  override fun render(workflow: Workflow<P, O, R>, input: P): R {
    // Prevent any recompose requests from hitting the channel since we're about to handle them.
    inRenderPass = true
    try {
      this.workflow = workflow
      this.props = input

      // Since we just changed some states, apply them to the global snapshot to ensure the
      // composition sees them.
      Snapshot.sendApplyNotifications()

      // Pump the dispatcher to force the recomposition loop to continue and request a frame.
      dispatcher.advanceUntilIdle()

      // Consume the requested frame so it doesn't get fired again from the side effect.
      recomposeRequests.tryReceive()

      // Send the frame to perform recomposition and effects.
      // Hard-code unchanging frame time since there's no actual frame time code shouldn't rely on
      // this value.
      clock.sendFrame(0L)
      check(rendering !== NoRendering) { "Expected a rendering after recomposing." }
      @Suppress("UNCHECKED_CAST")
      return rendering as R
    } finally {
      inRenderPass = false
    }
  }

  override fun snapshot(): TreeSnapshot {
    val savedValues = saveableStateRegistry.performSave()
    val snapshot = savedValuesToSnapshot(savedValues)
    return TreeSnapshot(snapshot, ::emptyMap, format = COMPOSE)
  }

  override fun registerTreeActionSelectors(selector: SelectBuilder<ActionProcessingResult>) {
    // Every workflow session in the composition queues its own actions, and applies them on this
    // thread when selected, exactly like the traditional runtime.
    rootContext.registerTreeActionSelectors(selector)

    with(selector) {
      // Actions invalidate their recompose scopes directly, so this only fires for recompositions
      // requested some other way (e.g. snapshot state written by a side effect).
      recomposeRequests.onReceive {
        val actionApplied = ActionApplied<O>(output = null, stateChanged = true)
        emitAppliedActionToParent(actionApplied)
      }
    }
  }

  override fun applyNextAvailableTreeAction(skipDirtyNodes: Boolean): ActionProcessingResult =
    rootContext.applyNextAvailableTreeAction(skipDirtyNodes)

  private fun onRecompositionRequested() {
    // If the dispatcher pump in render() resumes the recomposer's loop, then it will request a
    // frame in the render pass but we don't need to send that to the channel since it's about to
    // be processed by render() directly.
    if (!inRenderPass) {
      recomposeRequests.trySend(Unit)
    }
  }
}

private object NoRendering
