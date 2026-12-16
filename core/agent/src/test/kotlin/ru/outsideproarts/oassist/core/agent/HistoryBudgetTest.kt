package ru.outsideproarts.oassist.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import ru.outsideproarts.oassist.core.model.AudioPart
import ru.outsideproarts.oassist.core.model.ChatMessage
import ru.outsideproarts.oassist.core.model.ChatRole
import ru.outsideproarts.oassist.core.model.FilePart
import ru.outsideproarts.oassist.core.model.MessagePin

class HistoryBudgetTest {

    private fun voice(text: String) = ChatMessage(ChatRole.USER, text, audio = AudioPart("QUJDRA==", durationSec = 4))

    @Test
    fun keepsOnlyLastAudio() {
        val messages = listOf(
            voice("первый"),
            ChatMessage(ChatRole.ASSISTANT, "ок"),
            voice("второй"),
            ChatMessage(ChatRole.ASSISTANT, "готово"),
        )

        val trimmed = trimHistoryAudio(messages)

        assertNull(trimmed[0].audio)
        assertEquals("первый", trimmed[0].content)
        assertEquals("QUJDRA==", trimmed[2].audio?.wavBase64)
    }

    @Test
    fun strippedVoiceWithoutText_getsNote() {
        val trimmed = trimHistoryAudio(listOf(voice(""), ChatMessage(ChatRole.ASSISTANT, "ок"), voice("финал")))

        assertEquals(AUDIO_REMOVED_NOTE, trimmed[0].content)
        assertNull(trimmed[0].audio)
    }

    @Test
    fun singleVoice_keepsAudio() {
        val messages = listOf(voice("привет"))
        assertEquals(messages, trimHistoryAudio(messages))
    }

    @Test
    fun withoutAudio_untouched() {
        val messages = listOf(
            ChatMessage(ChatRole.USER, "а"),
            ChatMessage(ChatRole.ASSISTANT, "б"),
        )
        assertEquals(messages, trimHistoryAudio(messages))
    }

    @Test
    fun pinnedVoice_keepsAudioEvenWhenNotLast() {
        val pinnedVoice = voice("закреплённое").copy(pin = MessagePin("референс"))
        val trimmed = trimHistoryAudio(
            listOf(pinnedVoice, ChatMessage(ChatRole.ASSISTANT, "ок"), voice("финал")),
        )

        assertEquals("QUJDRA==", trimmed[0].audio?.wavBase64)
        assertEquals(MessagePin("референс"), trimmed[0].pin)
        assertEquals("QUJDRA==", trimmed[2].audio?.wavBase64)
    }

    private fun withFiles(text: String) = ChatMessage(
        ChatRole.USER,
        text,
        files = listOf(FilePart("doc.pdf", "application/pdf", "JVBERi0=")),
    )

    @Test
    fun keepsOnlyLastFiles_withNoteOnStripped() {
        val messages = listOf(
            withFiles("первый"),
            ChatMessage(ChatRole.ASSISTANT, "ок"),
            withFiles("второй"),
        )

        val trimmed = trimHistoryFiles(messages)

        assertEquals(emptyList<FilePart>(), trimmed[0].files)
        assertEquals("первый\n$FILE_REMOVED_NOTE", trimmed[0].content)
        assertEquals(1, trimmed[2].files.size)
    }

    @Test
    fun pinnedFiles_keepsFilesEvenWhenNotLast() {
        val pinned = withFiles("закреплённое").copy(pin = MessagePin("референс"))
        val trimmed = trimHistoryFiles(listOf(pinned, ChatMessage(ChatRole.ASSISTANT, "ок"), withFiles("финал")))

        assertEquals(1, trimmed[0].files.size)
        assertEquals(1, trimmed[2].files.size)
    }

    @Test
    fun withoutFiles_untouched() {
        val messages = listOf(ChatMessage(ChatRole.USER, "а"), ChatMessage(ChatRole.ASSISTANT, "б"))
        assertEquals(messages, trimHistoryFiles(messages))
    }
}
