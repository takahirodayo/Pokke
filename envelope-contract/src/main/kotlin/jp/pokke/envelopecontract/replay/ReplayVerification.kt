package jp.pokke.envelopecontract.replay

import jp.pokke.envelopecontract.envelope.DetectorProvenance
import jp.pokke.envelopecontract.envelope.RecordedEvent
import jp.pokke.envelopecontract.envelope.StreamIdentity
import jp.pokke.envelopecontract.hash.CanonicalRejection
import jp.pokke.envelopecontract.hash.EnvelopeHashes
import jp.pokke.envelopecontract.hash.RejectionKind
import jp.pokke.envelopecontract.hash.sha256Hex

/**
 * Replay Fail-closed 検証（WP-4、S-4）。
 *
 * 部分 Replay は禁止する。字段欠落・digest 不一致・未知版・Hash 改変・
 * 未知 EventType／schemaVersion・Legacy 混入・資源制限超過のいずれでも、
 * 途中までの状態を Replay 完了として提示せず全体を安全停止する。
 * Replay 結果は履歴の内容と契約だけで決まり、実行環境の資源制限で
 * 意味が変わってはならない。保存済み履歴を読み飛ばすこともしない。
 * Domain Replay 接続・起動 UX（J-2）ではない。
 */

/** 安全停止の診断記録。履歴外に置き、detector provenance を伴う。 */
data class ReplayDiagnostic(
    val reason: String,
    val kind: RejectionKind,
    val atSequence: Long?,
    val detectorProvenance: DetectorProvenance?,
)

/** Replay 検証結果。成功か全体安全停止かの二択で、部分成功は表せない。 */
sealed interface ReplayResult {
    /** 完全検証済み。実保存 bytes と storedBytesDigest の照合まで実施した場合のみ。 */
    data class Verified(
        val eventCount: Int,
        val lastSequence: Long?,
    ) : ReplayResult

    /**
     * 構造・Hash・順序は検証できたが、実保存 bytes と storedBytesDigest の
     * 照合は未実施。完全検証済み（[Verified]）とは別の結果であり、
     * 後続処理はこれを完全検証済みとして扱ってはならない。
     */
    data class DigestUnverified(
        val eventCount: Int,
        val lastSequence: Long?,
    ) : ReplayResult

    data class SafeStop(val diagnostic: ReplayDiagnostic) : ReplayResult
}

/**
 * 実保存 payload bytes の供給ポート（Major 3 の接続契約）。
 *
 * storedEnvelopeHash の再計算は保存済み storedBytesDigest を入力とするため、
 * それだけでは「実保存 bytes が Digest と一致すること」は確認できない。
 * 接続先なしの Phase GO-1 範囲では、実 bytes の取得方法（Store の物理配置）は
 * 決めず、接続 Unit がこのポートで実保存 bytes を供給する契約だけを固定する。
 * ポートが渡された場合、Replay は各 Record について
 * SHA-256(実 bytes) == storedBytesDigest を照合し、不一致・取得不能は
 * 全体安全停止とする。ポートが渡されない場合、結果の
 * [ReplayResult.Verified.storedBytesDigestVerified] は false となり、
 * Digest 照合済みとは扱わない。
 */
fun interface StoredPayloadBytesPort {
    /** [record] に対応する実保存 payload bytes。取得できない場合は null。 */
    fun storedPayloadBytes(record: RecordedEvent): ByteArray?
}

/**
 * 検証条件。allowlist は呼び出し側が明示する。
 * 製品 EventType の確定は本モジュールの責務ではない。
 */
data class ReplayPolicy(
    val allowedEventTypes: Set<String>,
    val allowedSchemaVersions: Set<Long>,
    /** 処理可能な最大 Event 数。超過時は全体安全停止（読み飛ばし禁止）。 */
    val maxEvents: Int = Int.MAX_VALUE,
    val detectorProvenance: DetectorProvenance? = null,
)

object ReplayVerifier {

    /**
     * [expectedStreamIdentity] の履歴として検証する。異なる Workspace／
     * Stream の Event が混在した場合は全体安全停止とする。
     * [storedPayloadBytesPort] が渡された場合のみ実保存 bytes と
     * storedBytesDigest の照合まで実施する。
     */
    fun verify(
        records: List<RecordedEvent>,
        expectedStreamIdentity: StreamIdentity,
        policy: ReplayPolicy,
        storedPayloadBytesPort: StoredPayloadBytesPort? = null,
    ): ReplayResult {
        fun stop(reason: String, kind: RejectionKind, atSequence: Long?): ReplayResult =
            ReplayResult.SafeStop(
                ReplayDiagnostic(reason, kind, atSequence, policy.detectorProvenance),
            )

        if (records.size > policy.maxEvents) {
            return stop(
                "resource limit exceeded: ${records.size} events exceeds ${policy.maxEvents}; " +
                    "whole replay stops, no partial state is presented",
                RejectionKind.RESOURCE_LIMIT_EXCEEDED,
                null,
            )
        }
        // M6: Replay は常に Sequence=1 から検証する。途中開始は部分 Replay であり禁止。
        var expectedSequence = 1L
        val seenEventIds = HashSet<String>()
        for ((index, record) in records.withIndex()) {
            val envelope = record.envelope
            if (record.streamIdentity != expectedStreamIdentity) {
                return stop(
                    "streamIdentity mismatch: expected $expectedStreamIdentity, " +
                        "found ${record.streamIdentity}; mixed workspace/stream history is rejected",
                    RejectionKind.FORMAT_VIOLATION,
                    record.sequence,
                )
            }
            if (record.sequence != expectedSequence) {
                return stop(
                    "sequence discontinuity: expected $expectedSequence, found ${record.sequence}",
                    RejectionKind.FORMAT_VIOLATION,
                    record.sequence,
                )
            }
            if (!seenEventIds.add(envelope.eventId)) {
                return stop(
                    "duplicate eventId '${envelope.eventId}' in history",
                    RejectionKind.APPEND_ACCEPTANCE_VIOLATION,
                    record.sequence,
                )
            }
            if (envelope.eventHashEncodingVersion != EnvelopeHashes.ENCODING_VERSION) {
                // Legacy（旧版）混入は意味論 Replay へ進めず安全停止する。
                // Hash 検証成功と意味論 Replay 可否は分離する（U-1／A-21）。
                return stop(
                    "unsupported eventHashEncodingVersion ${envelope.eventHashEncodingVersion}; " +
                        "legacy records are not replayed semantically",
                    RejectionKind.FORMAT_VIOLATION,
                    record.sequence,
                )
            }
            if (envelope.eventType !in policy.allowedEventTypes) {
                return stop(
                    "unknown eventType '${envelope.eventType}'",
                    RejectionKind.FORMAT_VIOLATION,
                    record.sequence,
                )
            }
            if (envelope.schemaVersion !in policy.allowedSchemaVersions) {
                return stop(
                    "unknown schemaVersion ${envelope.schemaVersion}",
                    RejectionKind.FORMAT_VIOLATION,
                    record.sequence,
                )
            }
            try {
                val recomputedPreAppend = envelope.preAppendEnvelopeHash()
                if (recomputedPreAppend != record.preAppendEnvelopeHash) {
                    return stop(
                        "preAppendEnvelopeHash mismatch (possible tampering)",
                        RejectionKind.FORMAT_VIOLATION,
                        record.sequence,
                    )
                }
                val recomputedStored = record.recomputeStoredEnvelopeHash()
                if (recomputedStored != record.storedEnvelopeHash) {
                    return stop(
                        "storedEnvelopeHash mismatch (possible tampering or row transplant)",
                        RejectionKind.FORMAT_VIOLATION,
                        record.sequence,
                    )
                }
            } catch (e: CanonicalRejection) {
                return stop(e.message ?: "canonical rejection", e.kind, record.sequence)
            }
            if (storedPayloadBytesPort != null) {
                val actualBytes = storedPayloadBytesPort.storedPayloadBytes(record)
                    ?: return stop(
                        "stored payload bytes unavailable; digest cannot be verified",
                        RejectionKind.FORMAT_VIOLATION,
                        record.sequence,
                    )
                if (sha256Hex(actualBytes) != record.storedBytesDigest) {
                    return stop(
                        "storedBytesDigest does not match actual stored payload bytes " +
                            "(possible tampering)",
                        RejectionKind.FORMAT_VIOLATION,
                        record.sequence,
                    )
                }
            }
            if (index < records.lastIndex) {
                if (expectedSequence == Long.MAX_VALUE) {
                    return stop(
                        "sequence overflow: next sequence would exceed Long.MAX_VALUE",
                        RejectionKind.FORMAT_VIOLATION,
                        record.sequence,
                    )
                }
                expectedSequence += 1
            }
        }
        return if (storedPayloadBytesPort != null) {
            ReplayResult.Verified(
                eventCount = records.size,
                lastSequence = records.lastOrNull()?.sequence,
            )
        } else {
            ReplayResult.DigestUnverified(
                eventCount = records.size,
                lastSequence = records.lastOrNull()?.sequence,
            )
        }
    }
}
