package jp.pokke.envelopecontract

import jp.pokke.envelopecontract.append.AppendBoundary
import jp.pokke.envelopecontract.append.AppendResult
import jp.pokke.envelopecontract.append.AppendStorePort
import jp.pokke.envelopecontract.append.AppendTransaction
import jp.pokke.envelopecontract.append.CommitOutcome
import jp.pokke.envelopecontract.envelope.AppendPathClass
import jp.pokke.envelopecontract.envelope.BatchReceipt
import jp.pokke.envelopecontract.envelope.EventEnvelope
import jp.pokke.envelopecontract.envelope.PayloadSnapshot
import jp.pokke.envelopecontract.envelope.PreparedAppendEvent
import jp.pokke.envelopecontract.envelope.RecordedEvent
import jp.pokke.envelopecontract.envelope.StoredBytesSnapshot
import jp.pokke.envelopecontract.envelope.StreamIdentity
import jp.pokke.envelopecontract.hash.CanonicalEncoder
import jp.pokke.envelopecontract.hash.CanonicalRejection
import jp.pokke.envelopecontract.hash.CanonicalValue
import jp.pokke.envelopecontract.hash.EnvelopeHashes
import jp.pokke.envelopecontract.hash.RejectionKind
import jp.pokke.envelopecontract.hash.ResourceLimits
import jp.pokke.envelopecontract.hash.sha256Hex
import jp.pokke.envelopecontract.replay.ReplayInputOrigin
import jp.pokke.envelopecontract.replay.ReplayPolicy
import jp.pokke.envelopecontract.replay.ReplayResult
import jp.pokke.envelopecontract.replay.ReplayVerifier
import jp.pokke.envelopecontract.replay.StoredPayloadBytesPort
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * PR #8残存Finding（R-01／R-02／R-08／M3-R-03／EventId全履歴一意性）の
 * Negative Control。FakeStoreは契約の形を示すテストdoubleであり、
 * Production Providerの実動作証明ではない。
 */
class FindingResolutionTest {
    private val stream = StreamIdentity("test-workspace", "TEST_STREAM")
    private val policy = ReplayPolicy(setOf("TestFixtureEvent"), setOf(1))

    private fun payload(eventId: String) = CanonicalValue.MapVal(
        listOf("label" to CanonicalValue.Str(eventId)),
    )

    private fun prepared(
        eventId: String,
        path: AppendPathClass = AppendPathClass.COMMAND_BATCH,
    ): PreparedAppendEvent {
        val snapshot = PayloadSnapshot.of("TestFixtureEvent", 1, payload(eventId))
        val envelope = EventEnvelope(
            eventId = eventId,
            eventType = "TestFixtureEvent",
            schemaVersion = 1,
            ruleSetId = "test-rule-set",
            ruleVersion = CanonicalValue.Str("test-rule-version"),
            ruleDigest = "e".repeat(64),
            ruleBundleCanonicalizationVersion = 1,
            appendReducerProvenance = null,
            replayReducerProvenance = null,
            detectorProvenance = null,
            sourceKind = "SYSTEM",
            sourceId = "test-source",
            appendPathClass = path,
            payloadHash = snapshot.payloadHash,
        )
        return PreparedAppendEvent(envelope, snapshot)
    }

    private class FakeStore : AppendStorePort {
        var nextSeq = 1L
        val committed = mutableListOf<RecordedEvent>()
        val committedStoredBytes = mutableListOf<StoredBytesSnapshot>()
        var receipt: BatchReceipt? = null
        var stageCalls = 0
        var commitCalls = 0

        override fun <T> inTransaction(
            streamIdentity: StreamIdentity,
            block: (AppendTransaction) -> T,
        ): CommitOutcome<T> {
            val staged = mutableListOf<RecordedEvent>()
            val stagedBytes = mutableListOf<StoredBytesSnapshot>()
            var stagedReceipt: BatchReceipt? = null
            val transaction = object : AppendTransaction {
                override fun nextSequence(): Long = nextSeq

                override fun stage(records: List<RecordedEvent>, receipt: BatchReceipt?) {
                    stageCalls += 1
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
                    stage(records, receipt)
                    stagedBytes.addAll(storedBytes)
                }
            }
            val result = block(transaction)
            commitCalls += 1
            committed.addAll(staged)
            committedStoredBytes.addAll(stagedBytes)
            receipt = stagedReceipt
            nextSeq += staged.size
            return CommitOutcome.Committed(result)
        }
    }

    private fun appendPreparedBatch(
        store: FakeStore,
        vararg eventIds: String,
    ): AppendResult.Committed {
        val preparedEvents = eventIds.map { prepared(it) }
        val result = AppendBoundary(store).appendBatchPrepared(
            stream, preparedEvents,
            preparedEvents.map { it.payloadSnapshot.asStoredBytesSnapshot() },
        )
        return result as AppendResult.Committed
    }

    // ---- R-01: snapshot束縛 ----

    @Test
    fun r01_snapshot_digest_bound_to_owned_bytes() {
        val source = "stored-bytes".toByteArray(Charsets.UTF_8)
        val snapshot = StoredBytesSnapshot.of(source)
        val digestBefore = snapshot.digest
        source[0] = 'X'.code.toByte()
        assertEquals(digestBefore, snapshot.digest)
        assertEquals(sha256Hex("stored-bytes".toByteArray(Charsets.UTF_8)), snapshot.digest)
        val copy = snapshot.bytes
        copy[0] = 'Y'.code.toByte()
        assertEquals("stored-bytes", String(snapshot.bytes, Charsets.UTF_8))
    }

    @Test
    fun r01_prepared_rejects_payload_hash_mismatch_before_stage() {
        val good = prepared("test-event-1")
        val mismatchedEnvelope = good.envelope.copy(payloadHash = "f".repeat(64))
        val rejection = assertThrows(CanonicalRejection::class.java) {
            PreparedAppendEvent(mismatchedEnvelope, good.payloadSnapshot)
        }
        assertEquals(RejectionKind.FORMAT_VIOLATION, rejection.kind)
    }

    @Test
    fun r01_append_prepared_stages_same_snapshot_bytes() {
        val store = FakeStore()
        val result = appendPreparedBatch(store, "test-event-1", "test-event-2")
        assertEquals(2, store.committedStoredBytes.size)
        for ((record, snapshot) in result.records.zip(store.committedStoredBytes)) {
            assertEquals(snapshot.digest, record.storedBytesDigest)
            assertEquals(sha256Hex(snapshot.bytes), record.storedBytesDigest)
        }
    }

    @Test
    fun r01_replay_payload_projection_verified_and_tamper_stops() {
        val store = FakeStore()
        val result = appendPreparedBatch(store, "test-event-1")
        val bytesById = store.committedStoredBytes.associateBy { it.digest }
        val port = StoredPayloadBytesPort { record ->
            bytesById[record.storedBytesDigest]?.bytes
        }
        val verified = ReplayVerifier.verify(
            result.records, stream, policy, port, verifyPayloadProjection = true,
        )
        assertTrue(verified is ReplayResult.Verified)

        // payloadHashだけ差し替えた記録はprojection照合で安全停止する。
        // preAppendも差し替え後の値に合わせて再計算し、projection照合
        // そのものが検出することを確認する（非空虚なNegative Control）。
        val tamperedEnvelope = result.records[0].envelope.copy(
            payloadHash = EnvelopeHashes.payloadHash(
                "TestFixtureEvent", 1, payload = payload("other-event"),
            ),
        )
        val tampered = result.records[0].copy(
            envelope = tamperedEnvelope,
            preAppendEnvelopeHash = tamperedEnvelope.preAppendEnvelopeHash(),
        ).let { record ->
            record.copy(storedEnvelopeHash = record.recomputeStoredEnvelopeHash())
        }
        val stopped = ReplayVerifier.verify(
            listOf(tampered), stream, policy, port, verifyPayloadProjection = true,
        )
        assertTrue(stopped is ReplayResult.SafeStop)

        // canonical形式でない保存bytesはprojection検証で安全停止する。
        val nonCanonical = "not-canonical".toByteArray(Charsets.UTF_8)
        val digest = sha256Hex(nonCanonical)
        val store2 = FakeStore()
        val single = prepared("test-event-9", AppendPathClass.SINGLE_APPEND)
        val appended = AppendBoundary(store2).appendSinglePrepared(
            stream, single, StoredBytesSnapshot.of(nonCanonical),
        ) as AppendResult.Committed
        assertEquals(digest, appended.records[0].storedBytesDigest)
        val stopped2 = ReplayVerifier.verify(
            appended.records, stream, policy,
            StoredPayloadBytesPort { nonCanonical },
            verifyPayloadProjection = true,
        )
        assertTrue(stopped2 is ReplayResult.SafeStop)
    }

    // ---- R-02: 不変性とAPI互換性 ----

    @Test
    fun r02_public_collections_are_unmodifiable_and_alias_free() {
        val innerSource = mutableListOf<CanonicalValue>(CanonicalValue.IntVal(1))
        val list = CanonicalValue.ListVal(innerSource)
        innerSource.add(CanonicalValue.IntVal(2))
        assertEquals(1, list.elements.size)
        assertThrows(UnsupportedOperationException::class.java) {
            (list.elements as MutableList).add(CanonicalValue.IntVal(3))
        }

        val mapSource = mutableListOf<Pair<String, CanonicalValue>>(
            "label" to CanonicalValue.Str("a"),
        )
        val map = CanonicalValue.MapVal(mapSource)
        mapSource.add("other" to CanonicalValue.Str("b"))
        assertEquals(1, map.entries.size)
        assertThrows(UnsupportedOperationException::class.java) {
            (map.entries as MutableList).clear()
        }

        val receiptSource = mutableListOf("test-event-1")
        val receipt = BatchReceipt(receiptSource, "a".repeat(64))
        receiptSource.add("test-event-2")
        assertEquals(listOf("test-event-1"), receipt.eventIds)
        assertThrows(UnsupportedOperationException::class.java) {
            (receipt.eventIds as MutableList).add("test-event-3")
        }

        val typesSource = mutableSetOf("TestFixtureEvent")
        val replayPolicy = ReplayPolicy(typesSource, setOf(1))
        typesSource.add("OtherEvent")
        assertEquals(setOf("TestFixtureEvent"), replayPolicy.allowedEventTypes)
        assertThrows(UnsupportedOperationException::class.java) {
            (replayPolicy.allowedEventTypes as MutableSet).add("OtherEvent")
        }
    }

    @Test
    fun r02_batch_receipt_copy_compat_and_no_destructuring() {
        val receipt = BatchReceipt(listOf("test-event-1"), "a".repeat(64))
        val copied = receipt.copy(eventIds = listOf("test-event-2"))
        assertEquals(listOf("test-event-2"), copied.eventIds)
        assertEquals(receipt.eventBatchHash, copied.eventBatchHash)
        // data classではないためcomponentNは生成されない。
        assertFalse(
            BatchReceipt::class.java.methods.any { it.name == "component1" },
        )
        assertFalse(
            AppendResult.Committed::class.java.methods.any { it.name == "component1" },
        )
    }

    @Test
    fun r02_append_result_records_alias_free() {
        val store = FakeStore()
        val result = appendPreparedBatch(store, "test-event-1")
        assertThrows(UnsupportedOperationException::class.java) {
            (result.records as MutableList).clear()
        }
        assertEquals(1, result.records.size)
    }

    // ---- R-08: Bounded Preflight／Writer ----

    @Test
    fun r08_exact_boundary_and_domain_counted() {
        val values = listOf(CanonicalValue.Str("あ"))
        val encoded = CanonicalEncoder().encodeTopLevel("domain", values)
        val exact = CanonicalEncoder(
            ResourceLimits(maxCanonicalBytes = encoded.bytes.size),
        ).encodeTopLevel("domain", values)
        assertEquals(encoded.text, exact.text)
        val rejection = assertThrows(CanonicalRejection::class.java) {
            CanonicalEncoder(
                ResourceLimits(maxCanonicalBytes = encoded.bytes.size - 1),
            ).encodeTopLevel("domain", values)
        }
        assertEquals(RejectionKind.RESOURCE_LIMIT_EXCEEDED, rejection.kind)
        // domain自体が上限を超える場合も拒否する。
        val domainRejection = assertThrows(CanonicalRejection::class.java) {
            CanonicalEncoder(ResourceLimits(maxCanonicalBytes = 10))
                .encodeTopLevel("a-very-long-domain-string", emptyList())
        }
        assertEquals(RejectionKind.RESOURCE_LIMIT_EXCEEDED, domainRejection.kind)
    }

    @Test
    fun r08_huge_string_and_element_limits_rejected_in_preflight() {
        val huge = CanonicalValue.Str("x".repeat(100_000))
        val rejection = assertThrows(CanonicalRejection::class.java) {
            CanonicalEncoder(ResourceLimits(maxCanonicalBytes = 1024))
                .encodeTopLevel("domain", listOf(huge))
        }
        assertEquals(RejectionKind.RESOURCE_LIMIT_EXCEEDED, rejection.kind)

        val many = CanonicalValue.ListVal(
            List(100) { CanonicalValue.IntVal(it.toLong()) },
        )
        val elementRejection = assertThrows(CanonicalRejection::class.java) {
            CanonicalEncoder(ResourceLimits(maxElements = 10))
                .encodeTopLevel("domain", listOf(many))
        }
        assertEquals(RejectionKind.RESOURCE_LIMIT_EXCEEDED, elementRejection.kind)
    }

    @Test
    fun r08_deep_nesting_rejected_at_construction() {
        var value: CanonicalValue = CanonicalValue.IntVal(1)
        assertThrows(CanonicalRejection::class.java) {
            repeat(40) { value = CanonicalValue.ListVal(listOf(value)) }
        }
    }

    @Test
    fun r08_map_key_order_is_utf8_code_point_order() {
        // 補助平面文字（U+10000）はUTF-16順ではU+E000より前に来るが、
        // UTF-8／code point順では後になる。
        val map = CanonicalValue.MapVal(
            listOf(
                "\uD800\uDC00" to CanonicalValue.IntVal(1),
                "\uE000" to CanonicalValue.IntVal(2),
            ),
        )
        val encoded = CanonicalEncoder().encodeTopLevel("domain", listOf(map))
        assertTrue(
            encoded.text.indexOf("\uE000") < encoded.text.indexOf("\uD800\uDC00"),
        )
    }

    // ---- M3-R-03: Receipt-inclusive Replay ----

    @Test
    fun m3r03_receipt_exact_cover_and_origin_distinction() {
        val store = FakeStore()
        val result = appendPreparedBatch(store, "test-event-1", "test-event-2")
        val receipt = result.receipt!!

        // 呼出側組み立て入力はOriginUnverifiedであり、Verifiedではない。
        val callerSupplied = ReplayVerifier.verifyWithReceipts(
            result.records, listOf(receipt), stream, policy,
            origin = ReplayInputOrigin.CALLER_SUPPLIED,
        )
        assertTrue(callerSupplied is ReplayResult.OriginUnverified)
        assertTrue(
            (callerSupplied as ReplayResult.OriginUnverified).receiptVerified,
        )
        assertFalse(callerSupplied.digestVerified)

        // Store snapshot主張＋bytes照合まで揃って初めてVerified。
        val bytesByDigest = store.committedStoredBytes.associateBy { it.digest }
        val verified = ReplayVerifier.verifyWithReceipts(
            result.records, listOf(receipt), stream, policy,
            origin = ReplayInputOrigin.STORE_SNAPSHOT,
            storedPayloadBytesPort = StoredPayloadBytesPort { record ->
                bytesByDigest[record.storedBytesDigest]?.bytes
            },
            verifyPayloadProjection = true,
        )
        assertTrue(verified is ReplayResult.Verified)
    }

    @Test
    fun m3r03_receipt_missing_extra_reordered_and_hash_mismatch_stop() {
        val store = FakeStore()
        val result = appendPreparedBatch(store, "test-event-1", "test-event-2")
        val receipt = result.receipt!!

        // Receipt欠落
        assertTrue(
            ReplayVerifier.verifyWithReceipts(
                result.records, emptyList(), stream, policy,
            ) is ReplayResult.SafeStop,
        )
        // 余分なReceipt
        assertTrue(
            ReplayVerifier.verifyWithReceipts(
                result.records, listOf(receipt, receipt), stream, policy,
            ) is ReplayResult.SafeStop,
        )
        // 順序変更
        val reordered = BatchReceipt(
            listOf("test-event-2", "test-event-1"), receipt.eventBatchHash,
        )
        assertTrue(
            ReplayVerifier.verifyWithReceipts(
                result.records, listOf(reordered), stream, policy,
            ) is ReplayResult.SafeStop,
        )
        // 欠落（1件だけのReceipt）
        val partial = BatchReceipt(listOf("test-event-1"), receipt.eventBatchHash)
        assertTrue(
            ReplayVerifier.verifyWithReceipts(
                result.records, listOf(partial), stream, policy,
            ) is ReplayResult.SafeStop,
        )
        // eventBatchHash改変
        val hashTampered = BatchReceipt(receipt.eventIds, "f".repeat(64))
        assertTrue(
            ReplayVerifier.verifyWithReceipts(
                result.records, listOf(hashTampered), stream, policy,
            ) is ReplayResult.SafeStop,
        )
    }

    @Test
    fun m3r03_single_append_must_not_be_covered_by_receipt() {
        val store = FakeStore()
        val single = prepared("test-event-1", AppendPathClass.SINGLE_APPEND)
        val appended = AppendBoundary(store).appendSinglePrepared(
            stream, single, single.payloadSnapshot.asStoredBytesSnapshot(),
        ) as AppendResult.Committed
        assertEquals(null, appended.receipt)
        // Receiptなしではexact-cover成立（OriginUnverified）。
        assertTrue(
            ReplayVerifier.verifyWithReceipts(
                appended.records, emptyList(), stream, policy,
            ) is ReplayResult.OriginUnverified,
        )
        // SINGLE_APPENDを覆うReceiptは拒否する。
        val covering = BatchReceipt(
            listOf("test-event-1"),
            EnvelopeHashes.eventBatchHash(
                listOf(appended.records[0].preAppendEnvelopeHash),
            ),
        )
        assertTrue(
            ReplayVerifier.verifyWithReceipts(
                appended.records, listOf(covering), stream, policy,
            ) is ReplayResult.SafeStop,
        )
    }

    // ---- EventId全履歴一意性（Fake契約の形） ----

    @Test
    fun event_id_history_uniqueness_rejects_second_append() {
        val store = FakeStore()
        appendPreparedBatch(store, "test-event-1")
        val committedBefore = store.committed.size
        val sequenceBefore = store.nextSeq
        val rejection = assertThrows(CanonicalRejection::class.java) {
            appendPreparedBatch(store, "test-event-1")
        }
        assertEquals(RejectionKind.APPEND_ACCEPTANCE_VIOLATION, rejection.kind)
        assertEquals(committedBefore, store.committed.size)
        assertEquals(sequenceBefore, store.nextSeq)
    }

    /** 要素アクセス回数を数えるlist。コピー・走査の発生検出に使う。 */
    private class CountingList<T>(private val backing: List<T>) :
        AbstractList<T>() {
        var getCount = 0
        override val size: Int get() = backing.size
        override fun get(index: Int): T {
            getCount += 1
            return backing[index]
        }
    }

    @Test
    fun r08_replay_input_preflight_before_copy() {
        val store = FakeStore()
        val result = appendPreparedBatch(store, "test-event-1", "test-event-2")
        val receipt = result.receipt!!

        // 上限ちょうどは成功する。
        val exact = ReplayVerifier.verify(
            result.records, stream, policy.copy(maxEvents = 2),
        )
        assertTrue(exact is ReplayResult.DigestUnverified)

        // records 1件超過はコピー・走査なしで拒否する。
        val countingRecords = CountingList(result.records)
        val rejected = ReplayVerifier.verify(
            countingRecords, stream, policy.copy(maxEvents = 1),
        )
        assertTrue(rejected is ReplayResult.SafeStop)
        assertEquals(
            RejectionKind.RESOURCE_LIMIT_EXCEEDED,
            (rejected as ReplayResult.SafeStop).diagnostic.kind,
        )
        assertEquals(0, countingRecords.getCount)

        // receipts件数超過も、records／receipts双方コピー・走査なしで拒否する。
        val countingRecords2 = CountingList(result.records)
        val countingReceipts = CountingList(listOf(receipt, receipt, receipt))
        val receiptRejected = ReplayVerifier.verifyWithReceipts(
            countingRecords2, countingReceipts, stream,
            policy.copy(maxEvents = 2),
        )
        assertTrue(receiptRejected is ReplayResult.SafeStop)
        assertEquals(
            RejectionKind.RESOURCE_LIMIT_EXCEEDED,
            (receiptRejected as ReplayResult.SafeStop).diagnostic.kind,
        )
        assertEquals(0, countingRecords2.getCount)
        assertEquals(0, countingReceipts.getCount)

        // verifyWithReceipts()へのrecords件数超過でも双方アクセス0回。
        val countingRecords3 = CountingList(result.records)
        val countingReceipts2 = CountingList(listOf(receipt))
        val recordsRejected = ReplayVerifier.verifyWithReceipts(
            countingRecords3, countingReceipts2, stream,
            policy.copy(maxEvents = 1),
        )
        assertTrue(recordsRejected is ReplayResult.SafeStop)
        assertEquals(
            RejectionKind.RESOURCE_LIMIT_EXCEEDED,
            (recordsRejected as ReplayResult.SafeStop).diagnostic.kind,
        )
        assertEquals(0, countingRecords3.getCount)
        assertEquals(0, countingReceipts2.getCount)

        // 成功時はrecords入力のコピーが1回だけ（要素アクセス=件数）である。
        val countingOk = CountingList(result.records)
        val ok = ReplayVerifier.verifyWithReceipts(
            countingOk, listOf(receipt), stream, policy.copy(maxEvents = 2),
        )
        assertTrue(ok is ReplayResult.OriginUnverified)
        assertEquals(result.records.size, countingOk.getCount)
    }
}
