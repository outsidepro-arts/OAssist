package ru.outsideproarts.oassist.core.provider

import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import ru.outsideproarts.oassist.core.model.ChatMessage
import ru.outsideproarts.oassist.core.model.ModelCapability
import ru.outsideproarts.oassist.core.model.ModelFetchScheme
import ru.outsideproarts.oassist.core.model.ModelInfo
import ru.outsideproarts.oassist.core.model.ModelProtocol
import ru.outsideproarts.oassist.core.model.ProviderPreset
import ru.outsideproarts.oassist.core.provider.anthropic.AnthropicClient
import ru.outsideproarts.oassist.core.provider.gemini.GeminiClient
import ru.outsideproarts.oassist.core.provider.modelsdev.ModelsDevCatalog
import ru.outsideproarts.oassist.core.provider.openai.OpenAiCompatibleClient
import ru.outsideproarts.oassist.core.provider.openai.OpenAiResponsesClient
import ru.outsideproarts.oassist.core.provider.openai.ToolSchemaDto
import ru.outsideproarts.oassist.core.provider.opencode.ProtocolResolution
import ru.outsideproarts.oassist.core.provider.opencode.catalogKey
import ru.outsideproarts.oassist.core.provider.opencode.OpenCodeRequestHeaders
import ru.outsideproarts.oassist.core.model.diagnostics.DiagnosticKind
import ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics
import ru.outsideproarts.oassist.core.model.diagnostics.DiagnosticContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import ru.outsideproarts.oassist.core.model.diagnostics.DiagnosticRecorder
import ru.outsideproarts.oassist.core.model.diagnostics.emit

/**
 * Универсальный клиент с роутингом проводного протокола модели — для любого
 * провайдера, а не только агрегаторов.
 *
 * Протокол модели:
 * - фиксированный [fixedProtocol] профиля — один протокол на все модели
 *   (ручной per-model override всё равно побеждает), без перепробовки;
 * - null — авто-резолв ([ProtocolResolution]): override → `provider.npm` из
 *   [modelsDev] → эвристика по id → chat/completions, с фолбэком протоколов
 *   по сигналу «не тот протокол» (см. [isProtocolUnsupported]).
 *
 * Список моделей — по режиму каталога [fetchScheme] профиля: `{base}/models`
 * либо ручной ввод ([ModelFetchScheme.NONE]).
 * Оформление запросов (заголовки агрегатора) задаётся шаблоном
 * [template] и расширяется per-protocol.
 */
class RoutingModelClient internal constructor(
    private val template: EndpointConfig,
    private val http: HttpClient,
    private val fixedProtocol: ModelProtocol?,
    private val fetchScheme: ModelFetchScheme,
    private val protocolOverride: suspend (modelId: String) -> ModelProtocol?,
    private val modelInfo: suspend (modelId: String) -> ModelInfo?,
    private val modelsDev: ModelsDevCatalog?,
    private val catalogKey: suspend (baseUrl: String) -> String?,
    private val diagnostics: DiagnosticRecorder,
) : ModelClient {
    override fun diagnosticSecrets(): Collection<String> = template.diagnosticSecrets()

    private val clients: Map<ModelProtocol, ModelClient> =
        ModelProtocol.entries.associateWith { protocol ->
            protocolClient(protocol, template.withProtocol(protocol), http) { id -> modelInfo(id) ?: fetchedModels[id] }
        }

    /**
     * Выученные маршруты моделей: сигнал «не тот протокол» и фолбэк запоминают
     * рабочий путь на жизнь клиента (сессию). В каталог не пишется:
     * `ModelInfo.protocol` — только ручной override. Кеш относится только к
     * автоматическому выбору: override его обходит и не меняет, а после снятия
     * override автоматический маршрут снова доступен.
     */
    private val learned = java.util.concurrent.ConcurrentHashMap<String, ModelProtocol>()
    @Volatile private var fetchedModels: Map<String, ModelInfo> = emptyMap()

    private suspend fun requireChatModel(modelId: String) {
        val model = modelInfo(modelId) ?: fetchedModels[modelId]
        if (model?.isChatCompatible == false) {
            throw ProviderError.InvalidInput(ProviderError.InvalidInput.Reason.MODEL_NOT_CHAT_COMPATIBLE)
        }
    }

    private suspend fun resolveProtocol(modelId: String, override: ModelProtocol?): ModelProtocol {
        fixedProtocol?.let { return override ?: it }
        val key = catalogKey(template.baseUrl)
        return ProtocolResolution.resolve(
            modelId = modelId,
            override = override,
            catalogNpm = key?.let { modelsDev?.npmFor(it, modelId) },
            catalogEndpoints = (modelInfo(modelId) ?: fetchedModels[modelId])?.catalogEndpoints,
        )
    }

    /**
     * Протоколы для попыток: основной и остальные поддерживаемые при
     * «не тот протокол». Фиксированный протокол профиля — одна попытка:
     * перепробовка противоречила бы явному выбору пользователя.
     */
    private suspend fun protocolsFor(modelId: String, override: ModelProtocol?): List<ModelProtocol> {
        if (fixedProtocol != null) return listOf(resolveProtocol(modelId, override))
        val primary = override ?: learned[modelId] ?: resolveProtocol(modelId, null)
        return listOf(primary) + FALLBACK_ORDER.filter { it != primary }
    }

    /** Первый протокол, которым пойдёт запрос (та же логика, что у [protocolsFor]). */
    override suspend fun resolvedProtocol(modelId: String): ModelProtocol =
        protocolsFor(modelId, protocolOverride(modelId)).first()

    /**
     * Заявленная моделью поддержка входа; доставку не блокирует. Источники по
     * убыванию близости к правде конкретного профиля: провайдерский листинг
     * моделей (его `input_modalities`) → каталог models.dev → null (молчим).
     * Данные каталога открывают доставку вне матрицы (видео) только у профилей
     * без листинга ([ModelFetchScheme.NONE], ручной ввод): там каталог —
     * единственный источник, а отказ провайдера отрабатывает повтор без вложений.
     */
    override suspend fun declaredFileSupport(modelId: String): ModelFileSupport? {
        val declared = (modelInfo(modelId) ?: fetchedModels[modelId])?.declaredFileSupport()
        if (declared != null) return declared
        val catalog = modelsDev ?: return null
        val key = catalogKey(template.baseUrl)
        val fact = if (key != null) {
            catalog.fileSupportFor(key, modelId)
        } else {
            catalog.fileSupportForEndpoint(template.baseUrl, modelId)
        }
        return fact?.copy(trustedForDelivery = fetchScheme == ModelFetchScheme.NONE)
    }

    override suspend fun fetchModels(): List<ModelInfo> {
        if (fetchScheme == ModelFetchScheme.NONE) return emptyList()
        // Auth листинга следует фиксированному протоколу (нативная схема),
        // иначе — OpenAI-совместимый (Bearer), как у агрегаторов.
        val endpoint = template.withProtocol(fixedProtocol ?: ModelProtocol.OPENAI_COMPLETIONS)
        val models = fetchModelCatalog(endpoint, http)
        fetchedModels = models.associateBy { it.id }
        val key = catalogKey(template.baseUrl)
        val names = if (key != null) modelsDev?.namesFor(key).orEmpty() else emptyMap()
        return models.map { model ->
            if (model.label == null && names[model.id] != null) model.copy(label = names[model.id]) else model
        }
    }

    override suspend fun probeCapabilities(modelId: String): Set<ModelCapability> {
        requireChatModel(modelId)
        val operation = Diagnostics.newOperationId()
        val context = currentCoroutineContext()[DiagnosticContext]
        val parent = context?.operationId
        diagnostics.emit(DiagnosticKind.OPERATION_START, operation, parentOperationId = parent,
            attributes = mapOf("operation" to "probe", "model" to modelId))
        var lastError: Throwable? = null
        val override = protocolOverride(modelId)
        for (protocol in protocolsFor(modelId, override)) {
            diagnostics.emit(DiagnosticKind.ROUTING, operation, attributes = mapOf("protocol" to protocol.name))
            try {
                val result = withContext(DiagnosticContext(operation, parent, context?.secrets.orEmpty())) {
                    clients.getValue(protocol).probeCapabilities(modelId)
                }
                if (override == null) learned[modelId] = protocol
                diagnostics.emit(DiagnosticKind.OPERATION_END, operation, attributes = mapOf("protocol" to protocol.name))
                return result
            } catch (e: CancellationException) {
                diagnostics.emit(DiagnosticKind.OPERATION_CANCELLED, operation)
                throw e
            } catch (e: Throwable) {
                recordProviderHttpError(diagnostics, operation, e, diagnosticSecrets() + context?.secrets.orEmpty())
                diagnostics.emit(DiagnosticKind.PROVIDER_ERROR, operation,
                    attributes = mapOf("protocol" to protocol.name, "error" to e.javaClass.simpleName))
                if (!isProtocolUnsupported(e)) {
                    diagnostics.emit(DiagnosticKind.OPERATION_ERROR, operation, attributes = mapOf("error" to e.javaClass.simpleName))
                    throw e
                }
                lastError = e
            }
        }
        diagnostics.emit(DiagnosticKind.OPERATION_ERROR, operation, attributes = mapOf("error" to "NoWorkingProtocol"))
        throw lastError ?: IllegalStateException("no protocols for $modelId")
    }

    override fun chatCompletionStream(
        modelId: String,
        messages: List<ChatMessage>,
        tools: List<ToolSchemaDto>,
        reasoningEnabled: Boolean,
    ): Flow<ChatChunk> = flow {
        requireChatModel(modelId)
        val operation = Diagnostics.newOperationId()
        val context = currentCoroutineContext()[DiagnosticContext]
        val parent = context?.operationId
        diagnostics.emit(DiagnosticKind.OPERATION_START, operation,
            parentOperationId = parent,
            attributes = mapOf("operation" to "model_stream", "model" to modelId), secrets = context?.secrets.orEmpty())
        var lastError: Throwable? = null
        val override = protocolOverride(modelId)
        for (protocol in protocolsFor(modelId, override)) {
            diagnostics.emit(DiagnosticKind.ROUTING, operation, attributes = mapOf("protocol" to protocol.name))
            var emittedAny = false
            try {
                clients.getValue(protocol)
                    .chatCompletionStream(modelId, messages, tools, reasoningEnabled)
                    .flowOn(DiagnosticContext(operation, parent, context?.secrets.orEmpty()))
                    .collect { chunk ->
                        emittedAny = true
                        emit(chunk)
                    }
                if (override == null) learned[modelId] = protocol
                diagnostics.emit(DiagnosticKind.OPERATION_END, operation,
                    attributes = mapOf("protocol" to protocol.name))
                return@flow
            } catch (e: CancellationException) {
                diagnostics.emit(DiagnosticKind.OPERATION_CANCELLED, operation)
                throw e
            } catch (e: Throwable) {
                recordProviderHttpError(diagnostics, operation, e, diagnosticSecrets() + context?.secrets.orEmpty())
                diagnostics.emit(DiagnosticKind.PROVIDER_ERROR, operation,
                    attributes = mapOf("protocol" to protocol.name, "error" to e.javaClass.simpleName,
                        "emitted" to emittedAny.toString(), "fallback" to (!emittedAny && isProtocolUnsupported(e)).toString()))
                // Повтор — только до первого чанка и только по явному сигналу
                // «не тот протокол»: после начала ответа перепробовка молча удвоила бы ход.
                if (emittedAny || !isProtocolUnsupported(e)) {
                    diagnostics.emit(DiagnosticKind.OPERATION_ERROR, operation,
                        attributes = mapOf("error" to e.javaClass.simpleName))
                    throw e
                }
                lastError = e
            }
        }
        diagnostics.emit(DiagnosticKind.OPERATION_ERROR, operation,
            attributes = mapOf("error" to (lastError?.javaClass?.simpleName ?: "NoProtocols")))
        throw lastError ?: IllegalStateException("no protocols for $modelId")
    }
}

/** Протокол → протокольный клиент уровня 1. */
internal fun protocolClient(
    protocol: ModelProtocol,
    endpoint: EndpointConfig,
    http: HttpClient,
    modelInfo: suspend (String) -> ModelInfo? = { null },
): ModelClient = when (protocol) {
    ModelProtocol.OPENAI_COMPLETIONS -> OpenAiCompatibleClient(endpoint, http, modelInfo)
    ModelProtocol.OPENAI_RESPONSES -> OpenAiResponsesClient(endpoint, http)
    ModelProtocol.ANTHROPIC_MESSAGES -> AnthropicClient(endpoint, http, modelInfo)
    ModelProtocol.GEMINI_GENERATE -> GeminiClient(endpoint, http)
}

/** Шаблон запросов профиля для нового протокола (та же схема auth/оформления). */
internal fun EndpointConfig.withProtocol(protocol: ModelProtocol): EndpointConfig = EndpointConfig(
    diagnostics = diagnostics,
    protocol = protocol,
    baseUrl = baseUrl,
    auth = auth,
    authScheme = authScheme,
    apiKeyHeaderName = apiKeyHeaderName,
    requestHeaders = requestHeaders,
    extraBody = extraBody,
    catalogPath = catalogPath,
    replayIdentity = replayIdentity,
)

/** Декорации запросов пресета провайдера (заголовки агрегатора и т.п.). */
internal fun ProviderPreset.requestHeaders(): RequestHeaders = when (this) {
    ProviderPreset.OPENCODE -> OpenCodeRequestHeaders()
    else -> RequestHeaders.NONE
}

/**
 * Ключ среза models.dev пресета провайдера; null — каталог не используется
 * (произвольные хосты CUSTOM пока не сопоставляются с записями models.dev).
 */
internal fun ProviderPreset.catalogKeyResolver(): suspend (String) -> String? = when (this) {
    ProviderPreset.OPENCODE -> { { catalogKey(it) } }
    else -> { { null } }
}

/** Порядок перепробовки протоколов при «не тот протокол». */
private val FALLBACK_ORDER = listOf(
    ModelProtocol.OPENAI_COMPLETIONS,
    ModelProtocol.ANTHROPIC_MESSAGES,
    ModelProtocol.OPENAI_RESPONSES,
    ModelProtocol.GEMINI_GENERATE,
)
