package jp.pokke.core

@JvmInline value class MemberId(val value: String) { init { require(value.isNotBlank()) } }
@JvmInline value class RoundId(val value: String) { init { require(value.isNotBlank()) } }
@JvmInline value class DeliverableId(val value: String) { init { require(value.isNotBlank()) } }
@JvmInline value class VersionId(val value: String) { init { require(value.isNotBlank()) } }
@JvmInline value class EventId(val value: String) { init { require(value.isNotBlank()) } }
@JvmInline value class BodyRef(val value: String) { init { require(value.isNotBlank()) } }
@JvmInline value class PrincipalToken(val value: String) { init { require(value.isNotBlank()) } }
fun interface MemberPrincipalVerifier { fun resolve(token: PrincipalToken): MemberId? }

enum class MemberKind { HUMAN, AI }
data class EvidenceRef(val ref: BodyRef, val sha256: String, val byteLength: Long, val mediaType: String) {
    init { require(sha256.matches(Regex("[a-fA-F0-9]{64}"))); require(byteLength >= 0); require(mediaType.isNotBlank()) }
}
enum class RoundClosure { COMPLETE, INCOMPLETE }
enum class AcceptanceKind { INITIAL, RECHECK_REPLACEMENT, ADDITIONAL }
enum class AcceptanceDecision { ACCEPTED, REJECTED, WITHDRAWN }
enum class IntegrityStatus { HEALTHY, RESTRICTED }
enum class IntegrityFaultCode { UNKNOWN_SCHEMA, SEQUENCE_GAP_OR_REORDER, DUPLICATE_EVENT_ID, EXPLICIT_FAULT }
data class DeliverableVersion(val deliverableId: DeliverableId, val versionId: VersionId, val evidence: EvidenceRef)
data class AcceptanceRecord(val actorId: MemberId, val deliverableId: DeliverableId, val versionId: VersionId, val contentHash: String, val kind: AcceptanceKind, val decision: AcceptanceDecision, val reasonRef: BodyRef?) {
    init { require(contentHash.matches(Regex("[a-fA-F0-9]{64}"))) }
}
sealed interface DomainEvent { val eventId: EventId; val sequence: Long; val schemaVersion: Int }
data class RoundOpened(override val eventId: EventId, override val sequence: Long, override val schemaVersion: Int = 1, val roundId: RoundId, val requiredReviewers: Set<MemberId>) : DomainEvent
data class OpinionSubmitted(override val eventId: EventId, override val sequence: Long, override val schemaVersion: Int = 1, val roundId: RoundId, val reviewerId: MemberId, val evidence: EvidenceRef) : DomainEvent
data class RoundClosed(override val eventId: EventId, override val sequence: Long, override val schemaVersion: Int = 1, val roundId: RoundId, val closure: RoundClosure) : DomainEvent
data class DeliverableVersionSubmitted(override val eventId: EventId, override val sequence: Long, override val schemaVersion: Int = 1, val deliverableId: DeliverableId, val versionId: VersionId, val evidence: EvidenceRef) : DomainEvent
data class AcceptanceRecorded(override val eventId: EventId, override val sequence: Long, override val schemaVersion: Int = 1, val roundId: RoundId, val record: AcceptanceRecord) : DomainEvent
data class IntegrityFaultRaised(override val eventId: EventId, override val sequence: Long, override val schemaVersion: Int = 1, val code: IntegrityFaultCode) : DomainEvent
data class IntegrityFaultCleared(override val eventId: EventId, override val sequence: Long, override val schemaVersion: Int = 1, val recoveryReference: BodyRef) : DomainEvent
data class RoundView(val roundId: RoundId, val closure: RoundClosure?, val ownOpinion: EvidenceRef?, val visibleOpinions: Map<MemberId, EvidenceRef>)
data class MemberView(val memberId: MemberId, val rounds: List<RoundView>, val deliverables: List<DeliverableVersion>, val effectiveAcceptances: List<AcceptanceRecord>, val integrityStatus: IntegrityStatus)
data class RestrictedDiagnostic(val status: IntegrityStatus, val faultCode: IntegrityFaultCode?, val lastAcceptedSequence: Long, val eventCount: Int)
class DomainViolation(message: String) : IllegalStateException(message)
