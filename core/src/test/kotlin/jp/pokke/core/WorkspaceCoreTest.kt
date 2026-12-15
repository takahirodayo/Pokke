package jp.pokke.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorkspaceCoreTest {
    private val human = MemberId("human")
    private val ai = MemberId("ai")
    private val hash = "a".repeat(64)
    private val otherHash = "b".repeat(64)
    private val humanPrincipal = PrincipalToken("human-session")
    private val aiPrincipal = PrincipalToken("ai-session")
    private val systemPrincipal = PrincipalToken("system-session")
    private fun core() = WorkspaceCore(mapOf(human to MemberKind.HUMAN, ai to MemberKind.AI), PrincipalVerifier { token ->
        when (token) {
            humanPrincipal -> PrincipalIdentity(human, PrincipalKind.HUMAN)
            aiPrincipal -> PrincipalIdentity(ai, PrincipalKind.AI)
            systemPrincipal -> PrincipalIdentity(null, PrincipalKind.SYSTEM)
            else -> null
        }
    })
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
    @Test fun dp14_incomplete_round_cannot_accept() {
        val c = core()
        append(c,1, RoundOpened(EventId("e1"), roundId = RoundId("r1"), requiredReviewers = setOf(human, ai)))
        append(c,2, OpinionSubmitted(EventId("e2"), roundId = RoundId("r1"), reviewerId = human, evidence = ref("human-opinion")))
        append(c,3, RoundClosed(EventId("e3"), roundId = RoundId("r1"), closure = RoundClosure.INCOMPLETE))
        append(c,4, DeliverableVersionSubmitted(EventId("e4"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("body")))
        assertFailsWith<DomainViolation> {
            append(c,5, AcceptanceRecorded(EventId("e5"), roundId = RoundId("r1"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.INITIAL, AcceptanceDecision.ACCEPTED, null)), aiPrincipal)
        }
    }

    @Test fun dp15_acceptance_bound_to_content_hash() {
        val c = core()
        append(c,1, RoundOpened(EventId("e1"), roundId = RoundId("r1"), requiredReviewers = setOf(human)))
        append(c,2, OpinionSubmitted(EventId("e2"), roundId = RoundId("r1"), reviewerId = human, evidence = ref("opinion")))
        append(c,3, RoundClosed(EventId("e3"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE))
        append(c,4, DeliverableVersionSubmitted(EventId("e4"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("body")))
        assertFailsWith<DomainViolation> {
            append(c,5, AcceptanceRecorded(EventId("e5"), roundId = RoundId("r1"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), otherHash, AcceptanceKind.INITIAL, AcceptanceDecision.ACCEPTED, null)))
        }
    }

    @Test fun dp13_recheck_replaces_effective_decision_and_additional_does_not() {
        val c = core()
        append(c,1, RoundOpened(EventId("e1"), roundId = RoundId("r1"), requiredReviewers = setOf(human)))
        append(c,2, OpinionSubmitted(EventId("e2"), roundId = RoundId("r1"), reviewerId = human, evidence = ref("opinion1")))
        append(c,3, RoundClosed(EventId("e3"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE))
        append(c,4, DeliverableVersionSubmitted(EventId("e4"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("body")))
        append(c,5, AcceptanceRecorded(EventId("e5"), roundId = RoundId("r1"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.INITIAL, AcceptanceDecision.ACCEPTED, null)))
        append(c,6, RoundOpened(EventId("e6"), roundId = RoundId("r2"), requiredReviewers = setOf(human)))
        append(c,7, OpinionSubmitted(EventId("e7"), roundId = RoundId("r2"), reviewerId = human, evidence = ref("opinion2")))
        append(c,8, RoundClosed(EventId("e8"), roundId = RoundId("r2"), closure = RoundClosure.COMPLETE))
        append(c,9, AcceptanceRecorded(EventId("e9"), roundId = RoundId("r2"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.RECHECK_REPLACEMENT, AcceptanceDecision.REJECTED, null)))
        assertEquals(AcceptanceDecision.REJECTED, c.viewFor(humanPrincipal).effectiveAcceptances.single().decision)
        append(c,10, AcceptanceRecorded(EventId("e10"), roundId = RoundId("r2"), record = AcceptanceRecord(human, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.ADDITIONAL, AcceptanceDecision.ACCEPTED, null)))
        assertEquals(AcceptanceDecision.REJECTED, c.viewFor(humanPrincipal).effectiveAcceptances.single().decision)
    }

    @Test fun dp09_sequence_gap_fail_closes() {
        val c = core()
        assertFailsWith<DomainViolation> {
            append(c,2, RoundOpened(EventId("e2"), roundId = RoundId("r1"), requiredReviewers = setOf(human)))
        }
        assertEquals(IntegrityStatus.RESTRICTED, c.restrictedDiagnostic().status)
        assertEquals(IntegrityFaultCode.SEQUENCE_GAP_OR_REORDER, c.restrictedDiagnostic().faultCode)
        assertEquals(0, c.restrictedDiagnostic().eventCount)
        assertFailsWith<DomainViolation> { c.viewFor(humanPrincipal) }
        assertFailsWith<DomainViolation> {
            append(c,1, RoundOpened(EventId("e1"), roundId = RoundId("r1"), requiredReviewers = setOf(human)))
        }
    }

    @Test fun unknown_schema_fails_closed() {
        val c = core()
        assertFailsWith<DomainViolation> {
            append(c,1, RoundOpened(EventId("e1"), schemaVersion = 2, roundId = RoundId("r1"), requiredReviewers = setOf(human)))
        }
        assertEquals(IntegrityFaultCode.UNKNOWN_SCHEMA, c.restrictedDiagnostic().faultCode)
    }

    @Test fun acceptance_is_human_only() {
        val c = core()
        append(c,1, RoundOpened(EventId("e1"), roundId = RoundId("r1"), requiredReviewers = setOf(human)))
        append(c,2, OpinionSubmitted(EventId("e2"), roundId = RoundId("r1"), reviewerId = human, evidence = ref("opinion")))
        append(c,3, RoundClosed(EventId("e3"), roundId = RoundId("r1"), closure = RoundClosure.COMPLETE))
        append(c,4, DeliverableVersionSubmitted(EventId("e4"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("body")))
        assertFailsWith<DomainViolation> {
            append(c,5, AcceptanceRecorded(EventId("e5"), roundId = RoundId("r1"), record = AcceptanceRecord(ai, DeliverableId("d1"), VersionId("v1"), hash, AcceptanceKind.INITIAL, AcceptanceDecision.ACCEPTED, null)), aiPrincipal)
        }
    }

    @Test fun inv6_trace_event_contract_has_no_body_fields() {
        val forbidden = setOf("body", "content", "text", "rawPayload", "attachment")
        val eventTypes = listOf(RoundOpened::class.java, OpinionSubmitted::class.java, RoundClosed::class.java, DeliverableVersionSubmitted::class.java, AcceptanceRecorded::class.java, IntegrityFaultRaised::class.java)
        assertTrue(eventTypes.flatMap { it.declaredFields.toList() }.none { it.name in forbidden })
    }

    @Test fun integrity_fault_exposes_only_restricted_metadata() {
        val c = core()
        append(c,1, IntegrityFaultRaised(EventId("e1"), code = IntegrityFaultCode.EXPLICIT_FAULT), systemPrincipal)
        val diagnostic = c.restrictedDiagnostic()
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


    @Test fun duplicate_event_id_fails_closed() {
        val c = core()
        append(c,1, RoundOpened(EventId("e1"), roundId = RoundId("r1"), requiredReviewers = setOf(human)))
        assertFailsWith<DomainViolation> {
            append(c,2, RoundOpened(EventId("e1"), roundId = RoundId("r2"), requiredReviewers = setOf(human)))
        }
        assertEquals(IntegrityFaultCode.DUPLICATE_EVENT_ID, c.restrictedDiagnostic().faultCode)
        assertEquals(1, c.restrictedDiagnostic().lastAcceptedSequence)
    }

    @Test fun deliverable_version_is_immutable() {
        val c = core()
        append(c,1, DeliverableVersionSubmitted(EventId("e1"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("body")))
        assertFailsWith<DomainViolation> {
            append(c,2, DeliverableVersionSubmitted(EventId("e2"), deliverableId = DeliverableId("d1"), versionId = VersionId("v1"), evidence = ref("replacement", otherHash)))
        }
    }
}
