package io.github.djasdh.hermes_go.phone

import io.github.djasdh.hermes_go.phone.runtime.PlanOutcome
import io.github.djasdh.hermes_go.phone.runtime.PhonePlanResult

/** Reconcile a matching native step after its public receipt has passed disclosure checks. */
internal fun settleWrite(retry: OperatorWriteRetry, result: ToolOutput, action: String, background: Boolean,
                         reportPreflight: Boolean) {
    val plan = result.nativePlanResult
    val row = plan?.steps?.singleOrNull()?.takeIf { it.step == 1 && it.action == action && !it.skipped }
    if (row?.stoppedBeforeDispatch == true) retry.noWrite()
    if (reportPreflight && plan != null && row != null && retry.stoppedBeforeWrite() && !row.stoppedBeforeDispatch) {
        result.nativePlanResult = plan.copy(steps = listOf(row.copy(stoppedBeforeDispatch = true)))
    }
    val route = if (background) 'b' else 's'
    val verified = plan != null && row != null && !result.isError && !plan.sourceReadDenied &&
        plan.stoppedAt == null && plan.confirmedPostScreen()?.let {
            it.startsWith("屏幕 $route") && it.getOrNull(4)?.isDigit() == true
        } == true
    val uncertain = plan == null || row != null && (!row.completed || plan.outcome in setOf(
        PlanOutcome.DONE, PlanOutcome.TIMEOUT, PlanOutcome.AMBIGUOUS, PlanOutcome.EXPECT_FAILED, PlanOutcome.NOT_FOUND))
    retry.conclude(verified, uncertain)
}

private fun PhonePlanResult.confirmedPostScreen(): String? {
    val step = steps.singleOrNull() ?: return null
    if (outcome != PlanOutcome.DONE || !step.completed || step.skipped || step.packageAfter == null) return null
    return screen?.takeIf { it.isNotEmpty() }
}
