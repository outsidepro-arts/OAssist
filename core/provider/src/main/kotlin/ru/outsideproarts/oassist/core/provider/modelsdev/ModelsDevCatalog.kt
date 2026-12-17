package ru.outsideproarts.oassist.core.provider.modelsdev

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import java.io.File
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import ru.outsideproarts.oassist.core.provider.ModelFileSupport
import ru.outsideproarts.oassist.core.provider.ProviderJson

/**
 * Каталог models.dev: маршрутизация протокола моделей агрегаторов. Живой
 * `/models` агрегаторов тип эндпоинта не отдаёт, а models.dev отдаёт его в
 * поле `provider.npm` каждой модели — но только общим бандлом `api.json`
 * (~5.6 МБ), поэтому срез извлекается один раз и кэшируется.
 *
 * Политика: свежий кэш (TTL) — без сети; протухший — один запрос с таймаутом,
 * при отказе — stale-кэш или null (дальше эвристика). Повторных попыток в
 * процессе после сбоя откладываются на [FAILURE_BACKOFF_MS].
 */
class ModelsDevCatalog(
    private val http: HttpClient,
    private val cache: ModelsDevCache,
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    private val memory = mutableMapOf<String, ModelsDevSnapshot>()
    private val mutex = Mutex()
    private var lastFailureAtMs: Long? = null

    /** `provider.npm` модели или null (нет в каталоге). */
    suspend fun npmFor(providerKey: String, modelId: String): String? =
        snapshotFor(providerKey)?.npmByModelId?.get(modelId)

    /** Имена моделей провайдера (label в пикере); пусто, если каталог недоступен. */
    suspend fun namesFor(providerKey: String): Map<String, String> =
        snapshotFor(providerKey)?.nameByModelId ?: emptyMap()

    /**
     * Заявленная моделью поддержка файлов и входных модальностей; null — модели
     * в каталоге нет либо данных о модальностях/вложениях нет. Только advisory:
     * предупреждения UI и модели, доставку данные не блокируют.
     */
    suspend fun fileSupportFor(providerKey: String, modelId: String): ModelFileSupport? {
        val snapshot = snapshotFor(providerKey) ?: return null
        val attachment = snapshot.attachmentByModelId[modelId]
        val modalities = snapshot.modalitiesByModelId[modelId].orEmpty()
        if (attachment == null && modalities.isEmpty()) return null
        return ModelFileSupport(attachment = attachment, inputModalities = modalities)
    }

    suspend fun snapshotFor(providerKey: String): ModelsDevSnapshot? = mutex.withLock {
        val cached = memory[providerKey] ?: cache.read(providerKey)
        if (cached != null && now() - cached.updatedAtEpochMs < TTL_MS) {
            memory[providerKey] = cached
            return@withLock cached
        }
        val failedAt = lastFailureAtMs
        if (failedAt != null && now() - failedAt < FAILURE_BACKOFF_MS) {
            return@withLock cached?.also { memory[providerKey] = it }
        }
        val fetched = fetchSnapshot(providerKey)
        if (fetched == null) {
            lastFailureAtMs = now()
            return@withLock cached?.also { memory[providerKey] = it }
        }
        cache.write(providerKey, fetched)
        memory[providerKey] = fetched
        fetched
    }

    private suspend fun fetchSnapshot(providerKey: String): ModelsDevSnapshot? {
        val body = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
            runCatching { http.get(API_URL).bodyAsText() }.getOrNull()
        } ?: return null
        val slice = extractSlice(body, providerKey) ?: return null
        return ModelsDevSnapshot(
            updatedAtEpochMs = now(),
            npmByModelId = slice.npmByModelId,
            nameByModelId = slice.nameByModelId,
            attachmentByModelId = slice.attachmentByModelId,
            modalitiesByModelId = slice.modalitiesByModelId,
        )
    }

    /** Срез одного провайдера из `api.json`; [extractSlice] за схемой полей. */
    internal data class CatalogSlice(
        val npmByModelId: Map<String, String>,
        val nameByModelId: Map<String, String>,
        val attachmentByModelId: Map<String, Boolean>,
        val modalitiesByModelId: Map<String, Set<String>>,
    )

    companion object {
        const val API_URL = "https://models.dev/api.json"
        const val TTL_MS = 72 * 60 * 60 * 1000L
        const val FETCH_TIMEOUT_MS = 30_000L
        const val FAILURE_BACKOFF_MS = 6 * 60 * 60 * 1000L

        /**
         * Чистое извлечение среза провайдера из тела `api.json`:
         * `.<providerKey>.models.<id>.provider.npm`, `.name`, `.attachment` и
         * `.modalities.input`. Кривой JSON и кривые типы узлов/полей — данные
         * молча пропускаются («нет данных»), исключения не выходят: каталог
         * не должен блокировать маршрутизацию протокола и запросы.
         */
        internal fun extractSlice(body: String, providerKey: String): CatalogSlice? {
            val root = runCatching { ProviderJson.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
            val provider = root[providerKey] as? JsonObject ?: return null
            val models = provider["models"] as? JsonObject ?: return null
            val npm = mutableMapOf<String, String>()
            val names = mutableMapOf<String, String>()
            val attachment = mutableMapOf<String, Boolean>()
            val modalities = mutableMapOf<String, Set<String>>()
            for ((id, value) in models) {
                val model = value as? JsonObject ?: continue
                val provider = model["provider"] as? JsonObject
                val modelNpm = (provider?.get("npm") as? JsonPrimitive)?.content
                if (!modelNpm.isNullOrBlank()) npm[id] = modelNpm
                val name = (model["name"] as? JsonPrimitive)?.content
                if (!name.isNullOrBlank()) names[id] = name
                val hasAttachment = (model["attachment"] as? JsonPrimitive)?.booleanOrNull
                if (hasAttachment != null) attachment[id] = hasAttachment
                val input = (model["modalities"] as? JsonObject)?.get("input") as? JsonArray
                val inputSet = input.orEmpty()
                    .mapNotNull { runCatching { (it as? JsonPrimitive)?.content }.getOrNull() }
                    .toSet()
                if (inputSet.isNotEmpty()) modalities[id] = inputSet
            }
            return CatalogSlice(npm, names, attachment, modalities)
        }
    }
}

/** Файловый кэш срезов: `<dir>/<providerKey>.json` (device-protected storage). */
class FileModelsDevCache(private val dir: File) : ModelsDevCache {

    override suspend fun read(providerKey: String): ModelsDevSnapshot? {
        val file = fileFor(providerKey)
        if (!file.isFile) return null
        return runCatching {
            ProviderJson.decodeFromString(ModelsDevSnapshot.serializer(), file.readText())
        }.getOrNull()
    }

    override suspend fun write(providerKey: String, snapshot: ModelsDevSnapshot) {
        runCatching {
            dir.mkdirs()
            fileFor(providerKey).writeText(
                ProviderJson.encodeToString(ModelsDevSnapshot.serializer(), snapshot),
            )
        }
    }

    private fun fileFor(providerKey: String): File = File(dir, "$providerKey.json")
}
