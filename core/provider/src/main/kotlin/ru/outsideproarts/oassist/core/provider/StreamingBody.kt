package ru.outsideproarts.oassist.core.provider

import io.ktor.http.ContentType
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.outsideproarts.oassist.core.model.ChatMessage
import ru.outsideproarts.oassist.core.model.FilePart

/**
 * Потоковая доставка тяжёлых вложений в теле запроса.
 *
 * Файл-вложение ([FilePart.filePath]) не собирается в base64-строку: в JSON
 * маппер кладёт токен ([FilePart.wirePayload]), а тело запроса пишется
 * [StreamingJsonBody] — байты кодируются base64 кусками прямо в канал
 * отправки. Память O(буфера), а не O(файла): 75 МБ файла иначе дают сотни МБ
 * пикового потребления (сырые байты + base64-строка + тело запроса).
 *
 * Токен — хэш пути и размера, а не сам путь: текст, пришедший от пользователя
 * или из общей памяти, не может подставить байты произвольного файла
 * приложения. Совпадение токена в чужом тексте технически возможно только
 * при точном знании хэша пути вложения — такой кусок остался бы текстом.
 */

/** Разделители/шаблон токена файла в собранном JSON. */
private const val TOKEN_PREFIX = "@@OASSIST_FILE_"
private const val TOKEN_SUFFIX = "@@"
private val TOKEN_REGEX = Regex("$TOKEN_PREFIX[0-9a-f]{64}$TOKEN_SUFFIX")

/** Кратный 3 байтам: base64 кодируется полными группами без внутренних паддингов. */
private const val ENCODE_BUFFER_BYTES = 3 * 8 * 1024

/** Токен файла в JSON-теле: место, куда [StreamingJsonBody] впишет base64 байтов. */
internal fun streamToken(part: FilePart): String {
    val key = "${part.filePath.orEmpty()}:${part.byteSize}"
    val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
    return TOKEN_PREFIX + digest.joinToString("") { "%02x".format(it) } + TOKEN_SUFFIX
}

/**
 * Проводное значение поля данных файла: base64 для лёгких вложений и токен
 * для файлов на диске (см. [StreamingJsonBody]).
 */
internal fun FilePart.wirePayload(): String =
    if (filePath == null) dataBase64 else streamToken(this)

/** Файлы сообщений, чей base64 уйдёт потоково (байты на диске). */
internal fun List<ChatMessage>.streamedFiles(): List<FilePart> =
    flatMap { it.files }.filter { it.filePath != null }

/**
 * Тело запроса с потоковой записью base64 файлов: [template] — полный JSON с
 * токенами вместо данных вложений. Токен вне [streamed] (чужой текст с
 * совпадающим хэшем) остаётся как есть.
 */
internal class StreamingJsonBody(
    private val template: String,
    private val streamed: List<FilePart>,
) : OutgoingContent.WriteChannelContent() {

    override val contentType: ContentType = ContentType.Application.Json

    /**
     * Точный размер тела — Content-Length вместо chunked-передачи, которую
     * часть шлюзов принимает хуже. Null, если размер файла неизвестен.
     */
    override val contentLength: Long? = computeContentLength()

    override suspend fun writeTo(channel: ByteWriteChannel) {
        withContext(Dispatchers.IO) {
            writeSegments { bytes -> channel.writeFully(bytes) }
        }
    }

    /** Сборка тела в поток (тесты и диагностика). */
    internal fun writeBody(out: OutputStream) {
        writeSegments { out.write(it) }
    }

    private inline fun writeSegments(write: (ByteArray) -> Unit) {
        var pos = 0
        for (match in TOKEN_REGEX.findAll(template)) {
            write(template.substring(pos, match.range.first).toByteArray(Charsets.UTF_8))
            val part = streamed.firstOrNull { streamToken(it) == match.value }
            if (part == null) {
                // Не наш токен — часть текста, уходит как есть.
                write(match.value.toByteArray(Charsets.UTF_8))
            } else {
                writeBase64(part, write)
            }
            pos = match.range.last + 1
        }
        write(template.substring(pos).toByteArray(Charsets.UTF_8))
    }

    /** Base64 файла кусками: буфер кратен 3 байтам, паддинг только в конце. */
    private inline fun writeBase64(part: FilePart, write: (ByteArray) -> Unit) {
        val file = File(part.filePath ?: error("streamed file without path"))
        val encoder = Base64.getEncoder()
        file.inputStream().use { input ->
            val buffer = ByteArray(ENCODE_BUFFER_BYTES)
            while (true) {
                val read = input.readFilled(buffer)
                if (read <= 0) break
                write(encoder.encode(buffer.copyOf(read)))
                if (read < buffer.size) break
            }
        }
    }

    private fun computeContentLength(): Long? {
        var total = template.toByteArray(Charsets.UTF_8).size.toLong()
        // По уникальным токенам: одно вложение в разных сообщениях (закреплённом
        // и текущем) несёт один токен и один раз прибавляет свой base64.
        for ((token, part) in streamed.associateBy { streamToken(it) }) {
            val occurrences = template.split(token).size - 1
            if (occurrences == 0) continue
            val bytes = part.byteSize
            if (bytes <= 0) return null
            val base64Bytes = (bytes + 2) / 3 * 4
            total += occurrences * (base64Bytes - token.length)
        }
        return total
    }
}

/** Чтение до заполнения буфера или EOF: частичные read не рвут base64-группы. */
private fun java.io.InputStream.readFilled(buffer: ByteArray): Int {
    var offset = 0
    while (offset < buffer.size) {
        val read = read(buffer, offset, buffer.size - offset)
        if (read < 0) break
        offset += read
    }
    return offset
}

/**
 * Тело запроса для диагностики: токены файлов заменяются описанием, а не
 * десятками МБ base64. Неизвестные токены (чужой текст) остаются как есть.
 */
internal fun sanitizeStreamingBody(template: String, streamed: List<FilePart>): String {
    var out = template
    for (part in streamed) {
        val token = streamToken(part)
        if (!out.contains(token)) continue
        out = out.replace(token, "<file ${part.name} (${part.mimeType}) ${part.byteSize} bytes>")
    }
    return out
}
