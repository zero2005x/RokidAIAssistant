// SPDX-License-Identifier: Apache-2.0
package com.example.rokidcommon.protocol

/**
 * Removes markdown that neither the glasses display nor a speech engine can render.
 *
 * Phone and glasses share these rules so that the text the glasses build up from streamed
 * deltas matches the cleaned answer the phone sends at the end of the stream.
 */
object MarkdownCleaner {

    // Code is stripped first so emphasis rules cannot mangle its content, and the
    // underscore/asterisk rules require word boundaries so identifiers like
    // snake_case_names are left intact.
    private val codeBlockRegex = Regex("```[\\s\\S]*?```")
    private val inlineCodeRegex = Regex("`(.+?)`")
    private val boldAsteriskRegex = Regex("\\*\\*(.+?)\\*\\*")
    private val italicAsteriskRegex = Regex("(?<![\\w*])\\*(.+?)\\*(?![\\w*])")
    private val boldUnderscoreRegex = Regex("(?<![\\w])__(.+?)__(?![\\w])")
    private val italicUnderscoreRegex = Regex("(?<![\\w])_(.+?)_(?![\\w])")
    private val headerRegex = Regex("^#{1,6}\\s*", RegexOption.MULTILINE)
    private val linkRegex = Regex("\\[(.+?)\\]\\([^)]+\\)")
    private val bulletRegex = Regex("^[\\-*+]\\s+", RegexOption.MULTILINE)
    private val numberedListRegex = Regex("^\\d+\\.\\s+", RegexOption.MULTILINE)
    private val extraNewlinesRegex = Regex("\\n{3,}")

    // Markup whose closing half is missing from the text at hand.
    private val unpairedMarkerRegex = Regex("\\*\\*|__|`|(?<![\\w*])\\*(?=\\S)")
    private val openCodeBlockRegex = Regex("```[\\s\\S]*\\z")
    private val openLinkRegex = Regex("\\[([^\\]\\n]+)\\]\\([^)\\n]*\\z")
    private val danglingMarkerRegex =
        Regex("(?:\\A|(?<=\\n))[ \\t]*(?:#{1,6}|[-+]|\\d+\\.)[ \\t]*\\z|[*_`\\[]+\\z")

    /** Cleans a complete answer. */
    fun clean(text: String): String = text.trim()
        .replace(codeBlockRegex, "")
        .replace(inlineCodeRegex, "$1")
        .replace(boldAsteriskRegex, "$1")
        .replace(italicAsteriskRegex, "$1")
        .replace(boldUnderscoreRegex, "$1")
        .replace(italicUnderscoreRegex, "$1")
        .replace(headerRegex, "")
        .replace(linkRegex, "$1")
        .replace(bulletRegex, "• ")
        .replace(numberedListRegex, "")
        .replace(extraNewlinesRegex, "\n\n")
        .trim()

    /** Cleans one sentence cut out of an answer: emphasis may open here and close in another one. */
    fun cleanSentence(text: String): String = clean(text).replace(unpairedMarkerRegex, "").trim()

    /**
     * Cleans the beginning of an answer that is still arriving. Markup that is still open is
     * hidden, so a reader does not see it appear and then vanish when its closing half arrives.
     */
    fun cleanPartial(text: String): String = cleanSentence(
        text.replace(codeBlockRegex, "")
            .replace(openCodeBlockRegex, "")
            .replace(openLinkRegex, "$1")
            .replace(danglingMarkerRegex, "")
    )
}
