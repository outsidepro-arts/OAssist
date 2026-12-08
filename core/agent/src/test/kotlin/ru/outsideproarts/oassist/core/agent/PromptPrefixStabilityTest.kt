package ru.outsideproarts.oassist.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.outsideproarts.oassist.core.model.ChatMessage
import ru.outsideproarts.oassist.core.model.ChatRole
import ru.outsideproarts.oassist.core.model.ContextData
import ru.outsideproarts.oassist.core.model.ContextSource
import ru.outsideproarts.oassist.core.model.ModelUserInput
import ru.outsideproarts.oassist.core.model.ToolCallRef
import ru.outsideproarts.oassist.core.model.turnMessageId

/**
 * Контракт prompt cache: wire-форма уже отправленной части запроса не должна
 * меняться между ходами и раундами. Провайдеры с автоматическим prefix caching
 * кэшируют непрерывный префикс запроса; переписывание старых сообщений или
 * первого wire-элемента (system) сбрасывает кэш и заставляет платить
 * cache-write за весь префикс заново.
 *
 * Ограничение wire-формы: мапперы Anthropic/Gemini/Responses склеивают все
 * SYSTEM-сообщения в ведущее system-поле (для Anthropic/Gemini — ограничение
 * протокола, для Responses — выбор маппера, см. их тесты) — там инструкции
 * навыков входят в system-блок, и «дописываемость» действует на уровне этого
 * блока и input, а не позиции в wire-списке.
 */
class PromptPrefixStabilityTest {

    /** Ход 1 и ход 2 — просьба → вызов тула → результат, ход 3 — новая просьба. */
    private fun transcript(): List<ChatMessage> = listOf(
        ChatMessage(ChatRole.USER, "первый вопрос", id = turnMessageId("t1", 0)),
        ChatMessage(
            ChatRole.ASSISTANT, "",
            toolCalls = listOf(ToolCallRef("call-1", "ping", "{}")),
            id = turnMessageId("t1", 1),
        ),
        ChatMessage(ChatRole.TOOL, "pong", toolCallId = "call-1", id = turnMessageId("t1", 2)),
        ChatMessage(ChatRole.USER, "второй вопрос", id = turnMessageId("t2", 0)),
        ChatMessage(
            ChatRole.ASSISTANT, "",
            toolCalls = listOf(ToolCallRef("call-2", "ping", "{}")),
            id = turnMessageId("t2", 1),
        ),
        ChatMessage(ChatRole.TOOL, "pong", toolCallId = "call-2", id = turnMessageId("t2", 2)),
        ChatMessage(ChatRole.USER, "третий вопрос", id = turnMessageId("t3", 0)),
    )

    /** Ход с навыком: просьба → skill_get → результат (навык загружен) → ещё два тула. */
    private fun skillTurn(): List<ChatMessage> = listOf(
        ChatMessage(ChatRole.USER, "сделай отчёт", id = turnMessageId("s1", 0)),
        ChatMessage(
            ChatRole.ASSISTANT, "",
            toolCalls = listOf(ToolCallRef("skill-call", "skill_get", "{}")),
            id = turnMessageId("s1", 1),
        ),
        ChatMessage(ChatRole.TOOL, "прочитано", toolCallId = "skill-call", id = turnMessageId("s1", 2)),
        ChatMessage(
            ChatRole.ASSISTANT, "",
            toolCalls = listOf(ToolCallRef("call-2", "ping", "{}")),
            id = turnMessageId("s1", 3),
        ),
        ChatMessage(ChatRole.TOOL, "pong", toolCallId = "call-2", id = turnMessageId("s1", 4)),
        ChatMessage(
            ChatRole.ASSISTANT, "",
            toolCalls = listOf(ToolCallRef("call-3", "ping", "{}")),
            id = turnMessageId("s1", 5),
        ),
        ChatMessage(ChatRole.TOOL, "pong", toolCallId = "call-3", id = turnMessageId("s1", 6)),
    )

    private fun wire(
        transcript: List<ChatMessage>,
        currentUserIndex: Int,
        liveToolStatuses: Map<Int, Boolean> = emptyMap(),
        skillInstructionsAfter: Map<Int, String> = emptyMap(),
    ): List<ChatMessage> = buildRuntimeMessages(
        transcript = transcript,
        currentUserIndex = currentUserIndex,
        ownerInstructions = "Инструкции режима",
        promptContext = listOf(ContextData(ContextSource.MEMORY, "любит чай")),
        currentInput = ModelUserInput(transcript[currentUserIndex].content),
        skillInstructionsAfter = skillInstructionsAfter,
        liveToolStatuses = liveToolStatuses,
    )

    @Test
    fun historyWireDoesNotChangeWhenTheCurrentTurnAdvances() {
        val transcript = transcript()
        // Ход 2 текущий, его tool-пара уже выполнена (статус известен из выполнения).
        val secondTurn = wire(transcript.take(6), currentUserIndex = 3, liveToolStatuses = mapOf(5 to true))
        val thirdTurn = wire(transcript, currentUserIndex = 6)

        // Первый wire-элемент (system) байт-стабилен между ходами.
        assertEquals(secondTurn.first(), thirdTurn.first())
        // История завершившегося хода 1 в обоих запросах — история: байт-в-байт совпадает.
        assertEquals(secondTurn.subList(1, 4), thirdTurn.subList(1, 4))
    }

    /**
     * Характеристика известного ограничения (отложенный этап «чистоты
     * wire-формы»): конверт user-сообщения меняет форму «текущий запрос» →
     * «история» между ходами. Утверждение упадёт и станет ненужным, когда
     * ограничение устранят единым wire-конвертом.
     */
    @Test
    fun currentEnvelopeDiffersFromHistoryForm_knownGapOfTheDeferredStage() {
        val transcript = transcript()
        val secondTurn = wire(transcript.take(6), currentUserIndex = 3, liveToolStatuses = mapOf(5 to true))
        val thirdTurn = wire(transcript, currentUserIndex = 6)

        assertNotEquals(secondTurn[4], thirdTurn[4])
    }

    @Test
    fun roundsOfOneTurnOnlyAppendToTheWire() {
        val transcript = transcript()
        val round1 = wire(transcript.take(4), currentUserIndex = 3)
        val round2 = wire(transcript.take(6), currentUserIndex = 3, liveToolStatuses = mapOf(5 to true))

        assertEquals(round1, round2.take(round1.size))
    }

    @Test
    fun skillBodyStaysAtItsLoadPointAndLaterRoundsOnlyAppend() {
        val transcript = skillTurn()
        val skills = mapOf(2 to "Тело навыка")
        val afterLoad = wire(
            transcript.take(3), currentUserIndex = 0,
            liveToolStatuses = mapOf(2 to true), skillInstructionsAfter = skills,
        )
        val roundTwo = wire(
            transcript.take(5), currentUserIndex = 0,
            liveToolStatuses = mapOf(2 to true, 4 to true), skillInstructionsAfter = skills,
        )
        val roundThree = wire(
            transcript.take(7), currentUserIndex = 0,
            liveToolStatuses = mapOf(2 to true, 4 to true, 6 to true), skillInstructionsAfter = skills,
        )

        // Тело — инструкция (SYSTEM), сразу после результата skill_get, а не «плывёт» в конец.
        assertEquals(ChatRole.SYSTEM, afterLoad[4].role)
        assertEquals("Загруженные инструкции включённого навыка:\nТело навыка", afterLoad[4].content)
        // Последующие раунды хода только дописывают запрос: тело навыка не пере-кэшируется.
        assertEquals(afterLoad, roundTwo.take(afterLoad.size))
        assertEquals(afterLoad, roundThree.take(afterLoad.size))
    }

    @Test
    fun severalSkillBodiesKeepLoadOrder() {
        val skills = mapOf(2 to "Тело А", 4 to "Тело Б")

        val wire = wire(skillTurn(), currentUserIndex = 0, skillInstructionsAfter = skills)

        val bodies = wire.filter { it.content.startsWith("Загруженные инструкции") }
        assertEquals(
            listOf(
                "Загруженные инструкции включённого навыка:\nТело А",
                "Загруженные инструкции включённого навыка:\nТело Б",
            ),
            bodies.map { it.content },
        )
    }

    @Test
    fun skillBodyOnNonFirstResultOfMultiCallRoundStaysAfterItsOwnResult() {
        // Раунд с двумя вызовами: навык загружен на втором результате.
        val transcript = listOf(
            ChatMessage(ChatRole.USER, "сделай отчёт", id = turnMessageId("m1", 0)),
            ChatMessage(
                ChatRole.ASSISTANT, "",
                toolCalls = listOf(ToolCallRef("call-a", "ping", "{}"), ToolCallRef("skill-call", "skill_get", "{}")),
                id = turnMessageId("m1", 1),
            ),
            ChatMessage(ChatRole.TOOL, "pong", toolCallId = "call-a", id = turnMessageId("m1", 2)),
            ChatMessage(ChatRole.TOOL, "прочитано", toolCallId = "skill-call", id = turnMessageId("m1", 3)),
        )

        val wire = wire(
            transcript, currentUserIndex = 0,
            liveToolStatuses = mapOf(2 to true, 3 to true),
            skillInstructionsAfter = mapOf(3 to "Тело навыка"),
        )

        // Тело встаёт после своего (второго) результата, не сдвигая чужие байты.
        assertTrue(wire[4].content.contains("прочитано"))
        assertEquals(ChatRole.SYSTEM, wire[5].role)
        assertEquals("Загруженные инструкции включённого навыка:\nТело навыка", wire[5].content)
    }

    @Test
    fun skillBodyWithUnconsumedPositionFallsBackToTailWithoutLoss() {
        // Позиция вне транскрипта — как при сбое соответствия: тело не теряется.
        val wire = wire(
            skillTurn(), currentUserIndex = 0,
            skillInstructionsAfter = mapOf(99 to "Тело навыка"),
        )

        assertEquals("Загруженные инструкции включённого навыка:\nТело навыка", wire.last().content)
    }
}
