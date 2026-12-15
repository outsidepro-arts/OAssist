package ru.outsideproarts.oassist.core.data.provider

/**
 * Мост к [ProviderRepository] для `feature:*` без зависимости от `app` (как
 * `ChatHandle`): регистрация в `AppGraph`, получение — `get()`. Null — слой
 * данных не поднят (юнит-тесты, ранний старт) — вызывающие деградируют без
 * настройки, не падают.
 */
object ProvidersHandle {
    @Volatile
    private var repository: ProviderRepository? = null

    fun register(repository: ProviderRepository) {
        this.repository = repository
    }

    fun get(): ProviderRepository? = repository
}
