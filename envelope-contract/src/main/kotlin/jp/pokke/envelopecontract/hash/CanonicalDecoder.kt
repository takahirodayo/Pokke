package jp.pokke.envelopecontract.hash

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/**
 * canonical bytesのdecodeとpayload projection再生成（R-01）。
 *
 * 保存bytesがcanonical payload bytes形式である場合に限り、decodeした
 * typed payloadからcanonical bytesを再生成し、入力bytesとの完全一致と
 * payloadHashを照合できる。物理保存形式そのもの（canonical bytesを
 * そのまま保存するか、別形式か）は未確定であり、本decoderの存在は
 * 物理形式の確定ではない。別形式を採用する接続Unitは、保存bytesから
 * typed payload projectionを復元する同等の検証を供給する責務を持つ。
 * payloadHashはDesign Fix済みのCandidate A（typed canonical payload bytes）
 * を対象とし、Candidate B（物理保存bytes）は採用しない。
 * 物理保存形式そのものは未確定であり、このDesign Fixでは決めない。
 */
object CanonicalDecoder {

    /** decode結果。入力bytesの所有コピーと再生成bytesを保持する。 */
    class DecodedPayload internal constructor(
        val payload: CanonicalValue.MapVal,
        canonicalBytes: ByteArray,
        val payloadHash: String,
    ) {
        private val ownedCanonicalBytes: ByteArray = canonicalBytes.copyOf()

        /** 毎回コピーを返す。内部配列を変更できない。 */
        val canonicalBytes: ByteArray get() = ownedCanonicalBytes.copyOf()
    }

    /**
     * [bytes]をcanonical payload bytesとしてdecodeし、再生成bytesが
     * 入力と完全一致すること、eventType／schemaVersion／版が期待値と
     * 一致することを検証する。不一致・形式違反は型付き拒否。
     */
    fun decodePayload(
        bytes: ByteArray,
        expectedEventType: String,
        expectedSchemaVersion: Long,
        expectedEncodingVersion: Long = EnvelopeHashes.ENCODING_VERSION,
        limits: ResourceLimits = ResourceLimits(),
    ): DecodedPayload {
        if (bytes.size > limits.maxCanonicalBytes) {
            throw CanonicalRejection(
                RejectionKind.RESOURCE_LIMIT_EXCEEDED,
                "stored canonical bytes ${bytes.size} exceeds limit ${limits.maxCanonicalBytes}",
            )
        }
        // 入力配列は呼出側が後から変更し得るため、検証開始時点で所有する。
        val owned = bytes.copyOf()
        val text = decodeUtf8Strict(owned)
        val parser = Parser(text, limits)
        val top = parser.parseTopLevel()
        if (top.size != 5) formatError("canonical payload must have 5 top-level elements")
        if (top[0] != "pokke:m3:event-payload:v2") {
            formatError("canonical payload domain mismatch")
        }
        val eventType = typedString(top[1], "eventType")
        val schemaVersion = typedInt(top[2], "schemaVersion")
        val encodingVersion = typedInt(top[3], "eventHashEncodingVersion")
        if (eventType != expectedEventType) formatError("payload eventType mismatch")
        if (schemaVersion != expectedSchemaVersion) {
            formatError("payload schemaVersion mismatch")
        }
        if (encodingVersion != expectedEncodingVersion) {
            formatError("payload eventHashEncodingVersion mismatch")
        }
        val payload = parser.toCanonicalValue(top[4], depth = 2)
        if (payload !is CanonicalValue.MapVal) {
            formatError("canonical payload projection must be a map")
        }
        EnvelopeHashes.validatePayload(payload)
        val regenerated = EnvelopeHashes.payloadCanonicalBytes(
            eventType, schemaVersion, encodingVersion, payload, limits,
        )
        if (!regenerated.bytes.contentEquals(owned)) {
            formatError("stored bytes are not the canonical projection of the payload")
        }
        return DecodedPayload(payload, owned, regenerated.sha256Hex)
    }

    private fun formatError(message: String): Nothing =
        throw CanonicalRejection(RejectionKind.FORMAT_VIOLATION, message)

    private fun decodeUtf8Strict(bytes: ByteArray): String {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: Exception) {
            throw CanonicalRejection(
                RejectionKind.FORMAT_VIOLATION,
                "stored bytes are not well-formed UTF-8",
            )
        }
    }

    private fun typedString(node: Any?, field: String): String {
        val value = ParserValue.toValue(node, depth = 2)
        if (value !is CanonicalValue.Str) formatError("$field must be a typed string")
        return value.value
    }

    private fun typedInt(node: Any?, field: String): Long {
        val value = ParserValue.toValue(node, depth = 2)
        if (value !is CanonicalValue.IntVal) formatError("$field must be a typed integer")
        return value.value
    }

    /** JSON構文木からtyped canonical値への変換。要素数・深さを制限する。 */
    private object ParserValue {
        fun toValue(node: Any?, depth: Int): CanonicalValue {
            if (depth > 32) formatError("canonical nesting depth exceeds 32")
            val array = node as? List<*>
                ?: formatError("typed canonical value must be an array")
            if (array.isEmpty()) formatError("typed canonical value must not be empty")
            return when (val tag = array[0]) {
                "s" -> CanonicalValue.Str(stringArg(array, tag))
                "e" -> CanonicalValue.EnumVal(stringArg(array, tag))
                "i" -> CanonicalValue.IntVal(
                    parseCanonicalInteger(stringArg(array, tag), "integer"),
                )
                "b" -> {
                    if (array.size != 2 || array[1] !is Boolean) {
                        formatError("typed boolean must be [\"b\",true|false]")
                    }
                    CanonicalValue.Bool(array[1] as Boolean)
                }
                "d" -> CanonicalValue.Digest(stringArg(array, tag))
                "y" -> CanonicalValue.BytesHex(stringArg(array, tag))
                "n" -> noArg(array, tag, CanonicalValue.Null)
                "a" -> noArg(array, tag, CanonicalValue.Absent)
                "x" -> noArg(array, tag, CanonicalValue.NotApplicable)
                "l" -> CanonicalValue.ListVal(children(array, tag, depth))
                "t" -> CanonicalValue.TupleVal(children(array, tag, depth))
                "m" -> {
                    if (array.size != 2) formatError("typed map must have 2 elements")
                    val entriesNode = array[1] as? List<*>
                        ?: formatError("typed map entries must be an array")
                    val seen = HashSet<String>()
                    val entries = entriesNode.map { entryNode ->
                        val entry = entryNode as? List<*>
                            ?: formatError("typed map entry must be an array")
                        if (entry.size != 2) formatError("typed map entry must have 2 elements")
                        val key = entry[0] as? String
                            ?: formatError("typed map key must be a string")
                        if (!seen.add(key)) formatError("duplicate map key '$key'")
                        key to toValue(entry[1], depth + 1)
                    }
                    CanonicalValue.MapVal(entries)
                }
                else -> formatError("unknown canonical tag '$tag'")
            }
        }

        private fun stringArg(array: List<*>, tag: Any?): String {
            if (array.size != 2) formatError("typed value '$tag' must have 2 elements")
            return array[1] as? String
                ?: formatError("typed value '$tag' argument must be a string")
        }

        private fun noArg(
            array: List<*>,
            tag: Any?,
            value: CanonicalValue,
        ): CanonicalValue {
            if (array.size != 1) formatError("typed value '$tag' must have 1 element")
            return value
        }

        private fun children(
            array: List<*>,
            tag: Any?,
            depth: Int,
        ): List<CanonicalValue> {
            if (array.size != 2) formatError("typed value '$tag' must have 2 elements")
            val childrenNode = array[1] as? List<*>
                ?: formatError("typed value '$tag' children must be an array")
            return childrenNode.map { toValue(it, depth + 1) }
        }
    }

    /**
     * canonical JSON部分集合（配列・文字列・真偽値のみ）のparser。
     * 数値・null・objectはcanonical形式に現れないため拒否する。
     * 空白もcanonical形式に現れないため拒否し、再生成照合と二重に守る。
     */
    private class Parser(
        private val text: String,
        private val limits: ResourceLimits,
    ) {
        private var pos = 0
        private var elements = 0

        fun parseTopLevel(): List<Any?> {
            val value = parseValue(depth = 1)
            if (pos != text.length) formatError("trailing data after canonical value")
            return value as? List<*>
                ?: formatError("canonical top level must be an array")
        }

        fun toCanonicalValue(node: Any?, depth: Int): CanonicalValue =
            ParserValue.toValue(node, depth)

        private fun parseValue(depth: Int): Any? {
            if (depth > 64) formatError("canonical nesting too deep")
            elements += 1
            if (elements > limits.maxElements.toLong() * 4L + 16) {
                throw CanonicalRejection(
                    RejectionKind.RESOURCE_LIMIT_EXCEEDED,
                    "canonical element count exceeds limit",
                )
            }
            if (pos >= text.length) formatError("unexpected end of canonical bytes")
            return when (text[pos]) {
                '[' -> parseArray(depth)
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                else -> formatError("unexpected character in canonical bytes")
            }
        }

        private fun parseArray(depth: Int): List<Any?> {
            pos += 1 // '['
            val result = mutableListOf<Any?>()
            if (pos < text.length && text[pos] == ']') {
                pos += 1
                return result
            }
            while (true) {
                result.add(parseValue(depth + 1))
                if (pos >= text.length) formatError("unterminated canonical array")
                when (text[pos]) {
                    ',' -> pos += 1
                    ']' -> {
                        pos += 1
                        return result
                    }
                    else -> formatError("expected ',' or ']' in canonical array")
                }
            }
        }

        private fun parseLiteral(word: String, value: Boolean): Boolean {
            if (!text.startsWith(word, pos)) formatError("invalid literal in canonical bytes")
            pos += word.length
            return value
        }

        private fun parseString(): String {
            pos += 1 // opening quote
            val sb = StringBuilder()
            while (true) {
                if (pos >= text.length) formatError("unterminated canonical string")
                val c = text[pos]
                when {
                    c == '"' -> {
                        pos += 1
                        return sb.toString()
                    }
                    c == '\\' -> {
                        pos += 1
                        if (pos >= text.length) formatError("unterminated escape")
                        when (val esc = text[pos]) {
                            '"' -> { sb.append('"'); pos += 1 }
                            '\\' -> { sb.append('\\'); pos += 1 }
                            'u' -> {
                                if (pos + 4 >= text.length) {
                                    formatError("truncated unicode escape")
                                }
                                val hex = text.substring(pos + 1, pos + 5)
                                val code = hex.toIntOrNull(16)
                                    ?: formatError("invalid unicode escape")
                                sb.append(code.toChar())
                                pos += 5
                            }
                            else -> formatError("unsupported escape '\\$esc'")
                        }
                    }
                    c.code < 0x20 -> formatError("raw control character in canonical string")
                    else -> {
                        sb.append(c)
                        pos += 1
                    }
                }
            }
        }
    }
}
