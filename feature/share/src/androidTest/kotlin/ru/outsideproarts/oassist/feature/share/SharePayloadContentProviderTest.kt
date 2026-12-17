package ru.outsideproarts.oassist.feature.share

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Intent
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.text.SpannedString
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import ru.outsideproarts.oassist.core.model.ModelUserInput
import ru.outsideproarts.oassist.core.provider.ImageCodec
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class SharePayloadContentProviderTest {
    @Test fun readsPlainAndStyledText() {
        for (text in listOf<CharSequence>("shared text", SpannedString("shared text"))) {
            val intent = Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, text)
            assertEquals("shared text", SharePayload.from(intent) { null }.text)
        }
    }

    @Test fun classifiesEachStreamAndOnlyImageOverflowIsUnsupported() {
        val image = Uri.parse("content://share-test/image")
        val pdf = Uri.parse("content://share-test/pdf")
        val unknown = Uri.parse("content://share-test/unknown")
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(image, pdf, unknown))
        val payload = SharePayload.from(intent) { uri ->
            when (uri) { image -> "image/png"; pdf -> "application/pdf"; else -> null }
        }
        assertEquals(listOf(image), payload.imageUris)
        assertEquals(listOf(pdf, unknown), payload.otherUris)
        // Файлы любых типов принимаются: не-изображения отправку не блокируют.
        assertFalse(payload.unsupported)
        val overflow = Intent(Intent.ACTION_SEND_MULTIPLE).setType("image/png")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(List(5) { image }))
        assertTrue(SharePayload.from(overflow) { "image/png" }.unsupported)
        val spoofedPdf = Intent(Intent.ACTION_SEND).setType("image/png")
            .putExtra(Intent.EXTRA_STREAM, pdf)
        assertFalse(SharePayload.from(spoofedPdf) { "application/pdf" }.unsupported)
        assertEquals(listOf(pdf), SharePayload.from(spoofedPdf) { null }.imageUris)
    }

    @Test fun sendWaitsForActualProviderReadAndDecodeAcrossSameVmLoadRetry() = runBlocking {
        val png = ByteArrayOutputStream().use { output ->
            val bitmap = Bitmap.createBitmap(2, 3, Bitmap.Config.ARGB_8888)
            try { bitmap.compress(Bitmap.CompressFormat.PNG, 100, output) } finally { bitmap.recycle() }
            output.toByteArray()
        }
        val provider = DelayedProvider()
        val resolver = ContentResolver.wrap(provider)
        val uri = Uri.parse("content://share-test/image")
        val finished = CompletableDeferred<Unit>()
        val owner = ViewModelStore()
        val vm = withContext(Dispatchers.Main) {
            ShareSessionViewModel(null).also { owner.put("share", it) }
        }
        try {
            withContext(Dispatchers.Main) {
                vm.newChat()
                vm.loadPayload {
                    ShareAttachments(images = loadShareImages(resolver, listOf(uri))).also { finished.complete(Unit) }
                }
            }
            withTimeout(10_000) { provider.opened.await() }
            withContext(Dispatchers.Main) {
                assertFalse(vm.payloadReady)
                assertFalse(vm.canSend)
                vm.ask(ShareAskRequest("question", "question", ModelUserInput("question"), "image"))
                assertFalse(vm.isStreaming)
                // Repeated loader registration on the same VM, without recreating an Activity.
                vm.loadPayload { error("Payload must not load twice") }
            }
            ParcelFileDescriptor.AutoCloseOutputStream(provider.pipe[1]).use { it.write(png) }
            withTimeout(10_000) { finished.await() }
            withContext(Dispatchers.Main) {
                assertTrue(vm.payloadReady)
                assertTrue(vm.canSend)
                assertEquals(listOf(ImageCodec.fromBytes(png)), vm.images)
                assertEquals(1, provider.opens)
            }
        } finally {
            provider.pipe.forEach { runCatching { it.close() } }
            withContext(Dispatchers.Main) { owner.clear() }
        }
    }

    @Test fun unreadableImageDoesNotEnableSending() = runBlocking {
        val provider = DelayedProvider()
        val owner = ViewModelStore()
        val vm = withContext(Dispatchers.Main) {
            ShareSessionViewModel(null).also { owner.put("share", it) }
        }
        try {
            withContext(Dispatchers.Main) {
                vm.loadPayload {
                    ShareAttachments(
                        images = loadShareImages(ContentResolver.wrap(provider), listOf(Uri.parse("content://share-test/image")), requireAll = true),
                    )
                }
            }
            withTimeout(10_000) { provider.opened.await() }
            ParcelFileDescriptor.AutoCloseOutputStream(provider.pipe[1]).use { it.write("not an image".toByteArray()) }
            withTimeout(10_000) {
                while (!withContext(Dispatchers.Main) { vm.payloadLoadFailed }) kotlinx.coroutines.yield()
            }
            withContext(Dispatchers.Main) {
                assertFalse(vm.payloadReady)
                assertFalse(vm.canSend)
            }
        } finally {
            provider.pipe.forEach { runCatching { it.close() } }
            withContext(Dispatchers.Main) { owner.clear() }
        }
    }

    @Test fun clearingOwnerReleasesBlockedReadBeforeProducerClosesPipe() = runBlocking {
        val provider = DelayedProvider()
        val resolver = ContentResolver.wrap(provider)
        val owner = ViewModelStore()
        val readFinished = CompletableDeferred<Unit>()
        val vm = withContext(Dispatchers.Main) {
            ShareSessionViewModel(null).also { owner.put("share", it) }
        }
        try {
            withContext(Dispatchers.Main) {
                vm.loadPayload {
                    try {
                        ShareAttachments(
                            images = loadShareImages(resolver, listOf(Uri.parse("content://share-test/image"))),
                        )
                    } finally {
                        readFinished.complete(Unit)
                    }
                }
            }
            assertTrue(
                "ContentProvider stream did not enter read",
                withTimeoutOrNull(10_000) { provider.readStarted.await(); true } ?: false,
            )
            withContext(Dispatchers.Main) { owner.clear() }
            // The producer remains open and sends neither bytes nor EOF throughout these assertions.
            assertTrue(
                "Owner was cleared but the read did not finish before producer close",
                withTimeoutOrNull(10_000) { readFinished.await(); true } ?: false,
            )
            assertTrue(provider.pipe[1].fileDescriptor.valid())
            assertFalse(provider.pipe[0].fileDescriptor.valid())
            assertFalse(vm.payloadReady)
        } finally {
            provider.pipe.forEach { runCatching { it.close() } }
            withContext(Dispatchers.Main) { owner.clear() }
        }
    }

    /**
     * Сбой чтения одного файла посреди потока не роняет всю отправку: файл
     * остаётся метаданными, остальные читаются как обычно. Заметка модели
     * о пропущенном файле собирается из таких метаданных в buildShareAsk.
     */
    @Test fun unreadableFileFallsBackToMetadataAndKeepsOtherFiles() = runBlocking {
        val provider = FailingStreamProvider()
        try {
            val resolver = ContentResolver.wrap(provider)
            val stagingDir = java.nio.file.Files.createTempDirectory("share-staging").toFile()
            val files = loadShareFiles(
                resolver,
                listOf(Uri.parse("content://share-test/broken"), Uri.parse("content://share-test/ok")),
                stagingDir,
            )
            assertEquals(2, files.size)
            assertNull(files[0].text)
            assertNull(files[0].part)
            assertEquals(SharedFileUnavailable.UNREADABLE, files[0].unavailable)
            assertEquals("application/pdf", files[0].mimeType)
            assertEquals("application/pdf", files[1].mimeType)
            // Байты уходят файлом на диске (staging-копия), не base64-строкой.
            assertEquals("%PDF", files[1].part?.filePath?.let { File(it).readBytes() }?.toString(Charsets.UTF_8))
            assertEquals(4, files[1].part?.byteSize)
            assertNull(files[1].unavailable)
        } finally {
            provider.close()
        }
    }

    /**
     * Отмена загрузки посреди staging-копии удаляет недописанный файл:
     * кэш приложения не растёт отменёнными вложениями.
     */
    @Test fun cancelWhileStagingFileDeletesPartialCopy() = runBlocking {
        val provider = DelayedProvider()
        val resolver = ContentResolver.wrap(provider)
        val stagingDir = java.nio.file.Files.createTempDirectory("share-staging").toFile()
        val owner = ViewModelStore()
        val readFinished = CompletableDeferred<Unit>()
        val vm = withContext(Dispatchers.Main) {
            ShareSessionViewModel(null).also { owner.put("share", it) }
        }
        try {
            withContext(Dispatchers.Main) {
                vm.loadPayload {
                    try {
                        ShareAttachments(
                            files = loadShareFiles(resolver, listOf(Uri.parse("content://share-test/image")), stagingDir),
                        )
                    } finally {
                        readFinished.complete(Unit)
                    }
                }
            }
            assertTrue(
                "ContentProvider stream did not enter read",
                withTimeoutOrNull(10_000) { provider.readStarted.await(); true } ?: false,
            )
            withContext(Dispatchers.Main) { owner.clear() }
            withTimeout(10_000) { readFinished.await() }
            assertEquals(emptyList<String>(), stagingDir.listFiles().orEmpty().map { it.name })
        } finally {
            provider.pipe.forEach { runCatching { it.close() } }
            withContext(Dispatchers.Main) { owner.clear() }
        }
    }

    /** Один URI отдаёт поток, падающий посреди чтения, второй — целый файл. */
    private class FailingStreamProvider : ContentProvider() {
        private val good = File.createTempFile("share-ok", ".pdf").apply { writeBytes("%PDF".toByteArray()) }
        private val broken = File.createTempFile("share-broken", ".bin").apply { writeBytes("BROKEN-STREAM".toByteArray()) }

        fun close() {
            good.delete()
            broken.delete()
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = when (uri.lastPathSegment) {
            "broken" -> ParcelFileDescriptor.open(broken, ParcelFileDescriptor.MODE_READ_ONLY)
            else -> ParcelFileDescriptor.open(good, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor =
            object : AssetFileDescriptor(openFile(uri, mode), 0, UNKNOWN_LENGTH) {
                override fun createInputStream(): FileInputStream =
                    object : AutoCloseInputStream(this) {
                        private var reads = 0

                        // Первая порция байтов доходит до читателя, следующая
                        // ошибка трактуется как сбой потока, а не EOF (только
                        // для «сломанного» URI — целый файл читается как обычно).
                        private val failsMidStream = uri.lastPathSegment == "broken"

                        override fun read(buffer: ByteArray): Int {
                            if (failsMidStream && reads++ > 0) throw IOException("broken stream")
                            return super.read(buffer)
                        }

                        override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
                            if (failsMidStream && reads++ > 0) throw IOException("broken stream")
                            return super.read(buffer, offset, count)
                        }
                    }
            }

        override fun onCreate() = true
        override fun getType(uri: Uri) = "application/pdf"
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    }

    private class DelayedProvider : ContentProvider() {
        val opened = CompletableDeferred<Unit>()
        val readStarted = CompletableDeferred<Unit>()
        val pipe = ParcelFileDescriptor.createPipe()
        var opens = 0
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            opens++
            opened.complete(Unit)
            return pipe[0]
        }
        override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor =
            object : AssetFileDescriptor(openFile(uri, mode), 0, UNKNOWN_LENGTH) {
                override fun createInputStream(): FileInputStream =
                    object : AutoCloseInputStream(this) {
                        override fun read(buffer: ByteArray): Int {
                            readStarted.complete(Unit)
                            return super.read(buffer)
                        }
                        override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
                            readStarted.complete(Unit)
                            return super.read(buffer, offset, count)
                        }
                    }
            }
        override fun onCreate() = true
        override fun getType(uri: Uri) = "image/png"
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    }
}
