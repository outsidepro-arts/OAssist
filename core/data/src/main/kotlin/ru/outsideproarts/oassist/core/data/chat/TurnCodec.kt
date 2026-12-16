package ru.outsideproarts.oassist.core.data.chat

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import ru.outsideproarts.oassist.core.model.AudioPart
import ru.outsideproarts.oassist.core.model.ChatMessage
import ru.outsideproarts.oassist.core.model.ChatRole
import ru.outsideproarts.oassist.core.model.ContextData
import ru.outsideproarts.oassist.core.model.ContextSource
import ru.outsideproarts.oassist.core.model.ImagePart
import ru.outsideproarts.oassist.core.model.MessagePin
import ru.outsideproarts.oassist.core.model.ModelUserInput
import ru.outsideproarts.oassist.core.model.ProviderUsage
import ru.outsideproarts.oassist.core.model.ReasoningBlock
import ru.outsideproarts.oassist.core.model.StoredTurn
import ru.outsideproarts.oassist.core.model.ToolCallRef
import ru.outsideproarts.oassist.core.model.WorkEvent

@Serializable
internal data class TurnPayload(
    val diagnosticOperationId: String? = null,
    val userText: String = "",
    val modelUserInput: ModelUserInputJson? = null,
    val userAudio: MediaJson? = null,
    val userImages: List<MediaJson> = emptyList(),
    /** Файлы-вложения реплики пользователя (Share); отсутствие поля у старых ходов — без файлов. */
    val userFiles: List<MediaJson> = emptyList(),
    /** Закрепление реплики пользователя; отсутствие поля у старых ходов — не закреплено. */
    val userPin: MessagePin? = null,
    /** Новое полотно (мыслевые блоки + тулы в хронологии); null — legacy-ход. */
    val work: List<WorkEventJson>? = null,
    /** Legacy (до WorkEvent): сплошной текст мыслей — мигрируется в [work]. */
    val thought: String = "",
    /** Legacy (до WorkEvent): плоский список тулов — мигрируется в [work]. */
    val tools: List<ToolJson> = emptyList(),
    val answer: String = "",
    val usage: ProviderUsage? = null,
    val turn: List<MessageJson> = emptyList(),
)

@Serializable
internal data class MessageJson(
    val role: ChatRole,
    val content: String = "",
    val toolCallId: String? = null,
    val toolCalls: List<ToolCallRef>? = null,
    val audio: MediaJson? = null,
    val images: List<MediaJson> = emptyList(),
    /** Мысли ассистента (text/signature/replay) — legacy-ходы без поля читаются как null. */
    val reasoning: ReasoningBlock? = null,
    val contextData: List<ContextDataJson> = emptyList(),
    /** Закрепление сообщения — legacy-ходы без поля читаются как null. */
    val pin: MessagePin? = null,
)

@Serializable
internal data class ModelUserInputJson(
    val requestText: String = "",
    val context: List<ContextDataJson> = emptyList(),
)

@Serializable
internal data class ContextDataJson(
    val source: String = "UNKNOWN_HISTORY",
    val text: String = "",
)

@Serializable
internal data class ToolJson(
    val name: String,
    val output: String? = null,
    val isError: Boolean = false,
    val images: List<MediaJson> = emptyList(),
)

/**
 * DTO полотна «Ход работы» для payload: как [WorkEvent], но картинки тул-событий
 * хранятся ref'ами файлов ([WorkImageJson]), а не инлайн-base64 — payload хода
 * с сотнями скриншотов иначе разрастается до мегабайт и ломает чтение строк
 * через CursorWindow (лимит ~2 МБ на строку). Discriminator совпадает с
 * [WorkEvent] ("thought"/"tool") — старые payload читаются без миграции.
 */
@Serializable
internal sealed interface WorkEventJson {
    @Serializable
    @SerialName("thought")
    data class Thought(val text: String) : WorkEventJson

    @Serializable
    @SerialName("tool")
    data class Tool(
        val name: String,
        val output: String? = null,
        val isError: Boolean = false,
        val images: List<WorkImageJson> = emptyList(),
    ) : WorkEventJson
}

/**
 * Картинка тул-события: ref файла ([path]) либо legacy-инлайн [imageBase64]
 * (payload до выноса work-картинок в файлы) — читаются обе формы.
 */
@Serializable
internal data class WorkImageJson(
    val path: String = "",
    val mimeType: String = "",
    val width: Int = 0,
    val height: Int = 0,
    /** Legacy-инлайн: в новых payload поле опускается ([EncodeDefault.Mode.NEVER]). */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val imageBase64: String? = null,
)

@Serializable
internal data class MediaJson(
    val path: String = "",
    val mimeType: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val durationSec: Int = 0,
    /** Исходное имя файла вложения; для аудио/картинок пусто. */
    val name: String = "",
)

/**
 * JSON-кодек хода диалога: [StoredTurn] ↔ payload колонки `turns`.
 * Медиа выносятся файлами через [ChatMediaStore] (в JSON — ref'ы), при чтении
 * гидратируются обратно в base64. Отсутствующий файл — молча выпадает:
 * текстовый контекст цел, бинарник потерян навсегда.
 */
object TurnCodec {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encode(turn: StoredTurn, chatId: String, turnId: String, media: ChatMediaStore): String {
        val payload = TurnPayload(
            diagnosticOperationId = turn.diagnosticOperationId,
            userText = turn.userText,
            modelUserInput = turn.modelUserInput?.let {
                ModelUserInputJson(it.requestText, it.context.map { part -> part.toJson() })
            },
            userAudio = turn.userAudio?.let { media.writeAudio(chatId, turnId, it)?.toJson() },
            userImages = turn.userImages.mapIndexedNotNull { index, image ->
                media.writeImage(chatId, turnId, "u$index", image)?.toJson()
            },
            userFiles = turn.userFiles.mapIndexedNotNull { index, file ->
                media.writeFile(chatId, turnId, "f$index", file)?.toJson()
            },
            userPin = turn.userPin,
            work = turn.work.mapIndexed { index, event -> event.toJson(chatId, turnId, index, media) },
            answer = turn.answer,
            usage = turn.usage,
            turn = turn.turn.mapIndexed { index, message ->
                MessageJson(
                    role = message.role,
                    content = message.content,
                    toolCallId = message.toolCallId,
                    toolCalls = message.toolCalls,
                    audio = message.audio?.let { media.writeAudio(chatId, "${turnId}_m$index", it)?.toJson() },
                    images = message.images.mapIndexedNotNull { imageIndex, image ->
                        media.writeImage(chatId, turnId, "m${index}_$imageIndex", image)?.toJson()
                    },
                    reasoning = message.reasoning,
                    contextData = message.contextData.map { it.toJson() },
                    pin = message.pin,
                )
            },
        )
        return json.encodeToString(TurnPayload.serializer(), payload)
    }

    fun diagnosticOperationId(payload: String): String? = runCatching {
        json.parseToJsonElement(payload).jsonObject["diagnosticOperationId"]?.jsonPrimitive?.contentOrNull
    }.getOrNull()

    /** Null — payload нечитаем (повреждён); загрузка диалога такие ходы пропускает. */
    fun decode(payload: String, media: ChatMediaStore): StoredTurn? {
        val dto = runCatching {
            json.decodeFromString(TurnPayload.serializer(), payload)
        }.getOrNull() ?: return null
        return StoredTurn(
            diagnosticOperationId = dto.diagnosticOperationId,
            userText = dto.userText,
            modelUserInput = dto.modelUserInput?.let {
                ModelUserInput(it.requestText, it.context.map { part -> part.toModel() })
            },
            userAudio = dto.userAudio?.toRef()?.let { media.readAudio(it) },
            userImages = dto.userImages.mapNotNull { it.toRef()?.let(media::readImage) },
            userFiles = dto.userFiles.mapNotNull { it.toRef()?.let(media::readFile) },
            userPin = dto.userPin,
            work = decodeWork(dto, media),
            answer = dto.answer,
            usage = dto.usage,
            turn = dto.turn.map { message ->
                ChatMessage(
                    role = message.role,
                    content = message.content,
                    toolCallId = message.toolCallId,
                    toolCalls = message.toolCalls,
                    audio = message.audio?.toRef()?.let { media.readAudio(it) },
                    images = message.images.mapNotNull { it.toRef()?.let(media::readImage) },
                    reasoning = message.reasoning?.takeUnless { it.isEmpty() },
                    contextData = message.contextData.map { it.toModel() },
                    pin = message.pin,
                )
            },
        )
    }

    /**
     * Полотно: новый формат `work` (картинки тул-событий гидратируются из
     * файлов, legacy-инлайн читается как есть); legacy (thought+tools без work) —
     * миграция «мыслевой блок → тулы по порядку» (порядок тогда не сохранялся).
     */
    private fun decodeWork(dto: TurnPayload, media: ChatMediaStore): List<WorkEvent> {
        dto.work?.let { return it.map { event -> event.toModel(media) } }
        val events = mutableListOf<WorkEvent>()
        if (dto.thought.isNotBlank()) events += WorkEvent.Thought(dto.thought)
        dto.tools.forEach { tool ->
            events += WorkEvent.Tool(
                name = tool.name,
                output = tool.output,
                isError = tool.isError,
                images = tool.images.mapNotNull { it.toRef()?.let(media::readImage) },
            )
        }
        return events
    }

    private fun WorkEvent.toJson(chatId: String, turnId: String, index: Int, media: ChatMediaStore): WorkEventJson =
        when (this) {
            is WorkEvent.Thought -> WorkEventJson.Thought(text)
            is WorkEvent.Tool -> WorkEventJson.Tool(
                name = name,
                output = output,
                isError = isError,
                images = images.mapIndexedNotNull { imageIndex, image ->
                    media.writeImage(chatId, turnId, "w${index}_$imageIndex", image)?.toWorkJson()
                },
            )
        }

    private fun WorkEventJson.toModel(media: ChatMediaStore): WorkEvent = when (this) {
        is WorkEventJson.Thought -> WorkEvent.Thought(text)
        is WorkEventJson.Tool -> WorkEvent.Tool(
            name = name,
            output = output,
            isError = isError,
            images = images.mapNotNull { it.toImage(media) },
        )
    }

    private fun WorkImageJson.toImage(media: ChatMediaStore): ImagePart? =
        imageBase64?.let { ImagePart(it, mimeType, width, height) }
            ?: MediaRef(path, mimeType, width, height).takeIf { it.path.isNotEmpty() }?.let(media::readImage)

    private fun MediaRef.toWorkJson(): WorkImageJson = WorkImageJson(path, mimeType, width, height)

    /**
     * Обновить флаг закрепления в payload точечной правкой JSON, без
     * декодирования с гидратацией медиа и обратного перекодирования: оно
     * молча ампутировало бы рефы отсутствующих файлов. Индекс — позиция в
     * `modelMessages`: 0 — реплика пользователя, `k > 0` — транскрипт `k - 1`.
     * `null` — повреждённый payload или индекс вне хода.
     */
    fun pinPayload(payload: String, messageIndex: Int, pin: MessagePin?): String? {
        val root = runCatching { json.parseToJsonElement(payload) }.getOrNull() as? JsonObject ?: return null
        val patch: (JsonObject, String) -> JsonObject = { message, field ->
            val fields = message.toMutableMap()
            if (pin == null) fields.remove(field) else fields[field] = json.encodeToJsonElement(pin)
            JsonObject(fields)
        }
        // Реплика пользователя хранится флагом userPin на корне payload,
        // сообщения транскрипта — полем pin (как в TurnPayload/MessageJson;
        // рассинхрон имён ловит тест pinPayload_matchesWithMessagePinSemantics).
        if (messageIndex == 0) return patch(root, "userPin").toString()
        val turns = root["turn"] as? JsonArray ?: return null
        val index = messageIndex - 1
        if (index !in turns.indices) return null
        val target = turns[index] as? JsonObject ?: return null
        val updated = turns.toMutableList().also { it[index] = patch(target, "pin") }
        return JsonObject(root.toMutableMap().apply { put("turn", JsonArray(updated)) }).toString()
    }

    private fun ContextData.toJson(): ContextDataJson = ContextDataJson(source.name, text)

    private fun ContextDataJson.toModel(): ContextData = ContextData(
        source = if (source == ContextSource.SHARED_CONTENT.name) {
            ContextSource.SHARED_CONTENT
        } else ContextSource.UNKNOWN_HISTORY,
        text = text,
    )

    private fun MediaJson.toRef(): MediaRef? = MediaRef(path, mimeType, width, height, durationSec, name)
        .takeIf { it.path.isNotEmpty() }

    private fun MediaRef.toJson(): MediaJson = MediaJson(path, mimeType, width, height, durationSec, name)
}
