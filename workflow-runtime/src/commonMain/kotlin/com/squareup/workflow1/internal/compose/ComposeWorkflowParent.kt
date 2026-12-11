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
  /** The session that workflows rendered by this parent report as [WorkflowSession.parent]. */
  val sessionForChildren: WorkflowSession?

  /**
   * Called synchronously, during composition, every time this parent renders [child], in render
   * order. The parent uses it to find the action queues of its children.
   */
  fun onChildRendered(child: ComposeRenderContext<*, *, *>)

  /**
   * Called on the runtime thread, between render passes, with the result of an action that [child]
   * applied and that its parent needs to see. If the result has an output, it has not yet been
   * passed to the handler the parent gave to `renderChild`.
   */
  fun onChildActionApplied(
    child: ComposeRenderContext<*, *, *>,
    result: ActionApplied<Any?>,
  ): ActionProcessingResult
}
