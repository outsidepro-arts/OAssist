package ru.outsideproarts.oassist.core.provider.modelsdev

import kotlinx.serialization.Serializable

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

/** Персистентный кэш срезов models.dev по ключу провайдера (напр. `opencode`). */
interface ModelsDevCache {
    suspend fun read(providerKey: String): ModelsDevSnapshot?
    suspend fun write(providerKey: String, snapshot: ModelsDevSnapshot)
}
