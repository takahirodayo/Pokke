package jp.pokke.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorkspaceCoreTest {
    private val human = MemberId("human")
    private val ai = MemberId("ai")
    private val ai2 = MemberId("ai2")
    private val hash = "a".repeat(64)
    private val otherHash = "b".repeat(64)
    private val humanPrincipal = PrincipalToken("human-session")
    private val aiPrincipal = PrincipalToken("ai-session")
    private val ai2Principal = PrincipalToken("ai2-session")
    private val systemPrincipal = PrincipalToken("system-session")
    private val allowAllTestPolicy = object : AccessPolicy {
        override fun canReadWork(memberId: MemberId, workId: WorkId) = true
        override fun canReadDeliverable(memberId: MemberId, deliverableId: DeliverableId) = true
        override fun canReadRound(memberId: MemberId, roundId: RoundId) = true
        override fun canReadAcceptance(memberId: MemberId, record: AcceptanceRecord) = true
        override fun canReadContext(memberId: MemberId, contextRef: BodyRef) = true
    }
    private val verifier = PrincipalVerifier { token ->
        when (token) {
            humanPrincipal -> PrincipalIdentity(human, PrincipalKind.HUMAN)
            aiPrincipal -> PrincipalIdentity(ai, PrincipalKind.AI)
            ai2Principal -> PrincipalIdentity(ai2, PrincipalKind.AI)
            systemPrincipal -> PrincipalIdentity(null, PrincipalKind.SYSTEM)
            else -> null
        }
    }
    private fun core(policy: AccessPolicy = allowAllTestPolicy) =
        WorkspaceCore(mapOf(human to MemberKind.HUMAN, ai to MemberKind.AI, ai2 to MemberKind.AI), verifier, policy)
    private fun append(c: WorkspaceCore, sequence: Long, event: DomainEvent, principal: PrincipalToken = humanPrincipal) =
        c.append(sequence, principal, event)
    private fun ref(name: String, digest: String = hash) = EvidenceRef(BodyRef(name), digest, 10, "text/plain")

    @Test fun dp05_private_until_all_submit() {
        val c = core()
        append(c,1, RoundOpened(EventId("e1"), roundId = RoundId("r1"), requiredReviewers = setOf(human, ai)))
        append(c,2, OpinionSubmitted(EventId("e2"), roundId = RoundId("r1"), reviewerId = ai, evidence = ref("ai-opinion")), aiPrincipal)
        val hv = c.viewFor(humanPrincipal).rounds.single()
        val av = c.viewFor(aiPrincipal).rounds.single()
        assertNull(hv.ownOpinion)
        assertTrue(hv.visibleOpinions.isEmpty())
        assertEquals(ref("ai-opinion"), av.ownOpinion)
        assertTrue(av.visibleOpinions.isEmpty())
    }

    @Test fun dp05_visible_after_complete_closure() {
        val c = core()
        append(c,1, RoundOpened(EventId("e1"), roundId = RoundId("r1"), requiredReviewers = setOf(human, ai)))
        append(c,2, OpinionSubmitted(EventId("e2"), roundId = RoundId("r1"), reviewerId = ai, evidence = ref("ai-opinion")), aiPrincipal)
        append(c,3, OpinionSubmitted(EventId("e3"), roundId = RoundId("r1"), reviewerId = human, evidence = ref("human-opinion", otherHash)))
        append(c,4, RoundClosed(EventId("e4"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE))
        assertEquals(2, c.viewFor(humanPrincipal).rounds.single().visibleOpinions.size)
        assertEquals("text/plain", c.viewFor(humanPrincipal).rounds.single().visibleOpinions.getValue(ai).mediaType)
        assertEquals(10L, c.viewFor(humanPrincipal).rounds.single().visibleOpinions.getValue(ai).byteLength)
        assertEquals(RoundPurpose.DISCUSSION, c.viewFor(humanPrincipal).rounds.single().purpose)
        assertNull(c.viewFor(humanPrincipal).rounds.single().deliverableId)
    }


    @Test fun dp05_incomplete_closed_round_never_discloses_other_opinions() {
        val c = core()
        append(c, 1, RoundOpened(EventId("e1"), roundId = RoundId("r1"), requiredReviewers = setOf(human, ai)))
        append(c, 2, OpinionSubmitted(EventId("e2"), roundId = RoundId("r1"), reviewerId = ai, evidence = ref("ai-opinion")), aiPrincipal)
        append(c, 3, RoundClosed(EventId("e3"), roundId = RoundId("r1"), closure = RoundClosure.INCOMPLETE))
        val humanView = c.viewFor(humanPrincipal).rounds.single()
        val aiView = c.viewFor(aiPrincipal).rounds.single()
        assertTrue(humanView.visibleOpinions.isEmpty())
        assertNull(humanView.ownOpinion)
        assertTrue(aiView.visibleOpinions.isEmpty())
        assertEquals(ref("ai-opinion"), aiView.ownOpinion)
    }

    @Test fun authenticated_actor_cannot_submit_opinion_for_another_member() {
        val c = core()
        append(c, 1, RoundOpened(EventId("e1"), roundId = RoundId("r1"), requiredReviewers = setOf(human, ai)))
        assertFailsWith<DomainViolation> {
            append(c, 2, OpinionSubmitted(EventId("e2"), roundId = RoundId("r1"), reviewerId = human, evidence = ref("forged")), aiPrincipal)
        }
    }

    @Test fun dp01_work_completed_is_not_acceptance() {
        val c = core()
        append(c, 1, WorkCreated(EventId("e1"), workId = WorkId("w1")))
        append(c, 2, WorkCompleted(EventId("e2"), workId = WorkId("w1")))
        val view = c.viewFor(humanPrincipal)
        assertEquals(WorkState.COMPLETED, view.works.single().state)
        assertTrue(view.effectiveAcceptances.isEmpty())
    }

    @Test fun dp03_acceptance_is_not_inherited_by_next_deliverable_version() {
        val c = core()
        append(c, 1, DeliverableVersionSubmitted(EventId("e1"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("v1")))
        append(c, 2, RoundOpened(EventId("e2"), roundId = RoundId("r1"), requiredReviewers = setOf(ai), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("v1")))
        append(c, 3, OpinionSubmitted(EventId("e3"), roundId = RoundId("r1"), reviewerId = ai, evidence = ref("opinion")), aiPrincipal)
        append(c, 4, RoundClosed(EventId("e4"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE))
        append(c, 5, AcceptanceRecorded(EventId("e5"), roundId = RoundId("r1"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.INITIAL, AcceptanceDecision.ACCEPTED, null)))
        append(c, 6, DeliverableVersionSubmitted(EventId("e6"), deliverableId = DeliverableId("d1"), versionId = VersionId("v2"), evidence = ref("v2", otherHash)))
        val acceptances = c.viewFor(humanPrincipal).effectiveAcceptances
        assertEquals(1, acceptances.size)
        assertEquals(VersionId("v1"), acceptances.single().versionId)
    }

    @Test fun dp06_stop_requested_does_not_change_work_state() {
        val c = core()
        append(c, 1, WorkCreated(EventId("e1"), workId = WorkId("w1")))
        append(c, 2, StopRequested(EventId("e2"), workId = WorkId("w1"), stopRequestId = StopRequestId("s1")))
        val work = c.viewFor(humanPrincipal).works.single()
        assertEquals(WorkState.ACTIVE, work.state)
        assertEquals(StopResolution.REQUESTED, work.stopRequests.single().resolution)
    }

    @Test fun dp07_stop_confirmation_and_interruption_observation_are_order_independent() {
        fun run(events: List<Pair<PrincipalToken, DomainEvent>>): WorkView {
            val c = core()
            events.forEachIndexed { index, pair -> append(c, index + 1L, pair.second, pair.first) }
            return c.viewFor(humanPrincipal).works.single()
        }
        val created = humanPrincipal to WorkCreated(EventId("e1"), workId = WorkId("w1"))
        val requested = humanPrincipal to StopRequested(EventId("e2"), workId = WorkId("w1"), stopRequestId = StopRequestId("s1"))
        val confirmed = systemPrincipal to StopConfirmed(EventId("e3"), workId = WorkId("w1"), stopRequestId = StopRequestId("s1"))
        val interrupted = systemPrincipal to WorkStateChanged(EventId("e4"), workId = WorkId("w1"), state = WorkState.INTERRUPTED, stopRequestId = StopRequestId("s1"))
        val first = run(listOf(created, requested, confirmed, interrupted))
        val reversed = run(listOf(created, requested, interrupted, confirmed))
        assertEquals(WorkState.INTERRUPTED, first.state)
        assertEquals(StopResolution.CONFIRMED, first.stopRequests.single().resolution)
        assertEquals(first, reversed)
    }

    @Test fun dp07_missing_stop_confirmation_or_state_observation_stays_incomplete() {
        val missingConfirmation = core()
        append(missingConfirmation, 1, WorkCreated(EventId("e1"), workId = WorkId("w1")))
        append(missingConfirmation, 2, StopRequested(EventId("e2"), workId = WorkId("w1"), stopRequestId = StopRequestId("s1")))
        append(missingConfirmation, 3, WorkStateChanged(EventId("e3"), workId = WorkId("w1"), state = WorkState.INTERRUPTED, stopRequestId = StopRequestId("s1")), systemPrincipal)
        assertEquals(StopResolution.INCOMPLETE, missingConfirmation.viewFor(humanPrincipal).works.single().stopRequests.single().resolution)

        val missingObservation = core()
        append(missingObservation, 1, WorkCreated(EventId("e1"), workId = WorkId("w1")))
        append(missingObservation, 2, StopRequested(EventId("e2"), workId = WorkId("w1"), stopRequestId = StopRequestId("s1")))
        append(missingObservation, 3, StopConfirmed(EventId("e3"), workId = WorkId("w1"), stopRequestId = StopRequestId("s1")), systemPrincipal)
        assertEquals(StopResolution.INCOMPLETE, missingObservation.viewFor(humanPrincipal).works.single().stopRequests.single().resolution)
    }


    @Test fun dp07_work_completion_does_not_imply_stop_confirmation() {
        val c = core()
        append(c, 1, WorkCreated(EventId("e1"), workId = WorkId("w1")))
        append(c, 2, StopRequested(EventId("e2"), workId = WorkId("w1"), stopRequestId = StopRequestId("s1")))
        append(c, 3, WorkCompleted(EventId("e3"), workId = WorkId("w1")))
        val work = c.viewFor(humanPrincipal).works.single()
        assertEquals(WorkState.COMPLETED, work.state)
        assertEquals(StopResolution.CONTRADICTORY, work.stopRequests.single().resolution)
    }

    @Test fun dp08_same_event_sequence_rebuilds_identical_projection() {
        val events = listOf(
            humanPrincipal to WorkCreated(EventId("e1"), workId = WorkId("w1")),
            humanPrincipal to RoundOpened(EventId("e2"), roundId = RoundId("r1"), requiredReviewers = setOf(human, ai)),
            aiPrincipal to OpinionSubmitted(EventId("e3"), roundId = RoundId("r1"), reviewerId = ai, evidence = ref("ai-opinion")),
            humanPrincipal to OpinionSubmitted(EventId("e4"), roundId = RoundId("r1"), reviewerId = human, evidence = ref("human-opinion", otherHash)),
            humanPrincipal to RoundClosed(EventId("e5"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE)
        )
        fun rebuild(): WorkspaceCore {
            val c = core()
            events.forEachIndexed { index, pair -> append(c, index + 1L, pair.second, pair.first) }
            return c
        }
        assertEquals(rebuild().viewFor(humanPrincipal), rebuild().viewFor(humanPrincipal))
    }

    @Test fun command_second_terminal_event_rejects_without_restricting() {
        val c = core()
        append(c, 1, WorkCreated(EventId("e1"), workId = WorkId("w1")))
        append(c, 2, WorkCompleted(EventId("e2"), workId = WorkId("w1")))
        assertFailsWith<DomainViolation> {
            append(c, 3, WorkStateChanged(EventId("e3"), workId = WorkId("w1"), state = WorkState.INTERRUPTED), systemPrincipal)
        }
        assertEquals(IntegrityStatus.HEALTHY, c.viewFor(humanPrincipal).integrityStatus)
        append(c, 3, WorkCreated(EventId("e4"), workId = WorkId("w2")))
        assertEquals(2, c.viewFor(humanPrincipal).works.size)
    }

    @Test fun dp10_invalid_evidence_payload_is_rejected_at_construction() {
        assertFailsWith<IllegalArgumentException> {
            EvidenceRef(BodyRef("bad"), "not-a-sha256", 10, "text/plain")
        }
        assertFailsWith<IllegalArgumentException> {
            EvidenceRef(BodyRef("bad"), hash, -1, "text/plain")
        }
    }


    @Test fun command_reverse_sequence_rejects_without_restricting() {
        val c = core()
        append(c, 1, WorkCreated(EventId("e1"), workId = WorkId("w1")))
        assertFailsWith<DomainViolation> {
            append(c, 1, WorkCompleted(EventId("e2"), workId = WorkId("w1")))
        }
        assertEquals(IntegrityStatus.HEALTHY, c.viewFor(humanPrincipal).integrityStatus)
        append(c, 2, WorkCompleted(EventId("e2"), workId = WorkId("w1")))
        assertEquals(WorkState.COMPLETED, c.viewFor(humanPrincipal).works.single().state)
    }

    @Test fun dp10_undefined_round_transition_is_rejected() {
        val c = core()
        append(c, 1, RoundOpened(EventId("e1"), roundId = RoundId("r1"), requiredReviewers = setOf(human)))
        append(c, 2, OpinionSubmitted(EventId("e2"), roundId = RoundId("r1"), reviewerId = human, evidence = ref("opinion")))
        append(c, 3, RoundClosed(EventId("e3"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE))
        assertFailsWith<DomainViolation> {
            append(c, 4, OpinionSubmitted(EventId("e4"), roundId = RoundId("r1"), reviewerId = human, evidence = ref("late-opinion")))
        }
    }

    @Test fun dp13_withdrawal_is_an_append_only_replacement() {
        val c = core()
        append(c, 1, DeliverableVersionSubmitted(EventId("e1"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("v1")))
        append(c, 2, RoundOpened(EventId("e2"), roundId = RoundId("r1"), requiredReviewers = setOf(ai), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("v1")))
        append(c, 3, OpinionSubmitted(EventId("e3"), roundId = RoundId("r1"), reviewerId = ai, evidence = ref("opinion")), aiPrincipal)
        append(c, 4, RoundClosed(EventId("e4"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE))
        append(c, 5, AcceptanceRecorded(EventId("e5"), roundId = RoundId("r1"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.INITIAL, AcceptanceDecision.ACCEPTED, null)))
        append(c, 6, RoundOpened(EventId("e6"), roundId = RoundId("r2"), requiredReviewers = setOf(ai), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("v1")))
        append(c, 7, OpinionSubmitted(EventId("e7"), roundId = RoundId("r2"), reviewerId = ai, evidence = ref("opinion2")), aiPrincipal)
        append(c, 8, RoundClosed(EventId("e8"), roundId = RoundId("r2"), closure = RoundClosure.COMPLETE))
        append(c, 9, AcceptanceRecorded(EventId("e9"), roundId = RoundId("r2"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.RECHECK_REPLACEMENT, AcceptanceDecision.WITHDRAWN, BodyRef("withdrawal-reason"))))
        assertEquals(AcceptanceDecision.WITHDRAWN, c.viewFor(humanPrincipal).effectiveAcceptances.single().decision)
    }

    @Test fun dp02_distinct_deliverable_versions_coexist_immutably() {
        val c = core()
        append(c,1, DeliverableVersionSubmitted(EventId("e1"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("body-v1")))
        append(c,2, DeliverableVersionSubmitted(EventId("e2"), deliverableId = DeliverableId("d1"), versionId = VersionId("v2"), evidence = ref("body-v2", otherHash)))
        assertEquals(setOf(VersionId("v1"), VersionId("v2")), c.viewFor(humanPrincipal).deliverables.map { it.versionId }.toSet())
        assertFailsWith<DomainViolation> {
            append(c,3, DeliverableVersionSubmitted(EventId("e3"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("replacement")))
        }
        assertEquals(setOf(VersionId("v1"), VersionId("v2")), c.viewFor(humanPrincipal).deliverables.map { it.versionId }.toSet())
    }

    @Test fun dp04_complete_round_requires_every_required_reviewer() {
        val c = core()
        append(c,1, RoundOpened(EventId("e1"), roundId = RoundId("r1"), requiredReviewers = setOf(human, ai)))
        append(c,2, OpinionSubmitted(EventId("e2"), roundId = RoundId("r1"), reviewerId = human, evidence = ref("human-opinion")), humanPrincipal)
        assertFailsWith<DomainViolation> {
            append(c,3, RoundClosed(EventId("e3"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE), humanPrincipal)
        }
        assertEquals(IntegrityStatus.HEALTHY, c.viewFor(humanPrincipal).integrityStatus)
        append(c,3, OpinionSubmitted(EventId("e3-ai"), roundId = RoundId("r1"), reviewerId = ai, evidence = ref("ai-opinion")), aiPrincipal)
        append(c,4, RoundClosed(EventId("e4"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE), humanPrincipal)
        assertEquals(2, c.viewFor(humanPrincipal).rounds.single().visibleOpinions.size)
    }

    @Test fun dp14_incomplete_round_cannot_accept() {
        val c = core()
        append(c,1, RoundOpened(EventId("e1"), roundId = RoundId("r1"), requiredReviewers = setOf(human, ai)))
        append(c,2, OpinionSubmitted(EventId("e2"), roundId = RoundId("r1"), reviewerId = human, evidence = ref("human-opinion")))
        assertFailsWith<DomainViolation> {
            append(c,3, RoundClosed(EventId("e3"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE))
        }
        append(c,3, RoundClosed(EventId("e3b"), roundId = RoundId("r1"), closure = RoundClosure.INCOMPLETE))
        assertEquals(RoundClosure.INCOMPLETE, c.viewFor(humanPrincipal).rounds.single().closure)
        assertTrue(c.viewFor(humanPrincipal).rounds.single().visibleOpinions.isEmpty())
        append(c,4, DeliverableVersionSubmitted(EventId("e4"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("body")))
        assertFailsWith<DomainViolation> {
            append(c,5, AcceptanceRecorded(EventId("e5"), roundId = RoundId("r1"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.INITIAL, AcceptanceDecision.ACCEPTED, null)), humanPrincipal)
        }
    }

    @Test fun dp15_acceptance_bound_to_content_hash() {
        val c = core()
        append(c,1, DeliverableVersionSubmitted(EventId("e1"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("body")))
        append(c,2, RoundOpened(EventId("e2"), roundId = RoundId("r1"), requiredReviewers = setOf(ai), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("v1")))
        val roundView = c.viewFor(humanPrincipal).rounds.single()
        assertEquals(RoundPurpose.DELIVERABLE_REVIEW, roundView.purpose)
        assertEquals(DeliverableId("d1"), roundView.deliverableId)
        assertEquals(VersionId("v1"), roundView.versionId)
        append(c,3, OpinionSubmitted(EventId("e3"), roundId = RoundId("r1"), reviewerId = ai, evidence = ref("opinion")), aiPrincipal)
        append(c,4, RoundClosed(EventId("e4"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE))
        assertFailsWith<DomainViolation> {
            append(c,5, AcceptanceRecorded(EventId("e5"), roundId = RoundId("r1"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), otherHash, AcceptanceKind.INITIAL, AcceptanceDecision.ACCEPTED, null)))
        }
    }

    @Test fun dp13_recheck_replaces_effective_decision_and_additional_does_not() {
        val c = core()
        append(c,1, DeliverableVersionSubmitted(EventId("e1"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("body")))
        append(c,2, RoundOpened(EventId("e2"), roundId = RoundId("r1"), requiredReviewers = setOf(ai), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("v1")))
        append(c,3, OpinionSubmitted(EventId("e3"), roundId = RoundId("r1"), reviewerId = ai, evidence = ref("opinion1")), aiPrincipal)
        append(c,4, RoundClosed(EventId("e4"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE))
        append(c,5, AcceptanceRecorded(EventId("e5"), roundId = RoundId("r1"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.INITIAL, AcceptanceDecision.ACCEPTED, BodyRef("acceptance-reason"))))
        assertFailsWith<DomainViolation> {
            append(c,6, AcceptanceRecorded(EventId("e6-same-round"), roundId = RoundId("r1"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.RECHECK_REPLACEMENT, AcceptanceDecision.REJECTED, null)))
        }
        append(c,6, RoundOpened(EventId("e6"), roundId = RoundId("r2"), requiredReviewers = setOf(ai), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("v1")))
        append(c,7, OpinionSubmitted(EventId("e7"), roundId = RoundId("r2"), reviewerId = ai, evidence = ref("opinion2")), aiPrincipal)
        append(c,8, RoundClosed(EventId("e8"), roundId = RoundId("r2"), closure = RoundClosure.COMPLETE))
        append(c,9, AcceptanceRecorded(EventId("e9"), roundId = RoundId("r2"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.RECHECK_REPLACEMENT, AcceptanceDecision.REJECTED, null)))
        assertEquals(AcceptanceDecision.REJECTED, c.viewFor(humanPrincipal).effectiveAcceptances.single().decision)
        append(c,10, AcceptanceRecorded(EventId("e10"), roundId = RoundId("r2"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.ADDITIONAL, AcceptanceDecision.ACCEPTED, null)))
        assertEquals(AcceptanceDecision.REJECTED, c.viewFor(humanPrincipal).effectiveAcceptances.single().decision)
    }


    @Test fun restricted_diagnostic_is_unavailable_while_healthy() {
        assertFailsWith<DomainViolation> { core().restrictedDiagnostic(systemPrincipal) }
    }

    @Test fun command_sequence_rejection_is_atomic_and_does_not_restrict() {
        val c = core()
        assertFailsWith<DomainViolation> {
            append(c,2, RoundOpened(EventId("e2"), roundId = RoundId("r1"), requiredReviewers = setOf(human)))
        }
        assertEquals(IntegrityStatus.HEALTHY, c.viewFor(humanPrincipal).integrityStatus)
        assertTrue(c.viewFor(humanPrincipal).rounds.isEmpty())
        append(c,1, RoundOpened(EventId("e1"), roundId = RoundId("r1"), requiredReviewers = setOf(human)))
        assertEquals(RoundId("r1"), c.viewFor(humanPrincipal).rounds.single().roundId)
    }

    @Test fun command_unknown_schema_rejects_without_restricting_or_consuming_sequence() {
        val c = core()
        assertFailsWith<DomainViolation> {
            append(c,1, RoundOpened(EventId("e1"), schemaVersion = 99, roundId = RoundId("r1"), requiredReviewers = setOf(human)))
        }
        assertEquals(IntegrityStatus.HEALTHY, c.viewFor(humanPrincipal).integrityStatus)
        append(c,1, RoundOpened(EventId("e1b"), roundId = RoundId("r1"), requiredReviewers = setOf(human)))
        assertEquals(1, c.viewFor(humanPrincipal).rounds.size)
    }

    @Test fun acceptance_is_human_only() {
        val c = core()
        append(c,1, DeliverableVersionSubmitted(EventId("e1"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("body")))
        append(c,2, RoundOpened(EventId("e2"), roundId = RoundId("r1"), requiredReviewers = setOf(ai), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("v1")))
        append(c,3, OpinionSubmitted(EventId("e3"), roundId = RoundId("r1"), reviewerId = ai, evidence = ref("opinion")), aiPrincipal)
        append(c,4, RoundClosed(EventId("e4"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE))
        assertFailsWith<DomainViolation> {
            append(c,5, AcceptanceRecorded(EventId("e5"), roundId = RoundId("r1"), record = AcceptanceRecord(ai, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.INITIAL, AcceptanceDecision.ACCEPTED, null)), aiPrincipal)
        }
    }

    @Test fun inv6_trace_event_contract_has_no_body_fields() {
        val forbidden = setOf("body", "content", "text", "rawPayload", "attachment")
        val eventTypes = listOf(WorkCreated::class.java, WorkCompleted::class.java, StopRequested::class.java, StopConfirmed::class.java, WorkStateChanged::class.java, RoundOpened::class.java, OpinionSubmitted::class.java, RoundClosed::class.java, DeliverableVersionSubmitted::class.java, AcceptanceRecorded::class.java, IntegrityFaultRaised::class.java, IntegrityFaultCleared::class.java)
        assertTrue(eventTypes.flatMap { it.declaredFields.toList() }.none { it.name in forbidden })
    }

    @Test fun system_principal_cannot_append_member_command_events() {
        val c = core()
        assertFailsWith<DomainViolation> {
            append(c, 1, WorkCreated(EventId("sys-work"), workId = WorkId("w-system")), systemPrincipal)
        }
        assertTrue(c.viewFor(humanPrincipal).works.isEmpty())
    }

    @Test fun member_principals_cannot_raise_system_integrity_fault() {
        val c = core()
        assertFailsWith<DomainViolation> {
            append(c, 1, IntegrityFaultRaised(EventId("human-fault"), code = IntegrityFaultCode.EXPLICIT_FAULT), humanPrincipal)
        }
        assertFailsWith<DomainViolation> { c.restrictedDiagnostic(systemPrincipal) }
    }

    @Test fun restricted_diagnostic_requires_authenticated_system_principal() {
        val c = core()
        append(c, 1, IntegrityFaultRaised(EventId("e1"), code = IntegrityFaultCode.EXPLICIT_FAULT), systemPrincipal)
        assertFailsWith<DomainViolation> { c.restrictedDiagnostic(humanPrincipal) }
        assertFailsWith<DomainViolation> { c.restrictedDiagnostic(aiPrincipal) }
        assertFailsWith<DomainViolation> { c.restrictedDiagnostic(PrincipalToken("unknown")) }
        assertEquals(IntegrityStatus.RESTRICTED, c.restrictedDiagnostic(systemPrincipal).status)
    }

    @Test fun integrity_fault_exposes_only_restricted_metadata() {
        val c = core()
        append(c,1, IntegrityFaultRaised(EventId("e1"), code = IntegrityFaultCode.EXPLICIT_FAULT), systemPrincipal)
        val diagnostic = c.restrictedDiagnostic(systemPrincipal)
        assertEquals(IntegrityStatus.RESTRICTED, diagnostic.status)
        assertEquals(IntegrityFaultCode.EXPLICIT_FAULT, diagnostic.faultCode)
        assertFailsWith<DomainViolation> { c.viewFor(humanPrincipal) }
        assertFailsWith<DomainViolation> {
            append(c,2, RoundOpened(EventId("e2"), roundId = RoundId("r1"), requiredReviewers = setOf(human)))
        }
    }

    @Test fun dp05_unverified_principal_cannot_select_another_member_view() {
        val c = core()
        assertFailsWith<DomainViolation> { c.viewFor(PrincipalToken("forged-human-id")) }
    }


    @Test fun dp05_access_policy_hides_unshared_resource_existence() {
        val restrictive = object : AccessPolicy {
            override fun canReadWork(memberId: MemberId, workId: WorkId) = memberId == human
            override fun canReadDeliverable(memberId: MemberId, deliverableId: DeliverableId) = memberId == human
            override fun canReadRound(memberId: MemberId, roundId: RoundId) = memberId == human
            override fun canReadAcceptance(memberId: MemberId, record: AcceptanceRecord) = memberId == human
            override fun canReadContext(memberId: MemberId, contextRef: BodyRef) = memberId == human
        }
        val c = core(restrictive)
        append(c,1, WorkCreated(EventId("e1"), workId = WorkId("w1")))
        append(c,2, RoundOpened(EventId("e2"), roundId = RoundId("r1"), requiredReviewers = setOf(human, ai)))
        append(c,3, DeliverableVersionSubmitted(EventId("e3"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("private")))
        val aiView = c.viewFor(aiPrincipal)
        assertTrue(aiView.works.isEmpty())
        assertTrue(aiView.rounds.isEmpty())
        assertTrue(aiView.deliverables.isEmpty())
        assertTrue(aiView.effectiveAcceptances.isEmpty())
    }

    @Test fun dp08_replay_rebuilds_projection_without_command_ingress() {
        val history = listOf(
            RecordedEvent(1, WorkCreated(EventId("e1"), workId = WorkId("w1")), EventSourceKind.HUMAN, human.value),
            RecordedEvent(2, WorkCompleted(EventId("e2"), workId = WorkId("w1")), EventSourceKind.HUMAN, human.value)
        )
        val result = WorkspaceCore.replay(mapOf(human to MemberKind.HUMAN, ai to MemberKind.AI), verifier, allowAllTestPolicy, history)
        assertTrue(result is ReplayResult.Healthy)
        val rebuilt = (result as ReplayResult.Healthy).core
        assertEquals(WorkState.COMPLETED, rebuilt.viewFor(humanPrincipal).works.single().state)
    }

    @Test fun replay_rejects_sequence_gap_and_wrong_source_role() {
        val gap = listOf(RecordedEvent(2, WorkCreated(EventId("e1"), workId = WorkId("w1")), EventSourceKind.HUMAN, human.value))
        val gapResult = WorkspaceCore.replay(mapOf(human to MemberKind.HUMAN, ai to MemberKind.AI), verifier, allowAllTestPolicy, gap)
        assertTrue(gapResult is ReplayResult.Restricted)
        assertEquals(IntegrityFaultCode.SEQUENCE_GAP_OR_REORDER, (gapResult as ReplayResult.Restricted).diagnostic.faultCode)
        val wrongRole = listOf(RecordedEvent(1, WorkCreated(EventId("e1"), workId = WorkId("w1")), EventSourceKind.AI, human.value))
        val roleResult = WorkspaceCore.replay(mapOf(human to MemberKind.HUMAN, ai to MemberKind.AI), verifier, allowAllTestPolicy, wrongRole)
        assertTrue(roleResult is ReplayResult.Restricted)
        assertEquals(IntegrityFaultCode.SOURCE_ROLE_MISMATCH, (roleResult as ReplayResult.Restricted).diagnostic.faultCode)
    }

    @Test fun deliverable_review_round_requires_existing_exact_target() {
        val c = core()
        assertFailsWith<DomainViolation> {
            append(c,1, RoundOpened(EventId("e1"), roundId = RoundId("r1"), requiredReviewers = setOf(ai), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("missing")))
        }
    }

    @Test fun acceptance_must_match_round_bound_target() {
        val c = core()
        append(c,1, DeliverableVersionSubmitted(EventId("e1"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("v1")))
        append(c,2, RoundOpened(EventId("e2"), roundId = RoundId("r1"), requiredReviewers = setOf(ai), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("v1")))
        append(c,3, OpinionSubmitted(EventId("e3"), roundId = RoundId("r1"), reviewerId = ai, evidence = ref("opinion")), aiPrincipal)
        append(c,4, RoundClosed(EventId("e4"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE))
        assertFailsWith<DomainViolation> {
            append(c,5, AcceptanceRecorded(EventId("e5"), roundId = RoundId("r1"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v2"), hash, AcceptanceKind.INITIAL, AcceptanceDecision.ACCEPTED, null)))
        }
    }

    @Test fun dp12_context_access_uses_same_member_policy() {
        val policy = object : AccessPolicy {
            override fun canReadWork(memberId: MemberId, workId: WorkId) = false
            override fun canReadDeliverable(memberId: MemberId, deliverableId: DeliverableId) = false
            override fun canReadRound(memberId: MemberId, roundId: RoundId) = false
            override fun canReadAcceptance(memberId: MemberId, record: AcceptanceRecord) = false
            override fun canReadContext(memberId: MemberId, contextRef: BodyRef) = memberId == human
        }
        val c = core(policy)
        assertTrue(c.canReadContextFor(humanPrincipal, BodyRef("private-context")))
        assertTrue(!c.canReadContextFor(aiPrincipal, BodyRef("private-context")))
        assertFailsWith<DomainViolation> { c.canReadContextFor(PrincipalToken("unknown"), BodyRef("private-context")) }
    }

    @Test fun dp05_non_reviewer_cannot_observe_round_existence_before_complete_even_if_policy_allows() {
        val c = core(allowAllTestPolicy)
        append(c,1, RoundOpened(EventId("e1"), roundId = RoundId("r1"), requiredReviewers = setOf(human)))
        assertTrue(c.viewFor(aiPrincipal).rounds.isEmpty())
        append(c,2, OpinionSubmitted(EventId("e2"), roundId = RoundId("r1"), reviewerId = human, evidence = ref("human-opinion")))
        append(c,3, RoundClosed(EventId("e3"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE))
        assertEquals(RoundId("r1"), c.viewFor(aiPrincipal).rounds.single().roundId)
    }

    @Test fun command_duplicate_event_is_idempotent_only_for_identical_retry() {
        val c = core()
        val original = RoundOpened(EventId("e1"), roundId = RoundId("r1"), requiredReviewers = setOf(human))
        append(c,1, original)
        append(c,1, original)
        assertEquals(1, c.viewFor(humanPrincipal).rounds.size)
        assertFailsWith<DomainViolation> {
            append(c,1, original.copy(roundId = RoundId("r2")))
        }
        assertFailsWith<DomainViolation> {
            append(c,2, original.copy(roundId = RoundId("r2")))
        }
        assertEquals(IntegrityStatus.HEALTHY, c.viewFor(humanPrincipal).integrityStatus)
        append(c,2, RoundOpened(EventId("e2"), roundId = RoundId("r2"), requiredReviewers = setOf(human)))
        assertEquals(2, c.viewFor(humanPrincipal).rounds.size)
    }

    @Test fun round_opened_v1_is_discussion_only_for_append_and_replay() {
        val legacyReview = RoundOpened(
            EventId("legacy-review"),
            schemaVersion = 1,
            roundId = RoundId("legacy-review-round"),
            requiredReviewers = setOf(human),
            purpose = RoundPurpose.DELIVERABLE_REVIEW,
            deliverableId = DeliverableId("d1"),
            versionId = VersionId("v1")
        )

        val commandCore = core()
        append(commandCore, 1, DeliverableVersionSubmitted(
            EventId("d1-v1"), deliverableId = DeliverableId("d1"),
            versionId = VersionId("v1"), evidence = ref("body")
        ))
        assertFailsWith<DomainViolation> { append(commandCore, 2, legacyReview) }
        append(commandCore, 2, RoundOpened(
            EventId("legacy-discussion"), schemaVersion = 1,
            roundId = RoundId("legacy-discussion-round"),
            requiredReviewers = setOf(human)
        ))
        assertEquals(RoundPurpose.DISCUSSION, commandCore.viewFor(humanPrincipal).rounds.single().purpose)

        val replayHistory = listOf(
            RecordedEvent(1, DeliverableVersionSubmitted(
                EventId("replay-d1-v1"), deliverableId = DeliverableId("d1"),
                versionId = VersionId("v1"), evidence = ref("body")
            ), EventSourceKind.HUMAN, human.value),
            RecordedEvent(2, legacyReview.copy(eventId = EventId("replay-legacy-review")), EventSourceKind.HUMAN, human.value)
        )
        val replayResult = WorkspaceCore.replay(mapOf(human to MemberKind.HUMAN, ai to MemberKind.AI), verifier, allowAllTestPolicy, replayHistory)
        assertTrue(replayResult is ReplayResult.Restricted)
        assertEquals(IntegrityFaultCode.INVALID_DOMAIN_TRANSITION, (replayResult as ReplayResult.Restricted).diagnostic.faultCode)
    }


    @Test fun command_double_terminal_rejection_keeps_core_healthy_and_usable() {
        val c = core()
        append(c,1, WorkCreated(EventId("e1"), workId = WorkId("w1")))
        append(c,2, WorkCompleted(EventId("e2"), workId = WorkId("w1")))
        assertFailsWith<DomainViolation> { append(c,3, WorkCompleted(EventId("e3"), workId = WorkId("w1"))) }
        assertEquals(IntegrityStatus.HEALTHY, c.viewFor(humanPrincipal).integrityStatus)
        assertEquals(WorkState.COMPLETED, c.viewFor(humanPrincipal).works.single().state)
        append(c,3, WorkCreated(EventId("e4"), workId = WorkId("w2")))
        assertEquals(2, c.viewFor(humanPrincipal).works.size)
    }

    @Test fun replay_returns_metadata_only_diagnostic_for_unknown_schema_duplicate_and_invalid_transition() {
        fun replay(events: List<RecordedEvent>) =
            WorkspaceCore.replay(mapOf(human to MemberKind.HUMAN, ai to MemberKind.AI), verifier, allowAllTestPolicy, events)
        val unknown = replay(listOf(RecordedEvent(1, WorkCreated(EventId("e1"), schemaVersion = 99, workId = WorkId("w1")), EventSourceKind.HUMAN, human.value)))
        assertTrue(unknown is ReplayResult.Restricted)
        assertEquals(IntegrityFaultCode.UNKNOWN_SCHEMA, (unknown as ReplayResult.Restricted).diagnostic.faultCode)
        val duplicate = replay(listOf(
            RecordedEvent(1, WorkCreated(EventId("e1"), workId = WorkId("w1")), EventSourceKind.HUMAN, human.value),
            RecordedEvent(2, WorkCompleted(EventId("e1"), workId = WorkId("w1")), EventSourceKind.HUMAN, human.value)
        ))
        assertTrue(duplicate is ReplayResult.Restricted)
        assertEquals(IntegrityFaultCode.DUPLICATE_EVENT_ID, (duplicate as ReplayResult.Restricted).diagnostic.faultCode)
        val invalid = replay(listOf(RecordedEvent(1, WorkCompleted(EventId("e1"), workId = WorkId("missing")), EventSourceKind.HUMAN, human.value)))
        assertTrue(invalid is ReplayResult.Restricted)
        assertEquals(IntegrityFaultCode.INVALID_DOMAIN_TRANSITION, (invalid as ReplayResult.Restricted).diagnostic.faultCode)
        val doubleTerminal = replay(listOf(
            RecordedEvent(1, WorkCreated(EventId("e1a"), workId = WorkId("w1")), EventSourceKind.HUMAN, human.value),
            RecordedEvent(2, WorkCompleted(EventId("e1b"), workId = WorkId("w1")), EventSourceKind.HUMAN, human.value),
            RecordedEvent(3, WorkCompleted(EventId("e1c"), workId = WorkId("w1")), EventSourceKind.HUMAN, human.value)
        ))
        assertTrue(doubleTerminal is ReplayResult.Restricted)
        assertEquals(IntegrityFaultCode.INVALID_DOMAIN_TRANSITION, (doubleTerminal as ReplayResult.Restricted).diagnostic.faultCode)
        assertEquals(2, doubleTerminal.diagnostic.eventCount)
        assertEquals(2L, doubleTerminal.diagnostic.lastAcceptedSequence)
        val diagnosticFields = RestrictedDiagnostic::class.java.declaredFields
            .filterNot { it.name == "\$mutktProbes" }
            .map { it.name }
            .toSet()
        assertEquals(setOf("status", "faultCode", "lastAcceptedSequence", "eventCount"), diagnosticFields)
    }

    @Test fun round_target_metadata_is_hidden_when_deliverable_read_is_denied() {
        val policy = object : AccessPolicy {
            override fun canReadWork(memberId: MemberId, workId: WorkId) = true
            override fun canReadDeliverable(memberId: MemberId, deliverableId: DeliverableId) = false
            override fun canReadRound(memberId: MemberId, roundId: RoundId) = true
            override fun canReadAcceptance(memberId: MemberId, record: AcceptanceRecord) = true
            override fun canReadContext(memberId: MemberId, contextRef: BodyRef) = true
        }
        val c = core(policy)
        append(c,1, DeliverableVersionSubmitted(EventId("e1"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("body")))
        append(c,2, RoundOpened(EventId("e2"), roundId = RoundId("r1"), requiredReviewers = setOf(ai), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("v1")))
        val view = c.viewFor(humanPrincipal).rounds.single()
        assertNull(view.deliverableId)
        assertNull(view.versionId)
        append(c,3, OpinionSubmitted(EventId("e3"), roundId = RoundId("r1"), reviewerId = ai, evidence = ref("opinion")), aiPrincipal)
        append(c,4, RoundClosed(EventId("e4"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE))
        append(c,5, AcceptanceRecorded(EventId("e5"), roundId = RoundId("r1"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.INITIAL, AcceptanceDecision.ACCEPTED, null)))
        assertEquals(AcceptanceDecision.ACCEPTED, c.viewFor(humanPrincipal).effectiveAcceptances.single().decision)
    }

    @Test fun ai_can_open_and_close_discussion_but_not_deliverable_review_rounds() {
        val c = core()
        append(c,1, RoundOpened(EventId("e1"), roundId = RoundId("discussion"), requiredReviewers = setOf(human)), aiPrincipal)
        append(c,2, RoundClosed(EventId("e2"), roundId = RoundId("discussion"), closure = RoundClosure.INCOMPLETE), aiPrincipal)
        append(c,3, DeliverableVersionSubmitted(EventId("e3"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("body")), aiPrincipal)
        assertFailsWith<DomainViolation> {
            append(c,4, RoundOpened(EventId("e4"), roundId = RoundId("review"), requiredReviewers = setOf(ai2), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("v1")), aiPrincipal)
        }
        append(c,4, RoundOpened(EventId("e5"), roundId = RoundId("review"), requiredReviewers = setOf(ai2), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("v1")))
        append(c,5, OpinionSubmitted(EventId("e6"), roundId = RoundId("review"), reviewerId = ai2, evidence = ref("opinion")), ai2Principal)
        assertFailsWith<DomainViolation> {
            append(c,6, RoundClosed(EventId("e7"), roundId = RoundId("review"), closure = RoundClosure.COMPLETE), aiPrincipal)
        }
        append(c,6, RoundClosed(EventId("e8"), roundId = RoundId("review"), closure = RoundClosure.COMPLETE))
    }

    // 独立レビュー要件（ユーザー確定 2026-12-19）の6点。提出者 provenance は内部保持のまま、
    // COMPLETE 判定にだけ使う。Event schema は変更しない。
    @Test fun independent_review_ai_self_review_only_cannot_complete() {
        val c = core()
        append(c,1, DeliverableVersionSubmitted(EventId("e1"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("body")), aiPrincipal)
        val stateField = WorkspaceCore::class.java.getDeclaredField("activeState")
        stateField.isAccessible = true
        val state = stateField.get(c)
        val field = state.javaClass.getDeclaredField("deliverableSubmitters")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val provenance = field.get(state) as Map<Pair<DeliverableId, VersionId>, MemberId>
        assertEquals(ai, provenance[DeliverableId("d1") to VersionId("v1")])
        append(c,2, RoundOpened(EventId("e2"), roundId = RoundId("r1"), requiredReviewers = setOf(ai), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("v1")))
        append(c,3, OpinionSubmitted(EventId("e3"), roundId = RoundId("r1"), reviewerId = ai, evidence = ref("self-review")), aiPrincipal)
        assertFailsWith<DomainViolation> {
            append(c,4, RoundClosed(EventId("e4"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE))
        }
        assertEquals(IntegrityStatus.HEALTHY, c.viewFor(humanPrincipal).integrityStatus)
        assertNull(c.viewFor(humanPrincipal).rounds.single().closure)
    }

    @Test fun independent_review_human_submitter_with_ai_reviewer_can_complete() {
        val c = core()
        append(c,1, DeliverableVersionSubmitted(EventId("e1"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("body")))
        append(c,2, RoundOpened(EventId("e2"), roundId = RoundId("r1"), requiredReviewers = setOf(ai), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("v1")))
        append(c,3, OpinionSubmitted(EventId("e3"), roundId = RoundId("r1"), reviewerId = ai, evidence = ref("ai-review")), aiPrincipal)
        append(c,4, RoundClosed(EventId("e4"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE))
        assertEquals(RoundClosure.COMPLETE, c.viewFor(humanPrincipal).rounds.single().closure)
    }

    @Test fun independent_review_ai_submitter_with_other_ai_reviewer_can_complete() {
        val c = core()
        append(c,1, DeliverableVersionSubmitted(EventId("e1"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("body")), aiPrincipal)
        append(c,2, RoundOpened(EventId("e2"), roundId = RoundId("r1"), requiredReviewers = setOf(ai, ai2), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("v1")))
        append(c,3, OpinionSubmitted(EventId("e3"), roundId = RoundId("r1"), reviewerId = ai, evidence = ref("self-review")), aiPrincipal)
        // 自己レビューだけでは要件を満たさない（未提出の ai2 もあるため COMPLETE 不可）。
        assertFailsWith<DomainViolation> {
            append(c,4, RoundClosed(EventId("e4-early"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE))
        }
        append(c,4, OpinionSubmitted(EventId("e4"), roundId = RoundId("r1"), reviewerId = ai2, evidence = ref("independent-review")), ai2Principal)
        append(c,5, RoundClosed(EventId("e5"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE))
        assertEquals(RoundClosure.COMPLETE, c.viewFor(humanPrincipal).rounds.single().closure)
        append(c,6, AcceptanceRecorded(EventId("e6"), roundId = RoundId("r1"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.INITIAL, AcceptanceDecision.ACCEPTED, null)))
        assertEquals(AcceptanceDecision.ACCEPTED, c.viewFor(humanPrincipal).effectiveAcceptances.single().decision)
    }

    @Test fun independent_review_human_only_reviewer_cannot_complete() {
        val c = core()
        append(c,1, DeliverableVersionSubmitted(EventId("e1"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("body")), aiPrincipal)
        append(c,2, RoundOpened(EventId("e2"), roundId = RoundId("r1"), requiredReviewers = setOf(human), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("v1")))
        append(c,3, OpinionSubmitted(EventId("e3"), roundId = RoundId("r1"), reviewerId = human, evidence = ref("human-review")))
        assertFailsWith<DomainViolation> {
            append(c,4, RoundClosed(EventId("e4"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE))
        }
        assertNull(c.viewFor(humanPrincipal).rounds.single().closure)
    }

    @Test fun independent_review_incomplete_is_recorded_and_cannot_accept() {
        val c = core()
        append(c,1, DeliverableVersionSubmitted(EventId("e1"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("body")), aiPrincipal)
        append(c,2, RoundOpened(EventId("e2"), roundId = RoundId("r1"), requiredReviewers = setOf(ai), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("v1")))
        append(c,3, OpinionSubmitted(EventId("e3"), roundId = RoundId("r1"), reviewerId = ai, evidence = ref("self-review")), aiPrincipal)
        append(c,4, RoundClosed(EventId("e4"), roundId = RoundId("r1"), closure = RoundClosure.INCOMPLETE))
        assertEquals(RoundClosure.INCOMPLETE, c.viewFor(humanPrincipal).rounds.single().closure)
        assertFailsWith<DomainViolation> {
            append(c,5, AcceptanceRecorded(EventId("e5"), roundId = RoundId("r1"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.INITIAL, AcceptanceDecision.ACCEPTED, null)))
        }
    }

    @Test fun independent_review_replay_rejects_self_review_complete() {
        val history = listOf(
            RecordedEvent(1, DeliverableVersionSubmitted(EventId("e1"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("body")), EventSourceKind.AI, ai.value),
            RecordedEvent(2, RoundOpened(EventId("e2"), roundId = RoundId("r1"), requiredReviewers = setOf(ai), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("v1")), EventSourceKind.HUMAN, human.value),
            RecordedEvent(3, OpinionSubmitted(EventId("e3"), roundId = RoundId("r1"), reviewerId = ai, evidence = ref("self-review")), EventSourceKind.AI, ai.value),
            RecordedEvent(4, RoundClosed(EventId("e4"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE), EventSourceKind.HUMAN, human.value)
        )
        val result = WorkspaceCore.replay(mapOf(human to MemberKind.HUMAN, ai to MemberKind.AI, ai2 to MemberKind.AI), verifier, allowAllTestPolicy, history)
        assertTrue(result is ReplayResult.Restricted)
        assertEquals(IntegrityFaultCode.INVALID_DOMAIN_TRANSITION, (result as ReplayResult.Restricted).diagnostic.faultCode)
        assertEquals(3L, result.diagnostic.lastAcceptedSequence)
    }

    @Test fun acceptance_withdrawn_can_be_replaced_only_in_a_new_review_round() {
        val c = core()
        append(c,1, DeliverableVersionSubmitted(EventId("e1"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("body")))
        append(c,2, RoundOpened(EventId("e2"), roundId = RoundId("r1"), requiredReviewers = setOf(ai), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("v1")))
        append(c,3, OpinionSubmitted(EventId("e3"), roundId = RoundId("r1"), reviewerId = ai, evidence = ref("op1")), aiPrincipal)
        append(c,4, RoundClosed(EventId("e4"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE))
        append(c,5, AcceptanceRecorded(EventId("e5"), roundId = RoundId("r1"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.INITIAL, AcceptanceDecision.REJECTED, null)))
        append(c,6, RoundOpened(EventId("e6"), roundId = RoundId("r2"), requiredReviewers = setOf(ai), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("v1")))
        append(c,7, OpinionSubmitted(EventId("e7"), roundId = RoundId("r2"), reviewerId = ai, evidence = ref("op2")), aiPrincipal)
        append(c,8, RoundClosed(EventId("e8"), roundId = RoundId("r2"), closure = RoundClosure.COMPLETE))
        append(c,9, AcceptanceRecorded(EventId("e9"), roundId = RoundId("r2"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.RECHECK_REPLACEMENT, AcceptanceDecision.WITHDRAWN, null)))
        append(c,10, RoundOpened(EventId("e10"), roundId = RoundId("r3"), requiredReviewers = setOf(ai), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("v1")))
        append(c,11, OpinionSubmitted(EventId("e11"), roundId = RoundId("r3"), reviewerId = ai, evidence = ref("op3")), aiPrincipal)
        append(c,12, RoundClosed(EventId("e12"), roundId = RoundId("r3"), closure = RoundClosure.COMPLETE))
        append(c,13, AcceptanceRecorded(EventId("e13"), roundId = RoundId("r3"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.RECHECK_REPLACEMENT, AcceptanceDecision.ACCEPTED, null)))
        assertEquals(AcceptanceDecision.ACCEPTED, c.viewFor(humanPrincipal).effectiveAcceptances.single().decision)
        assertFailsWith<DomainViolation> {
            append(c,14, AcceptanceRecorded(EventId("e14"), roundId = RoundId("r3"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.ADDITIONAL, AcceptanceDecision.WITHDRAWN, null)))
        }
        assertEquals(AcceptanceDecision.ACCEPTED, c.viewFor(humanPrincipal).effectiveAcceptances.single().decision)
    }


    @Test fun acceptance_kind_matrix_enforces_prior_decision_and_additional_semantics() {
        val c = core()
        append(c,1, DeliverableVersionSubmitted(EventId("e1"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("body")))
        append(c,2, RoundOpened(EventId("e2"), roundId = RoundId("r1"), requiredReviewers = setOf(ai), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("v1")))
        append(c,3, OpinionSubmitted(EventId("e3"), roundId = RoundId("r1"), reviewerId = ai, evidence = ref("opinion")), aiPrincipal)
        append(c,4, RoundClosed(EventId("e4"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE))
        assertFailsWith<DomainViolation> {
            append(c,5, AcceptanceRecorded(EventId("e5-add-before-initial"), roundId = RoundId("r1"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.ADDITIONAL, AcceptanceDecision.ACCEPTED, null)))
        }
        assertFailsWith<DomainViolation> {
            append(c,5, AcceptanceRecorded(EventId("e5-recheck-before-initial"), roundId = RoundId("r1"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.RECHECK_REPLACEMENT, AcceptanceDecision.ACCEPTED, null)))
        }
        assertFailsWith<DomainViolation> {
            append(c,5, AcceptanceRecorded(EventId("e5-initial-withdrawn"), roundId = RoundId("r1"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.INITIAL, AcceptanceDecision.WITHDRAWN, null)))
        }
        append(c,5, AcceptanceRecorded(EventId("e5"), roundId = RoundId("r1"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.INITIAL, AcceptanceDecision.ACCEPTED, BodyRef("acceptance-reason"))))
        assertFailsWith<DomainViolation> {
            append(c,6, AcceptanceRecorded(EventId("e6-add-withdrawn"), roundId = RoundId("r1"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.ADDITIONAL, AcceptanceDecision.WITHDRAWN, null)))
        }
        append(c,6, AcceptanceRecorded(EventId("e6-additional"), roundId = RoundId("r1"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.ADDITIONAL, AcceptanceDecision.REJECTED, null)))
        append(c,7, AcceptanceRecorded(EventId("e7-additional"), roundId = RoundId("r1"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.ADDITIONAL, AcceptanceDecision.ACCEPTED, null)))
        assertEquals(AcceptanceDecision.ACCEPTED, c.viewFor(humanPrincipal).effectiveAcceptances.single().decision)
        assertEquals(BodyRef("acceptance-reason"), c.viewFor(humanPrincipal).effectiveAcceptances.single().reasonRef)
    }

    @Test fun dp08_replay_accepts_system_source_for_system_observation() {
        val history = listOf(
            RecordedEvent(1, WorkCreated(EventId("e1"), workId = WorkId("w1")), EventSourceKind.HUMAN, human.value),
            RecordedEvent(2, WorkStateChanged(EventId("e2"), workId = WorkId("w1"), state = WorkState.INTERRUPTED), EventSourceKind.SYSTEM, "host-system")
        )
        val result = WorkspaceCore.replay(mapOf(human to MemberKind.HUMAN, ai to MemberKind.AI), verifier, allowAllTestPolicy, history)
        assertTrue(result is ReplayResult.Healthy)
        assertEquals(WorkState.INTERRUPTED, (result as ReplayResult.Healthy).core.viewFor(humanPrincipal).works.single().state)
    }

    @Test fun work_state_active_is_allowed_before_terminal_and_rejected_after_terminal() {
        val c = core()
        append(c,1, WorkCreated(EventId("e1"), workId = WorkId("w1")))
        append(c,2, WorkStateChanged(EventId("e2"), workId = WorkId("w1"), state = WorkState.ACTIVE), systemPrincipal)
        append(c,3, WorkStateChanged(EventId("e3"), workId = WorkId("w1"), state = WorkState.INTERRUPTED), systemPrincipal)
        assertFailsWith<DomainViolation> {
            append(c,4, WorkStateChanged(EventId("e4"), workId = WorkId("w1"), state = WorkState.ACTIVE), systemPrincipal)
        }
        assertEquals(WorkState.INTERRUPTED, c.viewFor(humanPrincipal).works.single().state)
        append(c,4, WorkCreated(EventId("e4-valid"), workId = WorkId("w2")))
        assertEquals(2, c.viewFor(humanPrincipal).works.size)
    }

    @Test fun jvm_value_class_getters_preserve_identifier_values() {
        fun assertGetter(value: Any, expected: String) {
            assertEquals(expected, value.javaClass.getMethod("getValue").invoke(value))
        }
        assertGetter(human, "human")
        assertGetter(RoundId("r1"), "r1")
        assertGetter(WorkId("w1"), "w1")
        assertGetter(StopRequestId("s1"), "s1")
        assertGetter(DeliverableId("d1"), "d1")
        assertGetter(VersionId("v1"), "v1")
        assertGetter(EventId("e1"), "e1")
        assertGetter(BodyRef("body"), "body")
        assertGetter(PrincipalToken("token"), "token")
    }

    @Test fun integrity_fault_cleared_remains_unavailable_and_does_not_consume_sequence() {
        val c = core()
        val cleared = IntegrityFaultCleared(EventId("e1"), recoveryReference = BodyRef("recovery"))
        assertEquals(1, cleared.schemaVersion)
        assertFailsWith<DomainViolation> { append(c,1,cleared) }
        assertEquals(IntegrityStatus.HEALTHY, c.viewFor(humanPrincipal).integrityStatus)
        append(c,1,WorkCreated(EventId("e2"), workId = WorkId("w1")))
        val history = listOf(
            RecordedEvent(1, WorkCreated(EventId("e3"), workId = WorkId("w2")), EventSourceKind.HUMAN, human.value),
            RecordedEvent(2, cleared, EventSourceKind.HUMAN, human.value)
        )
        val replay = WorkspaceCore.replay(mapOf(human to MemberKind.HUMAN, ai to MemberKind.AI), verifier, allowAllTestPolicy, history)
        assertTrue(replay is ReplayResult.Restricted)
        assertEquals(IntegrityFaultCode.INVALID_DOMAIN_TRANSITION, (replay as ReplayResult.Restricted).diagnostic.faultCode)
        assertEquals(1, replay.diagnostic.eventCount)
    }

    @Test fun acceptance_initial_cannot_be_recorded_twice_in_same_review_round() {
        val c = core()
        append(c,1, DeliverableVersionSubmitted(EventId("e1"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("body")))
        append(c,2, RoundOpened(EventId("e2"), roundId = RoundId("r1"), requiredReviewers = setOf(ai), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("v1")))
        append(c,3, OpinionSubmitted(EventId("e3"), roundId = RoundId("r1"), reviewerId = ai, evidence = ref("opinion")), aiPrincipal)
        append(c,4, RoundClosed(EventId("e4"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE))
        append(c,5, AcceptanceRecorded(EventId("e5"), roundId = RoundId("r1"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.INITIAL, AcceptanceDecision.ACCEPTED, null)))
        assertFailsWith<DomainViolation> {
            append(c,6, AcceptanceRecorded(EventId("e6"), roundId = RoundId("r1"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.INITIAL, AcceptanceDecision.REJECTED, null)))
        }
        assertEquals(IntegrityStatus.HEALTHY, c.viewFor(humanPrincipal).integrityStatus)
        assertEquals(AcceptanceDecision.ACCEPTED, c.viewFor(humanPrincipal).effectiveAcceptances.single().decision)
        append(c,6, WorkCreated(EventId("e6-valid"), workId = WorkId("w2")))
        assertEquals(1, c.viewFor(humanPrincipal).works.size)
    }

    @Test fun recorded_event_constructor_rejects_non_positive_sequence() {
        assertFailsWith<IllegalArgumentException> {
            RecordedEvent(0, WorkCreated(EventId("e0"), workId = WorkId("w0")), EventSourceKind.HUMAN, human.value)
        }
    }

    @Test fun replay_accepts_round_opened_v2_and_rejects_other_event_v2() {
        val valid = WorkspaceCore.replay(
            mapOf(human to MemberKind.HUMAN, ai to MemberKind.AI),
            verifier,
            allowAllTestPolicy,
            listOf(RecordedEvent(1, RoundOpened(EventId("e1"), schemaVersion = 2, roundId = RoundId("r1"), requiredReviewers = setOf(human)), EventSourceKind.HUMAN, human.value))
        )
        assertTrue(valid is ReplayResult.Healthy)
        assertEquals(1, (valid as ReplayResult.Healthy).core.viewFor(humanPrincipal).rounds.size)
        val invalid = WorkspaceCore.replay(
            mapOf(human to MemberKind.HUMAN, ai to MemberKind.AI),
            verifier,
            allowAllTestPolicy,
            listOf(RecordedEvent(1, WorkCreated(EventId("e2"), schemaVersion = 2, workId = WorkId("w1")), EventSourceKind.HUMAN, human.value))
        )
        assertTrue(invalid is ReplayResult.Restricted)
        assertEquals(IntegrityFaultCode.UNKNOWN_SCHEMA, (invalid as ReplayResult.Restricted).diagnostic.faultCode)
    }

    @Test fun deliverable_version_is_immutable() {
        val c = core()
        append(c,1, DeliverableVersionSubmitted(EventId("e1"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("body")))
        assertFailsWith<DomainViolation> {
            append(c,2, DeliverableVersionSubmitted(EventId("e2"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("replacement", otherHash)))
        }
    }

    @Test fun recheck_requires_a_review_round_completed_after_the_prior_decision() {
        val c = core()
        append(c,1, DeliverableVersionSubmitted(EventId("e1"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("body")))
        append(c,2, RoundOpened(EventId("e2"), roundId = RoundId("r1"), requiredReviewers = setOf(ai), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("v1")))
        append(c,3, OpinionSubmitted(EventId("e3"), roundId = RoundId("r1"), reviewerId = ai, evidence = ref("op1")), aiPrincipal)
        append(c,4, RoundClosed(EventId("e4"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE))
        // r2 is already COMPLETE before the INITIAL decision is recorded.
        append(c,5, RoundOpened(EventId("e5"), roundId = RoundId("r2"), requiredReviewers = setOf(ai), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("v1")))
        append(c,6, OpinionSubmitted(EventId("e6"), roundId = RoundId("r2"), reviewerId = ai, evidence = ref("op2")), aiPrincipal)
        append(c,7, RoundClosed(EventId("e7"), roundId = RoundId("r2"), closure = RoundClosure.COMPLETE))
        append(c,8, AcceptanceRecorded(EventId("e8"), roundId = RoundId("r1"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.INITIAL, AcceptanceDecision.ACCEPTED, null)))
        assertFailsWith<DomainViolation> {
            append(c,9, AcceptanceRecorded(EventId("e9-old-round"), roundId = RoundId("r2"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.RECHECK_REPLACEMENT, AcceptanceDecision.REJECTED, null)))
        }
        assertEquals(AcceptanceDecision.ACCEPTED, c.viewFor(humanPrincipal).effectiveAcceptances.single().decision)
        // A later completed Round is valid, and the rejected command did not consume sequence 9.
        append(c,9, RoundOpened(EventId("e9"), roundId = RoundId("r3"), requiredReviewers = setOf(ai), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("v1")))
        append(c,10, OpinionSubmitted(EventId("e10"), roundId = RoundId("r3"), reviewerId = ai, evidence = ref("op3")), aiPrincipal)
        append(c,11, RoundClosed(EventId("e11"), roundId = RoundId("r3"), closure = RoundClosure.COMPLETE))
        append(c,12, AcceptanceRecorded(EventId("e12"), roundId = RoundId("r3"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.RECHECK_REPLACEMENT, AcceptanceDecision.REJECTED, null)))
        assertEquals(AcceptanceDecision.REJECTED, c.viewFor(humanPrincipal).effectiveAcceptances.single().decision)
    }

    @Test fun recheck_cannot_reuse_a_round_that_already_has_an_additional_record() {
        val c = core()
        append(c,1, DeliverableVersionSubmitted(EventId("e1"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("body")))
        append(c,2, RoundOpened(EventId("e2"), roundId = RoundId("r1"), requiredReviewers = setOf(ai), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("v1")))
        append(c,3, OpinionSubmitted(EventId("e3"), roundId = RoundId("r1"), reviewerId = ai, evidence = ref("op1")), aiPrincipal)
        append(c,4, RoundClosed(EventId("e4"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE))
        append(c,5, AcceptanceRecorded(EventId("e5"), roundId = RoundId("r1"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.INITIAL, AcceptanceDecision.ACCEPTED, null)))
        append(c,6, RoundOpened(EventId("e6"), roundId = RoundId("r2"), requiredReviewers = setOf(ai), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("v1")))
        append(c,7, OpinionSubmitted(EventId("e7"), roundId = RoundId("r2"), reviewerId = ai, evidence = ref("op2")), aiPrincipal)
        append(c,8, RoundClosed(EventId("e8"), roundId = RoundId("r2"), closure = RoundClosure.COMPLETE))
        append(c,9, AcceptanceRecorded(EventId("e9"), roundId = RoundId("r2"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.ADDITIONAL, AcceptanceDecision.ACCEPTED, null)))
        assertFailsWith<DomainViolation> {
            append(c,10, AcceptanceRecorded(EventId("e10"), roundId = RoundId("r2"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.RECHECK_REPLACEMENT, AcceptanceDecision.REJECTED, null)))
        }
        assertEquals(AcceptanceDecision.ACCEPTED, c.viewFor(humanPrincipal).effectiveAcceptances.single().decision)
    }

    @Test fun replay_rejects_recheck_using_a_round_completed_before_the_prior_decision() {
        val history = listOf(
            RecordedEvent(1, DeliverableVersionSubmitted(EventId("e1"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("body")), EventSourceKind.HUMAN, human.value),
            RecordedEvent(2, RoundOpened(EventId("e2"), roundId = RoundId("r1"), requiredReviewers = setOf(ai), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("v1")), EventSourceKind.HUMAN, human.value),
            RecordedEvent(3, OpinionSubmitted(EventId("e3"), roundId = RoundId("r1"), reviewerId = ai, evidence = ref("op1")), EventSourceKind.AI, ai.value),
            RecordedEvent(4, RoundClosed(EventId("e4"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE), EventSourceKind.HUMAN, human.value),
            RecordedEvent(5, RoundOpened(EventId("e5"), roundId = RoundId("r2"), requiredReviewers = setOf(ai), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("v1")), EventSourceKind.HUMAN, human.value),
            RecordedEvent(6, OpinionSubmitted(EventId("e6"), roundId = RoundId("r2"), reviewerId = ai, evidence = ref("op2")), EventSourceKind.AI, ai.value),
            RecordedEvent(7, RoundClosed(EventId("e7"), roundId = RoundId("r2"), closure = RoundClosure.COMPLETE), EventSourceKind.HUMAN, human.value),
            RecordedEvent(8, AcceptanceRecorded(EventId("e8"), roundId = RoundId("r1"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.INITIAL, AcceptanceDecision.ACCEPTED, null)), EventSourceKind.HUMAN, human.value),
            RecordedEvent(9, AcceptanceRecorded(EventId("e9"), roundId = RoundId("r2"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.RECHECK_REPLACEMENT, AcceptanceDecision.REJECTED, null)), EventSourceKind.HUMAN, human.value)
        )
        val result = WorkspaceCore.replay(mapOf(human to MemberKind.HUMAN, ai to MemberKind.AI), verifier, allowAllTestPolicy, history)
        assertTrue(result is ReplayResult.Restricted)
        assertEquals(IntegrityFaultCode.INVALID_DOMAIN_TRANSITION, (result as ReplayResult.Restricted).diagnostic.faultCode)
        assertEquals(8L, result.diagnostic.lastAcceptedSequence)
    }


    @Test fun core_state_failed_command_leaves_active_state_unchanged_and_consumes_nothing() {
        val c = core()
        append(c, 1, WorkCreated(EventId("e1"), workId = WorkId("w1")))
        append(c, 2, RoundOpened(EventId("e2"), roundId = RoundId("r1"), requiredReviewers = setOf(human, ai)))
        val before = c.viewFor(humanPrincipal)
        // COMPLETE close is rejected because no opinions exist yet; the candidate must be discarded whole.
        assertFailsWith<DomainViolation> {
            append(c, 3, RoundClosed(EventId("e3"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE))
        }
        assertEquals(before, c.viewFor(humanPrincipal))
        assertEquals(IntegrityStatus.HEALTHY, c.viewFor(humanPrincipal).integrityStatus)
        // Neither sequence 3 nor EventId e3 was consumed by the rejected command.
        append(c, 3, RoundClosed(EventId("e3"), roundId = RoundId("r1"), closure = RoundClosure.INCOMPLETE))
        assertEquals(RoundClosure.INCOMPLETE, c.viewFor(humanPrincipal).rounds.single().closure)
    }

    @Test fun core_state_successful_command_publishes_candidate_as_a_whole() {
        val c = core()
        append(c, 1, WorkCreated(EventId("e1"), workId = WorkId("w1")))
        append(c, 2, StopRequested(EventId("e2"), workId = WorkId("w1"), stopRequestId = StopRequestId("s1")))
        append(c, 3, WorkCompleted(EventId("e3"), workId = WorkId("w1")))
        val work = c.viewFor(humanPrincipal).works.single()
        // WorkState transition and contradictory stop observation become visible together.
        assertEquals(WorkState.COMPLETED, work.state)
        assertEquals(StopResolution.CONTRADICTORY, work.stopRequests.single().resolution)
    }

    @Test fun core_state_idempotent_retry_survives_caller_mutating_required_reviewers() {
        val c = core()
        val reviewers = mutableSetOf(human)
        val original = RoundOpened(EventId("e1"), roundId = RoundId("r1"), requiredReviewers = reviewers)
        append(c, 1, original)
        reviewers += ai
        // The accepted event was snapshotted, so the original content still retries idempotently.
        append(c, 1, RoundOpened(EventId("e1"), roundId = RoundId("r1"), requiredReviewers = setOf(human)))
        // The mutated content is a different command under the same EventId and is rejected.
        assertFailsWith<DomainViolation> {
            append(c, 1, RoundOpened(EventId("e1"), roundId = RoundId("r1"), requiredReviewers = setOf(human, ai)))
        }
        // Projection also kept the original required set: human alone can complete the round.
        append(c, 2, OpinionSubmitted(EventId("e2"), roundId = RoundId("r1"), reviewerId = human, evidence = ref("opinion")))
        append(c, 3, RoundClosed(EventId("e3"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE))
        assertEquals(RoundClosure.COMPLETE, c.viewFor(humanPrincipal).rounds.single().closure)
    }

    @Test fun core_state_replay_projection_matches_append_projection() {
        val events: List<Triple<PrincipalToken, EventSourceKind, DomainEvent>> = listOf(
            Triple(humanPrincipal, EventSourceKind.HUMAN, WorkCreated(EventId("e1"), workId = WorkId("w1"))),
            Triple(humanPrincipal, EventSourceKind.HUMAN, DeliverableVersionSubmitted(EventId("e2"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("body"))),
            Triple(humanPrincipal, EventSourceKind.HUMAN, RoundOpened(EventId("e3"), roundId = RoundId("r1"), requiredReviewers = setOf(human, ai), purpose = RoundPurpose.DELIVERABLE_REVIEW, deliverableId = DeliverableId("d1"), versionId = VersionId("v1"))),
            Triple(aiPrincipal, EventSourceKind.AI, OpinionSubmitted(EventId("e4"), roundId = RoundId("r1"), reviewerId = ai, evidence = ref("ai-opinion"))),
            Triple(humanPrincipal, EventSourceKind.HUMAN, OpinionSubmitted(EventId("e5"), roundId = RoundId("r1"), reviewerId = human, evidence = ref("human-opinion", otherHash))),
            Triple(humanPrincipal, EventSourceKind.HUMAN, RoundClosed(EventId("e6"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE)),
            Triple(humanPrincipal, EventSourceKind.HUMAN, AcceptanceRecorded(EventId("e7"), roundId = RoundId("r1"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.INITIAL, AcceptanceDecision.ACCEPTED, null)))
        )
        val appended = core()
        events.forEachIndexed { index, (principal, _, event) -> append(appended, index + 1L, event, principal) }
        val history = events.mapIndexed { index, (_, sourceKind, event) ->
            RecordedEvent(index + 1L, event, sourceKind, if (sourceKind == EventSourceKind.AI) ai.value else human.value)
        }
        val result = WorkspaceCore.replay(mapOf(human to MemberKind.HUMAN, ai to MemberKind.AI), verifier, allowAllTestPolicy, history)
        assertTrue(result is ReplayResult.Healthy)
        val replayed = (result as ReplayResult.Healthy).core
        assertEquals(appended.viewFor(humanPrincipal), replayed.viewFor(humanPrincipal))
        assertEquals(appended.viewFor(aiPrincipal), replayed.viewFor(aiPrincipal))
    }

}
