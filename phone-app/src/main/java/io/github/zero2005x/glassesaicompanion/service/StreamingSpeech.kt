// SPDX-License-Identifier: Apache-2.0
package io.github.zero2005x.glassesaicompanion.service

import com.example.rokidcommon.protocol.MarkdownCleaner
import kotlinx.coroutines.channels.Channel

/**
 * The sentences of one answer, spoken in order by [TextToSpeechService]. Once the queue is
 * cancelled, or replaced by newer speech, further sentences are ignored.
 */
class SpeechQueue internal constructor(private val onCancel: (SpeechQueue) -> Unit) {
    internal val sentences = Channel<String>(Channel.UNLIMITED)

    fun enqueue(sentence: String) {
        sentences.trySend(sentence)
    }

    /** No more sentences will follow; what is queued is still spoken. */
    fun finish() {
        sentences.close()
    }

    /** Stops speaking immediately and drops everything still queued. */
    fun cancel() {
        sentences.cancel()
        onCancel(this)
    }
}

/** Cuts streamed text into sentences as soon as each one is known to be complete. */
internal class SentenceSplitter {
    private val buffer = StringBuilder()

    /** Adds streamed text and returns the sentences it completed. */
    fun append(text: String): List<String> {
        buffer.append(text)
        val sentences = mutableListOf<String>()
        while (true) {
            val end = sentenceEnd() ?: break
            sentences += buffer.substring(0, end)
            buffer.delete(0, end)
        }
        return sentences
    }

    /** Returns whatever is left once the answer has ended. */
    fun finish(): String = buffer.toString().also { buffer.clear() }

    private fun sentenceEnd(): Int? {
        var i = 0
        while (i < buffer.length) {
            val c = buffer[i]
            when {
                buffer.startsWith(CODE_FENCE, i) -> {
                    // Code is never spoken, so it is not split either: wait for the closing fence.
                    val close = buffer.indexOf(CODE_FENCE, i + CODE_FENCE.length)
                    if (close < 0) return null
                    i = close + CODE_FENCE.length
                }
                c == '\n' -> return i + 1
                c in FULL_WIDTH_ENDS -> return endOfClosers(i + 1)
                c in ASCII_ENDS -> {
                    val end = endOfClosers(i + 1)
                    // "3." may still become "3.14": decide once the next character is known.
                    if (end == buffer.length) return null
                    if (endsAsciiSentence(i, buffer[end])) return end
                    i = end
                }
                else -> i++
            }
        }
        return null
    }

    private fun endOfClosers(from: Int): Int {
        var end = from
        while (end < buffer.length && buffer[end] in CLOSERS) end++
        return end
    }

    private fun endsAsciiSentence(at: Int, next: Char): Boolean {
        if (buffer[at] != '.') return next.isWhitespace() || isCjk(next)
        if (!next.isWhitespace()) return false
        val wordStart = (at - 1 downTo 0).firstOrNull { !buffer[it].isLetterOrDigit() }?.plus(1) ?: 0
        val word = buffer.substring(wordStart, at)
        val startsLine = buffer.substring(0, wordStart).substringAfterLast('\n').isBlank()
        val isListNumber = startsLine && word.isNotEmpty() && word.all { it.isDigit() }
        val isInitial = word.length == 1 && word[0].isLetter()
        return !isListNumber && !isInitial && word !in ABBREVIATIONS
    }

    private fun isCjk(c: Char) =
        c in '\u3040'..'\u30FF' || c in '\u3400'..'\u4DBF' || c in '\u4E00'..'\u9FFF' || c in '\uAC00'..'\uD7AF'

    private companion object {
        const val CODE_FENCE = "```"
        const val FULL_WIDTH_ENDS = "。！？"
        const val ASCII_ENDS = ".!?"
        // Repeated terminators, closing quotes and brackets, and closing emphasis stay with their sentence.
        const val CLOSERS = "。！？.!?」』”’\"')）】*_"
        val ABBREVIATIONS = setOf("Mr", "Mrs", "Ms", "Dr", "vs")
    }
}

/**
 * Speaks one streamed answer sentence by sentence.
 *
 * [openQueue] is called for the first sentence only, because opening a queue interrupts whatever
 * is being spoken. It returns null when this answer is no longer the one to speak.
 */
internal class StreamingSpeaker(private val openQueue: () -> SpeechQueue?) {
    private val splitter = SentenceSplitter()
    private val received = StringBuilder()
    private var queue: SpeechQueue? = null

    fun onDelta(delta: String) {
        received.append(delta)
        splitter.append(delta).forEach(::say)
    }

    /** The answer completed: speaks what the deltas did not cover, up to all of [answer]. */
    fun finish(answer: String) {
        if (answer.startsWith(received)) {
            splitter.append(answer.substring(received.length)).forEach(::say)
        }
        say(splitter.finish())
        queue?.finish()
    }

    /** The answer failed or was abandoned: silences it, including sentences already queued. */
    fun abort() {
        queue?.cancel()
    }

    private fun say(raw: String) {
        val sentence = MarkdownCleaner.cleanSentence(raw)
        if (sentence.none { it.isLetterOrDigit() }) return
        val target = queue ?: openQueue()?.also { queue = it } ?: return
        target.enqueue(sentence)
    }
}
