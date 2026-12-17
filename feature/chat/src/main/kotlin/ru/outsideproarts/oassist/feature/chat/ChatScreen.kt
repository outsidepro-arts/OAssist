package ru.outsideproarts.oassist.feature.chat

import ru.outsideproarts.oassist.core.model.diagnostics.launchDiagnostic
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Stop
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.semantics.semantics
import android.widget.Toast
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import ru.outsideproarts.oassist.core.a11y.oassistHeading
import ru.outsideproarts.oassist.core.a11y.oassistTouchTarget
import ru.outsideproarts.oassist.core.agent.AgentFactory
import ru.outsideproarts.oassist.core.agent.AgentSession
import ru.outsideproarts.oassist.core.agent.ChatTitler
import ru.outsideproarts.oassist.core.data.chat.ChatHandle
import ru.outsideproarts.oassist.core.data.prefs.SettingsHandle
import ru.outsideproarts.oassist.core.model.ApprovalDecision
import ru.outsideproarts.oassist.core.model.AssistMode
import ru.outsideproarts.oassist.core.model.ChatKind
import ru.outsideproarts.oassist.core.model.ChatSortOrder
import ru.outsideproarts.oassist.core.model.ChatSummary
import ru.outsideproarts.oassist.core.model.ProviderUsage
import ru.outsideproarts.oassist.core.model.StoredTurn
import ru.outsideproarts.oassist.core.model.StoredTurnEntry
import ru.outsideproarts.oassist.core.provider.ChatChunk
import ru.outsideproarts.oassist.core.model.ChatMessage
import ru.outsideproarts.oassist.core.model.AudioPart
import ru.outsideproarts.oassist.core.model.ChatRole
import ru.outsideproarts.oassist.core.provider.collectSafe
import ru.outsideproarts.oassist.core.provider.isEarlyRetryable
import ru.outsideproarts.oassist.core.speech.AgentSound
import ru.outsideproarts.oassist.core.speech.SoundHandle
import ru.outsideproarts.oassist.core.speech.StreamSpeaker
import ru.outsideproarts.oassist.core.model.SttConfig
import ru.outsideproarts.oassist.core.ui.OAssistDimens
import ru.outsideproarts.oassist.core.ui.components.ApprovalDialog
import ru.outsideproarts.oassist.core.ui.components.ChatDeleteDialog
import ru.outsideproarts.oassist.core.ui.components.ChatInputButton
import ru.outsideproarts.oassist.core.ui.components.ChatMessageBubble
import ru.outsideproarts.oassist.core.ui.components.rememberAnswerCopier
import ru.outsideproarts.oassist.core.ui.components.ChatPickerList
import ru.outsideproarts.oassist.core.ui.components.ChatScrollMemory
import ru.outsideproarts.oassist.core.ui.components.ChatScrollToEndButton
import ru.outsideproarts.oassist.core.ui.components.ChatUnsavedDialog
import ru.outsideproarts.oassist.core.ui.components.OAssistPanel
import ru.outsideproarts.oassist.core.ui.components.VoiceInputStrings
import ru.outsideproarts.oassist.core.ui.components.rememberChatListScroll
import ru.outsideproarts.oassist.core.ui.components.rememberVoiceInputController

/**
 * Одна реплика ленты. У ассистента три раздельные проекции:
 * [work] — полотно «Ход работы» (мыслевые блоки и тулы в хронологии),
 * [answer] — основной ответ. У пользователя [answer] — текст, [work] пусто.
 * [turnId] — id хода ([ru.outsideproarts.oassist.core.model.StoredTurnEntry]):
 * ручка для действий «удалить/откатиться/повторить»; null у реплики без записанного хода.
 */
data class ChatItem(
    val role: ChatRole,
    val work: List<ru.outsideproarts.oassist.core.model.WorkEvent> = emptyList(),
    val answer: String = "",
    val isStreaming: Boolean = false,
    /** Голосовой ход PTT (история для модели несёт байты, пузырь — плейсхолдер). */
    val audio: AudioPart? = null,
    /** Статистика хода (токены/cost от провайдера); null — провайдер не прислал. */
    val usage: ru.outsideproarts.oassist.core.model.ProviderUsage? = null,
    val turnId: String? = null,
)

/** Ключ памяти позиций прокрутки для несохранённого черновика основного окна. */
private const val ChatDraftScrollKey = "draft:chat"

/** Область стирания ходов: один ход, всё после хода, ход вместе со всеми последующими. */
private enum class TurnRemoval {
    ONE,
    AFTER,
    FROM,
}

/** Проекция пузыря ленты в историю модели: только основной ответ ассистента —
 * мысль и тулы уже связаны tool-протоколом и не должны дублироваться текстом. */
@Composable
fun ChatScreen(
    sendMessage: suspend (
        AssistMode,
        String,
        List<ChatMessage>,
        AudioPart?,
        (List<ChatMessage>) -> Unit,
        suspend (ru.outsideproarts.oassist.core.model.PinChange) -> Unit,
    ) -> AgentSession,
    modifier: Modifier = Modifier,
    /**
     * Озвучить текст ответа (неблокирующе): канал речи решает, целиком или по
     * предложениям (см. SpeechOutput.speakText). Null — озвучка выключена.
     */
    speakText: ((String) -> Unit)? = null,
    /** Стоп / barge-in для озвучки. */
    stopSpeech: (() -> Unit)? = null,
    isSpeaking: Boolean = false,
    /** Озвучивать комментарии к вызовам тулов (флаг TtsConfig режима). Тип тула нем всегда. */
    speakToolCalls: Boolean = true,
    /** Канал SCREEN_READER: ответ подаётся целиком на Finish, не порциями по предложениям. */
    wholeText: Boolean = false,
    /** Звуковое сопровождение действий агента (флаг ModeConfig режима). */
    soundEnabled: Boolean = true,
    /** Голосовой ввод режима (движок + язык). */
    stt: SttConfig = SttConfig.DEFAULT,
    /** У модели флаг AUDIO_IN (только ручной) — иначе MODEL_AUDIO падает в STT. */
    audioIn: Boolean = false,
    /** Register a callback invoked when this navigation entry stops being current. */
    registerDestinationExit: (((() -> Unit)) -> (() -> Unit))? = null,
    /** Открыть «Настройки режима» текущего режима (меню «Ещё» в шапке). */
    onOpenModeSettings: ((AssistMode) -> Unit)? = null,
    /** Открыть чат ассистента (тап по сессионному уведомлению ассистента). */
    openAssistantChat: Boolean = false,
    /** Запрос потреблён — сбросить флаг у владельца. */
    onOpenAssistantChatHandled: () -> Unit = {},
    /**
     * Сессия чата (ViewModel activity-скоупа): лента/ходы/черновик/стрим
     * переживают переключение вкладок, пока активно приложение.
     */
    viewModel: ChatSessionViewModel = androidx.lifecycle.viewmodel.compose.viewModel(),
) {
    // Состояние диалога живёт в ChatSessionViewModel; локальные `by vm::field`
    // дают те же имена переменных с реактивностью snapshot-состояния.
    val messages = viewModel.messages
    val turnStore = viewModel.turnStore
    var chatId by viewModel::chatId
    var chatKind by viewModel::chatKind
    var chatTitle by viewModel::chatTitle
    var titleLocked by viewModel::titleLocked
    var autoSaveChats by viewModel::autoSaveChats
    var pendingSwitch by remember { mutableStateOf<(() -> Unit)?>(null) }
    var deleteCurrentAsk by remember { mutableStateOf(false) }
    /** Меню «Ещё» в шапке: сохранить/удалить чат, сохранить как чат, настройки режима. */
    var moreMenuExpanded by remember { mutableStateOf(false) }
    /** «Сохранить как чат» выполняется: повторный тап не запускает второй перенос. */
    var saveAsChatPending by remember { mutableStateOf(false) }
    /** Окно «Информация о чате» (по тапу на заголовок) вместо ленты. */
    var showChatInfo by remember { mutableStateOf(false) }
    // Системный жест «Назад» закрывает статистику и возвращает в чат,
    // а не сворачивает приложение.
    androidx.activity.compose.BackHandler(enabled = showChatInfo) {
        showChatInfo = false
    }
    val chatsFlow = remember {
        ChatHandle.get()?.observeChats()
            ?: kotlinx.coroutines.flow.flowOf(emptyList())
    }
    val chats by chatsFlow.collectAsState(initial = emptyList())
    val sortFlow = remember {
        SettingsHandle.get()?.chatSort
            ?: kotlinx.coroutines.flow.flowOf(ChatSortOrder.DATE_DESC)
    }
    val sortOrder by sortFlow.collectAsState(initial = ChatSortOrder.DATE_DESC)
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    LaunchedEffect(Unit) {
        autoSaveChats = runCatching {
            AgentFactory.get().modeConfig(AssistMode.CHAT).effectiveAutoSaveChats()
        }.getOrDefault(true)
    }
    var input by viewModel::input
    var isStreaming by viewModel::isStreaming
    var streamJob by viewModel::streamJob
    /** Ход, отложенный до появления сети (пре-чек или ранний обрыв без сети). */
    var pendingRetry by viewModel::pendingRetry
    var pendingApproval by viewModel::pendingApproval
    var providerNotice by viewModel::providerNotice
    // Скоуп сессии: корутины чата не прерываются при уходе на вкладку настроек.
    val scope = viewModel.scope
    // UI-скоуп композиции: только для анимаций Compose (drawerState.open/close).
    // У viewModel.scope нет MonotonicFrameClock, анимация из него падает.
    val uiScope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val scrollState = rememberChatListScroll(
        listState = listState,
        requester = viewModel.scrollRequester,
        chatId = chatId,
        draftKey = ChatDraftScrollKey,
        contentKey = listOf(messages.size, messages.lastOrNull(), isStreaming),
    )

    val netHandle = remember { ru.outsideproarts.oassist.core.net.NetworkHandle.get() }
    val offlineRetryText = stringResource(ru.outsideproarts.oassist.core.ui.R.string.net_offline_retry)
    val repeatingText = stringResource(ru.outsideproarts.oassist.core.ui.R.string.net_repeating)
    val sounds = remember { SoundHandle.get() }

    val emptyTitle = stringResource(R.string.chat_empty_title)
    val emptyBody = stringResource(R.string.chat_empty_body)
    val sendLabel = stringResource(R.string.chat_send)
    val stopLabel = stringResource(R.string.chat_stop)
    val regenerateSkippedText = stringResource(R.string.chat_regenerate_skipped)
    val stopSpeechLabel = stringResource(R.string.chat_stop_speech)
    val speakingLabel = stringResource(R.string.chat_speaking)
    val inputLabel = stringResource(R.string.chat_input_hint)
    val speakAnswerLabel = stringResource(R.string.chat_speak_answer)
    val context = LocalContext.current
    val micLabel = stringResource(R.string.chat_mic)
    val micDeniedText = stringResource(R.string.chat_mic_denied)
    val noRecognizerText = stringResource(R.string.chat_no_recognizer)
    val micEmptyText = stringResource(R.string.chat_mic_empty)
    val micErrorText = stringResource(R.string.chat_mic_error)
    val holdHintText = stringResource(R.string.chat_hold_hint)
    val voiceShortText = stringResource(R.string.chat_voice_short)
    val micBtFallbackText = stringResource(R.string.chat_mic_bt_fallback)
    val listeningText = stringResource(R.string.chat_listening)
    val holdActionLabel = stringResource(R.string.chat_hold_action)
    val startVoiceLabel = stringResource(R.string.chat_mic_start)
    val stopVoiceLabel = stringResource(R.string.chat_mic_stop)
    val micIdleLabel = stringResource(R.string.chat_mic_idle)
    val savedAsChatText = stringResource(R.string.chat_saved_as_chat)

    // Голосовой ввод — общий контроллер (toggle-STT, hold-to-talk, разрешения);
    // кнопка и preview-статус — ниже, см. voiceInput.
    // Запуск/повтор стрима. Висящий пузырь ожидания сети (пустой, streaming)
    // переиспользуется — иначе после повтора в ленте было бы два пузыря ответа.
    // Текстовый порядок: launchTurn раньше send (локальные fun вызываются только ниже).
    fun sendMode(): AssistMode =
        if (chatKind == ChatKind.ASSISTANT) AssistMode.ASSISTANT else AssistMode.CHAT

    /** Фоновое имя диалога от модели; до ответа остаётся плейсхолдер. */
    fun generateTitle(userMsg: String, expectedFirstTurn: StoredTurnEntry) {
        // Сравнение по id, а не по ссылке: перечитывание открытого диалога
        // пересобирает ходы новыми объектами с теми же id строк.
        fun firstTurnUnchanged() = turnStore.firstOrNull()?.id == expectedFirstTurn.id
        if (titleLocked || !firstTurnUnchanged()) return
        scope.launch(ru.outsideproarts.oassist.core.model.diagnostics.DiagnosticContext(expectedFirstTurn.turn.diagnosticOperationId ?: ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics.newOperationId())) {
            if (titleLocked || !firstTurnUnchanged()) return@launch
            val generated = runCatching {
                ChatTitler.generateTitle(sendMode(), userMsg, AgentFactory.get(), firstAnswer = expectedFirstTurn.turn.answer)
            }.getOrNull() ?: return@launch
            if (!titleLocked && firstTurnUnchanged()) {
                chatTitle = generated
                val id = chatId
                if (id != null) ChatHandle.get()?.renameChat(id, generated)
            }
        }
    }

    fun persistTurn(
        repo: ru.outsideproarts.oassist.core.data.chat.ChatRepository,
        saver: ChatTurnSaver,
        currentId: String?,
        stored: StoredTurnEntry,
        savedMode: AssistMode,
        savedTitle: String,
        operations: List<String>,
        isFirstTurn: Boolean,
    ) {
        saver.save(
            currentId = currentId,
            create = {
                val id = java.util.UUID.randomUUID().toString()
                viewModel.turnSavers.register(id, saver)
                repo.createChat(savedMode, savedTitle, id)
            },
        ) { id ->
            operations.forEach { repo.bindDiagnosticOperation(id, it) }
            repo.appendTurn(id, stored.turn, stored.id)
            if (viewModel.turnSavers.current === saver && chatId == null) chatId = id
            if (isFirstTurn && viewModel.turnSavers.current === saver && chatId == id) {
                generateTitle(stored.turn.userText, stored)
            }
        }
    }

    /**
     * Записать завершённый ход: в память (история модели) и, если диалог в
     * списке — в БД. Первый ход при autoSave создаёт диалог сразу (имя —
     * плейсхолдер, затем переименовывает модель); без autoSave диалог живёт
     * в памяти до кнопки «Сохранить чат».
     */
    fun recordTurn(
        turnId: String,
        userMsg: String,
        audio: AudioPart?,
        work: List<ru.outsideproarts.oassist.core.model.WorkEvent>,
        answer: String,
        usage: ProviderUsage?,
        turn: List<ChatMessage>,
        pins: List<ru.outsideproarts.oassist.core.model.PinChange>,
        diagnosticOperationId: String,
    ) {
        turnStore.add(
            StoredTurnEntry(
                id = turnId,
                turn = StoredTurn(
                    diagnosticOperationId = diagnosticOperationId,
                    userText = userMsg,
                    userAudio = audio,
                    work = work,
                    answer = answer,
                    usage = usage,
                    turn = turn,
                ).withPinChanges(pins),
            ),
        )
        val repo = ChatHandle.get()
        val currentId = chatId
        val saver = viewModel.turnSavers.current
        val stored = turnStore.last()
        val isFirstTurn = turnStore.size == 1
        // Аудио-ход для модели не имеет текста: имя строится по ответу ассистента.
        val nameSeed = userMsg.ifBlank { answer }
        if (currentId != null || autoSaveChats || saver.hasSaveRequest) {
            val placeholder = ChatTitler.placeholder(nameSeed)
            if (isFirstTurn && chatTitle.isBlank()) chatTitle = placeholder
            if (repo != null) {
                currentId?.let { viewModel.turnSavers.register(it, saver) }
                persistTurn(repo, saver, currentId, stored, sendMode(), chatTitle.ifBlank { placeholder },
                    viewModel.diagnosticOperations.toList(), isFirstTurn)
            }
        } else if (isFirstTurn) {
            if (chatTitle.isBlank()) chatTitle = ChatTitler.placeholder(nameSeed)
            generateTitle(userMsg, stored)
        }
    }

    /**
     * Закрепление из `message_pin`/`message_unpin`: текущего хода — к ходу при
     * записи, прошлых — сразу к ленте (бюджеты следующего хода) и к БД
     * сохранённого диалога. Черновик без чата хранит флаг в памяти: он попадёт
     * в БД вместе с записью хода.
     */
    suspend fun applyPinChange(
        change: ru.outsideproarts.oassist.core.model.PinChange,
        currentPins: MutableList<ru.outsideproarts.oassist.core.model.PinChange>,
    ) {
        val ref = ru.outsideproarts.oassist.core.model.parseMessageId(change.messageId) ?: return
        if (ref.turnId == ru.outsideproarts.oassist.core.model.CURRENT_TURN_ID) {
            currentPins.add(change)
            return
        }
        val index = turnStore.indexOfFirst { it.id == ref.turnId }
        if (index >= 0) {
            turnStore[index] = turnStore[index].copy(
                turn = turnStore[index].turn.withMessagePin(ref.index, change.pinned, change.note),
            )
        }
        val repo = ChatHandle.get() ?: return
        // Запись — через общую очередь записи ходов: флаг не теряется, если ход
        // цели ещё не дозаписан (см. ChatTurnPins).
        ChatTurnPins(viewModel.turnSavers.current, chatId) { id, turnId, messageIndex, pinned, note ->
            repo.setPin(id, turnId, messageIndex, pinned, note)
        }.queue(change)
    }

    fun launchTurn(userMsg: String, audio: AudioPart?, turnId: String) {
        val history: List<ChatMessage> = turnStore.flatMap { it.modelMessages() }
        // Закрепления текущего хода применяются к ходу при записи; закрепления
        // прошлых ходов применяются сразу (см. applyPinChange).
        val turnPins = mutableListOf<ru.outsideproarts.oassist.core.model.PinChange>()
        val waiting = messages.lastOrNull()
        val reusesWaiting = waiting != null && waiting.role == ChatRole.ASSISTANT && waiting.isStreaming &&
            waiting.work.isEmpty() && waiting.answer.isEmpty()
        if (!reusesWaiting) {
            messages.add(ChatItem(ChatRole.ASSISTANT, isStreaming = true, turnId = turnId))
        }
        val diagnosticId = ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics.newOperationId()
        viewModel.diagnosticOperations.add(diagnosticId)
        val diagnosticChatId = chatId
        val diagnosticRepo = ChatHandle.get()
        val diagnosticGeneration = diagnosticChatId?.let { diagnosticRepo?.diagnosticGeneration(it) }
        streamJob = scope.launchDiagnostic(sendMode().name, diagnosticId) launch@ {
            // Хронологическое полотно (мыслевые блоки ↔ тулы) + ответ + usage.
            val timeline = ru.outsideproarts.oassist.core.agent.WorkTimelineBuilder()
            providerNotice = null
            // Разделение в синтезе: комментарии и ответ — два независимых спикера
            // с собственными счётчиками; reasoning и тулы немы всегда.
            val thoughtSpeaker = StreamSpeaker(
                speak = { speakText?.invoke(it) },
                speakToolCalls = speakToolCalls,
            )
            val answerSpeaker = StreamSpeaker(
                speak = { speakText?.invoke(it) },
                speakToolCalls = true,
                wholeText = wholeText,
            )
            fun publish(streaming: Boolean) {
                // Пузырь адресуется по turnId, а не позицией: стирание других
                // ходов (например, повтор сбойного задания записи) сдвигает ленту,
                // и устаревший индекс писал бы не в тот элемент или падал.
                val index = messages.indexOfLast { it.turnId == turnId && it.role == ChatRole.ASSISTANT }
                if (index < 0) return
                messages[index] = ChatItem(
                    role = ChatRole.ASSISTANT,
                    work = timeline.work,
                    answer = timeline.answerText,
                    isStreaming = streaming,
                    usage = timeline.usage,
                    turnId = turnId,
                )
            }
            var error: ru.outsideproarts.oassist.core.provider.ProviderError? = null
            var cancelled = false
            var sawAbrupt = false
            var turnTranscript: List<ChatMessage> = emptyList()
            var turnRecorded = false
            try {
                if (diagnosticChatId != null && diagnosticRepo != null && diagnosticGeneration != null) {
                    diagnosticRepo.bindDiagnosticOperation(diagnosticChatId, diagnosticId, diagnosticGeneration)
                }
                val session = sendMessage(
                    sendMode(),
                    userMsg,
                    history,
                    audio,
                    { turnTranscript = it },
                    { change -> applyPinChange(change, turnPins) },
                )
                error = session.chunks.collectSafe { chunk ->
                    when (chunk) {
                        is ChatChunk.ProviderNotice -> providerNotice = chunk.kind
                        is ChatChunk.Reasoning -> {
                            // Мысли модели: live в полотно, без озвучки и без звука
                            // (дельты частые — звук затапил бы очередь).
                            if (timeline.onChunk(chunk)) publish(true)
                        }
                        is ChatChunk.Content -> {
                            if (chunk.isToolComment) {
                                timeline.onChunk(chunk)
                                publish(true)
                                thoughtSpeaker.onText(timeline.commentText, true)
                                sounds?.playIfEnabled(AgentSound.THINKING, soundEnabled)
                            } else {
                                timeline.onChunk(chunk)
                                publish(true)
                                answerSpeaker.onText(timeline.answerText, false)
                            }
                        }
                        is ChatChunk.ToolCall -> {
                            timeline.onChunk(chunk)
                            publish(true)
                            sounds?.playToolCallIfEnabled(chunk.name, soundEnabled)
                        }
                        is ChatChunk.ToolResult -> {
                            timeline.onChunk(chunk)
                            publish(true)
                        }
                        is ChatChunk.ApprovalNeeded -> {
                            pendingApproval = chunk.request to session.agent
                            sounds?.playIfEnabled(AgentSound.PERMISSION_REQUEST, soundEnabled)
                        }
                        is ChatChunk.Finish -> {
                            timeline.onChunk(chunk)
                            thoughtSpeaker.onFinish(timeline.commentText)
                            answerSpeaker.onFinish(timeline.answerText)
                            publish(false)
                            sounds?.playIfEnabled(AgentSound.ANSWER_READY, soundEnabled)
                            // Поток закрылся без терминатора: пометку покажем после
                            // сбора (`error` внутри своей лямбды-инициализатора
                            // ещё не в scope — поэтому отдельный флаг).
                            if (chunk.abrupt) sawAbrupt = true
                            recordTurn(
                                turnId = turnId,
                                userMsg = userMsg,
                                audio = audio,
                                work = timeline.work,
                                answer = timeline.answerText,
                                usage = chunk.usage,
                                turn = turnTranscript,
                                pins = turnPins,
                                diagnosticOperationId = diagnosticId,
                            )
                            turnRecorded = true
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                cancelled = true
                throw e
            } catch (e: Throwable) {
                // onAskAgent бросает ProviderError.NotConfigured до создания сессии
                // (нет провайдера/модели): без перехвата — падение процесса.
                error = ru.outsideproarts.oassist.core.provider.ProviderError.from(e)
            } finally {
                // finally, а не строки после collect: при отмене
                // CancellationException пропускает всё ниже collect.
                isStreaming = false
                pendingApproval = null
                streamJob = null
                if (timeline.isEmpty && turnTranscript.isEmpty() && (error != null || cancelled)) {
                    messages.removeAll { it.turnId == turnId && it.role == ChatRole.ASSISTANT }
                } else {
                    publish(false)
                    // AgentLoop delivers the terminal transcript even when collection fails or is cancelled.
                    if (!turnRecorded) {
                        recordTurn(
                            turnId = turnId,
                            userMsg = userMsg,
                            audio = audio,
                            work = timeline.work,
                            answer = timeline.answerText,
                            usage = timeline.usage,
                            turn = turnTranscript,
                            pins = turnPins,
                            diagnosticOperationId = diagnosticId,
                        )
                        turnRecorded = true
                    }
                }
            }
            if (error != null) {
                // Политика подачи при обрыве — в спикере: канал SCREEN_READER получает
                // накопленный ответ целиком, обычный режим молчит (как раньше).
                answerSpeaker.onError(timeline.answerText)
                val net = ru.outsideproarts.oassist.core.net.NetworkHandle.get()
                if (net != null && !net.isOnline.value && error.isEarlyRetryable() &&
                    timeline.isEmpty
                ) {
                    // Упали до первого чанка без сети (пустой пузырь уже убран в finally).
                    // Возвращаем состояние ожидания — как в пре-чеке send(): ждущий
                    // пузырь + isStreaming=true. Иначе эффект фронта не отличит
                    // ожидание от готовности и не повторит ход.
                    pendingRetry = PendingChatTurn(userMsg, audio, turnId)
                    messages.add(ChatItem(ChatRole.ASSISTANT, isStreaming = true, turnId = turnId))
                    isStreaming = true
                    Toast.makeText(context, offlineRetryText, Toast.LENGTH_LONG).show()
                } else {
                    sounds?.playIfEnabled(AgentSound.ERROR, soundEnabled)
                    Toast.makeText(context, error.userMessage(context), Toast.LENGTH_LONG).show()
                }
            } else if (sawAbrupt) {
                // Поток закрылся без терминатора: ответ мог быть усечён.
                Toast.makeText(
                    context,
                    ru.outsideproarts.oassist.core.provider.R.string.provider_stream_truncated,
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }
    fun send(text: String, audio: AudioPart? = null) {
        val userMsg = text.trim()
        if ((userMsg.isEmpty() && audio == null) || isStreaming || viewModel.isLoadingHistory || saveAsChatPending) return
        // Id хода генерируется до записи: реплики ленты сразу несут ручку
        // удаления/отката, а запись использует тот же id строки.
        val turnId = java.util.UUID.randomUUID().toString()
        messages.add(ChatItem(ChatRole.USER, answer = userMsg, audio = audio, turnId = turnId))
        isStreaming = true
        // Своё сообщение всегда показываем снизу: ленту ждём в конце.
        viewModel.scrollRequester.scrollToEnd()
        // Barge-in: новый вопрос прерывает озвучку предыдущего ответа.
        stopSpeech?.invoke()
        sounds?.playIfEnabled(AgentSound.MSG_SEND, soundEnabled)
        messages.add(ChatItem(ChatRole.ASSISTANT, isStreaming = true, turnId = turnId))
        val net = ru.outsideproarts.oassist.core.net.NetworkHandle.get()
        if (net != null && !net.isOnline.value) {
            // Оффлайн: пузыри уже в ленте, стрим стартует фронтом сети (эффект ниже).
            pendingRetry = PendingChatTurn(userMsg, audio, turnId)
            Toast.makeText(context, offlineRetryText, Toast.LENGTH_LONG).show()
            return
        }
        pendingRetry = null
        launchTurn(userMsg, audio, turnId)
    }
    // Стоп хода: отмена стрима или снятие ожидания сети. Без запущенной job
    // висящие пузыри ожидания убираются и флаг сбрасывается здесь
    // (finally(back) несуществующего стрима не будет).
    fun cancelTurn() {
        pendingRetry = null
        val hadJob = streamJob != null
        streamJob?.cancel()
        stopSpeech?.invoke()
        if (!hadJob && isStreaming) {
            messages.lastOrNull()
                ?.takeIf {
                    it.role == ChatRole.ASSISTANT && it.isStreaming &&
                        it.work.isEmpty() && it.answer.isEmpty()
                }?.let { messages.removeAt(messages.size - 1) }
            isStreaming = false
        }
    }

    fun loadTurnsIntoUi(turns: List<StoredTurnEntry>) {
        messages.clear()
        providerNotice = null
        turns.forEach { entry ->
            val turn = entry.turn
            messages.add(ChatItem(ChatRole.USER, answer = turn.userText, audio = turn.userAudio, turnId = entry.id))
            messages.add(
                ChatItem(
                    role = ChatRole.ASSISTANT,
                    work = turn.work,
                    answer = turn.answer,
                    usage = turn.usage,
                    turnId = entry.id,
                ),
            )
        }
    }

    fun openChat(summary: ChatSummary) {
        val previousStream = streamJob
        cancelTurn()
        viewModel.historyJob?.cancel()
        val generation = ++viewModel.historyGeneration
        viewModel.historyChatId = summary.id
        viewModel.isLoadingHistory = true
        val saver = viewModel.turnSavers.forChat(summary.id)
        val repo = ChatHandle.get()
        viewModel.historyJob = scope.launch {
            try {
                previousStream?.join()
                check(saver.awaitSaved())
                val turns = repo?.loadTurnEntries(summary.id).orEmpty()
                if (viewModel.historyGeneration != generation) return@launch
                viewModel.turnSavers.openChat(summary.id)
                viewModel.diagnosticOperations = mutableListOf()
                chatId = summary.id
                chatKind = summary.kind
                chatTitle = summary.title
                titleLocked = true
                turnStore.clear()
                messages.clear()
                providerNotice = null
                turnStore.addAll(turns)
                loadTurnsIntoUi(turns)
                // Позиция восстанавливается из памяти; для незнакомого диалога — в конец.
                viewModel.scrollRequester.scrollTo(ChatScrollMemory.restore(summary.id))
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (viewModel.historyGeneration == generation) {
                    Toast.makeText(context, R.string.chat_history_load_failed, Toast.LENGTH_LONG).show()
                }
            } finally {
                if (viewModel.historyGeneration == generation) {
                    viewModel.isLoadingHistory = false
                    viewModel.historyChatId = null
                }
            }
        }
        uiScope.launch { drawerState.close() }
    }

    /**
     * Сбросить текущий диалог в пустой новый (без закрытия шторки):
     * гасит идущий стрим, чистит ленту/ходы/имя. Используется «Новым чатом»
     * и удалением открытого диалога — удалённый не должен остаться на экране.
     */
    fun resetChat() {
        val previousStream = streamJob
        cancelTurn()
        viewModel.historyJob?.cancel()
        val generation = ++viewModel.historyGeneration
        viewModel.historyChatId = null
        viewModel.isLoadingHistory = true
        viewModel.historyJob = scope.launch {
            previousStream?.join()
            if (viewModel.historyGeneration != generation) return@launch
            viewModel.turnSavers.newChat()
            viewModel.diagnosticOperations = mutableListOf()
            chatId = null
            chatKind = ChatKind.REGULAR
            chatTitle = ""
            titleLocked = false
            turnStore.clear()
            messages.clear()
            providerNotice = null
            pendingApproval = null
            viewModel.scrollRequester.scrollToEnd()
            viewModel.isLoadingHistory = false
        }
    }

    fun startNewChat() {
        resetChat()
        uiScope.launch { drawerState.close() }
    }

    /**
     * Перечитать историю и состояние открытого сохранённого диалога (возврат
     * приложения/вкладки после фоновых изменений: запись Share, снимок ассистента).
     * Как переоткрытие, но без побочных эффектов [openChat]: идущий стрим не
     * гасится (перечитывание пропускается), позиция ленты не трогается (за концом
     * следит политика rememberChatListScroll), черновик без чата не перечитывается.
     * Незаписанные ходы в памяти не затираются: при сбое записи перечитывание
     * не выполняется. Удалённый в фоне диалог сбрасывается в пустой новый —
     * как в [deleteChatFromList].
     */
    fun refreshOpenChat() {
        val id = chatId ?: return
        // Перекрывающееся событие возврата во время загрузки отбрасывается:
        // идущее перечитывание само увидит свежие данные своей выборкой.
        // streamJob — по isActive: завершённая job может остаться в streamJob
        // (присвоение после синхронно отработавшего тела, см. regenerateTurn)
        // и не должна навсегда блокировать перечитывание. isActive покрывает и
        // хвост стрима после isStreaming=false (дозапись хода).
        if (isStreaming || streamJob?.isActive == true || viewModel.isLoadingHistory) return
        val repo = ChatHandle.get() ?: return
        val saver = viewModel.turnSavers.forChat(id)
        viewModel.historyJob?.cancel()
        val generation = ++viewModel.historyGeneration
        viewModel.historyChatId = id
        viewModel.isLoadingHistory = true
        viewModel.historyJob = scope.launch {
            try {
                if (!saver.awaitSaved()) return@launch
                if (viewModel.historyGeneration != generation) return@launch
                val summary = repo.getChat(id)
                if (summary == null) {
                    // Диалог удалён в фоне: удалённый не должен остаться на экране.
                    // Очередь записи сбрасывается вместе с диалогом, как в
                    // deleteChatFromList: её цель больше не существует.
                    viewModel.turnSavers.discard(id)
                    resetChat()
                    return@launch
                }
                val turns = repo.loadTurnEntries(id)
                if (viewModel.historyGeneration != generation) return@launch
                viewModel.diagnosticOperations = mutableListOf()
                chatKind = summary.kind
                chatTitle = summary.title
                turnStore.clear()
                turnStore.addAll(turns)
                loadTurnsIntoUi(turns)
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (viewModel.historyGeneration == generation) {
                    Toast.makeText(context, R.string.chat_history_load_failed, Toast.LENGTH_LONG).show()
                }
            } finally {
                if (viewModel.historyGeneration == generation) {
                    viewModel.isLoadingHistory = false
                    viewModel.historyChatId = null
                }
            }
        }
    }

    /** Сохранить текущий несохранённый диалог в список (со всеми ходами). */
    fun saveCurrentChat() {
        val repo = ChatHandle.get() ?: return
        val saver = viewModel.turnSavers.current
        if (chatId != null || turnStore.isEmpty() || saver.hasSaveRequest) return
        val turns = turnStore.toList()
        val diagnosticOperations = viewModel.diagnosticOperations.toList()
        // Аудио-ход без текста: имя — из первого текстового хода или ответа.
        val fallbackTitle = ChatTitler.placeholder(
            turns.firstOrNull { it.turn.userText.isNotBlank() }?.turn?.userText
                ?: turns.firstOrNull { it.turn.answer.isNotBlank() }?.turn?.answer.orEmpty(),
        )
        if (chatTitle.isBlank()) chatTitle = fallbackTitle
        val title = chatTitle
        val mode = sendMode()
        turns.forEach { stored ->
            persistTurn(repo, saver, null, stored, mode, title, diagnosticOperations, isFirstTurn = false)
        }
    }

    /** Смена диалога с защитой несохранённого: иначе — диалог «Сохранить/Открыть/Отмена». */
    fun requestSwitch(action: () -> Unit) {
        if (messages.isNotEmpty() && chatId == null && !viewModel.turnSavers.current.hasSaveRequest) {
            pendingSwitch = action
        } else {
            action()
        }
    }

    /**
     * Название перенесённого чата уточняется моделью (как в обычных чатах:
     * placeholder сразу, генерация в фоне). Название, которое пользователь уже
     * поменял руками, не перетирается.
     */
    fun refineMovedChatTitle(
        newChatId: String,
        userMsg: String,
        firstAnswer: String,
        expectedTitle: String,
        diagnosticOperationId: String?,
    ) {
        scope.launch(
            ru.outsideproarts.oassist.core.model.diagnostics.DiagnosticContext(
                diagnosticOperationId
                    ?: ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics.newOperationId(),
            ),
        ) {
            val generated = runCatching {
                ChatTitler.generateTitle(AssistMode.ASSISTANT, userMsg, AgentFactory.get(), firstAnswer = firstAnswer)
            }.getOrNull() ?: return@launch
            val repo = ChatHandle.get() ?: return@launch
            // Пользователь уже переименовал чат — его имя не трогаем.
            if (repo.getChat(newChatId)?.title != expectedTitle) return@launch
            repo.renameChat(newChatId, generated)
            if (chatId == newChatId && chatTitle == expectedTitle) chatTitle = generated
        }
    }

    /**
     * «Сохранить как чат» для «Диалога ассистента» (меню «Ещё»): сессия
     * переносится из закреплённого слота в новый обычный чат (ходы и медиа,
     * id ходов новые), запись «Ассистент» очищается. Название — placeholder от
     * первого сообщения, уточняется моделью как в обычных чатах. После переноса
     * открывается созданный чат.
     */
    fun saveAssistantSessionAsChat() {
        val repo = ChatHandle.get() ?: return
        if (chatId == null || chatKind != ChatKind.ASSISTANT) return
        if (isStreaming || viewModel.isLoadingHistory || saveAsChatPending) return
        val turns = turnStore.toList()
        if (turns.isEmpty()) return
        // Аудио-ход без текста: имя — из первого текстового хода или ответа.
        val userMsg = turns.firstOrNull { it.turn.userText.isNotBlank() }?.turn?.userText.orEmpty()
        val firstAnswer = turns.firstOrNull { it.turn.answer.isNotBlank() }?.turn?.answer.orEmpty()
        val fallbackTitle = ChatTitler.placeholder(userMsg.ifBlank { firstAnswer })
        val diagnosticOperationId = turns.firstOrNull()?.turn?.diagnosticOperationId
        saveAsChatPending = true
        scope.launch {
            try {
                // Переносим только полностью записанную сессию: отложенные ходы
                // должны дойти до БД до снимка.
                val saved = viewModel.turnSavers
                    .forChat(ru.outsideproarts.oassist.core.data.chat.ChatRepository.ASSISTANT_CHAT_ID)
                    .awaitSaved()
                if (!saved) {
                    Toast.makeText(context, R.string.chat_save_as_chat_failed, Toast.LENGTH_LONG).show()
                    return@launch
                }
                val movedId = try {
                    repo.moveAssistantSessionToChat(fallbackTitle)
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    null
                }
                if (movedId == null) {
                    Toast.makeText(context, R.string.chat_save_as_chat_failed, Toast.LENGTH_LONG).show()
                    return@launch
                }
                Toast.makeText(
                    context,
                    savedAsChatText.format(fallbackTitle),
                    Toast.LENGTH_SHORT,
                ).show()
                // Слот переехал: его сейвер с отложенными сохранениями больше не
                // актуален — не должен травмировать «Ошибка сохранения» (как у
                // удаления чата из списка).
                viewModel.turnSavers.discard(ru.outsideproarts.oassist.core.data.chat.ChatRepository.ASSISTANT_CHAT_ID)
                val summary = repo.getChat(movedId) ?: return@launch
                requestSwitch { openChat(summary) }
                refineMovedChatTitle(movedId, userMsg, firstAnswer, fallbackTitle, diagnosticOperationId)
            } finally {
                saveAsChatPending = false
            }
        }
    }

    fun renameChat(summary: ChatSummary, name: String) {
        ChatHandle.get()?.let { repo -> scope.launch { repo.renameChat(summary.id, name) } }
        if (summary.id == chatId) {
            chatTitle = name
            titleLocked = true
        }
    }

    /**
     * Переименование из окна «Информация о чате»: имя сразу фиксируется
     * (titleLocked — авто-именование больше не трогает) и, если диалог
     * сохранён, пишется в БД; несохранённый живёт только в памяти — имя
     * применится при сохранении (createChat читает chatTitle).
     */
    fun renameCurrentChat(name: String) {
        val clean = name.trim()
        if (clean.isEmpty()) return
        chatTitle = clean
        titleLocked = true
        val id = chatId ?: return
        ChatHandle.get()?.let { repo -> scope.launch { repo.renameChat(id, clean) } }
    }

    fun deleteSavedChat(id: String) {
        ChatScrollMemory.remove(id)
        ChatHandle.get()?.let { repo ->
            scope.launch {
                try {
                    repo.deleteChat(id)
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    Toast.makeText(context, R.string.chat_delete_failed, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun deleteChatFromList(summary: ChatSummary) {
        val wasCurrent = viewModel.turnSavers.discard(summary.id)
        if (viewModel.historyChatId == summary.id) {
            viewModel.historyJob?.cancel()
            viewModel.historyGeneration++
            viewModel.historyChatId = null
            viewModel.isLoadingHistory = false
        }
        deleteSavedChat(summary.id)
        if (summary.id == chatId || wasCurrent) {
            // Удалили открытый диалог — сбросить вид в пустой новый
            // (шторка остаётся: сброс её не закрывает).
            resetChat()
        }
    }

    /**
     * Стереть ходы из ленты, истории модели и БД. Лента и ходы усекаются после
     * успешного стирания БД: сбой записи не оставляет вид и БД в разных
     * состояниях, задание остаётся в очереди с кнопкой повтора. Стирание встаёт
     * в очередь записи: незаписанные ходы успевают доехать до БД и только потом
     * стираются, а ожидание сохранения при открытии чата ждёт и стирание.
     * Несохранённый черновик живёт только в памяти.
     * Диапазон стирания фиксируется в момент действия (по сообщениям ленты —
     * осиротевшая реплика без хода тоже входит): повтор сбойного задания записи
     * не трогает ходы, появившиеся позже, включая идущий стрим.
     * Возвращает задание очереди записи (по нему можно дождаться стирания)
     * или null, если стирание коснулось только памяти. [onFinished] зовётся после
     * успешного стирания — в том числе при повторе сбойного задания записи.
     */
    fun removeTurns(turnId: String, removal: TurnRemoval, onFinished: (() -> Unit)? = null): Job? {
        val doomedIds: Set<String> = when (removal) {
            TurnRemoval.ONE -> setOf(turnId)
            TurnRemoval.AFTER -> run {
                val lastItem = messages.indexOfLast { it.turnId == turnId }
                if (lastItem >= 0) messages.drop(lastItem + 1).mapNotNull { it.turnId }.toSet() else emptySet()
            }
            TurnRemoval.FROM -> run {
                val firstItem = messages.indexOfFirst { it.turnId == turnId }
                if (firstItem >= 0) messages.drop(firstItem).mapNotNull { it.turnId }.toSet() else setOf(turnId)
            }
        }
        val trim: () -> Unit = {
            turnStore.removeAll { it.id in doomedIds }
            messages.removeAll { it.turnId != null && it.turnId in doomedIds }
        }
        val repo = ChatHandle.get()
        val knownId = chatId
        val saver = if (knownId != null) viewModel.turnSavers.forChat(knownId) else viewModel.turnSavers.current
        if (repo == null || (knownId == null && !saver.hasSaveRequest)) {
            trim()
            onFinished?.invoke()
            return null
        }
        knownId?.let { viewModel.turnSavers.register(it, saver) }
        return saver.save(currentId = knownId, create = { knownId ?: error("Removal of an unpersisted chat") }) { id ->
            val anchorIndex = turnStore.indexOfFirst { it.id == turnId }
            val followingNow = if (anchorIndex >= 0) turnStore.drop(anchorIndex + 1) else emptyList()
            if (removal != TurnRemoval.ONE && anchorIndex >= 0 && followingNow.all { it.id in doomedIds }) {
                // Хвост после якоря не изменился — стирание одной операцией якоря.
                repo.deleteTurnsAfter(id, turnId)
                if (removal != TurnRemoval.AFTER) repo.deleteTurn(id, turnId)
            } else {
                // Появились более новые ходы (или хода нет в истории): стираем
                // только подтверждённый набор — как в момент действия.
                doomedIds.forEach { repo.deleteTurn(id, it) }
            }
            trim()
            onFinished?.invoke()
        }
    }

    /**
     * Удалить сообщение (ход целиком, с полотном «Ход работы»). Реплика без
     * записанного хода (отменённый пустой ход) удаляется только из ленты.
     */
    fun deleteTurnMessage(turnId: String) {
        removeTurns(turnId, TurnRemoval.ONE)
    }

    /**
     * Откатиться к сообщению: выбранный ход остаётся последним, все следующие
     * стираются безвозвратно. История для модели продолжается с выбранного хода.
     */
    fun rollbackToTurn(turnId: String) {
        removeTurns(turnId, TurnRemoval.AFTER)
    }

    /**
     * Повторить генерацию по сообщению: выбранный ход и все последующие удаляются,
     * генерация запускается заново с вводом выбранного сообщения. Реплика без
     * записанного хода (ошибка генерации) перезапускается так же. Повтор стартует
     * после успешного стирания — сразу или после «Повторить запись», если сначала
     * сбой записи: история следующего запроса не должна содержать стёртый ход.
     * Стоп и смена диалога отменяют и генерацию; подтверждённое стирание к тому
     * моменту уже не отменяется (повтор задания доводит его диапазон до конца —
     * как «Откатиться»). Если к моменту завершения стирания идёт другая генерация,
     * повтор не запускается — чужой стрим не затирается.
     */
    fun regenerateTurn(turnId: String) {
        if (isStreaming || viewModel.isLoadingHistory || saveAsChatPending) return
        val entry = turnStore.firstOrNull { it.id == turnId }
        val userItem = messages.firstOrNull { it.turnId == turnId && it.role == ChatRole.USER }
        val userMsg = entry?.turn?.userText ?: userItem?.answer ?: return
        val audio = entry?.turn?.userAudio ?: userItem?.audio
        if (userMsg.isEmpty() && audio == null) return
        // Контекст диалога на момент повтора: запоздавшее стирание не должно
        // отправить генерацию в другой диалог (см. проверку в onFinished).
        val contextChatId = chatId
        val contextGeneration = viewModel.historyGeneration
        var wrapper: Job? = null
        var continued = false
        var cancelled = false
        // До завершения стирания ход считается идущим: send() заблокирован (гонка
        // за историю), действия сообщений скрыты, кнопка стопа отменяет повтор.
        isStreaming = true
        // LAZY + start: streamJob получает Job до запуска тела — иначе
        // синхронно отработавший повтор затёр бы его своим Job (Main.immediate).
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                removeTurns(turnId, TurnRemoval.FROM, onFinished = {
                    // Повтор сбойного задания приходит позже, когда ход может быть
                    // занят другим стримом: чужой стрим не трогаем и не затираем.
                    val wrapperAlive = wrapper?.isActive == true
                    val busy = !wrapperAlive &&
                        (isStreaming || streamJob?.isActive == true || viewModel.isLoadingHistory)
                    val stale = cancelled ||
                        chatId != contextChatId ||
                        viewModel.historyGeneration != contextGeneration
                    if (!stale && !busy) {
                        continued = true
                        isStreaming = false
                        send(userMsg, audio)
                    } else if (!stale && busy && !cancelled) {
                        // Повтор пропущен: ход занят другой генерацией — не молча.
                        Toast.makeText(context, regenerateSkippedText, Toast.LENGTH_LONG).show()
                    }
                })?.join()
                if (!continued) {
                    isStreaming = false
                    streamJob = null
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                cancelled = true
                // Продолжение уже успело запустить стрим — его флаги не трогаем.
                if (!continued) {
                    isStreaming = false
                    streamJob = null
                }
                throw cancel
            }
        }
        wrapper = job
        streamJob = job
        job.start()
    }
    // Проверяем текущее состояние при входе и дальнейшие переходы offline→online.
    // Позиция — после launchTurn/send/cancelTurn: эффект их вызывает,
    // локальные fun видны только ниже объявления.
    LaunchedEffect(netHandle) {
        var wasOnline = false
        netHandle?.isOnline?.collect { online ->
            if (online && !wasOnline) {
                val retry = pendingRetry
                // Стэш снимаем только при фактическом потреблении: потерянный
                // ход не должен молча исчезнуть при гонке с активным стримом.
                if (retry != null && streamJob == null && isStreaming) {
                    pendingRetry = null
                    Toast.makeText(context, repeatingText, Toast.LENGTH_SHORT).show()
                    launchTurn(retry.text, retry.audio, retry.turnId)
                }
            }
            wasOnline = online
        }
    }
    // Перечитывание открытого диалога при возврате экрана чата в активное состояние:
    // ON_RESUME после фона (в т.ч. после записи Share или снимка ассистента) и
    // появление экрана при возврате на вкладку — у нового владельца не бывает
    // своего ON_RESUME, но addObserver при RESUMED диспатчит ON_RESUME сразу
    // («появление»). Старт перечитывания синхронен: isLoadingHistory выставлен
    // до возврата из эффекта, как и в openChat. Позиция — после refreshOpenChat:
    // эффект его вызывает, локальные fun видны только ниже объявления.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshOpenChat()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    // Запрос «открыть чат ассистента» (тап по уведомлению): тот же диалог, что и
    // строка ассистента в шторке, со сменой через защиту несохранённого черновика.
    LaunchedEffect(openAssistantChat) {
        if (!openAssistantChat) return@LaunchedEffect
        onOpenAssistantChatHandled()
        requestSwitch {
            openChat(
                ChatSummary(
                    id = ru.outsideproarts.oassist.core.data.chat.ChatRepository.ASSISTANT_CHAT_ID,
                    title = "",
                    kind = ChatKind.ASSISTANT,
                    mode = AssistMode.ASSISTANT,
                    createdAt = 0L,
                    updatedAt = 0L,
                ),
            )
        }
    }
    // Голосовой ввод: toggle-STT по тапу, hold-to-talk (STT/RAW), preview и
    // разрешения — общий контроллер (ядро поведения Chat и Share).
    val voiceInput = rememberVoiceInputController(
        stt = stt,
        audioIn = audioIn,
        strings = VoiceInputStrings(
            micDenied = micDeniedText,
            micEmpty = micEmptyText,
            micError = micErrorText,
            noRecognizer = noRecognizerText,
            btFallback = micBtFallbackText,
            voiceShort = voiceShortText,
        ),
        soundEnabled = soundEnabled,
        canCapture = !isStreaming && !viewModel.isLoadingHistory && !saveAsChatPending,
        isStreaming = isStreaming,
        onBargeIn = { cancelTurn() },
        stopSpeech = stopSpeech,
        onSendText = { text ->
            // Итог удержания/распознавания: при загрузке истории или переносе
            // сессии ассистента текст не теряется — уходит в поле ввода.
            if (viewModel.isLoadingHistory || saveAsChatPending) {
                input = TextFieldValue(text)
            } else {
                input = TextFieldValue("")
                send(text)
            }
        },
        onSendAudio = { audio -> send("", audio) },
        registerDestinationExit = registerDestinationExit,
    )

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ModalDrawerSheet {
                ChatPickerList(
                    chats = chats,
                    sortOrder = sortOrder,
                    onSortOrderChange = { order ->
                        SettingsHandle.get()?.let { settings ->
                            scope.launch { settings.setChatSort(order) }
                        }
                    },
                    onOpenChat = { requestSwitch { openChat(it) } },
                    onNewChat = { requestSwitch { startNewChat() } },
                    onRenameChat = ::renameChat,
                    onDeleteChat = ::deleteChatFromList,
                )
            }
        },
        modifier = modifier,
    ) {
        if (showChatInfo) {
            ChatInfoScreen(
                initialTitle = chatTitle,
                kind = chatKind,
                turns = turnStore.map { it.turn },
                onBack = { showChatInfo = false },
                onRename = ::renameCurrentChat,
            )
        } else {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(OAssistDimens.ScreenContentPadding)
                .navigationBarsPadding()
                .imePadding(),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = { uiScope.launch { drawerState.open() } },
                    modifier = Modifier.oassistTouchTarget(),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Menu,
                        contentDescription = stringResource(R.string.chat_open_list),
                    )
                }
                Text(
                    text = when {
                        chatKind == ChatKind.ASSISTANT -> {
                            stringResource(ru.outsideproarts.oassist.core.ui.R.string.chats_assistant_title)
                        }
                        chatTitle.isNotBlank() -> chatTitle
                        else -> stringResource(ru.outsideproarts.oassist.core.ui.R.string.chats_new)
                    },
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .weight(1f)
                        .oassistHeading()
                        .oassistTouchTarget()
                        .clickable { showChatInfo = true },
                )
                if (viewModel.turnSavers.hasFailures) {
                    TextButton(onClick = { viewModel.turnSavers.retryFailed() }) {
                        Text(stringResource(R.string.chat_save_failed_retry))
                    }
                }
                IconButton(
                    onClick = { moreMenuExpanded = true },
                    modifier = Modifier.oassistTouchTarget(),
                ) {
                    Icon(
                        imageVector = Icons.Filled.MoreVert,
                        contentDescription = stringResource(ru.outsideproarts.oassist.core.ui.R.string.ui_more),
                    )
                }
                DropdownMenu(
                    expanded = moreMenuExpanded,
                    onDismissRequest = { moreMenuExpanded = false },
                ) {
                    if (messages.isNotEmpty() && chatKind != ChatKind.ASSISTANT) {
                        if (chatId == null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.chat_save)) },
                                onClick = {
                                    moreMenuExpanded = false
                                    saveCurrentChat()
                                },
                            )
                        } else {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.chat_delete_current)) },
                                onClick = {
                                    moreMenuExpanded = false
                                    deleteCurrentAsk = true
                                },
                            )
                        }
                    }
                    if (chatKind == ChatKind.ASSISTANT && messages.isNotEmpty() &&
                        !isStreaming && !viewModel.isLoadingHistory && !saveAsChatPending
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.chat_save_as_chat)) },
                            onClick = {
                                moreMenuExpanded = false
                                saveAssistantSessionAsChat()
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = {
                            Text(stringResource(ru.outsideproarts.oassist.core.ui.R.string.ui_mode_settings))
                        },
                        onClick = {
                            moreMenuExpanded = false
                            onOpenModeSettings?.invoke(sendMode())
                        },
                    )
                }
            }

            // Лента всегда с весом: поле ввода прибито к низу и не гуляет.
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                val copier = rememberAnswerCopier()
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(OAssistDimens.ItemSpacing),
                ) {
                    if (messages.isEmpty()) {
                        item {
                            OAssistPanel(title = emptyTitle) {
                                Text(
                                    text = emptyBody,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    } else {
                        items(messages) { item ->
                            val canSpeak = speakText != null &&
                                item.role == ChatRole.ASSISTANT &&
                                item.answer.isNotBlank()
                            // Действия доступны только для записанных/завершённых ходов:
                            // во время стрима, загрузки истории и переноса сессии
                            // ассистента лента неизменяема.
                            val managedTurnId =
                                if (!isStreaming && !viewModel.isLoadingHistory && !saveAsChatPending) item.turnId else null
                            MessageBubble(
                                item = item,
                                // «Копировать» — только ответы агента с непустым текстом.
                                onCopy = if (item.role == ChatRole.ASSISTANT && item.answer.isNotBlank()) {
                                    { copier(item.answer) }
                                } else {
                                    null
                                },
                                onSpeak = if (canSpeak) {
                                    {
                                        speakText?.invoke(item.answer)
                                    }
                                } else {
                                    null
                                },
                                speakLabel = speakAnswerLabel,
                                onDelete = managedTurnId?.let { id -> ({ deleteTurnMessage(id) }) },
                                onRollback = managedTurnId
                                    ?.takeIf { id -> turnStore.indexOfFirst { it.id == id } in 0 until turnStore.size - 1 }
                                    ?.let { id -> ({ rollbackToTurn(id) }) },
                                onRegenerate = managedTurnId?.let { id -> ({ regenerateTurn(id) }) },
                                // Подтверждение нужно, только когда повтор унесёт
                                // последующие сообщения (выбранное — не последнее).
                                needsRegenerateConfirm = messages.indexOfLast { it.turnId == item.turnId } < messages.size - 1,
                            )
                        }
                    }
                }
                ChatScrollToEndButton(
                    state = scrollState,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(OAssistDimens.ItemSpacing),
                )
            }

            ru.outsideproarts.oassist.core.ui.components.ThinkingContextNotice(providerNotice != null)
            if (voiceInput.capturing) {
                // Статус захвата — уместный live region (не стрим контента).
                // Preview распознавания — здесь, не в поле ввода.
                val status = if (voiceInput.preview.isBlank()) listeningText else "$listeningText $voiceInput.preview"
                Text(
                    text = status,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }

            // Нижняя панель мессенджера: поле + одна action-кнопка
            // (Send / Stop / Mic). Войс — холд Mic, тап — toggle для TalkBack.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = OAssistDimens.ScreenPadding),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(OAssistDimens.DenseSpacing),
            ) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    label = { Text(inputLabel) },
                    modifier = Modifier.weight(1f),
                    maxLines = 4,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Text,
                        capitalization = KeyboardCapitalization.Sentences,
                    ),
                )
                val actionContent: String
                val actionIcon = when {
                    isStreaming -> {
                        actionContent = stopLabel
                        Icons.Default.Stop
                    }
                    voiceInput.capturing -> {
                        actionContent = stopLabel
                        Icons.Default.Stop
                    }
                    isSpeaking -> {
                        actionContent = stopSpeechLabel
                        Icons.Default.Stop
                    }
                    input.text.isBlank() -> {
                        actionContent = holdHintText
                        Icons.Default.Mic
                    }
                    else -> {
                        actionContent = sendLabel
                        Icons.AutoMirrored.Filled.Send
                    }
                }
                ChatInputButton(
                    icon = actionIcon,
                    label = if (input.text.isBlank() && !isStreaming && !voiceInput.capturing && !isSpeaking) {
                        "$micLabel. $holdHintText"
                    } else {
                        actionContent
                    },
                    holdLabel = holdActionLabel,
                    canStartHold = (input.text.isBlank() || isSpeaking) && !isStreaming && !voiceInput.capturing && !viewModel.isLoadingHistory && !saveAsChatPending,
                    holdEnabled = !isStreaming && !viewModel.isLoadingHistory && !saveAsChatPending &&
                        (input.text.isBlank() || voiceInput.capturing || isSpeaking || voiceInput.holdActive),
                    onVoiceAction = voiceInput::toggle,
                    onHoldStart = voiceInput::startHold,
                    onHoldRelease = voiceInput::releaseHold,
                    onHoldCancel = voiceInput::cancelHold,
                    voiceActionLabel = if (!isStreaming && (input.text.isBlank() || voiceInput.capturing || isSpeaking)) {
                        if (voiceInput.capturing) stopVoiceLabel else startVoiceLabel
                    } else {
                        null
                    },
                    voiceStateLabel = if (!isStreaming && (input.text.isBlank() || voiceInput.capturing || isSpeaking)) {
                        when {
                            voiceInput.capturing -> listeningText
                            isSpeaking -> speakingLabel
                            else -> micIdleLabel
                        }
                    } else {
                        null
                    },
                    onClick = {
                        if (isStreaming) {
                            // Стоп: отмена коллекции снимает стрим, паузу подтверждения и HTTP-запрос.
                            // Озвучку тоже гасим (barge-in): недоговорённое не должно дочитываться.
                            // Без job — снимает ожидание сети (см. cancelTurn).
                            cancelTurn()
                            return@ChatInputButton
                        }
                        if (voiceInput.capturing) {
                            voiceInput.toggle()
                            return@ChatInputButton
                        }
                        if (isSpeaking) {
                            stopSpeech?.invoke()
                            return@ChatInputButton
                        }
                        if (viewModel.isLoadingHistory || saveAsChatPending) return@ChatInputButton
                        if (input.text.isNotBlank()) {
                            val userMsg = input.text.trim()
                            input = TextFieldValue("")
                            voiceInput.clearPreview()
                            send(userMsg)
                        } else {
                            voiceInput.toggle()
                        }
                    },
                )
            }
        }
        }
    }

    pendingApproval?.let { (request, agent) ->
        ApprovalDialog(
            request = request,
            onDecision = { decision ->
                if (decision == ApprovalDecision.DENY || decision == ApprovalDecision.ALWAYS_DENY) {
                    sounds?.playIfEnabled(AgentSound.PERMISSION_DENIED, soundEnabled)
                }
                agent.resolveApproval(request.callId, decision)
                pendingApproval = null
            },
        )
    }

    pendingSwitch?.let { action ->
        ChatUnsavedDialog(
            onSaveAndContinue = {
                saveCurrentChat()
                action()
                pendingSwitch = null
            },
            onContinueWithoutSaving = {
                action()
                pendingSwitch = null
            },
            onDismiss = { pendingSwitch = null },
        )
    }
    if (deleteCurrentAsk) {
        ChatDeleteDialog(
            chatTitle = chatTitle.ifBlank {
                stringResource(ru.outsideproarts.oassist.core.ui.R.string.chats_new)
            },
            onConfirm = {
                deleteCurrentAsk = false
                val id = chatId
                id?.let { viewModel.turnSavers.discard(it) }
                // Удалённый диалог не должен остаться открытым: сброс вида
                // в пустой новый чат, затем удаление из списка.
                resetChat()
                if (id != null) {
                    val repo = ChatHandle.get()
                    if (repo != null) {
                        deleteSavedChat(id)
                    }
                }
            },
            onDismiss = { deleteCurrentAsk = false },
        )
    }
}

/**
 * Реплика ленты: общий пузырь [ChatMessageBubble] (полотно «Ход работы»,
 * голосовой плейсхолдер, действие «Копировать» на ответах агента, действие
 * «Озвучить ответ», действия «Удалить сообщение»/«Откатиться к этому
 * сообщению»/«Повторить» с подтверждением).
 */
@Composable
private fun MessageBubble(
    item: ChatItem,
    onCopy: (() -> Unit)? = null,
    onSpeak: (() -> Unit)?,
    speakLabel: String,
    onDelete: (() -> Unit)? = null,
    onRollback: (() -> Unit)? = null,
    onRegenerate: (() -> Unit)? = null,
    needsRegenerateConfirm: Boolean = true,
) {
    ChatMessageBubble(
        isUser = item.role == ChatRole.USER,
        answer = item.answer,
        audio = item.audio,
        work = item.work,
        usage = item.usage,
        onCopy = onCopy,
        onSpeak = onSpeak,
        speakLabel = speakLabel,
        isStreaming = item.isStreaming,
        onDelete = onDelete,
        onRollback = onRollback,
        onRegenerate = onRegenerate,
        needsRegenerateConfirm = needsRegenerateConfirm,
    )
}
