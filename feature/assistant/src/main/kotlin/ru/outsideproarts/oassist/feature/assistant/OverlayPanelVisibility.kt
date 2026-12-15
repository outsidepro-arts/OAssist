package ru.outsideproarts.oassist.feature.assistant

/**
 * Видимость панели оверлея: пока её не держит скрытой ни одна из причин —
 * координатный жест агента или видимые экраны главного приложения. Явный вызов
 * ассистента ([pinnedByInvocation]) показывает панель поверх экранов приложения;
 * флаг сбрасывается уходом в «Настройки режима».
 *
 * Экраны главного окна учитываются счётчиком экземпляров ([appScreenStarted]/
 * [appScreenStopped]): при повороте старый экземпляр останавливается до запуска
 * нового, и правило не должно «забывать» скрытие между ними. Возврат панели
 * после остановки последнего окна отложен на [RESTORE_DELAY_MS]: за паузу
 * стартует новый экземпляр и отменяет возврат — панель не мигает.
 */
internal class OverlayPanelVisibility(
    private val postDelayed: (Runnable, Long) -> Unit = { action, _ -> action.run() },
    private val cancel: (Runnable) -> Unit = {},
) {
    var hiddenForGesture = false
    var pinnedByInvocation = false
    private val startedAppScreens = mutableSetOf<Any>()
    private var pendingRestore: Runnable? = null

    /** Главное окно на экране (хотя бы один экземпляр). */
    val appScreensVisible: Boolean get() = startedAppScreens.isNotEmpty()

    /** Запустился экземпляр главного окна; отменяет отложенный возврат панели. */
    fun appScreenStarted(token: Any) {
        startedAppScreens.add(token)
        pendingRestore?.let(cancel)
        pendingRestore = null
    }

    /**
     * Остановился экземпляр главного окна. [onRestore] — вернуть панель: вызов
     * откладывается на [RESTORE_DELAY_MS] и отменяется стартом нового экземпляра.
     */
    fun appScreenStopped(token: Any, onRestore: () -> Unit) {
        startedAppScreens.remove(token)
        if (startedAppScreens.isNotEmpty()) return
        pendingRestore?.let(cancel)
        val restore = Runnable {
            pendingRestore = null
            onRestore()
        }
        pendingRestore = restore
        postDelayed(restore, RESTORE_DELAY_MS)
    }

    /**
     * Панель видима, пока её не держит скрытой ни одна из причин; до истечения
     * паузы возврата окно считается видимым — панель не мигает при повороте.
     */
    val visible: Boolean
        get() = !(hiddenForGesture ||
            ((appScreensVisible || pendingRestore != null) && !pinnedByInvocation))

    companion object {
        /** Пауза между остановкой и запуском окна при повороте. */
        const val RESTORE_DELAY_MS = 500L
    }
}
