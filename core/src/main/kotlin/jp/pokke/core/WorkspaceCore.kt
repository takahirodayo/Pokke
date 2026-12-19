package jp.pokke.core

import java.util.Collections

/**
 * Deterministic in-memory domain boundary. Persistence, Android, ArtifactStore and adapters are out of scope.
 * This instance is single-thread confined; callers must serialize all commands and reads.
 *
 * 状態公開方式（統合設計 v0.5 A-6）:
 * 本番経路では Active Core 参照の所有者は [WorkspaceApplicationService] に一本化する。
 * WorkspaceCore は副作用なしに immutable candidate を構築する責務だけを持ち、
 * Store commit・readback・Semantic Match の後に Service が Active 参照を一度だけ置換する。
 * 旧 [append] は単体利用・既存テスト向けの互換経路であり、Service 管理下の Core では
 * 二重所有・二重公開を防ぐため拒否される。Replay も同じ Reducer を使う。
 */
class WorkspaceCore private constructor(
    members: Map<MemberId, MemberKind>,
    private val principalVerifier: PrincipalVerifier,
    private val accessPolicy: AccessPolicy,
    initialState: CoreState
) {
    constructor(
        members: Map<MemberId, MemberKind>,
        principalVerifier: PrincipalVerifier,
        accessPolicy: AccessPolicy
    ) : this(members, principalVerifier, accessPolicy, CoreState())

    // 呼び出し側の Map を後から変更されても認可判定が変わらないよう、防御的にコピーして固定する。
    private val members: Map<MemberId, MemberKind> =
        Collections.unmodifiableMap(LinkedHashMap(members))

    /**
     * 現在公開中の状態。置換は append 成功時の単一代入だけであり、
     * 個別コレクションを順番に更新する publish は行わない。
     * single-thread confinement が前提のため volatile / 同期は付けない。
     */
    private var activeState: CoreState = initialState

    /**
     * Service 管理下かどうか。true の Core は互換経路 [append] で直接公開できず、
     * Active 公開は [WorkspaceApplicationService] の参照置換だけに限定される。
     * candidate の次状態 Core も構築時点で封印し、candidate 自体が後から変化しないようにする。
     */
    internal var appendSealed: Boolean = false

    init { require(this.members.isNotEmpty()) }

    /** Round の projection 状態。opinions を含めすべて不変で、更新は copy で行う。 */
    private data class RoundState(
        val required: Set<MemberId>,
        val purpose: RoundPurpose,
        val deliverableId: DeliverableId?,
        val versionId: VersionId?,
        val opinions: Map<MemberId, EvidenceRef> = emptyMap(),
        val closure: RoundClosure? = null,
        val completedSequence: Long? = null
    )

    /** Work の projection 状態。stop 系の観測集合も不変集合として保持する。 */
    private data class WorkAggregate(
        val state: WorkState = WorkState.ACTIVE,
        val terminalEventSeen: Boolean = false,
        val stopRequests: Set<StopRequestId> = emptySet(),
        val stopConfirmations: Set<StopRequestId> = emptySet(),
        val interruptionObservations: Set<StopRequestId> = emptySet(),
        val contradictoryStopRequests: Set<StopRequestId> = emptySet()
    )

    private data class AcceptanceEntry(val roundId: RoundId, val record: AcceptanceRecord, val sequence: Long)

    /**
     * WorkspaceCore の全状態を束ねる単一の immutable snapshot。
     *
     * すべてのフィールドは val で、コレクションも読み取り専用型として保持する。
     * Reducer は既存コレクションを変更せず、新しいコレクションを持つ CoreState を返す。
     * acceptedEvents は冪等判定と重複 EventId 検出の正本であり、eventIds 集合は
     * 二重管理による不整合を避けるため持たず、acceptedEvents のキーから導出する。
     * deliverableSubmitters は内部 provenance であり、member 向け projection には出さない。
     */
    private data class CoreState(
        val works: Map<WorkId, WorkAggregate> = emptyMap(),
        val rounds: Map<RoundId, RoundState> = emptyMap(),
        val deliverables: Map<Pair<DeliverableId, VersionId>, DeliverableVersion> = emptyMap(),
        val acceptanceHistory: List<AcceptanceEntry> = emptyList(),
        val acceptedEvents: Map<EventId, Pair<Long, DomainEvent>> = emptyMap(),
        val deliverableSubmitters: Map<Pair<DeliverableId, VersionId>, MemberId> = emptyMap(),
        val lastSequence: Long = 0L,
        val integrityStatus: IntegrityStatus = IntegrityStatus.HEALTHY,
        val faultCode: IntegrityFaultCode? = null
    )

    /**
     * 副作用なしに構築された不変 candidate。
     *
     * [baseGeneration] は構築基点の Active 世代であり、Service は公開前に現在の
     * Active 世代と一致するか検証して古い candidate を拒否する。[record] は Store へ
     * commit する永続化対象であり、Event は入口で snapshot 化済みである。
     * [nextCore] は外部へ公開せず、Service が commit 成功後に Active として一度だけ公開する。
     * [alreadyApplied] は同一 EventId・同一 sequence・同一 event の冪等リトライを表し、
     * Store commit も世代更新も行わない。
     * [ownerToken] は生成元 Application Service 固有の同一性トークンである。同じ世代でも
     * 別 Service や standalone WorkspaceCore 由来の candidate を公開できないよう、
     * Service は execute 時に参照同一性で検証する。standalone 経路では null になる。
     */
    class Candidate internal constructor(
        val baseGeneration: Long,
        val record: RecordedEvent,
        internal val nextCore: WorkspaceCore,
        val alreadyApplied: Boolean,
        internal val ownerToken: Any? = null
    )

    /**
     * candidate を副作用なしに構築する本番経路の入口。
     *
     * この Core の Active state、sequence、EventId は一切変化しない。認可と Reducer 検証は
     * ここで完了し、失敗時は DomainViolation を投げて candidate を作らない。
     * 構築された candidate は不変であり、呼び出し側が元の MutableSet 等を変更しても影響しない。
     */
    fun prepareAppend(
        baseGeneration: Long,
        sequence: Long,
        principal: PrincipalToken,
        event: DomainEvent
    ): Candidate = prepareAppendOwned(baseGeneration, sequence, principal, event, ownerToken = null)

    /**
     * Application Service 専用の candidate 構築入口。生成元 Service の owner token を
     * candidate へ束縛し、別 Service が同じ世代の candidate を流用できないようにする。
     */
    internal fun prepareAppendOwned(
        baseGeneration: Long,
        sequence: Long,
        principal: PrincipalToken,
        event: DomainEvent,
        ownerToken: Any?
    ): Candidate {
        val actor = principalVerifier.resolve(principal) ?: throw DomainViolation("unauthenticated principal")
        val state = activeState
        validateActor(state, actor, event)
        val snapshot = snapshotEvent(event)
        val sourceKind = when (actor.kind) {
            PrincipalKind.HUMAN -> EventSourceKind.HUMAN
            PrincipalKind.AI -> EventSourceKind.AI
            PrincipalKind.SYSTEM -> EventSourceKind.SYSTEM
        }
        val sourceId = actor.memberId?.value ?: "system"
        val record = RecordedEvent(sequence, snapshot, sourceKind, sourceId)
        val prior = state.acceptedEvents[event.eventId]
        if (prior != null) {
            if (prior.first == sequence && prior.second == snapshot) {
                return Candidate(baseGeneration, record, this, alreadyApplied = true, ownerToken = ownerToken)
            }
            throw DomainViolation("event id conflicts with an accepted command")
        }
        if (state.integrityStatus == IntegrityStatus.RESTRICTED) throw DomainViolation("workspace is restricted")
        val nextState = reduce(state, sequence, snapshot, actor)
        val nextCore = WorkspaceCore(members, principalVerifier, accessPolicy, nextState)
        // candidate の次状態を互換経路で書き換えられないよう封印する。
        nextCore.appendSealed = true
        return Candidate(baseGeneration, record, nextCore, alreadyApplied = false, ownerToken = ownerToken)
    }

    /**
     * Atomic in-memory command ingress. Validation and transition happen on a private candidate state;
     * the live projection is published by a single reference replacement only after the complete
     * event application succeeds. A rejected command therefore changes no part of the Active state
     * and consumes neither the sequence nor the EventId.
     */
    fun append(sequence: Long, principal: PrincipalToken, event: DomainEvent) {
        // 本番 Active は Service 所有であり、互換経路からの二重公開をここで遮断する。
        if (appendSealed) {
            throw DomainViolation("append is unavailable for an application-service managed core")
        }
        val actor = principalVerifier.resolve(principal) ?: throw DomainViolation("unauthenticated principal")
        val state = activeState
        validateActor(state, actor, event)
        val prior = state.acceptedEvents[event.eventId]
        if (prior != null) {
            if (prior.first == sequence && prior.second == event) return
            throw DomainViolation("event id conflicts with an accepted command")
        }
        if (state.integrityStatus == IntegrityStatus.RESTRICTED) throw DomainViolation("workspace is restricted")
        // candidate 全体が構築できた場合だけ Active state を一度だけ置換する。
        activeState = reduce(state, sequence, event, actor)
    }

    /** Only public member-scoped read API; the internal projection is never returned. */
    fun viewFor(principal: PrincipalToken): MemberView {
        val identity = principalVerifier.resolve(principal) ?: throw DomainViolation("unauthenticated principal")
        val memberId = identity.memberId ?: throw DomainViolation("principal is not a workspace member")
        if (members[memberId] == null || identity.kind.name != members[memberId]!!.name) throw DomainViolation("principal/member role mismatch")
        // 読み取り中は同一 snapshot を参照し続ける。途中で状態が混ざることはない。
        val state = activeState
        if (state.integrityStatus == IntegrityStatus.RESTRICTED) throw DomainViolation("normal member views are disabled while workspace is restricted")
        val roundViews = state.rounds.filter { (id, round) -> accessPolicy.canReadRound(memberId, id) && (memberId in round.required || round.closure == RoundClosure.COMPLETE) }.map { (id, round) ->
            val own = if (memberId in round.required) round.opinions[memberId] else null
            val visible = if (round.closure == RoundClosure.COMPLETE) round.opinions.toMap() else emptyMap()
            val mayReadTarget = round.deliverableId?.let { accessPolicy.canReadDeliverable(memberId, it) } ?: false
            RoundView(id, round.closure, own, visible, round.purpose, if (mayReadTarget) round.deliverableId else null, if (mayReadTarget) round.versionId else null)
        }
        val visibleWorks = workViews(state).filter { accessPolicy.canReadWork(memberId, it.workId) }
        val visibleDeliverables = state.deliverables.values.filter { accessPolicy.canReadDeliverable(memberId, it.deliverableId) }
        val visibleAcceptances = effectiveAcceptanceRecords(state).filter { accessPolicy.canReadAcceptance(memberId, it) }
        return MemberView(memberId, visibleWorks, roundViews, visibleDeliverables, visibleAcceptances, state.integrityStatus)
    }

    /** Context readers must use the same explicit member policy as projected resources. */
    fun canReadContextFor(principal: PrincipalToken, contextRef: BodyRef): Boolean {
        val identity = principalVerifier.resolve(principal) ?: throw DomainViolation("unauthenticated principal")
        val memberId = identity.memberId ?: throw DomainViolation("principal is not a workspace member")
        if (members[memberId] == null || identity.kind.name != members[memberId]!!.name) {
            throw DomainViolation("principal/member role mismatch")
        }
        if (activeState.integrityStatus == IntegrityStatus.RESTRICTED) {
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
        val state = activeState
        if (state.integrityStatus != IntegrityStatus.RESTRICTED) throw DomainViolation("restricted diagnostics require IntegrityFault")
        return RestrictedDiagnostic(state.integrityStatus, state.faultCode, state.lastSequence, state.acceptedEvents.size)
    }

    private fun validateActor(state: CoreState, actor: PrincipalIdentity, event: DomainEvent) {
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
                        if (state.rounds[event.roundId]?.purpose == RoundPurpose.DELIVERABLE_REVIEW && actor.kind != PrincipalKind.HUMAN) {
                            throw DomainViolation("deliverable review rounds require a human operator")
                        }
                    }
                    is WorkCreated, is WorkCompleted, is StopRequested, is DeliverableVersionSubmitted -> Unit
                    else -> throw DomainViolation("member principal is not authorized for this event type")
                }
            }
        }
    }

    /**
     * 単一 Reducer。通常 append と Replay の両方がこの遷移だけを使う。
     *
     * 入力 state は変更せず、受理できた場合に次状態を返す。途中で DomainViolation を
     * 投げた場合、呼び出し側は candidate を公開しないため Active state は不変である。
     * acceptedEvents への記録と lastSequence 更新も同じ candidate に含めることで、
     * 「projection だけ進んで冪等記録が無い」中間状態を公開しない。
     */
    private fun reduce(state: CoreState, sequence: Long, event: DomainEvent, actor: PrincipalIdentity): CoreState {
        if (state.integrityStatus == IntegrityStatus.RESTRICTED) throw DomainViolation("workspace is restricted")
        validateActor(state, actor, event)
        if (event.schemaVersion != 1 && !(event is RoundOpened && event.schemaVersion == 2)) {
            throw DomainViolation("unknown event schema")
        }
        if (sequence != state.lastSequence + 1) throw DomainViolation("unexpected command sequence")
        if (event.eventId in state.acceptedEvents) throw DomainViolation("duplicate event id")
        val next = when (event) {
            is WorkCreated -> createWork(state, event)
            is WorkCompleted -> completeWork(state, event)
            is StopRequested -> requestStop(state, event)
            is StopConfirmed -> confirmStop(state, event)
            is WorkStateChanged -> changeWorkState(state, event)
            is RoundOpened -> openRound(state, event)
            is OpinionSubmitted -> submitOpinion(state, event)
            is RoundClosed -> closeRound(state, event, sequence)
            is DeliverableVersionSubmitted -> submitDeliverable(state, event, actor)
            is AcceptanceRecorded -> recordAcceptance(state, event, sequence)
            is IntegrityFaultRaised -> state.copy(
                integrityStatus = IntegrityStatus.RESTRICTED,
                faultCode = event.code
            )
            is IntegrityFaultCleared -> throw DomainViolation("IntegrityFault cannot be cleared by a normal domain event")
        }
        return next.copy(
            acceptedEvents = next.acceptedEvents + (event.eventId to (sequence to snapshotEvent(event))),
            lastSequence = sequence
        )
    }

    /**
     * 受理済み Event を immutable snapshot として保持するための正規化。
     *
     * RoundOpened.requiredReviewers は呼び出し側の MutableSet をそのまま保持すると、
     * append 成功後の外部変更で受理済み履歴と冪等判定が変わってしまう。
     * そのため入口で不変コピーへ置き換えた Event を保持する。
     * 等価性は集合の内容で判定されるため、同一内容のリトライは従来どおり冪等になる。
     */
    private fun snapshotEvent(event: DomainEvent): DomainEvent = when (event) {
        is RoundOpened -> event.copy(
            requiredReviewers = Collections.unmodifiableSet(LinkedHashSet(event.requiredReviewers))
        )
        else -> event
    }

    companion object {
        /** Rebuilds a fresh projection from persisted envelopes; corrupt history yields metadata only. */
        fun replay(
            members: Map<MemberId, MemberKind>,
            principalVerifier: PrincipalVerifier,
            accessPolicy: AccessPolicy,
            history: List<RecordedEvent>
        ): ReplayResult {
            // Replay 専用の WorkspaceCore を作って内部状態を直接書き換えるのではなく、
            // 空の CoreState から通常 append と同じ Reducer で candidate を積み上げる。
            // 途中で失敗した場合は、その時点までの state から metadata-only 診断だけを返す。
            val core = WorkspaceCore(members, principalVerifier, accessPolicy)
            var state = CoreState()
            for (recorded in history) {
                val fault = when {
                    recorded.sequence <= 0 || recorded.sourceId.isBlank() -> IntegrityFaultCode.MALFORMED_ENVELOPE
                    recorded.sequence != state.lastSequence + 1 -> IntegrityFaultCode.SEQUENCE_GAP_OR_REORDER
                    recorded.event.eventId in state.acceptedEvents -> IntegrityFaultCode.DUPLICATE_EVENT_ID
                    recorded.event.schemaVersion != 1 && !(recorded.event is RoundOpened && recorded.event.schemaVersion == 2) -> IntegrityFaultCode.UNKNOWN_SCHEMA
                    else -> null
                }
                if (fault != null) return ReplayResult.Restricted(core.diagnostic(state, fault))
                val actor = when (recorded.sourceKind) {
                    EventSourceKind.HUMAN -> PrincipalIdentity(MemberId(recorded.sourceId), PrincipalKind.HUMAN)
                    EventSourceKind.AI -> PrincipalIdentity(MemberId(recorded.sourceId), PrincipalKind.AI)
                    EventSourceKind.SYSTEM -> PrincipalIdentity(null, PrincipalKind.SYSTEM)
                }
                if (recorded.sourceKind != EventSourceKind.SYSTEM) {
                    val expected = if (recorded.sourceKind == EventSourceKind.HUMAN) MemberKind.HUMAN else MemberKind.AI
                    if (members[actor.memberId] != expected) {
                        return ReplayResult.Restricted(core.diagnostic(state, IntegrityFaultCode.SOURCE_ROLE_MISMATCH))
                    }
                }
                state = try {
                    core.reduce(state, recorded.sequence, recorded.event, actor)
                } catch (_: DomainViolation) {
                    return ReplayResult.Restricted(core.diagnostic(state, IntegrityFaultCode.INVALID_DOMAIN_TRANSITION))
                } catch (_: IllegalArgumentException) {
                    return ReplayResult.Restricted(core.diagnostic(state, IntegrityFaultCode.MALFORMED_ENVELOPE))
                }
                if (state.integrityStatus == IntegrityStatus.RESTRICTED) {
                    return ReplayResult.Restricted(core.diagnostic(state, state.faultCode ?: IntegrityFaultCode.EXPLICIT_FAULT))
                }
            }
            return ReplayResult.Healthy(
                WorkspaceCore(members, principalVerifier, accessPolicy, state)
            )
        }
    }

    private fun diagnostic(state: CoreState, code: IntegrityFaultCode) =
        RestrictedDiagnostic(IntegrityStatus.RESTRICTED, code, state.lastSequence, state.acceptedEvents.size)

    private fun createWork(state: CoreState, e: WorkCreated): CoreState {
        if (e.workId in state.works) throw DomainViolation("work already exists")
        return state.copy(works = state.works + (e.workId to WorkAggregate()))
    }

    private fun completeWork(state: CoreState, e: WorkCompleted): CoreState {
        val work = state.works[e.workId] ?: throw DomainViolation("unknown work")
        if (work.terminalEventSeen) throw DomainViolation("work already has a terminal event")
        val next = work.copy(
            state = WorkState.COMPLETED,
            terminalEventSeen = true,
            contradictoryStopRequests = work.contradictoryStopRequests + work.stopRequests
        )
        return state.copy(works = state.works + (e.workId to next))
    }

    private fun requestStop(state: CoreState, e: StopRequested): CoreState {
        val work = state.works[e.workId] ?: throw DomainViolation("unknown work")
        if (work.terminalEventSeen) throw DomainViolation("cannot request stop for terminal work")
        if (e.stopRequestId in work.stopRequests) throw DomainViolation("stop request already exists")
        // A request is intent only; it never changes WorkState.
        val next = work.copy(stopRequests = work.stopRequests + e.stopRequestId)
        return state.copy(works = state.works + (e.workId to next))
    }

    private fun confirmStop(state: CoreState, e: StopConfirmed): CoreState {
        val work = state.works[e.workId] ?: throw DomainViolation("unknown work")
        if (e.stopRequestId in work.stopConfirmations) throw DomainViolation("stop confirmation already exists")
        val next = work.copy(
            stopConfirmations = work.stopConfirmations + e.stopRequestId,
            contradictoryStopRequests = if (work.state == WorkState.COMPLETED) {
                work.contradictoryStopRequests + e.stopRequestId
            } else {
                work.contradictoryStopRequests
            }
        )
        return state.copy(works = state.works + (e.workId to next))
    }

    private fun changeWorkState(state: CoreState, e: WorkStateChanged): CoreState {
        val work = state.works[e.workId] ?: throw DomainViolation("unknown work")
        if (e.state == WorkState.ACTIVE && work.terminalEventSeen) throw DomainViolation("terminal work cannot return to ACTIVE")
        if (e.state != WorkState.ACTIVE && work.terminalEventSeen) {
            throw DomainViolation("work already has a terminal event")
        }
        var next = work.copy(
            state = e.state,
            terminalEventSeen = work.terminalEventSeen || e.state != WorkState.ACTIVE,
            contradictoryStopRequests = if (e.state == WorkState.COMPLETED) {
                work.contradictoryStopRequests + work.stopRequests
            } else {
                work.contradictoryStopRequests
            }
        )
        if (e.stopRequestId != null) {
            next = if (e.state == WorkState.INTERRUPTED) {
                next.copy(interruptionObservations = next.interruptionObservations + e.stopRequestId)
            } else {
                next.copy(contradictoryStopRequests = next.contradictoryStopRequests + e.stopRequestId)
            }
        }
        return state.copy(works = state.works + (e.workId to next))
    }

    private fun workViews(state: CoreState): List<WorkView> = state.works.map { (id, work) ->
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

    private fun openRound(state: CoreState, e: RoundOpened): CoreState {
        if (e.schemaVersion == 1 &&
            (e.purpose != RoundPurpose.DISCUSSION || e.deliverableId != null || e.versionId != null)) {
            throw DomainViolation("RoundOpened schema v1 is Discussion-only")
        }
        if (e.roundId in state.rounds) throw DomainViolation("round already exists")
        if (e.requiredReviewers.isEmpty() || !members.keys.containsAll(e.requiredReviewers)) {
            throw DomainViolation("invalid required reviewer set")
        }
        when (e.purpose) {
            RoundPurpose.DISCUSSION -> if (e.deliverableId != null || e.versionId != null) {
                throw DomainViolation("discussion round cannot target a deliverable")
            }
            RoundPurpose.DELIVERABLE_REVIEW -> {
                if (e.deliverableId == null || e.versionId == null) {
                    throw DomainViolation("deliverable review round requires one target version")
                }
                if ((e.deliverableId to e.versionId) !in state.deliverables) {
                    throw DomainViolation("round target version must already exist")
                }
            }
        }
        // projection 側も呼び出し側 MutableSet の参照を保持しないよう不変コピーにする。
        val required = Collections.unmodifiableSet(LinkedHashSet(e.requiredReviewers))
        val round = RoundState(required, e.purpose, e.deliverableId, e.versionId)
        return state.copy(rounds = state.rounds + (e.roundId to round))
    }

    private fun submitOpinion(state: CoreState, e: OpinionSubmitted): CoreState {
        val round = state.rounds[e.roundId] ?: throw DomainViolation("unknown round")
        if (round.closure != null) throw DomainViolation("round is closed")
        if (e.reviewerId !in round.required) throw DomainViolation("reviewer is not required")
        if (e.reviewerId in round.opinions) throw DomainViolation("opinion already submitted")
        val next = round.copy(opinions = round.opinions + (e.reviewerId to e.evidence))
        return state.copy(rounds = state.rounds + (e.roundId to next))
    }

    private fun closeRound(state: CoreState, e: RoundClosed, sequence: Long): CoreState {
        val round = state.rounds[e.roundId] ?: throw DomainViolation("unknown round")
        if (round.closure != null) throw DomainViolation("round already closed")
        if (e.closure == RoundClosure.COMPLETE && round.opinions.keys != round.required) {
            throw DomainViolation("complete round requires every reviewer")
        }
        // 独立レビュー要件（ユーザー確定 2026-12-19）：DELIVERABLE_REVIEW の正常 COMPLETE には、
        // 提出者とは異なる AI member の Opinion が最低1件必要。自己レビューと Human-only は数えない。
        // append と Replay は同じ Reducer を通るため、この判定は両経路で同一に適用される。
        // DISCUSSION Round には適用しない。Acceptance の Human-only 判定は recordAcceptance 側で維持する。
        val hasIndependentAiReview = if (round.purpose == RoundPurpose.DELIVERABLE_REVIEW) {
            val deliverableId = round.deliverableId
                ?: throw DomainViolation("deliverable review round requires one target version")
            val versionId = round.versionId
                ?: throw DomainViolation("deliverable review round requires one target version")
            val submitter = state.deliverableSubmitters[deliverableId to versionId]
                ?: throw DomainViolation("deliverable review round target submitter is unknown")
            round.opinions.keys.any { reviewer -> reviewer != submitter && members[reviewer] == MemberKind.AI }
        } else {
            true
        }
        if (e.closure == RoundClosure.COMPLETE && !hasIndependentAiReview) {
            throw DomainViolation("complete deliverable review requires an independent AI reviewer")
        }
        // 全員提出済みでも独立 AI レビューが無い場合は COMPLETE にできないため、
        // INCOMPLETE として履歴を保持できるようにする（Acceptance には進めない）。
        if (e.closure == RoundClosure.INCOMPLETE && round.opinions.keys == round.required && hasIndependentAiReview) {
            throw DomainViolation("fully submitted round must close complete")
        }
        val next = round.copy(
            closure = e.closure,
            completedSequence = if (e.closure == RoundClosure.COMPLETE) sequence else round.completedSequence
        )
        return state.copy(rounds = state.rounds + (e.roundId to next))
    }

    private fun submitDeliverable(state: CoreState, e: DeliverableVersionSubmitted, actor: PrincipalIdentity): CoreState {
        val key = e.deliverableId to e.versionId
        if (key in state.deliverables) throw DomainViolation("deliverable version is immutable")
        val submitter = actor.memberId ?: throw DomainViolation("deliverable submitter must be a member")
        // Deliverable 本体と submitter provenance は同じ candidate で一括公開する。
        return state.copy(
            deliverables = state.deliverables + (key to DeliverableVersion(e.deliverableId, e.versionId, e.evidence)),
            deliverableSubmitters = state.deliverableSubmitters + (key to submitter)
        )
    }

    private fun recordAcceptance(state: CoreState, e: AcceptanceRecorded, sequence: Long): CoreState {
        val round = state.rounds[e.roundId] ?: throw DomainViolation("unknown round")
        if (round.closure != RoundClosure.COMPLETE) throw DomainViolation("acceptance requires a complete review round")
        if (round.purpose != RoundPurpose.DELIVERABLE_REVIEW ||
            round.deliverableId != e.record.deliverableId || round.versionId != e.record.versionId) {
            throw DomainViolation("acceptance target does not match the round target")
        }
        if (members[e.record.actorId] != MemberKind.HUMAN) throw DomainViolation("only a human member may record acceptance")
        val version = state.deliverables[e.record.deliverableId to e.record.versionId]
            ?: throw DomainViolation("unknown deliverable version")
        if (!version.evidence.sha256.equals(e.record.contentHash, ignoreCase = true)) {
            throw DomainViolation("acceptance contentHash mismatch")
        }
        val prior = state.acceptanceHistory.filter {
            it.record.deliverableId == e.record.deliverableId && it.record.versionId == e.record.versionId
        }
        val decisions = prior.filter { it.record.kind != AcceptanceKind.ADDITIONAL }
        when (e.record.kind) {
            AcceptanceKind.INITIAL -> {
                if (decisions.isNotEmpty()) throw DomainViolation("initial decision already exists")
                if (e.record.decision == AcceptanceDecision.WITHDRAWN) {
                    throw DomainViolation("initial decision cannot be a withdrawal")
                }
            }
            AcceptanceKind.RECHECK_REPLACEMENT -> {
                if (decisions.isEmpty()) throw DomainViolation("replacement requires a prior decision")
                if (decisions.any { it.roundId == e.roundId }) {
                    throw DomainViolation("replacement requires a distinct review round")
                }
                val priorDecisionSequence = decisions.last().sequence
                val completedSequence = round.completedSequence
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
                if (e.record.decision == AcceptanceDecision.WITHDRAWN) {
                    throw DomainViolation("additional record cannot withdraw a decision")
                }
            }
        }
        return state.copy(
            acceptanceHistory = state.acceptanceHistory + AcceptanceEntry(e.roundId, e.record, sequence)
        )
    }

    private fun effectiveAcceptanceRecords(state: CoreState) =
        state.acceptanceHistory
            .groupBy { it.record.deliverableId to it.record.versionId }
            .values
            .mapNotNull { history -> history.lastOrNull { it.record.kind != AcceptanceKind.ADDITIONAL }?.record }
}
