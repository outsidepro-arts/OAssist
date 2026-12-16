package ru.outsideproarts.oassist.core.speech

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withTimeoutOrNull
import ru.outsideproarts.oassist.core.model.OAssistLog
import ru.outsideproarts.oassist.core.model.SpeechOutputChannel
import ru.outsideproarts.oassist.core.model.TtsConfig
import java.util.Locale

/** Голос движка для выбора в UI. Чистые данные, без Android-зависимостей. */
data class VoiceInfo(
    val name: String,
    val localeTag: String,
    /** Пакет движка-владельца (имена голосов уникальны только внутри движка). */
    val enginePackage: String? = null,
    val quality: Int = 0,
    val requiresNetwork: Boolean = false,
)

/** Установленный в системе синтезатор речи (`TextToSpeech.getEngines`). */
data class TtsEngineInfo(
    val packageName: String,
    val label: String,
    val isDefault: Boolean = false,
)

/** Distinct-сортированные теги локалей голосов — дропдаун языков в UI. */
fun voiceLanguageTags(voices: List<VoiceInfo>): List<String> =
    voices.map { it.localeTag }.distinct().sorted()

/**
 * Язык выбора синтеза для отображения и фильтра голосов: локаль выбранного
 * голоса (выбранный голос всегда несёт свой язык), иначе сохранённый выбор,
 * иначе пусто — язык не выбран и не выдумывается за пользователя.
 */
fun selectedVoiceLanguage(voices: List<VoiceInfo>, voiceName: String?, storedLocale: String?): String =
    voices.find { it.name == voiceName }?.localeTag ?: storedLocale.orEmpty()

/**
 * Озвучка ответов агента. Канал — [SpeechOutputChannel] из `core/model`
 * (единый с настройками и документацией; локального дубликата больше нет).
 *
 * Контракт каналов:
 * - `OFF` — молча;
 * - `SYSTEM_TTS` — Android TextToSpeech, фразы в `QUEUE_ADD` (очередь движка);
 * - `SCREEN_READER` — без звука: готовый текст ответа подаётся целиком одним
 *   анонсом в [screenReader] (очередь `TYPE_ANNOUNCEMENT` через
 *   `View.announceForAccessibility`, читает сам TalkBack — аналог TeamTalk
 *   `TTSENGINE_QTANNOUNCEMENT`); текст не делится на порции — иначе TalkBack
 *   читает ответ отдельными кусками с паузами;
 * - `ONLINE_TTS` — отложен: фраза пропускается с логом, очередь не рвётся.
 *
 * Все методы неблокирующие (`speak` — один вызов TTS / постановка в очередь
 * анонсов), `runBlocking` здесь запрещён. Смена канала через сеттер [channel]
 * очередь не теряет: уже поставленные в TTS фразы договариваются, новые идут
 * в новый канал (очередь анонсов при смене канала сбрасывается).
 */
class SpeechOutput(
    private val context: Context,
    screenReaderSpeaker: ScreenReaderSpeaker? = null,
) {

    /**
     * Смена канала без потери очереди (см. контракт выше): уже поставленные
     * в TTS фразы договариваются, новые идут в новый канал.
     */
    var channel: SpeechOutputChannel = SpeechOutputChannel.SYSTEM_TTS
        set(value) {
            if (field == value) return
            stop()
            field = value
            if (value == SpeechOutputChannel.SYSTEM_TTS) ensureTts()
        }

    var locale: Locale = Locale.forLanguageTag(DEFAULT_LOCALE_TAG)
    /** Скорость речи (0.5–2.0). Применяется к движку сразу и при его инициализации. */
    var rate: Float = 1f
    /** Тон речи (0.5–2.0). Применяется к движку сразу и при его инициализации. */
    var pitch: Float = 1f
    /** Громкость фраз (0–1, KEY_PARAM_VOLUME на фразу; часть движков игнорирует). */
    var volume: Float = 1f
    /** Имя голоса в скоупе [enginePackage], null — голос по умолчанию. */
    var voiceName: String? = null
    /**
     * Пакет синтезатора (`getEngines`), null — системный по умолчанию.
     * Смена пересоздаёт инстанс (setEngineByPackageName deprecated) —
     * редкая операция (сохранение настроек/смена режима), задержка допустима.
     */
    var enginePackage: String? = null
        private set

    private var tts: TextToSpeech? = null
    private var boundEngine: String? = null
    private val ready = MutableStateFlow(false)

    private val pendingLock = Any()
    private val pendingUtterances = mutableSetOf<String>()
    private val ttsReceipts = SpeechCompletionTracker()
    private val utteranceReceipts = mutableMapOf<String, CompletableDeferred<Unit>>()
    private val _speaking = MutableStateFlow(false)

    /**
     * Диктор скринридера: якорь-View ставит хост через [setScreenReaderView]
     * (decorView Activity / окно оверлея); без якоря анонсы глотаются.
     */
    private val screenReader = screenReaderSpeaker ?: ScreenReaderSpeaker()
    private val combineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /**
     * true, пока не договорено: очередь TTS непуста ИЛИ очередь анонсов
     * скринридера непуста (гейт автопродолжения диалога ждёт обоих).
     */
    val speaking: kotlinx.coroutines.flow.StateFlow<Boolean> =
        combine(_speaking, screenReader.speaking) { tts, sr -> tts || sr }
            .stateIn(combineScope, SharingStarted.Eagerly, false)

    private val speechAudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    /**
     * Ducking чужого звука на время озвучки: MAY_DUCK и БЕЗ willPauseWhenDucked — плееры
     * только убавляются (стандартный auto-duck), не встают на паузу.
     * setForceDucking здесь не работает: система чествует его только для
     * USAGE_ASSISTANCE_ACCESSIBILITY из accessibility-сервиса.
     */
    private val focusRequest: AudioFocusRequest by lazy {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(speechAudioAttributes)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener { }
            .build()
    }

    private val focusWindow = TtsFocusWindow(
        requestFocus = {
            runCatching {
                context.getSystemService(AudioManager::class.java)?.requestAudioFocus(focusRequest)
            }
        },
        abandonFocus = {
            runCatching {
                context.getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(focusRequest)
            }
        },
    )

    private val utteranceListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit
        override fun onDone(utteranceId: String?) {
            utteranceFinished(utteranceId)
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) {
            utteranceFinished(utteranceId)
        }

        override fun onError(utteranceId: String?, errorCode: Int) {
            utteranceFinished(utteranceId)
        }

        override fun onStop(utteranceId: String?, interrupted: Boolean) {
            utteranceFinished(utteranceId)
        }
    }

    private fun utteranceFinished(utteranceId: String?) {
        if (utteranceId == null) return
        synchronized(pendingLock) {
            if (pendingUtterances.remove(utteranceId)) {
                utteranceReceipts.remove(utteranceId)?.let(ttsReceipts::complete)
                focusWindow.onUtteranceFinished()
                if (pendingUtterances.isEmpty()) _speaking.value = false
            }
        }
    }

    private fun utteranceStarted(utteranceId: String) {
        synchronized(pendingLock) {
            pendingUtterances.add(utteranceId)
            utteranceReceipts[utteranceId] = ttsReceipts.register()
            _speaking.value = true
            focusWindow.onUtteranceStarted()
        }
    }

    private fun resetUtterances() {
        synchronized(pendingLock) {
            pendingUtterances.clear()
            utteranceReceipts.clear()
            ttsReceipts.completeAll()
            _speaking.value = false
            focusWindow.reset()
        }
    }

    fun init() {
        ensureTts()
    }

    /**
     * Применить конфиг озвучки режима целиком: канал + движок + тембр + голос.
     * Уже поставленные в TTS фразы договариваются (см. сеттер [channel]).
     */
    fun applyConfig(config: TtsConfig) {
        val wantedEngine = config.enginePackage?.takeIf { it.isNotBlank() && isKnownEngine(it) }
        if (wantedEngine != enginePackage) {
            enginePackage = wantedEngine
            restartTts()
        }
        channel = config.channel
        rate = config.rate.coerceIn(TtsConfig.MIN_RATE, TtsConfig.MAX_RATE)
        pitch = config.pitch.coerceIn(TtsConfig.MIN_PITCH, TtsConfig.MAX_PITCH)
        volume = config.volume.coerceIn(TtsConfig.MIN_VOLUME, TtsConfig.MAX_VOLUME)
        voiceName = config.voiceName?.takeIf { it.isNotBlank() }
        // Язык — для голоса по умолчанию; выбранный голос несёт свою локаль сам.
        locale = config.voiceLocale?.takeIf { it.isNotBlank() }
            ?.let { Locale.forLanguageTag(it) }
            ?: Locale.forLanguageTag(DEFAULT_LOCALE_TAG)
        applyEngineParams()
    }

    /** Все установленные синтезаторы: дефолт первым, дальше по имени. */
    suspend fun availableEngines(timeoutMs: Long = 5_000L): List<TtsEngineInfo> {
        val live = tts
        if (live != null && ready.value) return readEngines(live)
        ensureTts()
        val ok = withTimeoutOrNull(timeoutMs) { ready.first { it } } ?: false
        if (ok) {
            tts?.let { return readEngines(it) }
        }
        // Живого инстанса нет (канал не TTS) — временный на дефолтном движке.
        return withTempEngine(null, timeoutMs) { readEngines(it) } ?: emptyList()
    }

    private fun readEngines(engine: TextToSpeech): List<TtsEngineInfo> =
        runCatching {
            val defaultPkg = runCatching {
                android.provider.Settings.Secure.getString(
                    context.contentResolver,
                    android.provider.Settings.Secure.TTS_DEFAULT_SYNTH,
                )
            }.getOrNull()
            engine.engines.orEmpty()
                .map { TtsEngineInfo(it.name, it.label, it.name == defaultPkg) }
                .sortedWith(compareByDescending<TtsEngineInfo> { it.isDefault }.thenBy { it.label })
        }.getOrElse { emptyList() }

    private fun isKnownEngine(pkg: String): Boolean =
        // Пакета нет среди TTS-сервисов — не блокируем выбор (инициализация
        // упадёт с таймаутом штатно), getOrElse — тоже «не блокировать».
        runCatching {
            val intent = android.content.Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE)
            context.packageManager.queryIntentServices(intent, 0)
                .any { it.serviceInfo.packageName == pkg }
        }.getOrElse { true }

    @Synchronized
    private fun restartTts() {
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
        ready.tryEmit(false)
        resetUtterances()
        ensureTts()
    }

    private val initListener = TextToSpeech.OnInitListener { status ->
        if (status == TextToSpeech.SUCCESS) {
            applyEngineParams()
            ready.tryEmit(true)
        } else {
            OAssistLog.info(TAG, "TTS init failed")
        }
    }

    @Synchronized
    private fun ensureTts() {
        if (channel != SpeechOutputChannel.SYSTEM_TTS || tts != null) return
        val pkg = enginePackage
        boundEngine = pkg
        tts = if (pkg == null) {
            TextToSpeech(context, initListener)
        } else {
            TextToSpeech(context, initListener, pkg)
        }
        tts?.setOnUtteranceProgressListener(utteranceListener)
    }

    /** Скорость/тон/голос движка; безопасно вызывать до готовности (движка может не быть). */
    private fun applyEngineParams() {
        val engine = tts ?: return
        engine.setAudioAttributes(speechAudioAttributes)
        engine.setSpeechRate(rate)
        engine.setPitch(pitch)
        val wanted = voiceName
        if (wanted != null) {
            val voice = runCatching { engine.voices }.getOrNull()?.find { it.name == wanted }
            if (voice != null) {
                engine.voice = voice
                return
            }
        }
        engine.language = locale
    }

    /**
     * Голоса движка для выбора в UI. `null` — привязанный движок.
     * Чужой движок читается через временный инстанс (shutdown в finally).
     * Пусто — движок снесли/недоступен (выбор скрыть, не падать).
     * Вызывать с Looper-потока (UI): конструктор TextToSpeech его требует.
     */
    suspend fun availableVoices(enginePackage: String?, timeoutMs: Long = 5_000L): List<VoiceInfo> {
        // Неизвестный пакет (движок снесли) — пусто, а не молча дефолт.
        val target = enginePackage?.takeIf { it.isNotBlank() }
        if (target != null && !isKnownEngine(target)) return emptyList()
        val live = tts
        if (target == boundEngine && live != null && ready.value) {
            return readVoices(live, target)
        }
        // Чужой движок (или живой недоступен) — временный инстанс.
        return withTempEngine(target, timeoutMs) { readVoices(it, target) } ?: emptyList()
    }

    /** Временный инстанс на пакете (null — дефолт): выполнить и закрыть. */
    private suspend fun <T> withTempEngine(
        pkg: String?,
        timeoutMs: Long,
        block: (TextToSpeech) -> T,
    ): T? {
        val done = CompletableDeferred<Boolean>()
        val tmp = try {
            if (pkg == null) {
                TextToSpeech(context) { status -> done.complete(status == TextToSpeech.SUCCESS) }
            } else {
                TextToSpeech(context, { status -> done.complete(status == TextToSpeech.SUCCESS) }, pkg)
            }
        } catch (e: Exception) {
            return null
        }
        return try {
            val ok = withTimeoutOrNull(timeoutMs) { done.await() } ?: false
            if (!ok) null else block(tmp)
        } finally {
            runCatching { tmp.shutdown() }
        }
    }

    private fun readVoices(engine: TextToSpeech?, pkg: String?): List<VoiceInfo> =
        runCatching {
            engine?.voices.orEmpty().map {
                VoiceInfo(
                    name = it.name,
                    localeTag = it.locale.toLanguageTag(),
                    enginePackage = pkg,
                    quality = it.quality,
                    requiresNetwork = it.isNetworkConnectionRequired,
                )
            }.sortedWith(compareBy({ it.localeTag }, { it.name }))
        }.getOrElse { emptyList() }

    /** Озвучить одно завершённое предложение. Markdown-атрибуты снимаются — в речь идёт чистый текст. */
    fun speak(sentence: String) {
        val text = MarkdownPlain.strip(sentence.trim())
        if (text.isEmpty()) return
        ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics.record(
            ru.outsideproarts.oassist.core.model.diagnostics.DiagnosticKind.SPEECH,
            attributes = mapOf("action" to "output_submit", "channel" to channel.name, "characters" to text.length.toString()),
        )
        when (channel) {
            SpeechOutputChannel.OFF -> {}
            SpeechOutputChannel.SYSTEM_TTS -> {
                ensureTts()
                val engine = tts
                if (engine != null && ready.value) {
                    submitTts(engine, text)
                }
            }
            SpeechOutputChannel.SCREEN_READER -> {
                screenReader.announce(text)
            }
            SpeechOutputChannel.ONLINE_TTS -> {
                // Отложен (M4.x): пропускаем фразу, не рвём очередь стрима.
                OAssistLog.info(TAG, "ONLINE_TTS отложен, фраза пропущена")
            }
        }
    }

    /**
     * Озвучить готовый текст ответа: канал SCREEN_READER — весь текст целиком
     * одним анонсом (TalkBack читает непрерывно, текст не делится на порции),
     * остальные каналы — по предложениям (очередь движка).
     */
    fun speakText(text: String) {
        if (channel == SpeechOutputChannel.SCREEN_READER) {
            speak(text)
            return
        }
        SentenceSplitter.splitSentences(text).forEach { speak(it) }
    }

    /**
     * Озвучить фразу, дождавшись готовности движка: после смены движка/голоса
     * инстанс `TextToSpeech` пересоздаётся, и фраза, отданная сразу, молча
     * теряется (`speak` требует `ready`). Здесь ждём инициализацию (с таймаутом)
     * и только потом говорим.
     *
     * Канал — текущий: `SYSTEM_TTS` — звук, `SCREEN_READER` — анонс экранному
     * чтецу (звука нет, фразу читает TalkBack), `OFF`/`ONLINE_TTS` — не озвучиваем.
     *
     * @return true — фраза отдана движку/анонсеру; false — канал не озвучивает
     *   или движок не поднялся за [timeoutMs].
     */
    suspend fun speakWhenReady(text: String, timeoutMs: Long = 5_000L): Boolean {
        val clean = MarkdownPlain.strip(text.trim())
        if (clean.isEmpty()) return false
        when (channel) {
            SpeechOutputChannel.SCREEN_READER -> {
                return screenReader.announce(clean)
            }
            SpeechOutputChannel.OFF, SpeechOutputChannel.ONLINE_TTS -> return false
            SpeechOutputChannel.SYSTEM_TTS -> Unit
        }
        ensureTts()
        val engine = tts ?: return false
        if (!ready.value) {
            val ok = withTimeoutOrNull(timeoutMs) { ready.first { it } } ?: false
            if (!ok) return false
        }
        // Пока ждали, движок могли пересоздать (смена движка) — говорит актуальный.
        val live = tts?.takeIf { it === engine && channel == SpeechOutputChannel.SYSTEM_TTS } ?: return false
        return submitTts(live, clean)
    }

    private fun submitTts(engine: TextToSpeech, text: String): Boolean {
        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume)
        }
        val utteranceId = "oassist-${System.nanoTime()}"
        utteranceStarted(utteranceId)
        val accepted = try {
            engine.speak(text, TextToSpeech.QUEUE_ADD, params, utteranceId) == TextToSpeech.SUCCESS
        } catch (error: Exception) {
            OAssistLog.warn(TAG, "TTS rejected speech", error)
            false
        }
        if (!accepted) utteranceFinished(utteranceId)
        return accepted
    }

    /** Waits for submissions already accepted by TTS or the screen-reader queue. */
    suspend fun awaitIdle() {
        val ttsSnapshot = synchronized(pendingLock) { ttsReceipts.snapshot() }
        val screenReaderSnapshot = screenReader.pendingReceipts()
        (ttsSnapshot + screenReaderSnapshot).awaitAll()
    }

    /**
     * Якорь для анонсов скринридера (аналог TeamTalk `announcerObject`):
     * View, от которого постится `TYPE_ANNOUNCEMENT`. В чате — decorView
     * Activity, в оверлее — окно панели, `null` — отвязать (не держать View).
     * Вызывать с Main-потока; хосты перепривязывают при resume/создании окна.
     */
    fun setScreenReaderView(view: android.view.View?) {
        if (view == null) {
            screenReader.setOutput {}
        } else {
            screenReader.setOutput { text -> view.announceForAccessibility(text) }
        }
    }

    /**
     * Объявление нарратива (вызовы тулов, статусы) — всегда через экранный
     * чтец, независимо от канала ответа. TTS-канал не занимает: нарратив
     * по спеке идёт только через скринридер.
     */
    fun announceToScreenReader(text: String) {
        screenReader.announce(text)
    }

    /**
     * Стоп / barge-in: гасит TTS и сбрасывает очередь движка, очередь анонсов
     * скринридера тоже сбрасывается. Уже сказанное остаётся сказанным.
     */
    fun stop() {
        ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics.record(
            ru.outsideproarts.oassist.core.model.diagnostics.DiagnosticKind.SPEECH,
            attributes = mapOf("action" to "output_stop"),
        )
        tts?.stop()
        resetUtterances()
        screenReader.stop()
    }

    fun shutdown() {
        tts?.stop()
        tts?.shutdown()
        tts = null
        ready.tryEmit(false)
        resetUtterances()
        screenReader.shutdown()
        combineScope.cancel()
    }

    companion object {
        private const val TAG = "SpeechOutput"
        private const val DEFAULT_LOCALE_TAG = "ru-RU"
    }
}
