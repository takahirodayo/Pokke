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
        // 子要素自体が不変snapshotのため深コピーは不要。list構造だけを所有する。
        val elements: List<CanonicalValue> =
            java.util.Collections.unmodifiableList(ArrayList(elements))
        val storedNestingDepth: Int = compositeDepth(this.elements)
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
            java.util.Collections.unmodifiableList(ArrayList(entries))
        val storedNestingDepth: Int = compositeDepth(
            this.entries.maxOfOrNull { it.second.nestingDepth } ?: 0,
        )
        override fun equals(other: Any?) = other is MapVal && entries == other.entries
        override fun hashCode() = entries.hashCode()
        override fun toString() = "MapVal($entries)"
    }

    /** 固定字段の構造体。要素数はスロットごとに固定する。構築時に深くコピーする（R-02）。 */
    class TupleVal(elements: List<CanonicalValue>) : CanonicalValue {
        val elements: List<CanonicalValue> =
            java.util.Collections.unmodifiableList(ArrayList(elements))
        val storedNestingDepth: Int = compositeDepth(this.elements)
        override fun equals(other: Any?) = other is TupleVal && elements == other.elements
        override fun hashCode() = elements.hashCode()
        override fun toString() = "TupleVal($elements)"
    }
}

/** CanonicalValueの入れ子深さ。scalarは1。構築時に上限を超える入れ子を拒否する。 */
val CanonicalValue.nestingDepth: Int
    get() = when (this) {
        is CanonicalValue.ListVal -> storedNestingDepth
        is CanonicalValue.MapVal -> storedNestingDepth
        is CanonicalValue.TupleVal -> storedNestingDepth
        else -> 1
    }

private fun compositeDepth(children: List<CanonicalValue>): Int =
    compositeDepth(children.maxOfOrNull { it.nestingDepth } ?: 0)

private fun compositeDepth(maxChildDepth: Int): Int {
    val depth = 1 + maxChildDepth
    // top-level符号化で最深scalarがdepth 32を超えない上限。文脈依存の
    // より浅い上限はencoder側でも検査する。
    if (depth > 31) {
        throw CanonicalRejection(
            RejectionKind.FORMAT_VIOLATION,
            "canonical nesting depth exceeds 31",
        )
    }
    return depth
}

/**
 * 互換API。CanonicalValueは構築時点で不変snapshotであり、mutable aliasを
 * 保持しないため、深コピーではなく同一値を返しても所有権は漏れない（R-02）。
 */
fun CanonicalValue.deepCopy(): CanonicalValue = this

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
 * 上限付きcanonical writer（R-08）。
 *
 * 追記前にUTF-8 byte長を数え、上限を超える追記自体を行わない。
 * 最終byte長チェックまで無制限に構築する経路を置かない。
 */
private class BoundedCanonicalWriter(private val maxBytes: Int) {
    private val out = StringBuilder(minOf(maxBytes, 1024))
    private var byteLength = 0L

    private fun reserve(additionalBytes: Long) {
        if (additionalBytes < 0 || byteLength > maxBytes - additionalBytes) {
            throw CanonicalRejection(
                RejectionKind.RESOURCE_LIMIT_EXCEEDED,
                "canonical bytes exceeds limit $maxBytes",
            )
        }
        byteLength += additionalBytes
    }

    fun appendAscii(text: String) {
        reserve(text.length.toLong())
        out.append(text)
    }

    fun appendEscaped(value: String, field: String) {
        requireWellFormed(value, field)
        reserve(escapedUtf8Length(value))
        out.append('"')
        for (c in value) {
            when {
                c == '"' -> out.append("\\\"")
                c == '\\' -> out.append("\\\\")
                c.code < 0x20 -> out.append("\\u%04x".format(c.code))
                else -> out.append(c)
            }
        }
        out.append('"')
    }

    fun build(): String = out.toString()
}

/** escape後JSON文字列の正確なUTF-8 byte長（引用符含む）。割当なしで数える。 */
private fun escapedUtf8Length(value: String): Long {
    var length = 2L // 両端の引用符
    var i = 0
    while (i < value.length) {
        val c = value[i]
        when {
            c == '"' || c == '\\' -> { length += 2; i += 1 }
            c.code < 0x20 -> { length += 6; i += 1 }
            c.isHighSurrogate() -> {
                if (i + 1 >= value.length || !value[i + 1].isLowSurrogate()) {
                    formatError("string contains an unpaired surrogate")
                }
                length += 4; i += 2
            }
            c.isLowSurrogate() -> formatError("string contains an unpaired surrogate")
            c.code < 0x80 -> { length += 1; i += 1 }
            c.code < 0x800 -> { length += 2; i += 1 }
            else -> { length += 3; i += 1 }
        }
    }
    return length
}

/**
 * 型タグ付き canonical JSON v2 エンコーダ。
 *
 * マップキーは UTF-8 バイト列の辞書式順序で並べる。UTF-8の辞書式順序は
 * Unicode code point順序と一致するため、比較時にbyte配列を割り当てない。
 * 符号化前にdomainを含む正確な出力byte長と要素数を数え（preflight）、
 * 上限超過はsort・escape・大きな割当の前に拒否する（R-08）。
 */
class CanonicalEncoder(private val limits: ResourceLimits = ResourceLimits()) {

    /** 用途分離文字列を第1要素とする最上位配列を符号化する。 */
    fun encodeTopLevel(domain: String, values: List<CanonicalValue>): CanonicalBytes {
        preflight(domain, values)
        val writer = BoundedCanonicalWriter(limits.maxCanonicalBytes)
        writer.appendAscii("[")
        writer.appendEscaped(domain, "domain")
        for (value in values) {
            writer.appendAscii(",")
            encodeValue(value, depth = 2, out = writer)
        }
        writer.appendAscii("]")
        return CanonicalBytes(writer.build())
    }

    /**
     * 正確な出力長を割当なしで数える。形式検査もここで先に行い、
     * sort・escape・StringBuilder確保より前に上限超過を確定させる。
     */
    private fun preflight(domain: String, values: List<CanonicalValue>) {
        var elements = 0L
        fun countElement() {
            elements += 1
            if (elements > limits.maxElements) {
                throw CanonicalRejection(
                    RejectionKind.RESOURCE_LIMIT_EXCEEDED,
                    "element count exceeds limit ${limits.maxElements}",
                )
            }
        }
        fun valueLength(value: CanonicalValue, depth: Int): Long {
            if (depth > MAX_DEPTH) formatError("nesting depth exceeds $MAX_DEPTH")
            countElement()
            return when (value) {
                is CanonicalValue.Str -> {
                    requireWellFormed(value.value, "string")
                    6 + escapedUtf8Length(value.value)
                }
                is CanonicalValue.EnumVal -> {
                    requireEnumFormat(value.value)
                    6 + escapedUtf8Length(value.value)
                }
                is CanonicalValue.IntVal -> 8L + value.value.toString().length
                is CanonicalValue.Bool -> if (value.value) 10L else 11L
                is CanonicalValue.Digest -> {
                    requireDigestFormat(value.hex)
                    6 + escapedUtf8Length(value.hex)
                }
                is CanonicalValue.BytesHex -> {
                    requireBytesHexFormat(value.hex)
                    6 + escapedUtf8Length(value.hex)
                }
                CanonicalValue.Null, CanonicalValue.Absent,
                CanonicalValue.NotApplicable -> 5L
                is CanonicalValue.ListVal, is CanonicalValue.TupleVal -> {
                    val children = if (value is CanonicalValue.ListVal) {
                        value.elements
                    } else {
                        (value as CanonicalValue.TupleVal).elements
                    }
                    var length = 8L // prefix 6 + "]]" 2
                    children.forEachIndexed { index, child ->
                        if (index > 0) length += 1
                        length += valueLength(child, depth + 1)
                    }
                    length
                }
                is CanonicalValue.MapVal -> {
                    // 重複キーはsort・構築の前に検出する。
                    val seen = HashSet<String>()
                    var length = "[\"m\",[".length.toLong() + "]]".length
                    value.entries.forEachIndexed { index, (key, entryValue) ->
                        requireWellFormed(key, "map key")
                        if (!seen.add(key)) formatError("duplicate map key '$key'")
                        if (index > 0) length += 1
                        length += 1 + escapedUtf8Length(key) + 1 +
                            valueLength(entryValue, depth + 1) + 1
                    }
                    length
                }
            }
        }
        requireWellFormed(domain, "domain")
        var total = 1L + escapedUtf8Length(domain)
        for (value in values) {
            total += 1 + valueLength(value, depth = 2)
            if (total > limits.maxCanonicalBytes) {
                throw CanonicalRejection(
                    RejectionKind.RESOURCE_LIMIT_EXCEEDED,
                    "canonical bytes exceeds limit ${limits.maxCanonicalBytes}",
                )
            }
        }
        total += 1
        if (total > limits.maxCanonicalBytes) {
            throw CanonicalRejection(
                RejectionKind.RESOURCE_LIMIT_EXCEEDED,
                "canonical bytes exceeds limit ${limits.maxCanonicalBytes}",
            )
        }
    }

    private fun requireEnumFormat(value: String) {
        if (value.isEmpty() || value[0] !in 'A'..'Z' ||
            value.any { it !in 'A'..'Z' && it !in '0'..'9' && it != '_' }
        ) {
            formatError("enum value '$value' does not match [A-Z][A-Z0-9_]*")
        }
    }

    private fun requireDigestFormat(hex: String) {
        if (hex.length != 64 || hex.any { it !in '0'..'9' && it !in 'a'..'f' }) {
            formatError("digest must be 64 lowercase hex characters")
        }
    }

    private fun requireBytesHexFormat(hex: String) {
        if (hex.length % 2 != 0 || hex.any { it !in '0'..'9' && it !in 'a'..'f' }) {
            formatError("bytes value must be even-length lowercase hex")
        }
    }

    private fun encodeValue(value: CanonicalValue, depth: Int, out: BoundedCanonicalWriter) {
        if (depth > MAX_DEPTH) formatError("nesting depth exceeds $MAX_DEPTH")
        when (value) {
            is CanonicalValue.Str -> {
                out.appendAscii("[\"s\",")
                out.appendEscaped(value.value, "string")
                out.appendAscii("]")
            }
            is CanonicalValue.EnumVal -> {
                requireEnumFormat(value.value)
                out.appendAscii("[\"e\",")
                out.appendEscaped(value.value, "enum")
                out.appendAscii("]")
            }
            is CanonicalValue.IntVal ->
                out.appendAscii("[\"i\",\"${value.value}\"]")
            is CanonicalValue.Bool ->
                out.appendAscii(if (value.value) "[\"b\",true]" else "[\"b\",false]")
            is CanonicalValue.Digest -> {
                requireDigestFormat(value.hex)
                out.appendAscii("[\"d\",")
                out.appendEscaped(value.hex, "digest")
                out.appendAscii("]")
            }
            is CanonicalValue.BytesHex -> {
                requireBytesHexFormat(value.hex)
                out.appendAscii("[\"y\",")
                out.appendEscaped(value.hex, "bytes")
                out.appendAscii("]")
            }
            CanonicalValue.Null -> out.appendAscii("[\"n\"]")
            CanonicalValue.Absent -> out.appendAscii("[\"a\"]")
            CanonicalValue.NotApplicable -> out.appendAscii("[\"x\"]")
            is CanonicalValue.ListVal -> {
                out.appendAscii("[\"l\",[")
                value.elements.forEachIndexed { index, element ->
                    if (index > 0) out.appendAscii(",")
                    encodeValue(element, depth + 1, out)
                }
                out.appendAscii("]]")
            }
            is CanonicalValue.TupleVal -> {
                out.appendAscii("[\"t\",[")
                value.elements.forEachIndexed { index, element ->
                    if (index > 0) out.appendAscii(",")
                    encodeValue(element, depth + 1, out)
                }
                out.appendAscii("]]")
            }
            is CanonicalValue.MapVal -> {
                val sorted = value.entries.sortedWith { a, b ->
                    compareCodePoints(a.first, b.first)
                }
                out.appendAscii("[\"m\",[")
                sorted.forEachIndexed { index, (key, entryValue) ->
                    if (index > 0) out.appendAscii(",")
                    out.appendAscii("[")
                    out.appendEscaped(key, "map key")
                    out.appendAscii(",")
                    encodeValue(entryValue, depth + 1, out)
                    out.appendAscii("]")
                }
                out.appendAscii("]]")
            }
        }
    }

    /** UTF-8辞書式順序と等価なcode point比較。byte配列を割り当てない。 */
    private fun compareCodePoints(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = Character.codePointAt(a, i)
            val cb = Character.codePointAt(b, j)
            if (ca != cb) return ca - cb
            i += Character.charCount(ca)
            j += Character.charCount(cb)
        }
        return when {
            i < a.length -> 1
            j < b.length -> -1
            else -> 0
        }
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
