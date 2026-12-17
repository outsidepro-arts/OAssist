package ru.outsideproarts.oassist.core.provider.opencode

import ru.outsideproarts.oassist.core.model.ModelProtocol

/**
 * Резолв проводного протокола модели для агрегаторов (OpenCode Zen/Go и им
 * подобные): один список моделей обслуживается разными эндпоинтами.
 *
 * Цепочка: ручной override пользователя → маркер каталога (`provider.npm`
 * из models.dev, см. `ModelsDevCatalog`) → эвристика по id → chat/completions.
 * Заявленные провайдером пути API модели ([resolve.catalogEndpoints], его
 * листинг моделей) ограничивают выбор снизу: провайдер обслуживает модель
 * только своими путями, и `vendor/model` вроде `google/gemini-*` на
 * OpenAI-совместимом шлюзе обязан уйти в chat/completions, а не в гемини-путь.
 */
object ProtocolResolution {

    /**
     * Полный резолв модели. [override] — ручной выбор из UI (каталог),
     * [catalogNpm] — `provider.npm` этой модели из models.dev (null — нет данных),
     * [catalogEndpoints] — заявленные провайдером пути API модели (null — не
     * сообщил; неизвестные пути ограничения не вводят).
     */
    fun resolve(
        modelId: String,
        override: ModelProtocol?,
        catalogNpm: String?,
        catalogEndpoints: List<String>? = null,
    ): ModelProtocol {
        override?.let { return it }
        val allowed = catalogEndpoints
            ?.mapNotNull(::protocolForEndpoint)
            ?.toSet()
            ?.takeIf { it.isNotEmpty() }
        catalogNpm?.let { npm ->
            npmToProtocol(npm)?.let { protocol ->
                if (allowed == null || protocol in allowed) return protocol
            }
        }
        val guess = heuristic(modelId)
        if (allowed == null || guess in allowed) return guess
        // Эвристика вне заявленных путей — самый универсальный из заявленных
        // (chat/completions обслуживают почти все шлюзы).
        return listOf(
            ModelProtocol.OPENAI_COMPLETIONS,
            ModelProtocol.OPENAI_RESPONSES,
            ModelProtocol.ANTHROPIC_MESSAGES,
            ModelProtocol.GEMINI_GENERATE,
        ).first { it in allowed }
    }

    /** Проводной протокол заявленного пути API; null — путь не из наших проводов. */
    private fun protocolForEndpoint(path: String): ModelProtocol? {
        val normalized = path.lowercase()
        return when {
            "generatecontent" in normalized -> ModelProtocol.GEMINI_GENERATE
            "chat/completions" in normalized -> ModelProtocol.OPENAI_COMPLETIONS
            "messages" in normalized -> ModelProtocol.ANTHROPIC_MESSAGES
            "responses" in normalized -> ModelProtocol.OPENAI_RESPONSES
            else -> null
        }
    }

    /**
     * Маппинг AI SDK-пакета models.dev на проводной протокол.
     * `@ai-sdk/mistral` — провод chat/completions (Mistral-совместимый);
     * неизвестный пакет — null (дальше по цепочке).
     */
    fun npmToProtocol(npm: String): ModelProtocol? = when (npm) {
        "@ai-sdk/openai" -> ModelProtocol.OPENAI_RESPONSES
        "@ai-sdk/anthropic" -> ModelProtocol.ANTHROPIC_MESSAGES
        "@ai-sdk/google" -> ModelProtocol.GEMINI_GENERATE
        "@ai-sdk/openai-compatible", "@ai-sdk/mistral" -> ModelProtocol.OPENAI_COMPLETIONS
        else -> null
    }

    /**
     * Эвристика по id — только для однозначных семейств:
     * `claude*` → messages, `gemini*` → gemini, `gpt*`/`grok*`/`muse*` → responses.
     * Имена агрегаторов вида `vendor/model` (Polza, OpenRouter) разбираются по
     * полному id и последнему сегменту: и `claude/sonnet-4`, и
     * `google/gemini-*`, и `openrouter/openai/gpt-*` находят своё семейство.
     * Смешанные семейства (qwen: max → completions, flash → messages; minimax:
     * Zen → completions, Go → messages) честно уходят в chat/completions —
     * дефолт `@ai-sdk/openai-compatible` на уровне провайдера models.dev;
     * остальное покрывают каталог и ручной override.
     */
    fun heuristic(modelId: String): ModelProtocol {
        val lower = modelId.lowercase()
        val candidates = listOf(lower, lower.substringAfterLast('/'))
        return candidates.firstNotNullOfOrNull { id ->
            when {
                id.startsWith("claude") -> ModelProtocol.ANTHROPIC_MESSAGES
                id.startsWith("gemini") -> ModelProtocol.GEMINI_GENERATE
                id.startsWith("gpt") || id.startsWith("grok") || id.startsWith("muse") ->
                    ModelProtocol.OPENAI_RESPONSES
                else -> null
            }
        } ?: ModelProtocol.OPENAI_COMPLETIONS
    }
}
