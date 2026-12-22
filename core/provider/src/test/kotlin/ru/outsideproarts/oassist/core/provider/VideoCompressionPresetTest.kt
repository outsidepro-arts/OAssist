package ru.outsideproarts.oassist.core.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.outsideproarts.oassist.core.model.VideoCompression

class VideoCompressionPresetTest {

    @Test
    fun needsDownscaleOnlyForFramesLargerThanTarget() {
        // Неизвестный размер чистая функция не решает (false) — при
        // непрочитанных метаданных масштабирует вызывающий.
        assertFalse(VideoCompressionPreset.STANDARD.needsDownscale(0, 0))
        assertFalse(VideoCompressionPreset.STANDARD.needsDownscale(-1, 480))
        // Мелкое видео не увеличивается: апскейл тратит битрейт без качества.
        assertFalse(VideoCompressionPreset.STANDARD.needsDownscale(320, 240))
        assertFalse(VideoCompressionPreset.STANDARD.needsDownscale(480, 480))
        // Портрет и ландшафт: короткая сторона выше цели — уменьшаем.
        assertTrue(VideoCompressionPreset.STANDARD.needsDownscale(1080, 1920))
        assertTrue(VideoCompressionPreset.STANDARD.needsDownscale(1920, 1080))
        // Порог зависит от пресета: у STRONG цель ниже, у LIGHT — выше.
        assertTrue(VideoCompressionPreset.STRONG.needsDownscale(480, 480))
        assertFalse(VideoCompressionPreset.LIGHT.needsDownscale(720, 1280))
    }

    @Test
    fun ofMapsEveryCompressionModeAndOffToNull() {
        // OFF — пресета нет: вызывающий отправляет оригинал без транскодирования.
        assertNull(VideoCompressionPreset.of(VideoCompression.OFF))
        assertEquals(VideoCompressionPreset.LIGHT, VideoCompressionPreset.of(VideoCompression.LIGHT))
        assertEquals(VideoCompressionPreset.STANDARD, VideoCompressionPreset.of(VideoCompression.STANDARD))
        assertEquals(VideoCompressionPreset.STRONG, VideoCompressionPreset.of(VideoCompression.STRONG))
    }
}
