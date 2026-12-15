package jp.pokke.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class EventIntegrityTest {
    private fun pending(event: DomainEvent, source: String = "human-1") =
        PendingEvent(event, EventSourceKind.HUMAN, source)

    @Test
    fun pendingAndRecordedEnvelopeHashesMatch() {
        val item = pending(WorkCreated(EventId("event-1"), workId = WorkId("work-1")))
        val recorded = RecordedEvent(1L, item.event, item.sourceKind, item.sourceId)
        assertEquals(EventEnvelopeHasher.hash(item), EventEnvelopeHasher.hash(recorded))
        assertEquals(EventBatchHasher.hashPending(listOf(item)), EventBatchHasher.hashRecorded(listOf(recorded)))
    }

    @Test
    fun reviewerSetOrderDoesNotChangeRoundOpenedHash() {
        val a = pending(RoundOpened(
            EventId("event-round"), roundId = RoundId("round-1"),
            requiredReviewers = linkedSetOf(MemberId("reviewer-b"), MemberId("reviewer-a"))
        ))
        val b = pending(RoundOpened(
            EventId("event-round"), roundId = RoundId("round-1"),
            requiredReviewers = linkedSetOf(MemberId("reviewer-a"), MemberId("reviewer-b"))
        ))
        assertEquals(EventEnvelopeHasher.hash(a), EventEnvelopeHasher.hash(b))
    }

    @Test
    fun sourceProvenanceChangesEnvelopeHash() {
        val event = WorkCreated(EventId("event-1"), workId = WorkId("work-1"))
        assertNotEquals(
            EventEnvelopeHasher.hash(pending(event, "human-1")),
            EventEnvelopeHasher.hash(pending(event, "human-2"))
        )
    }

    @Test
    fun payloadChangeChangesEnvelopeHash() {
        val a = pending(WorkCreated(EventId("event-1"), workId = WorkId("work-1")))
        val b = pending(WorkCreated(EventId("event-1"), workId = WorkId("work-2")))
        assertNotEquals(EventEnvelopeHasher.hash(a), EventEnvelopeHasher.hash(b))
    }

    @Test
    fun eventOrderChangesBatchHash() {
        val first = pending(WorkCreated(EventId("event-1"), workId = WorkId("work-1")))
        val second = pending(WorkCompleted(EventId("event-2"), workId = WorkId("work-1")))
        assertNotEquals(
            EventBatchHasher.hashPending(listOf(first, second)),
            EventBatchHasher.hashPending(listOf(second, first))
        )
    }

    @Test
    fun evidenceMetadataChangesEnvelopeHash() {
        val a = pending(DeliverableVersionSubmitted(
            EventId("event-1"), deliverableId = DeliverableId("deliverable-1"),
            versionId = VersionId("version-1"),
            evidence = EvidenceRef(BodyRef("body-1"), "a".repeat(64), 10L, "text/plain")
        ))
        val b = pending(DeliverableVersionSubmitted(
            EventId("event-1"), deliverableId = DeliverableId("deliverable-1"),
            versionId = VersionId("version-1"),
            evidence = EvidenceRef(BodyRef("body-1"), "b".repeat(64), 10L, "text/plain")
        ))
        assertNotEquals(EventEnvelopeHasher.hash(a), EventEnvelopeHasher.hash(b))
    }
}
