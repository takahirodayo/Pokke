package jp.pokke.core

/** Deterministic in-memory domain boundary. Persistence, Android, ArtifactStore and adapters are out of scope. */
class WorkspaceCore(members: Map<MemberId, MemberKind>, private val principalVerifier: PrincipalVerifier) {
    private val members = members.toMap()
    private data class RoundState(val required: Set<MemberId>, val opinions: MutableMap<MemberId, EvidenceRef> = linkedMapOf(), var closure: RoundClosure? = null)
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
        if (integrityStatus == IntegrityStatus.RESTRICTED) throw DomainViolation("workspace is restricted")
        val actor = principalVerifier.resolve(principal) ?: throw DomainViolation("unauthenticated principal")
        validateActor(actor, event)
        if (event.schemaVersion != 1) restrict(IntegrityFaultCode.UNKNOWN_SCHEMA)
        if (sequence != lastSequence + 1) restrict(IntegrityFaultCode.SEQUENCE_GAP_OR_REORDER)
        if (event.eventId in eventIds) restrict(IntegrityFaultCode.DUPLICATE_EVENT_ID)
        when (event) {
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

    /** Only public member-scoped read API; the internal projection is never returned. */
    fun viewFor(principal: PrincipalToken): MemberView {
        val identity = principalVerifier.resolve(principal) ?: throw DomainViolation("unauthenticated principal")
        val memberId = identity.memberId ?: throw DomainViolation("principal is not a workspace member")
        if (members[memberId] == null || identity.kind.name != members[memberId]!!.name) throw DomainViolation("principal/member role mismatch")
        if (integrityStatus == IntegrityStatus.RESTRICTED) throw DomainViolation("normal member views are disabled while workspace is restricted")
        val roundViews = rounds.map { (id, state) ->
            val own = state.opinions[memberId]
            val visible = if (state.closure == RoundClosure.COMPLETE) state.opinions.toMap() else emptyMap()
            RoundView(id, state.closure, own, visible)
        }
        return MemberView(memberId, roundViews, deliverables.values.toList(), effectiveAcceptanceRecords(), integrityStatus)
    }

    /** Metadata-only diagnostic: enum code and counters only; no payload, body, attachment, or raw exception. */
    fun restrictedDiagnostic() = RestrictedDiagnostic(integrityStatus, faultCode, lastSequence, eventIds.size)

    private fun validateActor(actor: PrincipalIdentity, event: DomainEvent) {
        when (event) {
            is OpinionSubmitted -> {
                val memberId = actor.memberId ?: throw DomainViolation("opinion requires a member principal")
                if (memberId != event.reviewerId) throw DomainViolation("reviewer does not match authenticated principal")
                if (members[memberId]?.name != actor.kind.name) throw DomainViolation("reviewer role does not match authenticated principal")
            }
            is AcceptanceRecorded -> {
                val memberId = actor.memberId ?: throw DomainViolation("acceptance requires a human principal")
                if (actor.kind != PrincipalKind.HUMAN || memberId != event.record.actorId || members[memberId] != MemberKind.HUMAN) {
                    throw DomainViolation("acceptance requires the authenticated human actor")
                }
            }
            is IntegrityFaultRaised -> if (actor.kind != PrincipalKind.SYSTEM) throw DomainViolation("integrity faults require a system principal")
            else -> {
                if (actor.kind != PrincipalKind.SYSTEM) {
                    val memberId = actor.memberId ?: throw DomainViolation("member principal required")
                    if (members[memberId]?.name != actor.kind.name) throw DomainViolation("principal/member role mismatch")
                }
            }
        }
    }

    private fun openRound(e: RoundOpened) {
        if (e.roundId in rounds) throw DomainViolation("round already exists")
        if (e.requiredReviewers.isEmpty() || !members.keys.containsAll(e.requiredReviewers)) throw DomainViolation("invalid required reviewer set")
        rounds[e.roundId] = RoundState(e.requiredReviewers.toSet())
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
