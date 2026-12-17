package jp.pokke.core

/**
 * Deterministic in-memory domain boundary. Persistence, Android, ArtifactStore and adapters are out of scope.
 * This instance is single-thread confined; callers must serialize all commands and reads.
 */
class WorkspaceCore(members: Map<MemberId, MemberKind>, private val principalVerifier: PrincipalVerifier, private val accessPolicy: AccessPolicy) {
    private val members = members.toMap()
    private data class RoundState(val required: Set<MemberId>, val purpose: RoundPurpose, val deliverableId: DeliverableId?, val versionId: VersionId?, val opinions: MutableMap<MemberId, EvidenceRef> = linkedMapOf(), var closure: RoundClosure? = null, var completedSequence: Long? = null)
    private data class WorkAggregate(
        var state: WorkState = WorkState.ACTIVE,
        var terminalEventSeen: Boolean = false,
        val stopRequests: MutableSet<StopRequestId> = linkedSetOf(),
        val stopConfirmations: MutableSet<StopRequestId> = linkedSetOf(),
        val interruptionObservations: MutableSet<StopRequestId> = linkedSetOf(),
        val contradictoryStopRequests: MutableSet<StopRequestId> = linkedSetOf()
    )
    private data class AcceptanceEntry(val roundId: RoundId, val record: AcceptanceRecord, val sequence: Long)

    /**
     * A committed state is owned by this WorkspaceCore and is never mutated after publication.
     * A command receives a deep mutable copy, applies the complete transition there, then publishes
     * the candidate by replacing this single reference. No collection is copied into the live state
     * one field at a time.
     *
     * Collections are mutable only to keep the reducer implementation local and allocation-aware;
     * they are encapsulated and the ownership rule above makes each committed instance a snapshot.
     */
    private data class CoreState(
        val works: MutableMap<WorkId, WorkAggregate>,
        val rounds: MutableMap<RoundId, RoundState>,
        val deliverables: MutableMap<Pair<DeliverableId, VersionId>, DeliverableVersion>,
        val acceptanceHistory: MutableList<AcceptanceEntry>,
        val eventIds: MutableSet<EventId>,
        val acceptedEvents: MutableMap<EventId, Pair<Long, DomainEvent>>,
        val deliverableSubmitters: MutableMap<Pair<DeliverableId, VersionId>, MemberId>,
        var lastSequence: Long,
        var integrityStatus: IntegrityStatus,
        var faultCode: IntegrityFaultCode?
    )

    private var state = CoreState(
        works = linkedMapOf(),
        rounds = linkedMapOf(),
        deliverables = linkedMapOf(),
        acceptanceHistory = mutableListOf(),
        eventIds = mutableSetOf(),
        acceptedEvents = mutableMapOf(),
        deliverableSubmitters = mutableMapOf(),
        lastSequence = 0L,
        integrityStatus = IntegrityStatus.HEALTHY,
        faultCode = null
    )

    private val works get() = state.works
    private val rounds get() = state.rounds
    private val deliverables get() = state.deliverables
    private val acceptanceHistory get() = state.acceptanceHistory
    private val eventIds get() = state.eventIds
    private val acceptedEvents get() = state.acceptedEvents
    private val deliverableSubmitters get() = state.deliverableSubmitters
    private var lastSequence: Long
        get() = state.lastSequence
        set(value) { state.lastSequence = value }
    private var integrityStatus: IntegrityStatus
        get() = state.integrityStatus
        set(value) { state.integrityStatus = value }
    private var faultCode: IntegrityFaultCode?
        get() = state.faultCode
        set(value) { state.faultCode = value }

    init { require(this.members.isNotEmpty()) }

    /**
     * Atomic in-memory command ingress. Validation and mutation happen on a private candidate;
     * the live projection is published only after the complete event application succeeds.
     */
    fun append(sequence: Long, principal: PrincipalToken, event: DomainEvent) {
        val actor = principalVerifier.resolve(principal) ?: throw DomainViolation("unauthenticated principal")
        validateActor(actor, event)
        val prior = acceptedEvents[event.eventId]
        if (prior != null) {
            if (prior.first == sequence && prior.second == event) return
            throw DomainViolation("event id conflicts with an accepted command")
        }
        if (integrityStatus == IntegrityStatus.RESTRICTED) throw DomainViolation("workspace is restricted")
        val candidate = fork()
        candidate.applyEvent(sequence, event, actor)
        candidate.acceptedEvents[event.eventId] = sequence to event
        state = candidate.state
    }

    /** Only public member-scoped read API; the internal projection is never returned. */
    fun viewFor(principal: PrincipalToken): MemberView {
        val identity = principalVerifier.resolve(principal) ?: throw DomainViolation("unauthenticated principal")
        val memberId = identity.memberId ?: throw DomainViolation("principal is not a workspace member")
        if (members[memberId] == null || identity.kind.name != members[memberId]!!.name) throw DomainViolation("principal/member role mismatch")
        if (integrityStatus == IntegrityStatus.RESTRICTED) throw DomainViolation("normal member views are disabled while workspace is restricted")
        val roundViews = rounds.filter { (id, state) -> accessPolicy.canReadRound(memberId, id) && (memberId in state.required || state.closure == RoundClosure.COMPLETE) }.map { (id, state) ->
            val own = if (memberId in state.required) state.opinions[memberId] else null
            val visible = if (state.closure == RoundClosure.COMPLETE) state.opinions.toMap() else emptyMap()
            val mayReadTarget = state.deliverableId?.let { accessPolicy.canReadDeliverable(memberId, it) } ?: false
            RoundView(id, state.closure, own, visible, state.purpose, if (mayReadTarget) state.deliverableId else null, if (mayReadTarget) state.versionId else null)
        }
        val visibleWorks = workViews().filter { accessPolicy.canReadWork(memberId, it.workId) }
        val visibleDeliverables = deliverables.values.filter { accessPolicy.canReadDeliverable(memberId, it.deliverableId) }
        val visibleAcceptances = effectiveAcceptanceRecords().filter { accessPolicy.canReadAcceptance(memberId, it) }
        return MemberView(memberId, visibleWorks, roundViews, visibleDeliverables, visibleAcceptances, integrityStatus)
    }

    /** Context readers must use the same explicit member policy as projected resources. */
    fun canReadContextFor(principal: PrincipalToken, contextRef: BodyRef): Boolean {
        val identity = principalVerifier.resolve(principal) ?: throw DomainViolation("unauthenticated principal")
        val memberId = identity.memberId ?: throw DomainViolation("principal is not a workspace member")
        if (members[memberId] == null || identity.kind.name != members[memberId]!!.name) {
            throw DomainViolation("principal/member role mismatch")
        }
        if (integrityStatus == IntegrityStatus.RESTRICTED) {
            throw DomainViolation("normal member context is disabled while workspace is restricted")
        }
        return accessPolicy.canReadContext(memberId, contextRef)
    }
    /** Metadata-only diagnostic: enum code and counters only; no payload, body, attachment, or raw exception. */
    fun restrictedDiagnostic(principal: PrincipalToken): RestrictedDiagnostic {
        val identity = principalVerifier.resolve(principal) ?: throw DomainViolation("unauthenticated principal")
        if (identity.kind != PrincipalKind.SYSTEM || identity.memberId != null) {
            throw DomainViolation("restricted diagnostics require a system principal")
        }
        if (integrityStatus != IntegrityStatus.RESTRICTED) throw DomainViolation("restricted diagnostics require IntegrityFault")
        return RestrictedDiagnostic(integrityStatus, faultCode, lastSequence, eventIds.size)
    }

    private fun validateActor(actor: PrincipalIdentity, event: DomainEvent) {
        when (actor.kind) {
            PrincipalKind.SYSTEM -> {
                if (actor.memberId != null) throw DomainViolation("system principal cannot identify a member")
                if (event !is IntegrityFaultRaised && event !is StopConfirmed && event !is WorkStateChanged) {
                    throw DomainViolation("system principal is not authorized for this event type")
                }
            }
            PrincipalKind.HUMAN, PrincipalKind.AI -> {
                val memberId = actor.memberId ?: throw DomainViolation("member principal required")
                val expectedKind = if (actor.kind == PrincipalKind.HUMAN) MemberKind.HUMAN else MemberKind.AI
                if (members[memberId] != expectedKind) throw DomainViolation("principal/member role mismatch")
                when (event) {
                    is OpinionSubmitted -> if (memberId != event.reviewerId) {
                        throw DomainViolation("reviewer does not match authenticated principal")
                    }
                    is AcceptanceRecorded -> {
                        if (actor.kind != PrincipalKind.HUMAN || memberId != event.record.actorId) {
                            throw DomainViolation("acceptance requires the authenticated human actor")
                        }
                    }
                    is RoundOpened -> {
                        if (event.purpose == RoundPurpose.DELIVERABLE_REVIEW && actor.kind != PrincipalKind.HUMAN) {
                            throw DomainViolation("deliverable review rounds require a human operator")
                        }
                    }
                    is RoundClosed -> {
                        if (rounds[event.roundId]?.purpose == RoundPurpose.DELIVERABLE_REVIEW && actor.kind != PrincipalKind.HUMAN) {
                            throw DomainViolation("deliverable review rounds require a human operator")
                        }
                    }
                    is WorkCreated, is WorkCompleted, is StopRequested, is DeliverableVersionSubmitted -> Unit
                    else -> throw DomainViolation("member principal is not authorized for this event type")
                }
            }
        }
    }

    private fun applyEvent(sequence: Long, event: DomainEvent, actor: PrincipalIdentity) {
        if (integrityStatus == IntegrityStatus.RESTRICTED) throw DomainViolation("workspace is restricted")
        validateActor(actor, event)
        if (event.schemaVersion != 1 && !(event is RoundOpened && event.schemaVersion == 2)) {
            throw DomainViolation("unknown event schema")
        }
        if (sequence != lastSequence + 1) throw DomainViolation("unexpected command sequence")
        if (event.eventId in eventIds) throw DomainViolation("duplicate event id")
        when (event) {
            is WorkCreated -> createWork(event)
            is WorkCompleted -> completeWork(event)
            is StopRequested -> requestStop(event)
            is StopConfirmed -> confirmStop(event)
            is WorkStateChanged -> changeWorkState(event)
            is RoundOpened -> openRound(event)
            is OpinionSubmitted -> submitOpinion(event)
            is RoundClosed -> closeRound(event, sequence)
            is DeliverableVersionSubmitted -> submitDeliverable(event, actor)
            is AcceptanceRecorded -> recordAcceptance(event, sequence)
            is IntegrityFaultRaised -> { integrityStatus = IntegrityStatus.RESTRICTED; faultCode = event.code }
            is IntegrityFaultCleared -> throw DomainViolation("IntegrityFault cannot be cleared by a normal domain event")
        }
        eventIds += event.eventId
        lastSequence = sequence
    }

    private fun fork(): WorkspaceCore {
        val copy = WorkspaceCore(members, principalVerifier, accessPolicy)
        works.forEach { (id, w) ->
            copy.works[id] = WorkAggregate(w.state, w.terminalEventSeen, w.stopRequests.toMutableSet(),
                w.stopConfirmations.toMutableSet(), w.interruptionObservations.toMutableSet(), w.contradictoryStopRequests.toMutableSet())
        }
        rounds.forEach { (id, r) ->
            copy.rounds[id] = RoundState(r.required.toSet(), r.purpose, r.deliverableId, r.versionId,
                r.opinions.toMutableMap(), r.closure, r.completedSequence)
        }
        copy.deliverables.putAll(deliverables)
        copy.acceptanceHistory.addAll(acceptanceHistory)
        copy.eventIds.addAll(eventIds)
        copy.acceptedEvents.putAll(acceptedEvents)
        copy.deliverableSubmitters.putAll(deliverableSubmitters)
        copy.lastSequence = lastSequence
        copy.integrityStatus = integrityStatus
        copy.faultCode = faultCode
        return copy
    }


    companion object {
        /** Rebuilds a fresh projection from persisted envelopes; corrupt history yields metadata only. */
        fun replay(
            members: Map<MemberId, MemberKind>,
            principalVerifier: PrincipalVerifier,
            accessPolicy: AccessPolicy,
            history: List<RecordedEvent>
        ): ReplayResult {
            val rebuilt = WorkspaceCore(members, principalVerifier, accessPolicy)
            for (recorded in history) {
                val fault = when {
                    recorded.sequence <= 0 || recorded.sourceId.isBlank() -> IntegrityFaultCode.MALFORMED_ENVELOPE
                    recorded.sequence != rebuilt.lastSequence + 1 -> IntegrityFaultCode.SEQUENCE_GAP_OR_REORDER
                    recorded.event.eventId in rebuilt.eventIds -> IntegrityFaultCode.DUPLICATE_EVENT_ID
                    recorded.event.schemaVersion != 1 && !(recorded.event is RoundOpened && recorded.event.schemaVersion == 2) -> IntegrityFaultCode.UNKNOWN_SCHEMA
                    else -> null
                }
                if (fault != null) return ReplayResult.Restricted(rebuilt.diagnostic(fault))
                val actor = when (recorded.sourceKind) {
                    EventSourceKind.HUMAN -> PrincipalIdentity(MemberId(recorded.sourceId), PrincipalKind.HUMAN)
                    EventSourceKind.AI -> PrincipalIdentity(MemberId(recorded.sourceId), PrincipalKind.AI)
                    EventSourceKind.SYSTEM -> PrincipalIdentity(null, PrincipalKind.SYSTEM)
                }
                if (recorded.sourceKind != EventSourceKind.SYSTEM) {
                    val expected = if (recorded.sourceKind == EventSourceKind.HUMAN) MemberKind.HUMAN else MemberKind.AI
                    if (members[actor.memberId] != expected) return ReplayResult.Restricted(rebuilt.diagnostic(IntegrityFaultCode.SOURCE_ROLE_MISMATCH))
                }
                try {
                    rebuilt.applyEvent(recorded.sequence, recorded.event, actor)
                    rebuilt.acceptedEvents[recorded.event.eventId] = recorded.sequence to recorded.event
                } catch (_: DomainViolation) {
                    return ReplayResult.Restricted(rebuilt.diagnostic(IntegrityFaultCode.INVALID_DOMAIN_TRANSITION))
                } catch (_: IllegalArgumentException) {
                    return ReplayResult.Restricted(rebuilt.diagnostic(IntegrityFaultCode.MALFORMED_ENVELOPE))
                }
                if (rebuilt.integrityStatus == IntegrityStatus.RESTRICTED) {
                    return ReplayResult.Restricted(rebuilt.diagnostic(rebuilt.faultCode ?: IntegrityFaultCode.EXPLICIT_FAULT))
                }
            }
            return ReplayResult.Healthy(rebuilt)
        }
    }

    private fun diagnostic(code: IntegrityFaultCode) =
        RestrictedDiagnostic(IntegrityStatus.RESTRICTED, code, lastSequence, eventIds.size)

    private fun createWork(e: WorkCreated) {
        if (works.putIfAbsent(e.workId, WorkAggregate()) != null) throw DomainViolation("work already exists")
    }
    private fun completeWork(e: WorkCompleted) {
        val work = works[e.workId] ?: throw DomainViolation("unknown work")
        if (work.terminalEventSeen) throw DomainViolation("work already has a terminal event")
        work.state = WorkState.COMPLETED
        work.terminalEventSeen = true
        work.contradictoryStopRequests += work.stopRequests
    }
    private fun requestStop(e: StopRequested) {
        val work = works[e.workId] ?: throw DomainViolation("unknown work")
        if (work.terminalEventSeen) throw DomainViolation("cannot request stop for terminal work")
        if (!work.stopRequests.add(e.stopRequestId)) throw DomainViolation("stop request already exists")
        // A request is intent only; it never changes WorkState.
    }
    private fun confirmStop(e: StopConfirmed) {
        val work = works[e.workId] ?: throw DomainViolation("unknown work")
        if (!work.stopConfirmations.add(e.stopRequestId)) throw DomainViolation("stop confirmation already exists")
        if (work.state == WorkState.COMPLETED) work.contradictoryStopRequests += e.stopRequestId
    }
    private fun changeWorkState(e: WorkStateChanged) {
        val work = works[e.workId] ?: throw DomainViolation("unknown work")
        if (e.state == WorkState.ACTIVE && work.terminalEventSeen) throw DomainViolation("terminal work cannot return to ACTIVE")
        if (e.state != WorkState.ACTIVE) {
            if (work.terminalEventSeen) throw DomainViolation("work already has a terminal event")
            work.terminalEventSeen = true
        }
        work.state = e.state
        if (e.state == WorkState.COMPLETED) work.contradictoryStopRequests += work.stopRequests
        if (e.stopRequestId != null) {
            if (e.state == WorkState.INTERRUPTED) work.interruptionObservations += e.stopRequestId
            else work.contradictoryStopRequests += e.stopRequestId
        }
    }
    private fun workViews(): List<WorkView> = works.map { (id, work) ->
        val allStopIds = work.stopRequests + work.stopConfirmations + work.interruptionObservations + work.contradictoryStopRequests
        val stopViews = allStopIds.map { requestId ->
            val confirmed = requestId in work.stopConfirmations
            val interrupted = requestId in work.interruptionObservations
            val resolution = when {
                requestId !in work.stopRequests -> StopResolution.INCOMPLETE
                requestId in work.contradictoryStopRequests -> StopResolution.CONTRADICTORY
                confirmed && interrupted && work.state == WorkState.INTERRUPTED -> StopResolution.CONFIRMED
                confirmed && interrupted -> StopResolution.CONTRADICTORY
                confirmed || interrupted -> StopResolution.INCOMPLETE
                else -> StopResolution.REQUESTED
            }
            StopRequestView(requestId, resolution)
        }
        WorkView(id, work.state, stopViews)
    }

    private fun openRound(e: RoundOpened) {
        if (e.schemaVersion == 1 &&
            (e.purpose != RoundPurpose.DISCUSSION || e.deliverableId != null || e.versionId != null)) {
            throw DomainViolation("RoundOpened schema v1 is Discussion-only")
        }
        if (e.roundId in rounds) throw DomainViolation("round already exists")
        if (e.requiredReviewers.isEmpty() || !members.keys.containsAll(e.requiredReviewers)) throw DomainViolation("invalid required reviewer set")
        when (e.purpose) {
            RoundPurpose.DISCUSSION -> if (e.deliverableId != null || e.versionId != null) throw DomainViolation("discussion round cannot target a deliverable")
            RoundPurpose.DELIVERABLE_REVIEW -> {
                if (e.deliverableId == null || e.versionId == null) throw DomainViolation("deliverable review round requires one target version")
                if ((e.deliverableId to e.versionId) !in deliverables) throw DomainViolation("round target version must already exist")
            }
        }
        rounds[e.roundId] = RoundState(e.requiredReviewers.toSet(), e.purpose, e.deliverableId, e.versionId)
    }
    private fun submitOpinion(e: OpinionSubmitted) {
        val r = rounds[e.roundId] ?: throw DomainViolation("unknown round")
        if (r.closure != null) throw DomainViolation("round is closed")
        if (e.reviewerId !in r.required) throw DomainViolation("reviewer is not required")
        if (e.reviewerId in r.opinions) throw DomainViolation("opinion already submitted")
        r.opinions[e.reviewerId] = e.evidence
    }
    private fun closeRound(e: RoundClosed, sequence: Long) {
        val r = rounds[e.roundId] ?: throw DomainViolation("unknown round")
        if (r.closure != null) throw DomainViolation("round already closed")
        if (e.closure == RoundClosure.COMPLETE && r.opinions.keys != r.required) throw DomainViolation("complete round requires every reviewer")
        if (e.closure == RoundClosure.INCOMPLETE && r.opinions.keys == r.required) throw DomainViolation("fully submitted round must close complete")
        r.closure = e.closure
        if (e.closure == RoundClosure.COMPLETE) r.completedSequence = sequence
    }
    private fun submitDeliverable(e: DeliverableVersionSubmitted, actor: PrincipalIdentity) {
        val key = e.deliverableId to e.versionId
        if (key in deliverables) throw DomainViolation("deliverable version is immutable")
        deliverables[key] = DeliverableVersion(e.deliverableId, e.versionId, e.evidence)
        deliverableSubmitters[key] = actor.memberId ?: throw DomainViolation("deliverable submitter must be a member")
    }
    private fun recordAcceptance(e: AcceptanceRecorded, sequence: Long) {
        val r = rounds[e.roundId] ?: throw DomainViolation("unknown round")
        if (r.closure != RoundClosure.COMPLETE) throw DomainViolation("acceptance requires a complete review round")
        if (r.purpose != RoundPurpose.DELIVERABLE_REVIEW ||
            r.deliverableId != e.record.deliverableId || r.versionId != e.record.versionId) {
            throw DomainViolation("acceptance target does not match the round target")
        }
        if (members[e.record.actorId] != MemberKind.HUMAN) throw DomainViolation("only a human member may record acceptance")
        val version = deliverables[e.record.deliverableId to e.record.versionId] ?: throw DomainViolation("unknown deliverable version")
        if (!version.evidence.sha256.equals(e.record.contentHash, ignoreCase = true)) throw DomainViolation("acceptance contentHash mismatch")
        val prior = acceptanceHistory.filter { it.record.deliverableId == e.record.deliverableId && it.record.versionId == e.record.versionId }
        val decisions = prior.filter { it.record.kind != AcceptanceKind.ADDITIONAL }
        when (e.record.kind) {
            AcceptanceKind.INITIAL -> {
                if (decisions.isNotEmpty()) throw DomainViolation("initial decision already exists")
                if (e.record.decision == AcceptanceDecision.WITHDRAWN) throw DomainViolation("initial decision cannot be a withdrawal")
            }
            AcceptanceKind.RECHECK_REPLACEMENT -> {
                if (decisions.isEmpty()) throw DomainViolation("replacement requires a prior decision")
                if (decisions.any { it.roundId == e.roundId }) throw DomainViolation("replacement requires a distinct review round")
                val priorDecisionSequence = decisions.last().sequence
                val completedSequence = r.completedSequence
                    ?: throw DomainViolation("replacement requires a completed review round")
                if (completedSequence <= priorDecisionSequence) {
                    throw DomainViolation("replacement requires a round completed after the prior decision")
                }
                if (prior.any { it.roundId == e.roundId && it.record.kind == AcceptanceKind.ADDITIONAL }) {
                    throw DomainViolation("replacement cannot reuse a round with an additional acceptance")
                }
            }
            AcceptanceKind.ADDITIONAL -> {
                if (decisions.isEmpty()) throw DomainViolation("additional record requires a prior decision")
                if (e.record.decision == AcceptanceDecision.WITHDRAWN) throw DomainViolation("additional record cannot withdraw a decision")
            }
        }
        acceptanceHistory += AcceptanceEntry(e.roundId, e.record, sequence)
    }
    private fun effectiveAcceptanceRecords() = acceptanceHistory.groupBy { it.record.deliverableId to it.record.versionId }.values.mapNotNull { history ->
        history.lastOrNull { it.record.kind != AcceptanceKind.ADDITIONAL }?.record
    }
}
