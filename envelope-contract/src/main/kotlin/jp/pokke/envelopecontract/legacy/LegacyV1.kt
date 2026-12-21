package jp.pokke.envelopecontract.legacy

import jp.pokke.envelopecontract.hash.CanonicalRejection
import jp.pokke.envelopecontract.hash.RejectionKind
import jp.pokke.envelopecontract.hash.ResourceLimits
import jp.pokke.envelopecontract.hash.escapeJsonString
import jp.pokke.envelopecontract.hash.sha256Hex

/**
 * Legacy／旧 Receipt 検証経路（WP-5、S-5、A-4）。
 *
 * 旧 v1（canonicalizationVersion=1）は既存 Event／Receipt の検証専用である。
 * 新規 append は eventHashEncodingVersion=2 で行い、旧 Hash の再計算・
 * 上書き・storedEnvelopeHash による代替は禁止する。本モジュールは検証のみを
 * 提供し、旧形式での新規作成 API は置かない。
 * GV-13 の既存固定ベクタは CanonicalRequestHasher の1件のみであり、
 * EventEnvelope／EventBatch の既存固定ベクタ再現とは主張しない。
 * Hash 検証成功と意味論 Replay 可否は分離する（U-1／A-21 Fail-closed）。
 */
object LegacyV1Verifier {

    /**
     * CanonicalRequestHasher v1 の canonical bytes 再現。
     * compact UTF-8 JSON、top-level 字段順固定、arguments キー昇順、
     * null と空の区別、canonicalizationVersion 自体を入力に含める。
     * Unicode normalization は行わない。
     */
    fun canonicalRequestBytes(
        commandType: String,
        targetId: String?,
        arguments: List<Pair<String, String>>,
        limits: ResourceLimits = ResourceLimits(),
    ): ByteArray {
        // R-08: sort・escape・確保の前に正確な上限検査を行う。
        // escape後長は最大で元文字列長の6倍＋引用符2として見積もる。
        var estimated = 128L
        fun addString(value: String) {
            estimated += value.length.toLong() * 6 + 2
            if (estimated > limits.maxCanonicalBytes) {
                throw CanonicalRejection(
                    RejectionKind.RESOURCE_LIMIT_EXCEEDED,
                    "legacy canonical bytes exceeds limit ${limits.maxCanonicalBytes}",
                )
            }
        }
        if (arguments.size > limits.maxElements) {
            throw CanonicalRejection(
                RejectionKind.RESOURCE_LIMIT_EXCEEDED,
                "legacy argument count exceeds limit ${limits.maxElements}",
            )
        }
        addString(commandType)
        targetId?.let { addString(it) }
        for ((key, value) in arguments) {
            addString(key)
            addString(value)
        }
        // 重複キーは Map 化前に検出する。後勝ちで畳む経路を使わない。
        val seen = HashSet<String>()
        for ((key, _) in arguments) {
            if (!seen.add(key)) {
                throw CanonicalRejection(
                    RejectionKind.FORMAT_VIOLATION,
                    "duplicate argument key '$key'",
                )
            }
        }
        val sortedArguments = arguments.sortedBy { it.first }
        val sb = StringBuilder()
        sb.append("{\"arguments\":{")
        sortedArguments.forEachIndexed { index, (key, value) ->
            if (index > 0) sb.append(',')
            sb.append(escapeJsonString(key, "argument key"))
                .append(':')
                .append(escapeJsonString(value, "argument value"))
        }
        sb.append("},\"canonicalizationVersion\":1,\"commandType\":")
            .append(escapeJsonString(commandType, "commandType"))
            .append(",\"targetId\":")
            .append(targetId?.let { escapeJsonString(it, "targetId") } ?: "null")
            .append('}')
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    /** CanonicalRequestHasher v1 の Hash 再計算（検証専用）。 */
    fun canonicalRequestHash(
        commandType: String,
        targetId: String?,
        arguments: List<Pair<String, String>>,
        limits: ResourceLimits = ResourceLimits(),
    ): String = sha256Hex(
        canonicalRequestBytes(commandType, targetId, arguments, limits),
    )

    /**
     * 旧記録の Hash 照合。保存値を書き換えず、一致／不一致だけを返す。
     * 一致しても意味論 Replay 可能とは扱わない。
     */
    fun verifyCanonicalRequest(
        commandType: String,
        targetId: String?,
        arguments: List<Pair<String, String>>,
        storedHash: String,
        limits: ResourceLimits = ResourceLimits(),
    ): Boolean =
        canonicalRequestHash(commandType, targetId, arguments, limits) == storedHash
}
