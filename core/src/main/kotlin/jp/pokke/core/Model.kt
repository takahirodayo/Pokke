package jp.pokke.core

@JvmInline value class MemberId(val value: String) { init { require(value.isNotBlank()) } }
@JvmInline value class RoundId(val value: String) { init { require(value.isNotBlank()) } }
@JvmInline value class WorkId(val value: String) { init { require(value.isNotBlank()) } }
@JvmInline value class StopRequestId(val value: String) { init { require(value.isNotBlank()) } }
@JvmInline value class DeliverableId(val value: String) { init { require(value.isNotBlank()) } }
@JvmInline value class VersionId(val value: String) { init { require(value.isNotBlank()) } }
@JvmInline value class EventId(val value: String) { init { require(value.isNotBlank()) } }
@JvmInline value class BodyRef(val value: String) { init { require(value.isNotBlank()) } }
@JvmInline value class PrincipalToken(val value: String) { init { require(value.isNotBlank()) } }
enum class PrincipalKind { HUMAN, AI, SYSTEM }
data class PrincipalIdentity(val memberId: MemberId?, val kind: PrincipalKind) {
    init { require((kind == PrincipalKind.SYSTEM) == (memberId == null)) }
}
fun interface PrincipalVerifier { fun resolve(token: PrincipalToken): PrincipalIdentity? }

enum class MemberKind { HUMAN, AI }
enum class WorkState { ACTIVE, COMPLETED, INTERRUPTED }
enum class StopResolution { REQUESTED, INCOMPLETE, CONFIRMED, CONTRADICTORY }
data class EvidenceRef(val ref: BodyRef, val sha256: String, val byteLength: Long, val mediaType: String) {
    init { require(sha256.matches(Regex("[a-fA-F0-9]{64}"))); require(byteLength >= 0); require(mediaType.isNotBlank()) }
}
enum class RoundClosure { COMPLETE, INCOMPLETE }
enum class RoundPurpose { DISCUSSION, DELIVERABLE_REVIEW }
enum class EventSourceKind { HUMAN, AI, SYSTEM }

/** Read authorization is explicit; implementations must deny when no grant exists. */
interface AccessPolicy {
    fun canReadWork(memberId: MemberId, workId: WorkId): Boolean
    fun canReadDeliverable(memberId: MemberId, deliverableId: DeliverableId): Boolean
    fun canReadRound(memberId: MemberId, roundId: RoundId): Boolean
    fun canReadAcceptance(memberId: MemberId, record: AcceptanceRecord): Boolean
    fun canReadContext(memberId: MemberId, contextRef: BodyRef): Boolean
}
data class RecordedEvent(val sequence: Long, val event: DomainEvent, val sourceKind: EventSourceKind, val sourceId: String) {
    init {
        require(sequence > 0)
        require(sourceId.isNotBlank())
    }
}
enum class AcceptanceKind { INITIAL, RECHECK_REPLACEMENT, ADDITIONAL }
enum class AcceptanceDecision { ACCEPTED, REJECTED, WITHDRAWN }
enum class IntegrityStatus { HEALTHY, RESTRICTED }
enum class IntegrityFaultCode { MALFORMED_ENVELOPE, SOURCE_ROLE_MISMATCH, UNKNOWN_SCHEMA, SEQUENCE_GAP_OR_REORDER, DUPLICATE_EVENT_ID, INVALID_DOMAIN_TRANSITION, DOUBLE_TERMINAL, EXPLICIT_FAULT }
data class DeliverableVersion(val deliverableId: DeliverableId, val versionId: VersionId, val evidence: EvidenceRef)
data class AcceptanceRecord(val actorId: MemberId, val deliverableId: DeliverableId, val versionId: VersionId, val contentHash: String, val kind: AcceptanceKind, val decision: AcceptanceDecision, val reasonRef: BodyRef?) {
    init { require(contentHash.matches(Regex("[a-fA-F0-9]{64}"))) }
}
sealed interface DomainEvent { val eventId: EventId; val schemaVersion: Int }
data class WorkCreated(override val eventId: EventId, override val schemaVersion: Int = 1, val workId: WorkId) : DomainEvent
data class WorkCompleted(override val eventId: EventId, override val schemaVersion: Int = 1, val workId: WorkId) : DomainEvent
data class StopRequested(override val eventId: EventId, override val schemaVersion: Int = 1, val workId: WorkId, val stopRequestId: StopRequestId) : DomainEvent
data class StopConfirmed(override val eventId: EventId, override val schemaVersion: Int = 1, val workId: WorkId, val stopRequestId: StopRequestId) : DomainEvent
data class WorkStateChanged(override val eventId: EventId, override val schemaVersion: Int = 1, val workId: WorkId, val state: WorkState, val stopRequestId: StopRequestId? = null) : DomainEvent
data class RoundOpened(override val eventId: EventId, override val schemaVersion: Int = 2, val roundId: RoundId, val requiredReviewers: Set<MemberId>, val purpose: RoundPurpose = RoundPurpose.DISCUSSION, val deliverableId: DeliverableId? = null, val versionId: VersionId? = null) : DomainEvent
data class OpinionSubmitted(override val eventId: EventId, override val schemaVersion: Int = 1, val roundId: RoundId, val reviewerId: MemberId, val evidence: EvidenceRef) : DomainEvent
data class RoundClosed(override val eventId: EventId, override val schemaVersion: Int = 1, val roundId: RoundId, val closure: RoundClosure) : DomainEvent
data class DeliverableVersionSubmitted(override val eventId: EventId, override val schemaVersion: Int = 1, val deliverableId: DeliverableId, val versionId: VersionId, val evidence: EvidenceRef) : DomainEvent
data class AcceptanceRecorded(override val eventId: EventId, override val schemaVersion: Int = 1, val roundId: RoundId, val record: AcceptanceRecord) : DomainEvent
data class IntegrityFaultRaised(override val eventId: EventId, override val schemaVersion: Int = 1, val code: IntegrityFaultCode) : DomainEvent
data class IntegrityFaultCleared(override val eventId: EventId, override val schemaVersion: Int = 1, val recoveryReference: BodyRef) : DomainEvent
data class StopRequestView(val stopRequestId: StopRequestId, val resolution: StopResolution)
data class WorkView(val workId: WorkId, val state: WorkState, val stopRequests: List<StopRequestView>)
data class RoundView(val roundId: RoundId, val closure: RoundClosure?, val ownOpinion: EvidenceRef?, val visibleOpinions: Map<MemberId, EvidenceRef>, val purpose: RoundPurpose, val deliverableId: DeliverableId?, val versionId: VersionId?)
data class MemberView(val memberId: MemberId, val works: List<WorkView>, val rounds: List<RoundView>, val deliverables: List<DeliverableVersion>, val effectiveAcceptances: List<AcceptanceRecord>, val integrityStatus: IntegrityStatus)
data class RestrictedDiagnostic(val status: IntegrityStatus, val faultCode: IntegrityFaultCode?, val lastAcceptedSequence: Long, val eventCount: Int)
sealed interface ReplayResult {
    data class Healthy(val core: WorkspaceCore) : ReplayResult
    data class Restricted(val diagnostic: RestrictedDiagnostic) : ReplayResult
}
class DomainViolation(message: String) : IllegalStateException(message)
