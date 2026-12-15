package jp.pokke.core

/** Deterministic in-memory domain boundary. Persistence, Android, ArtifactStore and adapters are out of scope. */
class WorkspaceCore(members: Map<MemberId, MemberKind>, private val principalVerifier: PrincipalVerifier, private val accessPolicy: AccessPolicy) {
    private val members = members.toMap()
    private data class RoundState(val required: Set<MemberId>, val purpose: RoundPurpose, val deliverableId: DeliverableId?, val versionId: VersionId?, val opinions: MutableMap<MemberId, EvidenceRef> = linkedMapOf(), var closure: RoundClosure? = null)
    private data class WorkAggregate(
        var state: WorkState = WorkState.ACTIVE,
        var terminalEventSeen: Boolean = false,
        val stopRequests: MutableSet<StopRequestId> = linkedSetOf(),
        val stopConfirmations: MutableSet<StopRequestId> = linkedSetOf(),
        val interruptionObservations: MutableSet<StopRequestId> = linkedSetOf(),
        val contradictoryStopRequests: MutableSet<StopRequestId> = linkedSetOf()
    )
    private val works = linkedMapOf<WorkId, WorkAggregate>()
    private val rounds = linkedMapOf<RoundId, RoundState>()
    private val deliverables = linkedMapOf<Pair<DeliverableId, VersionId>, DeliverableVersion>()
    private val acceptanceHistory = mutableListOf<Pair<RoundId, AcceptanceRecord>>()
    private val eventIds = mutableSetOf<EventId>()
    private var lastSequence = 0L
    private var integrityStatus = IntegrityStatus.HEALTHY
    private var faultCode: IntegrityFaultCode? = null
    init { require(this.members.isNotEmpty()) }

    /** Sequence is assigned by the EventStore; it is not part of the domain event payload. */
    fun append(sequence: Long, principal: PrincipalToken, event: DomainEvent) {
        val actor = principalVerifier.resolve(principal) ?: throw DomainViolation("unauthenticated principal")
        validateActor(actor, event)
        applyRecordedEvent(sequence, event, actor)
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
            RoundView(id, state.closure, own, visible, state.purpose, state.deliverableId, state.versionId)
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
                    is WorkCreated, is WorkCompleted, is StopRequested, is RoundOpened,
                    is RoundClosed, is DeliverableVersionSubmitted -> Unit
                    else -> throw DomainViolation("member principal is not authorized for this event type")
                }
            }
        }
    }

    private fun applyRecordedEvent(sequence: Long, event: DomainEvent, actor: PrincipalIdentity) {
        if (integrityStatus == IntegrityStatus.RESTRICTED) throw DomainViolation("workspace is restricted")
        validateActor(actor, event)
        if (event.schemaVersion != 1 && !(event is RoundOpened && event.schemaVersion == 2)) restrict(IntegrityFaultCode.UNKNOWN_SCHEMA)
        if (sequence != lastSequence + 1) restrict(IntegrityFaultCode.SEQUENCE_GAP_OR_REORDER)
        if (event.eventId in eventIds) restrict(IntegrityFaultCode.DUPLICATE_EVENT_ID)
        when (event) {
            is WorkCreated -> createWork(event)
            is WorkCompleted -> completeWork(event)
            is StopRequested -> requestStop(event)
            is StopConfirmed -> confirmStop(event)
            is WorkStateChanged -> changeWorkState(event)
            is RoundOpened -> openRound(event)
            is OpinionSubmitted -> submitOpinion(event)
            is RoundClosed -> closeRound(event)
            is DeliverableVersionSubmitted -> submitDeliverable(event)
            is AcceptanceRecorded -> recordAcceptance(event)
            is IntegrityFaultRaised -> { integrityStatus = IntegrityStatus.RESTRICTED; faultCode = event.code }
            is IntegrityFaultCleared -> throw DomainViolation("IntegrityFault cannot be cleared by a normal domain event")
        }
        eventIds += event.eventId
        lastSequence = sequence
    }

    companion object {
        /** Rebuilds a fresh projection from trusted persisted envelopes; no command ingress or external effects. */
        fun replay(
            members: Map<MemberId, MemberKind>,
            principalVerifier: PrincipalVerifier,
            accessPolicy: AccessPolicy,
            history: List<RecordedEvent>
        ): WorkspaceCore {
            val rebuilt = WorkspaceCore(members, principalVerifier, accessPolicy)
            history.forEach { recorded ->
                val actor = when (recorded.sourceKind) {
                    EventSourceKind.HUMAN -> PrincipalIdentity(MemberId(recorded.sourceId), PrincipalKind.HUMAN)
                    EventSourceKind.AI -> PrincipalIdentity(MemberId(recorded.sourceId), PrincipalKind.AI)
                    EventSourceKind.SYSTEM -> PrincipalIdentity(null, PrincipalKind.SYSTEM)
                }
                if (recorded.sourceKind != EventSourceKind.SYSTEM) {
                    val expected = if (recorded.sourceKind == EventSourceKind.HUMAN) MemberKind.HUMAN else MemberKind.AI
                    if (members[actor.memberId] != expected) throw DomainViolation("replay source role mismatch")
                }
                rebuilt.applyRecordedEvent(recorded.sequence, recorded.event, actor)
            }
            return rebuilt
        }
    }

    private fun createWork(e: WorkCreated) {
        if (works.putIfAbsent(e.workId, WorkAggregate()) != null) throw DomainViolation("work already exists")
    }
    private fun completeWork(e: WorkCompleted) {
        val work = works[e.workId] ?: throw DomainViolation("unknown work")
        if (work.terminalEventSeen) restrict(IntegrityFaultCode.DOUBLE_TERMINAL)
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
            if (work.terminalEventSeen) restrict(IntegrityFaultCode.DOUBLE_TERMINAL)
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
    private fun closeRound(e: RoundClosed) {
        val r = rounds[e.roundId] ?: throw DomainViolation("unknown round")
        if (r.closure != null) throw DomainViolation("round already closed")
        if (e.closure == RoundClosure.COMPLETE && r.opinions.keys != r.required) throw DomainViolation("complete round requires every reviewer")
        if (e.closure == RoundClosure.INCOMPLETE && r.opinions.keys == r.required) throw DomainViolation("fully submitted round must close complete")
        r.closure = e.closure
    }
    private fun submitDeliverable(e: DeliverableVersionSubmitted) {
        val key = e.deliverableId to e.versionId
        if (key in deliverables) throw DomainViolation("deliverable version is immutable")
        deliverables[key] = DeliverableVersion(e.deliverableId, e.versionId, e.evidence)
    }
    private fun recordAcceptance(e: AcceptanceRecorded) {
        val r = rounds[e.roundId] ?: throw DomainViolation("unknown round")
        if (r.closure != RoundClosure.COMPLETE) throw DomainViolation("acceptance requires a complete review round")
        if (r.purpose != RoundPurpose.DELIVERABLE_REVIEW ||
            r.deliverableId != e.record.deliverableId || r.versionId != e.record.versionId) {
            throw DomainViolation("acceptance target does not match the round target")
        }
        if (members[e.record.actorId] != MemberKind.HUMAN) throw DomainViolation("only a human member may record acceptance")
        val version = deliverables[e.record.deliverableId to e.record.versionId] ?: throw DomainViolation("unknown deliverable version")
        if (!version.evidence.sha256.equals(e.record.contentHash, ignoreCase = true)) throw DomainViolation("acceptance contentHash mismatch")
        val prior = acceptanceHistory.filter { it.second.deliverableId == e.record.deliverableId && it.second.versionId == e.record.versionId }
        when (e.record.kind) {
            AcceptanceKind.INITIAL -> {
                if (prior.isNotEmpty()) throw DomainViolation("initial acceptance already exists")
                if (e.record.decision == AcceptanceDecision.WITHDRAWN) throw DomainViolation("initial decision cannot be a withdrawal")
            }
            AcceptanceKind.RECHECK_REPLACEMENT -> if (prior.none { it.second.kind != AcceptanceKind.ADDITIONAL }) throw DomainViolation("replacement requires initial decision")
            AcceptanceKind.ADDITIONAL -> if (prior.isEmpty()) throw DomainViolation("additional record requires initial decision")
        }
        acceptanceHistory += e.roundId to e.record
    }
    private fun effectiveAcceptanceRecords() = acceptanceHistory.groupBy { it.second.deliverableId to it.second.versionId }.values.mapNotNull { history ->
        history.lastOrNull { it.second.kind != AcceptanceKind.ADDITIONAL }?.second
    }
    private fun restrict(code: IntegrityFaultCode): Nothing {
        integrityStatus = IntegrityStatus.RESTRICTED
        faultCode = code
        throw DomainViolation("integrity fault: $code")
    }
}
