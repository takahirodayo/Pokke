package jp.pokke.core

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * 統合設計 v0.5 A-6 受入テスト。
 *
 * Application Service が Active 所有者であり、Store commit・readback・Semantic Match の
 * 成功後にだけ Active 参照を一度置換すること、失敗系で Active が不変であること、
 * 古い candidate と旧互換経路の二重公開が防がれることを検証する。
 */
class WorkspaceApplicationServiceTest {
    private val human = MemberId("human")
    private val ai = MemberId("ai")
    private val humanPrincipal = PrincipalToken("human-session")
    private val aiPrincipal = PrincipalToken("ai-session")
    private val allowAllPolicy = object : AccessPolicy {
        override fun canReadWork(memberId: MemberId, workId: WorkId) = true
        override fun canReadDeliverable(memberId: MemberId, deliverableId: DeliverableId) = true
        override fun canReadRound(memberId: MemberId, roundId: RoundId) = true
        override fun canReadAcceptance(memberId: MemberId, record: AcceptanceRecord) = true
        override fun canReadContext(memberId: MemberId, contextRef: BodyRef) = true
    }
    private val verifier = PrincipalVerifier { token ->
        when (token) {
            humanPrincipal -> PrincipalIdentity(human, PrincipalKind.HUMAN)
            aiPrincipal -> PrincipalIdentity(ai, PrincipalKind.AI)
            else -> null
        }
    }
    private val members = mapOf(human to MemberKind.HUMAN, ai to MemberKind.AI)

    private fun service() = WorkspaceApplicationService(members, verifier, allowAllPolicy)

    /** commit 内容をそのまま readback する正常 Store。呼び出し回数を数える。 */
    private class RecordingStore(
        private val behavior: (RecordedEvent) -> WorkspaceStoreCommitResult =
            { WorkspaceStoreCommitResult.Committed(it) }
    ) : WorkspaceCommandStore {
        var commitCount = 0
        val committed = mutableListOf<RecordedEvent>()
        override fun commit(record: RecordedEvent): WorkspaceStoreCommitResult {
            commitCount++
            val result = behavior(record)
            if (result is WorkspaceStoreCommitResult.Committed) committed += record
            return result
        }
    }

    private fun workCreated(id: String, work: String) =
        WorkCreated(EventId(id), workId = WorkId(work))

    @Test fun a6_success_publishes_once_and_intermediate_state_is_not_observable() {
        val service = service()
        var viewDuringCommit: MemberView? = null
        var generationDuringCommit = -1L
        val store = WorkspaceCommandStore { record ->
            // commit 中はまだ公開前であり、旧 Active だけが観測できるはずである。
            viewDuringCommit = service.viewFor(humanPrincipal)
            generationDuringCommit = service.activeGeneration
            WorkspaceStoreCommitResult.Committed(record)
        }
        val result = service.execute(1, humanPrincipal, workCreated("e1", "w1"), store)
        assertEquals(WorkspaceCommandResult.Published(1L), result)
        assertEquals(1L, (result as WorkspaceCommandResult.Published).generation)
        assertFalse(service.requiresReconciliation)
        assertEquals(1L, service.activeGeneration)
        // 成功時は Active 置換後に commit 前保留が解除されている。
        assertFalse(service.requiresReconciliation)
        assertTrue(viewDuringCommit!!.works.isEmpty())
        assertEquals(0L, generationDuringCommit)
        assertEquals(listOf(WorkId("w1")), service.viewFor(humanPrincipal).works.map { it.workId })
    }

    @Test fun a6_commit_failure_leaves_active_unchanged_and_allows_retry() {
        val service = service()
        val failing = RecordingStore { WorkspaceStoreCommitResult.Failed("disk full") }
        val result = service.execute(1, humanPrincipal, workCreated("e1", "w1"), failing)
        assertTrue(result is WorkspaceCommandResult.CommitFailed)
        assertEquals("disk full", (result as WorkspaceCommandResult.CommitFailed).reason)
        // Failed は確実な未 commit なので、commit 前保留は解除され再試行できる。
        assertFalse(service.requiresReconciliation)
        assertEquals(0L, service.activeGeneration)
        assertTrue(service.viewFor(humanPrincipal).works.isEmpty())
        // 確定失敗は再試行可能であり、sequence / EventId は消費されていない。
        val ok = RecordingStore()
        assertEquals(
            WorkspaceCommandResult.Published(1L),
            service.execute(1, humanPrincipal, workCreated("e1", "w1"), ok)
        )
    }

    @Test fun a6_readback_mismatch_leaves_active_unchanged_and_requires_reconciliation() {
        val service = service()
        val store = RecordingStore { WorkspaceStoreCommitResult.Committed(null) }
        val result = service.execute(1, humanPrincipal, workCreated("e1", "w1"), store)
        assertTrue(result is WorkspaceCommandResult.ReadbackMismatch)
        assertEquals("store readback is missing", (result as WorkspaceCommandResult.ReadbackMismatch).reason)
        assertEquals(0L, service.activeGeneration)
        assertTrue(service.viewFor(humanPrincipal).works.isEmpty())
        assertTrue(service.requiresReconciliation)
        val next = service.execute(1, humanPrincipal, workCreated("e1", "w1"), RecordingStore())
        assertTrue(next is WorkspaceCommandResult.RequiresReconciliation)
        assertEquals("store readback is missing", (next as WorkspaceCommandResult.RequiresReconciliation).reason)
    }

    @Test fun a6_semantic_mismatch_leaves_active_unchanged_and_requires_reconciliation() {
        val service = service()
        // readback の意味内容（workId）が candidate と異なる Store。
        val store = RecordingStore { record ->
            WorkspaceStoreCommitResult.Committed(
                record.copy(event = workCreated("e1", "other"))
            )
        }
        val result = service.execute(1, humanPrincipal, workCreated("e1", "w1"), store)
        assertTrue(result is WorkspaceCommandResult.SemanticMismatch)
        assertEquals("store readback does not match candidate", (result as WorkspaceCommandResult.SemanticMismatch).reason)
        assertEquals(0L, service.activeGeneration)
        assertTrue(service.viewFor(humanPrincipal).works.isEmpty())
        assertTrue(service.requiresReconciliation)
    }

    @Test fun a6_commit_unknown_leaves_active_unchanged_and_blocks_further_commands() {
        val service = service()
        val store = RecordingStore { WorkspaceStoreCommitResult.Unknown("timeout") }
        val result = service.execute(1, humanPrincipal, workCreated("e1", "w1"), store)
        assertTrue(result is WorkspaceCommandResult.CommitUnknown)
        assertEquals("timeout", (result as WorkspaceCommandResult.CommitUnknown).reason)
        assertEquals(0L, service.activeGeneration)
        assertTrue(service.viewFor(humanPrincipal).works.isEmpty())
        // 不明結果の自動再試行はせず、後続 Command も照合まで止める。
        val retryStore = RecordingStore()
        val retry = service.execute(1, humanPrincipal, workCreated("e1", "w1"), retryStore)
        assertTrue(retry is WorkspaceCommandResult.RequiresReconciliation)
        assertEquals(0, retryStore.commitCount)
    }

    @Test fun a6_stale_candidate_is_rejected_before_store_commit() {
        val service = service()
        assertEquals(
            WorkspaceCommandResult.Published(1L),
            service.execute(1, humanPrincipal, workCreated("e0", "w0"), RecordingStore())
        )
        // Capture a candidate at a non-zero base generation, then advance Active again.
        val stale = service.prepare(2, humanPrincipal, workCreated("e1", "w1"))
        val ok = RecordingStore()
        assertEquals(
            WorkspaceCommandResult.Published(2L),
            service.execute(2, humanPrincipal, workCreated("e2", "w2"), ok)
        )
        val store = RecordingStore()
        val result = service.execute(stale, store)
        assertEquals(WorkspaceCommandResult.StaleCandidate(1L, 2L), result)
        val staleResult = result as WorkspaceCommandResult.StaleCandidate
        // Kotlin same-module property access can read the backing field directly; invoke the JVM
        // getter so MutKt's getter mutation is actually exercised.
        val baseGenerationGetter = staleResult.javaClass.getDeclaredMethod("getBaseGeneration")
        assertEquals(1L, baseGenerationGetter.invoke(staleResult))
        assertEquals(2L, staleResult.activeGeneration)
        assertEquals(0, store.commitCount)
        assertEquals(listOf(WorkId("w0"), WorkId("w2")), service.viewFor(humanPrincipal).works.map { it.workId })
    }

    @Test fun a6_same_candidate_cannot_be_published_twice() {
        val service = service()
        val candidate = service.prepare(1, humanPrincipal, workCreated("e1", "w1"))
        val store = RecordingStore()
        assertEquals(WorkspaceCommandResult.Published(1L), service.execute(candidate, store))
        val second = service.execute(candidate, store)
        assertTrue(second is WorkspaceCommandResult.StaleCandidate)
        assertEquals(1, store.commitCount)
        assertEquals(1L, service.activeGeneration)
    }

    @Test fun a6_candidate_build_is_side_effect_free_and_immutable() {
        val service = service()
        val reviewers = mutableSetOf(human, ai)
        val candidate = service.prepare(
            1, humanPrincipal,
            RoundOpened(EventId("e1"), roundId = RoundId("r1"), requiredReviewers = reviewers)
        )
        // candidate 構築だけでは Active は変化しない。
        assertEquals(0L, service.activeGeneration)
        assertTrue(service.viewFor(humanPrincipal).rounds.isEmpty())
        // 呼び出し側が元の MutableSet を変更しても candidate の記録は変わらない。
        reviewers.remove(ai)
        val recorded = candidate.record.event as RoundOpened
        assertEquals(setOf(human, ai), recorded.requiredReviewers)
        assertFailsWith<UnsupportedOperationException> {
            (recorded.requiredReviewers as MutableSet).add(human)
        }
        val store = RecordingStore()
        assertEquals(WorkspaceCommandResult.Published(1L), service.execute(candidate, store))
        assertEquals(1, service.viewFor(humanPrincipal).rounds.size)
    }

    @Test fun a6_idempotent_retry_does_not_commit_or_advance_generation() {
        val service = service()
        val store = RecordingStore()
        assertEquals(
            WorkspaceCommandResult.Published(1L),
            service.execute(1, humanPrincipal, workCreated("e1", "w1"), store)
        )
        val retry = service.execute(1, humanPrincipal, workCreated("e1", "w1"), store)
        assertEquals(WorkspaceCommandResult.AlreadyApplied(1L), retry)
        assertEquals(1L, (retry as WorkspaceCommandResult.AlreadyApplied).generation)
        assertEquals(1, store.commitCount)
        assertEquals(1L, service.activeGeneration)
    }

    @Test fun a6_managed_core_rejects_legacy_append_while_standalone_append_still_works() {
        // candidate の次状態 Core は封印されており、旧互換経路から二重公開できない。
        val service = service()
        val candidate = service.prepare(1, humanPrincipal, workCreated("e1", "w1"))
        val sealedGetter = WorkspaceCore::class.java.getDeclaredMethod("getAppendSealed\$core")
        sealedGetter.isAccessible = true
        assertEquals(true, sealedGetter.invoke(candidate.nextCore))
        assertFailsWith<DomainViolation> {
            candidate.nextCore.append(2, humanPrincipal, workCreated("e2", "w2"))
        }
        // 単体 WorkspaceCore の互換経路は従来どおり使える。
        val standalone = WorkspaceCore(members, verifier, allowAllPolicy)
        assertEquals(false, sealedGetter.invoke(standalone))
        standalone.append(1, humanPrincipal, workCreated("e1", "w1"))
        assertEquals(listOf(WorkId("w1")), standalone.viewFor(humanPrincipal).works.map { it.workId })
    }

    @Test fun a6_context_read_uses_the_explicit_member_policy() {
        val allowed = service()
        assertTrue(allowed.canReadContextFor(humanPrincipal, BodyRef("context-1")))

        val denyContextPolicy = object : AccessPolicy {
            override fun canReadWork(memberId: MemberId, workId: WorkId) = true
            override fun canReadDeliverable(memberId: MemberId, deliverableId: DeliverableId) = true
            override fun canReadRound(memberId: MemberId, roundId: RoundId) = true
            override fun canReadAcceptance(memberId: MemberId, record: AcceptanceRecord) = true
            override fun canReadContext(memberId: MemberId, contextRef: BodyRef) = false
        }
        val denied = WorkspaceApplicationService(members, verifier, denyContextPolicy)
        assertFalse(denied.canReadContextFor(humanPrincipal, BodyRef("context-1")))
    }

    @Test fun a6_service_projection_matches_append_and_replay_projection() {
        val events = listOf(
            workCreated("e1", "w1"),
            RoundOpened(EventId("e2"), roundId = RoundId("r1"), requiredReviewers = setOf(human, ai))
        )
        val service = service()
        val store = RecordingStore()
        events.forEachIndexed { index, event ->
            assertTrue(
                service.execute(index + 1L, humanPrincipal, event, store)
                    is WorkspaceCommandResult.Published
            )
        }
        val appended = WorkspaceCore(members, verifier, allowAllPolicy)
        events.forEachIndexed { index, event -> appended.append(index + 1L, humanPrincipal, event) }
        val replayed = (WorkspaceCore.replay(members, verifier, allowAllPolicy, store.committed)
            as ReplayResult.Healthy).core
        assertEquals(appended.viewFor(humanPrincipal), service.viewFor(humanPrincipal))
        assertEquals(replayed.viewFor(humanPrincipal), service.viewFor(humanPrincipal))
        assertEquals(replayed.viewFor(aiPrincipal), service.viewFor(aiPrincipal))
    }

    @Test fun a6_domain_violation_during_prepare_leaves_active_unchanged() {
        val service = service()
        val store = RecordingStore()
        assertFailsWith<DomainViolation> {
            service.execute(1, humanPrincipal, WorkCompleted(EventId("e1"), workId = WorkId("missing")), store)
        }
        assertEquals(0, store.commitCount)
        assertEquals(0L, service.activeGeneration)
        assertTrue(service.viewFor(humanPrincipal).works.isEmpty())
    }

    @Test fun a6_candidate_from_another_service_is_rejected_before_store_commit() {
        // 同じ世代 0 でも、Service A 由来 candidate を Service B では公開できない。
        val serviceA = service()
        val serviceB = service()
        val candidate = serviceA.prepare(1, humanPrincipal, workCreated("e1", "w1"))
        val store = RecordingStore()
        val result = serviceB.execute(candidate, store)
        assertEquals(WorkspaceCommandResult.ForeignCandidate, result)
        assertEquals(0, store.commitCount)
        assertEquals(0L, serviceB.activeGeneration)
        assertTrue(serviceB.viewFor(humanPrincipal).works.isEmpty())
        // 生成元 Service 自身では従来どおり公開できる（negative control）。
        assertEquals(WorkspaceCommandResult.Published(1L), serviceA.execute(candidate, store))
        assertEquals(1, store.commitCount)
    }

    @Test fun a6_already_applied_candidate_from_another_service_is_rejected_before_store_commit() {
        // Service A で公開済みの Event を冪等 prepare した candidate も、Service B では公開できない。
        val serviceA = service()
        val serviceB = service()
        val event = workCreated("e1", "w1")
        val storeA = RecordingStore()
        assertEquals(
            WorkspaceCommandResult.Published(1L),
            serviceA.execute(1, humanPrincipal, event, storeA)
        )

        val alreadyAppliedCandidate = serviceA.prepare(1, humanPrincipal, event)
        assertTrue(alreadyAppliedCandidate.alreadyApplied)

        val storeB = RecordingStore()
        val result = serviceB.execute(alreadyAppliedCandidate, storeB)
        assertEquals(WorkspaceCommandResult.ForeignCandidate, result)
        assertEquals(0, storeB.commitCount)
        assertEquals(0L, serviceB.activeGeneration)
        assertTrue(serviceB.viewFor(humanPrincipal).works.isEmpty())

        // 拒否された candidate は生成元 Service では冪等結果として扱われる。
        assertEquals(WorkspaceCommandResult.AlreadyApplied(1L), serviceA.execute(alreadyAppliedCandidate, storeA))
        assertEquals(1, storeA.commitCount)
        assertEquals(1L, serviceA.activeGeneration)
    }

    @Test fun a6_standalone_core_candidate_is_rejected_before_store_commit() {
        // standalone WorkspaceCore.prepareAppend 由来 candidate は owner token を持たず、
        // Service 経由では公開できない。
        val standalone = WorkspaceCore(members, verifier, allowAllPolicy)
        val candidate = standalone.prepareAppend(0, 1, humanPrincipal, workCreated("e1", "w1"))
        val service = service()
        val store = RecordingStore()
        val result = service.execute(candidate, store)
        assertEquals(WorkspaceCommandResult.ForeignCandidate, result)
        assertEquals(0, store.commitCount)
        assertEquals(0L, service.activeGeneration)
        assertTrue(service.viewFor(humanPrincipal).works.isEmpty())
    }

    @Test fun a6_commit_exception_after_recording_is_unknown_and_blocks_same_and_other_commands() {
        val service = service()
        var commitCount = 0
        val recorded = mutableListOf<RecordedEvent>()
        val throwingStore = WorkspaceCommandStore { record ->
            commitCount++
            // Store 内部に記録した後で throw する。commit 済みの可能性を排除できない。
            recorded += record
            throw RuntimeException("secret store detail")
        }
        val result = service.execute(1, humanPrincipal, workCreated("e1", "w1"), throwingStore)
        assertEquals(
            WorkspaceCommandResult.CommitUnknown("store commit threw an exception"),
            result
        )
        assertFalse((result as WorkspaceCommandResult.CommitUnknown).reason.contains("secret"))
        assertEquals(1, recorded.size)
        assertEquals(0L, service.activeGeneration)
        assertTrue(service.viewFor(humanPrincipal).works.isEmpty())
        assertTrue(service.requiresReconciliation)

        val retryStore = RecordingStore()
        val sameRetry = service.execute(1, humanPrincipal, workCreated("e1", "w1"), retryStore)
        assertTrue(sameRetry is WorkspaceCommandResult.RequiresReconciliation)
        val other = service.execute(1, humanPrincipal, workCreated("e2", "w2"), retryStore)
        assertTrue(other is WorkspaceCommandResult.RequiresReconciliation)
        assertEquals(0, retryStore.commitCount)
        assertEquals(1, commitCount)
        assertEquals(0L, service.activeGeneration)
    }

    @Test fun a6_commit_error_before_recording_also_requires_reconciliation() {
        val service = service()
        val error = AssertionError("fatal store error")
        val errorStore = WorkspaceCommandStore { throw error }
        val thrown = assertFailsWith<AssertionError> {
            service.execute(1, humanPrincipal, workCreated("e1", "w1"), errorStore)
        }
        // Error は変換・握りつぶしせず同一インスタンスで伝播する。
        assertSame(error, thrown)
        assertEquals(0L, service.activeGeneration)
        assertTrue(service.viewFor(humanPrincipal).works.isEmpty())
        // Service からは記録前／記録後を区別できないため、記録前 Error でも
        // commit 前保留が残り、後続 Command は照合待ちとして拒否される。
        assertTrue(service.requiresReconciliation)
        val retryStore = RecordingStore()
        assertTrue(
            service.execute(1, humanPrincipal, workCreated("e1", "w1"), retryStore)
                is WorkspaceCommandResult.RequiresReconciliation
        )
        assertEquals(0, retryStore.commitCount)
        // positive control: 別 Service では同じ Command が通常どおり公開できる。
        val ok = RecordingStore()
        assertEquals(
            WorkspaceCommandResult.Published(1L),
            service().execute(1, humanPrincipal, workCreated("e1", "w1"), ok)
        )
    }

    @Test fun a6_commit_error_after_recording_propagates_and_requires_reconciliation() {
        val service = service()
        var commitCount = 0
        val recorded = mutableListOf<RecordedEvent>()
        val error = AssertionError("fatal store error after recording")
        val errorStore = WorkspaceCommandStore { record ->
            commitCount++
            // Store 内部に記録した後で Error を throw する。Active は旧世代のまま
            // だが、後続を受け付けると Store 記録と Active が食い違う。
            recorded += record
            throw error
        }
        val thrown = assertFailsWith<AssertionError> {
            service.execute(1, humanPrincipal, workCreated("e1", "w1"), errorStore)
        }
        assertSame(error, thrown)
        assertEquals(1, recorded.size)
        assertEquals(0L, service.activeGeneration)
        assertTrue(service.viewFor(humanPrincipal).works.isEmpty())
        assertTrue(service.requiresReconciliation)

        val retryStore = RecordingStore()
        val sameRetry = service.execute(1, humanPrincipal, workCreated("e1", "w1"), retryStore)
        assertTrue(sameRetry is WorkspaceCommandResult.RequiresReconciliation)
        val other = service.execute(1, humanPrincipal, workCreated("e2", "w2"), retryStore)
        assertTrue(other is WorkspaceCommandResult.RequiresReconciliation)
        // 後続 commit は発生せず、記録も増えない。
        assertEquals(0, retryStore.commitCount)
        assertEquals(1, commitCount)
        assertEquals(1, recorded.size)
        assertEquals(0L, service.activeGeneration)
    }

    @Test fun a6_exception_outside_commit_is_not_converted_to_unknown() {
        val service = service()
        val store = RecordingStore()
        // candidate 構築時の DomainViolation は commit 外の例外であり、Unknown 化しない。
        assertFailsWith<DomainViolation> {
            service.execute(1, humanPrincipal, WorkCompleted(EventId("e1"), workId = WorkId("missing")), store)
        }
        assertEquals(0, store.commitCount)
        assertFalse(service.requiresReconciliation)
        assertEquals(
            WorkspaceCommandResult.Published(1L),
            service.execute(1, humanPrincipal, workCreated("e1", "w1"), store)
        )
    }

    /**
     * 再入ケース共通検証。外側・内側とも同一Service・同一RecordingStoreを使い、
     * 内側は単独なら成功する有効Commandであることを positive control で示す。
     */
    private fun assertReentrantRejected(outerCandidate: Boolean, innerCandidate: Boolean) {
        val service = service()
        val innerPrepared = if (innerCandidate) {
            service.prepare(1, humanPrincipal, workCreated("e2", "w2"))
        } else null
        val outerPrepared = if (outerCandidate) {
            service.prepare(1, humanPrincipal, workCreated("e1", "w1"))
        } else null
        var innerResult: WorkspaceCommandResult? = null
        var reentered = false
        lateinit var store: RecordingStore
        store = RecordingStore { record ->
            if (!reentered) {
                reentered = true
                // commit中のコールバックから同一Serviceへ再入する。
                innerResult = if (innerPrepared != null) {
                    service.execute(innerPrepared, store)
                } else {
                    service.execute(1, humanPrincipal, workCreated("e2", "w2"), store)
                }
            }
            WorkspaceStoreCommitResult.Committed(record)
        }
        val outerResult = if (outerPrepared != null) {
            service.execute(outerPrepared, store)
        } else {
            service.execute(1, humanPrincipal, workCreated("e1", "w1"), store)
        }
        assertEquals(WorkspaceCommandResult.ReentrantExecutionRejected, innerResult)
        assertEquals(WorkspaceCommandResult.Published(1L), outerResult)
        // 内側拒否で同一Storeのcommit回数は外側の1回から増えていない。
        assertEquals(1, store.commitCount)
        assertEquals(1, store.committed.size)
        assertEquals(1L, service.activeGeneration)
        assertEquals(listOf(WorkId("w1")), service.viewFor(humanPrincipal).works.map { it.workId })
        assertFalse(service.requiresReconciliation)
        if (innerPrepared != null) {
            // candidate経路は外側公開で基点世代が進むため、そのままでは古いcandidateになる。
            assertTrue(service.execute(innerPrepared, store) is WorkspaceCommandResult.StaleCandidate)
            assertEquals(1, store.commitCount)
        }
        // positive control: ガード解除後、内側Commandは通常経路で公開できる。
        assertEquals(
            WorkspaceCommandResult.Published(2L),
            service.execute(2, humanPrincipal, workCreated("e2", "w2"), store)
        )
        assertEquals(
            listOf(WorkId("w1"), WorkId("w2")),
            service.viewFor(humanPrincipal).works.map { it.workId }
        )
    }

    @Test fun reentrant_sequence_outer_sequence_inner_is_rejected_before_store_commit() {
        assertReentrantRejected(outerCandidate = false, innerCandidate = false)
    }

    @Test fun reentrant_sequence_outer_candidate_inner_is_rejected_before_store_commit() {
        assertReentrantRejected(outerCandidate = false, innerCandidate = true)
    }

    @Test fun reentrant_candidate_outer_sequence_inner_is_rejected_before_store_commit() {
        assertReentrantRejected(outerCandidate = true, innerCandidate = false)
    }

    @Test fun reentrant_candidate_outer_candidate_inner_is_rejected_before_store_commit() {
        assertReentrantRejected(outerCandidate = true, innerCandidate = true)
    }

    @Test fun stale_candidate_reprepared_from_generation_one_publishes_as_positive_control() {
        val service = service()
        // 内側candidateはgeneration 0基点で事前に用意し、同一Service・同一Storeで再入させる。
        val staleCandidate = service.prepare(1, humanPrincipal, workCreated("e2", "w2"))
        var innerResult: WorkspaceCommandResult? = null
        var reentered = false
        lateinit var store: RecordingStore
        store = RecordingStore { record ->
            if (!reentered) {
                reentered = true
                innerResult = service.execute(staleCandidate, store)
            }
            WorkspaceStoreCommitResult.Committed(record)
        }
        // outer publishでActiveはgeneration 1へ進む。
        assertEquals(
            WorkspaceCommandResult.Published(1L),
            service.execute(1, humanPrincipal, workCreated("e1", "w1"), store)
        )
        assertEquals(WorkspaceCommandResult.ReentrantExecutionRejected, innerResult)
        assertEquals(1L, service.activeGeneration)
        // 古いcandidateはStore commit前にStaleCandidateとして拒否される。
        assertEquals(
            WorkspaceCommandResult.StaleCandidate(0L, 1L),
            service.execute(staleCandidate, store)
        )
        assertEquals(1, store.commitCount)
        // generation 1から再prepareしたcandidateは通常どおり公開できる（positive control）。
        val reprepared = service.prepare(2, humanPrincipal, workCreated("e2", "w2"))
        assertEquals(WorkspaceCommandResult.Published(2L), service.execute(reprepared, store))
        assertEquals(2L, service.activeGeneration)
        // Store commitはouterと再prepare分の合計2回だけである。
        assertEquals(2, store.commitCount)
        assertEquals(2, store.committed.size)
        assertFalse(service.requiresReconciliation)
        assertEquals(
            listOf(WorkId("w1"), WorkId("w2")),
            service.viewFor(humanPrincipal).works.map { it.workId }
        )
        // Active projectionと、Store記録からReplayしたprojectionが一致する。
        val replayed = (WorkspaceCore.replay(members, verifier, allowAllPolicy, store.committed)
            as ReplayResult.Healthy).core
        assertEquals(replayed.viewFor(humanPrincipal), service.viewFor(humanPrincipal))
        assertEquals(replayed.viewFor(aiPrincipal), service.viewFor(aiPrincipal))
    }

    @Test fun reentrant_attempt_then_commit_exception_releases_guard_into_reconciliation() {
        val service = service()
        var innerResult: WorkspaceCommandResult? = null
        var reentered = false
        lateinit var store: RecordingStore
        store = RecordingStore {
            if (!reentered) {
                reentered = true
                innerResult = service.execute(1, humanPrincipal, workCreated("e2", "w2"), store)
            }
            throw RuntimeException("store detail")
        }
        val result = service.execute(1, humanPrincipal, workCreated("e1", "w1"), store)
        assertEquals(WorkspaceCommandResult.ReentrantExecutionRejected, innerResult)
        assertEquals(
            WorkspaceCommandResult.CommitUnknown("store commit threw an exception"),
            result
        )
        assertEquals(1, store.commitCount)
        assertTrue(service.requiresReconciliation)
        // ガードが残っていれば再入拒否になるはずであり、照合待ちが返ることが解除の証拠になる。
        val next = service.execute(1, humanPrincipal, workCreated("e1", "w1"), store)
        assertTrue(next is WorkspaceCommandResult.RequiresReconciliation)
        assertEquals(1, store.commitCount)
    }

    @Test fun reentrant_attempt_then_commit_unknown_releases_guard_into_reconciliation() {
        val service = service()
        var innerResult: WorkspaceCommandResult? = null
        var reentered = false
        lateinit var store: RecordingStore
        store = RecordingStore {
            if (!reentered) {
                reentered = true
                innerResult = service.execute(1, humanPrincipal, workCreated("e2", "w2"), store)
            }
            WorkspaceStoreCommitResult.Unknown("timeout")
        }
        val result = service.execute(1, humanPrincipal, workCreated("e1", "w1"), store)
        assertEquals(WorkspaceCommandResult.ReentrantExecutionRejected, innerResult)
        assertTrue(result is WorkspaceCommandResult.CommitUnknown)
        val next = service.execute(1, humanPrincipal, workCreated("e1", "w1"), store)
        assertTrue(next is WorkspaceCommandResult.RequiresReconciliation)
        assertEquals(1, store.commitCount)
    }

    @Test fun reentrant_attempt_then_commit_failed_releases_guard_for_retry() {
        val service = service()
        var innerResult: WorkspaceCommandResult? = null
        var attempts = 0
        lateinit var store: RecordingStore
        store = RecordingStore { record ->
            attempts++
            if (attempts == 1) {
                innerResult = service.execute(1, humanPrincipal, workCreated("e2", "w2"), store)
                WorkspaceStoreCommitResult.Failed("disk full")
            } else {
                WorkspaceStoreCommitResult.Committed(record)
            }
        }
        val result = service.execute(1, humanPrincipal, workCreated("e1", "w1"), store)
        assertEquals(WorkspaceCommandResult.ReentrantExecutionRejected, innerResult)
        assertTrue(result is WorkspaceCommandResult.CommitFailed)
        assertEquals(0L, service.activeGeneration)
        assertEquals(
            WorkspaceCommandResult.Published(1L),
            service.execute(1, humanPrincipal, workCreated("e1", "w1"), store)
        )
    }

    @Test fun domain_violation_releases_guard_for_next_command() {
        val service = service()
        val store = RecordingStore()
        assertFailsWith<DomainViolation> {
            service.execute(1, humanPrincipal, WorkCompleted(EventId("e1"), workId = WorkId("missing")), store)
        }
        assertEquals(0, store.commitCount)
        assertFalse(service.requiresReconciliation)
        assertEquals(
            WorkspaceCommandResult.Published(1L),
            service.execute(1, humanPrincipal, workCreated("e1", "w1"), store)
        )
    }

    @Test fun concurrent_command_from_another_thread_is_serialized_not_rejected() {
        val service = service()
        val commitStarted = CountDownLatch(1)
        val releaseCommit = CountDownLatch(1)
        var firstCommit = true
        val store = RecordingStore { record ->
            if (firstCommit) {
                firstCommit = false
                commitStarted.countDown()
                // 外側commit中に別スレッドCommandがロック待ちになる状態を作る。
                assertTrue(releaseCommit.await(10, TimeUnit.SECONDS))
            }
            WorkspaceStoreCommitResult.Committed(record)
        }
        val outerResult = AtomicReference<WorkspaceCommandResult?>()
        val outerError = AtomicReference<Throwable?>()
        val outerThread = Thread {
            try {
                outerResult.set(service.execute(1, humanPrincipal, workCreated("e1", "w1"), store))
            } catch (t: Throwable) {
                outerError.set(t)
            }
        }
        outerThread.start()
        assertTrue(commitStarted.await(10, TimeUnit.SECONDS))
        val otherResult = AtomicReference<WorkspaceCommandResult?>()
        val otherError = AtomicReference<Throwable?>()
        val otherThread = Thread {
            try {
                otherResult.set(service.execute(2, humanPrincipal, workCreated("e2", "w2"), store))
            } catch (t: Throwable) {
                otherError.set(t)
            }
        }
        otherThread.start()
        // sleepによる否定確認ではなく、BLOCKED状態を期限付きで正に確認する。
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (otherThread.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
            Thread.yield()
        }
        assertEquals(Thread.State.BLOCKED, otherThread.state)
        releaseCommit.countDown()
        outerThread.join(10_000)
        otherThread.join(10_000)
        assertFalse(outerThread.isAlive)
        assertFalse(otherThread.isAlive)
        assertNull(outerError.get())
        assertNull(otherError.get())
        assertEquals(WorkspaceCommandResult.Published(1L), outerResult.get())
        assertEquals(WorkspaceCommandResult.Published(2L), otherResult.get())
        assertEquals(2L, service.activeGeneration)
        assertEquals(
            listOf(WorkId("w1"), WorkId("w2")),
            service.viewFor(humanPrincipal).works.map { it.workId }
        )
    }

    @Test fun execute_on_another_service_during_commit_is_not_rejected() {
        val service = service()
        val otherService = service()
        var otherResult: WorkspaceCommandResult? = null
        var reentered = false
        lateinit var store: RecordingStore
        store = RecordingStore { record ->
            if (!reentered) {
                reentered = true
                // ガードはインスタンス単位であり、別Serviceの通常実行は止めない。
                otherResult = otherService.execute(1, humanPrincipal, workCreated("e2", "w2"), store)
            }
            WorkspaceStoreCommitResult.Committed(record)
        }
        val result = service.execute(1, humanPrincipal, workCreated("e1", "w1"), store)
        assertEquals(WorkspaceCommandResult.Published(1L), otherResult)
        assertEquals(WorkspaceCommandResult.Published(1L), result)
        assertEquals(2, store.commitCount)
        assertEquals(listOf(WorkId("w1")), service.viewFor(humanPrincipal).works.map { it.workId })
        assertEquals(listOf(WorkId("w2")), otherService.viewFor(humanPrincipal).works.map { it.workId })
    }
}
