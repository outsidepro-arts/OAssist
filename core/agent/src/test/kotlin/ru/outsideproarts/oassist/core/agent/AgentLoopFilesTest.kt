package ru.outsideproarts.oassist.core.agent

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.outsideproarts.oassist.core.model.ChatMessage
import ru.outsideproarts.oassist.core.model.ChatRole
import ru.outsideproarts.oassist.core.model.FilePart
import ru.outsideproarts.oassist.core.model.MessagePin
import ru.outsideproarts.oassist.core.model.ModelInfo
import ru.outsideproarts.oassist.core.model.ModelProtocol
import ru.outsideproarts.oassist.core.provider.ChatChunk
import ru.outsideproarts.oassist.core.provider.ModelClient
import ru.outsideproarts.oassist.core.provider.openai.ToolSchemaDto

/**
 * Файлы-вложения в запросе агента: дубль вложения прошлого хода не уезжает
 * вместе с текущим, а вложения сверх бюджета запроса вырезаются с заметкой.
 */
class AgentLoopFilesTest {

    private class ScriptedClient(private val protocol: ModelProtocol? = null) : ModelClient {
        val seenMessages = mutableListOf<List<ChatMessage>>()
        override suspend fun fetchModels(): List<ModelInfo> = emptyList()
        override suspend fun resolvedProtocol(modelId: String): ModelProtocol? = protocol
        override fun chatCompletionStream(
            modelId: String,
            messages: List<ChatMessage>,
            tools: List<ToolSchemaDto>,
            reasoningEnabled: Boolean,
        ): Flow<ChatChunk> {
            seenMessages.add(messages)
            return flowOf(ChatChunk.Content("ok"), ChatChunk.Finish("stop"))
        }
    }

    private fun filePart(name: String, bytes: Long) =
        FilePart(name, "application/pdf", filePath = "/tmp/$name", sizeBytes = bytes)

    @Test
    fun previousTurnFileDoesNotDuplicateCurrentAttachment() = runTest {
        // Share кладёт вложение в каждый запрос: если бы история несла копию
        // прошлого хода, модель получала бы каждый файл дважды (десятки МБ).
        val client = ScriptedClient()
        val file = filePart("doc.pdf", 10)
        val history = listOf(
            ChatMessage(ChatRole.USER, "первый вопрос", files = listOf(file)),
            ChatMessage(ChatRole.ASSISTANT, "ответ"),
        )
        AgentLoop(client).stream("m", null, history, "второй вопрос", files = listOf(file)).toList()

        val sent = client.seenMessages.single()
        assertEquals(listOf(listOf(file)), sent.filter { it.files.isNotEmpty() }.map { it.files })
    }

    @Test
    fun previousTurnFileSurvivesWhenCurrentQuestionHasNone() = runTest {
        // Вложение прошлого хода — «последнее с файлами»: оно остаётся
        // контекстом для уточняющих вопросов без своих вложений.
        val client = ScriptedClient()
        val file = filePart("doc.pdf", 10)
        val history = listOf(
            ChatMessage(ChatRole.USER, "первый вопрос", files = listOf(file)),
            ChatMessage(ChatRole.ASSISTANT, "ответ"),
        )
        AgentLoop(client).stream("m", null, history, "уточнение").toList()

        assertEquals(listOf(file), client.seenMessages.single().first { it.files.isNotEmpty() }.files)
    }

    @Test
    fun filesBeyondRequestBudgetAreTrimmedWithNote() = runTest {
        val mb = 1024 * 1024L
        val client = ScriptedClient(ModelProtocol.OPENAI_COMPLETIONS)
        val pinned = ChatMessage(
            ChatRole.USER,
            "референс",
            files = listOf(filePart("pin.pdf", 40 * mb)),
            pin = MessagePin("схема"),
        )
        val current = filePart("new.pdf", 40 * mb)
        val history = listOf(pinned, ChatMessage(ChatRole.ASSISTANT, "ок"))

        AgentLoop(client).stream("m", null, history, "вопрос", files = listOf(current)).toList()

        val sent = client.seenMessages.single()
        // Текущий ход в бюджете (50 МБ у OpenAI), закреплённый референс — нет.
        assertEquals(listOf(current), sent.last { it.files.isNotEmpty() }.files)
        val trimmed = sent.first { it.content.contains("референс") }
        assertTrue(trimmed.files.isEmpty())
        assertTrue(trimmed.content.contains(FILE_REMOVED_NOTE.trim()))
    }

    @Test
    fun unknownProtocolKeepsFilesUntouched() = runTest {
        val mb = 1024 * 1024L
        val client = ScriptedClient(protocol = null)
        val history = listOf(
            ChatMessage(ChatRole.USER, "референс", files = listOf(filePart("huge.pdf", 200 * mb)), pin = MessagePin("схема")),
            ChatMessage(ChatRole.ASSISTANT, "ок"),
        )

        AgentLoop(client).stream("m", null, history, "вопрос", files = listOf(filePart("new.pdf", 200 * mb))).toList()

        // Протокол неизвестен — бюджет не утверждаем: уезжают и текущий файл,
        // и закреплённый референс.
        val sent = client.seenMessages.single()
        assertEquals(2, sent.count { it.files.isNotEmpty() })
    }

    /** Провайдер отклоняет запрос с файлами как слишком большой; без файлов отвечает. */
    private class SizeLimitedClient : ModelClient {
        val seenMessages = mutableListOf<List<ChatMessage>>()
        override suspend fun fetchModels(): List<ModelInfo> = emptyList()
        override fun chatCompletionStream(
            modelId: String,
            messages: List<ChatMessage>,
            tools: List<ToolSchemaDto>,
            reasoningEnabled: Boolean,
        ): Flow<ChatChunk> {
            seenMessages.add(messages)
            return if (messages.any { it.files.isNotEmpty() }) {
                flow { throw ru.outsideproarts.oassist.core.provider.ProviderError.Http(413, "Request too large") }
            } else {
                flowOf(ChatChunk.Content("без вложений"), ChatChunk.Finish("stop"))
            }
        }
    }

    @Test
    fun sizeRejectionRetriesOnceWithoutAttachmentsAndNotesIt() = runTest {
        val client = SizeLimitedClient()
        val chunks = AgentLoop(client)
            .stream("m", null, emptyList(), "вопрос", files = listOf(filePart("doc.pdf", 10)))
            .toList()

        // Ход завершается ответом второго запроса, а не ошибкой.
        assertEquals(listOf("без вложений", "stop"), chunks.map { (it as? ChatChunk.Content)?.delta ?: (it as? ChatChunk.Finish)?.reason })
        // Повтор — тот же запрос, но без файлов и с честной заметкой.
        assertEquals(2, client.seenMessages.size)
        val retry = client.seenMessages[1]
        assertTrue(retry.none { it.files.isNotEmpty() })
        assertTrue(retry.any { it.content.contains(FILE_REJECTED_NOTE.trim()) })
    }

    /** Провайдер не принимает формат content-части вложений; без файлов отвечает. */
    private class FormatLimitedClient : ModelClient {
        val seenMessages = mutableListOf<List<ChatMessage>>()
        override suspend fun fetchModels(): List<ModelInfo> = emptyList()
        override fun chatCompletionStream(
            modelId: String,
            messages: List<ChatMessage>,
            tools: List<ToolSchemaDto>,
            reasoningEnabled: Boolean,
        ): Flow<ChatChunk> {
            seenMessages.add(messages)
            return if (messages.any { it.files.isNotEmpty() }) {
                flow { throw ru.outsideproarts.oassist.core.provider.ProviderError.Http(400, "unsupported content type: video_url") }
            } else {
                flowOf(ChatChunk.Content("без вложений"), ChatChunk.Finish("stop"))
            }
        }
    }

    @Test
    fun formatRejectionRetriesOnceWithoutAttachmentsWithItsOwnNote() = runTest {
        val client = FormatLimitedClient()
        val chunks = AgentLoop(client)
            .stream("m", null, emptyList(), "вопрос", files = listOf(filePart("clip.mp4", 10)))
            .toList()

        // Ход завершается ответом второго запроса, а не ошибкой.
        assertEquals(listOf("без вложений", "stop"), chunks.map { (it as? ChatChunk.Content)?.delta ?: (it as? ChatChunk.Finish)?.reason })
        val retry = client.seenMessages[1]
        assertTrue(retry.none { it.files.isNotEmpty() })
        // Причина честно «формат», не «размер».
        assertTrue(retry.any { it.content.contains(FILE_REJECTED_FORMAT_NOTE.trim()) })
        assertTrue(retry.none { it.content.contains(FILE_REJECTED_NOTE.trim()) })
    }

    @Test
    fun declaredVideoSpendsRequestBudgetWithTheRest() {
        val mb = 1024 * 1024L
        val video = FilePart("clip.mp4", "video/mp4", filePath = "/tmp/clip.mp4", sizeBytes = 30 * mb)
        val pdf = FilePart("doc.pdf", "application/pdf", filePath = "/tmp/doc.pdf", sizeBytes = 30 * mb)
        val message = ChatMessage(ChatRole.USER, "вопрос", files = listOf(video, pdf))

        // OpenAI: 50 МБ суммарно. Видео, уезжающее video_url-частью, тратит бюджет
        // наравне с PDF: невлезшее режется с заметкой, а не уходит «сверх» в отказ 413.
        val budgeted = enforceFileBudget(listOf(message), 0, ru.outsideproarts.oassist.core.model.ModelProtocol.OPENAI_COMPLETIONS, videoDeclared = true)
        assertEquals(1, budgeted.single().files.size)
        assertEquals("clip.mp4", budgeted.single().files.single().name)
        assertTrue(budgeted.single().content.contains(FILE_REMOVED_NOTE.trim()))

        // Без заявления видео вне доставки — бюджет его не считает и не режет:
        // файл остаётся в запросе, его вырежет маппер со своей заметкой.
        val undeclared = enforceFileBudget(listOf(message), 0, ru.outsideproarts.oassist.core.model.ModelProtocol.OPENAI_COMPLETIONS, videoDeclared = false)
        assertEquals(listOf("clip.mp4", "doc.pdf"), undeclared.single().files.map { it.name })
        assertFalse(undeclared.single().content.contains(FILE_REMOVED_NOTE.trim()))
    }

    /** Проводка факта видео из ModelClient в бюджет стрима: видео тратит бюджет, PDF режется. */
    @Test
    fun agentRoutesDeclaredVideoIntoBudget() = runTest {
        val mb = 1024 * 1024L
        val client = object : ModelClient {
            val seenMessages = mutableListOf<List<ChatMessage>>()
            override suspend fun fetchModels(): List<ModelInfo> = emptyList()
            override suspend fun resolvedProtocol(modelId: String) =
                ru.outsideproarts.oassist.core.model.ModelProtocol.OPENAI_COMPLETIONS
            override suspend fun declaredFileSupport(modelId: String) =
                ru.outsideproarts.oassist.core.provider.ModelFileSupport(
                    attachment = true, inputModalities = setOf("text", "video"), fromProviderListing = true,
                )
            override fun chatCompletionStream(
                modelId: String,
                messages: List<ChatMessage>,
                tools: List<ToolSchemaDto>,
                reasoningEnabled: Boolean,
            ): Flow<ChatChunk> {
                seenMessages.add(messages)
                return flowOf(ChatChunk.Content("ок"), ChatChunk.Finish("stop"))
            }
        }
        val video = FilePart("clip.mp4", "video/mp4", filePath = "/tmp/clip.mp4", sizeBytes = 30 * mb)
        val pdf = FilePart("doc.pdf", "application/pdf", filePath = "/tmp/doc.pdf", sizeBytes = 30 * mb)

        AgentLoop(client).stream("m", null, emptyList(), "вопрос", files = listOf(video, pdf)).toList()

        val sent = client.seenMessages.single()
        // Заявленное видео тратит бюджет (50 МБ суммарно) — PDF не влез и срезан с заметкой.
        assertEquals(listOf("clip.mp4"), sent.single { it.files.isNotEmpty() }.files.map { it.name })
        assertTrue(sent.any { it.content.contains(FILE_REMOVED_NOTE.trim()) })
    }

    /** Отказы мимо размера/формата вложений (rate-limit, content-length) вложения не снимают. */
    @Test
    fun unrelatedRejectsDoNotDropAttachments() = runTest {
        // 429 — легитимный сетевой повтор (rate-limit) с теми же вложениями.
        val rateLimited = object : ModelClient {
            val seenMessages = mutableListOf<List<ChatMessage>>()
            override suspend fun fetchModels(): List<ModelInfo> = emptyList()
            override fun chatCompletionStream(
                modelId: String,
                messages: List<ChatMessage>,
                tools: List<ToolSchemaDto>,
                reasoningEnabled: Boolean,
            ): Flow<ChatChunk> {
                seenMessages.add(messages)
                return flow {
                    throw ru.outsideproarts.oassist.core.provider.ProviderError.Http(429, "rate limit reached for image_url requests")
                }
            }
        }
        runCatching {
            AgentLoop(rateLimited).stream("m", null, emptyList(), "вопрос", files = listOf(filePart("clip.mp4", 10))).toList()
        }
        assertTrue(rateLimited.seenMessages.isNotEmpty())
        // Сетевой повтор случился и шёл с теми же вложениями.
        assertEquals(2, rateLimited.seenMessages.size)
        assertTrue(rateLimited.seenMessages.all { m -> m.any { it.files.isNotEmpty() } })

        // «Invalid content length» — ни размер, ни формат вложений: повтора
        // без вложений нет, ошибка пробрасывается.
        val badLength = object : ModelClient {
            val seenMessages = mutableListOf<List<ChatMessage>>()
            override suspend fun fetchModels(): List<ModelInfo> = emptyList()
            override fun chatCompletionStream(
                modelId: String,
                messages: List<ChatMessage>,
                tools: List<ToolSchemaDto>,
                reasoningEnabled: Boolean,
            ): Flow<ChatChunk> {
                seenMessages.add(messages)
                return flow {
                    throw ru.outsideproarts.oassist.core.provider.ProviderError.Http(400, "invalid content length exceeded")
                }
            }
        }
        val failure = runCatching {
            AgentLoop(badLength).stream("m", null, emptyList(), "вопрос", files = listOf(filePart("clip.mp4", 10))).toList()
        }.exceptionOrNull()

        assertTrue(failure is ru.outsideproarts.oassist.core.provider.ProviderError.Http)
        assertEquals(1, badLength.seenMessages.size)
    }

    @Test
    fun nonSizeFailureDoesNotDropAttachments() = runTest {
        val client = object : ModelClient {
            val seenMessages = mutableListOf<List<ChatMessage>>()
            override suspend fun fetchModels(): List<ModelInfo> = emptyList()
            override fun chatCompletionStream(
                modelId: String,
                messages: List<ChatMessage>,
                tools: List<ToolSchemaDto>,
                reasoningEnabled: Boolean,
            ): Flow<ChatChunk> {
                seenMessages.add(messages)
                return flow { throw ru.outsideproarts.oassist.core.provider.ProviderError.Http(401, "unauthorized") }
            }
        }

        val failure = runCatching {
            AgentLoop(client).stream("m", null, emptyList(), "вопрос", files = listOf(filePart("doc.pdf", 10))).toList()
        }.exceptionOrNull()

        // Отказ не по размеру — вложения не снимаются и повтора нет.
        assertTrue(failure is ru.outsideproarts.oassist.core.provider.ProviderError.Http)
        assertEquals(1, client.seenMessages.size)
    }
}
