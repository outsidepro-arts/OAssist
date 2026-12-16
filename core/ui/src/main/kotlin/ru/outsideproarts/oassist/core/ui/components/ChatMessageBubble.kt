package ru.outsideproarts.oassist.core.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import ru.outsideproarts.oassist.core.a11y.oassistHeading
import ru.outsideproarts.oassist.core.a11y.oassistTouchTarget
import ru.outsideproarts.oassist.core.model.AudioPart
import ru.outsideproarts.oassist.core.model.ProviderUsage
import ru.outsideproarts.oassist.core.model.WorkEvent
import ru.outsideproarts.oassist.core.ui.R
import ru.outsideproarts.oassist.core.ui.markdown.MarkdownText

/** Потолок записей полотна в пузыре — длинные цепочки не раздувают композицию. */
private const val MAX_WORK_EVENTS = 40
private const val MAX_THOUGHT_CHARS = 4000
private const val MAX_TOOL_OUTPUT_CHARS = 500

/**
 * Копирование текста ответа в буфер обмена. Подтверждение тостом обязательно:
 * TalkBack читает тост, и действие для скринридера не остаётся немым.
 */
@Composable
fun rememberAnswerCopier(): (String) -> Unit {
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val done = stringResource(R.string.msg_copy_done)
    return remember(clipboard, context, done) {
        { text ->
            clipboard.nativeClipboard.setPrimaryClip(android.content.ClipData.newPlainText("OAssist", text))
            android.widget.Toast.makeText(context, done, android.widget.Toast.LENGTH_SHORT).show()
        }
    }
}

/**
 * Пузырь реплики (чат, шаринг, история диалога): роль, сворачиваемое полотно
 * «Ход работы» в стиле DeepSeek (мыслевые блоки и вызовы строго в хронологии,
 * статистика — последней строкой) и текст. Голосовой ход — плейсхолдер с
 * длительностью, байты не показываются. Видимый текст не live region —
 * озвучка идёт каналом речи, повтор действием «Озвучить ответ».
 *
 * Действия с сообщением (копировать ответ, озвучить, удалить, откатиться,
 * повторить генерацию) — меню по удержанию текста сообщения; те же пункты
 * продублированы CustomAccessibilityAction. Удаление и откат требуют
 * подтверждения диалогом, повтор — только когда будут удалены последующие
 * сообщения. Null у действия — оно недоступно (идущий ход, реплика без
 * записанного хода). «Копировать» — только на ответах агента: текст ответа
 * копируется через [rememberAnswerCopier].
 */
@Composable
fun ChatMessageBubble(
    isUser: Boolean,
    answer: String,
    audio: AudioPart? = null,
    work: List<WorkEvent> = emptyList(),
    usage: ProviderUsage? = null,
    /** Ход ещё идёт: полотно развёрнуто, по Finish свернётся. */
    isStreaming: Boolean = false,
    /** Скопировать текст ответа (только ответы агента). */
    onCopy: (() -> Unit)? = null,
    onSpeak: (() -> Unit)? = null,
    speakLabel: String,
    /** Удалить сообщение (ход целиком) — вызывается после подтверждения. */
    onDelete: (() -> Unit)? = null,
    /** Откатиться к этому сообщению — вызывается после подтверждения. */
    onRollback: (() -> Unit)? = null,
    /**
     * Повторить генерацию по сообщению: выбранный ход и все последующие удаляются,
     * генерация запускается заново с вводом выбранного сообщения. Вызывается после
     * подтверждения, если [needsRegenerateConfirm].
     */
    onRegenerate: (() -> Unit)? = null,
    /** Есть последующие сообщения — повтор потребует подтверждения с предупреждением. */
    needsRegenerateConfirm: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val roleLabel = if (isUser) {
        stringResource(R.string.msg_role_user)
    } else {
        stringResource(R.string.msg_role_assistant)
    }
    val bodyText = audio?.let { stringResource(R.string.msg_voice_message, it.durationSec) }
        ?: answer.ifEmpty { "…" }
    val deleteLabel = stringResource(R.string.msg_action_delete)
    val rollbackLabel = stringResource(R.string.msg_action_rollback)
    val regenerateLabel = stringResource(R.string.msg_action_regenerate)
    val copyLabel = stringResource(R.string.msg_action_copy)
    val menuLabel = stringResource(R.string.msg_actions_menu)

    var menuExpanded by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmRollback by remember { mutableStateOf(false) }
    var confirmRegenerate by remember { mutableStateOf(false) }
    val hasActions = onCopy != null || onSpeak != null || onDelete != null || onRollback != null || onRegenerate != null

    val bodyActions = buildList {
        onCopy?.let { copy -> add(CustomAccessibilityAction(copyLabel) { copy(); true }) }
        onSpeak?.let { speak -> add(CustomAccessibilityAction(speakLabel) { speak(); true }) }
        onDelete?.let { delete -> add(CustomAccessibilityAction(deleteLabel) { confirmDelete = true; true }) }
        onRollback?.let { rollback -> add(CustomAccessibilityAction(rollbackLabel) { confirmRollback = true; true }) }
        onRegenerate?.let { regenerate ->
            add(
                CustomAccessibilityAction(regenerateLabel) {
                    if (needsRegenerateConfirm) confirmRegenerate = true else regenerate()
                    true
                },
            )
        }
    }
    // Удержание — видимый путь к меню действий; для TalkBack те же пункты
    // продублированы custom actions того же узла. Всё вешается на узел тела
    // сообщения (он же несёт имя узла — текст). Удержание над ссылками markdown
    // и над тоглом «Ход работы» меню не открывает: эти зоны обрабатывают
    // нажатие сами.
    val bodyModifier = if (bodyActions.isEmpty()) {
        Modifier
    } else {
        Modifier
            .pointerInput(Unit) {
                detectTapGestures(onLongPress = { menuExpanded = true })
            }
            .semantics {
                customActions = bodyActions
                onLongClick(label = menuLabel) {
                    menuExpanded = true
                    true
                }
            }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .semantics { paneTitle = roleLabel },
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
    ) {
        Text(
            text = roleLabel,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (hasActions) {
            DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                if (onCopy != null) {
                    DropdownMenuItem(
                        text = { Text(copyLabel) },
                        onClick = {
                            menuExpanded = false
                            onCopy.invoke()
                        },
                    )
                }
                if (onSpeak != null) {
                    DropdownMenuItem(
                        text = { Text(speakLabel) },
                        onClick = {
                            menuExpanded = false
                            onSpeak.invoke()
                        },
                    )
                }
                if (onDelete != null) {
                    DropdownMenuItem(
                        text = { Text(deleteLabel) },
                        onClick = {
                            menuExpanded = false
                            confirmDelete = true
                        },
                    )
                }
                if (onRollback != null) {
                    DropdownMenuItem(
                        text = { Text(rollbackLabel) },
                        onClick = {
                            menuExpanded = false
                            confirmRollback = true
                        },
                    )
                }
                if (onRegenerate != null) {
                    DropdownMenuItem(
                        text = { Text(regenerateLabel) },
                        onClick = {
                            menuExpanded = false
                            if (needsRegenerateConfirm) {
                                confirmRegenerate = true
                            } else {
                                onRegenerate.invoke()
                            }
                        },
                    )
                }
            }
        }
        if (!isUser && (work.isNotEmpty() || usage != null)) {
            WorkBlock(work = work, usage = usage, isStreaming = isStreaming)
        }
        if (!isUser) {
            MarkdownText(
                text = bodyText,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = bodyModifier,
            )
        } else {
            Text(
                text = bodyText,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = bodyModifier,
            )
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.msg_delete_title)) },
            text = { Text(stringResource(R.string.msg_delete_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDelete = false
                        onDelete?.invoke()
                    },
                    modifier = Modifier.oassistTouchTarget(),
                ) {
                    Text(stringResource(R.string.msg_delete_confirm))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmDelete = false },
                    modifier = Modifier.oassistTouchTarget(),
                ) {
                    Text(stringResource(R.string.chats_cancel))
                }
            },
        )
    }
    if (confirmRollback) {
        AlertDialog(
            onDismissRequest = { confirmRollback = false },
            title = { Text(stringResource(R.string.msg_rollback_title)) },
            text = { Text(stringResource(R.string.msg_rollback_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmRollback = false
                        onRollback?.invoke()
                    },
                    modifier = Modifier.oassistTouchTarget(),
                ) {
                    Text(stringResource(R.string.msg_rollback_confirm))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmRollback = false },
                    modifier = Modifier.oassistTouchTarget(),
                ) {
                    Text(stringResource(R.string.chats_cancel))
                }
            },
        )
    }
    if (confirmRegenerate) {
        AlertDialog(
            onDismissRequest = { confirmRegenerate = false },
            title = { Text(stringResource(R.string.msg_regenerate_title)) },
            text = { Text(stringResource(R.string.msg_regenerate_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmRegenerate = false
                        onRegenerate?.invoke()
                    },
                    modifier = Modifier.oassistTouchTarget(),
                ) {
                    Text(stringResource(R.string.msg_regenerate_confirm))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmRegenerate = false },
                    modifier = Modifier.oassistTouchTarget(),
                ) {
                    Text(stringResource(R.string.chats_cancel))
                }
            },
        )
    }
}

/**
 * Полотно «Ход работы» (DeepSeek-стиль): блоки размышлений и вызовы тулов
 * идут последовательно в хронологии появления; токены — последней строкой.
 * Развёрнуто, пока агент думает ([isStreaming]); по готовности ответа
 * сворачивается (ручной тогл при этом сохраняется — эффект срабатывает
 * только на смене флага).
 */
@Composable
private fun WorkBlock(
    work: List<WorkEvent>,
    usage: ProviderUsage?,
    isStreaming: Boolean,
) {
    val title = stringResource(R.string.msg_work_title)
    val expandedState = stringResource(R.string.msg_expanded)
    val collapsedState = stringResource(R.string.msg_collapsed)
    var expanded by remember { mutableStateOf(isStreaming) }
    LaunchedEffect(isStreaming) { expanded = isStreaming }
    val state = if (expanded) expandedState else collapsedState
    val toggleLabel = "$title. $state"

    OAssistPanel(title = title) {
        // Шапка — один сливной узел TalkBack (клик по Row схлопывает детей):
        // «Ход работы, Свёрнут, кнопка». Раньше строка-обёртка жила без имени
        // (пустой узел со статусом), имя и кнопка — отдельными детьми.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .oassistTouchTarget()
                .oassistHeading()
                .semantics {
                    stateDescription = state
                    customActions = listOf(
                        CustomAccessibilityAction(toggleLabel) {
                            expanded = !expanded
                            true
                        },
                    )
                }
                .clickable { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Icon(
                imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                contentDescription = null,
            )
        }
        if (expanded) {
            work.takeLast(MAX_WORK_EVENTS).forEach { event ->
                when (event) {
                    is WorkEvent.Thought -> MarkdownText(
                        text = event.text.take(MAX_THOUGHT_CHARS),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    is WorkEvent.Tool -> {
                        val out = event.output
                        val line = if (out.isNullOrBlank()) {
                            stringResource(R.string.msg_tool_call, event.name)
                        } else {
                            stringResource(R.string.msg_tool_result, event.name) +
                                ": " + out.take(MAX_TOOL_OUTPUT_CHARS)
                        }
                        Text(
                            text = line,
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (event.isError) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                        if (event.images.isNotEmpty()) {
                            val imageDesc = stringResource(R.string.msg_image_attached)
                            event.images.forEach { img ->
                                OAssistImageThumbnail(
                                    base64 = img.imageBase64,
                                    contentDescription = imageDesc,
                                )
                            }
                        }
                    }
                }
            }
            // Статистика хода — последней строкой полотна.
            OAssistUsageLine(usage = usage)
        }
    }
}
