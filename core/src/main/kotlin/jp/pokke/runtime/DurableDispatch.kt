package jp.pokke.runtime

/**
 * Storage-neutral durable Trace/EventStore port. Trace/EventStore is the sole
 * source of truth for dispatch history; there is no second Dispatcher journal.
 * EventType/schema/upcast and ArtifactStore details are undecided and are not
 * fixed by this port. Real Provider durability proof is a separate gate.
 */
interface RuntimeTracePort {
    /** Durably append a DispatchStarted record. False/exception = not committed. */
    fun appendDispatchStarted(record: DispatchStartedRecord): Boolean

    /** All DispatchStarted records without a recorded Outcome, for restart restore. */
    fun unresolvedDispatchStarted(): List<DispatchStartedRecord>
}

data class DispatchStartedRecord(
    val effectSequence: Long,
    val kind: String,
    val runId: RuntimeRunId,
)

sealed interface DurableDispatchResult {
    data class Executed(val observation: RuntimeIngress?) : DurableDispatchResult
    /** DispatchStarted was not durably committed; the Effect was NOT executed. */
    data object NotCommitted : DurableDispatchResult
    /** Commit outcome unknown; the Effect was NOT executed. */
    data object CommitUnknown : DurableDispatchResult
}

/**
 * Gate enforcing: no external Effect execution before its DispatchStarted
 * record is durably committed. On restart, Started-without-Outcome records
 * restore as DispatchUnknown and are never automatically redispatched.
 */
class DurableDispatchGate(
    private val trace: RuntimeTracePort,
    private val host: RuntimeHostBoundary,
) {
    fun dispatch(effectSequence: Long, kind: String, runId: RuntimeRunId, effect: RuntimeEffect): DurableDispatchResult {
        val committed = try {
            trace.appendDispatchStarted(DispatchStartedRecord(effectSequence, kind, runId))
        } catch (failure: Exception) {
            return DurableDispatchResult.CommitUnknown
        }
        if (!committed) return DurableDispatchResult.NotCommitted
        return DurableDispatchResult.Executed(host.execute(effect))
    }

    /** Restore unresolved DispatchUnknown records after restart. No re-dispatch. */
    fun restoreUnresolved(): List<DispatchRecord> =
        trace.unresolvedDispatchStarted().map { record ->
            DispatchRecord(
                effectSequence = record.effectSequence,
                kind = record.kind,
                status = DispatchRecordStatus.UNKNOWN_UNRESOLVED,
            )
        }
}
