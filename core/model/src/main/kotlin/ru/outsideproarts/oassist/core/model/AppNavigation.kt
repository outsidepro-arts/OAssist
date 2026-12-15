package ru.outsideproarts.oassist.core.model

/**
 * Контракт запуска главного окна из внешних точек входа (оверлей и сессионное
 * уведомление ассистента): extra стартового Intent — либо имя [AssistMode],
 * для которого открыть экран «Настройки режима», либо флаг «открыть чат
 * ассистента» (главное окно открывается на вкладке чата с диалогом ассистента).
 * MainActivity обрабатывает extra в onCreate и onNewIntent; ссылки на класс
 * из app-модуля у вызывающих нет.
 */
object AppNavigation {
    const val EXTRA_OPEN_MODE_CONFIG = "ru.outsideproarts.oassist.OPEN_MODE_CONFIG"
    const val EXTRA_OPEN_ASSISTANT_CHAT = "ru.outsideproarts.oassist.OPEN_ASSISTANT_CHAT"
}
