package ru.outsideproarts.oassist.core.provider.modelsdev

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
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
    private var index: ModelsDevIndexSnapshot? = null

    /**
     * Ключи провайдеров, отсутствовавшие в каталоге: повторные lookup не ходят
     * в сеть и не подавляют обновление других срезов. Ключ → момент проверки:
     * после TTL отсутствие перепроверяется (провайдер мог появиться).
     */
    private val missingKeys = mutableMapOf<String, Long>()
    private var rootCache: Pair<Long, JsonObject>? = null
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
        return snapshot.fileSupportIgnoringCase(modelId).second
    }

    /**
     * Запись каталога для произвольного профиля (эндпоинт + id модели) —
     * advisory для «Своего провайдера» и прямых провайдеров. Цепочка точности:
     * 1. хост эндпоинта → провайдер каталога (известные хосты прямых API, затем
     *    его поле `api`) → имя модели в его срезе;
     * 2. `vendor/name` → срез `vendor`, имя `name`;
     * 3. bare-имя → согласованный факт по всем срезам каталога.
     * Сопоставление имён — без учёта регистра (срезы различают регистр id).
     * Первая НАЙДЕННАЯ запись решает: запись есть, а данных нет — молчим,
     * дальше не гадаем. null — модель не найдена либо данных нет.
     */
    suspend fun fileSupportForEndpoint(baseUrl: String, modelId: String): ModelFileSupport? {
        // 1. Хост эндпоинта → провайдер каталога → имя модели в его срезе.
        providerKeyForHost(baseUrl)?.let { key ->
            val snapshot = snapshotFor(key) ?: return@let
            val (known, support) = snapshot.fileSupportIgnoringCase(modelId)
            if (known) return support
        }
        // 2. `vendor/name` → срез вендора; пустые части — не гадаем. Слэшное
        // имя специфично для вендора: не найдено — цепочка кончена, тёзки из
        // других срезов не подставляем.
        if ('/' in modelId) {
            val vendor = modelId.substringBefore('/').lowercase()
            val name = modelId.substringAfter('/')
            if (vendor.isBlank() || name.isBlank()) return null
            val snapshot = snapshotFor(vendor) ?: return null
            return snapshot.fileSupportIgnoringCase(name).second
        }
        // 3. Bare-имя → консенсус по каталогу; расхождения срезов — молчим.
        val index = indexSnapshot() ?: return null
        val normalized = modelId.lowercase()
        if (normalized in index.conflictedModelIds) return null
        return index.supportByModelId[normalized]
    }

    /** Ключ провайдера каталога по хосту эндпоинта: известные хосты, затем `api`-поле каталога. */
    private suspend fun providerKeyForHost(baseUrl: String): String? {
        val host = runCatching { java.net.URI(baseUrl).host?.lowercase() }.getOrNull() ?: return null
        if (host.isBlank()) return null
        return KNOWN_PROVIDER_HOSTS[host] ?: indexSnapshot()?.providerKeyByHost?.get(host)
    }

    suspend fun snapshotFor(providerKey: String): ModelsDevSnapshot? = mutex.withLock {
        val cached = memory[providerKey] ?: cache.read(providerKey)
        if (cached != null && now() - cached.updatedAtEpochMs < TTL_MS) {
            memory[providerKey] = cached
            return@withLock cached
        }
        // Ключа нет в каталоге: без сети и без backoff — отсутствие ключа не
        // сбой и не должно подавлять обновление других срезов и индекса.
        // После TTL отсутствие перепроверяется заново.
        val missingAt = missingKeys[providerKey]
        if (missingAt != null) {
            if (now() - missingAt < TTL_MS) return@withLock cached?.also { memory[providerKey] = it }
            missingKeys.remove(providerKey)
        }
        val failedAt = lastFailureAtMs
        if (failedAt != null && now() - failedAt < FAILURE_BACKOFF_MS) {
            return@withLock cached?.also { memory[providerKey] = it }
        }
        val root = fetchRoot()
        if (root == null) {
            // Сетевой сбой либо кривое тело — оба «каталог недоступен».
            lastFailureAtMs = now()
            return@withLock cached?.also { memory[providerKey] = it }
        }
        val slice = extractSlice(root, providerKey)
        if (slice == null) {
            missingKeys[providerKey] = now()
            return@withLock cached?.also { memory[providerKey] = it }
        }
        // Тот же корень api.json — обновляем и глобальный индекс, если он протух.
        refreshIndexLocked(root)
        val fetched = ModelsDevSnapshot(
            updatedAtEpochMs = now(),
            npmByModelId = slice.npmByModelId,
            nameByModelId = slice.nameByModelId,
            attachmentByModelId = slice.attachmentByModelId,
            modalitiesByModelId = slice.modalitiesByModelId,
        )
        cache.write(providerKey, fetched)
        memory[providerKey] = fetched
        fetched
    }

    /**
     * Свежий корень `api.json`: короткий кэш тела гасит повторные скачивания
     * внутри одного lookup (срез и индекс строятся из одного fetch). null —
     * сетевой сбой, не-2xx, кривое или пустое тело: все случаи «каталог
     * недоступен» (stale остаётся), а не «провайдера нет».
     */
    private suspend fun fetchRoot(): JsonObject? {
        rootCache?.let { (at, root) ->
            if (now() - at < BODY_CACHE_MS) return root
            rootCache = null // протухший кэш не удерживает дерево api.json в памяти
        }
        val body = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
            runCatching {
                val response = http.get(API_URL)
                response.bodyAsText().takeIf { response.status.isSuccess() }
            }.getOrNull()
        }?.takeIf { it.isNotBlank() } ?: return null
        val root = runCatching { ProviderJson.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        // Пустой объект (ни одного провайдера) — не каталог: не подменяем
        // непустой stale «свежими» пустыми данными.
        if (root.values.none { it is JsonObject }) return null
        rootCache = now() to root
        // Свежий каталог — отсутствие ключей проверяем заново.
        missingKeys.clear()
        return root
    }

    /** Строит глобальный индекс из уже полученного корня; вызывается под захватом [mutex]. */
    private suspend fun refreshIndexLocked(root: JsonObject) {
        val cached = index ?: cache.readIndex()
        if (cached != null && now() - cached.updatedAtEpochMs < TTL_MS) {
            index = cached
            return
        }
        val built = extractIndex(root).copy(updatedAtEpochMs = now())
        cache.writeIndex(built)
        index = built
    }

    /**
     * Глобальный индекс каталога (хосты эндпоинтов, консенсус bare-имён).
     * Протухший — обновляется тем же api.json, что и срезы; при отказе сети
     * или кривом теле — stale-индекс либо null (lookup молчит).
     */
    private suspend fun indexSnapshot(): ModelsDevIndexSnapshot? = mutex.withLock {
        val cached = index ?: cache.readIndex()
        if (cached != null && now() - cached.updatedAtEpochMs < TTL_MS) {
            index = cached
            return@withLock cached
        }
        val failedAt = lastFailureAtMs
        if (failedAt != null && now() - failedAt < FAILURE_BACKOFF_MS) {
            return@withLock cached?.also { index = it }
        }
        val root = fetchRoot()
        if (root == null) {
            lastFailureAtMs = now()
            return@withLock cached?.also { index = it }
        }
        val built = extractIndex(root).copy(updatedAtEpochMs = now())
        cache.writeIndex(built)
        index = built
        built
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
         * Сколько живёт кэш тела api.json: срез и индекс одного lookup строятся
         * из одного скачивания, а не из двух одинаковых.
         */
        const val BODY_CACHE_MS = 5 * 60 * 1000L

        /**
         * Чистое извлечение среза провайдера из тела `api.json`:
         * `.<providerKey>.models.<id>.provider.npm`, `.name`, `.attachment` и
         * `.modalities.input`. Кривой JSON и кривые типы узлов/полей — данные
         * молча пропускаются («нет данных»), исключения не выходят: каталог
         * не должен блокировать маршрутизацию протокола и запросы.
         */
        internal fun extractSlice(body: String, providerKey: String): CatalogSlice? {
            val root = runCatching { ProviderJson.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
            return extractSlice(root, providerKey)
        }

        private fun extractSlice(root: JsonObject, providerKey: String): CatalogSlice? {
            // Ключи каталога сравниваются без учёта регистра — как и в lookup.
            val provider = root.entries.firstOrNull { it.key.equals(providerKey, ignoreCase = true) }
                ?.value as? JsonObject ?: return null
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

        /**
         * Глобальный индекс из тела `api.json`: хосты эндпоинтов провайдеров
         * (их поле `api`) и согласованная поддержка входа по bare-именам моделей
         * (id без `/` — агрегаторные `vendor/name` решает срез вендора).
         * Расхождения срезов по одной модели — в `conflictedModelIds`: для них
         * lookup молчит. Фактов у модели нет — записи не создаются.
         */
        internal fun extractIndex(body: String): ModelsDevIndexSnapshot {
            val root = runCatching { ProviderJson.parseToJsonElement(body).jsonObject }.getOrNull()
                ?: return ModelsDevIndexSnapshot()
            return extractIndex(root)
        }

        private fun extractIndex(root: JsonObject): ModelsDevIndexSnapshot {
            val hosts = mutableMapOf<String, String>()
            val support = mutableMapOf<String, ModelFileSupport>()
            val conflicted = mutableSetOf<String>()
            for ((providerKey, value) in root) {
                val provider = value as? JsonObject ?: continue
                val api = (provider["api"] as? JsonPrimitive)?.content
                if (!api.isNullOrBlank()) {
                    val host = runCatching { java.net.URI(api).host?.lowercase() }.getOrNull()
                    // Совпадение хоста у двух провайдеров детерминированно:
                    // побеждает последний по порядку ключей JSON.
                    if (!host.isNullOrBlank()) hosts[host] = providerKey
                }
                val models = provider["models"] as? JsonObject ?: continue
                for ((id, raw) in models) {
                    val model = raw as? JsonObject ?: continue
                    val normalized = id.lowercase()
                    if ('/' in normalized || normalized in conflicted) continue
                    val attachment = (model["attachment"] as? JsonPrimitive)?.booleanOrNull
                    val input = (model["modalities"] as? JsonObject)?.get("input") as? JsonArray
                    val inputSet = input.orEmpty()
                        .mapNotNull { runCatching { (it as? JsonPrimitive)?.content }.getOrNull() }
                        .toSet()
                    if (attachment == null && inputSet.isEmpty()) continue
                    val fact = ModelFileSupport(attachment = attachment, inputModalities = inputSet)
                    val existing = support[normalized]
                    when {
                        existing == null -> support[normalized] = fact
                        existing != fact -> {
                            support.remove(normalized)
                            conflicted += normalized
                        }
                    }
                }
            }
            return ModelsDevIndexSnapshot(
                providerKeyByHost = hosts,
                supportByModelId = support,
                conflictedModelIds = conflicted,
            )
        }
    }
}

/**
 * Факты модели из среза каталога: (запись найдена, заявленная поддержка входа).
 * Идентификаторы сравниваются без учёта регистра — срезы провайдеров хранят
 * их в разных регистрах (`Beam-…` против `beam-…`). Найденная запись без
 * данных о входе — null-поддержка: это «нет данных», не «нет поддержки».
 * Тёзки одного среза (ключи разных регистров) с разными фактами — молчим,
 * как и конфликт срезов в индексе.
 */
private fun ModelsDevSnapshot.fileSupportIgnoringCase(modelId: String): Pair<Boolean, ModelFileSupport?> {
    val keys = (attachmentByModelId.keys + modalitiesByModelId.keys + npmByModelId.keys + nameByModelId.keys)
        .filter { it.equals(modelId, ignoreCase = true) }
    if (keys.isEmpty()) return false to null
    val facts = keys.mapTo(mutableSetOf()) { key ->
        val attachment = attachmentByModelId[key]
        val modalities = modalitiesByModelId[key].orEmpty()
        ModelFileSupport(attachment = attachment, inputModalities = modalities)
    }.filterNot { it.attachment == null && it.inputModalities.isEmpty() }
    return true to when (facts.size) {
        1 -> facts.first()
        else -> null
    }
}

/**
 * Хосты прямых API, чьи записи каталога models.dev не имеют поля `api`
 * (проверено по api.json: openai, anthropic, google, xai, mistral, groq,
 * cerebras) — сопоставление для «Своего провайдера» с прямым baseUrl.
 */
private val KNOWN_PROVIDER_HOSTS: Map<String, String> = mapOf(
    "api.openai.com" to "openai",
    "api.anthropic.com" to "anthropic",
    "generativelanguage.googleapis.com" to "google",
    "api.x.ai" to "xai",
    "api.mistral.ai" to "mistral",
    "api.groq.com" to "groq",
    "api.cerebras.ai" to "cerebras",
)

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

    override suspend fun readIndex(): ModelsDevIndexSnapshot? {
        val file = File(dir, INDEX_FILE)
        if (!file.isFile) return null
        return runCatching {
            ProviderJson.decodeFromString(ModelsDevIndexSnapshot.serializer(), file.readText())
        }.getOrNull()
    }

    override suspend fun writeIndex(snapshot: ModelsDevIndexSnapshot) {
        runCatching {
            dir.mkdirs()
            File(dir, INDEX_FILE).writeText(
                ProviderJson.encodeToString(ModelsDevIndexSnapshot.serializer(), snapshot),
            )
        }
    }

    private fun fileFor(providerKey: String): File = File(dir, "$providerKey.json")

    private companion object {
        const val INDEX_FILE = "catalog-index.json"
    }
}
