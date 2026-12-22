package com.squareup.workflow1.internal.compose

import androidx.compose.runtime.currentRecomposeScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.cash.burst.Burst
import com.squareup.workflow1.ActionApplied
import com.squareup.workflow1.ActionProcessingResult
import com.squareup.workflow1.ActionsExhausted
import com.squareup.workflow1.RuntimeConfigOptions
import com.squareup.workflow1.RuntimeConfigOptions.Companion.RuntimeOptions
import com.squareup.workflow1.Sink
import com.squareup.workflow1.Snapshot
import com.squareup.workflow1.StatefulWorkflow
import com.squareup.workflow1.StatelessWorkflow
import com.squareup.workflow1.Workflow
import com.squareup.workflow1.WorkflowAction
import com.squareup.workflow1.WorkflowExperimentalRuntime
import com.squareup.workflow1.WorkflowInterceptor
import com.squareup.workflow1.WorkflowInterceptor.WorkflowSession
import com.squareup.workflow1.action
import com.squareup.workflow1.internal.IdCounter
import com.squareup.workflow1.renderChild
import com.squareup.workflow1.stateless
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest

@OptIn(WorkflowExperimentalRuntime::class)
enum class TestConfig(val runtimeOptions: RuntimeOptions) {
  COMPOSE_NON_SKIPPING(RuntimeOptions.COMPOSE_RUNTIME_NON_SKIPPING),
  COMPOSE_SKIPPING(RuntimeOptions.COMPOSE_RUNTIME_SKIPPING),
}

@Burst
@OptIn(WorkflowExperimentalRuntime::class)
internal class RenderWorkflowTest(val config: TestConfig = TestConfig.COMPOSE_SKIPPING) {

  private val skippingConfig =
    WorkflowComposableRuntimeConfig(
      runtimeConfig = config.runtimeOptions.runtimeConfig,
      idCounter = IdCounter(),
    )

  /** The root [ComposeRenderContext] of the last composed [renderWorkflow] call. */
  private var root: ComposeRenderContext<*, *, *>? = null

  /** Stands in for the runtime as the parent of the root workflow. */
  private val parent =
    object : ComposeWorkflowParent {
      override val sessionForChildren: WorkflowSession?
        get() = null

      override fun onChildRendered(child: ComposeRenderContext<*, *, *>) {
        root = child
      }

      override fun onChildActionApplied(
        child: ComposeRenderContext<*, *, *>,
        result: ActionApplied<Any?>,
      ): ActionProcessingResult = result
    }

  /**
   * Applies every queued action in the tree, the way the runtime's action loop would between render
   * passes. Actions are queued by [Sink.send] and don't take effect until this is called.
   */
  private fun applyActions() {
    val root = checkNotNull(root) { "expected renderWorkflow to have been composed" }
    while (root.applyNextAvailableTreeAction(skipDirtyNodes = false) != ActionsExhausted) {}
  }

  @Test
  fun skips_render_when_props_unchanged() = runTest {
    var renderCount = 0
    val workflow =
      Workflow.stateless<Int, Nothing, Int> { props ->
        renderCount++
        props * 2
      }
    // Force the surrounding composable to recompose between calls without changing any of
    // renderWorkflow's parameters. This is what exercises the skipping path: the restart group
    // around renderWorkflow is reachable on recomposition, but its dirty bits show all params
    // are unchanged, so the inner producer should be skipped.
    val tick = mutableStateOf(0)
    val test =
      TestComposition(backgroundScope) {
        tick.value
        renderWorkflow(
          workflow = workflow,
          props = 5,
          outputHandler = null,
          config = skippingConfig,
          parent = parent,
          renderKey = "",
        )
      }
    try {
      var expectedRenderCount = 1
      assertEquals(10, test.recompose())
      assertEquals(expectedRenderCount, renderCount)

      tick.value = 1
      if (RuntimeConfigOptions.COMPOSE_RUNTIME_SKIPPING !in config.runtimeOptions.runtimeConfig) {
        expectedRenderCount++
      }
      assertEquals(10, test.recompose())
      assertEquals(expectedRenderCount, renderCount)

      tick.value = 2
      if (RuntimeConfigOptions.COMPOSE_RUNTIME_SKIPPING !in config.runtimeOptions.runtimeConfig) {
        expectedRenderCount++
      }
      assertEquals(10, test.recompose())
      assertEquals(expectedRenderCount, renderCount)
    } finally {
      test.close()
    }
  }

  @Test
  fun rerenders_when_props_change() = runTest {
    var renderCount = 0
    val workflow =
      Workflow.stateless<Int, Nothing, Int> { props ->
        renderCount++
        props * 2
      }
    val propsState = mutableStateOf(5)
    val test =
      TestComposition(backgroundScope) {
        renderWorkflow(
          workflow = workflow,
          props = propsState.value,
          outputHandler = null,
          config = skippingConfig,
          parent = parent,
          renderKey = "",
        )
      }
    try {
      assertEquals(10, test.recompose())
      assertEquals(1, renderCount)

      propsState.value = 7
      assertEquals(14, test.recompose())
      assertEquals(2, renderCount)

      propsState.value = 11
      assertEquals(22, test.recompose())
      assertEquals(3, renderCount)
    } finally {
      test.close()
    }
  }

  @Test
  fun does_not_rerender_when_output_handler_changes_if_skipping() = runTest {
    var renderCount = 0
    val workflow =
      Workflow.stateless<Int, Nothing, Int> { props ->
        renderCount++
        props * 2
      }
    val handlerState = mutableStateOf<((Nothing) -> WorkflowAction<*, *, *>)?>(null)
    val skipping =
      RuntimeConfigOptions.COMPOSE_RUNTIME_SKIPPING in config.runtimeOptions.runtimeConfig
    val test =
      TestComposition(backgroundScope) {
        renderWorkflow(
          workflow = workflow,
          props = 5,
          outputHandler = handlerState.value,
          config = skippingConfig,
          parent = parent,
          renderKey = "",
        )
      }
    try {
      assertEquals(10, test.recompose())
      assertEquals(1, renderCount)

      // The handler is stored on the session, so a new one doesn't require rendering the workflow
      // again.
      handlerState.value = { WorkflowAction.noAction<Any?, Any?, Any?>() }
      assertEquals(10, test.recompose())
      assertEquals(if (skipping) 1 else 2, renderCount)
    } finally {
      test.close()
    }
  }

  @Test
  fun child_output_uses_newest_handler_when_child_render_is_skipped() = runTest {
    var childRenderCount = 0
    var childSink: Sink<WorkflowAction<Unit, Unit, String>>? = null
    var parentSink: Sink<WorkflowAction<Int, Int, Nothing>>? = null
    val handledByRenderPass = mutableListOf<Int>()
    val childWorkflow =
      object : StatefulWorkflow<Unit, Unit, String, Unit>() {
        override fun initialState(props: Unit, snapshot: Snapshot?) = Unit

        override fun render(
          renderProps: Unit,
          renderState: Unit,
          context: RenderContext<Unit, Unit, String>,
        ) {
          childRenderCount++
          childSink = context.actionSink
        }

        override fun snapshotState(state: Unit): Snapshot? = null
      }
    val parentWorkflow =
      object : StatefulWorkflow<Int, Int, Nothing, Int>() {
        override fun initialState(props: Int, snapshot: Snapshot?): Int = 0

        override fun render(
          renderProps: Int,
          renderState: Int,
          context: RenderContext<Int, Int, Nothing>,
        ): Int {
          parentSink = context.actionSink
          // Captures renderState on purpose, to identify which render pass created the handler
          // that ran.
          context.renderChild(childWorkflow) {
            action("onChildOutput") { handledByRenderPass += renderState }
          }
          return renderState
        }

        override fun snapshotState(state: Int): Snapshot? = null
      }
    val test =
      TestComposition(backgroundScope) {
        renderWorkflow(
          workflow = parentWorkflow,
          props = 5,
          outputHandler = null,
          config = skippingConfig,
          parent = parent,
          renderKey = "",
        )
      }
    try {
      assertEquals(0, test.recompose())
      assertEquals(1, childRenderCount)

      // Render the parent again, which passes the child a new handler. The child's props didn't
      // change, so its render is skipped when skipping is enabled.
      checkNotNull(parentSink).send(action("increment") { state += 1 })
      applyActions()
      assertEquals(1, test.recompose())
      val skipping =
        RuntimeConfigOptions.COMPOSE_RUNTIME_SKIPPING in config.runtimeOptions.runtimeConfig
      assertEquals(if (skipping) 1 else 2, childRenderCount)

      checkNotNull(childSink).send(action("emit") { setOutput("output") })
      applyActions()
      assertEquals(listOf(1), handledByRenderPass)
    } finally {
      test.close()
    }
  }

  @Test
  fun reports_queued_actions_as_dropped_when_child_stops_being_rendered() = runTest {
    val dropped = mutableListOf<WorkflowAction<*, *, *>>()
    val interceptor =
      object : WorkflowInterceptor {
        override fun <P, S, O> onSessionCancelled(
          cause: CancellationException?,
          droppedActions: List<WorkflowAction<P, S, O>>,
          session: WorkflowSession,
        ) {
          dropped += droppedActions
        }
      }
    var childSink: Sink<WorkflowAction<Unit, Int, Nothing>>? = null
    val childWorkflow =
      object : StatefulWorkflow<Unit, Int, Nothing, Unit>() {
        override fun initialState(props: Unit, snapshot: Snapshot?): Int = 0

        override fun render(
          renderProps: Unit,
          renderState: Int,
          context: RenderContext<Unit, Int, Nothing>,
        ) {
          childSink = context.actionSink
        }

        override fun snapshotState(state: Int): Snapshot? = null
      }
    val parentWorkflow =
      Workflow.stateless<Boolean, Nothing, Unit> { renderChild ->
        if (renderChild) renderChild(childWorkflow)
      }
    val renderChild = mutableStateOf(true)
    val test =
      TestComposition(backgroundScope) {
        renderWorkflow(
          workflow = parentWorkflow,
          props = renderChild.value,
          outputHandler = null,
          config =
            WorkflowComposableRuntimeConfig(
              runtimeConfig = config.runtimeOptions.runtimeConfig,
              workflowInterceptor = interceptor,
              idCounter = IdCounter(),
            ),
          parent = parent,
          renderKey = "",
        )
      }
    try {
      test.recompose()

      // Queue an action, then stop rendering the child before the action is applied.
      val queuedAction = action<Unit, Int, Nothing>("increment") { state += 1 }
      checkNotNull(childSink).send(queuedAction)
      renderChild.value = false
      test.recompose()

      assertEquals(listOf<WorkflowAction<*, *, *>>(queuedAction), dropped)
    } finally {
      test.close()
    }
  }

  @Test
  fun rerenders_when_internal_state_changes() = runTest {
    var renderCount = 0
    var capturedSink: Sink<WorkflowAction<Int, Int, Nothing>>? = null
    val workflow =
      object : StatefulWorkflow<Int, Int, Nothing, Int>() {
        override fun initialState(props: Int, snapshot: Snapshot?): Int = 0

        override fun render(
          renderProps: Int,
          renderState: Int,
          context: RenderContext<Int, Int, Nothing>,
        ): Int {
          renderCount++
          capturedSink = context.actionSink
          return renderProps + renderState
        }

        override fun snapshotState(state: Int): Snapshot? = null
      }
    val test =
      TestComposition(backgroundScope) {
        renderWorkflow(
          workflow = workflow,
          props = 5,
          outputHandler = null,
          config = skippingConfig,
          parent = parent,
          renderKey = "",
        )
      }
    try {
      assertEquals(5, test.recompose())
      assertEquals(1, renderCount)
      val sink = checkNotNull(capturedSink) { "expected actionSink to be captured during render" }

      // Sending an action that updates state should invalidate renderWorkflow's restart group,
      // forcing a new render even though props are unchanged.
      println("OMG test: setting state")
      sink.send(action("setStateTo3") { state = 3 })
      applyActions()
      println("OMG test: triggering recompose")
      assertEquals(8, test.recompose())
      assertEquals(2, renderCount)

      sink.send(action("setStateTo10") { state = 10 })

      applyActions()
      assertEquals(15, test.recompose())
      assertEquals(3, renderCount)
    } finally {
      test.close()
    }
  }

  @Test
  fun rerenders_parent_when_internal_state_changes_rendering() = runTest {
    var renderCount = 0
    var capturedSink: Sink<WorkflowAction<Int, Int, Nothing>>? = null
    val childWorkflow =
      object : StatefulWorkflow<Int, Int, Nothing, Int>() {
        override fun initialState(props: Int, snapshot: Snapshot?): Int = 0

        override fun render(
          renderProps: Int,
          renderState: Int,
          context: RenderContext<Int, Int, Nothing>,
        ): Int {
          println("OMG test: recomposing child")
          capturedSink = context.actionSink
          return (renderProps + renderState).also { println("OMG test: new child rendering: $it") }
        }

        override fun snapshotState(state: Int): Snapshot? = null
      }
    val parentWorkflow =
      object : StatefulWorkflow<Int, Unit, Nothing, Int>() {
        override fun initialState(props: Int, snapshot: Snapshot?): Unit = Unit

        override fun render(
          renderProps: Int,
          renderState: Unit,
          context: RenderContext<Int, Unit, Nothing>,
        ): Int {
          println("OMG test: recomposing parent")
          renderCount++
          val childRendering = context.renderChild(childWorkflow, props = renderProps)
          return childRendering.also { println("OMG test: new parent rendering: $it") }
        }

        override fun snapshotState(state: Unit): Snapshot? = null
      }
    val test =
      TestComposition(backgroundScope) {
        withCompositionLocals(LocalRootRecomposeScope provides currentRecomposeScope) {
          println("OMG test: recomposing root (recomposeScope=$currentRecomposeScope)")
          renderWorkflow(
              workflow = parentWorkflow,
              props = 5,
              outputHandler = null,
              config = skippingConfig,
              parent = parent,
              renderKey = "",
            )
            .also { println("OMG test: new root rendering: $it") }
        }
      }
    try {
      assertEquals(5, test.recompose())
      assertEquals(1, renderCount)
      val sink = checkNotNull(capturedSink) { "expected actionSink to be captured during render" }

      // Sending an action that updates state should invalidate renderWorkflow's restart group,
      // forcing a new render even though props are unchanged.
      println("OMG test: setting state…")
      sink.send(action("setStateTo3") { state = 3 })
      applyActions()
      println("OMG test: triggering recompose")
      assertEquals(8, test.recompose())
      assertEquals(2, renderCount)

      println("OMG test: setting state again…")
      sink.send(action("setStateTo10") { state = 10 })
      applyActions()
      assertEquals(15, test.recompose())
      assertEquals(3, renderCount)
    } finally {
      test.close()
    }
  }

  @Test
  fun skips_siblings_when_child_internal_state_changes() = runTest {
    val isSkipping =
      RuntimeConfigOptions.COMPOSE_RUNTIME_SKIPPING in config.runtimeOptions.runtimeConfig

    var renderCount = 0
    var capturedSink: Sink<WorkflowAction<Int, Int, Nothing>>? = null
    val leaf0Workflow =
      object : StatelessWorkflow<Int, Nothing, Int>() {
        override fun render(renderProps: Int, context: RenderContext<Int, Nothing>): Int {
          println("OMG test: recomposing leaf0")
          renderCount++
          return renderProps.also { println("OMG test: new leaf0 rendering: $it") }
        }
      }
    val leaf1Workflow =
      object : StatefulWorkflow<Int, Int, Nothing, Int>() {
        override fun initialState(props: Int, snapshot: Snapshot?): Int = 0

        override fun render(
          renderProps: Int,
          renderState: Int,
          context: RenderContext<Int, Int, Nothing>,
        ): Int {
          println("OMG test: recomposing leaf1")
          renderCount++
          capturedSink = context.actionSink
          return (renderProps + renderState).also { println("OMG test: new leaf1 rendering: $it") }
        }

        override fun snapshotState(state: Int): Snapshot? = null
      }
    val childWorkflow =
      object : StatelessWorkflow<Int, Nothing, Int>() {
        override fun render(renderProps: Int, context: RenderContext<Int, Nothing>): Int {
          println("OMG test: recomposing child")
          renderCount++
          val leaf0Rendering =
            context.renderChild(leaf0Workflow, key = "leaf0", props = renderProps)
          val leaf1Rendering =
            context.renderChild(leaf1Workflow, key = "leaf1", props = renderProps)
          val leaf2Rendering =
            context.renderChild(leaf0Workflow, key = "leaf2", props = renderProps)
          return (leaf0Rendering + leaf1Rendering + leaf2Rendering).also {
            println("OMG test: new child rendering: $it")
          }
        }
      }
    val parentWorkflow =
      object : StatefulWorkflow<Int, Unit, Nothing, Int>() {
        override fun initialState(props: Int, snapshot: Snapshot?): Unit = Unit

        override fun render(
          renderProps: Int,
          renderState: Unit,
          context: RenderContext<Int, Unit, Nothing>,
        ): Int {
          println("OMG test: recomposing parent")
          renderCount++
          val child1Rendering =
            context.renderChild(childWorkflow, key = "child1", props = renderProps)
          val child2Rendering =
            context.renderChild(childWorkflow, key = "child2", props = renderProps)
          return (child1Rendering + child2Rendering).also {
            println("OMG test: new parent rendering: $it")
          }
        }

        override fun snapshotState(state: Unit): Snapshot? = null
      }
    val test =
      TestComposition(backgroundScope) {
        withCompositionLocals(LocalRootRecomposeScope provides currentRecomposeScope) {
          println("OMG test: recomposing root (recomposeScope=$currentRecomposeScope)")
          renderWorkflow(
              workflow = parentWorkflow,
              props = 5,
              outputHandler = null,
              config = skippingConfig,
              parent = parent,
              renderKey = "",
            )
            .also { println("OMG test: new root rendering: $it") }
        }
      }
    try {
      assertEquals(30, test.recompose())
      var expectedRenderCount = 9
      assertEquals(expectedRenderCount, renderCount)
      val sink = checkNotNull(capturedSink) { "expected actionSink to be captured during render" }

      // Sending an action that updates state should invalidate renderWorkflow's restart group,
      // forcing a new render even though props are unchanged.
      println("OMG test: setting state…")
      sink.send(action("setStateTo3") { state = 3 })
      applyActions()
      println("OMG test: triggering recompose")
      assertEquals(33, test.recompose())
      expectedRenderCount += if (isSkipping) 3 else 9
      assertEquals(expectedRenderCount, renderCount)

      println("OMG test: setting state again…")
      sink.send(action("setStateTo10") { state = 10 })
      applyActions()
      assertEquals(40, test.recompose())
      expectedRenderCount += if (isSkipping) 3 else 9
      assertEquals(expectedRenderCount, renderCount)
    } finally {
      test.close()
    }
  }

  @Test
  fun `props equals only called once when rerendered from state change`() = runTest {
    // Non-skipping code path isn't optimized for this.
    if (RuntimeConfigOptions.COMPOSE_RUNTIME_SKIPPING !in skippingConfig.runtimeConfig) {
      return@runTest
    }

    var propsEqualsCount = 0

    class Props {
      override fun equals(other: Any?): Boolean {
        propsEqualsCount++
        return other === this
      }
    }

    var capturedSink: Sink<WorkflowAction<Props, Int, Nothing>>? = null
    val workflow =
      object : StatefulWorkflow<Props, Int, Nothing, Int>() {
        override fun initialState(props: Props, snapshot: Snapshot?): Int = 0

        override fun render(
          renderProps: Props,
          renderState: Int,
          context: RenderContext<Props, Int, Nothing>,
        ): Int {
          capturedSink = context.actionSink
          return renderState
        }

        override fun snapshotState(state: Int): Snapshot? = null
      }
    val test =
      TestComposition(backgroundScope) {
        renderWorkflow(
          workflow = workflow,
          props = Props(),
          outputHandler = null,
          config = skippingConfig,
          parent = parent,
          renderKey = "",
        )
      }

    try {
      assertEquals(0, test.recompose())
      assertEquals(0, propsEqualsCount)

      capturedSink!!.send(action("setStateTo3") { state = 3 })

      applyActions()

      assertEquals(3, test.recompose())
      assertEquals(1, propsEqualsCount)
    } finally {
      test.close()
    }
  }

  @Test
  fun `props equals only called once when rerendered with props change`() = runTest {
    // Non-skipping code path isn't optimized for this.
    if (RuntimeConfigOptions.COMPOSE_RUNTIME_SKIPPING !in skippingConfig.runtimeConfig) {
      return@runTest
    }

    var propsEqualsCount = 0

    class Props {
      override fun equals(other: Any?): Boolean {
        propsEqualsCount++
        return other === this
      }
    }

    // Don't store props in a state since MutableState rights do their own equals check.
    var props = Props()
    var recomposeTrigger by mutableIntStateOf(0)
    val workflow =
      object : StatefulWorkflow<Props, Int, Nothing, Int>() {
        override fun initialState(props: Props, snapshot: Snapshot?): Int = 0

        override fun render(
          renderProps: Props,
          renderState: Int,
          context: RenderContext<Props, Int, Nothing>,
        ): Int {
          return renderState
        }

        override fun snapshotState(state: Int): Snapshot? = null
      }
    val test =
      TestComposition(backgroundScope) {
        recomposeTrigger
        renderWorkflow(
          workflow = workflow,
          props = props,
          outputHandler = null,
          config = skippingConfig,
          parent = parent,
          renderKey = "",
        )
      }

    try {
      assertEquals(0, test.recompose())
      assertEquals(0, propsEqualsCount)

      props = Props()
      recomposeTrigger++

      assertEquals(0, test.recompose())
      assertEquals(1, propsEqualsCount)
    } finally {
      test.close()
    }
  }

  @Test
  fun `props equals only called once when rerendered without props change`() = runTest {
    // Non-skipping code path isn't optimized for this.
    if (RuntimeConfigOptions.COMPOSE_RUNTIME_SKIPPING !in skippingConfig.runtimeConfig) {
      return@runTest
    }

    var propsEqualsCount = 0

    class Props {
      override fun equals(other: Any?): Boolean {
        propsEqualsCount++
        return other === this
      }
    }

    // Don't store props in a state since MutableState rights do their own equals check.
    val props = Props()
    var recomposeTrigger by mutableIntStateOf(0)
    val workflow =
      object : StatefulWorkflow<Props, Int, Nothing, Int>() {
        override fun initialState(props: Props, snapshot: Snapshot?): Int = 0

        override fun render(
          renderProps: Props,
          renderState: Int,
          context: RenderContext<Props, Int, Nothing>,
        ): Int {
          return renderState
        }

        override fun snapshotState(state: Int): Snapshot? = null
      }
    val test =
      TestComposition(backgroundScope) {
        recomposeTrigger
        renderWorkflow(
          workflow = workflow,
          props = props,
          outputHandler = null,
          config = skippingConfig,
          parent = parent,
          renderKey = "",
        )
      }

    try {
      assertEquals(0, test.recompose())
      assertEquals(0, propsEqualsCount)

      recomposeTrigger++

      assertEquals(0, test.recompose())
      assertEquals(1, propsEqualsCount)
    } finally {
      test.close()
    }
  }
}
