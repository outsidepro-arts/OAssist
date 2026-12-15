package ru.outsideproarts.oassist.feature.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Видимость панели оверлея: скрыта на время экранов главного окна (счётчик
 * экземпляров переживает поворот, возврат отложен и отменяется стартом нового
 * экземпляра), вернулась после ухода последнего окна; явный вызов ассистента
 * показывает панель поверх окна и сбрасывается уходом в «Настройки режима».
 */
class OverlayPanelVisibilityTest {

    /** Управляемый планировщик: отложенный возврат выполняется по требованию теста. */
    private class ManualScheduler {
        val pending = mutableListOf<Runnable>()
        val post: (Runnable, Long) -> Unit = { action, _ -> pending.add(action) }
        val cancel: (Runnable) -> Unit = { pending.remove(it) }
        fun runPending() {
            pending.toList().also { pending.clear() }.forEach { it.run() }
        }
    }

    @Test
    fun `панель скрыта, пока главное окно на экране, и возвращается после его ухода`() {
        val scheduler = ManualScheduler()
        val visibility = OverlayPanelVisibility(scheduler.post, scheduler.cancel)
        var restores = 0
        assertTrue(visibility.visible)

        val screen = Any()
        visibility.appScreenStarted(screen)
        assertFalse(visibility.visible)

        visibility.appScreenStopped(screen) { restores += 1 }
        assertEquals(0, restores)
        scheduler.runPending()
        assertEquals(1, restores)
        assertTrue(visibility.visible)
    }

    @Test
    fun `поворот не показывает панель - старт нового экземпляра отменяет возврат`() {
        val scheduler = ManualScheduler()
        val visibility = OverlayPanelVisibility(scheduler.post, scheduler.cancel)
        var restores = 0
        val before = Any()
        val after = Any()
        visibility.appScreenStarted(before)
        assertFalse(visibility.visible)

        // Поворот: старый экземпляр останавливается до запуска нового,
        // возврат панели отложен — панель не показывается в промежутке.
        visibility.appScreenStopped(before) { restores += 1 }
        assertFalse(visibility.visible)
        visibility.appScreenStarted(after)
        assertFalse(visibility.visible)
        scheduler.runPending()
        assertEquals(0, restores)
        assertFalse(visibility.visible)

        // Уход из приложения: последнее окно остановлено, пауза прошла.
        visibility.appScreenStopped(after) { restores += 1 }
        scheduler.runPending()
        assertEquals(1, restores)
        assertTrue(visibility.visible)
    }

    @Test
    fun `остановка одного из окон не возвращает панель`() {
        val scheduler = ManualScheduler()
        val visibility = OverlayPanelVisibility(scheduler.post, scheduler.cancel)
        var restores = 0
        val first = Any()
        val second = Any()
        visibility.appScreenStarted(first)
        visibility.appScreenStarted(second)

        visibility.appScreenStopped(first) { restores += 1 }
        scheduler.runPending()
        assertEquals(0, restores)
        assertFalse(visibility.visible)
    }

    @Test
    fun `явный вызов показывает панель поверх окна и сбрасывается настройками`() {
        val visibility = OverlayPanelVisibility()
        val screen = Any()
        visibility.appScreenStarted(screen)
        assertFalse(visibility.visible)

        visibility.pinnedByInvocation = true
        assertTrue(visibility.visible)

        visibility.pinnedByInvocation = false
        assertFalse(visibility.visible)
    }

    @Test
    fun `жест агента скрывает панель независимо от экранов и вызова`() {
        val visibility = OverlayPanelVisibility()
        visibility.hiddenForGesture = true
        assertFalse(visibility.visible)

        visibility.pinnedByInvocation = true
        assertFalse(visibility.visible)

        visibility.hiddenForGesture = false
        assertTrue(visibility.visible)
    }
}
