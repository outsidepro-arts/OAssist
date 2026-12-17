package ru.outsideproarts.oassist.core.provider

import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.outsideproarts.oassist.core.model.ChatMessage
import ru.outsideproarts.oassist.core.model.ChatRole
import ru.outsideproarts.oassist.core.model.FilePart

/**
 * Потоковое тело запроса: base64 файлов на диске пишется кусками, а собранное
 * тело обязано совпадать с inline-форматом провода байт в байт (по JSON).
 */
class StreamingBodyTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun stagedFile(content: ByteArray): File =
        File.createTempFile("oassist-stream", ".bin").apply {
            deleteOnExit()
            writeBytes(content)
        }

    private fun StreamingJsonBody.materialize(): String =
        ByteArrayOutputStream().also { writeBody(it) }.toString(Charsets.UTF_8.name())

    @Test
    fun streamedBodyMatchesInlineWireFormat() {
        // Байты с паддингом base64 (не кратно 3) — проверяем границы групп.
        val bytes = ByteArray(8 * 1024 + 1) { (it % 251).toByte() }
        val file = stagedFile(bytes)
        val streamed = FilePart("clip.mp4", "video/mp4", filePath = file.absolutePath, sizeBytes = file.length())

        val template = """{"parts":[{"data":"${streamed.wirePayload()}"}]}"""
        val body = StreamingJsonBody(template, listOf(streamed)).materialize()

        val expected = """{"parts":[{"data":"${java.util.Base64.getEncoder().encodeToString(bytes)}"}]}"""
        assertEquals(json.parseToJsonElement(expected), json.parseToJsonElement(body))
        // Токен в тело не попадает: данные встали на его место.
        assertFalse(body.contains("OASSIST_FILE"))
    }

    @Test
    fun templateAroundTokenIsPreserved() {
        val bytes = byteArrayOf(1, 2, 3, 4)
        val file = stagedFile(bytes)
        val streamed = FilePart("doc.pdf", "application/pdf", filePath = file.absolutePath, sizeBytes = file.length())

        val template = """{"model":"m","content":[{"type":"text","text":"до"},{"file_data":"data:application/pdf;base64,${streamed.wirePayload()}"},{"type":"text","text":"после"}]}"""
        val body = StreamingJsonBody(template, listOf(streamed)).materialize()

        val parsed = json.parseToJsonElement(body).toString()
        assertTrue(parsed.contains("до"))
        assertTrue(parsed.contains("после"))
        assertTrue(parsed.contains("data:application/pdf;base64,AQIDBA=="))
    }

    @Test
    fun contentLengthMatchesWrittenBytes() {
        val bytes = ByteArray(3 * 1024 + 2) { it.toByte() }
        val file = stagedFile(bytes)
        val streamed = FilePart("a.bin", "application/octet-stream", filePath = file.absolutePath, sizeBytes = file.length())
        val body = StreamingJsonBody("""{"x":"${streamed.wirePayload()}"}""", listOf(streamed))

        val out = ByteArrayOutputStream()
        body.writeBody(out)
        assertEquals(out.size().toLong(), body.contentLength)
    }

    @Test
    fun unknownTokenStaysLiteralText() {
        // Чужой текст с совпадающей формой токена не подменяется байтами файла:
        // токен известных файлов остаётся как есть, чужие байты не подставляются.
        val file = stagedFile(byteArrayOf(9))
        val streamed = FilePart("a.bin", "application/octet-stream", filePath = file.absolutePath, sizeBytes = file.length())
        val foreign = "@@OASSIST_FILE_${"ab".repeat(32)}@@"

        val body = StreamingJsonBody("""{"text":"вопрос $foreign"}""", listOf(streamed)).materialize()
        assertTrue(body.contains(foreign))
    }

    @Test
    fun severalFilesLandInTheirPlaces() {
        val first = stagedFile(byteArrayOf(1, 2, 3))
        val second = stagedFile(byteArrayOf(4, 5))
        val parts = listOf(
            FilePart("one.bin", "application/octet-stream", filePath = first.absolutePath, sizeBytes = 3),
            FilePart("two.bin", "application/octet-stream", filePath = second.absolutePath, sizeBytes = 2),
        )

        val template = """{"a":"${parts[0].wirePayload()}","b":"${parts[1].wirePayload()}"}"""
        val body = StreamingJsonBody(template, parts).materialize()

        val expected = """{"a":"AQID","b":"BAU="}"""
        assertEquals(json.parseToJsonElement(expected), json.parseToJsonElement(body))
    }

    @Test
    fun wirePayloadIsInlineBase64WithoutFile() {
        val inline = FilePart("note.mp3", "audio/mpeg", dataBase64 = "AAAA")
        assertEquals("AAAA", inline.wirePayload())
        assertNull(inline.filePath)
    }

    @Test
    fun streamedFilesAreCollectedFromMessages() {
        val file = FilePart("a.bin", "application/octet-stream", filePath = "/tmp/a", sizeBytes = 1)
        val messages = listOf(
            ChatMessage(ChatRole.USER, "вопрос", files = listOf(file, FilePart("b.bin", "application/octet-stream", dataBase64 = "AAAA"))),
            ChatMessage(ChatRole.ASSISTANT, "ответ"),
        )
        assertEquals(listOf(file), messages.streamedFiles())
    }

    @Test
    fun diagnosticsReplaceTokensWithFileSummary() {
        val file = stagedFile(byteArrayOf(1, 2, 3))
        val streamed = FilePart("big.mp4", "video/mp4", filePath = file.absolutePath, sizeBytes = file.length())
        val template = """{"data":"${streamed.wirePayload()}"}"""

        val safe = sanitizeStreamingBody(template, listOf(streamed))
        assertFalse(safe.contains("OASSIST_FILE"))
        assertTrue(safe.contains("big.mp4"))
        assertTrue(safe.contains("video/mp4"))
    }
}
