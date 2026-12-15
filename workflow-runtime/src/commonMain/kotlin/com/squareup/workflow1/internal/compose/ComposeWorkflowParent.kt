package com.squareup.workflow1.internal.compose

import com.squareup.workflow1.ActionApplied
import com.squareup.workflow1.ActionProcessingResult
import com.squareup.workflow1.WorkflowInterceptor.WorkflowSession

/**
 * Whatever renders a workflow with [renderWorkflow]: either another workflow's session (see
 * [ComposeRenderContext]), or, for the root workflow of a composition, the runtime itself (see
 * [ComposeWorkflowNode]).
 *
 * This is everything a workflow session needs from its parent, so [renderWorkflow] can take it as a
 * single argument that never changes for the lifetime of the session.
 */
internal interface ComposeWorkflowParent {
  /**
   * The session exposed as [WorkflowSession.parent] to each workflow this parent renders. Null when
   * there is no enclosing workflow session.
   */
  val sessionForChildren: WorkflowSession?

  /**
   * Called synchronously, during composition, when this parent renders [child] or reuses its cached
   * rendering because the child's render was skipped. Calls arrive in render order. The parent uses
   * them to find the action queues of its children.
   */
  fun onChildRendered(child: ComposeRenderContext<*, *, *>)

  /**
   * Called from the runtime loop, between render passes, when an action applied by [child] emitted
   * an output or partial tree rendering is enabled. If [result] has an output, it has not yet been
   * passed to the handler the parent gave to `renderChild`.
   */
  fun onChildActionApplied(
    child: ComposeRenderContext<*, *, *>,
    result: ActionApplied<Any?>,
  ): ActionProcessingResult
}
