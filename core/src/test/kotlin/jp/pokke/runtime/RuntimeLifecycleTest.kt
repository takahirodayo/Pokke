package jp.pokke.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

class RuntimeLifecycleTest {
    private val model = ModelRef("tiny-model", "v1", "a".repeat(64))
    private val openId = OperationId("open-1")

    private fun ready(lifecycle: RuntimeLifecycle = RuntimeLifecycle()): RuntimeLifecycle {
        assertTrue(lifecycle.beginOpen(openId, model))
        assertTrue(lifecycle.openSucceeded(openId))
        assertEquals(RuntimePhase.READY, lifecycle.snapshot().phase)
        return lifecycle
    }

    @Test fun start_is_rejected_until_open_is_confirmed() {
        val lifecycle = RuntimeLifecycle()
        assertFalse(lifecycle.beginGeneration(GenerationId("g1")))
        assertTrue(lifecycle.beginOpen(openId, model))
        assertEquals(RuntimePhase.INITIALIZING, lifecycle.snapshot().phase)
        assertFalse(lifecycle.beginOpen(OperationId("open-2"), model))
        assertFalse(lifecycle.openSucceeded(OperationId("stale-open")))
        assertTrue(lifecycle.openSucceeded(openId))
        assertTrue(lifecycle.beginGeneration(GenerationId("g1")))
    }

    @Test fun only_one_generation_can_be_active_and_ids_are_not_reused() {
        val lifecycle = ready()
        val generation = GenerationId("g1")
        assertTrue(lifecycle.beginGeneration(generation))
        assertFalse(lifecycle.beginGeneration(GenerationId("g2")))
        assertFalse(lifecycle.beginGeneration(generation))
        assertTrue(lifecycle.generationCompleted(generation))
        assertFalse(lifecycle.beginGeneration(generation))
        assertTrue(lifecycle.beginGeneration(GenerationId("g2")))
    }

    @Test fun cancel_request_is_not_cancellation_confirmation() {
        val lifecycle = ready()
        val generation = GenerationId("g1")
        assertTrue(lifecycle.beginGeneration(generation))
        assertEquals(CancelRequestResult.Accepted, lifecycle.requestCancel(generation))
        assertEquals(RuntimePhase.CANCELLING, lifecycle.snapshot().phase)
        assertEquals(generation, lifecycle.snapshot().activeGenerationId)
        assertEquals(CancelRequestResult.AlreadyRequested, lifecycle.requestCancel(generation))
        assertFalse(lifecycle.beginGeneration(GenerationId("g2")))
    }

    @Test fun normal_completion_can_win_cancel_race() {
        val lifecycle = ready()
        val generation = GenerationId("g1")
        assertTrue(lifecycle.beginGeneration(generation))
        assertEquals(CancelRequestResult.Accepted, lifecycle.requestCancel(generation))
        assertTrue(lifecycle.generationCompleted(generation))
        assertEquals(RuntimePhase.READY, lifecycle.snapshot().phase)
        assertEquals(null, lifecycle.snapshot().invalidatedConversationGenerationId)
    }

    @Test fun cancelled_conversation_must_be_recreated_before_next_generation() {
        val lifecycle = ready()
        val generation = GenerationId("g1")
        assertTrue(lifecycle.beginGeneration(generation))
        assertEquals(CancelRequestResult.Accepted, lifecycle.requestCancel(generation))
        assertTrue(lifecycle.generationCancelled(generation))
        assertEquals(RuntimePhase.RESET_REQUIRED, lifecycle.snapshot().phase)
        assertEquals(generation, lifecycle.snapshot().invalidatedConversationGenerationId)
        assertFalse(lifecycle.beginGeneration(GenerationId("g2")))
        assertFalse(lifecycle.conversationRecreated(GenerationId("stale")))
        assertTrue(lifecycle.conversationRecreated(generation))
        assertEquals(RuntimePhase.READY, lifecycle.snapshot().phase)
        assertTrue(lifecycle.beginGeneration(GenerationId("g2")))
    }

    @Test fun conversation_reset_failure_faults_and_requires_close_before_reopen() {
        val lifecycle = ready()
        val generation = GenerationId("reset-failure-g1")
        assertTrue(lifecycle.beginGeneration(generation))
        assertEquals(CancelRequestResult.Accepted, lifecycle.requestCancel(generation))
        assertTrue(lifecycle.generationCancelled(generation))

        assertTrue(lifecycle.conversationResetFailed(generation))
        assertEquals(RuntimePhase.FAULTED, lifecycle.snapshot().phase)
        assertEquals(
            RuntimeErrorCode.CONVERSATION_RESET_FAILED,
            lifecycle.snapshot().failure?.code,
        )
        assertFalse(lifecycle.conversationRecreated(generation))
        assertFalse(lifecycle.beginGeneration(GenerationId("reset-failure-g2")))
        assertFalse(lifecycle.beginOpen(OperationId("open-2"), model))

        val closeId = OperationId("close-after-reset-failure")
        assertTrue(lifecycle.beginClose(closeId))
        assertTrue(lifecycle.closeSucceeded(closeId))
        assertTrue(lifecycle.beginOpen(OperationId("open-2"), model))
    }

    @Test fun missing_terminal_event_faults_and_blocks_new_work() {
        val lifecycle = ready()
        val generation = GenerationId("g1")
        assertTrue(lifecycle.beginGeneration(generation))
        assertTrue(lifecycle.terminalUnknown(generation))
        assertEquals(RuntimePhase.FAULTED, lifecycle.snapshot().phase)
        assertEquals(RuntimeErrorCode.TERMINAL_EVENT_MISSING, lifecycle.snapshot().failure?.code)
        assertFalse(lifecycle.beginGeneration(GenerationId("g2")))
        assertFalse(lifecycle.beginOpen(OperationId("open-2"), model))
    }

    @Test fun generation_failure_faults_and_stale_callbacks_do_not_mutate_state() {
        val lifecycle = ready()
        val generation = GenerationId("g1")
        assertTrue(lifecycle.beginGeneration(generation))
        assertTrue(lifecycle.generationFailed(generation, RuntimeFailure(RuntimeErrorCode.GENERATION_FAILED)))
        assertFalse(lifecycle.generationCompleted(generation))
        assertEquals(RuntimePhase.FAULTED, lifecycle.snapshot().phase)
    }

    @Test fun close_requires_matching_operation_and_success_returns_to_closed() {
        val lifecycle = ready()
        val closeId = OperationId("close-1")
        assertTrue(lifecycle.beginClose(closeId))
        assertFalse(lifecycle.closeSucceeded(OperationId("stale-close")))
        assertEquals(RuntimePhase.CLOSING, lifecycle.snapshot().phase)
        assertTrue(lifecycle.closeSucceeded(closeId))
        assertEquals(RuntimePhase.CLOSED, lifecycle.snapshot().phase)
        assertEquals(null, lifecycle.snapshot().model)
    }

    @Test fun close_failure_blocks_reopen() {
        val lifecycle = ready()
        val closeId = OperationId("close-1")
        assertTrue(lifecycle.beginClose(closeId))
        assertTrue(lifecycle.closeFailed(closeId, RuntimeFailure(RuntimeErrorCode.CLOSE_FAILED)))
        assertEquals(RuntimePhase.FAULTED, lifecycle.snapshot().phase)
        assertFalse(lifecycle.beginOpen(OperationId("open-2"), model))
    }

    @Test fun generation_event_gate_serializes_and_rejects_events_after_terminal() {
        val seen = mutableListOf<GenerationEvent>()
        val generation = GenerationId("g1")
        val gate = GenerationEventGate(generation) { seen += it }
        assertTrue(gate.emit(GenerationEvent.Started(generation)))
        assertTrue(gate.emit(GenerationEvent.TokenDelta(generation, "hello")))
        assertTrue(gate.emit(GenerationEvent.Completed(generation, "STOP")))
        assertFalse(gate.emit(GenerationEvent.TokenDelta(generation, "late")))
        assertFalse(gate.emit(GenerationEvent.Cancelled(generation)))
        assertTrue(gate.hasTerminalEvent())
        assertEquals(3, seen.size)
        assertIs<GenerationEvent.Completed>(seen.last())
    }



    @Test fun generation_event_gate_poisons_on_event_before_started() {
        val seen = mutableListOf<GenerationEvent>()
        val generation = GenerationId("protocol-before-start-g1")
        val gate = GenerationEventGate(generation) { seen += it }

        assertFalse(gate.emit(GenerationEvent.TokenDelta(generation, "early")))
        assertFalse(gate.emit(GenerationEvent.Started(generation)))
        assertFalse(gate.emit(GenerationEvent.Completed(generation, "STOP")))
        assertTrue(seen.isEmpty())
        assertFalse(gate.hasTerminalEvent())
    }

    @Test fun generation_event_gate_poisons_on_duplicate_started() {
        val seen = mutableListOf<GenerationEvent>()
        val generation = GenerationId("protocol-duplicate-start-g1")
        val gate = GenerationEventGate(generation) { seen += it }

        assertTrue(gate.emit(GenerationEvent.Started(generation)))
        assertFalse(gate.emit(GenerationEvent.Started(generation)))
        assertFalse(gate.emit(GenerationEvent.TokenDelta(generation, "must-not-deliver")))
        assertFalse(gate.emit(GenerationEvent.Completed(generation, "STOP")))
        assertEquals(1, seen.size)
        assertFalse(gate.hasTerminalEvent())
    }

    @Test fun reentrant_observer_delivery_poisons_event_gate() {
        val generation = GenerationId("reentrant-g1")
        lateinit var gate: GenerationEventGate
        gate = GenerationEventGate(generation) { event ->
            if (event is GenerationEvent.Started) {
                gate.emit(GenerationEvent.TokenDelta(generation, "nested"))
            }
        }

        assertIs<IllegalStateException>(
            runCatching { gate.emit(GenerationEvent.Started(generation)) }.exceptionOrNull()
        )
        assertFalse(gate.emit(GenerationEvent.TokenDelta(generation, "later")))
        assertFalse(gate.emit(GenerationEvent.Completed(generation, "STOP")))
    }

    @Test fun generation_id_mismatch_poisons_event_gate() {
        val generation = GenerationId("expected-g1")
        val gate = GenerationEventGate(generation) { }
        assertIs<IllegalArgumentException>(
            runCatching {
                gate.emit(GenerationEvent.Started(GenerationId("stale-g1")))
            }.exceptionOrNull()
        )
        assertFalse(gate.emit(GenerationEvent.Started(generation)))
        assertFalse(gate.emit(GenerationEvent.TokenDelta(generation, "must-not-deliver")))
    }

    @Test fun observer_failure_poisons_event_gate_without_retrying_delivery() {
        val generation = GenerationId("observer-failure-g1")
        val gate = GenerationEventGate(generation) {
            throw IllegalStateException("observer failed")
        }

        assertIs<IllegalStateException>(
            runCatching { gate.emit(GenerationEvent.Started(generation)) }.exceptionOrNull()
        )
        assertFalse(gate.emit(GenerationEvent.Started(generation)))
        assertFalse(gate.emit(GenerationEvent.TokenDelta(generation, "must-not-deliver")))
        assertFalse(gate.emit(GenerationEvent.Completed(generation, "STOP")))
        assertFalse(gate.hasTerminalEvent())
    }

    @Test fun terminal_observer_failure_does_not_allow_terminal_redelivery() {
        val generation = GenerationId("terminal-observer-failure-g1")
        val gate = GenerationEventGate(generation) { event ->
            if (event is GenerationEvent.Completed) {
                throw IllegalStateException("terminal observer failed")
            }
        }

        assertTrue(gate.emit(GenerationEvent.Started(generation)))
        assertIs<IllegalStateException>(
            runCatching {
                gate.emit(GenerationEvent.Completed(generation, "STOP"))
            }.exceptionOrNull()
        )
        assertTrue(gate.hasTerminalEvent())
        assertFalse(gate.emit(GenerationEvent.Completed(generation, "STOP")))
    }

    @Test fun operation_ids_cannot_be_reused_across_open_and_close() {
        val lifecycle = ready()
        assertFalse(lifecycle.beginClose(openId))
        val closeId = OperationId("close-1")
        assertTrue(lifecycle.beginClose(closeId))
        assertTrue(lifecycle.closeSucceeded(closeId))
        assertFalse(lifecycle.beginOpen(openId, model))
        assertTrue(lifecycle.beginOpen(OperationId("open-2"), model))
    }

    @Test fun concurrent_generation_starts_allow_exactly_one_winner() {
        val lifecycle = ready()
        val workers = 12
        val gate = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(workers)
        try {
            val attempts = (1..workers).map { index ->
                pool.submit<Boolean> {
                    gate.await()
                    lifecycle.beginGeneration(GenerationId("parallel-$index"))
                }
            }
            gate.countDown()
            assertEquals(1, attempts.count { it.get() })
            assertEquals(RuntimePhase.GENERATING, lifecycle.snapshot().phase)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun runtime_options_reject_automatic_tool_execution() {
        assertEquals(false, RuntimeOptions().automaticToolCalling)
        assertIs<IllegalArgumentException>(
            runCatching { RuntimeOptions(automaticToolCalling = true) }.exceptionOrNull()
        )
    }

    @Test fun fake_port_does_not_report_cancelled_until_terminal_observation() {
        val port = FakeRuntimePort()
        val events = mutableListOf<GenerationEvent>()
        val openObserver = object : RuntimeOpenObserver {
            override fun onOpened(operationId: OperationId, model: ModelRef) = Unit
            override fun onFailed(operationId: OperationId, failure: RuntimeFailure) {
                error("Unexpected open failure: $failure")
            }
        }
        val openId = port.open(model, RuntimeOptions(), openObserver)
        port.confirmOpen(openId)
        val generation = port.start(GenerationRequest("hello", 16)) { events += it }

        assertEquals(CancelRequestResult.Accepted, port.cancel(generation))
        assertEquals(1, events.size)
        assertIs<GenerationEvent.Started>(events.single())
        assertEquals(RuntimePhase.CANCELLING, port.snapshot().phase)

        port.confirmCancelled(generation)
        assertEquals(GenerationEvent.Cancelled(generation), events.last())
        assertEquals(RuntimePhase.RESET_REQUIRED, port.snapshot().phase)
        port.recreateConversation(generation)
        assertEquals(RuntimePhase.READY, port.snapshot().phase)
    }
}

private class FakeRuntimePort : RuntimePort {
    private val lifecycle = RuntimeLifecycle()
    private var sequence = 0
    private var openOperation: OperationId? = null
    private var closeOperation: OperationId? = null
    private var openObserver: RuntimeOpenObserver? = null
    private var closeObserver: RuntimeCloseObserver? = null
    private var eventGate: GenerationEventGate? = null
    private var model: ModelRef? = null

    override fun snapshot() = lifecycle.snapshot()

    override fun open(
        model: ModelRef,
        options: RuntimeOptions,
        observer: RuntimeOpenObserver,
    ): OperationId {
        val id = OperationId("fake-open-${++sequence}")
        check(lifecycle.beginOpen(id, model))
        this.model = model
        openOperation = id
        openObserver = observer
        return id
    }

    fun confirmOpen(id: OperationId) {
        check(lifecycle.openSucceeded(id))
        openObserver?.onOpened(id, requireNotNull(model))
        openObserver = null
        openOperation = null
    }

    override fun start(request: GenerationRequest, observer: GenerationObserver): GenerationId {
        val id = GenerationId("fake-generation-${++sequence}")
        check(lifecycle.beginGeneration(id))
        eventGate = GenerationEventGate(id, observer)
        check(requireNotNull(eventGate).emit(GenerationEvent.Started(id)))
        return id
    }

    override fun cancel(generationId: GenerationId) = lifecycle.requestCancel(generationId)

    fun confirmCancelled(id: GenerationId) {
        check(lifecycle.generationCancelled(id))
        check(requireNotNull(eventGate).emit(GenerationEvent.Cancelled(id)))
    }

    fun recreateConversation(id: GenerationId) {
        check(lifecycle.conversationRecreated(id))
        eventGate = null
    }

    override fun close(observer: RuntimeCloseObserver): OperationId {
        val id = OperationId("fake-close-${++sequence}")
        check(lifecycle.beginClose(id))
        closeOperation = id
        closeObserver = observer
        return id
    }

    fun confirmClose(id: OperationId) {
        check(lifecycle.closeSucceeded(id))
        closeObserver?.onClosed(id)
        closeObserver = null
        closeOperation = null
        model = null
    }
}
