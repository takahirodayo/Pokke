package jp.pokke.envelopecontract.hash

import java.security.MessageDigest

/**
 * M3 canonical JSON v2 の値モデルとエンコーダ（M3-I-8 方式A）。
 *
 * Hash は「同じ意味内容なら必ず同じバイト列」であることが前提であり、
 * 字段順序・数値表記・不在表現の揺れは改変検出そのものを壊す。
 * そのため汎用シリアライザの既定動作には依存せず、本仕様どおりに
 * バイト列を組み立てる専用エンコーダとして実装する。
 * デコーダは Hash 検証に不要なため範囲に含めない。検証は常に入力字段
 * 集合からの再計算照合で行う。
 */

/** 拒否理由の分類。形式違反と資源制限超過を混同して記録しないため分ける。 */
enum class RejectionKind {
    /** canonical 形式・値域・必須条件への違反。入力自体が不正。 */
    FORMAT_VIOLATION,

    /** 実行時資源制限の超過。制限を緩めれば同じ入力が受理され得る。 */
    RESOURCE_LIMIT_EXCEEDED,

    /** Append 受理条件（Event ID 一意性等）への違反。canonical 形式違反ではない。 */
    APPEND_ACCEPTANCE_VIOLATION,
}

/** 型付き拒否。拒否を空 Hash や既定値で代替しないための例外型。 */
class CanonicalRejection(
    val kind: RejectionKind,
    message: String,
) : IllegalArgumentException(message)

/**
 * 型タグ付き canonical 値。タグは種類ごとに固定し、追加・意味変更は
 * 新しい eventHashEncodingVersion を意味する。
 */
sealed interface CanonicalValue {
    /** 文字列 `["s",...]`。Unicode normalization は行わない。 */
    data class Str(val value: String) : CanonicalValue

    /** enum `["e",...]`。形式のみ検証し、値集合の認可は検証側の責務。 */
    data class EnumVal(val value: String) : CanonicalValue

    /** 整数 `["i","<10進文字列>"]`。JSON 数値の整形揺れを避けるため文字列で表す。 */
    data class IntVal(val value: Long) : CanonicalValue

    /** 真偽値。payload の汎用値でのみ使う。 */
    data class Bool(val value: Boolean) : CanonicalValue

    /** SHA-256 digest `["d","<64桁小文字hex>"]`。通常文字列と取り違えないため別タグ。 */
    data class Digest(val hex: String) : CanonicalValue

    /** 小さなバイト列 `["y","<小文字hex>"]`。Blob 本文は payloadHash 入力に含めない。 */
    data class BytesHex(val hex: String) : CanonicalValue

    /** 明示的 null `["n"]`。省略・N/A とは意味が異なる。 */
    data object Null : CanonicalValue

    /** 任意字段の省略 `["a"]`。必須字段欠落の正常化手段ではない。 */
    data object Absent : CanonicalValue

    /** 契約スロット自体が適用対象でないこと `["x"]`。 */
    data object NotApplicable : CanonicalValue

    /** 順序を持つリスト。並べ替えない。構築時に深くコピーし、呼出側の変更を受けない（R-02）。 */
    class ListVal(elements: List<CanonicalValue>) : CanonicalValue {
        val elements: List<CanonicalValue> =
            java.util.Collections.unmodifiableList(elements.map { it.deepCopy() })
        override fun equals(other: Any?) = other is ListVal && elements == other.elements
        override fun hashCode() = elements.hashCode()
        override fun toString() = "ListVal($elements)"
    }

    /**
     * マップ。キーと値の組の列（エントリ列）として保持する。
     * 重複キーは Map 構築で畳まれる前に、エントリ列のまま検出して拒否する
     * 必要があるため、構築済み Map では受け取らない。
     */
    class MapVal(entries: List<Pair<String, CanonicalValue>>) : CanonicalValue {
        val entries: List<Pair<String, CanonicalValue>> =
            java.util.Collections.unmodifiableList(entries.map { (k, v) -> k to v.deepCopy() })
        override fun equals(other: Any?) = other is MapVal && entries == other.entries
        override fun hashCode() = entries.hashCode()
        override fun toString() = "MapVal($entries)"
    }

    /** 固定字段の構造体。要素数はスロットごとに固定する。構築時に深くコピーする（R-02）。 */
    class TupleVal(elements: List<CanonicalValue>) : CanonicalValue {
        val elements: List<CanonicalValue> =
            java.util.Collections.unmodifiableList(elements.map { it.deepCopy() })
        override fun equals(other: Any?) = other is TupleVal && elements == other.elements
        override fun hashCode() = elements.hashCode()
        override fun toString() = "TupleVal($elements)"
    }
}

/** 値の深いコピー。mutable alias を断つ（R-02）。 */
fun CanonicalValue.deepCopy(): CanonicalValue = when (this) {
    is CanonicalValue.ListVal -> CanonicalValue.ListVal(elements)
    is CanonicalValue.MapVal -> CanonicalValue.MapVal(entries)
    is CanonicalValue.TupleVal -> CanonicalValue.TupleVal(elements)
    else -> this
}

/**
 * 実行時資源制限。encoding 仕様自体には総バイト数上限を置かず、
 * 実装・運用の上限はここで明示して型付き拒否として返す。切り詰めは禁止。
 */
data class ResourceLimits(
    val maxCanonicalBytes: Int = Int.MAX_VALUE,
    val maxElements: Int = Int.MAX_VALUE,
) {
    init {
        require(maxCanonicalBytes > 0) { "maxCanonicalBytes must be positive" }
        require(maxElements > 0) { "maxElements must be positive" }
    }
}

/** canonical text と、その UTF-8 バイト列。Golden Vector 三点照合の対象。 */
class CanonicalBytes(val text: String) {
    private val ownedBytes: ByteArray = text.toByteArray(Charsets.UTF_8)
    /** 毎回コピーを返す。内部配列を変更できない（R-02）。 */
    val bytes: ByteArray get() = ownedBytes.copyOf()
    val hex: String = ownedBytes.joinToString("") { "%02x".format(it) }
    val sha256Hex: String = sha256Hex(ownedBytes)

    override fun equals(other: Any?): Boolean = other is CanonicalBytes && text == other.text
    override fun hashCode(): Int = text.hashCode()
    override fun toString(): String = text
}

/** SHA-256 を小文字 hex で返す。Hash アルゴリズム変更は新版を意味する。 */
fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

private val ENUM_PATTERN = Regex("[A-Z][A-Z0-9_]*")
private val DIGEST_PATTERN = Regex("[0-9a-f]{64}")
private val BYTES_PATTERN = Regex("([0-9a-f]{2})*")
private const val MAX_DEPTH = 32

private fun formatError(message: String): Nothing =
    throw CanonicalRejection(RejectionKind.FORMAT_VIOLATION, message)

/**
 * 文字列検査。unpaired surrogate は置換文字へ黙って置換せず拒否する。
 * Kotlin の String は unpaired surrogate を保持できるため入口で明示検査する。
 */
fun requireWellFormed(value: String, field: String) {
    var i = 0
    while (i < value.length) {
        val c = value[i]
        when {
            c.isHighSurrogate() -> {
                if (i + 1 >= value.length || !value[i + 1].isLowSurrogate()) {
                    formatError("$field contains an unpaired surrogate")
                }
                i += 2
            }
            c.isLowSurrogate() -> formatError("$field contains an unpaired surrogate")
            else -> i += 1
        }
    }
}

/**
 * 最小エスケープの JSON 文字列化。
 * `"` と `\` のみ短縮形、制御文字は `\u00xx` 小文字 hex、それ以外は
 * そのまま UTF-8 で書く。独立計算側とバイト単位で一致させるため固定する。
 */
fun escapeJsonString(value: String, field: String = "string"): String {
    requireWellFormed(value, field)
    val sb = StringBuilder(value.length + 2)
    sb.append('"')
    for (c in value) {
        when {
            c == '"' -> sb.append("\\\"")
            c == '\\' -> sb.append("\\\\")
            c.code < 0x20 -> sb.append("\\u%04x".format(c.code))
            else -> sb.append(c)
        }
    }
    sb.append('"')
    return sb.toString()
}

/**
 * 型タグ付き canonical JSON v2 エンコーダ。
 *
 * マップキーは UTF-8 バイト列の辞書式順序で並べる。Kotlin の
 * String.compareTo（UTF-16 順）とは補助平面文字で結果が異なり得るため、
 * 比較は必ず UTF-8 バイト列で行う。
 */
class CanonicalEncoder(private val limits: ResourceLimits = ResourceLimits()) {
    private var elementCount = 0

    /** 用途分離文字列を第1要素とする最上位配列を符号化する。 */
    fun encodeTopLevel(domain: String, values: List<CanonicalValue>): CanonicalBytes {
        // R-08: 符号化・確保の前に要素数と文字列長を検査する。
        preflight(values)
        elementCount = 0
        val sb = StringBuilder()
        sb.append('[').append(escapeJsonString(domain, "domain"))
        for (value in values) {
            sb.append(',')
            encodeValue(value, depth = 2, out = sb)
        }
        sb.append(']')
        val result = CanonicalBytes(sb.toString())
        if (result.bytes.size > limits.maxCanonicalBytes) {
            throw CanonicalRejection(
                RejectionKind.RESOURCE_LIMIT_EXCEEDED,
                "canonical bytes ${result.bytes.size} exceeds limit ${limits.maxCanonicalBytes}",
            )
        }
        return result
    }

    private fun preflight(values: List<CanonicalValue>) {
        var count = 0
        var chars = 0L
        fun visit(v: CanonicalValue, depth: Int) {
            if (depth > MAX_DEPTH) formatError("nesting depth exceeds $MAX_DEPTH")
            count += 1
            if (count > limits.maxElements) {
                throw CanonicalRejection(
                    RejectionKind.RESOURCE_LIMIT_EXCEEDED,
                    "element count exceeds limit ${limits.maxElements}",
                )
            }
            when (v) {
                is CanonicalValue.Str -> chars += v.value.length
                is CanonicalValue.EnumVal -> chars += v.value.length
                is CanonicalValue.Digest -> chars += v.hex.length
                is CanonicalValue.BytesHex -> chars += v.hex.length
                is CanonicalValue.ListVal -> v.elements.forEach { visit(it, depth + 1) }
                is CanonicalValue.TupleVal -> v.elements.forEach { visit(it, depth + 1) }
                is CanonicalValue.MapVal -> v.entries.forEach { (k, e) ->
                    chars += k.length; visit(e, depth + 1)
                }
                else -> {}
            }
            if (chars * 6 > limits.maxCanonicalBytes) {
                throw CanonicalRejection(
                    RejectionKind.RESOURCE_LIMIT_EXCEEDED,
                    "canonical input size exceeds limit ${limits.maxCanonicalBytes}",
                )
            }
        }
        values.forEach { visit(it, 2) }
    }

    private fun countElement() {
        elementCount += 1
        if (elementCount > limits.maxElements) {
            throw CanonicalRejection(
                RejectionKind.RESOURCE_LIMIT_EXCEEDED,
                "element count exceeds limit ${limits.maxElements}",
            )
        }
    }

    private fun encodeValue(value: CanonicalValue, depth: Int, out: StringBuilder) {
        if (depth > MAX_DEPTH) formatError("nesting depth exceeds $MAX_DEPTH")
        countElement()
        when (value) {
            is CanonicalValue.Str ->
                out.append("[\"s\",").append(escapeJsonString(value.value)).append(']')
            is CanonicalValue.EnumVal -> {
                if (!ENUM_PATTERN.matches(value.value)) {
                    formatError("enum value '${value.value}' does not match [A-Z][A-Z0-9_]*")
                }
                out.append("[\"e\",").append(escapeJsonString(value.value)).append(']')
            }
            is CanonicalValue.IntVal ->
                out.append("[\"i\",\"").append(value.value.toString()).append("\"]")
            is CanonicalValue.Bool ->
                out.append("[\"b\",").append(if (value.value) "true" else "false").append(']')
            is CanonicalValue.Digest -> {
                if (!DIGEST_PATTERN.matches(value.hex)) {
                    formatError("digest must be 64 lowercase hex characters")
                }
                out.append("[\"d\",\"").append(value.hex).append("\"]")
            }
            is CanonicalValue.BytesHex -> {
                if (!BYTES_PATTERN.matches(value.hex)) {
                    formatError("bytes value must be even-length lowercase hex")
                }
                out.append("[\"y\",\"").append(value.hex).append("\"]")
            }
            CanonicalValue.Null -> out.append("[\"n\"]")
            CanonicalValue.Absent -> out.append("[\"a\"]")
            CanonicalValue.NotApplicable -> out.append("[\"x\"]")
            is CanonicalValue.ListVal -> {
                out.append("[\"l\",[")
                value.elements.forEachIndexed { index, element ->
                    if (index > 0) out.append(',')
                    encodeValue(element, depth + 1, out)
                }
                out.append("]]")
            }
            is CanonicalValue.TupleVal -> {
                out.append("[\"t\",[")
                value.elements.forEachIndexed { index, element ->
                    if (index > 0) out.append(',')
                    encodeValue(element, depth + 1, out)
                }
                out.append("]]")
            }
            is CanonicalValue.MapVal -> {
                // 重複キーはエントリ列のまま、並べ替え・構築の前に検出する。
                val seen = HashSet<String>()
                for ((key, _) in value.entries) {
                    requireWellFormed(key, "map key")
                    if (!seen.add(key)) formatError("duplicate map key '$key'")
                }
                val sorted = value.entries.sortedWith { a, b ->
                    compareUtf8(a.first, b.first)
                }
                out.append("[\"m\",[")
                sorted.forEachIndexed { index, (key, entryValue) ->
                    if (index > 0) out.append(',')
                    out.append('[').append(escapeJsonString(key, "map key")).append(',')
                    encodeValue(entryValue, depth + 1, out)
                    out.append(']')
                }
                out.append("]]")
            }
        }
    }

    private fun compareUtf8(a: String, b: String): Int {
        val ab = a.toByteArray(Charsets.UTF_8)
        val bb = b.toByteArray(Charsets.UTF_8)
        val len = minOf(ab.size, bb.size)
        for (i in 0 until len) {
            val diff = (ab[i].toInt() and 0xFF) - (bb[i].toInt() and 0xFF)
            if (diff != 0) return diff
        }
        return ab.size - bb.size
    }
}

/**
 * 整数の10進文字列形式検証。先行ゼロ・`-0`・`+`符号・小数・指数表記と
 * 64ビット範囲外を拒否する。文字列入力を受ける境界で使う。
 */
fun parseCanonicalInteger(text: String, field: String): Long {
    if (!Regex("-?(0|[1-9][0-9]*)").matches(text) || text == "-0") {
        formatError("$field is not a canonical integer: '$text'")
    }
    return text.toLongOrNull()
        ?: formatError("$field is outside the signed 64-bit range: '$text'")
}
