package jp.pokke.envelopecontract

import jp.pokke.envelopecontract.append.AppendBoundary
import jp.pokke.envelopecontract.append.AppendStorePort
import jp.pokke.envelopecontract.append.AppendResult
import jp.pokke.envelopecontract.append.AppendTransaction
import jp.pokke.envelopecontract.append.CommitOutcome
import jp.pokke.envelopecontract.artifact.ArtifactVerificationResult
import jp.pokke.envelopecontract.artifact.ExternalPromotionDecision
import jp.pokke.envelopecontract.artifact.PromotionGate
import jp.pokke.envelopecontract.artifact.PromotionState
import jp.pokke.envelopecontract.envelope.AppendPathClass
import jp.pokke.envelopecontract.envelope.BatchReceipt
import jp.pokke.envelopecontract.envelope.EventEnvelope
import jp.pokke.envelopecontract.envelope.RecordedEvent
import jp.pokke.envelopecontract.envelope.StoredBytesSnapshot
import jp.pokke.envelopecontract.envelope.StreamIdentity
import jp.pokke.envelopecontract.hash.CanonicalRejection
import jp.pokke.envelopecontract.hash.CanonicalValue
import jp.pokke.envelopecontract.hash.EnvelopeHashes
import jp.pokke.envelopecontract.hash.RejectionKind
import jp.pokke.envelopecontract.legacy.LegacyV1Verifier
import jp.pokke.envelopecontract.replay.ReplayPolicy
import jp.pokke.envelopecontract.replay.ReplayResult
import jp.pokke.envelopecontract.replay.ReplayVerifier
import jp.pokke.envelopecontract.replay.StoredPayloadBytesPort
import jp.pokke.envelopecontract.hash.sha256Hex
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * WP-1／WP-3／WP-4／WP-5／WP-6 の境界テスト。
 * fixture 値はテスト専用であり、製品 EventType・RuleSet 具体ID・
 * sourceKind 値集合の確定ではない。
 */
class ContractBoundaryTest {
    private val stream = StreamIdentity("test-workspace", "TEST_STREAM")
    private val storedDigest = "d".repeat(64)

    private fun envelope(
        eventId: String,
        path: AppendPathClass = AppendPathClass.COMMAND_BATCH,
        version: Long = 2,
    ): EventEnvelope {
        val payloadHash = EnvelopeHashes.payloadHash(
            "TestFixtureEvent", 1,
            payload = CanonicalValue.MapVal(
                listOf("label" to CanonicalValue.Str(eventId)),
            ),
        )
        return EventEnvelope(
            eventId = eventId,
            eventType = "TestFixtureEvent",
            schemaVersion = 1,
            eventHashEncodingVersion = version,
            ruleSetId = "test-rule-set",
            // 型未確定（A-13）のため fixture でも型を製品確定として扱わない。
            ruleVersion = CanonicalValue.Str("test-rule-version"),
            ruleDigest = "e".repeat(64),
            ruleBundleCanonicalizationVersion = 1,
            appendReducerProvenance = null,
            replayReducerProvenance = null,
            detectorProvenance = null,
            // 値集合未確定（A-17）のため fixture 値としてのみ使う。
            sourceKind = "SYSTEM",
            sourceId = "test-source",
            appendPathClass = path,
            payloadHash = payloadHash,
        )
    }

    /**
     * transaction owner の fake。block が例外を投げた場合は採番を含めて
     * rollback し、commit 済み記録と次 sequence を一切進めない。
     */
    private class FakeStore : AppendStorePort {
        var nextSeq = 1L
        val committed = mutableListOf<RecordedEvent>()
        var receipt: BatchReceipt? = null
        var commitCalls = 0
        var failOnStage = false
        var commitUnknown = false
        var transactionAttempts = 0
        var stageCalls = 0
        val committedStoredBytes = mutableListOf<StoredBytesSnapshot>()

        override fun <T> inTransaction(
            streamIdentity: StreamIdentity,
            block: (AppendTransaction) -> T,
        ): CommitOutcome<T> {
            transactionAttempts += 1
            val staged = mutableListOf<RecordedEvent>()
            val stagedStoredBytes = mutableListOf<StoredBytesSnapshot>()
            var stagedReceipt: BatchReceipt? = null
            val transaction = object : AppendTransaction {
                override fun nextSequence(): Long = nextSeq
                override fun stage(records: List<RecordedEvent>, receipt: BatchReceipt?) {
                    stageCalls += 1
                    if (failOnStage) throw IllegalStateException("simulated definite failure during stage")
                    // EventId全履歴一意性のFake実装。Production Providerの
                    // 実動作証明ではない（conformance証拠は接続Unit）。
                    val historyIds = committed.map { it.envelope.eventId }.toSet()
                    val duplicate = records.firstOrNull {
                        it.envelope.eventId in historyIds
                    }
                    if (duplicate != null) {
                        throw CanonicalRejection(
                            RejectionKind.APPEND_ACCEPTANCE_VIOLATION,
                            "duplicate eventId '${duplicate.envelope.eventId}' in history",
                        )
                    }
                    staged.addAll(records)
                    stagedReceipt = receipt
                }

                override fun stageStored(
                    records: List<RecordedEvent>,
                    receipt: BatchReceipt?,
                    storedBytes: List<StoredBytesSnapshot>,
                ) {
                    // snapshot bytesをそのまま保持するFake。Digest照合は
                    // AppendBoundary側で同一snapshotから計算済みである。
                    stage(records, receipt)
                    stagedStoredBytes.addAll(storedBytes)
                }
            }
            val result = block(transaction)
            // block内の例外は確定失敗（rollback）。ここへ到達したらcommitを試みる。
            if (commitUnknown) {
                // commit結果不明を模擬する。保存されたかどうかは呼び出し側には不明。
                return CommitOutcome.CommitUnknown("simulated commit outcome unknown")
            }
            commitCalls += 1
            committed.addAll(staged)
            committedStoredBytes.addAll(stagedStoredBytes)
            receipt = stagedReceipt
            nextSeq += staged.size
            return CommitOutcome.Committed(result)
        }
    }

    @Test
    fun append_batch_assigns_sequences_and_receipt() {
        val store = FakeStore()
        val result = AppendBoundary(store).appendBatch(
            stream,
            listOf(envelope("test-event-1"), envelope("test-event-2")),
            listOf(storedDigest, storedDigest),
        )
        assertTrue(result is AppendResult.Committed)
        result as AppendResult.Committed
        assertEquals(listOf(1L, 2L), result.records.map { it.sequence })
        assertEquals(listOf("test-event-1", "test-event-2"), result.receipt?.eventIds)
        assertEquals(2, store.committed.size)
        // 保存値と再計算が一致する（改変検出の前提）。
        for (record in result.records) {
            assertEquals(record.storedEnvelopeHash, record.recomputeStoredEnvelopeHash())
            assertEquals(record.preAppendEnvelopeHash, record.envelope.preAppendEnvelopeHash())
        }
    }

    @Test
    fun append_batch_duplicate_event_id_rejected_whole_batch() {
        val store = FakeStore()
        val rejection = assertThrows(CanonicalRejection::class.java) {
            AppendBoundary(store).appendBatch(
                stream,
                listOf(envelope("test-event-1"), envelope("test-event-1")),
                listOf(storedDigest, storedDigest),
            )
        }
        // canonical 形式違反ではなく Append 受理条件違反として分類する。
        assertEquals(RejectionKind.APPEND_ACCEPTANCE_VIOLATION, rejection.kind)
        assertEquals(0, store.commitCalls)
        assertTrue(store.committed.isEmpty())
    }

    @Test
    fun append_single_creates_no_batch_hash_or_receipt() {
        val store = FakeStore()
        val result = AppendBoundary(store).appendSingle(
            stream,
            envelope("test-event-1", AppendPathClass.SINGLE_APPEND),
            storedDigest,
        )
        assertTrue(result is AppendResult.Committed)
        result as AppendResult.Committed
        assertNull(result.receipt)
        assertEquals(1, result.records.size)
    }

    @Test
    fun replay_verified_and_tamper_safe_stop() {
        val store = FakeStore()
        val records = AppendBoundary(store).appendBatch(
            stream,
            listOf(envelope("test-event-1"), envelope("test-event-2")),
            listOf(storedDigest, storedDigest),
        ).let { (it as AppendResult.Committed).records }
        val policy = ReplayPolicy(
            allowedEventTypes = setOf("TestFixtureEvent"),
            allowedSchemaVersions = setOf(1),
        )
        // bytes供給ポートなしでは完全検証済みVerifiedにはならない。
        val verified = ReplayVerifier.verify(records, stream, policy)
        assertTrue(verified is ReplayResult.DigestUnverified)
        assertEquals(2, (verified as ReplayResult.DigestUnverified).eventCount)

        // stored Hash 改変は全体安全停止。部分状態は提示されない。
        val tampered = records.mapIndexed { index, record ->
            if (index == 1) record.copy(storedEnvelopeHash = "f".repeat(64)) else record
        }
        val stopped = ReplayVerifier.verify(tampered, stream, policy)
        assertTrue(stopped is ReplayResult.SafeStop)
        assertEquals(2L, (stopped as ReplayResult.SafeStop).diagnostic.atSequence)

        // sequence 欠落も安全停止。
        val gap = ReplayVerifier.verify(listOf(records[1]), stream, policy)
        assertTrue(gap is ReplayResult.SafeStop)

        // 未知 EventType も安全停止。
        val unknown = ReplayVerifier.verify(
            records, stream,
            policy.copy(allowedEventTypes = setOf("OtherEvent")),
        )
        assertTrue(unknown is ReplayResult.SafeStop)

        // 資源制限超過は読み飛ばさず全体安全停止として分類する。
        val limited = ReplayVerifier.verify(records, stream, policy.copy(maxEvents = 1))
        assertTrue(limited is ReplayResult.SafeStop)
        assertEquals(
            RejectionKind.RESOURCE_LIMIT_EXCEEDED,
            (limited as ReplayResult.SafeStop).diagnostic.kind,
        )
    }

    @Test
    fun replay_legacy_version_safe_stop() {
        val store = FakeStore()
        val legacyEnvelope = envelope("test-event-1", version = 1)
        // 旧版 Envelope は v2 preAppend 計算自体が拒否されるため、
        // RecordedEvent を直接組み立てて Replay 側の安全停止を確認する。
        val record = RecordedEvent(
            envelope = legacyEnvelope,
            streamIdentity = stream,
            sequence = 1,
            preAppendEnvelopeHash = "a".repeat(64),
            storedBytesDigest = storedDigest,
            storedEnvelopeHash = "b".repeat(64),
        )
        val result = ReplayVerifier.verify(
            listOf(record), stream,
            ReplayPolicy(setOf("TestFixtureEvent"), setOf(1)),
        )
        assertTrue(result is ReplayResult.SafeStop)
        assertEquals(0, store.commitCalls)
    }

    @Test
    fun gv13_legacy_canonical_request_fixed_vector() {
        // GV-13 は CanonicalRequestHasher 既存固定ベクタ1件に限定する。
        val hash = LegacyV1Verifier.canonicalRequestHash(
            commandType = "Update",
            targetId = null,
            arguments = listOf("z" to "last", "a" to "first"),
        )
        assertEquals(
            "366274d4417dc8d564853f8c17438a2c0146ad4b84324252ca32bf451a68e1c5",
            hash,
        )
        assertTrue(
            LegacyV1Verifier.verifyCanonicalRequest(
                "Update", null, listOf("a" to "first", "z" to "last"), hash,
            ),
        )
        assertFalse(
            LegacyV1Verifier.verifyCanonicalRequest(
                "Update", null, listOf("a" to "first", "z" to "changed"), hash,
            ),
        )
    }

    @Test
    fun wp6_no_automatic_promotion() {
        val allPassed = ArtifactVerificationResult(
            structure = true, integrity = true, originTrust = true, semantics = true,
        )
        // 検証成功のみ・外部判断入力なしでは Promotion しない。
        assertEquals(PromotionState.NOT_PROMOTED, PromotionGate.evaluate(allPassed, null))
        // 外部判断が不許可なら Promotion しない。
        assertEquals(
            PromotionState.NOT_PROMOTED,
            PromotionGate.evaluate(allPassed, ExternalPromotionDecision { false }),
        )
        // 4項目すべて成功＋明示的外部判断の許可でのみ Promotion する。
        // この double は許可主体・認可条件を示すものではない。
        assertEquals(
            PromotionState.PROMOTED,
            PromotionGate.evaluate(allPassed, ExternalPromotionDecision { true }),
        )
        // 1項目でも失敗すれば外部判断があっても Promotion しない。
        val partial = allPassed.copy(originTrust = false)
        assertEquals(
            PromotionState.NOT_PROMOTED,
            PromotionGate.evaluate(partial, ExternalPromotionDecision { true }),
        )
    }

    @Test
    fun preappend_property_difference_without_fixing_held_vector() {
        // GV-2／GV-3 相当の性質確認のみ。preAppend 入力全体の固定は
        // A-13／A-17 依存のため保留であり、Golden Vector 合格とは扱わない。
        val base = envelope("test-event-1")
        val differentDigest = base.copy(ruleDigest = "f".repeat(64))
        assertTrue(base.preAppendEnvelopeHash() != differentDigest.preAppendEnvelopeHash())
    }

    @Test
    fun append_transaction_failure_rolls_back_sequence_and_records() {
        // Major 1: 採番・stored計算・永続化は同一transaction境界内。
        // commit失敗時は採番も記録も残らず、欠番を作らない。
        val store = FakeStore()
        store.failOnStage = true
        assertThrows(IllegalStateException::class.java) {
            AppendBoundary(store).appendBatch(
                stream,
                listOf(envelope("test-event-1"), envelope("test-event-2")),
                listOf(storedDigest, storedDigest),
            )
        }
        assertEquals(0, store.commitCalls)
        assertTrue(store.committed.isEmpty())
        assertEquals(1L, store.nextSeq)
        // 失敗後の再Appendは同じsequenceから始まる（欠番なし）。
        store.failOnStage = false
        val result = AppendBoundary(store).appendBatch(
            stream,
            listOf(envelope("test-event-1")),
            listOf(storedDigest),
        )
        assertEquals(1L, (result as AppendResult.Committed).records[0].sequence)
    }

    @Test
    fun replay_mixed_stream_identity_safe_stop() {
        // Major 2: 異なるWorkspace／Streamの混在を拒否する。
        val store = FakeStore()
        val records = AppendBoundary(store).appendBatch(
            stream,
            listOf(envelope("test-event-1"), envelope("test-event-2")),
            listOf(storedDigest, storedDigest),
        ).let { (it as AppendResult.Committed).records }
        val policy = ReplayPolicy(setOf("TestFixtureEvent"), setOf(1))
        val otherWorkspace = records.mapIndexed { index, record ->
            if (index == 1) {
                record.copy(streamIdentity = StreamIdentity("other-workspace", "TEST_STREAM"))
            } else {
                record
            }
        }
        assertTrue(
            ReplayVerifier.verify(otherWorkspace, stream, policy) is ReplayResult.SafeStop,
        )
        val otherStream = records.mapIndexed { index, record ->
            if (index == 1) {
                record.copy(streamIdentity = StreamIdentity("test-workspace", "OTHER_STREAM"))
            } else {
                record
            }
        }
        assertTrue(
            ReplayVerifier.verify(otherStream, stream, policy) is ReplayResult.SafeStop,
        )
        // 期待StreamIdentity自体が異なる場合も安全停止。
        assertTrue(
            ReplayVerifier.verify(
                records,
                StreamIdentity("other-workspace", "TEST_STREAM"),
                policy,
            ) is ReplayResult.SafeStop,
        )
    }

    @Test
    fun replay_stored_bytes_digest_verification_contract() {
        // Major 3: 実保存bytes供給ポートがある場合のみDigest照合まで実施し、
        // 無い場合は照合済みと主張しない。
        val payloadBytes = "test-payload-bytes".toByteArray(Charsets.UTF_8)
        val digest = sha256Hex(payloadBytes)
        val store = FakeStore()
        val records = AppendBoundary(store).appendBatch(
            stream,
            listOf(envelope("test-event-1")),
            listOf(digest),
        ).let { (it as AppendResult.Committed).records }
        val policy = ReplayPolicy(setOf("TestFixtureEvent"), setOf(1))

        val withoutPort = ReplayVerifier.verify(records, stream, policy)
        assertTrue(withoutPort is ReplayResult.DigestUnverified)
        assertFalse(withoutPort is ReplayResult.Verified)

        val withPort = ReplayVerifier.verify(
            records, stream, policy,
            storedPayloadBytesPort = StoredPayloadBytesPort { payloadBytes },
        )
        assertTrue(withPort is ReplayResult.Verified)

        // 実bytes改変はDigest不一致で全体安全停止。
        val tamperedBytes = ReplayVerifier.verify(
            records, stream, policy,
            storedPayloadBytesPort = StoredPayloadBytesPort {
                "tampered-bytes".toByteArray(Charsets.UTF_8)
            },
        )
        assertTrue(tamperedBytes is ReplayResult.SafeStop)

        // 実bytes取得不能も安全停止（照合を省略して成功扱いしない）。
        val unavailable = ReplayVerifier.verify(
            records, stream, policy,
            storedPayloadBytesPort = StoredPayloadBytesPort { null },
        )
        assertTrue(unavailable is ReplayResult.SafeStop)
    }

    @Test
    fun append_commit_unknown_is_distinct_and_not_retried() {
        // Major 1: Commit結果不明は成功・確定失敗と区別され、自動再試行しない。
        val store = FakeStore()
        store.commitUnknown = true
        val result = AppendBoundary(store).appendBatch(
            stream,
            listOf(envelope("test-event-1"), envelope("test-event-2")),
            listOf(storedDigest, storedDigest),
        )
        assertTrue(result is AppendResult.CommitUnknown)
        assertFalse(result is AppendResult.Committed)
        assertEquals(
            listOf("test-event-1", "test-event-2"),
            (result as AppendResult.CommitUnknown).eventIds,
        )
        // 自動再試行されていない（transaction試行は1回だけ）。
        assertEquals(1, store.transactionAttempts)
    }

    @Test
    fun append_rejects_bad_digest_without_stage() {
        val store = FakeStore()
        val rejection = assertThrows(CanonicalRejection::class.java) {
            AppendBoundary(store).appendBatch(
                stream, listOf(envelope("test-event-1")), listOf("BAD"),
            )
        }
        assertEquals(RejectionKind.FORMAT_VIOLATION, rejection.kind)
        assertEquals(0, store.stageCalls)
        assertEquals(0, store.committed.size)
        assertEquals(0, store.commitCalls)
    }

    @Test
    fun append_rejects_sequence_overflow_without_commit() {
        val store = FakeStore()
        store.nextSeq = Long.MAX_VALUE
        val rejection = assertThrows(CanonicalRejection::class.java) {
            AppendBoundary(store).appendBatch(
                stream,
                listOf(envelope("test-event-1"), envelope("test-event-2")),
                listOf(storedDigest, storedDigest),
            )
        }
        assertEquals(RejectionKind.APPEND_ACCEPTANCE_VIOLATION, rejection.kind)
        assertEquals(0, store.stageCalls)
        assertEquals(0, store.committed.size)
        assertEquals(0, store.commitCalls)
    }
}
