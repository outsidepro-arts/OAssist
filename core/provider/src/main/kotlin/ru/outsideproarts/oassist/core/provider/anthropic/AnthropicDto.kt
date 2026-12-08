package ru.outsideproarts.oassist.core.provider.anthropic

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import ru.outsideproarts.oassist.core.provider.mapProviderUsage
import ru.outsideproarts.oassist.core.provider.opencode.OpenCodeUsageExtensionDto

/** Ответ GET /v1/models. Лишние поля игнорируются lenient-парсером. */
@Serializable
data class AnthropicModelsResponseDto(
    val data: List<AnthropicModelDto> = emptyList(),
    @SerialName("has_more") val hasMore: Boolean = false,
    @SerialName("last_id") val lastId: String? = null,
)

@Serializable
data class AnthropicModelDto(
    val id: String,
    @SerialName("display_name") val displayName: String? = null,
    val name: String? = null,
    val type: String? = null,
    val capabilities: JsonElement? = null,
)

internal fun AnthropicModelDto.thinkingCapabilities(): ru.outsideproarts.oassist.core.model.AnthropicThinkingCapabilities? {
    val thinking = (capabilities as? JsonObject)?.get("thinking") as? JsonObject ?: return null
    val types = thinking["types"] as? JsonObject ?: return null
    fun supported(mode: String): Boolean? = ((types[mode] as? JsonObject)?.get("supported") as? JsonPrimitive)
        ?.takeUnless { it.isString }?.booleanOrNull
    return ru.outsideproarts.oassist.core.model.AnthropicThinkingCapabilities(
        adaptive = supported("adaptive"), enabled = supported("enabled"), disabled = supported("disabled"))
}

/** Запрос POST /v1/messages. `content` — строка или массив блоков (см. маппер).
 *  [maxTokens] и [stream] — БЕЗ дефолтов: encodeDefaults=false не пишет
 *  равное-дефолту значение, а API требует `max_tokens`, а SSE — `stream` (урок
 *  StreamOptionsDto); оба поля обязаны всегда попадать в wire. */
@Serializable
data class AnthropicMessagesRequest(
    val model: String,
    @SerialName("max_tokens") val maxTokens: Int,
    val system: String? = null,
    val messages: List<AnthropicMessageDto>,
    val tools: List<AnthropicToolDto>? = null,
    val stream: Boolean,
    /** Effective thinking configuration; null preserves the provider's default. */
    val thinking: AnthropicThinkingDto? = null,
) {
    companion object {
        /** Anthropic требует max_tokens; дефолт покрывает ответы с тулами. */
        const val DEFAULT_MAX_TOKENS = 1024
    }
}

/** Manual thinking has a budget; adaptive thinking must not inherit that budget.
 * [type] has no default so the wire serializer always includes the selected mode. */
@Serializable
data class AnthropicThinkingDto(
    val type: String,
    @SerialName("budget_tokens") val budgetTokens: Int? = null,
    @SerialName("block_binding") val blockBinding: AnthropicBlockBindingDto? = null,
)

@Serializable
data class AnthropicBlockBindingDto(@SerialName("prefix_mismatch_behavior") val prefixMismatchBehavior: String)

@Serializable
data class AnthropicMessageDto(
    val role: String,
    val content: JsonElement,
)

@Serializable
data class AnthropicToolDto(
    val name: String,
    val description: String? = null,
    @SerialName("input_schema") val inputSchema: JsonElement,
)

/** События SSE-потока /v1/messages: тип — в поле `event`, payload — в `data`. */
@Serializable
data class AnthropicContentBlockStartEvent(
    val type: String? = null,
    val index: Int = 0,
    @SerialName("content_block") val contentBlock: AnthropicContentBlock? = null,
)

@Serializable
data class AnthropicContentBlock(
    val type: String? = null,
    val id: String? = null,
    val name: String? = null,
)

@Serializable
data class AnthropicContentBlockDeltaEvent(
    val type: String? = null,
    val index: Int = 0,
    val delta: AnthropicDelta? = null,
)

@Serializable
data class AnthropicDelta(
    val type: String? = null,
    val text: String? = null,
    @SerialName("partial_json") val partialJson: String? = null,
    @SerialName("stop_reason") val stopReason: String? = null,
    /** `thinking_delta`: кусок «мышлений» (только при включённом thinking). */
    val thinking: String? = null,
    /** `signature_delta`: подпись thinking-блока — обязательна при replay. */
    val signature: String? = null,
)

@Serializable
data class AnthropicMessageDeltaEvent(
    val type: String? = null,
    val delta: AnthropicDelta? = null,
    /** Кумулятивный output_tokens на конец хода (приходит только здесь). */
    val usage: AnthropicUsageDto? = null,
    @SerialName("input_transformations") val inputTransformations: List<AnthropicInputTransformationDto>? = null,
)

/** Usage-поля Anthropic: input — в message_start, output — кумулятивно в message_delta. */
@Serializable
data class AnthropicUsageDto(
    @SerialName("input_tokens") val inputTokens: Long? = null,
    @SerialName("output_tokens") val outputTokens: Long? = null,
    @SerialName("cache_creation_input_tokens") val cacheCreationInputTokens: Long? = null,
    @SerialName("cache_read_input_tokens") val cacheReadInputTokens: Long? = null,
    /** Разбивка записи кэша по TTL; суммарно — в [cacheCreationInputTokens]. */
    @SerialName("cache_creation") val cacheCreation: AnthropicCacheCreationDto? = null,
    /** Стоимость запроса в USD (OpenCode на Anthropic-протоколе); нативный Anthropic не шлёт. */
    val cost: Double? = null,
    /** Расширенная статистика OpenCode (billing_source/list_cost/allowance/tokens). */
    val opencode: OpenCodeUsageExtensionDto? = null,
)

/** Запись кэша по TTL (5 минут / 1 час). */
@Serializable
data class AnthropicCacheCreationDto(
    @SerialName("ephemeral_5m_input_tokens") val ephemeral5mInputTokens: Long? = null,
    @SerialName("ephemeral_1h_input_tokens") val ephemeral1hInputTokens: Long? = null,
)

/**
 * Итоговый usage хода Anthropic: input/кэш — из message_start, output —
 * кумулятивный из message_delta. У агрегаторов (OpenCode) message_delta несёт
 * полную картину, включая cost/opencode, поэтому поля delta выигрывают у start
 * по одному полю — суммирование задвоило бы input и cost. Полный вход Anthropic
 * = input + запись кэша + чтение кэша (так считает билл провайдера) — total
 * восстанавливается с их учётом.
 */
internal fun anthropicUsageOrNull(
    start: AnthropicUsageDto?,
    delta: AnthropicUsageDto?,
): ru.outsideproarts.oassist.core.model.ProviderUsage? {
    if (start == null && delta == null) return null
    fun <T> pick(selector: (AnthropicUsageDto) -> T?): T? =
        delta?.let(selector) ?: start?.let(selector)

    val input = pick { it.inputTokens } ?: pick { it.opencode?.tokens?.input }
    val output = pick { it.outputTokens }
    val cacheWrite = pick {
        it.cacheCreationInputTokens
            ?: sumNullable(it.cacheCreation?.ephemeral5mInputTokens, it.cacheCreation?.ephemeral1hInputTokens)
    }
    val cached = pick { it.cacheReadInputTokens }
    val total = if (input != null || output != null || cacheWrite != null || cached != null) {
        (input ?: 0) + (output ?: 0) + (cacheWrite ?: 0) + (cached ?: 0)
    } else {
        null
    }
    return mapProviderUsage(
        inputTokens = input,
        outputTokens = output,
        totalTokens = total,
        cachedTokens = cached,
        cacheWriteTokens = cacheWrite,
        costUsd = pick { it.cost },
        openCode = pick { it.opencode },
    )
}

private fun sumNullable(a: Long?, b: Long?): Long? = when {
    a == null -> b
    b == null -> a
    else -> a + b
}

/** Первое событие потока: несёт message с usage (input_tokens известны сразу). */
@Serializable
data class AnthropicMessageStartEvent(
    val type: String? = null,
    val message: AnthropicMessageStartBody? = null,
)

@Serializable
data class AnthropicMessageStartBody(
    val usage: AnthropicUsageDto? = null,
    @SerialName("input_transformations") val inputTransformations: List<AnthropicInputTransformationDto>? = null,
)

@Serializable
data class AnthropicInputTransformationDto(
    val type: String? = null,
    val path: String? = null,
    val reason: String? = null,
)

@Serializable
data class AnthropicErrorEvent(
    val type: String? = null,
    val error: AnthropicErrorBody? = null,
)

@Serializable
data class AnthropicErrorBody(
    val type: String? = null,
    val message: String? = null,
)

/** Ответ нестримового POST /v1/messages (для пробы достаточно формы). */
@Serializable
data class AnthropicMessageResponseDto(
    val type: String? = null,
    val content: List<AnthropicContentBlock>? = null,
    @SerialName("stop_reason") val stopReason: String? = null,
)
