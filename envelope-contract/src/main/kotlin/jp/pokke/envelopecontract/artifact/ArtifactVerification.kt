package jp.pokke.envelopecontract.artifact

/**
 * Artifact 検証境界（WP-6、S-6、D-8）。
 *
 * 検証は構造／完全性／出所・信頼／意味の4独立項目とし、Promotion
 * ゲートとは分離する。検証成功のみ、または外部判断入力なしでは
 * Promotion しない（自動 Promotion 禁止）。外部判断は検証結果から
 * 内部生成せず、明示的な外部判断を入力として受け取るインターフェース
 * までを本モジュールの範囲とする。
 * Promotion 許可主体・認可条件・判断記録の形式／保存／取消しは
 * 未確定として別判断に残し、ここでは決めない。
 * Registry 取得実方式・署名・鍵管理・外部 anchor は含めない。
 */

/** 4検証項目それぞれの結果。項目間の代替・相殺はしない。 */
data class ArtifactVerificationResult(
    /** 構造: 形式として妥当か。 */
    val structure: Boolean,
    /** 完全性: digest 一致等、内容が改変されていないか。 */
    val integrity: Boolean,
    /** 出所・信頼: 信頼できる出所から取得したものか。 */
    val originTrust: Boolean,
    /** 意味: 内容が用途に対して妥当か。 */
    val semantics: Boolean,
) {
    /** 4項目すべて成功したかどうか。Promotion 許可とは別事実。 */
    val allPassed: Boolean
        get() = structure && integrity && originTrust && semantics
}

/**
 * 明示的な外部判断の入力。誰が判断してよいか・どの条件で許可されるかは
 * 別判断であり、本型はその主体・条件を表さない。
 */
fun interface ExternalPromotionDecision {
    /** 外部判断として Promotion を許可するかどうかを返す。 */
    fun isPromotionApproved(): Boolean
}

/** Promotion 状態。既定は未 Promotion で保持する。 */
enum class PromotionState { NOT_PROMOTED, PROMOTED }

object PromotionGate {

    /**
     * 検証結果と外部判断入力から Promotion 状態を決める。
     * 外部判断入力が無い場合、または許可でない場合は未 Promotion のまま。
     * 検証成功を外部判断の代わりにしない。
     */
    fun evaluate(
        verification: ArtifactVerificationResult,
        externalDecision: ExternalPromotionDecision?,
    ): PromotionState {
        if (!verification.allPassed) return PromotionState.NOT_PROMOTED
        if (externalDecision == null) return PromotionState.NOT_PROMOTED
        if (!externalDecision.isPromotionApproved()) return PromotionState.NOT_PROMOTED
        return PromotionState.PROMOTED
    }
}
