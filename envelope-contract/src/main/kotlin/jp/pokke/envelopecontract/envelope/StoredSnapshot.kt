package jp.pokke.envelopecontract.envelope

import jp.pokke.envelopecontract.hash.CanonicalRejection
import jp.pokke.envelopecontract.hash.CanonicalValue
import jp.pokke.envelopecontract.hash.EnvelopeHashes
import jp.pokke.envelopecontract.hash.RejectionKind
import jp.pokke.envelopecontract.hash.ResourceLimits
import jp.pokke.envelopecontract.hash.sha256Hex

/**
 * 実保存bytesの不変snapshot（R-01／A-6）。
 *
 * 構築時点でbytesを所有コピーし、Digestはその同一コピーから計算する。
 * 呼出側配列の後続変更・取得したbytesコピーの変更はsnapshotへ影響しない。
 * Digestだけを別途渡す経路では「Digest計算対象と実保存bytesが同一」
 * であることを型で保証できないため、保存境界では本型を使う。
 */
class StoredBytesSnapshot private constructor(ownedBytes: ByteArray) {
    private val ownedBytes: ByteArray = ownedBytes.copyOf()

    /** snapshotのbyte長。 */
    val size: Int get() = ownedBytes.size

    /** 同一snapshotから計算したSHA-256小文字hex。 */
    val digest: String = sha256Hex(this.ownedBytes)

    /** 毎回コピーを返す。内部配列を変更できない。 */
    val bytes: ByteArray get() = ownedBytes.copyOf()

    override fun equals(other: Any?): Boolean =
        other is StoredBytesSnapshot && ownedBytes.contentEquals(other.ownedBytes)

    override fun hashCode(): Int = ownedBytes.contentHashCode()

    override fun toString(): String =
        "StoredBytesSnapshot(size=$size, digest=$digest)"

    companion object {
        /** [bytes]を所有コピーしてsnapshot化する。 */
        fun of(bytes: ByteArray): StoredBytesSnapshot = StoredBytesSnapshot(bytes)
    }
}

/**
 * typed payloadのcanonical bytesとpayloadHashを同一snapshotに束縛する型。
 *
 * canonical bytesを1回だけ生成し、payloadHashはそのbytesから計算する。
 * payloadHashはDesign Fix済みのCandidate A（typed canonical payload bytes）
 * から算出する。Candidate B（物理保存bytes）は採用しない。
 * 物理保存形式そのもの（canonical bytesをそのまま保存するか、別形式か）は
 * このDesign Fixの対象外であり、接続Unit側で別途決定する。
 */
class PayloadSnapshot private constructor(
    val eventType: String,
    val schemaVersion: Long,
    val encodingVersion: Long,
    val payload: CanonicalValue.MapVal,
    canonicalBytes: ByteArray,
    val payloadHash: String,
) {
    private val ownedCanonicalBytes: ByteArray = canonicalBytes.copyOf()

    /** canonical payload bytesのコピーを毎回返す。 */
    val canonicalBytes: ByteArray get() = ownedCanonicalBytes.copyOf()

    /**
     * canonical bytes自体を保存bytesとする場合のsnapshot。
     * 物理保存形式としてこれを採用するかは接続Unitの設計判断であり、
     * 本メソッドの存在はその確定ではない。
     */
    fun asStoredBytesSnapshot(): StoredBytesSnapshot =
        StoredBytesSnapshot.of(ownedCanonicalBytes)

    override fun equals(other: Any?): Boolean =
        other is PayloadSnapshot &&
            eventType == other.eventType &&
            schemaVersion == other.schemaVersion &&
            encodingVersion == other.encodingVersion &&
            payload == other.payload &&
            payloadHash == other.payloadHash

    override fun hashCode(): Int {
        var result = eventType.hashCode()
        result = 31 * result + schemaVersion.hashCode()
        result = 31 * result + encodingVersion.hashCode()
        result = 31 * result + payload.hashCode()
        result = 31 * result + payloadHash.hashCode()
        return result
    }

    override fun toString(): String =
        "PayloadSnapshot(eventType=$eventType, schemaVersion=$schemaVersion, " +
            "payloadHash=$payloadHash)"

    companion object {
        /** typed payloadからcanonical bytesとpayloadHashを同一生成で束縛する。 */
        fun of(
            eventType: String,
            schemaVersion: Long,
            payload: CanonicalValue.MapVal,
            encodingVersion: Long = EnvelopeHashes.ENCODING_VERSION,
            limits: ResourceLimits = ResourceLimits(),
        ): PayloadSnapshot {
            val canonical = EnvelopeHashes.payloadCanonicalBytes(
                eventType, schemaVersion, encodingVersion, payload, limits,
            )
            return PayloadSnapshot(
                eventType = eventType,
                schemaVersion = schemaVersion,
                encodingVersion = encodingVersion,
                payload = payload,
                canonicalBytes = canonical.bytes,
                payloadHash = canonical.sha256Hex,
            )
        }
    }
}

/**
 * Envelopeとtyped payload snapshotの束縛（R-01）。
 *
 * eventType／schemaVersion／encodingVersion／payloadHashがsnapshotと
 * 一致しないEnvelopeは構築時点で拒否する。呼出側が渡したHashとpayloadの
 * 不整合をAppend前に検出するための境界であり、stage・commitは行わない。
 */
class PreparedAppendEvent(
    val envelope: EventEnvelope,
    val payloadSnapshot: PayloadSnapshot,
) {
    init {
        if (envelope.eventType != payloadSnapshot.eventType ||
            envelope.schemaVersion != payloadSnapshot.schemaVersion ||
            envelope.eventHashEncodingVersion != payloadSnapshot.encodingVersion ||
            envelope.payloadHash != payloadSnapshot.payloadHash
        ) {
            throw CanonicalRejection(
                RejectionKind.FORMAT_VIOLATION,
                "envelope payloadHash does not match the typed payload snapshot",
            )
        }
    }

    override fun equals(other: Any?): Boolean =
        other is PreparedAppendEvent &&
            envelope == other.envelope &&
            payloadSnapshot == other.payloadSnapshot

    override fun hashCode(): Int =
        31 * envelope.hashCode() + payloadSnapshot.hashCode()

    override fun toString(): String =
        "PreparedAppendEvent(eventId=${envelope.eventId}, " +
            "payloadHash=${payloadSnapshot.payloadHash})"
}
