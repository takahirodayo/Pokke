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
            "f80095d8bca013953157abdf60b7bc13518d8c58af7535e4eed539ba0bf02ee4",
            canonical.sha256Hex,
        )
        // GV-9(a): 版値 ["i","2"] が canonical bytes に含まれる。
        assertTrue(canonical.text.contains("""["i","2"]"""))
    }

    @Test
    fun gv1_batch_and_stored_with_opaque_preappend_digest() {
        assertEquals(
            "bfa36fcf6ed3fe8958698f13dd2c0192d18ea7af3f070e600067fcf2e53cce90",
            EnvelopeHashes.eventBatchHash(listOf(d1)),
        )
        assertEquals(
            "5ffd49c30843c02ad097599823cc90d1c59f26445d081ecbf9c664b1f8b02041",
            EnvelopeHashes.storedEnvelopeHash(
                "test-workspace", "TEST_STREAM", 1, "test-event-1",
                "TestFixtureEvent", 1, d1, storedDigest,
            ),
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
