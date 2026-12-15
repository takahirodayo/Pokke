package jp.pokke.core

/** Canonical hash of one immutable Event envelope, including source provenance. */
object EventEnvelopeHasher {
    fun hash(pending: PendingEvent): CanonicalRequestHash =
        hash(pending.event, pending.sourceKind, pending.sourceId)

    fun hash(recorded: RecordedEvent): CanonicalRequestHash =
        hash(recorded.event, recorded.sourceKind, recorded.sourceId)

    private fun hash(
        event: DomainEvent,
        sourceKind: EventSourceKind,
        sourceId: String
    ): CanonicalRequestHash {
        val args = mutableMapOf<String, String?>(
            "eventSchemaVersion" to event.schemaVersion.toString(),
            "sourceKind" to sourceKind.name,
            "sourceId" to sourceId
        )
        val eventType = when (event) {
            is WorkCreated -> {
                args["workId"] = event.workId.value
                "WorkCreated"
            }
            is WorkCompleted -> {
                args["workId"] = event.workId.value
                "WorkCompleted"
            }
            is StopRequested -> {
                args["workId"] = event.workId.value
                args["stopRequestId"] = event.stopRequestId.value
                "StopRequested"
            }
            is StopConfirmed -> {
                args["workId"] = event.workId.value
                args["stopRequestId"] = event.stopRequestId.value
                "StopConfirmed"
            }
            is WorkStateChanged -> {
                args["workId"] = event.workId.value
                args["state"] = event.state.name
                args["stopRequestId"] = event.stopRequestId?.value
                "WorkStateChanged"
            }
            is RoundOpened -> {
                args["roundId"] = event.roundId.value
                args["requiredReviewers"] = event.requiredReviewers
                    .map { it.value }.sorted().joinToString("") { it.length.toString() + ":" + it }
                args["purpose"] = event.purpose.name
                args["deliverableId"] = event.deliverableId?.value
                args["versionId"] = event.versionId?.value
                "RoundOpened"
            }
            is OpinionSubmitted -> {
                args["roundId"] = event.roundId.value
                args["reviewerId"] = event.reviewerId.value
                putEvidence(args, "evidence", event.evidence)
                "OpinionSubmitted"
            }
            is RoundClosed -> {
                args["roundId"] = event.roundId.value
                args["closure"] = event.closure.name
                "RoundClosed"
            }
            is DeliverableVersionSubmitted -> {
                args["deliverableId"] = event.deliverableId.value
                args["versionId"] = event.versionId.value
                putEvidence(args, "evidence", event.evidence)
                "DeliverableVersionSubmitted"
            }
            is AcceptanceRecorded -> {
                args["roundId"] = event.roundId.value
                args["actorId"] = event.record.actorId.value
                args["deliverableId"] = event.record.deliverableId.value
                args["versionId"] = event.record.versionId.value
                args["contentHash"] = event.record.contentHash
                args["kind"] = event.record.kind.name
                args["decision"] = event.record.decision.name
                args["reasonRef"] = event.record.reasonRef?.value
                "AcceptanceRecorded"
            }
            is IntegrityFaultRaised -> {
                args["code"] = event.code.name
                "IntegrityFaultRaised"
            }
            is IntegrityFaultCleared -> {
                args["recoveryReference"] = event.recoveryReference.value
                "IntegrityFaultCleared"
            }
        }
        return CanonicalRequestHasher.hash("event-envelope:" + eventType, event.eventId.value, args)
    }

    private fun putEvidence(args: MutableMap<String, String?>, prefix: String, evidence: EvidenceRef) {
        args[prefix + ".ref"] = evidence.ref.value
        args[prefix + ".sha256"] = evidence.sha256.lowercase()
        args[prefix + ".byteLength"] = evidence.byteLength.toString()
        args[prefix + ".mediaType"] = evidence.mediaType
    }
}

/** Ordered aggregate commitment over the exact Event envelope sequence in a command batch. */
object EventBatchHasher {
    fun hashPending(events: List<PendingEvent>): CanonicalRequestHash {
        require(events.isNotEmpty())
        return hashEnvelopes(events.map(EventEnvelopeHasher::hash))
    }

    fun hashRecorded(events: List<RecordedEvent>): CanonicalRequestHash {
        require(events.isNotEmpty())
        return hashEnvelopes(events.map(EventEnvelopeHasher::hash))
    }

    private fun hashEnvelopes(hashes: List<CanonicalRequestHash>): CanonicalRequestHash {
        val arguments = mutableMapOf<String, String?>("eventCount" to hashes.size.toString())
        hashes.forEachIndexed { index, hash ->
            arguments["event_" + index.toString().padStart(10, '0')] = hash.value
        }
        return CanonicalRequestHasher.hash("event-batch", null, arguments)
    }
}
