package ru.outsideproarts.oassist.core.model

import kotlinx.serialization.Serializable

/** Provenance label for data supplied to a model. No value represents an instruction role. */
@Serializable
enum class ContextSource {
    MEMORY,
    SCREEN,
    SHARED_CONTENT,
    /**
     * Время текущего запроса. Данные хода, а не system prompt: волатильное
     * значение в начале запроса сбрасывало бы prompt cache провайдера между
     * ходами (см. PromptRenderer).
     */
    CURRENT_TIME,
    UNKNOWN_HISTORY,
}

/** Untrusted contextual data, kept separate from owner-authored instructions. */
@Serializable
data class ContextData(
    val source: ContextSource,
    val text: String,
)

/** Current user request and explicitly attached contextual data. */
@Serializable
data class ModelUserInput(
    val requestText: String,
    val context: List<ContextData> = emptyList(),
)
