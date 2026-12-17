package ru.outsideproarts.oassist.core.provider

import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.headers
import io.ktor.client.request.setBody
import io.ktor.http.HttpHeaders
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import ru.outsideproarts.oassist.core.data.secret.SecretStore
import ru.outsideproarts.oassist.core.model.AuthScheme
import ru.outsideproarts.oassist.core.model.ChatMessage
import ru.outsideproarts.oassist.core.model.ChatRole
import ru.outsideproarts.oassist.core.model.ModelProtocol
import ru.outsideproarts.oassist.core.model.ProviderProfile
import ru.outsideproarts.oassist.core.provider.anthropic.AnthropicClient
import ru.outsideproarts.oassist.core.provider.gemini.GeminiClient
import java.util.Base64
import ru.outsideproarts.oassist.core.model.diagnostics.DiagnosticKind
import ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics
import ru.outsideproarts.oassist.core.model.diagnostics.emit

private val SECRET_FILLER: Char = Char.MIN_VALUE

/**
 * Дополнительные заголовки запроса поверх протокольного auth — слой агрегатора.
 */
fun interface RequestHeaders {
    /**
     * [dialogKey] — стабильный ключ диалога («голова»: system + первый user)
     * или ключ операции (для списков — baseUrl).
     */
    fun headersFor(dialogKey: String): Map<String, String>

    companion object {
        val NONE = RequestHeaders { emptyMap() }
    }
}

/**
 * Точка подключения протокольного клиента: базовый URL (корень API вместе с
 * версией, как в документации провайдера) + резолвленные секреты + оформление
 * запроса (схема auth, заголовки агрегатора). Все пути дописываются как есть.
 */
class EndpointConfig(
    val diagnostics: ru.outsideproarts.oassist.core.model.diagnostics.DiagnosticRecorder,
    val protocol: ModelProtocol,
    val baseUrl: String,
    val auth: ProviderAuth,
    val authScheme: AuthScheme = AuthScheme.NATIVE,
    val apiKeyHeaderName: String? = null,
    val requestHeaders: RequestHeaders = RequestHeaders.NONE,
    /** Дополнительные ключи тела запросов к модели (мерж поверх сериализованного DTO). */
    val extraBody: JsonObject? = null,
    /** Путь каталога моделей; null — стандартный `models` (итог: `{base}/models`). */
    val catalogPath: String? = null,
    /** Non-secret profile/credential generation for opaque replay ownership. */
    val replayIdentity: String? = null,
) {
    /**
     * Заголовки авторизации по [authScheme]. [AuthScheme.NATIVE] — key-based
     * маппинг протокола: Bearer для OpenAI-протоколов, `x-api-key` для Anthropic,
     * `x-goog-api-key` для Gemini; логин/пароль нативным схемам не нужны.
     */
    fun applyAuthHeaders(builder: HttpRequestBuilder) {
        when (authScheme) {
            AuthScheme.NONE -> {}
            AuthScheme.BEARER -> auth.apiKey?.let {
                builder.headers.append(HttpHeaders.Authorization, "Bearer " + String(it))
            }
            AuthScheme.API_KEY_HEADER -> auth.apiKey?.let {
                val name = apiKeyHeaderName?.takeIf { n -> n.isNotBlank() } ?: nativeKeyHeader(protocol)
                if (name.equals(HttpHeaders.Authorization, ignoreCase = true)) {
                    builder.headers.append(HttpHeaders.Authorization, "Bearer " + String(it))
                } else {
                    builder.headers.append(name, String(it))
                }
            }
            AuthScheme.BASIC -> {
                val user = auth.basicUser ?: return
                val password = auth.basicPassword?.let { String(it) } ?: return
                val encoded = Base64.getEncoder().encodeToString("$user:$password".toByteArray(Charsets.UTF_8))
                builder.headers.append(HttpHeaders.Authorization, "Basic $encoded")
            }
            AuthScheme.NATIVE -> {
                val key = auth.apiKey ?: return
                when (protocol) {
                    ModelProtocol.OPENAI_COMPLETIONS, ModelProtocol.OPENAI_RESPONSES ->
                        builder.headers.append(HttpHeaders.Authorization, "Bearer " + String(key))
                    ModelProtocol.ANTHROPIC_MESSAGES ->
                        builder.headers.append(AnthropicClient.API_KEY_HEADER, String(key))
                    ModelProtocol.GEMINI_GENERATE ->
                        builder.headers.append(GeminiClient.API_KEY_HEADER, String(key))
                }
            }
        }
    }

    /** Заголовки агрегатора + [ProviderAuth.extraHeaders] поверх протокольного auth. */
    fun decorateHeaders(builder: HttpRequestBuilder, dialogKey: String) {
        requestHeaders.headersFor(dialogKey).forEach { (name, value) ->
            builder.headers.append(name, value)
        }
        auth.extraHeaders.forEach { (name, value) ->
            builder.headers.append(name, value)
        }
    }

    companion object {
        /** Имя key-заголовка протокола для [AuthScheme.API_KEY_HEADER] без явного имени. */
        fun nativeKeyHeader(protocol: ModelProtocol): String = when (protocol) {
            ModelProtocol.OPENAI_COMPLETIONS, ModelProtocol.OPENAI_RESPONSES -> HttpHeaders.Authorization
            ModelProtocol.ANTHROPIC_MESSAGES -> AnthropicClient.API_KEY_HEADER
            ModelProtocol.GEMINI_GENERATE -> GeminiClient.API_KEY_HEADER
        }
    }
}

/**
 * Разбор [ru.outsideproarts.oassist.core.model.ProviderProfile.extraBody] в
 * JSON-объект для мержа в тела запросов; null — не задано или некорректно
 * (некорректность отсекается валидацией при сохранении).
 */
internal fun extraBodyJson(extraBody: String?): JsonObject? {
    if (extraBody.isNullOrBlank()) return null
    return runCatching { ProviderJson.parseToJsonElement(extraBody) as? JsonObject }.getOrNull()
}

/**
 * Тело запроса к модели с учётом [EndpointConfig.extraBody]: ключи дополнений
 * мержатся поверх сериализованного DTO (дубль ключа — дополнение побеждает).
 * Сериализация — тем же wire-JSON, что и ContentNegotiation: база тела запроса
 * с дополнениями обязана совпадать с обычным телом.
 *
 * [streamedFiles] — вложения с байтами на диске: их base64 не собирается в
 * памяти, тело пишется потоково (см. StreamingBody).
 */
internal inline fun <reified T> HttpRequestBuilder.setBodyDecorated(
    endpoint: EndpointConfig,
    body: T,
    diagnosticParent: ru.outsideproarts.oassist.core.model.diagnostics.DiagnosticContext? = null,
    streamedFiles: List<ru.outsideproarts.oassist.core.model.FilePart> = emptyList(),
) {
    diagnosticParent?.operationId?.let { attributes.put(ru.outsideproarts.oassist.core.net.DiagnosticOperationKey, it) }
    attributes.put(ru.outsideproarts.oassist.core.net.DiagnosticAttemptKey, java.util.concurrent.atomic.AtomicInteger())
    val extra = endpoint.extraBody
    runCatching {
        val encoded = ru.outsideproarts.oassist.core.net.WireJson.encodeToJsonElement(body)
        val effective = if (extra == null) encoded else JsonObject(encoded.jsonObject + extra)
        endpoint.diagnostics.emit(DiagnosticKind.PROVIDER_REQUEST,
            parentOperationId = diagnosticParent?.operationId,
            attributes = mapOf("protocol" to endpoint.protocol.name),
            content = sanitizeStreamingBody(effective.toString(), streamedFiles),
            secrets = endpoint.diagnosticSecrets() + diagnosticParent?.secrets.orEmpty())
    }.onFailure {
        endpoint.diagnostics.emit(DiagnosticKind.PROVIDER_ERROR, attributes = mapOf("stage" to "diagnostic_request_encoding"))
    }
    if (extra == null && streamedFiles.isEmpty()) {
        setBody(body)
        return
    }
    val encoded = ru.outsideproarts.oassist.core.net.WireJson.encodeToJsonElement(body)
    val effective = if (extra == null) encoded else JsonObject(encoded.jsonObject + extra)
    if (streamedFiles.isEmpty()) {
        setBody(effective)
    } else {
        setBody(StreamingJsonBody(effective.toString(), streamedFiles))
    }
}

internal fun EndpointConfig.diagnosticSecrets(): List<String> = buildList {
    auth.apiKey?.let { add(String(it)) }
    auth.basicUser?.let(::add)
    auth.basicPassword?.let { add(String(it)) }
    addAll(auth.extraHeaders.values)
}

/** Разделитель «головы» диалога: прежний символ-разделитель без эскейпов. */
private val DIALOG_KEY_SEPARATOR: String = Char.MIN_VALUE.toString()

/** «Голова» диалога: первое system-сообщение + первый user-вопрос. */
internal fun dialogKey(messages: List<ChatMessage>): String {
    val system = messages.firstOrNull { it.role == ChatRole.SYSTEM }?.content.orEmpty()
    val firstUser = messages.firstOrNull { it.role == ChatRole.USER }?.content.orEmpty()
    return system + DIALOG_KEY_SEPARATOR + stableUserHead(firstUser)
}

/**
 * Текст просьбы первого user-сообщения без volatile-полей его wire-конверта.
 * Форма конверта меняется между запросами («текущий запрос» → «история», поля
 * адресации и контекста), а ключ диалога обязан оставаться прежним — иначе
 * пиннинг заголовков агрегатора (см. OpenCodeZen) сбрасывается на каждом ходе.
 * Хвостовые заметки бюджетов («[вложение удалено из истории]») в ключ тоже не
 * входят: они дописываются ретроактивно в старые сообщения при усечении.
 * Известный край: содержимое сообщения, выросшего за бюджет образов или
 * затронутого переносом закреплённых образов, меняется ретроактивно в середине
 * текста и ключ с ним (см. ImageBudget/PinnedImages).
 */
private fun stableUserHead(content: String): String {
    val envelope = runCatching {
        Json.parseToJsonElement(content)
    }.getOrNull() as? JsonObject ?: return stripRemovalNotes(content)
    val request = (envelope["request"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    val history = (envelope["content"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    return stripRemovalNotes(request ?: history ?: content)
}

/** Хвостовые заметки бюджетов в конце текста (см. [stableUserHead]). */
private fun stripRemovalNotes(text: String): String =
    text.lines().dropLastWhile { it.trim().matches(REMOVAL_NOTE_LINE) }.joinToString("\n")

/**
 * Строка-заметка бюджетов: только словарь заметок приложения («вложение/
 * изображение/голосовое сообщение … удалено/не передано»), чтобы не счесть
 * заметкой пользовательский текст и не сломать различение диалогов по ключу.
 */
private val REMOVAL_NOTE_LINE = Regex("""\[(вложени|изображени|голосов)[^\[\]]*(удалено|не передан[оы])[^\[\]]*]""")

/**
 * Резолв секретов профиля: plaintext только в [ProviderAuth] (CharArray),
 * alias'ы SecretStore никогда не переезжают в модель. [overrides] —
 * несохранённые значения формы (проверка провайдера до сохранения).
 */
internal suspend fun resolveProviderAuth(
    profile: ProviderProfile,
    secretStore: SecretStore,
    overrides: ProviderAuth?,
): ProviderAuth {
    val apiKey = overrides?.apiKey ?: profile.apiKeyRef?.let { secretStore.get(it) }
    val savedBasic = if ((overrides?.basicUser == null || overrides.basicPassword == null) &&
        profile.basicUserRef != null && profile.basicPasswordRef != null &&
        profile.basicUserRef != profile.basicPasswordRef) {
        secretStore.getPair(profile.basicUserRef, profile.basicPasswordRef)
    } else null to null
    val basicUser = overrides?.basicUser ?: savedBasic.first?.let { String(it) }
    savedBasic.first?.fill(SECRET_FILLER)
    val basicPassword = overrides?.basicPassword ?: savedBasic.second
    if (overrides?.basicPassword != null) savedBasic.second?.fill(SECRET_FILLER)
    val extras = profile.extraHeaders.mapNotNull { (name, alias) ->
        if (overrides?.extraHeaders?.containsKey(name) == true) return@mapNotNull null
        val value = secretStore.get(alias) ?: return@mapNotNull null
        try {
            name to String(value)
        } finally {
            value.fill(SECRET_FILLER)
        }
    }.toMap() + overrides?.extraHeaders.orEmpty()
    return ProviderAuth(
        apiKey = apiKey,
        basicUser = basicUser,
        basicPassword = basicPassword,
        extraHeaders = extras,
    )
}
