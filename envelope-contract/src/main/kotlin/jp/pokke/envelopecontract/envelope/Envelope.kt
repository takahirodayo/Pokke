package jp.pokke.envelopecontract.envelope

import jp.pokke.envelopecontract.hash.CanonicalRejection
import jp.pokke.envelopecontract.hash.CanonicalValue
import jp.pokke.envelopecontract.hash.EnvelopeHashes
import jp.pokke.envelopecontract.hash.RejectionKind
import jp.pokke.envelopecontract.hash.requireWellFormed

/**
 * Envelope 字段契約（WP-1、S-1）。
 *
 * EventEnvelope／RecordedEvent／Batch・Receipt の責務を分離する。
 * policyVersion 字段は EventEnvelope に設けず、null プレースホルダも
 * 置かない（A-11）。なお ApprovalGrant.policyVersion は別契約であり、
 * 本モジュールはそれに触れない。
 * ruleVersion の型と sourceKind の値集合は未確定（A-13／A-17）のため、
 * 型・値集合を先取りして確定しない。
 */

/** stream の同一性。必須・不変・省略不可（A-7／A-18）。 */
data class StreamIdentity(
    val workspaceId: String,
    /** 値集合の確定は stream 構成の設計合意に従う。ここでは列挙しない。 */
    val streamKind: String,
) {
    init {
        if (workspaceId.isEmpty()) {
            throw CanonicalRejection(RejectionKind.FORMAT_VIOLATION, "workspaceId must not be empty")
        }
        requireWellFormed(workspaceId, "workspaceId")
        if (!Regex("[A-Z][A-Z0-9_]*").matches(streamKind)) {
            throw CanonicalRejection(
                RejectionKind.FORMAT_VIOLATION,
                "streamKind must match [A-Z][A-Z0-9_]*",
            )
        }
    }
}

/** Reducer provenance。append／replay で分離し、暗黙コピーしない（A-10）。 */
data class ReducerProvenance(
    val reducerId: String,
    val reducerVersion: String,
    val reducerDigest: String,
) {
    init {
        if (reducerId.isEmpty() || reducerVersion.isEmpty()) {
            throw CanonicalRejection(
                RejectionKind.FORMAT_VIOLATION,
                "reducerId and reducerVersion must not be empty",
            )
        }
    }

    fun toCanonical(): CanonicalValue = CanonicalValue.TupleVal(
        listOf(
            CanonicalValue.Str(reducerId),
            CanonicalValue.Str(reducerVersion),
            CanonicalValue.Digest(reducerDigest),
        ),
    )
}

/**
 * Detector provenance。Reducer provenance とは分離し、検出記録にのみ置く。
 * 検出文脈はスカラー値のみのマップとし、字段集合は診断記録設計で確定する。
 */
data class DetectorProvenance(
    val detectorId: String,
    val detectorVersion: String,
    val context: CanonicalValue.MapVal,
) {
    init {
        if (detectorId.isEmpty() || detectorVersion.isEmpty()) {
            throw CanonicalRejection(
                RejectionKind.FORMAT_VIOLATION,
                "detectorId and detectorVersion must not be empty",
            )
        }
        for ((_, value) in context.entries) {
            val scalar = value is CanonicalValue.Str || value is CanonicalValue.IntVal ||
                value is CanonicalValue.Bool || value == CanonicalValue.Null
            if (!scalar) {
                throw CanonicalRejection(
                    RejectionKind.FORMAT_VIOLATION,
                    "detector context values must be scalar (s/i/b/n)",
                )
            }
        }
    }

    fun toCanonical(): CanonicalValue = CanonicalValue.TupleVal(
        listOf(
            CanonicalValue.Str(detectorId),
            CanonicalValue.Str(detectorVersion),
            context,
        ),
    )
}

/** Append 経路の分類。Append 時に確定・記録し Replay 時に変更しない（A-16）。 */
enum class AppendPathClass { COMMAND_BATCH, SINGLE_APPEND }

/**
 * 採番前の Event Envelope。sequence と storedEnvelopeHash は持たない。
 * それらを持つのは [RecordedEvent] の責務であり、混同を型で防ぐ。
 */
data class EventEnvelope(
    val eventId: String,
    val eventType: String,
    val schemaVersion: Long,
    val eventHashEncodingVersion: Long = EnvelopeHashes.ENCODING_VERSION,
    val ruleSetId: String,
    /** 型未確定（A-13）。IntVal または Str のスロット。 */
    val ruleVersion: CanonicalValue,
    val ruleDigest: String,
    val ruleBundleCanonicalizationVersion: Long,
    /** 条件付き必須。条件外は null で表し、符号化時に N/A スロットへ変換する。 */
    val appendReducerProvenance: ReducerProvenance?,
    val replayReducerProvenance: ReducerProvenance?,
    val detectorProvenance: DetectorProvenance?,
    /** 値集合未確定（A-17）。形式のみ検証し、帰属認可は検証側の責務。 */
    val sourceKind: String,
    val sourceId: String,
    val appendPathClass: AppendPathClass,
    val payloadHash: String,
) {
    init {
        if (eventId.isEmpty() || ruleSetId.isEmpty() || sourceId.isEmpty()) {
            throw CanonicalRejection(
                RejectionKind.FORMAT_VIOLATION,
                "eventId, ruleSetId and sourceId must not be empty",
            )
        }
        if (ruleVersion !is CanonicalValue.IntVal && ruleVersion !is CanonicalValue.Str) {
            throw CanonicalRejection(
                RejectionKind.FORMAT_VIOLATION,
                "ruleVersion slot must be an integer or string typed value",
            )
        }
    }

    /** preAppend Hash 入力への変換。provenance 条件外は N/A スロットとして明示する。 */
    fun toPreAppendInput(): EnvelopeHashes.PreAppendInput = EnvelopeHashes.PreAppendInput(
        eventId = eventId,
        eventType = eventType,
        schemaVersion = schemaVersion,
        ruleSetId = ruleSetId,
        ruleVersion = ruleVersion,
        ruleDigest = ruleDigest,
        ruleBundleCanonicalizationVersion = ruleBundleCanonicalizationVersion,
        appendReducerProvenance = appendReducerProvenance?.toCanonical()
            ?: CanonicalValue.NotApplicable,
        replayReducerProvenance = replayReducerProvenance?.toCanonical()
            ?: CanonicalValue.NotApplicable,
        detectorProvenance = detectorProvenance?.toCanonical()
            ?: CanonicalValue.NotApplicable,
        sourceKind = CanonicalValue.EnumVal(sourceKind),
        sourceId = sourceId,
        appendPathClass = appendPathClass.name,
        payloadHash = payloadHash,
        eventHashEncodingVersion = eventHashEncodingVersion,
    )

    fun preAppendEnvelopeHash(): String =
        EnvelopeHashes.preAppendEnvelopeHash(toPreAppendInput())
}

/**
 * 保存済み Event。sequence・streamIdentity・storedEnvelopeHash を持つ。
 * 保存 bytes Digest は storedEnvelopeHash 入力への必須包含であり、
 * 字段として保持するかは接続 Unit の物理設計で確定する。
 */
data class RecordedEvent(
    val envelope: EventEnvelope,
    val streamIdentity: StreamIdentity,
    val sequence: Long,
    val preAppendEnvelopeHash: String,
    val storedBytesDigest: String,
    val storedEnvelopeHash: String,
) {
    init {
        if (sequence < 1) {
            throw CanonicalRejection(RejectionKind.FORMAT_VIOLATION, "sequence must be at least 1")
        }
        for ((field, digest) in listOf(
            "preAppendEnvelopeHash" to preAppendEnvelopeHash,
            "storedBytesDigest" to storedBytesDigest,
            "storedEnvelopeHash" to storedEnvelopeHash,
        )) {
            if (digest.length != 64 ||
                digest.any { it !in '0'..'9' && it !in 'a'..'f' }
            ) {
                throw CanonicalRejection(
                    RejectionKind.FORMAT_VIOLATION,
                    "$field must be 64 lowercase hex characters",
                )
            }
        }
    }

    /** storedEnvelopeHash を再計算する。保存値の書き換えはしない。 */
    fun recomputeStoredEnvelopeHash(): String = EnvelopeHashes.storedEnvelopeHash(
        workspaceId = streamIdentity.workspaceId,
        streamKind = streamIdentity.streamKind,
        sequence = sequence,
        eventId = envelope.eventId,
        eventType = envelope.eventType,
        schemaVersion = envelope.schemaVersion,
        preAppendEnvelopeHash = preAppendEnvelopeHash,
        storedBytesDigest = storedBytesDigest,
        eventHashEncodingVersion = envelope.eventHashEncodingVersion,
    )
}

/**
 * COMMAND_BATCH の Receipt。eventBatchHash による束縛を表す。
 * SINGLE_APPEND では Receipt／eventBatchHash 自体を作らない。
 * storedEnvelopeHash で Receipt 照合を代替しない。
 */
class BatchReceipt(
    eventIds: List<String>,
    val eventBatchHash: String,
) {
    val eventIds: List<String> =
        java.util.Collections.unmodifiableList(ArrayList(eventIds))

    init {
        if (this.eventIds.isEmpty()) {
            throw CanonicalRejection(
                RejectionKind.FORMAT_VIOLATION,
                "COMMAND_BATCH receipt must contain at least one event",
            )
        }
        if (this.eventIds.any { it.isEmpty() } ||
            this.eventIds.size != this.eventIds.toSet().size
        ) {
            throw CanonicalRejection(
                RejectionKind.FORMAT_VIOLATION,
                "COMMAND_BATCH receipt eventIds must be non-empty and unique",
            )
        }
        if (eventBatchHash.length != 64 ||
            eventBatchHash.any { it !in '0'..'9' && it !in 'a'..'f' }
        ) {
            throw CanonicalRejection(
                RejectionKind.FORMAT_VIOLATION,
                "eventBatchHash must be 64 lowercase hex characters",
            )
        }
    }

    /**
     * data classから通常classへの変更に伴う互換性（R-02）:
     * copyは明示提供し差し替え時も所有コピー・検証を通す。
     * componentN／destructuringは提供しない（呼出側は字段名で参照する）。
     */
    fun copy(
        eventIds: List<String> = this.eventIds,
        eventBatchHash: String = this.eventBatchHash,
    ): BatchReceipt = BatchReceipt(eventIds, eventBatchHash)
    override fun equals(other: Any?) =
        other is BatchReceipt && eventIds == other.eventIds &&
            eventBatchHash == other.eventBatchHash
    override fun hashCode() = 31 * eventIds.hashCode() + eventBatchHash.hashCode()
    override fun toString() = "BatchReceipt(eventIds=$eventIds, eventBatchHash=$eventBatchHash)"
}
