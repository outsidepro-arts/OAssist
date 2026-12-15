package ru.outsideproarts.oassist.chat

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteractionCollection
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.platform.app.InstrumentationRegistry

private val messageActionsLabel: String by lazy {
    InstrumentationRegistry.getInstrumentation().targetContext
        .getString(ru.outsideproarts.oassist.core.ui.R.string.msg_actions_menu)
}

/**
 * Сообщения ленты с меню действий — узлы с длинным нажатием; порядок индексов —
 * порядок пузырей в ленте. Меню открывается удержанием; в сценариях используется
 * semantic-двойник жеста ([openMessageActions]) — сам жест проверяется отдельно.
 */
internal fun ComposeTestRule.messageActionMenus(): SemanticsNodeInteractionCollection =
    onAllNodes(
        SemanticsMatcher("message actions menu") {
            it.config.getOrNull(SemanticsActions.OnLongClick)?.label == messageActionsLabel
        },
    )

/** Тела сообщений: узел несёт имя (текст), custom actions и меню по удержанию. */
internal fun ComposeTestRule.messageActionBodies(): SemanticsNodeInteractionCollection =
    onAllNodes(
        SemanticsMatcher("message body with custom actions and menu") {
            it.config.getOrNull(SemanticsActions.CustomActions) != null &&
                it.config.getOrNull(SemanticsActions.OnLongClick)?.label == messageActionsLabel
        },
    )

/** Открыть меню действий сообщения (semantic-двойник длинного нажатия). */
internal fun ComposeTestRule.openMessageActions(index: Int) {
    messageActionMenus()[index].performSemanticsAction(SemanticsActions.OnLongClick)
}
