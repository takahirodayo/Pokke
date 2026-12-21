package jp.pokke.envelopecontract.hash

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Phase GO-1 対象 Golden Vector の三点照合テスト。
 *
 * 期待値は Kotlin 実装とは独立した計算（Python 実装）で算出し、
 * 入力字段集合・canonical bytes・expected hash の三点を照合する。
 * 保留 Vector（GV-1 preAppend 部分、GV-2、GV-3、GV-5、GV-9(c)）は
 * ここで固定せず、合格対象に含めない。
 * fixture 値はすべてテスト専用であり製品値ではない。
 */
class HashVectorTest {
    private val d1 = "a".repeat(64)
    private val d2 = "b".repeat(64)
    private val d3 = "c".repeat(64)
    private val storedDigest = "d".repeat(64)

    private fun fixturePayload() = CanonicalValue.MapVal(
        listOf(
            "count" to CanonicalValue.IntVal(1),
            "label" to CanonicalValue.Str("あ"),
            "note" to CanonicalValue.Null,
            "optional" to CanonicalValue.Absent,
            "state" to CanonicalValue.EnumVal("READY"),
        ),
    )

    @Test
    fun gv1_payload_three_point_match() {
        val canonical = EnvelopeHashes.payloadCanonicalBytes(
            "TestFixtureEvent", 1, payload = fixturePayload(),
        )
        assertEquals(
            """["pokke:m3:event-payload:v2",["s","TestFixtureEvent"],["i","1"],["i","2"],["m",[["count",["i","1"]],["label",["s","あ"]],["note",["n"]],["optional",["a"]],["state",["e","READY"]]]]]""",
            canonical.text,
        )
        assertEquals(182, canonical.bytes.size)
        assertEquals(
            "5b22706f6b6b653a6d333a6576656e742d7061796c6f61643a7632222c5b2273222c2254657374466978747572654576656e74225d2c5b2269222c2231225d2c5b2269222c2232225d2c5b226d222c5b5b22636f756e74222c5b2269222c2231225d5d2c5b226c6162656c222c5b2273222c22e38182225d5d2c5b226e6f7465222c5b226e225d5d2c5b226f7074696f6e616c222c5b2261225d5d2c5b227374617465222c5b2265222c225245414459225d5d5d5d5d",
            canonical.hex,
        )
        assertEquals(
            "f80095d8bca013953157abdf60b7bc13518d8c58af7535e4eed539ba0bf02ee4",
            canonical.sha256Hex,
        )
        // GV-9(a): 版値 ["i","2"] が canonical bytes に含まれる。
        assertTrue(canonical.text.contains("""["i","2"]"""))
    }

    @Test
    fun gv1_batch_and_stored_with_opaque_preappend_digest() {
        // 三点セット: 入力字段・canonical bytes（text/hex）・期待Hash。
        // 期待値はKotlin実装とは独立したPython計算で算出した。
        val batch = EnvelopeHashes.eventBatchCanonicalBytes(listOf(d1))
        assertEquals(
            """["pokke:m3:event-batch:v2",["i","2"],["l",[["d","${"a".repeat(64)}"]]]]""",
            batch.text,
        )
        assertEquals(
            "5b22706f6b6b653a6d333a6576656e742d62617463683a7632222c5b2269222c2232225d2c5b226c222c5b5b2264222c2261616161616161616161616161616161616161616161616161616161616161616161616161616161616161616161616161616161616161616161616161616161225d5d5d5d",
            batch.hex,
        )
        assertEquals(
            "bfa36fcf6ed3fe8958698f13dd2c0192d18ea7af3f070e600067fcf2e53cce90",
            batch.sha256Hex,
        )
        val stored = EnvelopeHashes.storedCanonicalBytes(
            "test-workspace", "TEST_STREAM", 1, "test-event-1",
            "TestFixtureEvent", 1, d1, storedDigest,
        )
        assertEquals(
            """["pokke:m3:event-stored-envelope:v2",["i","2"],["t",[["s","test-workspace"],["e","TEST_STREAM"]]],["i","1"],["s","test-event-1"],["s","TestFixtureEvent"],["i","1"],["d","${"a".repeat(64)}"],["d","${"d".repeat(64)}"]]""",
            stored.text,
        )
        assertEquals(
            "5b22706f6b6b653a6d333a6576656e742d73746f7265642d656e76656c6f70653a7632222c5b2269222c2232225d2c5b2274222c5b5b2273222c22746573742d776f726b7370616365225d2c5b2265222c22544553545f53545245414d225d5d5d2c5b2269222c2231225d2c5b2273222c22746573742d6576656e742d31225d2c5b2273222c2254657374466978747572654576656e74225d2c5b2269222c2231225d2c5b2264222c2261616161616161616161616161616161616161616161616161616161616161616161616161616161616161616161616161616161616161616161616161616161225d2c5b2264222c2264646464646464646464646464646464646464646464646464646464646464646464646464646464646464646464646464646464646464646464646464646464225d5d",
            stored.hex,
        )
        assertEquals(
            "5ffd49c30843c02ad097599823cc90d1c59f26445d081ecbf9c664b1f8b02041",
            stored.sha256Hex,
        )
    }

    @Test
    fun preappend_fixture_three_point_held_not_golden_pass() {
        // PreAppend三点セットのfixture照合。ruleVersion型（A-13）と
        // sourceKind値集合（A-17）が未確定のため、これはGolden Vector
        // 合格ではなく、入力字段・canonical bytes・hex・期待Hashの
        // 三点が独立計算（Python）と一致することの確認に留める。
        // 旧v1 Vector（GV-13）とは混同しない。
        val payloadHash = "3bdb9636e0b6fd622b4f8aebd80c06bd11ae958a7732c96e8105f85b81a53aca"
        val canonical = EnvelopeHashes.preAppendCanonicalBytes(
            EnvelopeHashes.PreAppendInput(
                eventId = "test-event-1",
                eventType = "TestFixtureEvent",
                schemaVersion = 1,
                ruleSetId = "test-rule-set",
                ruleVersion = CanonicalValue.Str("test-rule-version"),
                ruleDigest = "e".repeat(64),
                ruleBundleCanonicalizationVersion = 1,
                appendReducerProvenance = CanonicalValue.NotApplicable,
                replayReducerProvenance = CanonicalValue.NotApplicable,
                detectorProvenance = CanonicalValue.NotApplicable,
                sourceKind = CanonicalValue.EnumVal("SYSTEM"),
                sourceId = "test-source",
                appendPathClass = "COMMAND_BATCH",
                payloadHash = payloadHash,
            ),
        )
        assertEquals(
            """["pokke:m3:event-envelope-pre-append:v2",["i","2"],["s","test-event-1"],["s","TestFixtureEvent"],["i","1"],["s","test-rule-set"],["s","test-rule-version"],["d","${"e".repeat(64)}"],["i","1"],["x"],["x"],["x"],["e","SYSTEM"],["s","test-source"],["e","COMMAND_BATCH"],["d","$payloadHash"]]""",
            canonical.text,
        )
        assertEquals(
            "5b22706f6b6b653a6d333a6576656e742d656e76656c6f70652d7072652d617070656e643a7632222c5b2269222c2232225d2c5b2273222c22746573742d6576656e742d31225d2c5b2273222c2254657374466978747572654576656e74225d2c5b2269222c2231225d2c5b2273222c22746573742d72756c652d736574225d2c5b2273222c22746573742d72756c652d76657273696f6e225d2c5b2264222c2265656565656565656565656565656565656565656565656565656565656565656565656565656565656565656565656565656565656565656565656565656565225d2c5b2269222c2231225d2c5b2278225d2c5b2278225d2c5b2278225d2c5b2265222c2253595354454d225d2c5b2273222c22746573742d736f75726365225d2c5b2265222c22434f4d4d414e445f4241544348225d2c5b2264222c2233626462393633366530623666643632326234663861656264383063303662643131616539353861373733326339366538313035663835623831613533616361225d5d",
            canonical.hex,
        )
        assertEquals(
            "3cb5ebbe4192f199b51c82b6e36f4de55eed8458dbac1800cf33c359ceaa7716",
            canonical.sha256Hex,
        )
    }

    @Test
    fun gv4_null_and_absent_are_distinct() {
        val nullAbsent = EnvelopeHashes.payloadHash(
            "TestFixtureEvent", 1,
            payload = CanonicalValue.MapVal(
                listOf("note" to CanonicalValue.Null, "optional" to CanonicalValue.Absent),
            ),
        )
        val swapped = EnvelopeHashes.payloadHash(
            "TestFixtureEvent", 1,
            payload = CanonicalValue.MapVal(
                listOf("note" to CanonicalValue.Absent, "optional" to CanonicalValue.Null),
            ),
        )
        assertEquals("c3025c0968acf8a1dd10954845b778a2ff2b192145204ab2d6681f3fcfbaa7aa", nullAbsent)
        assertEquals("65386ca41f330e78c05ab6696b07ab84ac4dbef2131a48f97dd3fefc0eed6573", swapped)
        assertNotEquals(nullAbsent, swapped)
    }

    @Test
    fun gv6_numeric_boundaries() {
        val hash = EnvelopeHashes.payloadHash(
            "TestFixtureEvent", 1,
            payload = CanonicalValue.MapVal(
                listOf(
                    "maxValue" to CanonicalValue.IntVal(Long.MAX_VALUE),
                    "minValue" to CanonicalValue.IntVal(Long.MIN_VALUE),
                    "negative" to CanonicalValue.IntVal(-1),
                    "zero" to CanonicalValue.IntVal(0),
                ),
            ),
        )
        assertEquals("3d06107510211fc7285030f8b2ec8ad46366623251ada82ad80ac6c5cc61aaf0", hash)
        // 拒否ケース: -0、先行ゼロ、+符号、範囲外。
        for (bad in listOf("-0", "01", "+1", "9223372036854775808", "1.0", "1e3")) {
            assertThrows(CanonicalRejection::class.java) { parseCanonicalInteger(bad, "value") }
        }
        assertEquals(Long.MAX_VALUE, parseCanonicalInteger("9223372036854775807", "value"))
    }

    @Test
    fun gv7_unpaired_surrogate_rejected_everywhere() {
        val lone = "\uD800"
        assertThrows(CanonicalRejection::class.java) {
            EnvelopeHashes.payloadHash(
                "TestFixtureEvent", 1,
                payload = CanonicalValue.MapVal(listOf("label" to CanonicalValue.Str(lone))),
            )
        }
        assertThrows(CanonicalRejection::class.java) {
            CanonicalEncoder().encodeTopLevel(
                "test", listOf(CanonicalValue.MapVal(listOf(lone to CanonicalValue.IntVal(1)))),
            )
        }
    }

    @Test
    fun gv8_unicode_normalization_not_applied() {
        val composed = EnvelopeHashes.payloadHash(
            "TestFixtureEvent", 1,
            payload = CanonicalValue.MapVal(listOf("label" to CanonicalValue.Str("が"))),
        )
        val decomposed = EnvelopeHashes.payloadHash(
            "TestFixtureEvent", 1,
            payload = CanonicalValue.MapVal(listOf("label" to CanonicalValue.Str("か\u3099"))),
        )
        assertEquals("a6f9871b133a3d47d95f78cb3a84939ca80ad24107008e3f1dd4ff6a9aa7d22d", composed)
        assertEquals("5c4b1a6ede51c403affe317c9cefeb1a9c153eea9e0796dd0f096806b25b6cce", decomposed)
        assertNotEquals(composed, decomposed)
    }

    @Test
    fun gv9b_unknown_encoding_version_rejected() {
        assertThrows(CanonicalRejection::class.java) {
            EnvelopeHashes.payloadHash(
                "TestFixtureEvent", 1, eventHashEncodingVersion = 1,
                payload = fixturePayload(),
            )
        }
        assertThrows(CanonicalRejection::class.java) {
            EnvelopeHashes.payloadHash(
                "TestFixtureEvent", 1, eventHashEncodingVersion = 3,
                payload = fixturePayload(),
            )
        }
    }

    @Test
    fun gv10_batch_order_add_remove_duplicate_change_hash() {
        val ab = EnvelopeHashes.eventBatchHash(listOf(d1, d2))
        val ba = EnvelopeHashes.eventBatchHash(listOf(d2, d1))
        val added = EnvelopeHashes.eventBatchHash(listOf(d1, d2, d3))
        val removed = EnvelopeHashes.eventBatchHash(listOf(d1))
        val duplicated = EnvelopeHashes.eventBatchHash(listOf(d1, d1))
        assertEquals("f735c0e8bffa8bebc5c4b25be4dc059f3b98c131b3175da20859ebf19c2af40b", ab)
        assertEquals("bf1e6369caf5cb3ea9e321ea20624c8e40cf9dcd2e3ffaef9a4a0c5d7b3a3f4b", ba)
        assertEquals("d25d59817731ec6f1bc8cbf605cb5c6f95ddf915c0d3afee71dbfb1816990e32", added)
        assertEquals("bfa36fcf6ed3fe8958698f13dd2c0192d18ea7af3f070e600067fcf2e53cce90", removed)
        assertEquals("18f89309c2d52606f5160870d7209b64c6a2bacf1c74032691706ee56a67b3cf", duplicated)
        assertEquals(5, setOf(ab, ba, added, removed, duplicated).size)
        // 空 batch は拒否。
        assertThrows(CanonicalRejection::class.java) {
            EnvelopeHashes.eventBatchHash(emptyList())
        }
    }

    @Test
    fun gv11_sequence_and_gv12_stream_identity_change_stored_hash() {
        val base = EnvelopeHashes.storedEnvelopeHash(
            "test-workspace", "TEST_STREAM", 1, "test-event-1",
            "TestFixtureEvent", 1, d1, storedDigest,
        )
        val sequence2 = EnvelopeHashes.storedEnvelopeHash(
            "test-workspace", "TEST_STREAM", 2, "test-event-1",
            "TestFixtureEvent", 1, d1, storedDigest,
        )
        val otherWorkspace = EnvelopeHashes.storedEnvelopeHash(
            "other-workspace", "TEST_STREAM", 1, "test-event-1",
            "TestFixtureEvent", 1, d1, storedDigest,
        )
        val otherStream = EnvelopeHashes.storedEnvelopeHash(
            "test-workspace", "OTHER_STREAM", 1, "test-event-1",
            "TestFixtureEvent", 1, d1, storedDigest,
        )
        assertEquals("a7aeb3e8fde2d680463a3d8feb71fdc61e874b532850980702e9017f3dc24dc1", sequence2)
        assertEquals("d5159f017406fcc40714e87837b3b62c2230b54e37c50e98f9800a574ce2f803", otherWorkspace)
        assertEquals("41cc59cdd1c11d24fb461ccb63a528cbac8bbd36aa4c016cbac584e7c71658da", otherStream)
        assertEquals(4, setOf(base, sequence2, otherWorkspace, otherStream).size)
    }

    @Test
    fun map_duplicate_key_rejected_before_construction_and_keys_sorted_by_utf8() {
        assertThrows(CanonicalRejection::class.java) {
            CanonicalEncoder().encodeTopLevel(
                "test",
                listOf(
                    CanonicalValue.MapVal(
                        listOf(
                            "a" to CanonicalValue.IntVal(1),
                            "a" to CanonicalValue.IntVal(2),
                        ),
                    ),
                ),
            )
        }
        // 未整列入力でも UTF-8 順に整列して符号化される。
        val unsorted = CanonicalEncoder().encodeTopLevel(
            "test",
            listOf(
                CanonicalValue.MapVal(
                    listOf("b" to CanonicalValue.IntVal(2), "a" to CanonicalValue.IntVal(1)),
                ),
            ),
        )
        val sorted = CanonicalEncoder().encodeTopLevel(
            "test",
            listOf(
                CanonicalValue.MapVal(
                    listOf("a" to CanonicalValue.IntVal(1), "b" to CanonicalValue.IntVal(2)),
                ),
            ),
        )
        assertEquals(sorted.text, unsorted.text)
    }

    @Test
    fun escape_rules_and_resource_limit_classification() {
        val canonical = CanonicalEncoder().encodeTopLevel(
            "test",
            listOf(CanonicalValue.Str("a\"b\\c\nd/e\u007F")),
        )
        val expected = "[\"test\",[\"s\",\"a\\\"b\\\\c\\u000ad/e\u007F\"]]"
        assertEquals(expected, canonical.text)
        // 資源制限超過は形式違反と区別して分類される。切り詰めはしない。
        val rejection = assertThrows(CanonicalRejection::class.java) {
            EnvelopeHashes.payloadHash(
                "TestFixtureEvent", 1, payload = fixturePayload(),
                limits = ResourceLimits(maxCanonicalBytes = 10),
            )
        }
        assertEquals(RejectionKind.RESOURCE_LIMIT_EXCEEDED, rejection.kind)
    }

    @Test
    fun payload_rejects_tuple_na_and_bad_field_names() {
        assertThrows(CanonicalRejection::class.java) {
            EnvelopeHashes.payloadHash(
                "TestFixtureEvent", 1,
                payload = CanonicalValue.MapVal(
                    listOf("value" to CanonicalValue.TupleVal(listOf(CanonicalValue.IntVal(1)))),
                ),
            )
        }
        assertThrows(CanonicalRejection::class.java) {
            EnvelopeHashes.payloadHash(
                "TestFixtureEvent", 1,
                payload = CanonicalValue.MapVal(
                    listOf("value" to CanonicalValue.NotApplicable),
                ),
            )
        }
        assertThrows(CanonicalRejection::class.java) {
            EnvelopeHashes.payloadHash(
                "TestFixtureEvent", 1,
                payload = CanonicalValue.MapVal(
                    listOf("BadName" to CanonicalValue.IntVal(1)),
                ),
            )
        }
    }

    @Test
    fun r02_mutable_alias_does_not_change_canonical_value() {
        val inner = mutableListOf<CanonicalValue>(CanonicalValue.IntVal(1))
        val list = CanonicalValue.ListVal(inner)
        inner.add(CanonicalValue.IntVal(2))
        assertEquals(1, list.elements.size)
        val bytes = CanonicalBytes("abc")
        bytes.bytes[0] = 0
        assertEquals("abc", String(bytes.bytes, Charsets.UTF_8))
    }

    @Test
    fun r08_preflight_rejects_before_encoding() {
        val encoder = CanonicalEncoder(ResourceLimits(maxElements = 1))
        assertThrows(CanonicalRejection::class.java) {
            encoder.encodeTopLevel(
                "test",
                listOf(CanonicalValue.ListVal(listOf(CanonicalValue.IntVal(1)))),
            )
        }
    }
}
