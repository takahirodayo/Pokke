package jp.pokke.envelopecontract.replay

import jp.pokke.envelopecontract.envelope.AppendPathClass
import jp.pokke.envelopecontract.envelope.BatchReceipt
import jp.pokke.envelopecontract.envelope.DetectorProvenance
import jp.pokke.envelopecontract.envelope.RecordedEvent
import jp.pokke.envelopecontract.envelope.StreamIdentity
import jp.pokke.envelopecontract.hash.CanonicalDecoder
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

    /**
     * 入力されたrecords／receipts自体の整合は検証できたが、それらが
     * Storeの同一snapshot読取であること（Store-origin）は未証明。
     * 呼出側・テストFakeが組み立てた入力の検証成功をProduction Storeの
     * 読取証拠として扱ってはならない。
     */
    data class OriginUnverified(
        val eventCount: Int,
        val lastSequence: Long?,
        val digestVerified: Boolean,
        val receiptVerified: Boolean,
    ) : ReplayResult

    data class SafeStop(val diagnostic: ReplayDiagnostic) : ReplayResult
}

/**
 * Replay入力の出所区分。STORE_SNAPSHOTは接続Unitが「recordsとreceiptsを
 * 同一Store snapshot／transactionで読んだ」ことを主張する区分であり、
 * 本モジュールがその主張自体を証明するものではない。Production接続では
 * Providerのsnapshot読取契約とconformance証拠が別途必要である。
 */
enum class ReplayInputOrigin { STORE_SNAPSHOT, CALLER_SUPPLIED, TEST_FAKE }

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
class ReplayPolicy(
    allowedEventTypes: Set<String>,
    allowedSchemaVersions: Set<Long>,
    /** 処理可能な最大 Event 数。超過時は全体安全停止（読み飛ばし禁止）。 */
    val maxEvents: Int = Int.MAX_VALUE,
    val detectorProvenance: DetectorProvenance? = null,
) {
    // 呼出側setの後続変更を受けないよう所有コピーする（R-02）。
    val allowedEventTypes: Set<String> =
        java.util.Collections.unmodifiableSet(LinkedHashSet(allowedEventTypes))
    val allowedSchemaVersions: Set<Long> =
        java.util.Collections.unmodifiableSet(LinkedHashSet(allowedSchemaVersions))

    /** 互換のため明示提供する。差し替え時も所有コピーを通す。 */
    fun copy(
        allowedEventTypes: Set<String> = this.allowedEventTypes,
        allowedSchemaVersions: Set<Long> = this.allowedSchemaVersions,
        maxEvents: Int = this.maxEvents,
        detectorProvenance: DetectorProvenance? = this.detectorProvenance,
    ): ReplayPolicy = ReplayPolicy(
        allowedEventTypes, allowedSchemaVersions, maxEvents, detectorProvenance,
    )

    override fun equals(other: Any?): Boolean =
        other is ReplayPolicy &&
            allowedEventTypes == other.allowedEventTypes &&
            allowedSchemaVersions == other.allowedSchemaVersions &&
            maxEvents == other.maxEvents &&
            detectorProvenance == other.detectorProvenance

    override fun hashCode(): Int {
        var result = allowedEventTypes.hashCode()
        result = 31 * result + allowedSchemaVersions.hashCode()
        result = 31 * result + maxEvents
        result = 31 * result + (detectorProvenance?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String =
        "ReplayPolicy(allowedEventTypes=$allowedEventTypes, " +
            "allowedSchemaVersions=$allowedSchemaVersions, maxEvents=$maxEvents)"
}

object ReplayVerifier {

    /**
     * [expectedStreamIdentity] の履歴として検証する。異なる Workspace／
     * Stream の Event が混在した場合は全体安全停止とする。
     * [storedPayloadBytesPort] が渡された場合のみ実保存 bytes と
     * storedBytesDigest の照合まで実施する。
     */
    fun verify(
        recordsInput: List<RecordedEvent>,
        expectedStreamIdentity: StreamIdentity,
        policy: ReplayPolicy,
        storedPayloadBytesPort: StoredPayloadBytesPort? = null,
        verifyPayloadProjection: Boolean = false,
    ): ReplayResult {
        // R-08残余: コピー前に件数だけを上限と比較し、超過時は入力を
        // 走査・コピーせず安全停止する。
        if (recordsInput.size > policy.maxEvents) {
            return ReplayResult.SafeStop(
                ReplayDiagnostic(
                    "resource limit exceeded: ${recordsInput.size} events exceeds " +
                        "${policy.maxEvents}; whole replay stops, " +
                        "no partial state is presented",
                    RejectionKind.RESOURCE_LIMIT_EXCEEDED,
                    null,
                    policy.detectorProvenance,
                ),
            )
        }
        return verifyOwned(
            ArrayList(recordsInput), expectedStreamIdentity, policy,
            storedPayloadBytesPort, verifyPayloadProjection,
        )
    }

    /** 所有済みsnapshotに対する検証。入力コピーは呼出側で1回だけ行う。 */
    private fun verifyOwned(
        records: List<RecordedEvent>,
        expectedStreamIdentity: StreamIdentity,
        policy: ReplayPolicy,
        storedPayloadBytesPort: StoredPayloadBytesPort?,
        verifyPayloadProjection: Boolean,
    ): ReplayResult {
        fun stop(reason: String, kind: RejectionKind, atSequence: Long?): ReplayResult =
            ReplayResult.SafeStop(
                ReplayDiagnostic(reason, kind, atSequence, policy.detectorProvenance),
            )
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
                val suppliedBytes = storedPayloadBytesPort.storedPayloadBytes(record)
                    ?: return stop(
                        "stored payload bytes unavailable; digest cannot be verified",
                        RejectionKind.FORMAT_VIOLATION,
                        record.sequence,
                    )
                // 供給側配列の後続変更と競合しないよう所有snapshotで照合する。
                val actualBytes = suppliedBytes.copyOf()
                if (sha256Hex(actualBytes) != record.storedBytesDigest) {
                    return stop(
                        "storedBytesDigest does not match actual stored payload bytes " +
                            "(possible tampering)",
                        RejectionKind.FORMAT_VIOLATION,
                        record.sequence,
                    )
                }
                if (verifyPayloadProjection) {
                    // 保存bytesからtyped payloadをdecodeし、canonical projection
                    // 再生成とpayloadHash再計算まで照合する（R-01）。
                    // 物理保存形式がcanonical bytesでない接続では本optionを
                    // 使わず、同等projection検証を接続Unitが供給する。
                    try {
                        val decoded = CanonicalDecoder.decodePayload(
                            actualBytes,
                            expectedEventType = envelope.eventType,
                            expectedSchemaVersion = envelope.schemaVersion,
                            expectedEncodingVersion =
                                envelope.eventHashEncodingVersion,
                        )
                        if (decoded.payloadHash != envelope.payloadHash) {
                            return stop(
                                "payloadHash does not match decoded stored payload",
                                RejectionKind.FORMAT_VIOLATION,
                                record.sequence,
                            )
                        }
                    } catch (e: CanonicalRejection) {
                        return stop(
                            e.message ?: "payload projection verification failed",
                            e.kind, record.sequence,
                        )
                    }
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

    /**
     * Receipt-inclusive Replay検証（M3-R-03）。
     *
     * COMMAND_BATCH記録は、出現順にReceiptのeventIdsとordered exact-cover
     * （欠落・重複・余分・順序変更なし）で一致し、各Receiptの
     * eventBatchHashが対象記録のpreAppendEnvelopeHash列から再計算した値と
     * 一致しなければならない。SINGLE_APPEND記録はどのReceiptにも含まれて
     * はならない。Receiptが余る・足りない場合も全体安全停止とする。
     *
     * [origin]がSTORE_SNAPSHOTでない場合、入力整合が検証できても結果は
     * [ReplayResult.OriginUnverified]とし、Store読取証拠とは扱わない。
     * STORE_SNAPSHOT主張自体の証明はProvider snapshot読取契約と
     * conformance証拠に依存し、本関数は主張を検証しない。
     */
    fun verifyWithReceipts(
        recordsInput: List<RecordedEvent>,
        receiptsInput: List<BatchReceipt>,
        expectedStreamIdentity: StreamIdentity,
        policy: ReplayPolicy,
        origin: ReplayInputOrigin = ReplayInputOrigin.CALLER_SUPPLIED,
        storedPayloadBytesPort: StoredPayloadBytesPort? = null,
        verifyPayloadProjection: Boolean = false,
    ): ReplayResult {
        // R-08残余: records／receipts双方の件数をコピー前に上限と比較し、
        // 超過時は入力を走査・コピーせず安全停止する。Receiptは最低1
        // Event必須のため、正当な入力ではreceipts件数はrecords件数以下。
        if (recordsInput.size > policy.maxEvents ||
            receiptsInput.size > policy.maxEvents
        ) {
            return ReplayResult.SafeStop(
                ReplayDiagnostic(
                    "resource limit exceeded: ${recordsInput.size} events / " +
                        "${receiptsInput.size} receipts exceeds " +
                        "${policy.maxEvents}; whole replay stops",
                    RejectionKind.RESOURCE_LIMIT_EXCEEDED, null,
                    policy.detectorProvenance,
                ),
            )
        }
        // 呼出側listの後続変更を受けないよう入口で所有する（R-02）。
        val records = ArrayList(recordsInput)
        val receipts = ArrayList(receiptsInput)
        fun stop(reason: String, atSequence: Long?): ReplayResult =
            ReplayResult.SafeStop(
                ReplayDiagnostic(
                    reason, RejectionKind.FORMAT_VIOLATION, atSequence,
                    policy.detectorProvenance,
                ),
            )

        var receiptIndex = 0
        var index = 0
        while (index < records.size) {
            val record = records[index]
            when (record.envelope.appendPathClass) {
                AppendPathClass.SINGLE_APPEND -> index += 1
                AppendPathClass.COMMAND_BATCH -> {
                    if (receiptIndex >= receipts.size) {
                        return stop(
                            "COMMAND_BATCH record has no corresponding receipt",
                            record.sequence,
                        )
                    }
                    val receipt = receipts[receiptIndex]
                    val batchSize = receipt.eventIds.size
                    if (index + batchSize > records.size) {
                        return stop(
                            "receipt membership exceeds available records",
                            record.sequence,
                        )
                    }
                    val batch = records.subList(index, index + batchSize)
                    if (batch.any {
                            it.envelope.appendPathClass != AppendPathClass.COMMAND_BATCH
                        }
                    ) {
                        return stop(
                            "receipt membership covers a SINGLE_APPEND record",
                            record.sequence,
                        )
                    }
                    if (batch.map { it.envelope.eventId } != receipt.eventIds) {
                        return stop(
                            "receipt membership is not an ordered exact cover " +
                                "(missing, extra, duplicate or reordered event)",
                            record.sequence,
                        )
                    }
                    val recomputed = try {
                        EnvelopeHashes.eventBatchHash(
                            batch.map { it.preAppendEnvelopeHash },
                        )
                    } catch (e: CanonicalRejection) {
                        return ReplayResult.SafeStop(
                            ReplayDiagnostic(
                                e.message ?: "canonical rejection", e.kind,
                                record.sequence, policy.detectorProvenance,
                            ),
                        )
                    }
                    if (recomputed != receipt.eventBatchHash) {
                        return stop(
                            "eventBatchHash mismatch (possible tampering)",
                            record.sequence,
                        )
                    }
                    receiptIndex += 1
                    index += batchSize
                }
            }
        }
        if (receiptIndex != receipts.size) {
            return stop(
                "extra receipt without corresponding COMMAND_BATCH records",
                records.lastOrNull()?.sequence,
            )
        }

        val base = verifyOwned(
            records, expectedStreamIdentity, policy,
            storedPayloadBytesPort, verifyPayloadProjection,
        )
        return when (base) {
            is ReplayResult.SafeStop -> base
            is ReplayResult.Verified ->
                if (origin == ReplayInputOrigin.STORE_SNAPSHOT) {
                    base
                } else {
                    ReplayResult.OriginUnverified(
                        base.eventCount, base.lastSequence,
                        digestVerified = true, receiptVerified = true,
                    )
                }
            is ReplayResult.DigestUnverified ->
                ReplayResult.OriginUnverified(
                    base.eventCount, base.lastSequence,
                    digestVerified = false, receiptVerified = true,
                )
            is ReplayResult.OriginUnverified -> base
        }
    }
}
