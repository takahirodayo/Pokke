package jp.pokke.envelopecontract.hash

import jp.pokke.envelopecontract.legacy.LegacyV1Verifier
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/**
 * F-12（R-02／R-08残存3候補）の境界テスト。
 * Hashes／Canonical／LegacyV1のallocation前preflightを固定する。
 */
class F12ResourceLimitTest {
    private val d1 = "a".repeat(64)
    private val d2 = "b".repeat(64)

    private fun assertKind(kind: RejectionKind, block: () -> Unit) {
        val e = assertThrows(CanonicalRejection::class.java) { block() }
        assertEquals(kind, e.kind)
    }

    @Test
    fun hashes_batch_byte_boundary_118_117_and_191_190() {
        val one = EnvelopeHashes.eventBatchCanonicalBytes(
            listOf(d1),
            limits = ResourceLimits(maxCanonicalBytes = 118),
        )
        assertEquals(118, one.bytes.size)
        assertKind(RejectionKind.RESOURCE_LIMIT_EXCEEDED) {
            EnvelopeHashes.eventBatchCanonicalBytes(
                listOf(d1),
                limits = ResourceLimits(maxCanonicalBytes = 117),
            )
        }
        val two = EnvelopeHashes.eventBatchCanonicalBytes(
            listOf(d1, d2),
            limits = ResourceLimits(maxCanonicalBytes = 191),
        )
        assertEquals(191, two.bytes.size)
        assertKind(RejectionKind.RESOURCE_LIMIT_EXCEEDED) {
            EnvelopeHashes.eventBatchCanonicalBytes(
                listOf(d1, d2),
                limits = ResourceLimits(maxCanonicalBytes = 190),
            )
        }
    }

    @Test
    fun hashes_batch_element_boundary_and_invalid_digest() {
        // element数は N+2（版IntVal + ListVal + Digest N件）。
        EnvelopeHashes.eventBatchCanonicalBytes(
            listOf(d1),
            limits = ResourceLimits(maxElements = 3),
        )
        assertKind(RejectionKind.RESOURCE_LIMIT_EXCEEDED) {
            EnvelopeHashes.eventBatchCanonicalBytes(
                listOf(d1),
                limits = ResourceLimits(maxElements = 2),
            )
        }
        assertKind(RejectionKind.FORMAT_VIOLATION) {
            EnvelopeHashes.eventBatchCanonicalBytes(listOf("A".repeat(64)))
        }
        assertKind(RejectionKind.FORMAT_VIOLATION) {
            EnvelopeHashes.eventBatchCanonicalBytes(listOf("a".repeat(63)))
        }
    }

    @Test
    fun canonical_map_key_counts_as_element() {
        // root MapVal + key + value = 3 elements。
        CanonicalValue.MapVal(
            listOf("k" to CanonicalValue.IntVal(1)),
            limits = ResourceLimits(maxElements = 3),
        )
        assertKind(RejectionKind.RESOURCE_LIMIT_EXCEEDED) {
            CanonicalValue.MapVal(
                listOf("k" to CanonicalValue.IntVal(1)),
                limits = ResourceLimits(maxElements = 2),
            )
        }
        // Encoder側も同じ数え方であること。
        val map = CanonicalValue.MapVal(listOf("k" to CanonicalValue.IntVal(1)))
        CanonicalEncoder(ResourceLimits(maxElements = 3))
            .encodeTopLevel("d", listOf(map))
        assertKind(RejectionKind.RESOURCE_LIMIT_EXCEEDED) {
            CanonicalEncoder(ResourceLimits(maxElements = 2))
                .encodeTopLevel("d", listOf(map))
        }
    }

    @Test
    fun canonical_map_byte_boundary_and_duplicate_key() {
        // ["m",[["k",["i","1"]]]] = 23 byte。
        CanonicalValue.MapVal(
            listOf("k" to CanonicalValue.IntVal(1)),
            limits = ResourceLimits(maxCanonicalBytes = 23),
        )
        assertKind(RejectionKind.RESOURCE_LIMIT_EXCEEDED) {
            CanonicalValue.MapVal(
                listOf("k" to CanonicalValue.IntVal(1)),
                limits = ResourceLimits(maxCanonicalBytes = 22),
            )
        }
        assertKind(RejectionKind.FORMAT_VIOLATION) {
            CanonicalValue.MapVal(
                listOf(
                    "k" to CanonicalValue.IntVal(1),
                    "k" to CanonicalValue.IntVal(2),
                ),
            )
        }
        // 上限超過は重複キー検出（HashSet確保）より前に確定する。
        assertKind(RejectionKind.RESOURCE_LIMIT_EXCEEDED) {
            CanonicalValue.MapVal(
                listOf(
                    "k" to CanonicalValue.IntVal(1),
                    "k" to CanonicalValue.IntVal(2),
                ),
                limits = ResourceLimits(maxElements = 2),
            )
        }
    }

    @Test
    fun canonical_depth_boundary() {
        var value: CanonicalValue = CanonicalValue.IntVal(1)
        repeat(30) { value = CanonicalValue.ListVal(listOf(value)) }
        // 深さ31までは構築可能。もう1段は拒否する。
        assertKind(RejectionKind.FORMAT_VIOLATION) {
            CanonicalValue.ListVal(listOf(value))
        }
    }

    @Test
    fun legacy_exact_byte_boundary() {
        // {"arguments":{},"canonicalizationVersion":1,"commandType":"A","targetId":null}
        val bytes = LegacyV1Verifier.canonicalRequestBytes(
            "A",
            null,
            emptyList(),
            limits = ResourceLimits(maxCanonicalBytes = 78),
        )
        assertEquals(78, bytes.size)
        assertKind(RejectionKind.RESOURCE_LIMIT_EXCEEDED) {
            LegacyV1Verifier.canonicalRequestBytes(
                "A",
                null,
                emptyList(),
                limits = ResourceLimits(maxCanonicalBytes = 77),
            )
        }
    }

    @Test
    fun legacy_escape_byte_lengths() {
        // 引用符込みのescape後UTF-8 byte長。
        assertEquals(3L, escapedJsonUtf8Length("a"))
        assertEquals(5L, escapedJsonUtf8Length("あ"))
        assertEquals(4L, escapedJsonUtf8Length("\""))
        assertEquals(4L, escapedJsonUtf8Length("\\"))
        assertEquals(8L, escapedJsonUtf8Length("\u0001"))
        assertEquals(6L, escapedJsonUtf8Length("\uD83D\uDE00"))
        assertKind(RejectionKind.FORMAT_VIOLATION) {
            escapedJsonUtf8Length("\uD83D")
        }
    }

    @Test
    fun canonical_stack_push_bounded_by_max_elements() {
        // root + 子100件 = 101 elements。上限ちょうどは成功する。
        val children = List(100) { CanonicalValue.IntVal(it.toLong()) }
        CanonicalValue.ListVal(
            children,
            limits = ResourceLimits(maxElements = 101),
        )
        // 上限100では子を積む前に拒否する。
        assertKind(RejectionKind.RESOURCE_LIMIT_EXCEEDED) {
            CanonicalValue.ListVal(
                children,
                limits = ResourceLimits(maxElements = 100),
            )
        }
        // Mapはkey/value双方を積む前に数える。root + 2*50 = 101。
        val entries = List(50) { "k$it" to CanonicalValue.IntVal(it.toLong()) }
        CanonicalValue.MapVal(
            entries,
            limits = ResourceLimits(maxElements = 101),
        )
        assertKind(RejectionKind.RESOURCE_LIMIT_EXCEEDED) {
            CanonicalValue.MapVal(
                entries,
                limits = ResourceLimits(maxElements = 100),
            )
        }
        // Encoder入口でも上限超過分を積まない。
        assertKind(RejectionKind.RESOURCE_LIMIT_EXCEEDED) {
            CanonicalEncoder(ResourceLimits(maxElements = 10))
                .encodeTopLevel("d", children)
        }
    }

    @Test
    fun canonical_prebuilt_map_into_stricter_encoder() {
        // 構築済みMapVal（root + key/value 50組 = 101 elements）を
        // より厳しいmaxElementsのEncoderへ渡す境界。
        val entries = List(50) { "k$it" to CanonicalValue.IntVal(it.toLong()) }
        val map = CanonicalValue.MapVal(entries)
        CanonicalEncoder(ResourceLimits(maxElements = 101))
            .encodeTopLevel("d", listOf(map))
        assertKind(RejectionKind.RESOURCE_LIMIT_EXCEEDED) {
            CanonicalEncoder(ResourceLimits(maxElements = 100))
                .encodeTopLevel("d", listOf(map))
        }
    }
}
