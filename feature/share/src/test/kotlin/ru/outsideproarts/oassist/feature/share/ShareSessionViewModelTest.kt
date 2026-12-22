package ru.outsideproarts.oassist.feature.share

import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import ru.outsideproarts.oassist.core.agent.*
import ru.outsideproarts.oassist.core.model.*
import ru.outsideproarts.oassist.core.net.NetworkHandle
import ru.outsideproarts.oassist.core.provider.*
import ru.outsideproarts.oassist.core.provider.openai.ToolSchemaDto

@OptIn(ExperimentalCoroutinesApi::class)
class ShareSessionViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val owners = mutableListOf<ViewModelStore>()
    private val storage = Store()
    private val requests = mutableListOf<List<ChatMessage>>()
    private var reply: () -> Flow<ChatChunk> = { flowOf(ChatChunk.Content("answer"), ChatChunk.Finish("stop")) }
    /** Политика подтверждений тестового агента; дефолт — с разрешённой записью APP_DATA. */
    private var policy: ApprovalPolicy = InMemoryApprovalPolicy().apply {
        setRemembered(ToolGroups.key(ToolCategory.APP_DATA, ToolAccess.WRITE), ApprovalState.ALLOW)
    }

    @Before fun setup() {
        Dispatchers.setMain(dispatcher)
        val client = object : ModelClient {
            override suspend fun fetchModels(): List<ModelInfo> = emptyList()
            override fun chatCompletionStream(modelId: String, messages: List<ChatMessage>, tools: List<ToolSchemaDto>, reasoningEnabled: Boolean): Flow<ChatChunk> {
                requests.add(messages)
                return reply()
            }
        }
        AgentFactory.register(object : AgentFactory {
            override suspend fun modeConfig(mode: AssistMode) = ModeConfig(mode, modelId = "model")
            override suspend fun providerForMode(mode: AssistMode) = ProviderProfile("provider", "test", ProviderPreset.OPENAI, "https://example.invalid")
            override suspend fun modelClientFor(profile: ProviderProfile): ModelClient = error("No generated titles in this fixture")
            override suspend fun agentFor(profile: ProviderProfile, mode: AssistMode) = AgentLoop(
                client,
                ToolRegistry(
                    listOf(MessagePinTool(), MessageUnpinTool()),
                    diagnostics = ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics,
                ),
                approvalPolicy = policy,
                diagnostics = ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics,
            )
            override fun clearSessionApprovals(mode: AssistMode) = Unit
            override fun usageTotals() = MutableStateFlow(UsageTotalsState())
            override suspend fun systemPromptFor(mode: AssistMode, screenContext: String?, sharedContent: String?) = RuntimePrompt("system")
        })
    }

    @After fun teardown() {
        owners.forEach { it.clear() }
        dispatcher.scheduler.runCurrent()
        Dispatchers.resetMain()
    }

    private fun vm() = ShareSessionViewModel(storage).also { vm ->
        owners.add(ViewModelStore().apply { put("share", vm) })
    }
    private fun summary(id: String) = ChatSummary(id, id, ChatKind.REGULAR, AssistMode.SHARE, 0, 0)
    private fun request(
        text: String = "question",
        images: List<ImagePart> = emptyList(),
        files: List<FilePart> = emptyList(),
    ) = ShareAskRequest(text, text, ModelUserInput(text), "content", images = images, files = files)
    private fun ready(vm: ShareSessionViewModel, id: String? = null) {
        vm.loadPayload { ShareAttachments() }
        if (id == null) vm.newChat() else vm.openChat(summary(id))
        dispatcher.scheduler.runCurrent()
    }

    @Test fun sendIsBlockedWhileVideoCompresses() = runTest(dispatcher) {
        val vm = vm()
        ready(vm)
        assertTrue(vm.canSend)
        // Сжатие видео — часть загрузки вложений: отправка не должна уходить,
        // пока файлы ещё готовятся.
        vm.videoCompression(42)
        assertFalse(vm.canSend)
        vm.ask(request())
        runCurrent()
        assertTrue(requests.isEmpty())
        // Отложенная отправка (очередь офлайн-повтора) блокируется тем же guard'ом.
        vm.deferAsk(request())
        runCurrent()
        assertFalse(vm.isStreaming)
        vm.videoCompression(null)
        assertTrue(vm.canSend)
        vm.ask(request())
        runCurrent()
        assertEquals(1, requests.size)
    }

    @Test fun turnRegenerationIsBlockedWhileVideoCompresses() = runTest(dispatcher) {
        val vm = vm()
        ready(vm)
        // «Повторить генерацию» — тоже отправка: на время сжатия не уходит и она.
        vm.videoCompression(10)
        vm.regenerateTurn("turn", request())
        runCurrent()
        assertFalse(vm.isStreaming)
        assertTrue(requests.isEmpty())
    }

    @Test fun turnRegenerationWaitsForAttachmentsToLoad() = runTest(dispatcher) {
        // Окна загрузки без активного сжатия (изображения, текст, staging между
        // видео) — не лазейка: отправка закрыта, пока вложения готовятся.
        val vm = vm()
        val release = CompletableDeferred<Unit>()
        vm.loadPayload { release.await(); ShareAttachments() }
        runCurrent()
        vm.regenerateTurn("turn", request())
        vm.regenerateActive()
        runCurrent()
        assertFalse(vm.isStreaming)
        assertTrue(requests.isEmpty())
        release.complete(Unit)
        runCurrent()
    }

    @Test fun delayedPayloadBlocksModelAndSnapshotMatchesSavedAndReopenedImages() = runTest(dispatcher) {
        val vm = vm()
        val release = CompletableDeferred<List<ImagePart>>()
        vm.newChat()
        vm.loadPayload { ShareAttachments(release.await()) }
        runCurrent()
        vm.ask(request())
        runCurrent()
        assertFalse(vm.canSend)
        assertTrue(requests.isEmpty())
        val images = mutableListOf(ImagePart("aW1hZ2U="))
        release.complete(images)
        runCurrent()
        assertTrue(vm.canSend)
        vm.ask(request(images = images))
        images.clear()
        runCurrent()
        val saved = storage.rows.getValue(checkNotNull(vm.chatId)).single()
        assertEquals(listOf(ImagePart("aW1hZ2U=")), requests.single().last().images)
        assertEquals(requests.single().last().images, saved.turn.userImages)
        val reopened = vm()
        ready(reopened, checkNotNull(vm.chatId))
        assertEquals(saved, reopened.turns.single())
        reopened.ask(request("next"))
        runCurrent()
        assertEquals(saved.turn.userImages, requests.last().first { it.role == ChatRole.USER }.images)
    }

    @Test fun sharedFilesRideRequestAndSavedTurn() = runTest(dispatcher) {
        val vm = vm()
        val file = FilePart("doc.pdf", "application/pdf", "JVBERi0=")
        vm.loadPayload {
            ShareAttachments(files = listOf(SharedFile("doc.pdf", "application/pdf", part = file)))
        }
        vm.newChat()
        dispatcher.scheduler.runCurrent()
        vm.ask(request(files = listOf(file)))
        runCurrent()

        val saved = storage.rows.getValue(checkNotNull(vm.chatId)).single()
        assertEquals(listOf(file), requests.single().last().files)
        assertEquals(listOf(file), saved.turn.userFiles)
    }

    /**
     * Вложения принадлежат запросу, а не текущему share-интенту: повтор генерации
     * старого хода пересылает вложения этого хода и не перезаписывает их чужими
     * (session-файл не должен ни уйти в модель, ни попасть в сохранённый ход).
     */
    @Test fun regenerateResendsTurnOwnAttachmentsNotSessionPayload() = runTest(dispatcher) {
        val vm = vm()
        val sessionFile = FilePart("session.pdf", "application/pdf", "U0VTU0lPTg==")
        val turnFile = FilePart("turn.pdf", "application/pdf", "VFVSTg==")
        vm.loadPayload {
            ShareAttachments(files = listOf(SharedFile("session.pdf", "application/pdf", part = sessionFile)))
        }
        vm.newChat()
        dispatcher.scheduler.runCurrent()
        val turnRequest = ShareAskRequest(
            query = "first",
            userMsg = "first",
            modelInput = ModelUserInput("first", listOf(ContextData(ContextSource.SHARED_CONTENT, "Файл: turn.pdf"))),
            contentDesc = "Файл: turn.pdf",
            files = listOf(turnFile),
        )
        vm.ask(turnRequest)
        runCurrent()
        val turnId = checkNotNull(vm.turns.single().id)

        // Запрос повтора строится из хода (как это делает UI): вложения и описание — хода.
        val templates = SharePromptTemplates(
            text = "Текст: %1\$s\n",
            image = "Изображение: %1\$s\n",
            file = "Файл: %1\$s\n",
            fileText = "Файл %1\$s:\n%2\$s\n",
            fileTooLarge = "Большой: %1\$s (%2\$d)\n",
            fileTotalLimit = "Суммарно: %1\$s (%2\$d)\n",
            fileTooMany = "Лишний: %1\$s (%2\$d)\n",
            fileUnreadable = "Нечитаемый: %1\$s\n",
            fileModelAdvisory = "Advisory: %1\$s\n",
            imagesModelAdvisory = "ImagesAdvisory\n",
            imagesVisionDisabled = "ImagesVisionOff\n",
        )
        val regenerated = shareAskOf(SharePayload(null, emptyList(), emptyList()), templates, emptyList(), vm.turns.single().turn, visionEnabled = true)
        assertEquals(listOf(turnFile), regenerated.files)
        assertEquals("Файл: turn.pdf", regenerated.contentDesc)

        vm.regenerateTurn(turnId, regenerated)
        runCurrent()

        assertEquals(listOf(turnFile), requests.last().last().files)
        val resaved = storage.rows.getValue(checkNotNull(vm.chatId)).single()
        assertEquals(listOf(turnFile), resaved.turn.userFiles)
    }

    @Test fun recreationKeepsOnePayloadLoadAndOneActiveStream() = runTest(dispatcher) {
        val vm = vm()
        vm.restoreAfterProcessDeath(false, null)
        val payload = CompletableDeferred<List<ImagePart>>()
        var loads = 0
        vm.loadPayload { loads++; ShareAttachments(payload.await()) }
        runCurrent()
        // The new Activity reconnects to the same retained VM.
        vm.loadPayload { loads++; ShareAttachments() }
        payload.complete(emptyList())
        vm.newChat()
        runCurrent()
        val finish = CompletableDeferred<Unit>()
        reply = { flow { emit(ChatChunk.Content("answer")); finish.await(); emit(ChatChunk.Finish("stop")) } }
        vm.ask(request())
        runCurrent()
        vm.restoreAfterProcessDeath(true, "stale")
        assertEquals(1, loads)
        assertTrue(vm.isStreaming)
        assertEquals(1, requests.size)
        finish.complete(Unit)
        runCurrent()
        assertEquals(1, storage.rows.values.sumOf { it.size })
    }

    @Test fun switchCancelsStreamAndWaitsForItsPartialWriteBeforeOpeningB() = runTest(dispatcher) {
        val vm = vm()
        ready(vm, "A")
        val write = CompletableDeferred<Unit>()
        storage.beforeAppend = { write.await() }
        reply = { flow { emit(ChatChunk.Reasoning("partial A")); awaitCancellation() } }
        vm.ask(request())
        runCurrent()
        vm.openChat(summary("B"))
        runCurrent()
        assertTrue(vm.isChangingConversation)
        assertEquals("A", vm.chatId)
        assertFalse(vm.canSend)
        write.complete(Unit)
        runCurrent()
        assertEquals("B", vm.chatId)
        assertTrue(vm.turns.isEmpty())
        val partial = storage.rows.getValue("A").single()
        assertEquals("", partial.turn.answer)
        assertEquals("partial A", (partial.turn.work.single() as WorkEvent.Thought).text)
        assertTrue(storage.rows.getValue("B").isEmpty())
    }

    @Test fun delayedNonCooperativeLoadCannotPublishAfterNewOpen() = runTest(dispatcher) {
        val vm = vm()
        ready(vm)
        val release = CompletableDeferred<Unit>()
        storage.beforeLoad = { id -> if (id == "A") withContext(NonCancellable) { release.await() } }
        vm.openChat(summary("A"))
        runCurrent()
        vm.openChat(summary("B"))
        runCurrent()
        assertFalse(vm.canSend)
        release.complete(Unit)
        runCurrent()
        assertEquals("B", vm.chatId)
        assertTrue(vm.turns.isEmpty())
        assertFalse(vm.isChangingConversation)
    }

    @Test fun deleteWaitsForPendingCreateAndWriteAndDoesNotResurrectConversation() = runTest(dispatcher) {
        val vm = vm()
        ready(vm)
        val create = CompletableDeferred<Unit>()
        storage.beforeCreate = { create.await() }
        vm.ask(request())
        runCurrent()
        vm.deleteCurrentChat()
        runCurrent()
        assertTrue(vm.isChangingConversation)
        create.complete(Unit)
        runCurrent()
        assertNull(vm.chatId)
        assertTrue(vm.turns.isEmpty())
        assertEquals(listOf("new-1"), storage.deleted)
        assertFalse(storage.rows.containsKey("new-1"))
        assertFalse(vm.isStreaming)
    }

    @Test fun deleteDuringStreamingRecordsThenDeletesOriginalOwner() = runTest(dispatcher) {
        val vm = vm()
        ready(vm, "A")
        reply = { flow { emit(ChatChunk.Reasoning("partial")); awaitCancellation() } }
        vm.ask(request())
        runCurrent()
        vm.deleteCurrentChat()
        runCurrent()
        assertNull(vm.chatId)
        assertEquals(listOf("A"), storage.deleted)
        assertFalse(storage.rows.containsKey("A"))
        assertFalse(vm.isStreaming)
    }

    @Test fun saveFailureRetainsOwnerAndRetryDoesNotDuplicateSuccessfulPrefix() = runTest(dispatcher) {
        val vm = vm()
        ready(vm)
        vm.autoSave = false
        vm.ask(request("one"))
        runCurrent()
        vm.ask(request("two"))
        runCurrent()
        var fail = true
        storage.beforeAppend = { turn -> if (turn.userText == "two" && fail) error("disk full") }
        vm.saveChat()
        runCurrent()
        assertTrue(vm.saveFailed)
        vm.openChat(summary("B"))
        runCurrent()
        assertEquals("new-1", vm.chatId)
        assertEquals(2, vm.turns.size)
        // Сбой записи не останавливает диалог (паритет с Chat): отправка доступна.
        assertTrue(vm.canSend)
        fail = false
        vm.saveChat()
        runCurrent()
        vm.openChat(summary("B"))
        runCurrent()
        assertEquals("B", vm.chatId)
        assertEquals(listOf("one", "two"), storage.rows.getValue("new-1").map { it.turn.userText })
        assertEquals(1, storage.created)
    }

    @Test fun restoreLoadCannotOverwriteNewConversationAndLoadFailureKeepsOldHistory() = runTest(dispatcher) {
        val vm = vm()
        val release = CompletableDeferred<Unit>()
        storage.beforeLoad = { withContext(NonCancellable) { release.await() } }
        vm.restoreAfterProcessDeath(true, "A")
        runCurrent()
        vm.newChat()
        runCurrent()
        release.complete(Unit)
        runCurrent()
        assertNull(vm.chatId)
        storage.beforeLoad = { error("read failed") }
        vm.turns.add(StoredTurnEntry("retained", StoredTurn(answer = "retained")))
        vm.openChat(summary("B"))
        runCurrent()
        assertNull(vm.chatId)
        assertEquals("retained", vm.turns.single().turn.answer)
        assertFalse(vm.isChangingConversation)
    }

    @Test fun ownerDestructionCancelsStreamButAllowsTerminalSaveToFinish() = runTest(dispatcher) {
        val vm = vm()
        ready(vm, "A")
        val write = CompletableDeferred<Unit>()
        storage.beforeAppend = { write.await() }
        reply = { flow { emit(ChatChunk.Reasoning("partial")); awaitCancellation() } }
        vm.ask(request())
        runCurrent()
        owners.single().clear()
        runCurrent()
        assertFalse(vm.canSend)
        assertTrue(storage.rows.getValue("A").isEmpty())
        write.complete(Unit)
        runCurrent()
        assertEquals("partial", (storage.rows.getValue("A").single().turn.work.single() as WorkEvent.Thought).text)
        assertFalse(vm.scope.isActive)
    }

    @Test fun lateFinishAfterCancellationCannotAppendToNextOwner() = runTest(dispatcher) {
        val vm = vm()
        ready(vm, "A")
        val finish = CompletableDeferred<Unit>()
        reply = { flow {
            emit(ChatChunk.Reasoning("partial"))
            withContext(NonCancellable) { finish.await() }
            emit(ChatChunk.Content("late answer"))
            emit(ChatChunk.Finish("stop"))
        } }
        vm.ask(request())
        runCurrent()
        vm.openChat(summary("B"))
        runCurrent()
        assertEquals("A", vm.chatId)
        finish.complete(Unit)
        runCurrent()
        assertEquals("B", vm.chatId)
        assertTrue(vm.turns.isEmpty())
        assertEquals(1, storage.rows.getValue("A").size)
        assertEquals("", storage.rows.getValue("A").single().turn.answer)
    }

    @Test fun earlySetupFailureReleasesStreamingAndPayloadFailureCanRetry() = runTest(dispatcher) {
        val vm = vm()
        vm.loadPayload { error("content read failed") }
        vm.newChat()
        runCurrent()
        assertFalse(vm.payloadReady)
        vm.loadPayload { ShareAttachments() }
        runCurrent()
        assertTrue(vm.payloadReady)
        vm.openChat(summary("A"))
        runCurrent()
        storage.failBind = true
        vm.ask(request())
        runCurrent()
        assertFalse(vm.isStreaming)
        assertTrue(requests.isEmpty())
        assertTrue(vm.canSend)
    }

    @Test fun deleteTurnRemovesRowAndMemoryAndRollbackKeepsTarget() = runTest(dispatcher) {
        val vm = vm()
        storage.rows["A"] = listOf("one", "two", "three")
            .map { StoredTurnEntry("id-$it", StoredTurn(userText = it)) }
            .toMutableList()
        ready(vm, "A")
        vm.deleteTurnMessage("id-two")
        runCurrent()
        assertEquals(listOf("one", "three"), vm.turns.map { it.turn.userText })
        assertEquals(listOf("one", "three"), storage.rows.getValue("A").map { it.turn.userText })
        assertEquals(listOf("id-two"), storage.deletedTurns)
        vm.rollbackToTurn("id-one")
        runCurrent()
        assertEquals(listOf("one"), vm.turns.map { it.turn.userText })
        assertEquals(listOf("one"), storage.rows.getValue("A").map { it.turn.userText })
        assertEquals(listOf("id-two", "id-one"), storage.deletedTurns)
    }

    @Test fun rollbackRunsAfterPendingAppendAndRemovesItFromDatabaseToo() = runTest(dispatcher) {
        val vm = vm()
        storage.rows["A"] = mutableListOf(StoredTurnEntry("id-one", StoredTurn(userText = "one")))
        ready(vm, "A")
        val write = CompletableDeferred<Unit>()
        storage.beforeAppend = { write.await() }
        vm.ask(request("two"))
        runCurrent()
        // Стирание встаёт в очередь после незавершённой дозаписи и сносит её.
        vm.rollbackToTurn("id-one")
        runCurrent()
        write.complete(Unit)
        runCurrent()
        assertEquals(listOf("one"), vm.turns.map { it.turn.userText })
        assertEquals(listOf("one"), storage.rows.getValue("A").map { it.turn.userText })
        assertEquals(listOf("id-one"), storage.deletedTurns)
    }

    @Test fun deletingUnsavedTurnTouchesOnlyMemory() = runTest(dispatcher) {
        val vm = vm()
        ready(vm)
        vm.autoSave = false
        vm.ask(request("one"))
        runCurrent()
        vm.deleteTurnMessage(vm.turns.single().id)
        runCurrent()
        assertTrue(vm.turns.isEmpty())
        assertTrue(storage.deletedTurns.isEmpty())
        assertTrue(storage.rows.values.all { it.isEmpty() })
    }

    @Test fun failedRemovalKeepsMemoryAndConversationUsable() = runTest(dispatcher) {
        val vm = vm()
        storage.rows["A"] = listOf("one", "two")
            .map { StoredTurnEntry("id-$it", StoredTurn(userText = it)) }
            .toMutableList()
        ready(vm, "A")
        storage.beforeDeleteTurn = { error("disk failure") }
        vm.deleteTurnMessage("id-two")
        runCurrent()
        assertEquals(listOf("one", "two"), vm.turns.map { it.turn.userText })
        assertEquals(listOf("one", "two"), storage.rows.getValue("A").map { it.turn.userText })
        // Сбойное стирание — состояние «Повторить» (как очередь в Chat),
        // но диалог остаётся рабочим.
        assertTrue(vm.saveFailed)
        assertTrue(vm.canSend)
        storage.beforeDeleteTurn = {}
        vm.retryWrites()
        runCurrent()
        assertFalse(vm.saveFailed)
        assertEquals(listOf("one"), vm.turns.map { it.turn.userText })
        assertEquals(listOf("one"), storage.rows.getValue("A").map { it.turn.userText })
    }

    @Test fun regenerateRemovesTurnAndFollowingAndRunsTheAskAgain() = runTest(dispatcher) {
        val vm = vm()
        storage.rows["A"] = listOf("one", "two", "three")
            .map { StoredTurnEntry("id-$it", StoredTurn(userText = it)) }
            .toMutableList()
        ready(vm, "A")
        val asksBefore = requests.size
        reply = { flowOf(ChatChunk.Content("ответ два"), ChatChunk.Finish("stop")) }

        vm.regenerateTurn("id-two", request("two"))
        runCurrent()

        // Ход и все последующие стёрты; запрос ушёл заново с вводом выбранного
        // хода и записан новым ходом вместо удалённого.
        assertEquals(asksBefore + 1, requests.size)
        assertTrue(requests.last().last().content.contains("\"request\":\"two\""))
        assertFalse(requests.last().any { it.content.contains("three") })
        assertEquals(listOf("one", "two"), storage.rows.getValue("A").map { it.turn.userText })
        assertEquals("ответ два", storage.rows.getValue("A").last().turn.answer)
    }

    @Test fun regenerateActiveResendsTheAskWithoutRecordedTurn() = runTest(dispatcher) {
        val vm = vm()
        ready(vm, "A")
        reply = { flow { awaitCancellation() } }
        vm.ask(request("первый"))
        runCurrent()
        vm.cancelTurn()
        runCurrent()
        // Вопрос осиротел: ход не записан, реплика осталась в ленте.
        assertEquals("первый", vm.activeUserMsg)
        assertTrue(vm.turns.isEmpty())

        reply = { flowOf(ChatChunk.Content("ответ"), ChatChunk.Finish("stop")) }
        vm.regenerateActive()
        runCurrent()

        assertEquals(2, requests.size)
        assertTrue(requests.last().last().content.contains("\"request\":\"первый\""))
        assertEquals("ответ", vm.turns.single().turn.answer)
        assertNull(vm.activeUserMsg)
    }

    @Test fun failedRegenerateRemovalCompletesBothStepsAfterRetryWrites() = runTest(dispatcher) {
        val vm = vm()
        storage.rows["A"] = listOf("one", "two")
            .map { StoredTurnEntry("id-$it", StoredTurn(userText = it)) }
            .toMutableList()
        ready(vm, "A")
        val asksBefore = requests.size
        storage.beforeDeleteTurn = { error("disk failure") }

        vm.regenerateTurn("id-two", request("two"))
        runCurrent()

        // Сбойное стирание: ничего не удалено и не перезапущено —
        // состояние «Повторить».
        assertEquals(asksBefore, requests.size)
        assertTrue(vm.saveFailed)
        assertEquals(listOf("one", "two"), vm.turns.map { it.turn.userText })

        // «Повторить запись» завершает подтверждённое действие целиком:
        // стирание и перезапуск генерации.
        storage.beforeDeleteTurn = {}
        reply = { flowOf(ChatChunk.Content("ответ два"), ChatChunk.Finish("stop")) }
        vm.retryWrites()
        runCurrent()

        assertEquals(asksBefore + 1, requests.size)
        assertEquals(listOf("one", "two"), vm.turns.map { it.turn.userText })
        assertEquals("ответ два", vm.turns.last().turn.answer)
    }

    @Test fun stopDuringRegenerateRemovesTurnButDoesNotRestartGeneration() = runTest(dispatcher) {
        val vm = vm()
        storage.rows["A"] = listOf("one", "two")
            .map { StoredTurnEntry("id-$it", StoredTurn(userText = it)) }
            .toMutableList()
        ready(vm, "A")
        val asksBefore = requests.size
        val deleteGate = CompletableDeferred<Unit>()
        storage.beforeDeleteTurn = { deleteGate.await() }

        vm.regenerateTurn("id-two", request("two"))
        runCurrent()
        vm.cancelTurn()
        deleteGate.complete(Unit)
        runCurrent()

        // Стоп отменяет генерацию; подтверждённое стирание доводится до конца.
        assertEquals(asksBefore, requests.size)
        assertFalse(vm.isStreaming)
        assertTrue(vm.canSend)
        assertEquals(listOf("one"), vm.turns.map { it.turn.userText })
        assertEquals(listOf("one"), storage.rows.getValue("A").map { it.turn.userText })
    }

    @Test fun retryWritesWhileStreamingSkipsPendingRegenerateWithNotice() = runTest(dispatcher) {
        val vm = vm()
        storage.rows["A"] = listOf("one", "two")
            .map { StoredTurnEntry("id-$it", StoredTurn(userText = it)) }
            .toMutableList()
        ready(vm, "A")
        storage.beforeDeleteTurn = { error("disk failure") }
        vm.regenerateTurn("id-two", request("two"))
        runCurrent()
        storage.beforeDeleteTurn = {}
        // Пока идёт другая генерация, «Повторить запись» доводит стирание,
        // но перезапуск пропускается с уведомлением и не затирает чужой стрим.
        reply = { flow { awaitCancellation() } }
        vm.ask(request("новый"))
        runCurrent()
        val toasts = mutableListOf<ShareToast>()
        val collectJob = launch { vm.toasts.collect { toasts.add(it) } }
        runCurrent()

        vm.retryWrites()
        runCurrent()
        collectJob.cancel()

        assertEquals(1, requests.size)
        assertTrue(vm.isStreaming)
        assertEquals(listOf("one"), vm.turns.map { it.turn.userText })
        assertTrue(
            toasts.any {
                it is ShareToast.Res &&
                    it.resId == ru.outsideproarts.oassist.feature.share.R.string.share_regenerate_skipped
            },
        )
    }

    @Test fun retryWritesAfterRegenerateFailureKeepsTurnsRecordedLater() = runTest(dispatcher) {
        val vm = vm()
        storage.rows["A"] = listOf("one", "two")
            .map { StoredTurnEntry("id-$it", StoredTurn(userText = it)) }
            .toMutableList()
        ready(vm, "A")
        storage.beforeDeleteTurn = { error("disk failure") }
        vm.regenerateTurn("id-two", request("two"))
        runCurrent()
        storage.beforeDeleteTurn = {}
        // Пока стирание сбойное, записывается более новый ход: подтверждённое
        // стирание не должно его коснуться.
        reply = { flowOf(ChatChunk.Content("ответ три"), ChatChunk.Finish("stop")) }
        vm.ask(request("three"))
        runCurrent()
        assertEquals(listOf("one", "two", "three"), vm.turns.map { it.turn.userText })
        // Успешная дозапись не прячет «Повторить запись»: подтверждённое
        // стирание ещё не исполнено.
        assertTrue(vm.saveFailed)

        reply = { flowOf(ChatChunk.Content("ответ два"), ChatChunk.Finish("stop")) }
        vm.retryWrites()
        runCurrent()

        // Повтор стёр только подтверждённый ход и перезапустил его генерацию.
        assertEquals(listOf("one", "three", "two"), vm.turns.map { it.turn.userText })
        assertEquals(listOf("one", "three", "two"), storage.rows.getValue("A").map { it.turn.userText })
    }

    @Test fun deferAskShowsWaitingStateLikeChat() = runTest(dispatcher) {
        val vm = vm()
        ready(vm, "A")
        val deferred = request("первый")

        vm.deferAsk(deferred)
        runCurrent()

        // Вопрос сразу виден в ленте ожидания, стрим «идёт» — как в Chat.
        assertEquals("первый", vm.activeUserMsg)
        assertTrue(vm.isStreaming)
        assertFalse(vm.canSend)
    }

    @Test fun voiceAudioAskRecordsAudioTurnLikeChat() = runTest(dispatcher) {
        val vm = vm()
        ready(vm, "A")
        val audio = AudioPart("V0FW", durationSec = 2)
        vm.ask(request("первый"))
        runCurrent()

        vm.ask(ShareAskRequest(query = "", userMsg = "", modelInput = ModelUserInput(""), contentDesc = "content", audio = audio))
        runCurrent()

        // Голосовой ход без текста сохраняется и доходит до модели — как в Chat.
        val audioTurn = vm.turns.first { it.turn.userAudio != null }
        assertEquals(audio, audioTurn.turn.userAudio)
        assertTrue(requests.last().any { it.audio != null })
    }

    /**
     * Регрессия: авто-повтор отложенного хода по фронту сети обязан работать
     * (условия наблюдателя и вход повтора не должны взаимно блокироваться).
     */
    @Test fun offlineDeferredAskRetriesWhenNetworkReturns() = runTest(dispatcher) {
        val net = FakeNetwork()
        val previous = NetworkHandle.get()
        NetworkHandle.register(net)
        try {
            val vm = vm()
            ready(vm, "A")
            vm.deferAsk(request("первый"))
            runCurrent()
            assertTrue(vm.isStreaming)
            assertEquals(0, requests.size)

            net.isOnline.value = true
            runCurrent()

            // Фронт online: отложенный ход ушёл повторно, ожидание завершено.
            assertEquals(1, requests.size)
            assertEquals(listOf("первый"), vm.turns.map { it.turn.userText })
            assertFalse(vm.isStreaming)
            assertNull(vm.pendingApproval)
        } finally {
            if (previous != null) NetworkHandle.register(previous) else NetworkHandle.register(FakeNetwork())
        }
    }

    /** Регрессия: ранний обрыв без сети ждёт фронта online и повторяет ход. */
    @Test fun earlyOfflineFailureRetriesOnNetworkFront() = runTest(dispatcher) {
        val net = FakeNetwork()
        val previous = NetworkHandle.get()
        NetworkHandle.register(net)
        try {
            val vm = vm()
            ready(vm, "A")
            reply = { flow { throw ru.outsideproarts.oassist.core.provider.ProviderError.Network("offline") } }
            vm.ask(request("первый"))
            // Внутренние ретраи стрима исчерпываются по виртуальному времени.
            dispatcher.scheduler.advanceUntilIdle()

            // Ранний обрыв без сети: ход ждёт фронта online, состояние не зависает.
            assertTrue(vm.isStreaming)
            val attemptsBeforeRetry = requests.size

            reply = { flowOf(ChatChunk.Content("ответ"), ChatChunk.Finish("stop")) }
            net.isOnline.value = true
            dispatcher.scheduler.advanceUntilIdle()

            // Фронт online: ровно один новый запрос к модели — ход повторён и записан.
            assertEquals(attemptsBeforeRetry + 1, requests.size)
            assertEquals(listOf("первый"), vm.turns.map { it.turn.userText })
            assertFalse(vm.isStreaming)
        } finally {
            if (previous != null) NetworkHandle.register(previous) else NetworkHandle.register(FakeNetwork())
        }
    }

    /** Регрессия: «Стоп» в ожидании сети снимает состояние, а не зависает. */
    @Test fun stopClearsWaitingStateAfterEarlyOfflineFailure() = runTest(dispatcher) {
        val net = FakeNetwork()
        val previous = NetworkHandle.get()
        NetworkHandle.register(net)
        try {
            val vm = vm()
            ready(vm, "A")
            reply = { flow { throw ru.outsideproarts.oassist.core.provider.ProviderError.Network("offline") } }
            vm.ask(request("первый"))
            dispatcher.scheduler.advanceUntilIdle()
            assertTrue(vm.isStreaming)

            vm.cancelTurn()
            runCurrent()

            assertFalse(vm.isStreaming)
            assertTrue(vm.canSend)
            assertTrue(vm.turns.isEmpty())
        } finally {
            if (previous != null) NetworkHandle.register(previous) else NetworkHandle.register(FakeNetwork())
        }
    }

    @Test fun retryWritesRetriesRemovalWithoutMaskingFailedAppend() = runTest(dispatcher) {
        val vm = vm()
        ready(vm)
        vm.autoSave = false
        listOf("one", "two", "three").forEach { text -> vm.ask(request(text)); runCurrent() }
        var failAppend = true
        storage.beforeAppend = { turn -> if (turn.userText == "two" && failAppend) error("disk full") }
        vm.saveChat()
        runCurrent()
        assertTrue(vm.saveFailed)

        storage.beforeDeleteTurn = { error("disk failure") }
        vm.deleteTurnMessage(vm.turns.first().id)
        runCurrent()
        assertTrue(vm.saveFailed)
        assertEquals(listOf("one", "two", "three"), vm.turns.map { it.turn.userText })

        failAppend = false
        storage.beforeDeleteTurn = {}
        vm.retryWrites()
        runCurrent()

        // «Повторить» повторяет и стирание, и сбойную дозапись: ход не теряется.
        assertFalse(vm.saveFailed)
        assertEquals(listOf("two", "three"), vm.turns.map { it.turn.userText })
        assertEquals(listOf("two", "three"), storage.rows.getValue("new-1").map { it.turn.userText })
    }

    @Test fun sharedContentRidesContextOnceAndQuestionIsRaw() = runTest(dispatcher) {
        val vm = vm()
        ready(vm, "A")
        // Запросы строятся производственной сборкой (контекст описания — как в
        // Share): без контекста в фикстуре инвариант «один раз» не проверяется.
        val templates = SharePromptTemplates(
            text = "Текст: %1\$s\n",
            image = "Изображение: %1\$s\n",
            file = "Файл: %1\$s\n",
            fileText = "Файл %1\$s:\n%2\$s\n",
            fileTooLarge = "Большой: %1\$s (%2\$d)\n",
            fileTotalLimit = "Суммарно: %1\$s (%2\$d)\n",
            fileTooMany = "Лишний: %1\$s (%2\$d)\n",
            fileUnreadable = "Нечитаемый: %1\$s\n",
            fileModelAdvisory = "Advisory: %1\$s\n",
            imagesModelAdvisory = "ImagesAdvisory\n",
            imagesVisionDisabled = "ImagesVisionOff\n",
        )
        val payload = SharePayload("shared text", emptyList(), emptyList())
        val textFile = SharedFile("notes.txt", "text/plain", text = "общий текст")
        vm.ask(buildShareAsk(payload, "первый вопрос", templates, emptyList(), listOf(textFile), visionEnabled = true))
        runCurrent()
        vm.ask(buildShareAsk(payload, "второй вопрос", templates, emptyList(), listOf(textFile), visionEnabled = true))
        runCurrent()

        // Вопрос уходит сырым текстом (как в Chat); общий контент — один раз
        // контекстом текущего запроса, исторические конверты не несут его повторов.
        val body = requests.last().joinToString("\n") { it.content }
        assertTrue("вопрос не сырой: $body", body.contains("\"request\":\"второй вопрос\""))
        assertTrue("описание контента не доставлено", body.contains("общий текст"))
        assertEquals(1, Regex("\"SHARED_CONTENT\"").findAll(body).count())
        // Считаем и сам текст описания: маркер источника не заметит дубль внутри записи.
        assertEquals(1, Regex("общий текст").findAll(body).count())
    }

    @Test fun fileSkipReasonsMapToDistinctNotes() {
        val templates = SharePromptTemplates(
            text = "Текст: %1\$s\n",
            image = "Изображение: %1\$s\n",
            file = "Файл: %1\$s\n",
            fileText = "Файл %1\$s:\n%2\$s\n",
            fileTooLarge = "Большой: %1\$s (%2\$d)\n",
            fileTotalLimit = "Суммарно: %1\$s (%2\$d)\n",
            fileTooMany = "Лишний: %1\$s (%2\$d)\n",
            fileUnreadable = "Нечитаемый: %1\$s\n",
            fileModelAdvisory = "Advisory: %1\$s\n",
            imagesModelAdvisory = "ImagesAdvisory\n",
            imagesVisionDisabled = "ImagesVisionOff\n",
        )
        val files = listOf(
            SharedFile("big.mp4", "video/mpeg", unavailable = SharedFileUnavailable.TOO_LARGE),
            SharedFile("sum.pdf", "application/pdf", unavailable = SharedFileUnavailable.TOTAL_LIMIT),
            SharedFile("extra.bin", "application/octet-stream", unavailable = SharedFileUnavailable.TOO_MANY),
            SharedFile("bad.bin", "application/octet-stream", unavailable = SharedFileUnavailable.UNREADABLE),
            // Legacy-файл без причины — как нечитаемый, сборка запроса не падает.
            SharedFile("gone.dat", "application/octet-stream"),
        )
        val desc = buildShareAsk(
            SharePayload(null, emptyList(), emptyList()),
            "вопрос",
            templates,
            emptyList(),
            files,
            protocol = ModelProtocol.OPENAI_COMPLETIONS,
            visionEnabled = true,
        ).contentDesc
        // Числа в заметках — настоящие лимиты провода (OpenAI: 50 МБ на файл
        // и суммарно), а не выдуманные капы приложения.
        assertTrue(desc.contains("Большой: big.mp4 (video/mpeg) (50)"))
        assertTrue(desc.contains("Суммарно: sum.pdf (application/pdf) (50)"))
        assertTrue(desc.contains("Лишний: extra.bin (application/octet-stream) (10)"))
        assertTrue(desc.contains("Нечитаемый: bad.bin (application/octet-stream)"))
        assertTrue(desc.contains("Нечитаемый: gone.dat (application/octet-stream)"))
    }

    @Test fun filesBeyondProtocolLimitsAreNotedAndNotAttached() {
        val templates = SharePromptTemplates(
            text = "Текст: %1\$s\n",
            image = "Изображение: %1\$s\n",
            file = "Файл: %1\$s\n",
            fileText = "Файл %1\$s:\n%2\$s\n",
            fileTooLarge = "Большой: %1\$s (%2\$d)\n",
            fileTotalLimit = "Суммарно: %1\$s (%2\$d)\n",
            fileTooMany = "Лишний: %1\$s (%2\$d)\n",
            fileUnreadable = "Нечитаемый: %1\$s\n",
            fileModelAdvisory = "Advisory: %1\$s\n",
            imagesModelAdvisory = "ImagesAdvisory\n",
            imagesVisionDisabled = "ImagesVisionOff\n",
        )
        val mb = 1024 * 1024L
        fun file(name: String, mime: String, bytes: Long) = SharedFile(
            name,
            mime,
            part = FilePart(name, mime, filePath = "/tmp/$name", sizeBytes = bytes),
        )
        val files = listOf(
            file("ok.pdf", "application/pdf", 10 * mb),
            // PDF больше лимита провода (32 МБ у Anthropic) — не уходит.
            file("huge.pdf", "application/pdf", 40 * mb),
            file("second.pdf", "application/pdf", 10 * mb),
        )

        val ask = buildShareAsk(
            SharePayload(null, emptyList(), emptyList()),
            "вопрос",
            templates,
            emptyList(),
            files,
            protocol = ModelProtocol.ANTHROPIC_MESSAGES,
            visionEnabled = true,
        )
        // В запрос уходят только файлы в лимитах; большой получает заметку.
        assertEquals(listOf("ok.pdf", "second.pdf"), ask.files.map { it.name })
        assertTrue(ask.contentDesc.contains("Большой: huge.pdf (application/pdf) (32)"))

        // Суммарный бюджет Anthropic — 92 МБ сырых (128 МБ тела с base64 минус
        // резерв): три файла по 32 МБ влезают, четвёртый — нет. Невлезший
        // бюджет не тратит, поэтому мелкий следом доезжает.
        val budget = listOf(
            file("a.pdf", "application/pdf", 32 * mb),
            file("b.pdf", "application/pdf", 32 * mb),
            file("c.pdf", "application/pdf", 32 * mb),
            file("d.pdf", "application/pdf", 32 * mb),
            file("e.pdf", "application/pdf", 8 * mb),
        )
        assertEquals(
            listOf(null, null, SharedFileUnavailable.TOTAL_LIMIT, SharedFileUnavailable.TOTAL_LIMIT, null),
            sharedFileProblems(budget, ModelProtocol.ANTHROPIC_MESSAGES),
        )
    }

    @Test fun budgetCountsOnlyDeliveredBytesAndUnknownProtocolClaimsNothing() {
        val mb = 1024 * 1024L
        fun file(name: String, mime: String, bytes: Long) = SharedFile(
            name,
            mime,
            part = FilePart(name, mime, filePath = "/tmp/$name", sizeBytes = bytes),
        )
        // OpenAI: 25 МБ аудио + PDF 30 МБ вместе упираются в суммарные 50 МБ;
        // невлезший PDF бюджет не тратит, и мелкий следом уходит.
        val files = listOf(
            file("voice.mp3", "audio/mpeg", 25 * mb),
            file("doc.pdf", "application/pdf", 30 * mb),
            file("more.pdf", "application/pdf", 5 * mb),
        )
        assertEquals(
            listOf(null, SharedFileUnavailable.TOTAL_LIMIT, null),
            sharedFileProblems(files, ModelProtocol.OPENAI_COMPLETIONS),
        )
        // Протокол неизвестен — размеры не утверждаем: уходят все три файла.
        assertEquals(listOf(null, null, null), sharedFileProblems(files, null))

        // Формат вне провода — забота маппера (заметка там), бюджет он не тратит.
        val mixed = listOf(file("clip.mp4", "video/mp4", 40 * mb), file("doc.pdf", "application/pdf", 30 * mb))
        assertEquals(listOf(null, null), sharedFileProblems(mixed, ModelProtocol.OPENAI_COMPLETIONS))
    }

    @Test fun fileDeliveryWarningCoversSkipReasonsAndModelSupport() {
        val video = SharedFile("clip.mp4", "video/mpeg", part = FilePart("clip.mp4", "video/mpeg", "AAAA"))
        // Видео: OpenAI-провод его не принимает — своя честная причина,
        // отличающаяся от «модель не поддерживает формат».
        assertEquals(
            R.string.share_file_skip_video_unsupported,
            fileDeliveryWarning(video, ModelProtocol.OPENAI_COMPLETIONS),
        )
        // Аудио в Anthropic — та же честность про интерфейс провайдера.
        assertEquals(
            R.string.share_file_skip_audio_unsupported,
            fileDeliveryWarning(
                SharedFile("note.mp3", "audio/mpeg", part = FilePart("note.mp3", "audio/mpeg", "AAAA")),
                ModelProtocol.ANTHROPIC_MESSAGES,
            ),
        )
        // Прочий формат вне матрицы — про поддержку моделью.
        assertEquals(
            R.string.share_file_skip_unsupported_model,
            fileDeliveryWarning(
                SharedFile("arc.zip", "application/zip", part = FilePart("arc.zip", "application/zip", "AAAA")),
                ModelProtocol.GEMINI_GENERATE,
            ),
        )
        assertNull(fileDeliveryWarning(video, ModelProtocol.GEMINI_GENERATE))
        // Протокол неизвестен — недоставку не утверждаем.
        assertNull(fileDeliveryWarning(video, null))
        assertEquals(
            R.string.share_file_skip_too_large,
            fileDeliveryWarning(SharedFile("big", "video/mpeg", unavailable = SharedFileUnavailable.TOO_LARGE), null),
        )
        assertEquals(
            R.string.share_file_skip_total_limit,
            fileDeliveryWarning(SharedFile("a", "application/pdf", unavailable = SharedFileUnavailable.TOTAL_LIMIT), null),
        )
        assertEquals(
            R.string.share_file_skip_too_many,
            fileDeliveryWarning(SharedFile("b", "application/pdf", unavailable = SharedFileUnavailable.TOO_MANY), null),
        )
        assertEquals(
            R.string.share_file_skip_unreadable,
            fileDeliveryWarning(SharedFile("c", "application/pdf", unavailable = SharedFileUnavailable.UNREADABLE), null),
        )
        // Динамическая причина из лимитов протокола — та же строка, что и у факта загрузки.
        val big = SharedFile("big.pdf", "application/pdf", part = FilePart("big.pdf", "application/pdf", filePath = "/tmp/b", sizeBytes = 40L * 1024 * 1024))
        assertEquals(
            R.string.share_file_skip_too_large,
            fileDeliveryWarning(big, ModelProtocol.ANTHROPIC_MESSAGES, sharedFileProblems(listOf(big), ModelProtocol.ANTHROPIC_MESSAGES).single()),
        )
        // Текстовый файл уезжает контекстом запроса на любом протоколе.
        assertNull(fileDeliveryWarning(SharedFile("n.txt", "text/plain", text = "x"), ModelProtocol.ANTHROPIC_MESSAGES))
    }

    @Test fun fileDeliveryWarningReflectsVideoCompression() {
        val video = SharedFile("clip.mp4", "video/mp4", part = FilePart("clip.mp4", "video/mp4", "AAAA"))
        // Сжатый вариант — мягкая пометка: модель получила уменьшенное видео.
        assertEquals(
            R.string.share_file_video_compressed,
            fileDeliveryWarning(
                video.copy(videoCompression = VideoCompressionOutcome.COMPRESSED),
                ModelProtocol.GEMINI_GENERATE,
            ),
        )
        // Ушёл оригинал — риск долгого ответа важнее advisory каталога.
        assertEquals(
            R.string.share_file_video_compress_failed,
            fileDeliveryWarning(
                video.copy(videoCompression = VideoCompressionOutcome.FAILED),
                ModelProtocol.GEMINI_GENERATE,
                advisory = ModelFileAdvisory.VIDEO,
            ),
        )
        // Advisory важнее пометки об успешном сжатии.
        assertEquals(
            R.string.share_file_model_video_advisory,
            fileDeliveryWarning(
                video.copy(videoCompression = VideoCompressionOutcome.COMPRESSED),
                ModelProtocol.GEMINI_GENERATE,
                advisory = ModelFileAdvisory.VIDEO,
            ),
        )
        // Недоставка важнее итога сжатия: видео не уйдёт вовсе.
        assertEquals(
            R.string.share_file_skip_video_unsupported,
            fileDeliveryWarning(
                video.copy(videoCompression = VideoCompressionOutcome.FAILED),
                ModelProtocol.OPENAI_COMPLETIONS,
            ),
        )
        // Недоставка из лимитов (problem != null) тоже важнее итога сжатия.
        assertEquals(
            R.string.share_file_skip_too_large,
            fileDeliveryWarning(
                video.copy(videoCompression = VideoCompressionOutcome.FAILED),
                ModelProtocol.GEMINI_GENERATE,
                problem = SharedFileUnavailable.TOO_LARGE,
            ),
        )
        // Без видео-статуса строк о сжатии нет.
        assertNull(fileDeliveryWarning(video, ModelProtocol.GEMINI_GENERATE))
    }

    @Test fun sharedFileOfStagedDeliversCompressedCopy() {
        val compressed = java.io.File.createTempFile("clip", ".mp4").apply { writeBytes(ByteArray(10)) }
        try {
            val file = sharedFileOfStaged(
                name = "clip.mov",
                mime = "video/quicktime",
                limit = SHARE_MAX_FILE_BYTES.toLong(),
                compressionAttempted = true,
                compressed = compressed,
            )
            // Сжатая копия уезжает как MP4: контейнер изменился — имя и MIME с ним.
            assertEquals("clip.mp4", file.name)
            assertEquals("video/mp4", file.mimeType)
            assertEquals(compressed.absolutePath, file.part?.filePath)
            assertEquals(10L, file.part?.byteSize)
            assertEquals(VideoCompressionOutcome.COMPRESSED, file.videoCompression)
            assertNull(file.unavailable)
        } finally {
            compressed.delete()
        }
    }

    @Test fun sharedFileOfStagedFallsBackToOriginalWhenCompressionFails() {
        val original = java.io.File.createTempFile("orig", ".mov").apply { writeBytes(ByteArray(4)) }
        try {
            val failed = sharedFileOfStaged(
                name = "clip.mov",
                mime = "video/quicktime",
                limit = SHARE_MAX_FILE_BYTES.toLong(),
                compressionAttempted = true,
                staged = StagedShareFile(original, complete = true),
            )
            // Сбой сжатия — оригинал с честной пометкой для UI.
            assertEquals("clip.mov", failed.name)
            assertEquals("video/quicktime", failed.mimeType)
            assertEquals(original.absolutePath, failed.part?.filePath)
            assertEquals(VideoCompressionOutcome.FAILED, failed.videoCompression)

            // Без попытки сжатия (не видео либо переключатель выключен) статуса нет.
            val untouched = sharedFileOfStaged(
                name = "doc.pdf",
                mime = "application/pdf",
                limit = SHARE_MAX_FILE_BYTES.toLong(),
                compressionAttempted = false,
                staged = StagedShareFile(original, complete = true),
            )
            assertNull(untouched.videoCompression)
        } finally {
            original.delete()
        }
    }

    @Test fun sharedFileOfStagedRespectsLimitsAndDeletesIncompleteCopy() {
        // Суммарный бюджет исчерпан — файл не доставляется.
        assertEquals(
            SharedFileUnavailable.TOTAL_LIMIT,
            sharedFileOfStaged("a.mp4", "video/mp4", limit = 0, compressionAttempted = true).unavailable,
        )
        assertEquals(
            SharedFileUnavailable.UNREADABLE,
            sharedFileOfStaged("b.mp4", "video/mp4", limit = SHARE_MAX_FILE_BYTES.toLong(), compressionAttempted = false).unavailable,
        )
        // Неполная копия удаляется; причина зависит от того, какой лимит её оборвал.
        val byFileLimit = java.io.File.createTempFile("big", ".bin")
        assertEquals(
            SharedFileUnavailable.TOO_LARGE,
            sharedFileOfStaged(
                "c.mp4",
                "video/mp4",
                limit = SHARE_MAX_FILE_BYTES.toLong(),
                compressionAttempted = true,
                staged = StagedShareFile(byFileLimit, complete = false),
            ).unavailable,
        )
        assertFalse(byFileLimit.exists())
        val byTotalLimit = java.io.File.createTempFile("big2", ".bin")
        assertEquals(
            SharedFileUnavailable.TOTAL_LIMIT,
            sharedFileOfStaged(
                "d.mp4",
                "video/mp4",
                limit = SHARE_MAX_FILE_BYTES.toLong() - 1,
                compressionAttempted = true,
                staged = StagedShareFile(byTotalLimit, complete = false),
            ).unavailable,
        )
        assertFalse(byTotalLimit.exists())
    }

    @Test fun compressedVideoNameFollowsMp4Container() {
        assertEquals("clip.mp4", compressedVideoName("clip.mov"))
        assertEquals("clip.mp4", compressedVideoName("clip"))
        assertEquals(".hidden.mp4", compressedVideoName(".hidden"))
        assertEquals("a.b.mp4", compressedVideoName("a.b.mkv"))
    }

    @Test fun withCompressionStatusReportsProgressUntilNull() = runBlocking {
        // Контракт статуса: 0 до работы, проценты по ходу, null после — на любом выходе.
        val seen = mutableListOf<Int?>()
        assertTrue(
            withCompressionStatus({ state -> seen += state }) { onProgress ->
                onProgress(42)
                onProgress(80)
                true
            },
        )
        assertEquals(listOf<Int?>(0, 42, 80, null), seen)

        seen.clear()
        val failure = runCatching {
            withCompressionStatus({ state -> seen += state }) { error("compress failed") }
        }.exceptionOrNull()
        assertNotNull(failure)
        assertEquals(listOf<Int?>(0, null), seen)

        seen.clear()
        assertFalse(withCompressionStatus({ state -> seen += state }) { false })
        assertEquals(listOf<Int?>(0, null), seen)
    }

    @Test fun withCompressionStatusClearsStateOnCancellation() = runBlocking {
        // «null на любом выходе» включает отмену — самый хрупкий путь.
        val seen = mutableListOf<Int?>()
        val job = launch {
            withCompressionStatus({ state -> seen += state }) { awaitCancellation() }
        }
        yield()
        job.cancelAndJoin()
        assertEquals(listOf<Int?>(0, null), seen)
    }

    @Test fun stagingLimitNarrowsByRemainingBudget() {
        assertEquals(SHARE_MAX_FILE_BYTES.toLong(), stagingLimit(0L))
        // Ровно лимит файла в остатке — сужения нет.
        assertEquals(
            SHARE_MAX_FILE_BYTES.toLong(),
            stagingLimit((SHARE_MAX_FILES_TOTAL_BYTES - SHARE_MAX_FILE_BYTES).toLong()),
        )
        // Остаток меньше лимита файла — потолок сужается до остатка.
        assertEquals(10L, stagingLimit((SHARE_MAX_FILES_TOTAL_BYTES - 10).toLong()))
        // Бюджет исчерпан — копии не будет.
        assertTrue(stagingLimit(SHARE_MAX_FILES_TOTAL_BYTES.toLong()) <= 0)
        assertTrue(stagingLimit((SHARE_MAX_FILES_TOTAL_BYTES + 5).toLong()) <= 0)
    }

    @Test fun videoCompressionOffSendsOriginalWithoutTranscoding() {
        // OFF — обходной путь: уходит оригинал, предупреждение о неудаче
        // сжатия не появляется (compressionAttempted = false).
        assertNull(videoCompressionPresetOrNull(VideoCompression.OFF, "video/mp4", 100L))
    }

    @Test fun videoCompressionPresetNeedsVideoMimeAndBudget() {
        assertEquals(
            VideoCompressionPreset.STRONG,
            videoCompressionPresetOrNull(VideoCompression.STRONG, "video/mp4", 100L),
        )
        // Не видео — транскодировать нечего.
        assertNull(videoCompressionPresetOrNull(VideoCompression.STANDARD, "image/png", 100L))
        // Бюджет исчерпан — копия не нужна.
        assertNull(videoCompressionPresetOrNull(VideoCompression.STANDARD, "video/mp4", 0L))
    }

    @Test fun compressedCopyOrNullKeepsOnlyCopyWithinLimit() {
        val ok = java.io.File.createTempFile("copy", ".mp4").apply { writeBytes(ByteArray(10)) }
        try {
            assertEquals(ok, compressedCopyOrNull(ok, produced = true, limit = 10L))
        } finally {
            ok.delete()
        }
        // Копия больше лимита бюджета — удаляется, уходит оригинал.
        val big = java.io.File.createTempFile("big", ".mp4").apply { writeBytes(ByteArray(11)) }
        assertNull(compressedCopyOrNull(big, produced = true, limit = 10L))
        assertFalse(big.exists())
        // Сжатие не произвело файл — удаляется пустой хвост.
        val empty = java.io.File.createTempFile("empty", ".mp4")
        assertNull(compressedCopyOrNull(empty, produced = false, limit = 10L))
        assertFalse(empty.exists())
    }

    @Test fun fileDeliveryWarningAdvisoryFlagsUndeclaredSupportButNeverBlocks() {
        val video = SharedFile("clip.mp4", "video/mpeg", part = FilePart("clip.mp4", "video/mpeg", "AAAA"))
        val pdf = SharedFile("doc.pdf", "application/pdf", part = FilePart("doc.pdf", "application/pdf", "AAAA"))
        val image = SharedFile("pic.png", "image/png", part = FilePart("pic.png", "image/png", "AAAA"))
        val audio = SharedFile("note.mp3", "audio/mpeg", part = FilePart("note.mp3", "audio/mpeg", "AAAA"))
        val docx = SharedFile(
            "spec.docx",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            part = FilePart("spec.docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "AAAA"),
        )

        // Файлы уезжают проводом (Gemini), но модель не заявляет их категории —
        // advisory-строки вместо спокойного «уйдёт».
        assertEquals(
            R.string.share_file_model_video_advisory,
            fileDeliveryWarning(video, ModelProtocol.GEMINI_GENERATE, advisory = ModelFileAdvisory.VIDEO),
        )
        assertEquals(
            R.string.share_file_model_pdf_advisory,
            fileDeliveryWarning(pdf, ModelProtocol.GEMINI_GENERATE, advisory = ModelFileAdvisory.PDF),
        )
        assertEquals(
            R.string.share_file_model_image_advisory,
            fileDeliveryWarning(image, ModelProtocol.GEMINI_GENERATE, advisory = ModelFileAdvisory.IMAGE),
        )
        assertEquals(
            R.string.share_file_model_audio_advisory,
            fileDeliveryWarning(audio, ModelProtocol.GEMINI_GENERATE, advisory = ModelFileAdvisory.AUDIO),
        )
        assertEquals(
            R.string.share_file_model_file_advisory,
            fileDeliveryWarning(docx, ModelProtocol.OPENAI_RESPONSES, advisory = ModelFileAdvisory.FILE),
        )
        // Заявленная поддержка и отсутствие advisory — никакой строки.
        assertNull(fileDeliveryWarning(pdf, ModelProtocol.GEMINI_GENERATE))
        // Недоставка важнее: при problem показывается её причина, не advisory.
        assertEquals(
            R.string.share_file_skip_too_large,
            fileDeliveryWarning(
                SharedFile("big.mp4", "video/mpeg", unavailable = SharedFileUnavailable.TOO_LARGE),
                ModelProtocol.GEMINI_GENERATE,
                advisory = ModelFileAdvisory.VIDEO,
            ),
        )
    }

    @Test fun buildShareAskAdvisoryWarnsInContentButStillAttaches() {
        val templates = SharePromptTemplates(
            text = "Текст: %1\$s\n",
            image = "Изображение: %1\$s\n",
            file = "Файл: %1\$s\n",
            fileText = "Файл %1\$s:\n%2\$s\n",
            fileTooLarge = "Большой: %1\$s (%2\$d)\n",
            fileTotalLimit = "Суммарно: %1\$s (%2\$d)\n",
            fileTooMany = "Лишний: %1\$s (%2\$d)\n",
            fileUnreadable = "Нечитаемый: %1\$s\n",
            fileModelAdvisory = "Advisory: %1\$s\n",
            imagesModelAdvisory = "ImagesAdvisory\n",
            imagesVisionDisabled = "ImagesVisionOff\n",
        )
        val video = SharedFile("clip.mp4", "video/mpeg", part = FilePart("clip.mp4", "video/mpeg", "AAAA"))
        val pdf = SharedFile("doc.pdf", "application/pdf", part = FilePart("doc.pdf", "application/pdf", "AAAA"))
        val textFile = SharedFile("note.txt", "text/plain", text = "привет")
        // Каталог: модель заявляет текст/изображения/PDF, но не видео.
        val support = ModelFileSupport(attachment = true, inputModalities = setOf("text", "image", "pdf"))

        val ask = buildShareAsk(
            SharePayload(null, emptyList(), emptyList()),
            "вопрос",
            templates,
            emptyList(),
            listOf(video, pdf, textFile),
            protocol = ModelProtocol.GEMINI_GENERATE,
            modelSupport = support,
            visionEnabled = true,
        )
        // Advisory только про видео; PDF и текст описаны обычно. Файлы доставлены.
        assertTrue(ask.contentDesc.contains("Advisory: clip.mp4 (video/mpeg)"))
        assertTrue(ask.contentDesc.contains("Файл: doc.pdf (application/pdf)"))
        assertTrue(ask.contentDesc.contains("Файл note.txt"))
        assertFalse(ask.contentDesc.contains("Advisory: doc.pdf"))
        assertFalse(ask.contentDesc.contains("Advisory: note.txt"))
        assertEquals(listOf("clip.mp4", "doc.pdf"), ask.files.map { it.name })

        // Без данных каталога (или с поддержкой) — описание без предупреждений.
        val plain = buildShareAsk(
            SharePayload(null, emptyList(), emptyList()),
            "вопрос",
            templates,
            emptyList(),
            listOf(video),
            protocol = ModelProtocol.GEMINI_GENERATE,
            visionEnabled = true,
        )
        assertFalse(plain.contentDesc.contains("Advisory"))
        // Изображений в ходе нет — строка недоставки «зрение отключено» не
        // появляется даже при vision=false (guard по числу изображений).
        val noImages = buildShareAsk(
            SharePayload(null, emptyList(), emptyList()),
            "вопрос",
            templates,
            emptyList(),
            emptyList(),
            visionEnabled = false,
        )
        assertFalse(noImages.contentDesc.contains("ImagesVisionOff"))
    }

    @Test fun buildShareAskAdvisoryStaysSilentWhenWireWillNotDeliver() {
        val templates = SharePromptTemplates(
            text = "Текст: %1\$s\n",
            image = "Изображение: %1\$s\n",
            file = "Файл: %1\$s\n",
            fileText = "Файл %1\$s:\n%2\$s\n",
            fileTooLarge = "Большой: %1\$s (%2\$d)\n",
            fileTotalLimit = "Суммарно: %1\$s (%2\$d)\n",
            fileTooMany = "Лишний: %1\$s (%2\$d)\n",
            fileUnreadable = "Нечитаемый: %1\$s\n",
            fileModelAdvisory = "Advisory: %1\$s\n",
            imagesModelAdvisory = "ImagesAdvisory\n",
            imagesVisionDisabled = "ImagesVisionOff\n",
        )
        // Видео на OpenAI-проводе не уедет байтами (маппер допишет свою заметку):
        // advisory «содержимое отправлено, но модель может не поддерживать»
        // противоречил бы ей — предупреждение каталога молчит.
        val video = SharedFile("clip.mp4", "video/mpeg", part = FilePart("clip.mp4", "video/mpeg", "AAAA"))
        val support = ModelFileSupport(attachment = true, inputModalities = setOf("text", "image", "pdf"))

        val ask = buildShareAsk(
            SharePayload(null, emptyList(), emptyList()),
            "вопрос",
            templates,
            emptyList(),
            listOf(video),
            protocol = ModelProtocol.OPENAI_COMPLETIONS,
            modelSupport = support,
            visionEnabled = true,
        )
        assertFalse(ask.contentDesc.contains("Advisory"))
        // Файл уходит в запрос целиком — байты вырежет маппер и допишет заметку
        // недоставки (см. filesUnsupportedNote); advisory про «отправлено, но...»
        // здесь противоречил бы ей.
        assertEquals(listOf("clip.mp4"), ask.files.map { it.name })

        // Панель и описание используют один гейт: панель показывает недоставку
        // (fileContentSkipped), а не advisory.
        assertTrue(fileContentSkipped(video, ModelProtocol.OPENAI_COMPLETIONS, null))
        assertNull(fileModelAdvisory(video, ModelProtocol.OPENAI_COMPLETIONS, null, support))
    }

    @Test fun imagesAdvisoryWarnsOnlyForUndeclaredImages() {
        // Изображения уезжают на любом проводе: advisory их не режет
        // (buildShareAsk всегда добавляет их в images), только предупреждает.
        val textOnly = ModelFileSupport(attachment = true, inputModalities = setOf("text", "pdf"))
        assertEquals(ModelFileAdvisory.IMAGE, imagesModelAdvisory(1, textOnly))
        // Изображений в ходе нет — предупреждать не о чем.
        assertNull(imagesModelAdvisory(0, textOnly))
        // Изображения заявлены либо данных каталога нет — молчим.
        assertNull(imagesModelAdvisory(1, ModelFileSupport(attachment = true, inputModalities = setOf("text", "image"))))
        assertNull(imagesModelAdvisory(1, null))
    }

    @Test fun videoDeliveryFollowsDeclaredModalitiesInPanelToo() {
        val video = SharedFile("clip.mp4", "video/mp4", part = FilePart("clip.mp4", "video/mp4", "AAAA"))
        val declaredVideo = ModelFileSupport(
            attachment = true, inputModalities = setOf("text", "video"), trustedForDelivery = true,
        )
        // Факт только из community-каталога — предупреждение остаётся, доставку
        // не открывает (панель и маппер обязаны сходиться).
        val catalogSaysVideo = ModelFileSupport(attachment = true, inputModalities = setOf("text", "video"))

        // Модель заявила видео в листинге провайдера — видео уезжает video_url-частью:
        // панель не обещает недоставку, бюджет его считает, advisory молчит.
        assertEquals(
            listOf(null),
            sharedFileProblems(listOf(video), ModelProtocol.OPENAI_COMPLETIONS, declaredVideo),
        )
        assertNull(fileDeliveryWarning(video, ModelProtocol.OPENAI_COMPLETIONS, null, null, declaredVideo))
        assertNull(fileModelAdvisory(video, ModelProtocol.OPENAI_COMPLETIONS, null, declaredVideo))

        // Каталог заявил, листинг нет — видео не уезжает: честная недоставка.
        assertEquals(
            R.string.share_file_skip_video_unsupported,
            fileDeliveryWarning(video, ModelProtocol.OPENAI_COMPLETIONS, null, null, catalogSaysVideo),
        )
        assertTrue(fileContentSkipped(video, ModelProtocol.OPENAI_COMPLETIONS, null, catalogSaysVideo))

        // Не заявила — прежняя честная недоставка проводом.
        assertEquals(
            R.string.share_file_skip_video_unsupported,
            fileDeliveryWarning(video, ModelProtocol.OPENAI_COMPLETIONS, null, null, ModelFileSupport(inputModalities = setOf("text"))),
        )
        assertTrue(
            fileContentSkipped(video, ModelProtocol.OPENAI_COMPLETIONS, null, ModelFileSupport(inputModalities = setOf("text"))),
        )
    }

    @Test fun imagesDeliveryWarningPrioritizesVisionOverCatalogAdvisory() {
        val declared = ModelFileSupport(attachment = true, inputModalities = setOf("text", "image"))
        val notDeclared = ModelFileSupport(attachment = true, inputModalities = setOf("text", "pdf"))

        // Зрение выключено — недоставка важнее advisory: агент вырежет образы
        // с заметкой, и «будет отправлено, но...» было бы ложью.
        assertEquals(
            R.string.share_images_skip_vision_disabled,
            imagesDeliveryWarning(false, 1, declared),
        )
        assertEquals(
            R.string.share_images_skip_vision_disabled,
            imagesDeliveryWarning(false, 1, notDeclared),
        )
        // Модель не найдена в каталоге (support = null) — но агент всё равно
        // режет при vision=false: панель обязана сказать, а не молчать.
        assertEquals(
            R.string.share_images_skip_vision_disabled,
            imagesDeliveryWarning(false, 1, null),
        )
        // Зрение включено — advisory каталога либо молчание.
        assertEquals(R.string.share_file_model_image_advisory, imagesDeliveryWarning(true, 1, notDeclared))
        assertNull(imagesDeliveryWarning(true, 1, declared))
        // Флаг ещё не прочитан — про зрение не утверждаем; advisory каталога остаётся.
        assertEquals(R.string.share_file_model_image_advisory, imagesDeliveryWarning(null, 1, notDeclared))
        assertNull(imagesDeliveryWarning(null, 1, declared))
        // Изображений в ходе нет — нечего предупреждать.
        assertNull(imagesDeliveryWarning(false, 0, notDeclared))
        assertNull(imagesDeliveryWarning(true, 0, notDeclared))
    }

    @Test fun pinOfPastTurnUpdatesMemoryAndStorage_andPinOfCurrentRidesItsRecord() = runTest(dispatcher) {
        val vm = vm()
        ready(vm, "A")
        vm.ask(request("first"))
        runCurrent()
        val pastId = vm.turns.single().id

        var round = 0
        reply = {
            if (round++ == 0) flowOf(
                ChatChunk.ToolCall("c1", "message_pin", """{"message_id":"$pastId:0","note":"референс"}"""),
                ChatChunk.ToolCall("c2", "message_pin", """{"message_id":"current:0","note":"текущий"}"""),
                ChatChunk.Finish("tool_calls"),
            ) else flowOf(ChatChunk.Content("done"), ChatChunk.Finish("stop"))
        }
        vm.ask(request("second"))
        runCurrent()

        // Прошлый ход закреплён и в ленте (бюджеты следующих ходов), и в хранилище.
        assertEquals(MessagePin("референс"), vm.turns.first { it.id == pastId }.turn.userPin)
        // Текущий ход закреплён флагом своей реплики при записи.
        assertEquals(MessagePin("текущий"), vm.turns.first { it.turn.userText == "second" }.turn.userPin)
        val rows = storage.rows.getValue("A")
        assertEquals(MessagePin("референс"), rows.first { it.id == pastId }.turn.userPin)
        assertEquals(MessagePin("текущий"), rows.first { it.turn.userText == "second" }.turn.userPin)
    }

    /**
     * Регрессия дефекта устройства: в Share закрепление запрашивается у
     * пользователя (approval gate), а не отклоняется молча — иначе флаг не
     * ставится и фото референса вырезается бюджетом на длинной сессии.
     */
    @Test fun pinRequestWaitsForUserDecisionInsteadOfAutoDeny() = runTest(dispatcher) {
        policy = InMemoryApprovalPolicy()
        val vm = vm()
        ready(vm, "A")
        var round = 0
        reply = {
            if (round++ == 0) flowOf(
                ChatChunk.ToolCall("c1", "message_pin", """{"message_id":"current:0"}"""),
                ChatChunk.Finish("tool_calls"),
            ) else flowOf(ChatChunk.Content("done"), ChatChunk.Finish("stop"))
        }
        vm.ask(request("первый"))
        runCurrent()

        // Share ждёт решения пользователя: второй запрос к модели не ушёл.
        assertEquals(1, requests.size)
        assertTrue(vm.isStreaming)
        assertNotNull(vm.pendingApproval)

        vm.resolveApproval(ApprovalDecision.ALLOW_ONCE)
        runCurrent()

        // После разрешения закрепление выполняется и ход записывается с флагом.
        assertEquals(2, requests.size)
        assertEquals(MessagePin(), vm.turns.single().turn.userPin)
    }

    @Test fun deniedPinIsNotApplied() = runTest(dispatcher) {
        policy = InMemoryApprovalPolicy()
        val vm = vm()
        ready(vm, "A")
        var round = 0
        reply = {
            if (round++ == 0) flowOf(
                ChatChunk.ToolCall("c1", "message_pin", """{"message_id":"current:0"}"""),
                ChatChunk.Finish("tool_calls"),
            ) else flowOf(ChatChunk.Content("done"), ChatChunk.Finish("stop"))
        }
        vm.ask(request("первый"))
        runCurrent()
        assertNotNull(vm.pendingApproval)

        vm.resolveApproval(ApprovalDecision.DENY)
        runCurrent()

        assertNull(vm.pendingApproval)
        assertNull(vm.turns.single().turn.userPin)
    }

    @Test fun pendingApprovalIsClearedWhenConversationChanges() = runTest(dispatcher) {
        policy = InMemoryApprovalPolicy()
        val vm = vm()
        ready(vm, "A")
        reply = {
            flowOf(
                ChatChunk.ToolCall("c1", "message_pin", """{"message_id":"current:0"}"""),
                ChatChunk.Finish("tool_calls"),
            )
        }
        vm.ask(request("первый"))
        runCurrent()
        assertNotNull(vm.pendingApproval)

        vm.openChat(summary("B"))
        runCurrent()

        assertNull(vm.pendingApproval)
    }

    @Test fun cancelTurnStopsStreamWithoutRecordingEmptyTurn() = runTest(dispatcher) {
        val vm = vm()
        ready(vm, "A")
        reply = { flow { awaitCancellation() } }
        vm.ask(request("первый"))
        runCurrent()
        assertTrue(vm.isStreaming)

        vm.cancelTurn()
        runCurrent()

        assertFalse(vm.isStreaming)
        assertTrue(vm.turns.isEmpty())
    }

    @Test fun pinnedReferenceImageReachesLaterRequests() = runTest(dispatcher) {
        val vm = vm()
        val image = ImagePart("aW1hZ2U=")
        vm.newChat()
        vm.loadPayload { ShareAttachments(images = listOf(image)) }
        runCurrent()
        vm.ask(request("первый", images = listOf(image)))
        runCurrent()
        val pastId = vm.turns.single().id

        var round = 0
        reply = {
            if (round++ == 0) flowOf(
                ChatChunk.ToolCall("c1", "message_pin", """{"message_id":"$pastId:0","note":"референс"}"""),
                ChatChunk.Finish("tool_calls"),
            ) else flowOf(ChatChunk.Content("done"), ChatChunk.Finish("stop"))
        }
        vm.ask(request("второй"))
        runCurrent()

        reply = { flowOf(ChatChunk.Content("готово"), ChatChunk.Finish("stop")) }
        vm.ask(request("третий"))
        runCurrent()

        // Закреплённое фото референса доставляется в текущем сообщении каждого
        // следующего запроса (свежая позиция — в поле зрения модели) с указанием
        // источника и заметки закрепления рядом с образом; историческое сообщение
        // остаётся с меткой.
        val current = requests.last().last {
            it.role == ChatRole.USER && it.content.contains("current_user_input")
        }
        assertNotNull("закреплённое фото не дошло до запроса", current.images.firstOrNull { it == image })
        assertTrue("источник референса не указан", current.content.contains(pastId))
        assertTrue("заметка закрепления не доставлена с референсом", current.content.contains("\"note\":\"референс\""))
        assertTrue(
            "историческое сообщение потеряло метку закрепления",
            requests.last().any { it.content.contains(pastId) && it.content.contains("\"pinned\"") },
        )
    }

    private class FakeNetwork : ru.outsideproarts.oassist.core.net.NetworkHandle {
        override val isOnline = MutableStateFlow(false)
    }

    private class Store : ShareChatStore {
        val rows = mutableMapOf("A" to mutableListOf<StoredTurnEntry>(), "B" to mutableListOf())
        val deleted = mutableListOf<String>()
        /** Ходы, переданные в deleteTurn/deleteTurnsAfter (цель стирания). */
        val deletedTurns = mutableListOf<String>()
        var created = 0
        var failBind = false
        var beforeLoad: suspend (String) -> Unit = {}
        var beforeCreate: suspend () -> Unit = {}
        var beforeAppend: suspend (StoredTurn) -> Unit = {}
        var beforeDeleteTurn: suspend (String) -> Unit = {}
        override suspend fun loadTurnEntries(id: String): List<StoredTurnEntry> {
            beforeLoad(id)
            return rows[id].orEmpty().toList()
        }
        override suspend fun title(id: String) = id
        override suspend fun createChat(mode: AssistMode, title: String): String {
            beforeCreate()
            return "new-${++created}".also { rows[it] = mutableListOf() }
        }
        override suspend fun appendTurn(id: String, turn: StoredTurn, turnId: String) {
            beforeAppend(turn)
            rows.getValue(id).add(StoredTurnEntry(turnId, turn))
        }
        override suspend fun deleteTurn(id: String, turnId: String) {
            beforeDeleteTurn(turnId)
            deletedTurns.add(turnId)
            rows[id]?.removeAll { it.id == turnId }
        }
        override suspend fun deleteTurnsAfter(id: String, turnId: String) {
            beforeDeleteTurn(turnId)
            deletedTurns.add(turnId)
            val list = rows[id] ?: return
            val index = list.indexOfFirst { it.id == turnId }
            if (index >= 0) while (list.size > index + 1) list.removeAt(list.size - 1)
        }
        override suspend fun deleteChat(id: String) { deleted.add(id); rows.remove(id) }
        override suspend fun renameChat(id: String, title: String) = Unit
        override suspend fun setPin(id: String, turnId: String, messageIndex: Int, pinned: Boolean, note: String?): Boolean {
            val entry = rows[id]?.indexOfFirst { it.id == turnId } ?: return false
            if (entry < 0) return false
            val list = rows.getValue(id)
            list[entry] = list[entry].copy(turn = list[entry].turn.withMessagePin(messageIndex, pinned, note))
            return true
        }
        override fun diagnosticGeneration(id: String) = 0L
        override suspend fun bindDiagnosticOperation(id: String, operation: String, generation: Long?) { if (failBind) error("bind failed") }
    }
}
