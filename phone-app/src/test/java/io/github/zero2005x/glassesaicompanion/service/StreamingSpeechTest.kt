// SPDX-License-Identifier: Apache-2.0
package io.github.zero2005x.glassesaicompanion.service

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** Cutting a streamed answer into sentences, and handing them to the speech queue. */
class StreamingSpeechTest {

    /** Splits [text] when it arrives in chunks of [size] characters. */
    private fun split(text: String, size: Int = text.length): List<String> {
        val splitter = SentenceSplitter()
        val sentences = text.chunked(size).flatMap { splitter.append(it) } + splitter.finish()
        return sentences.map { it.trim() }.filter { it.isNotEmpty() }
    }

    // ==================== Sentence boundaries ====================

    @Test
    fun `full-width punctuation ends a sentence without waiting for more`() {
        assertThat(SentenceSplitter().append("你好！今天天氣很好。真的嗎？是")).containsExactly(
            "你好！", "今天天氣很好。", "真的嗎？"
        ).inOrder()
        assertThat(split("他說「好。」然後離開。")).containsExactly("他說「好。」", "然後離開。").inOrder()
    }

    @Test
    fun `ascii punctuation ends a sentence only before a space`() {
        val splitter = SentenceSplitter()
        assertThat(splitter.append("Pi is 3.")).isEmpty()
        assertThat(splitter.append("14 today.")).isEmpty()
        assertThat(splitter.append(" Next")).containsExactly("Pi is 3.14 today.")
        assertThat(split("Really?! Yes. (Sure.) Bye")).containsExactly("Really?!", "Yes.", "(Sure.)", "Bye").inOrder()
        assertThat(split("好!我知道了")).containsExactly("好!", "我知道了").inOrder()
    }

    @Test
    fun `abbreviations, initials and list numbers do not end a sentence`() {
        assertThat(split("Dr. Who met J. Smith, e.g. in Rome. Then left.")).containsExactly(
            "Dr. Who met J. Smith, e.g. in Rome.", "Then left."
        ).inOrder()
        assertThat(split("Steps:\n1. Mix\n2. Bake")).containsExactly("Steps:", "1. Mix", "2. Bake").inOrder()
        assertThat(split("It opened in 1999. It closed.")).containsExactly("It opened in 1999.", "It closed.").inOrder()
    }

    @Test
    fun `code blocks are never split`() {
        val splitter = SentenceSplitter()
        assertThat(splitter.append("Run this:\n```\nfirst. second.\n")).containsExactly("Run this:\n")
        assertThat(splitter.append("```\nDone. ")).containsExactly("```\nfirst. second.\n```\n", "Done.").inOrder()
    }

    @Test
    fun `where the chunks are cut makes no difference`() {
        val text = "Dr. Who said 3.14 is **fine.** 真的嗎？是的。\n1. Mix it.\n2. Bake it! End"
        val whole = split(text)
        for (size in 1..7) assertThat(split(text, size)).isEqualTo(whole)
    }

    // ==================== Speaking ====================

    private val opened = mutableListOf<SpeechQueue>()
    private var cancelled = 0
    private val speaker = StreamingSpeaker { SpeechQueue { cancelled++ }.also { opened += it } }

    private fun queued(): List<String> = generateSequence { opened.single().sentences.tryReceive().getOrNull() }.toList()

    @Test
    fun `sentences are cleaned and queued as they complete`() {
        speaker.onDelta("**Hello")
        assertThat(opened).isEmpty()
        speaker.onDelta(" there.** How are")
        assertThat(queued()).containsExactly("Hello there.")
        speaker.onDelta(" you?")
        speaker.finish("**Hello there.** How are you?")
        assertThat(queued()).containsExactly("How are you?")
        assertThat(opened.single().sentences.isClosedForReceive).isTrue()
        assertThat(cancelled).isEqualTo(0)
    }

    @Test
    fun `text that was never streamed is spoken at the end`() {
        speaker.finish("Only at the end. Really.")
        assertThat(queued()).containsExactly("Only at the end.", "Really.").inOrder()
    }

    @Test
    fun `a final answer that differs from the stream is not spoken twice`() {
        speaker.onDelta("One. Tw")
        speaker.finish("Something else.")
        assertThat(queued()).containsExactly("One.", "Tw").inOrder()
    }

    @Test
    fun `an answer with nothing to pronounce opens no queue`() {
        speaker.onDelta("```\ncode. here.\n```\n---\n")
        speaker.finish("```\ncode. here.\n```\n---\n")
        speaker.abort()
        assertThat(opened).isEmpty()
        assertThat(cancelled).isEqualTo(0)
    }

    @Test
    fun `aborting drops what is queued and ignores what follows`() {
        speaker.onDelta("One. Two. ")
        speaker.abort()
        speaker.onDelta("Three. ")
        assertThat(cancelled).isEqualTo(1)
        assertThat(queued()).isEmpty()
    }
}
