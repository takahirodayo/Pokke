package jp.pokke.envelopecontract.hash

/**
 * Hash 4値の計算（M3-I-8 §5、A-2／A-4／A-6／A-7 合意）。
 *
 * 包含は payloadHash → preAppendEnvelopeHash → eventBatchHash／
 * storedEnvelopeHash の一方向のみとし、循環参照を作らない。
 * eventBatchHash と storedEnvelopeHash は互いを入力に含めず、
 * Receipt 照合を storedEnvelopeHash で代替しない。
 * eventHashEncodingVersion=2 を用途分離文字列と版字段の両方に含める。
 * 旧 v1 記録は旧検証経路（legacy package）で扱い、v2 で再計算しない。
 */
object EnvelopeHashes {
    const val ENCODING_VERSION: Long = 2L

    private val EVENT_TYPE_PATTERN = Regex("[A-Z][A-Za-z0-9]*")
    private val FIELD_NAME_PATTERN = Regex("[a-z][A-Za-z0-9]*")

    private fun formatError(message: String): Nothing =
        throw CanonicalRejection(RejectionKind.FORMAT_VIOLATION, message)

    private fun requireVersion(version: Long) {
        if (version != ENCODING_VERSION) {
            formatError(
                "eventHashEncodingVersion $version is not supported by the v2 encoder; " +
                    "legacy records must use the legacy verification path",
            )
        }
    }

    private fun requireEventType(eventType: String) {
        if (!EVENT_TYPE_PATTERN.matches(eventType)) {
            formatError("eventType '$eventType' must be bare PascalCase")
        }
    }

    private fun requireSchemaVersion(schemaVersion: Long) {
        if (schemaVersion < 1 || schemaVersion > Int.MAX_VALUE) {
            formatError("schemaVersion $schemaVersion is outside 1..2147483647")
        }
    }

    private fun requireNonEmpty(value: String, field: String) {
        if (value.isEmpty()) formatError("$field must not be empty")
        requireWellFormed(value, field)
    }

    /**
     * payload 字段集合の検証。字段名は小文字 camelCase に制限し、
     * 値タグは s/e/i/b/d/y/n/a/l/m のみ許す。t（固定字段構造体専用）と
     * x（契約スロット専用）は payload 値に使わない。
     */
    fun validatePayload(payload: CanonicalValue.MapVal) {
        fun checkValue(value: CanonicalValue, path: String) {
            when (value) {
                is CanonicalValue.TupleVal ->
                    formatError("$path: tuple values are reserved for fixed-field structures")
                CanonicalValue.NotApplicable ->
                    formatError("$path: N/A is reserved for contract slots, not payload values")
                is CanonicalValue.ListVal ->
                    value.elements.forEachIndexed { i, e -> checkValue(e, "$path[$i]") }
                is CanonicalValue.MapVal -> {
                    for ((key, entryValue) in value.entries) {
                        if (!FIELD_NAME_PATTERN.matches(key)) {
                            formatError("$path: field name '$key' must be lower camelCase")
                        }
                        checkValue(entryValue, "$path.$key")
                    }
                }
                else -> Unit
            }
        }
        checkValue(payload, "payload")
    }

    /** payloadHash の canonical bytes。Golden Vector 三点照合の対象。 */
    fun payloadCanonicalBytes(
        eventType: String,
        schemaVersion: Long,
        eventHashEncodingVersion: Long = ENCODING_VERSION,
        payload: CanonicalValue.MapVal,
        limits: ResourceLimits = ResourceLimits(),
    ): CanonicalBytes {
        requireVersion(eventHashEncodingVersion)
        requireEventType(eventType)
        requireSchemaVersion(schemaVersion)
        validatePayload(payload)
        return CanonicalEncoder(limits).encodeTopLevel(
            "pokke:m3:event-payload:v2",
            listOf(
                CanonicalValue.Str(eventType),
                CanonicalValue.IntVal(schemaVersion),
                CanonicalValue.IntVal(eventHashEncodingVersion),
                payload,
            ),
        )
    }

    /** payloadHash（型付き canonical bytes の SHA-256）。保存 bytes Digest とは分離する。 */
    fun payloadHash(
        eventType: String,
        schemaVersion: Long,
        eventHashEncodingVersion: Long = ENCODING_VERSION,
        payload: CanonicalValue.MapVal,
        limits: ResourceLimits = ResourceLimits(),
    ): String = payloadCanonicalBytes(
        eventType, schemaVersion, eventHashEncodingVersion, payload, limits,
    ).sha256Hex

    /**
     * preAppendEnvelopeHash の入力スロット。
     *
     * ruleVersion の型（整数 i／文字列 s）は A-13 最終判断待ちであり、
     * sourceKind の値集合は A-17 帰属表完成まで候補である。本型はどちらも
     * 型付き canonical 値のスロットとして受け取り、型・値集合を先取りして
     * 確定しない。そのため preAppend 入力全体を固定する Golden Vector
     * （GV-1 preAppend 部分、GV-2、GV-3、GV-5）は Phase GO-1 では保留であり、
     * 本関数の性質確認をもって Golden Vector 合格とは扱わない。
     */
    data class PreAppendInput(
        val eventId: String,
        val eventType: String,
        val schemaVersion: Long,
        val ruleSetId: String,
        /** 型未確定（A-13）。IntVal または Str のみ受け付ける。 */
        val ruleVersion: CanonicalValue,
        val ruleDigest: String,
        val ruleBundleCanonicalizationVersion: Long,
        /** t 構造体または x（条件外）。スロット自体は落とさない。 */
        val appendReducerProvenance: CanonicalValue,
        val replayReducerProvenance: CanonicalValue,
        val detectorProvenance: CanonicalValue,
        /** 値集合未確定（A-17）。EnumVal の形式のみ検証する。 */
        val sourceKind: CanonicalValue.EnumVal,
        val sourceId: String,
        val appendPathClass: String,
        val payloadHash: String,
        val eventHashEncodingVersion: Long = ENCODING_VERSION,
    )

    private fun requireProvenanceSlot(value: CanonicalValue, field: String) {
        if (value !is CanonicalValue.TupleVal && value != CanonicalValue.NotApplicable) {
            formatError("$field must be a provenance tuple or N/A")
        }
    }

    /** preAppendEnvelopeHash の canonical bytes。policyVersion スロットは置かない。 */
    fun preAppendCanonicalBytes(
        input: PreAppendInput,
        limits: ResourceLimits = ResourceLimits(),
    ): CanonicalBytes {
        requireVersion(input.eventHashEncodingVersion)
        requireNonEmpty(input.eventId, "eventId")
        requireEventType(input.eventType)
        requireSchemaVersion(input.schemaVersion)
        requireNonEmpty(input.ruleSetId, "ruleSetId")
        if (input.ruleVersion !is CanonicalValue.IntVal &&
            input.ruleVersion !is CanonicalValue.Str
        ) {
            formatError("ruleVersion slot must be an integer or string typed value")
        }
        if (input.ruleBundleCanonicalizationVersion < 1 ||
            input.ruleBundleCanonicalizationVersion > Int.MAX_VALUE
        ) {
            formatError("ruleBundleCanonicalizationVersion is outside 1..2147483647")
        }
        requireProvenanceSlot(input.appendReducerProvenance, "appendReducerProvenance")
        requireProvenanceSlot(input.replayReducerProvenance, "replayReducerProvenance")
        requireProvenanceSlot(input.detectorProvenance, "detectorProvenance")
        requireNonEmpty(input.sourceId, "sourceId")
        if (input.appendPathClass != "COMMAND_BATCH" &&
            input.appendPathClass != "SINGLE_APPEND"
        ) {
            formatError("appendPathClass must be COMMAND_BATCH or SINGLE_APPEND")
        }
        return CanonicalEncoder(limits).encodeTopLevel(
            "pokke:m3:event-envelope-pre-append:v2",
            listOf(
                CanonicalValue.IntVal(input.eventHashEncodingVersion),
                CanonicalValue.Str(input.eventId),
                CanonicalValue.Str(input.eventType),
                CanonicalValue.IntVal(input.schemaVersion),
                CanonicalValue.Str(input.ruleSetId),
                input.ruleVersion,
                CanonicalValue.Digest(input.ruleDigest),
                CanonicalValue.IntVal(input.ruleBundleCanonicalizationVersion),
                input.appendReducerProvenance,
                input.replayReducerProvenance,
                input.detectorProvenance,
                input.sourceKind,
                CanonicalValue.Str(input.sourceId),
                CanonicalValue.EnumVal(input.appendPathClass),
                CanonicalValue.Digest(input.payloadHash),
            ),
        )
    }

    fun preAppendEnvelopeHash(
        input: PreAppendInput,
        limits: ResourceLimits = ResourceLimits(),
    ): String = preAppendCanonicalBytes(input, limits).sha256Hex

    /** eventBatchHash の canonical bytes。空 batch は定義せず拒否する。 */
    fun eventBatchCanonicalBytes(
        preAppendEnvelopeHashes: List<String>,
        eventHashEncodingVersion: Long = ENCODING_VERSION,
        limits: ResourceLimits = ResourceLimits(),
    ): CanonicalBytes {
        requireVersion(eventHashEncodingVersion)
        if (preAppendEnvelopeHashes.isEmpty()) {
            formatError("COMMAND_BATCH must contain at least one event; empty batch hash is undefined")
        }
        // F-12: ListVal変換（map確保）より前に、checked arithmeticで
        // 正確なbyte budget（45 + 73*N）とelement数（N+2）を検査し、
        // Digest形式も変換前に検証する。domainは固定literal
        // "pokke:m3:event-batch:v2" 前提の定数である。
        val n = preAppendEnvelopeHashes.size.toLong()
        val byteBudget = try {
            Math.addExact(45L, Math.multiplyExact(73L, n))
        } catch (e: ArithmeticException) {
            throw CanonicalRejection(
                RejectionKind.RESOURCE_LIMIT_EXCEEDED,
                "canonical bytes exceeds limit ${limits.maxCanonicalBytes}",
            )
        }
        if (byteBudget > limits.maxCanonicalBytes) {
            throw CanonicalRejection(
                RejectionKind.RESOURCE_LIMIT_EXCEEDED,
                "canonical bytes exceeds limit ${limits.maxCanonicalBytes}",
            )
        }
        if (n + 2 > limits.maxElements) {
            throw CanonicalRejection(
                RejectionKind.RESOURCE_LIMIT_EXCEEDED,
                "element count exceeds limit ${limits.maxElements}",
            )
        }
        for (hex in preAppendEnvelopeHashes) {
            if (hex.length != 64 || hex.any { it !in '0'..'9' && it !in 'a'..'f' }) {
                formatError("digest must be 64 lowercase hex characters")
            }
        }
        return CanonicalEncoder(limits).encodeTopLevel(
            "pokke:m3:event-batch:v2",
            listOf(
                CanonicalValue.IntVal(eventHashEncodingVersion),
                CanonicalValue.ListVal(
                    preAppendEnvelopeHashes.map { CanonicalValue.Digest(it) },
                ),
            ),
        )
    }

    /**
     * eventBatchHash。SINGLE_APPEND では呼び出さず、Hash 自体を計算しない。
     * 要素数1のリストで代替計算することもしない。
     */
    fun eventBatchHash(
        preAppendEnvelopeHashes: List<String>,
        eventHashEncodingVersion: Long = ENCODING_VERSION,
        limits: ResourceLimits = ResourceLimits(),
    ): String = eventBatchCanonicalBytes(
        preAppendEnvelopeHashes, eventHashEncodingVersion, limits,
    ).sha256Hex

    /** storedEnvelopeHash の canonical bytes。保存 bytes Digest は必須包含。 */
    fun storedCanonicalBytes(
        workspaceId: String,
        streamKind: String,
        sequence: Long,
        eventId: String,
        eventType: String,
        schemaVersion: Long,
        preAppendEnvelopeHash: String,
        storedBytesDigest: String,
        eventHashEncodingVersion: Long = ENCODING_VERSION,
        limits: ResourceLimits = ResourceLimits(),
    ): CanonicalBytes {
        requireVersion(eventHashEncodingVersion)
        requireNonEmpty(workspaceId, "workspaceId")
        if (sequence < 1) formatError("sequence must be at least 1")
        requireNonEmpty(eventId, "eventId")
        requireEventType(eventType)
        requireSchemaVersion(schemaVersion)
        return CanonicalEncoder(limits).encodeTopLevel(
            "pokke:m3:event-stored-envelope:v2",
            listOf(
                CanonicalValue.IntVal(eventHashEncodingVersion),
                CanonicalValue.TupleVal(
                    listOf(
                        CanonicalValue.Str(workspaceId),
                        CanonicalValue.EnumVal(streamKind),
                    ),
                ),
                CanonicalValue.IntVal(sequence),
                CanonicalValue.Str(eventId),
                CanonicalValue.Str(eventType),
                CanonicalValue.IntVal(schemaVersion),
                CanonicalValue.Digest(preAppendEnvelopeHash),
                CanonicalValue.Digest(storedBytesDigest),
            ),
        )
    }

    fun storedEnvelopeHash(
        workspaceId: String,
        streamKind: String,
        sequence: Long,
        eventId: String,
        eventType: String,
        schemaVersion: Long,
        preAppendEnvelopeHash: String,
        storedBytesDigest: String,
        eventHashEncodingVersion: Long = ENCODING_VERSION,
        limits: ResourceLimits = ResourceLimits(),
    ): String = storedCanonicalBytes(
        workspaceId, streamKind, sequence, eventId, eventType, schemaVersion,
        preAppendEnvelopeHash, storedBytesDigest, eventHashEncodingVersion, limits,
    ).sha256Hex
}
