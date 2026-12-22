package ru.outsideproarts.oassist.core.provider

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import java.io.File
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import ru.outsideproarts.oassist.core.model.VideoCompression

/** Период опроса прогресса транскодирования, мс. */
private const val PROGRESS_POLL_MS = 300L

/**
 * Сжатие видео перед доставкой модели. Файлы уходят проводу как есть
 * (см. [FilePart] и FileWire), а современное телефонное видео (1080p/30–60 fps)
 * упирается в лимиты проводов за десятки секунд и заставляет модель отвечать
 * долго: [Media3VideoCompressor] пережимает его в «клип для модели» по
 * выбранному [VideoCompressionPreset].
 */
interface VideoCompressor {
    /**
     * Сжимает видео из [uri] (content/file) в [outputFile] (MP4) по пресету
     * [preset]. [onProgress] — проценты (0..100) по ходу работы.
     * true — сжатая копия записана; false — сжатие не удалось, вызывающий
     * честно отправляет оригинал (доставка не блокируется).
     */
    suspend fun compress(
        uri: Uri,
        outputFile: File,
        preset: VideoCompressionPreset,
        onProgress: (Int) -> Unit = {},
    ): Boolean
}

/**
 * Пресет сжатия «клип для модели»: целевой кадр, частота кадров и битрейты.
 * Числа подобраны под речь в видео (модель слушает говорящего, а не смотрит
 * пейзаж): минута после сжатия ≈ 4–15 МБ в зависимости от пресета.
 */
enum class VideoCompressionPreset(
    /** Целевая короткая сторона кадра: длинная при 16:9 — примерно в 1.78 раза больше. */
    val targetShortSide: Int,
    /** Целевая частота кадров: лишние кадры отбрасываются. */
    val targetFrameRate: Int,
    /** Битрейт видео, бит/с (H.264). */
    val videoBitrate: Int,
    /** Битрейт аудио, бит/с (AAC, моно). */
    val audioBitrate: Int,
) {
    /** 720p, 24 к/с: ≈ 15 МБ/мин. */
    LIGHT(720, 24, 2_000_000, 64_000),

    /** 480p, 15 к/с: ≈ 8 МБ/мин. */
    STANDARD(480, 15, 1_000_000, 48_000),

    /** 360p, 12 к/с: ≈ 4 МБ/мин. */
    STRONG(360, 12, 500_000, 32_000);

    /**
     * Нужно ли уменьшать кадр [width]x[height]. false для неизвестных размеров
     * (0): чистая функция их не решает — вызывающий при нечитаемых метаданных
     * масштабирует (см. Media3VideoCompressor.videoEffects). У мелкого видео —
     * false: апскейл качества не добавляет, но тратит битрейт.
     */
    fun needsDownscale(width: Int, height: Int): Boolean =
        width > 0 && height > 0 && minOf(width, height) > targetShortSide

    companion object {
        /** Интервал ключевых кадров, с. */
        const val I_FRAME_INTERVAL_SECONDS = 2f

        /**
         * Потолок исходного видео: защита ресурсов устройства (транскодирование
         * сверх меры занимает минуты), а не лимит проводов — те считаются по
         * сжатой копии при отправке.
         */
        const val MAX_SOURCE_BYTES = 2L * 1024 * 1024 * 1024

        /**
         * Пресет режима сжатия [mode]; null — сжатие выключено
         * ([VideoCompression.OFF]) и вызывающий отправляет оригинал без
         * транскодирования.
         */
        fun of(mode: VideoCompression): VideoCompressionPreset? = when (mode) {
            VideoCompression.OFF -> null
            VideoCompression.LIGHT -> LIGHT
            VideoCompression.STANDARD -> STANDARD
            VideoCompression.STRONG -> STRONG
        }
    }
}

/**
 * Транскодирование видео на Media3 Transformer (аппаратные кодеки): MP4,
 * H.264/AAC, кадр и частота кадров по пресету, аудио в моно. Всё — потоково,
 * исходник в память не читается. Сбой любого шага — false без исключений:
 * вызывающий отправляет оригинал.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class Media3VideoCompressor(context: Context) : VideoCompressor {

    private val appContext = context.applicationContext

    override suspend fun compress(
        uri: Uri,
        outputFile: File,
        preset: VideoCompressionPreset,
        onProgress: (Int) -> Unit,
    ): Boolean {
        if (sourceSize(uri)?.let { it > VideoCompressionPreset.MAX_SOURCE_BYTES } == true) {
            return false
        }
        val edited = EditedMediaItem.Builder(MediaItem.fromUri(uri))
            .setFrameRate(preset.targetFrameRate)
            .setEffects(Effects(listOf(monoDownmix()), videoEffects(uri, preset)))
            .build()
        if (outputFile.exists()) outputFile.delete()
        // Transformer живёт на одном потоке с Looper (главный): создание,
        // старт, опрос прогресса и слушатель — там; тяжёлую работу он делает внутри.
        return withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { continuation ->
                val handler = Handler(Looper.getMainLooper())
                val progressHolder = ProgressHolder()
                lateinit var transformer: Transformer
                // Опрос прогресса — на том же looper'е, что и Transformer.
                val poller = object : Runnable {
                    private var lastPercent = -1

                    override fun run() {
                        if (!continuation.isActive) return
                        // Сбой чтения прогресса — пропускаем тик, но не гасим
                        // опрос навсегда (недоступен бывает только явный статус).
                        val state = runCatching { transformer.getProgress(progressHolder) }.getOrNull()
                        if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                            val percent = progressHolder.progress.coerceIn(0, 100)
                            if (percent != lastPercent) {
                                lastPercent = percent
                                runCatching { onProgress(percent) }
                            }
                        } else if (state == Transformer.PROGRESS_STATE_UNAVAILABLE) {
                            // Прогресс не будет доступен никогда — тикать бессмысленно.
                            return
                        }
                        handler.postDelayed(this, PROGRESS_POLL_MS)
                    }
                }
                transformer = Transformer.Builder(appContext)
                    .setVideoMimeType(MimeTypes.VIDEO_H264)
                    .setAudioMimeType(MimeTypes.AUDIO_AAC)
                    .setEncoderFactory(encoderFactory(preset))
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, result: ExportResult) {
                            handler.removeCallbacks(poller)
                            val done = outputFile.length() > 0
                            if (!done) outputFile.delete()
                            if (continuation.isActive) continuation.resume(done)
                        }

                        override fun onError(
                            composition: Composition,
                            result: ExportResult,
                            exception: ExportException,
                        ) {
                            handler.removeCallbacks(poller)
                            outputFile.delete()
                            if (continuation.isActive) continuation.resume(false)
                        }
                    })
                    .build()
                continuation.invokeOnCancellation {
                    // Отмена — через главный Looper: Transformer не переживает
                    // вызовы с чужого потока. Файл удаляется и до, и после
                    // cancel(): муксер может дописывать хвост до остановки.
                    handler.removeCallbacks(poller)
                    handler.post {
                        runCatching { transformer.cancel() }
                        outputFile.delete()
                    }
                    outputFile.delete()
                }
                val started = runCatching { transformer.start(edited, outputFile.absolutePath) }
                if (started.isFailure) {
                    outputFile.delete()
                    if (continuation.isActive) continuation.resume(false)
                } else {
                    handler.post(poller)
                }
            }
        }
    }

    private fun encoderFactory(preset: VideoCompressionPreset): DefaultEncoderFactory =
        DefaultEncoderFactory.Builder(appContext)
            .setRequestedVideoEncoderSettings(
                VideoEncoderSettings.Builder()
                    .setBitrate(preset.videoBitrate)
                    .setiFrameIntervalSeconds(VideoCompressionPreset.I_FRAME_INTERVAL_SECONDS)
                    .build(),
            )
            .setRequestedAudioEncoderSettings(
                AudioEncoderSettings.Builder()
                    .setBitrate(preset.audioBitrate)
                    .build(),
            )
            .build()

    /**
     * Даунскейл кадра; неизвестный размер исходника — масштабируем (мелкое
     * видео встречается реже, чем огромное с непрочитанными метаданными).
     * Длинная сторона округляется до чётной: нечётные размеры энкодеры
     * устройств принимают по-разному.
     */
    private fun videoEffects(uri: Uri, preset: VideoCompressionPreset): List<androidx.media3.common.Effect> {
        val (width, height) = probeSize(uri) ?: return listOf(presentation(preset))
        return if (preset.needsDownscale(width, height)) listOf(presentation(preset)) else emptyList()
    }

    private fun presentation(preset: VideoCompressionPreset): Presentation =
        Presentation.createForShortSide(preset.targetShortSide)
            .copyWithUnsetSideRoundedTo(2)

    /** Даунмикс любого числа каналов в моно: речь в видео — основной контент. */
    private fun monoDownmix(): ChannelMixingAudioProcessor {
        val processor = ChannelMixingAudioProcessor()
        for (channels in 1..8) {
            processor.putChannelMixingMatrix(
                ChannelMixingMatrix(channels, 1, FloatArray(channels) { 1f / channels }),
            )
        }
        return processor
    }

    private fun probeSize(uri: Uri): Pair<Int, Int>? = runCatching {
        MediaMetadataRetriever().use { retriever ->
            retriever.setDataSource(appContext, uri)
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
            if (width != null && height != null && width > 0 && height > 0) width to height else null
        }
    }.getOrNull()

    private fun sourceSize(uri: Uri): Long? = runCatching {
        appContext.contentResolver.openAssetFileDescriptor(uri, "r")?.use { descriptor ->
            descriptor.length.takeIf { it >= 0 }
        }
    }.getOrNull()
}
