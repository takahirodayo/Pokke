package jp.pokke.core

/**
 * Store commit の結果。readback は Store が実際に保持する記録であり、
 * Service は candidate と意味照合（Semantic Match）してからでないと公開しない。
 * Store の自己申告だけで成功扱いにしないことが A-6 境界の要点である。
 */
sealed interface WorkspaceStoreCommitResult {
    /** commit 成功。readback が null の場合は読み戻し不一致として扱う。 */
    data class Committed(val readback: RecordedEvent?) : WorkspaceStoreCommitResult

    /** commit が確定失敗した。Active は不変で、同じ Command の再試行が可能。 */
    data class Failed(val reason: String) : WorkspaceStoreCommitResult

    /**
     * commit 結果が不明。Store 側に記録が残っている可能性があるため、
     * Active は公開せず、照合（reconciliation）が済むまで後続 Command を止める。
     */
    data class Unknown(val reason: String) : WorkspaceStoreCommitResult
}

/**
 * 永続化境界。実装は candidate の記録を原子的に commit し、保持内容を readback として返す。
 * 物理 Store（SQLite 等）は後続 Unit の責務であり、ここでは契約だけを固定する。
 *
 * commit が通常の [Exception] を throw した場合、Service は commit 済みの可能性を
 * 排除できないため [WorkspaceStoreCommitResult.Unknown] 相当として扱う。確定失敗は
 * 例外ではなく [WorkspaceStoreCommitResult.Failed] で返すこと。JVM [Error] は変換せず
 * そのまま伝播するが、Service は commit 呼び出し前に照合待ち保留を設定するため、
 * 記録後に Error が起きても Active 不変のまま後続 Command を受け付けない。
 *
 * commit 中のコールバックから同一 Service の execute を同一スレッドで再入呼び出ししても、
 * 内側 Command は実行開始前に [WorkspaceCommandResult.ReentrantExecutionRejected] で拒否され、
 * Store commit は行われない。再送する場合は外側 Command の完了後に通常経路で行うこと。
 * sequence 経路はそのまま再実行できるが、candidate 経路は外側公開で基点世代が進むため
 * 再 prepare が必要になる。コールバック内での即時再試行も再び拒否される。
 * また commit 中に別スレッドへ同一 Service の execute を委譲して同期 join 待ちすると、
 * Command ロック保持中のためデッドロックしうる。そのような委譲は行わないこと。
 */
fun interface WorkspaceCommandStore {
    fun commit(record: RecordedEvent): WorkspaceStoreCommitResult
}

/** Command 実行結果。失敗系はいずれも Active 不変であることを保証する。 */
sealed interface WorkspaceCommandResult {
    /** Store commit・readback・Semantic Match 成功後に Active を一度だけ置換した。 */
    data class Published(val generation: Long) : WorkspaceCommandResult

    /** 同一 EventId・同一 sequence・同一 event の冪等リトライ。Store commit は行っていない。 */
    data class AlreadyApplied(val generation: Long) : WorkspaceCommandResult

    /** commit 確定失敗。Active 不変、再試行可能。 */
    data class CommitFailed(val reason: String) : WorkspaceCommandResult

    /** readback が得られない、または candidate と一致しない。Active 不変、要照合。 */
    data class ReadbackMismatch(val reason: String) : WorkspaceCommandResult

    /** readback の意味内容が candidate と異なる。Active 不変、要照合。 */
    data class SemanticMismatch(val reason: String) : WorkspaceCommandResult

    /** commit 結果不明。Active 不変、要照合。自動再試行はしない。 */
    data class CommitUnknown(val reason: String) : WorkspaceCommandResult

    /** 基点世代が現在の Active 世代と異なる古い candidate。Store commit は行っていない。 */
    data class StaleCandidate(val baseGeneration: Long, val activeGeneration: Long) : WorkspaceCommandResult

    /**
     * 別 Service または standalone WorkspaceCore 由来の candidate。同じ世代でも生成元が
     * 異なれば公開せず、Store commit 前に拒否する。Active は不変である。
     */
    data object ForeignCandidate : WorkspaceCommandResult

    /** 照合待ち状態のため Command を受け付けない。Active 不変。 */
    data class RequiresReconciliation(val reason: String) : WorkspaceCommandResult

    /**
     * 同一 Service で別 Command 実行中の再入呼び出し。実行開始前に拒否し、
     * Store commit は行っていない。未実行が確定しているため Unknown ではなく、
     * 照合待ちにもしない。Active は不変である。
     */
    data object ReentrantExecutionRejected : WorkspaceCommandResult
}

/**
 * 統合設計 v0.5 A-6 の Application Service。
 *
 * Active Core 参照の所有者はこの Service に一本化する。WorkspaceCore は副作用なしに
 * immutable candidate を構築するだけであり、公開は Store commit・readback・Semantic Match の
 * 全てが成功した後に、Active snapshot 参照を一度だけ置換することで行う。
 * 置換前の中間状態（candidate）が外部から観測されることはない。
 *
 * candidate 構築から公開までは Command ロックで直列化し、さらに candidate の基点世代と
 * 現在の Active 世代の一致を検証するため、古い candidate の公開や二重公開は起きない。
 * 旧 WorkspaceCore.append 互換経路は Service 管理下の Core では封印され、本番経路から
 * 利用できない。
 */
class WorkspaceApplicationService(
    members: Map<MemberId, MemberKind>,
    private val principalVerifier: PrincipalVerifier,
    private val accessPolicy: AccessPolicy
) {
    /** Active Core と世代を束ねる不変 snapshot。公開はこの参照の単一代入だけである。 */
    private data class ActiveSnapshot(val core: WorkspaceCore, val generation: Long)

    private val commandLock = Any()

    /**
     * Command 実行中かどうか。再入拒否の判定に使う。
     *
     * 読み書きは常に [commandLock] 保持下で行う。別スレッドはモニターで待機してから
     * 入るため、ロック内でこのフラグが立っているのは同一スレッド再入の場合だけであり、
     * 別スレッドの通常 Command が誤って拒否されることはない。そのため @Volatile は不要である。
     */
    private var executing = false

    /**
     * この Service インスタンス固有の candidate 生成元トークン。値そのものに意味はなく、
     * 参照同一性だけが生成元を表すため、別 Service が偶然一致させることはできない。
     */
    private val candidateOwnerToken = Any()

    @Volatile
    private var active: ActiveSnapshot

    /** commit 不明・readback 不一致後は照合が済むまで fail-closed に止める理由。 */
    @Volatile
    private var reconciliationReason: String? = null

    init {
        val core = WorkspaceCore(members, principalVerifier, accessPolicy)
        // 本番 Active を互換経路から直接書き換えられないよう封印する。
        core.appendSealed = true
        active = ActiveSnapshot(core, generation = 0L)
    }

    /** 現在の Active 世代。candidate の基点世代検証と外部の整合確認に使う。 */
    val activeGeneration: Long
        get() = active.generation

    /** 照合待ちかどうか。true の間は新規 Command を受け付けない。 */
    val requiresReconciliation: Boolean
        get() = reconciliationReason != null

    /**
     * 現在の Active に対する member-scoped view。
     * snapshot 参照を一度だけ読み、その Core の view を返すため中間状態は観測されない。
     */
    fun viewFor(principal: PrincipalToken): MemberView = active.core.viewFor(principal)

    /** 現在の Active に対する context read 判定。view と同じ snapshot 基準である。 */
    fun canReadContextFor(principal: PrincipalToken, contextRef: BodyRef): Boolean =
        active.core.canReadContextFor(principal, contextRef)

    /** 現在の Active に対する metadata-only 診断。 */
    fun restrictedDiagnostic(principal: PrincipalToken): RestrictedDiagnostic =
        active.core.restrictedDiagnostic(principal)

    /**
     * candidate を副作用なしに構築する。Active は変化しない。
     * 構築後に Active が進んだ場合、その candidate は古くなり [execute] で拒否される。
     */
    fun prepare(
        sequence: Long,
        principal: PrincipalToken,
        event: DomainEvent
    ): WorkspaceCore.Candidate = synchronized(commandLock) {
        val snapshot = active
        snapshot.core.prepareAppendOwned(snapshot.generation, sequence, principal, event, candidateOwnerToken)
    }

    /**
     * candidate 構築から公開までを直列化して一括実行する通常経路。
     * 認可・Reducer 検証の失敗は DomainViolation として投げ、Active は不変である。
     */
    fun execute(
        sequence: Long,
        principal: PrincipalToken,
        event: DomainEvent,
        store: WorkspaceCommandStore
    ): WorkspaceCommandResult = runExclusiveCommand {
        val snapshot = active
        val candidate = snapshot.core.prepareAppendOwned(snapshot.generation, sequence, principal, event, candidateOwnerToken)
        executeLocked(candidate, store)
    }

    /**
     * 事前に構築した candidate を公開する。基点世代が現在の Active 世代と異なる場合は
     * 古い candidate として Store commit 前に拒否し、二重公開も同じ検証で防ぐ。
     */
    fun execute(
        candidate: WorkspaceCore.Candidate,
        store: WorkspaceCommandStore
    ): WorkspaceCommandResult = runExclusiveCommand {
        executeLocked(candidate, store)
    }

    /**
     * 両 execute 経路共通の実行ガード。
     *
     * Command ロックは JVM モニターであり同一スレッド再入を許すため、ロックだけでは
     * Store commit 中のコールバック再入を止められない。再入した内側が公開した後に
     * 外側が古い snapshot 基準の candidate を代入すると内側更新が消失するため、
     * snapshot 取得・candidate 生成より前に実行中フラグで再入を拒否する。
     * 拒否は例外ではなく型付き結果で返す。例外にすると外側 commit の catch で
     * CommitUnknown へ誤変換され、挙動が Store 実装依存になるためである。
     * フラグは finally で必ず解除し、例外・JVM Error 経路でも残らない。
     * commit 区間の Error では照合待ち保留が残るため、後続 Command は
     * [WorkspaceCommandResult.RequiresReconciliation] で拒否され、安全側に止まる。
     */
    private fun runExclusiveCommand(block: () -> WorkspaceCommandResult): WorkspaceCommandResult =
        synchronized(commandLock) {
            if (executing) {
                return WorkspaceCommandResult.ReentrantExecutionRejected
            }
            executing = true
            try {
                block()
            } finally {
                executing = false
            }
        }

    private fun executeLocked(
        candidate: WorkspaceCore.Candidate,
        store: WorkspaceCommandStore
    ): WorkspaceCommandResult {
        // 生成元検証は世代検証・冪等判定・Store commit より前に行う。同じ世代でも
        // 別 Service / standalone 由来 candidate はこの Service の Active を置換できない。
        if (candidate.ownerToken !== candidateOwnerToken) {
            return WorkspaceCommandResult.ForeignCandidate
        }
        reconciliationReason?.let { return WorkspaceCommandResult.RequiresReconciliation(it) }
        val snapshot = active
        if (candidate.baseGeneration != snapshot.generation) {
            return WorkspaceCommandResult.StaleCandidate(candidate.baseGeneration, snapshot.generation)
        }
        if (candidate.alreadyApplied) {
            return WorkspaceCommandResult.AlreadyApplied(snapshot.generation)
        }
        // commit 結果が確定するまでは悲観的に照合待ち保留を設定する。JVM Error は
        // 捕捉せず伝播させるため、catch 側で保留を設定する方式では記録後 Error を
        // 取りこぼす。先に倒しておけば、commit・readback 照合区間のどの抜け方でも
        // 「Store 記録済みの可能性あり・Active 旧世代・保留なし」にならない。
        // 理由は固定文のみとし、生の例外文・Error 文は入れない。
        reconciliationReason = "store commit outcome is unconfirmed"
        // catch 範囲は commit 呼び出しだけに限定する。commit 後に throw された場合も
        // 記録が残っている可能性を排除できないため、Unknown 相当として fail-closed に止める。
        // Error はここでは捕捉しない。
        val result = try {
            store.commit(candidate.record)
        } catch (e: Exception) {
            WorkspaceStoreCommitResult.Unknown("store commit threw an exception")
        }
        return when (result) {
            is WorkspaceStoreCommitResult.Failed -> {
                // Failed は契約上「確実に未 commit・再試行可能」であり、保留を残すと
                // CommitFailed が照合待ち終端になって契約が変わるため解除する。
                reconciliationReason = null
                WorkspaceCommandResult.CommitFailed(result.reason)
            }
            is WorkspaceStoreCommitResult.Unknown -> {
                // Store に残っている可能性があるため、照合なしに先へ進まない。
                reconciliationReason = result.reason
                WorkspaceCommandResult.CommitUnknown(result.reason)
            }
            is WorkspaceStoreCommitResult.Committed -> {
                val readback = result.readback
                when {
                    readback == null -> {
                        reconciliationReason = "store readback is missing"
                        WorkspaceCommandResult.ReadbackMismatch("store readback is missing")
                    }
                    !semanticallyMatches(candidate.record, readback) -> {
                        reconciliationReason = "store readback does not match candidate"
                        WorkspaceCommandResult.SemanticMismatch("store readback does not match candidate")
                    }
                    else -> {
                        // ここが唯一の公開点。Active snapshot 参照を一度だけ置換する。
                        // 保留解除は置換の後にする。逆順だと解除後・置換前の Error で
                        // 「記録済み・Active 旧世代・保留なし」に戻るためである。
                        val nextGeneration = snapshot.generation + 1
                        active = ActiveSnapshot(candidate.nextCore, nextGeneration)
                        reconciliationReason = null
                        WorkspaceCommandResult.Published(nextGeneration)
                    }
                }
            }
        }
    }

    /**
     * Semantic Match。sequence・Event 本体・発生主体が candidate と一致するかを見る。
     * RoundOpened.requiredReviewers は集合の内容で等価判定されるため、
     * snapshot 化の前後で意味が変わることはない。
     */
    private fun semanticallyMatches(expected: RecordedEvent, actual: RecordedEvent): Boolean =
        expected.sequence == actual.sequence &&
            expected.event == actual.event &&
            expected.sourceKind == actual.sourceKind &&
            expected.sourceId == actual.sourceId
}
