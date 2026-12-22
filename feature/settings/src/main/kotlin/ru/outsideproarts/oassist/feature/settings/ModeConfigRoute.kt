package ru.outsideproarts.oassist.feature.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import ru.outsideproarts.oassist.core.agent.AgentFactory
import ru.outsideproarts.oassist.core.data.provider.ProvidersHandle
import ru.outsideproarts.oassist.core.model.AssistMode
import ru.outsideproarts.oassist.core.model.ModeConfig
import ru.outsideproarts.oassist.core.model.ModelCapability
import ru.outsideproarts.oassist.core.model.ModelProtocol
import ru.outsideproarts.oassist.core.model.ProviderProfile
import ru.outsideproarts.oassist.core.provider.ProviderError
import ru.outsideproarts.oassist.core.speech.SpeechHandle

/**
 * Обвязка «Настроек режима» ([ModeConfigScreen]) поверх общих слоёв: провайдеры
 * и конфиги режимов — [ProvidersHandle], клиент модели и дефолтный промпт —
 * [AgentFactory], каталоги озвучки — [SpeechHandle]. Используется и маршрутом
 * `mode_config/{mode}` в MainActivity, и окном шаринга (там нет NavHost).
 */
@Composable
fun ModeConfigRoute(
    mode: AssistMode,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val screenScope = rememberCoroutineScope()
    val providersRepo = ProvidersHandle.get()
    // null — конфиги ещё грузятся: экран не синхронизирует поля формы
    // и не затирает ввод при догрузке/восстановлении.
    val modeConfigs by (providersRepo?.observeModeConfigs() ?: flowOf(emptyList<ModeConfig>()))
        .collectAsStateWithLifecycle(initialValue = null as List<ModeConfig>?)
    val providers by (providersRepo?.observeProviders() ?: flowOf(emptyList<ProviderProfile>()))
        .collectAsStateWithLifecycle(initialValue = emptyList<ProviderProfile>())
    val config = modeConfigs?.let { configs ->
        configs.find { it.mode == mode } ?: ModeConfig.default(mode)
    }
    val catalog = remember {
        ModeCatalogController(
            screenScope,
            load = { id -> providersRepo?.modelsForSelection(id) ?: emptyList() },
        )
    }
    DisposableEffect(catalog) { onDispose { catalog.close() } }

    ModeConfigScreen(
        mode = mode,
        config = config,
        providers = providers,
        models = catalog.models,
        isLoadingModels = catalog.isLoading,
        loadDefaultPrompt = {
            // Деградация без падения: фабрика может быть не зарегистрирована
            // (юнит-тесты, превью) — поле просто не предзаполнится.
            runCatching { AgentFactory.get().defaultPromptText(mode) }.getOrDefault("")
        },
        onSave = { updated ->
            screenScope.launch {
                providersRepo?.setModeConfig(updated)
                onBack()
            }
        },
        onRefreshModels = { providerId ->
            catalog.refresh(providerId, operation = {
                val profile = providers.find { it.id == providerId }
                    ?: throw CatalogProviderMissing()
                val fetched = AgentFactory.get().modelClientFor(profile).fetchModels()
                providersRepo?.refreshModelCatalog(profile, fetched)
                fetched
            }, onSuccess = { fetched ->
                showToast(context, R.string.models_refresh_success, fetched.size)
            }, onFailure = { e ->
                if (e is CatalogProviderMissing) {
                    showToast(context, R.string.models_provider_not_found)
                } else {
                    val message = ProviderError.from(e).userMessage(context)
                    showToast(context, R.string.models_refresh_error, message, duration = android.widget.Toast.LENGTH_LONG)
                }
            })
        },
        onModelPicked = { providerId ->
            // Тихое обновление листинга при выборе модели: факты модели
            // (модальности, пути API) обязаны быть свежими, успех не озвучивается.
            catalog.refresh(providerId, operation = {
                val profile = providers.find { it.id == providerId }
                    ?: throw CatalogProviderMissing()
                val fetched = AgentFactory.get().modelClientFor(profile).fetchModels()
                providersRepo?.refreshModelCatalog(profile, fetched)
                fetched
            }, onSuccess = {}, onFailure = { e ->
                if (e !is CatalogProviderMissing) {
                    showToast(context, R.string.models_refresh_error, ProviderError.from(e).userMessage(context))
                }
            })
        },
        onProviderSelected = { catalog.select(it) },
        isProbing = catalog.isProbing,
        onProbeModel = { providerId, modelId ->
            var hasTools = false
            catalog.probe(providerId, operation = {
                val profile = providers.find { it.id == providerId }
                    ?: throw CatalogProviderMissing()
                val caps = AgentFactory.get().modelClientFor(profile).probeCapabilities(modelId)
                providersRepo?.updateModelCapabilities(providerId, modelId, caps)
                hasTools = ModelCapability.TOOLS in caps
                providersRepo?.modelsForSelection(providerId) ?: emptyList()
            }, onSuccess = {
                showToast(context, if (hasTools) R.string.models_probe_tools else R.string.models_probe_no_tools)
            }, onFailure = { e ->
                if (e is CatalogProviderMissing) {
                    showToast(context, R.string.models_provider_not_found)
                } else {
                    val message = ProviderError.from(e).userMessage(context)
                    showToast(context, R.string.models_refresh_error, message, duration = android.widget.Toast.LENGTH_LONG)
                }
            })
        },
        onSaveCapabilities = { providerId, modelId, caps ->
            catalog.update(providerId, onFailure = {
                showToast(context, R.string.models_save_error, duration = android.widget.Toast.LENGTH_LONG)
            }) {
                providersRepo?.updateModelCapabilities(providerId, modelId, caps)
                providersRepo?.modelsForSelection(providerId) ?: emptyList()
            }
        },
        onSaveProtocol = { providerId, modelId, protocol: ModelProtocol? ->
            catalog.update(providerId, onFailure = {
                showToast(context, R.string.models_save_error, duration = android.widget.Toast.LENGTH_LONG)
            }) {
                providersRepo?.updateModelProtocol(providerId, modelId, protocol)
                providersRepo?.modelsForSelection(providerId) ?: emptyList()
            }
        },
        loadVoices = { pkg -> SpeechHandle.get()?.availableVoices(pkg) ?: emptyList() },
        loadEngines = { SpeechHandle.get()?.availableEngines() ?: emptyList() },
        loadRecognitionServices = { SpeechHandle.get()?.availableRecognitionServices() ?: emptyList() },
        onBack = onBack,
    )
}

/**
 * Одноразовый тост из обработчика события. Строка резолвится через
 * [android.content.Context.getString] в момент события (а не при композиции),
 * поэтому хелпер — вне @Composable: так не срабатывает
 * `LocalContextGetResourceValueCall` и текст всегда в актуальной локали.
 */
private fun showToast(
    context: android.content.Context,
    resId: Int,
    vararg args: Any,
    duration: Int = android.widget.Toast.LENGTH_SHORT,
) {
    android.widget.Toast.makeText(context, context.getString(resId, *args), duration).show()
}
