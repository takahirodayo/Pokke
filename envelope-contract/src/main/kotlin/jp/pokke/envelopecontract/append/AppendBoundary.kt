package jp.pokke.envelopecontract.append

import jp.pokke.envelopecontract.envelope.AppendPathClass
import jp.pokke.envelopecontract.envelope.BatchReceipt
import jp.pokke.envelopecontract.envelope.EventEnvelope
import jp.pokke.envelopecontract.envelope.RecordedEvent
import jp.pokke.envelopecontract.envelope.StreamIdentity
import jp.pokke.envelopecontract.hash.CanonicalRejection
import jp.pokke.envelopecontract.hash.EnvelopeHashes
import jp.pokke.envelopecontract.hash.RejectionKind

/**
 * Append 順序境界（WP-3、S-3、A-3）。
 *
 * 採番・storedEnvelopeHash 計算・永続化は、同一 transaction owner の
 * 境界の中で行う。採番だけを transaction 外で先取りする経路は置かない。
 * 順序は「採番前計算（preAppend、transaction 外で可）→ transaction 開始
 * → 採番 → stored 計算 → 同一 transaction 永続化 → commit」であり、
 * transaction 内のいずれかが失敗した場合は全体を rollback し、
 * sequence の欠番・部分 Append・Hash だけ先行した記録を残さない。
 * 実 SQLite 耐久性・crash／電源断・CommitUnknown 回復の証明ではなく、
 * 接続 Unit（UNIT-02）がこの境界を満たす責務を持つ。
 * COMMAND_BATCH 内の重複 Event ID は canonical 形式違反ではなく
 * Append 受理条件違反として、Append 前に batch 全体を拒否する。
 * Hash が異なることは重複 Event ID の許可根拠にしない。
 * 既存履歴・別 batch との一意性は Store 側責務であり、ここでは固定しない。
 * 同一 stream／Workspace 内一意は推奨・接続 Unit 確定であり、暫定
 * Fail-closed 既定は恒久契約ではない。
 */

/**
 * 1つの Append transaction。採番と永続化はこの境界の中でのみ行える。
 * transaction 外へ持ち出して使うことは契約上禁止する。
 */
interface AppendTransaction {
    /**
     * この transaction 内で次に割り当てる sequence の起点を返す。
     * 採番結果は同一 transaction の commit と運命を共にする。
     * rollback した場合は採番も無かったことになり、欠番を作らない。
     */
    fun nextSequence(): Long

    /**
     * 全 RecordedEvent と Receipt（COMMAND_BATCH のみ）をこの transaction へ
     * 書き込む。commit は [AppendStorePort.inTransaction] の正常終了時に行われ、
     * 例外時は全体が rollback される。部分書き込みを残してはならない。
     */
    fun stage(records: List<RecordedEvent>, receipt: BatchReceipt?)
}

/**
 * transaction の commit 結果。成功・確定失敗・結果不明を区別する。
 *
 * [block] 内の例外は確定失敗であり、採番を含めて rollback されたことが
 * 保証されるため例外として伝播する。一方、commit 処理自体の結果が
 * 確認できない場合（電源断・接続断等で commit されたかどうか不明）は
 * [CommitUnknown] として返し、成功とも確定失敗とも扱わない。
 * CommitUnknown の場合は自動再試行を禁止する。再 append してよいかどうかは、
 * 既存履歴の照合（Receipt／Event ID 確認）を経た回復手続きで判断する。
 * 回復手続き自体の実装は接続 Unit の責務であり、本契約は結果の区別と
 * 自動再試行禁止の固定までを担う。
 */
sealed interface CommitOutcome<out T> {
    /** commit 成功が確認できた。 */
    data class Committed<T>(val value: T) : CommitOutcome<T>

    /** commit 結果不明。成功・確定失敗のどちらとも扱わず、自動再試行禁止。 */
    data class CommitUnknown(val reason: String) : CommitOutcome<Nothing>
}

/**
 * 永続化ポート。transaction owner はこのポートであり、採番・stored 計算・
 * 永続化を同一 transaction 境界にまとめる責務を持つ。
 */
interface AppendStorePort {
    /**
     * [streamIdentity] に対する Append transaction を開始し、[block] を
     * その中で実行する。[block] が正常終了した場合は commit を試み、
     * 成功確認できれば [CommitOutcome.Committed]、結果確認できなければ
     * [CommitOutcome.CommitUnknown] を返す。[block] 内の例外は確定失敗として
     * 採番を含めて全体を rollback し、例外を伝播する。
     */
    fun <T> inTransaction(
        streamIdentity: StreamIdentity,
        block: (AppendTransaction) -> T,
    ): CommitOutcome<T>
}

/**
 * Append 結果。成功・CommitUnknown を型で区別し、後続処理が
 * 結果不明を成功と誤認できない形にする。確定失敗は例外として伝播する。
 */
sealed interface AppendResult {
    /** commit 成功。SINGLE_APPEND では receipt は常に null（Hash 自体を作らない）。 */
    data class Committed(
        val records: List<RecordedEvent>,
        val receipt: BatchReceipt?,
    ) : AppendResult

    /**
     * commit 結果不明。記録が保存されたかどうかは不明であり、
     * 自動再試行してはならない。回復は既存履歴照合を経て判断する。
     */
    data class CommitUnknown(
        val eventIds: List<String>,
        val reason: String,
    ) : AppendResult
}

/**
 * Append 手順の境界実装。保存 bytes Digest は呼び出し側が実際に保存する
 * payload 実バイト列から計算して渡す。
 */
class AppendBoundary(private val store: AppendStorePort) {

    private fun requireDigestFormat(digest: String) {
        if (!Regex("[0-9a-f]{64}").matches(digest)) {
            throw CanonicalRejection(
                RejectionKind.FORMAT_VIOLATION,
                "storedBytesDigest must be 64 lowercase hex characters",
            )
        }
    }

    fun appendBatch(
        streamIdentity: StreamIdentity,
        envelopes: List<EventEnvelope>,
        storedBytesDigests: List<String>,
    ): AppendResult {
        if (envelopes.isEmpty()) {
            throw CanonicalRejection(
                RejectionKind.APPEND_ACCEPTANCE_VIOLATION,
                "COMMAND_BATCH must contain at least one event",
            )
        }
        if (envelopes.size != storedBytesDigests.size) {
            throw CanonicalRejection(
                RejectionKind.APPEND_ACCEPTANCE_VIOLATION,
                "storedBytesDigests must correspond one-to-one with envelopes",
            )
        }
        storedBytesDigests.forEach { requireDigestFormat(it) }
        // 重複 Event ID は採番・Hash 確定の前に batch 全体を拒否する。
        val seen = HashSet<String>()
        for (envelope in envelopes) {
            if (envelope.appendPathClass != AppendPathClass.COMMAND_BATCH) {
                throw CanonicalRejection(
                    RejectionKind.APPEND_ACCEPTANCE_VIOLATION,
                    "appendBatch requires appendPathClass=COMMAND_BATCH for every event",
                )
            }
            if (!seen.add(envelope.eventId)) {
                throw CanonicalRejection(
                    RejectionKind.APPEND_ACCEPTANCE_VIOLATION,
                    "duplicate eventId '${envelope.eventId}' within COMMAND_BATCH",
                )
            }
        }
        // 採番前計算は transaction 外で行える（sequence に依存しないため）。
        val preAppendHashes = envelopes.map { it.preAppendEnvelopeHash() }
        val receipt = BatchReceipt(
            eventIds = envelopes.map { it.eventId },
            eventBatchHash = EnvelopeHashes.eventBatchHash(preAppendHashes),
        )
        // 採番・stored 計算・永続化は同一 transaction owner の境界内で行う。
        // CommitUnknown の場合は自動再試行せず、そのまま結果として返す。
        return when (
            val outcome = store.inTransaction(streamIdentity) { transaction ->
                val firstSequence = transaction.nextSequence()
                if (firstSequence < 1 ||
                    firstSequence > Long.MAX_VALUE - (envelopes.size - 1)
                ) {
                    throw CanonicalRejection(
                        RejectionKind.APPEND_ACCEPTANCE_VIOLATION,
                        "sequence range overflow or invalid firstSequence $firstSequence",
                    )
                }
                val records = envelopes.mapIndexed { index, envelope ->
                val sequence = firstSequence + index
                val storedHash = EnvelopeHashes.storedEnvelopeHash(
                    workspaceId = streamIdentity.workspaceId,
                    streamKind = streamIdentity.streamKind,
                    sequence = sequence,
                    eventId = envelope.eventId,
                    eventType = envelope.eventType,
                    schemaVersion = envelope.schemaVersion,
                    preAppendEnvelopeHash = preAppendHashes[index],
                    storedBytesDigest = storedBytesDigests[index],
                    eventHashEncodingVersion = envelope.eventHashEncodingVersion,
                )
                RecordedEvent(
                    envelope = envelope,
                    streamIdentity = streamIdentity,
                    sequence = sequence,
                    preAppendEnvelopeHash = preAppendHashes[index],
                    storedBytesDigest = storedBytesDigests[index],
                    storedEnvelopeHash = storedHash,
                )
            }
                transaction.stage(records, receipt)
                AppendResult.Committed(records, receipt)
            }
        ) {
            is CommitOutcome.Committed -> outcome.value
            is CommitOutcome.CommitUnknown -> AppendResult.CommitUnknown(
                eventIds = envelopes.map { it.eventId },
                reason = outcome.reason,
            )
        }
    }

    fun appendSingle(
        streamIdentity: StreamIdentity,
        envelope: EventEnvelope,
        storedBytesDigest: String,
    ): AppendResult {
        if (envelope.appendPathClass != AppendPathClass.SINGLE_APPEND) {
            throw CanonicalRejection(
                RejectionKind.APPEND_ACCEPTANCE_VIOLATION,
                "appendSingle requires appendPathClass=SINGLE_APPEND",
            )
        }
        requireDigestFormat(storedBytesDigest)
        val preAppendHash = envelope.preAppendEnvelopeHash()
        return when (
            val outcome = store.inTransaction(streamIdentity) { transaction ->
                val sequence = transaction.nextSequence()
                if (sequence < 1) {
                    throw CanonicalRejection(
                        RejectionKind.APPEND_ACCEPTANCE_VIOLATION,
                        "invalid sequence $sequence",
                    )
                }
            val storedHash = EnvelopeHashes.storedEnvelopeHash(
                workspaceId = streamIdentity.workspaceId,
                streamKind = streamIdentity.streamKind,
                sequence = sequence,
                eventId = envelope.eventId,
                eventType = envelope.eventType,
                schemaVersion = envelope.schemaVersion,
                preAppendEnvelopeHash = preAppendHash,
                storedBytesDigest = storedBytesDigest,
                eventHashEncodingVersion = envelope.eventHashEncodingVersion,
            )
            val record = RecordedEvent(
                envelope = envelope,
                streamIdentity = streamIdentity,
                sequence = sequence,
                preAppendEnvelopeHash = preAppendHash,
                storedBytesDigest = storedBytesDigest,
                storedEnvelopeHash = storedHash,
            )
                // SINGLE_APPEND では eventBatchHash を計算せず、Receipt も作らない。
                transaction.stage(listOf(record), null)
                AppendResult.Committed(listOf(record), null)
            }
        ) {
            is CommitOutcome.Committed -> outcome.value
            is CommitOutcome.CommitUnknown -> AppendResult.CommitUnknown(
                eventIds = listOf(envelope.eventId),
                reason = outcome.reason,
            )
        }
    }
}
