package ru.outsideproarts.oassist.core.provider.modelsdev

import kotlinx.serialization.Serializable
import ru.outsideproarts.oassist.core.provider.ModelFileSupport

/**
 * Извлечённый срез каталога models.dev для одного провайдера: маршрутизация
 * протокола по `provider.npm`, читаемые имена моделей и заявленная моделью
 * поддержка входных модальностей/файлов (advisory — см. `ModelFileSupport`).
 * Поля с дефолтами переживают старые снапшоты кэша без новых данных.
 */
@Serializable
data class ModelsDevSnapshot(
    val updatedAtEpochMs: Long = 0L,
    /** id модели → `provider.npm` (AI SDK-пакет, см. `ProtocolResolution.npmToProtocol`). */
    val npmByModelId: Map<String, String> = emptyMap(),
    /** id модели → человекочитаемое имя (для label в пикере). */
    val nameByModelId: Map<String, String> = emptyMap(),
    /** id модели → флаг `attachment` каталога (заявленная поддержка файловых вложений). */
    val attachmentByModelId: Map<String, Boolean> = emptyMap(),
    /** id модели → `modalities.input` каталога (`text`/`image`/`pdf`/`video`/`audio`). */
    val modalitiesByModelId: Map<String, Set<String>> = emptyMap(),
)

/**
 * Глобальный индекс каталога models.dev (по всем провайдерам api.json):
 * сопоставление произвольных профилей с записями каталога (см.
 * `ModelsDevCatalog.fileSupportForEndpoint`). Идентификаторы моделей в разных
 * срезах различаются регистром — все ключи в нижнем регистре.
 */
@Serializable
data class ModelsDevIndexSnapshot(
    val updatedAtEpochMs: Long = 0L,
    /** хост эндпоинта (lowercase) → ключ провайдера каталога (из поля `api`). */
    val providerKeyByHost: Map<String, String> = emptyMap(),
    /** bare-имя модели (lowercase) → согласованная поддержка входа по срезам. */
    val supportByModelId: Map<String, ModelFileSupport> = emptyMap(),
    /**
     * bare-имена, по которым срезы каталога расходятся в поддержке входа:
     * для них молчим (не выдаём предположения за факты).
     */
    val conflictedModelIds: Set<String> = emptySet(),
)

/** Персистентный кэш срезов models.dev по ключу провайдера (напр. `opencode`). */
interface ModelsDevCache {
    suspend fun read(providerKey: String): ModelsDevSnapshot?
    suspend fun write(providerKey: String, snapshot: ModelsDevSnapshot)

    /** Глобальный индекс каталога; дефолт — без индекса (lookup по хосту/имени молчит). */
    suspend fun readIndex(): ModelsDevIndexSnapshot? = null
    suspend fun writeIndex(snapshot: ModelsDevIndexSnapshot) {}
}
