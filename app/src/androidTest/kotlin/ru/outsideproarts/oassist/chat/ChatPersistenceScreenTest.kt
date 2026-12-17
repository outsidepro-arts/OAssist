package ru.outsideproarts.oassist.chat

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import ru.outsideproarts.oassist.core.agent.AgentLoop
import ru.outsideproarts.oassist.core.agent.AgentSession
import ru.outsideproarts.oassist.core.data.chat.ChatHandle
import ru.outsideproarts.oassist.core.data.chat.ChatRepository
import ru.outsideproarts.oassist.core.model.AssistMode
import ru.outsideproarts.oassist.core.model.ChatKind
import ru.outsideproarts.oassist.core.model.ChatMessage
import ru.outsideproarts.oassist.core.model.ChatRole
import ru.outsideproarts.oassist.core.model.ModelInfo
import ru.outsideproarts.oassist.core.model.StoredTurn
import ru.outsideproarts.oassist.core.model.StoredTurnEntry
import ru.outsideproarts.oassist.core.net.NetworkHandle
import ru.outsideproarts.oassist.core.provider.ChatChunk
import ru.outsideproarts.oassist.core.provider.ModelClient
import ru.outsideproarts.oassist.core.provider.openai.ToolSchemaDto
import ru.outsideproarts.oassist.core.speech.VoiceHandle
import ru.outsideproarts.oassist.core.speech.CaptureState
import ru.outsideproarts.oassist.core.speech.CaptureMode
import ru.outsideproarts.oassist.core.speech.CaptureError
import ru.outsideproarts.oassist.core.speech.SttListener
import ru.outsideproarts.oassist.core.speech.BtInputDecision
import ru.outsideproarts.oassist.feature.chat.ChatScreen
import ru.outsideproarts.oassist.feature.chat.ChatSessionViewModel
import ru.outsideproarts.oassist.feature.chat.R as ChatR
import ru.outsideproarts.oassist.core.ui.R as UiR

@RunWith(AndroidJUnit4::class)
class ChatPersistenceScreenTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var activeVm: ChatSessionViewModel

    @Test fun reopeningWaitsForSavedHistoryBeforeTheNextModelRequest() = runBlocking {
        GatedExecutor().use { gate ->
            ChatPersistenceFixture(transactionExecutor = gate).use { fixture ->
                val id = fixture.repository.createChat(AssistMode.CHAT, "Source")
                withScreen(fixture, id, "Source", gate::releaseAll) { vm, requests ->
                    val pending = gate.pauseNext()
                    send("first")
                    assertTrue(pending.entered.await(10, TimeUnit.SECONDS))
                    open("Source")
                    compose.onNodeWithText(context.getString(ChatR.string.chat_input_hint)).performTextInput("second")
                    compose.onNodeWithContentDescription(context.getString(ChatR.string.chat_send)).performClick()
                    compose.runOnIdle {
                        assertEquals("second", vm.input.text)
                        assertEquals(1, requests.size)
                    }
                    pending.release.countDown()
                    try {
                        compose.waitUntil(10_000) { !vm.isLoadingHistory && vm.turnStore.map { it.turn.userText } == listOf("first") }
                    } catch (error: Throwable) {
                        throw AssertionError("id=${vm.chatId}, loading=${vm.isLoadingHistory}, turns=${vm.turnStore.map { it.turn.userText }}, db=${runBlocking { fixture.repository.loadTurns(id).map { it.userText } }}", error)
                    }
                    compose.onNodeWithContentDescription(context.getString(ChatR.string.chat_send)).performClick()
                    compose.waitUntil(10_000) { requests.size == 2 }
                    assertEquals(listOf("first", "answer"), requests.last().map { it.content })
                }
            }
        }
    }

    @Test fun lateHistoryCannotPopulateAnotherOpenedChat() = runBlocking {
        GatedExecutor().use { gate ->
            ChatPersistenceFixture(queryExecutor = gate).use { fixture ->
                val a = fixture.repository.createChat(AssistMode.CHAT, "Source")
                val b = fixture.repository.createChat(AssistMode.CHAT, "Target")
                fixture.repository.appendTurn(a, StoredTurn(userText = "from A", answer = "answer A"))
                fixture.repository.appendTurn(b, StoredTurn(userText = "from B", answer = "answer B"))
                withScreen(fixture, null, "", gate::releaseAll) { vm, _ ->
                    val pending = gate.pauseNext()
                    open("Source")
                    assertTrue(pending.entered.await(10, TimeUnit.SECONDS))
                    open("Target")
                    pending.release.countDown()
                    compose.waitUntil(10_000) { vm.turnStore.any { it.turn.userText == "from B" } }
                    compose.runOnIdle {
                        assertEquals(b, vm.chatId)
                        assertEquals(listOf("from B"), vm.turnStore.map { it.turn.userText })
                    }
                }
            }
        }
    }

    @Test fun saveAndContinueDoesNotChangeTheTargetOrItsMode() = runBlocking {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
            ChatPersistenceFixture().use { fixture ->
                fixture.repository.replaceAssistantTurns { emptyList() }
                val target = ChatRepository.ASSISTANT_CHAT_ID
                fixture.repository.onDiagnosticBind = { _, _ ->
                    entered.countDown()
                    check(resume.await(15, TimeUnit.SECONDS))
                }
                withScreen(fixture, null, "Source", { resume.countDown() }) { vm, _ ->
                    compose.runOnIdle { vm.autoSaveChats = false }
                    send("original")
                    compose.onNodeWithContentDescription(context.getString(ChatR.string.chat_open_list)).performClick()
                    chatRow(context.getString(UiR.string.chats_assistant_title)).performClick()
                    compose.onNodeWithText(context.getString(UiR.string.chats_unsaved_save)).performClick()
                    assertTrue(entered.await(10, TimeUnit.SECONDS))
                    try {
                        compose.waitUntil(10_000) { vm.chatId == target }
                    } catch (error: Throwable) {
                        throw AssertionError("manual save: current=${vm.chatId}, kind=${vm.chatKind}, loading=${vm.isLoadingHistory}, turns=${vm.turnStore.map { it.turn.userText }}", error)
                    }
                    resume.countDown()
                    compose.waitUntil(10_000) { runBlocking { fixture.repository.observeChats().first().size == 2 } }
                    // Wait for the source's full save, not merely the chat row insertion.
                    val source = runBlocking { fixture.repository.observeChats().first().single { it.id != target } }
                    compose.waitUntil(10_000) { runBlocking { fixture.repository.loadTurns(source.id).size == 1 } }
                    compose.runOnIdle {
                        assertEquals(target, vm.chatId)
                        assertEquals(ChatKind.ASSISTANT, vm.chatKind)
                    }
                    runBlocking {
                        assertEquals(AssistMode.CHAT, fixture.repository.getChat(source.id)!!.mode)
                        assertEquals(listOf("original"), fixture.repository.loadTurns(source.id).map { it.userText })
                        assertTrue(fixture.repository.loadTurns(target).isEmpty())
                    }
                }
            }
    }

    @Test fun saveAsChatMovesAssistantSessionToNewChatAndOpensIt() = runBlocking {
        ChatPersistenceFixture().use { fixture ->
            fixture.repository.replaceAssistantTurns {
                listOf(StoredTurnEntry("turn-a", StoredTurn(userText = "вопрос", answer = "ответ")))
            }
            withScreen(fixture, ChatRepository.ASSISTANT_CHAT_ID, "") { vm, _ ->
                compose.waitUntil(10_000) {
                    vm.chatKind == ChatKind.ASSISTANT && vm.turnStore.isNotEmpty()
                }
                compose.onNodeWithContentDescription(context.getString(UiR.string.ui_more)).performClick()
                compose.onNodeWithText(context.getString(ChatR.string.chat_save_as_chat)).performClick()
                compose.waitUntil(10_000) {
                    vm.chatId != null && vm.chatId != ChatRepository.ASSISTANT_CHAT_ID && !vm.isLoadingHistory
                }
                val movedId = vm.chatId!!
                compose.runOnIdle {
                    assertEquals(ChatKind.REGULAR, vm.chatKind)
                    // Название — placeholder от первого сообщения (генерация
                    // моделью в тесте не запускается: AgentFactory не зарегистрирован).
                    assertEquals("вопрос", vm.chatTitle)
                }
                compose.waitUntil(10_000) {
                    runBlocking {
                        fixture.repository.getChat(ChatRepository.ASSISTANT_CHAT_ID) == null &&
                            fixture.repository.loadTurns(movedId).size == 1
                    }
                }
                runBlocking {
                    val summary = fixture.repository.getChat(movedId)!!
                    assertEquals(ChatKind.REGULAR, summary.kind)
                    assertEquals("вопрос", summary.title)
                    assertEquals(listOf("вопрос"), fixture.repository.loadTurns(movedId).map { it.userText })
                    assertNull(fixture.repository.getChat(ChatRepository.ASSISTANT_CHAT_ID))
                }
                // Запись «Ассистент» исчезла из списка чатов, перенесённый чат в нём.
                compose.onNodeWithContentDescription(context.getString(ChatR.string.chat_open_list)).performClick()
                assertTrue(
                    compose.onAllNodesWithText(context.getString(UiR.string.chats_assistant_title))
                        .fetchSemanticsNodes().isEmpty(),
                )
                assertTrue(
                    compose.onAllNodes(chatRowMatcher("вопрос")).fetchSemanticsNodes().isNotEmpty(),
                )
            }
        }
    }

    @Test fun saveAsChatIsNotOfferedForRegularChats() = runBlocking {
        ChatPersistenceFixture().use { fixture ->
            val id = fixture.repository.createChat(AssistMode.CHAT, "Source")
            fixture.repository.appendTurn(id, StoredTurn(userText = "вопрос", answer = "ответ"))
            withScreen(fixture, id, "Source") { vm, _ ->
                compose.waitUntil(10_000) { vm.turnStore.isNotEmpty() }
                compose.onNodeWithContentDescription(context.getString(UiR.string.ui_more)).performClick()
                assertTrue(
                    compose.onAllNodesWithText(context.getString(ChatR.string.chat_save_as_chat))
                        .fetchSemanticsNodes().isEmpty(),
                )
                assertTrue(
                    compose.onAllNodesWithText(context.getString(ChatR.string.chat_delete_current))
                        .fetchSemanticsNodes().isNotEmpty(),
                )
            }
        }
    }

    /** Регрессия гонки переноса: отправка во время переноса не запускает ход
     *  (иначе он ушёл бы в уже стёртый слот) и не теряет введённый текст. */
    @Test fun sendingDuringAssistantMoveIsIgnoredAndInputSurvives() = runBlocking {
        GatedExecutor().use { gate ->
            ChatPersistenceFixture(transactionExecutor = gate).use { fixture ->
                fixture.repository.replaceAssistantTurns {
                    listOf(StoredTurnEntry("turn-a", StoredTurn(userText = "вопрос", answer = "ответ")))
                }
                withScreen(fixture, ChatRepository.ASSISTANT_CHAT_ID, "", gate::releaseAll) { vm, requests ->
                    compose.waitUntil(10_000) {
                        vm.chatKind == ChatKind.ASSISTANT && vm.turnStore.isNotEmpty()
                    }
                    val pending = gate.pauseNext()
                    compose.onNodeWithContentDescription(context.getString(UiR.string.ui_more)).performClick()
                    compose.onNodeWithText(context.getString(ChatR.string.chat_save_as_chat)).performClick()
                    assertTrue(pending.entered.await(10, TimeUnit.SECONDS))
                    compose.onNodeWithText(context.getString(ChatR.string.chat_input_hint))
                        .performTextInput("не потеряется")
                    compose.onNodeWithContentDescription(context.getString(ChatR.string.chat_send)).performClick()
                    compose.runOnIdle {
                        assertEquals("не потеряется", vm.input.text)
                        assertTrue(requests.isEmpty())
                    }
                    // Действия сообщений на время переноса скрыты: стирание/откат/
                    // повтор не должны дёргать уже стёртый слот.
                    val destructive = listOf(
                        context.getString(UiR.string.msg_action_delete),
                        context.getString(UiR.string.msg_action_rollback),
                        context.getString(UiR.string.msg_action_regenerate),
                    )
                    assertTrue(messageActionLabels().none { it in destructive })
                    pending.release.countDown()
                    compose.waitUntil(20_000) {
                        vm.chatId != null && vm.chatId != ChatRepository.ASSISTANT_CHAT_ID && !vm.isLoadingHistory
                    }
                    // Сообщение уходит уже в созданный чат.
                    compose.onNodeWithContentDescription(context.getString(ChatR.string.chat_send)).performClick()
                    compose.waitUntil(10_000) { requests.size == 1 && !vm.isStreaming }
                    val movedId = vm.chatId!!
                    compose.waitUntil(10_000) {
                        runBlocking { fixture.repository.loadTurns(movedId).size == 2 }
                    }
                    assertEquals(
                        listOf("вопрос", "не потеряется"),
                        runBlocking { fixture.repository.loadTurns(movedId).map { it.userText } },
                    )
                    assertNull(runBlocking { fixture.repository.getChat(ChatRepository.ASSISTANT_CHAT_ID) })
                    // В перенесённом чате действия сообщений снова доступны.
                    compose.waitUntil(10_000) {
                        messageActionLabels().contains(context.getString(UiR.string.msg_action_regenerate))
                    }
                }
            }
        }
    }

    @Test fun failedAppendRetainsBothTurnsAndRetriesWithoutDuplication() = runBlocking {
        ChatPersistenceFixture().use { fixture ->
            val id = fixture.repository.createChat(AssistMode.CHAT, "Source")
            fixture.database.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_turn BEFORE INSERT ON turns BEGIN SELECT RAISE(ABORT, 'fixture write failure'); END",
            )
            withScreen(fixture, id, "Source") { vm, _ ->
                send("first")
                compose.waitUntil(10_000) { compose.onAllNodesWithText(context.getString(ChatR.string.chat_save_failed_retry)).fetchSemanticsNodes().isNotEmpty() }
                send("second")
                assertTrue(runBlocking { fixture.repository.loadTurns(id).isEmpty() })
                assertEquals(listOf("first", "second"), vm.turnStore.map { it.turn.userText })
                fixture.database.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_turn")
                compose.onNodeWithText(context.getString(ChatR.string.chat_save_failed_retry)).performClick()
                compose.waitUntil(10_000) { runBlocking { fixture.repository.loadTurns(id).size == 2 } }
                assertEquals(listOf("first", "second"), runBlocking { fixture.repository.loadTurns(id).map { it.userText } })
            }
        }
    }

    @Test fun failedReadKeepsTheCurrentHistoryAndCanBeRetried() = runBlocking {
        ChatPersistenceFixture().use { fixture ->
            val source = fixture.repository.createChat(AssistMode.CHAT, "Source")
            val target = fixture.repository.createChat(AssistMode.CHAT, "Target")
            fixture.repository.appendTurn(source, StoredTurn(userText = "source turn"))
            fixture.repository.appendTurn(target, StoredTurn(userText = "target turn"))
            withScreen(fixture, null, "") { vm, _ ->
                open("Source")
                compose.waitUntil(10_000) { !vm.isLoadingHistory && vm.chatId == source }
                val db = fixture.database.openHelper.writableDatabase
                db.execSQL("ALTER TABLE turns RENAME TO unavailable_turns")
                try {
                    open("Target")
                    compose.waitUntil(10_000) { !vm.isLoadingHistory }
                    compose.runOnIdle {
                        assertEquals(source, vm.chatId)
                        assertEquals(listOf("source turn"), vm.turnStore.map { it.turn.userText })
                    }
                } finally {
                    db.execSQL("ALTER TABLE unavailable_turns RENAME TO turns")
                }
                open("Target")
                compose.waitUntil(10_000) { !vm.isLoadingHistory && vm.chatId == target }
                assertEquals(listOf("target turn"), vm.turnStore.map { it.turn.userText })
            }
        }
    }

    @Test fun partiallySavedManualChatRetriesOnlyTheFailedAndFollowingTurns() = runBlocking {
        ChatPersistenceFixture().use { fixture ->
            val target = fixture.repository.createChat(AssistMode.CHAT, "Target")
            withScreen(fixture, null, "Source") { vm, _ ->
                compose.runOnIdle { vm.autoSaveChats = false }
                send("first")
                send("second")
                send("third")
                val db = fixture.database.openHelper.writableDatabase
                db.execSQL("CREATE TRIGGER fail_second BEFORE INSERT ON turns WHEN NEW.payload LIKE '%second%' BEGIN SELECT RAISE(ABORT, 'fixture second turn failure'); END")
                compose.onNodeWithContentDescription(context.getString(ChatR.string.chat_open_list)).performClick()
                chatRow("Target").performClick()
                compose.onNodeWithText(context.getString(UiR.string.chats_unsaved_save)).performClick()
                compose.waitUntil(10_000) { vm.chatId == target && compose.onAllNodesWithText(context.getString(ChatR.string.chat_save_failed_retry)).fetchSemanticsNodes().isNotEmpty() }
                val source = runBlocking { fixture.repository.observeChats().first().single { it.id != target } }
                assertEquals(listOf("first"), runBlocking { fixture.repository.loadTurns(source.id).map { it.userText } })
                db.execSQL("DROP TRIGGER fail_second")
                compose.onNodeWithText(context.getString(ChatR.string.chat_save_failed_retry)).performClick()
                compose.waitUntil(10_000) { runBlocking { fixture.repository.loadTurns(source.id).size == 3 } }
                assertEquals(listOf("first", "second", "third"), runBlocking { fixture.repository.loadTurns(source.id).map { it.userText } })
                assertEquals(2, runBlocking { fixture.repository.observeChats().first().size })
                compose.runOnIdle {
                    assertEquals(target, vm.chatId)
                    assertTrue(vm.turnStore.isEmpty())
                }
            }
        }
    }

    @Test fun failedCreationRetriesOneChatAndAllPendingTurns() = runBlocking {
        ChatPersistenceFixture().use { fixture ->
            fixture.database.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_chat BEFORE INSERT ON chats BEGIN SELECT RAISE(ABORT, 'fixture create failure'); END",
            )
            withScreen(fixture, null, "Source") { vm, _ ->
                compose.runOnIdle { vm.autoSaveChats = true }
                send("first")
                compose.waitUntil(10_000) { compose.onAllNodesWithText(context.getString(ChatR.string.chat_save_failed_retry)).fetchSemanticsNodes().isNotEmpty() }
                send("second")
                assertEquals(null, vm.chatId)
                assertTrue(runBlocking { fixture.repository.observeChats().first().isEmpty() })
                fixture.database.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_chat")
                compose.onNodeWithText(context.getString(ChatR.string.chat_save_failed_retry)).performClick()
                compose.waitUntil(10_000) { vm.chatId != null && runBlocking { fixture.repository.loadTurns(vm.chatId!!).size == 2 } }
                assertEquals(1, runBlocking { fixture.repository.observeChats().first().size })
                assertEquals(listOf("first", "second"), runBlocking { fixture.repository.loadTurns(vm.chatId!!).map { it.userText } })
            }
        }
    }

    @Test fun deletingPublishedChatBeforeFirstAppendResetsItsUnsavedScreen() = runBlocking {
        GatedExecutor().use { gate ->
            // Room otherwise reuses the transaction executor for queries: holding the
            // first append could also prevent the published chat from reaching the UI.
            GatedExecutor().use { queries ->
                ChatPersistenceFixture(transactionExecutor = gate, queryExecutor = queries).use { fixture ->
                    val blocked = AtomicReference<GatedExecutor.Gate?>()
                    fixture.repository.onDiagnosticBind = { _, _ ->
                        if (blocked.get() == null) blocked.set(gate.pauseNext())
                    }
                    withScreen(fixture, null, "Source", gate::releaseAll) { vm, _ ->
                        compose.runOnIdle { vm.autoSaveChats = true }
                        send("first")
                        compose.waitUntil(10_000) { blocked.get() != null }
                        val pendingAppend = checkNotNull(blocked.get())
                        assertTrue(pendingAppend.entered.await(10, TimeUnit.SECONDS))
                        compose.runOnIdle {
                            assertEquals(null, vm.chatId)
                            assertEquals(listOf("first"), vm.turnStore.map { it.turn.userText })
                            assertTrue(vm.messages.isNotEmpty())
                        }
                        compose.onNodeWithContentDescription(context.getString(ChatR.string.chat_open_list)).performClick()
                        deleteFromDrawer("Source")
                        assertEquals("First append must remain blocked until deletion is confirmed", 1L, pendingAppend.release.count)
                        pendingAppend.release.countDown()
                        compose.waitUntil(10_000) { runBlocking { fixture.repository.observeChats().first().isEmpty() } }
                        compose.runOnIdle {
                            assertEquals(null, vm.chatId)
                            assertTrue(vm.turnStore.isEmpty())
                            assertTrue(vm.messages.isEmpty())
                        }
                    }
                }
            }
        }
    }

    @Test fun deletingTheLoadingTargetCannotReopenItOnLateRead() = runBlocking {
        GatedExecutor().use { gate ->
            ChatPersistenceFixture(queryExecutor = gate).use { fixture ->
                val source = fixture.repository.createChat(AssistMode.CHAT, "Source")
                val target = fixture.repository.createChat(AssistMode.CHAT, "Target")
                fixture.repository.appendTurn(target, StoredTurn(userText = "target turn"))
                withScreen(fixture, source, "Source", gate::releaseAll) { vm, _ ->
                    val pending = gate.pauseNext()
                    open("Target")
                    assertTrue(pending.entered.await(10, TimeUnit.SECONDS))
                    compose.onNodeWithContentDescription(context.getString(ChatR.string.chat_open_list)).performClick()
                    deleteFromDrawer("Target")
                    pending.release.countDown()
                    compose.waitUntil(10_000) { runBlocking { fixture.repository.getChat(target) == null } }
                    compose.runOnIdle {
                        assertEquals(source, vm.chatId)
                        assertTrue(vm.turnStore.isEmpty())
                        assertTrue(!vm.isLoadingHistory)
                    }
                }
            }
        }
    }

    @Test fun sortMenuReordersRowsAndKeepsAssistantPinned() = runBlocking {
        var timestamp = 0L
        ChatPersistenceFixture(clock = { timestamp }).use { fixture ->
            timestamp = 3000L
            fixture.repository.createChat(AssistMode.CHAT, "Apple")
            timestamp = 1000L
            fixture.repository.createChat(AssistMode.CHAT, "Banana")
            timestamp = 2000L
            fixture.repository.createChat(AssistMode.CHAT, "Cherry")
            timestamp = 4000L
            fixture.repository.replaceAssistantTurns {
                listOf(StoredTurnEntry("assistant-turn", StoredTurn(userText = "assistant turn")))
            }
            withScreen(fixture, null, "") { _, _ ->
                compose.onNodeWithContentDescription(context.getString(ChatR.string.chat_open_list)).performClick()
                val assistant = context.getString(UiR.string.chats_assistant_title)
                // Каждый режим выбирается явно: результат не зависит от сохранённого выбора.
                // Каждое переключение переставляет строки — режим доказан перестановкой,
                // а не совпадением с исходным порядком выдачи.
                selectSort(context.getString(UiR.string.chats_sort_alphabetical))
                compose.waitUntil(10_000) {
                    drawerOrder(assistant) == listOf(assistant, "Apple", "Banana", "Cherry")
                }
                selectSort(context.getString(UiR.string.chats_sort_date_asc))
                compose.waitUntil(10_000) {
                    drawerOrder(assistant) == listOf(assistant, "Banana", "Cherry", "Apple")
                }
                selectSort(context.getString(UiR.string.chats_sort_date_desc))
                compose.waitUntil(10_000) {
                    drawerOrder(assistant) == listOf(assistant, "Apple", "Cherry", "Banana")
                }
                // Запрос фильтрует список (релевантность), очистка возвращает сортировку.
                compose.onNode(
                    hasText(context.getString(UiR.string.chats_search_hint)) and hasSetTextAction(),
                ).performTextInput("Cherry")
                compose.waitUntil(10_000) {
                    runCatching { chatRow("Cherry").fetchSemanticsNode() }.isSuccess &&
                        runCatching { chatRow("Apple").fetchSemanticsNode() }.isFailure
                }
                compose.onNode(
                    hasText(context.getString(UiR.string.chats_search_hint)) and hasSetTextAction(),
                ).performTextClearance()
                compose.waitUntil(10_000) {
                    drawerOrder(assistant) == listOf(assistant, "Apple", "Cherry", "Banana")
                }
            }
        }
    }

    /** Accessibility-действия строки списка чатов: переименовать и удалить. */
    @Test fun chatRowExposesRenameAndDeleteAccessibilityActions() = runBlocking {
        ChatPersistenceFixture().use { fixture ->
            fixture.repository.createChat(AssistMode.CHAT, "Apple")
            withScreen(fixture, null, "") { _, _ ->
                compose.onNodeWithContentDescription(context.getString(ChatR.string.chat_open_list)).performClick()
                compose.waitUntil(10_000) { compose.onAllNodes(chatRowMatcher("Apple")).fetchSemanticsNodes().size == 1 }
                val actions = compose.onNode(chatRowMatcher("Apple")).fetchSemanticsNode()
                    .config[SemanticsActions.CustomActions]
                    .map { action -> action.label }
                assertEquals(
                    listOf(
                        context.getString(UiR.string.chats_action_rename),
                        context.getString(UiR.string.chats_action_delete),
                    ),
                    actions,
                )
            }
        }
    }

    /**
     * Тап по сессионному уведомлению ассистента: главное окно открывает диалог
     * ассистента — тот же, что и строка ассистента в шторке.
     */
    @Test fun notificationRequestOpensAssistantChat() = runBlocking {
        ChatPersistenceFixture().use { fixture ->
            withScreen(fixture, null, "Draft", openAssistantChat = true) { vm, _ ->
                compose.waitUntil(10_000) {
                    vm.chatId == ChatRepository.ASSISTANT_CHAT_ID && vm.chatKind == ChatKind.ASSISTANT
                }
                compose.runOnIdle {
                    assertEquals(ChatRepository.ASSISTANT_CHAT_ID, vm.chatId)
                    assertEquals(ChatKind.ASSISTANT, vm.chatKind)
                }
            }
        }
    }

    /**
     * Меню «Ещё» в шапке: «Удалить чат»/«Сохранить чат» — по состоянию диалога
     * (сохранённый чат, закреплённый ассистент — без обоих), «Настройки режима» —
     * постоянный пункт, открывающий режим текущего чата.
     */
    @Test fun headerMoreMenuHoldsDeleteAndModeSettingsForSavedChat() = runBlocking {
        val requestedModes = mutableListOf<AssistMode>()
        ChatPersistenceFixture().use { fixture ->
            val id = fixture.repository.createChat(AssistMode.CHAT, "Saved")
            fixture.repository.appendTurn(id, StoredTurn(userText = "first", answer = "answer first"))
            withScreen(fixture, id, "Saved", onOpenModeSettings = { requestedModes.add(it) }) { vm, _ ->
                compose.waitUntil(10_000) { vm.turnStore.size == 1 }
                compose.onNodeWithContentDescription(context.getString(UiR.string.ui_more)).performClick()
                // Сохранённый чат: доступно удаление, сохранять нечего.
                compose.onNodeWithText(context.getString(ChatR.string.chat_delete_current)).assertExists()
                compose.onNodeWithText(context.getString(ChatR.string.chat_save)).assertDoesNotExist()
                compose.onNodeWithText(context.getString(UiR.string.ui_mode_settings)).performClick()
                compose.runOnIdle { assertEquals(listOf(AssistMode.CHAT), requestedModes) }
                // Закреплённый ассистент: сохранять/удалять нельзя и при сообщениях.
                vm.chatKind = ChatKind.ASSISTANT
                compose.onNodeWithContentDescription(context.getString(UiR.string.ui_more)).performClick()
                compose.onNodeWithText(context.getString(ChatR.string.chat_save)).assertDoesNotExist()
                compose.onNodeWithText(context.getString(ChatR.string.chat_delete_current)).assertDoesNotExist()
                compose.onNodeWithText(context.getString(UiR.string.ui_mode_settings)).performClick()
                compose.runOnIdle {
                    assertEquals(listOf(AssistMode.CHAT, AssistMode.ASSISTANT), requestedModes)
                }
            }
        }
    }

    /** Меню «Ещё» несохранённого черновика: доступно сохранение, удаления нет. */
    @Test fun headerMoreMenuHoldsSaveForUnsavedDraft() = runBlocking {
        ChatPersistenceFixture().use { fixture ->
            withScreen(fixture, null, "Draft") { vm, _ ->
                vm.autoSaveChats = false
                send("draft message")
                compose.waitUntil(10_000) { vm.messages.isNotEmpty() && vm.chatId == null }
                compose.onNodeWithContentDescription(context.getString(UiR.string.ui_more)).performClick()
                compose.onNodeWithText(context.getString(ChatR.string.chat_save)).assertExists()
                compose.onNodeWithText(context.getString(ChatR.string.chat_delete_current)).assertDoesNotExist()
            }
        }
    }

    private fun selectSort(label: String) {
        compose.onNodeWithContentDescription(context.getString(UiR.string.chats_sort_label)).performClick()
        compose.onNodeWithText(label).performClick()
        compose.waitForIdle()
    }

    /**
     * Заголовки строк шторки сверху вниз: закреплённый ассистент + три чата.
     * Отсутствующая строка уходит вниз: условие [androidx.compose.ui.test.junit4.ComposeTestRule.waitUntil]
     * переживает частичную перекомпозицию без исключений.
     */
    private fun drawerOrder(assistantTitle: String): List<String> =
        listOf(assistantTitle, "Apple", "Banana", "Cherry")
            .sortedBy {
                runCatching { chatRow(it).fetchSemanticsNode().boundsInRoot.center.y }
                    .getOrNull() ?: Float.MAX_VALUE
            }

    private fun deleteFromDrawer(title: String) {
        val row = chatRowMatcher(title)
        compose.waitUntil(10_000) { compose.onAllNodes(row).fetchSemanticsNodes().size == 1 }
        // Удержание на строке открывает меню действий (semantic-двойник жеста).
        compose.onNode(row).performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithText(context.getString(UiR.string.chats_action_delete)).performClick()
        compose.onNodeWithText(context.getString(UiR.string.chats_delete_confirm)).performClick()
    }

    @Test fun recognitionFinishingDuringHistoryLoadKeepsItsTextAsDraft() = runBlocking {
        val original = checkNotNull(VoiceHandle.get())
        val voice = DelayedVoice(original)
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.RECORD_AUDIO)
        VoiceHandle.register(voice)
        try {
            GatedExecutor().use { gate ->
                ChatPersistenceFixture(queryExecutor = gate).use { fixture ->
                    val target = fixture.repository.createChat(AssistMode.CHAT, "Target")
                    withScreen(fixture, null, "", gate::releaseAll) { vm, requests ->
                        compose.onNode(hasContentDescription(context.getString(ChatR.string.chat_mic), substring = true)).performClick()
                        compose.waitUntil(10_000) { voice.listener != null }
                        val pending = gate.pauseNext()
                        open("Target")
                        assertTrue(pending.entered.await(10, TimeUnit.SECONDS))
                        compose.onNodeWithContentDescription(context.getString(ChatR.string.chat_stop)).performClick()
                        compose.runOnIdle { assertEquals(1, voice.stops) }
                        compose.runOnIdle {
                            voice.state.value = CaptureState.Idle
                            checkNotNull(voice.listener).onFinal("recognized draft")
                        }
                        compose.runOnIdle {
                            assertEquals("recognized draft", vm.input.text)
                            assertTrue(requests.isEmpty())
                        }
                        pending.release.countDown()
                        compose.waitUntil(10_000) { !vm.isLoadingHistory && vm.chatId == target }
                        assertEquals("recognized draft", vm.input.text)
                    }
                }
            }
        } finally {
            VoiceHandle.register(original)
        }
    }

    private class DelayedVoice(original: VoiceHandle) : VoiceHandle by original {
        val state = MutableStateFlow<CaptureState>(CaptureState.Idle)
        var listener: SttListener? = null
        var stops = 0
        override fun captureState() = state
        override fun isSttAvailable(recognizerComponent: String?) = true
        override fun bluetoothInputDecision(enabled: Boolean) = BtInputDecision.USE_MIC
        override fun startStt(language: String, listener: SttListener, recognizerComponent: String?, bluetoothInput: Boolean): CaptureError? {
            this.listener = listener
            state.value = CaptureState.Listening(CaptureMode.STT, 0L)
            return null
        }
        override fun cancelStt() { state.value = CaptureState.Idle }
        override fun stopStt() { stops += 1; state.value = CaptureState.Idle }
    }

    private fun open(title: String) {
        compose.onNodeWithContentDescription(context.getString(ChatR.string.chat_open_list)).performClick()
        chatRow(title).performClick()
    }

    private fun chatRow(title: String) = compose.onNode(chatRowMatcher(title))

    private fun chatRowMatcher(title: String) = hasText(title) and SemanticsMatcher("chat summary with its date") {
        (it.config.getOrNull(SemanticsProperties.Text)?.size ?: 0) > 1
    }

    private fun send(text: String) {
        compose.onNodeWithText(context.getString(ChatR.string.chat_input_hint)).performTextInput(text)
        compose.onNodeWithContentDescription(context.getString(ChatR.string.chat_send)).performClick()
        compose.waitForIdle()
        compose.waitUntil(10_000) { !activeVm.isStreaming }
    }

    /** Метки custom-действий тел сообщений (дубли меню по удержанию). */
    private fun messageActionLabels(): List<String> =
        compose.onAllNodes(SemanticsMatcher("message custom actions") {
            it.config.getOrNull(SemanticsActions.CustomActions) != null
        }).fetchSemanticsNodes().flatMap { node ->
            node.config[SemanticsActions.CustomActions].mapNotNull { it.label }
        }

    private fun withScreen(
        fixture: ChatPersistenceFixture,
        id: String?,
        title: String,
        releasePending: () -> Unit = {},
        openAssistantChat: Boolean = false,
        onOpenModeSettings: ((AssistMode) -> Unit)? = null,
        action: (ChatSessionViewModel, MutableList<List<ChatMessage>>) -> Unit,
    ) {
        val previousRepository = checkNotNull(ChatHandle.get())
        val previousNetwork = checkNotNull(NetworkHandle.get())
        val requests = mutableListOf<List<ChatMessage>>()
        val vm = ChatSessionViewModel().apply { chatId = id; chatTitle = title; titleLocked = true }
        activeVm = vm
        val visible = mutableStateOf(true)
        val client = object : ModelClient {
            override suspend fun fetchModels(): List<ModelInfo> = emptyList()
            override fun chatCompletionStream(modelId: String, messages: List<ChatMessage>, tools: List<ToolSchemaDto>, reasoningEnabled: Boolean) = flow {
                emit(ChatChunk.Content("answer"))
                emit(ChatChunk.Finish("stop"))
            }
        }
        ChatHandle.register(fixture.repository)
        NetworkHandle.register(object : NetworkHandle { override val isOnline = MutableStateFlow(true) })
        try {
            compose.setContent {
                MaterialTheme {
                    if (visible.value) {
                    ChatScreen(
                        viewModel = vm,
                        soundEnabled = false,
                        openAssistantChat = openAssistantChat,
                        onOpenModeSettings = onOpenModeSettings,
                        sendMessage = { _, text, history, _, callback, pinCallback ->
                            requests.add(history)
                            val agent = AgentLoop(client, diagnostics = ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics)
                            AgentSession(agent.stream("fixture", null, history, text, onTurnMessages = callback, onPinChange = pinCallback), agent)
                        },
                    )
                    }
                }
            }
            compose.waitForIdle()
            // Экран перечитывает открытый диалог при появлении — дождаться готовности.
            compose.waitUntil(10_000) { !vm.isLoadingHistory }
            action(vm, requests)
        } finally {
            releasePending()
            compose.runOnIdle { visible.value = false; vm.scope.cancel() }
            compose.waitForIdle()
            ChatHandle.register(previousRepository)
            NetworkHandle.register(previousNetwork)
        }
    }

    private class GatedExecutor : java.util.concurrent.Executor, AutoCloseable {
        class Gate {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
        }
        private val executor = Executors.newSingleThreadExecutor()
        private val next = AtomicReference<Gate?>()
        private val gates = mutableListOf<Gate>()
        fun pauseNext(): Gate = Gate().also { check(next.compareAndSet(null, it)); gates.add(it) }
        override fun execute(command: Runnable) {
            val gate = next.getAndSet(null)
            executor.execute {
                if (gate != null) {
                    gate.entered.countDown()
                    check(gate.release.await(15, TimeUnit.SECONDS))
                }
                command.run()
            }
        }
        override fun close() {
            releaseAll()
            executor.shutdown()
            check(executor.awaitTermination(15, TimeUnit.SECONDS))
        }
        fun releaseAll() { gates.forEach { it.release.countDown() } }
    }
}
