// SPDX-License-Identifier: Apache-2.0
package com.example.rokidcommon.protocol

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class MarkdownCleanerTest {

    private val answer = """
        # Title

        Some **bold**, *italic*, __strong__ and _soft_ text with `code`.
        - first
        - second
        1. step
        See [the docs](https://example.com/a) and keep snake_case_names.
        ```kotlin
        val hidden = 1
        ```
        Done.
    """.trimIndent()

    @Test
    fun `a complete answer loses its markup and keeps its words`() {
        assertThat(MarkdownCleaner.clean(answer)).isEqualTo(
            "Title\n\nSome bold, italic, strong and soft text with code.\n• first\n• second\nstep\n" +
                "See the docs and keep snake_case_names.\n\nDone."
        )
    }

    @Test
    fun `a sentence loses emphasis that opens or closes in another sentence`() {
        assertThat(MarkdownCleaner.cleanSentence("**First sentence.")).isEqualTo("First sentence.")
        assertThat(MarkdownCleaner.cleanSentence(" Second one.** ")).isEqualTo("Second one.")
        assertThat(MarkdownCleaner.cleanSentence("*Opened here.")).isEqualTo("Opened here.")
        assertThat(MarkdownCleaner.cleanSentence("2 * 3 = 6")).isEqualTo("2 * 3 = 6")
        assertThat(MarkdownCleaner.cleanSentence("1. Mix the flour.\n")).isEqualTo("Mix the flour.")
    }

    @Test
    fun `open markup at the end of a partial answer is hidden`() {
        val partials = mapOf(
            "Some **bo" to "Some bo",
            "Some **bold*" to "Some bold",
            "Text\n#" to "Text",
            "Text\n- " to "Text",
            "Text\n-" to "Text",
            "Text\n2." to "Text",
            "See [the docs](https://exa" to "See the docs",
            "Before\n```kotlin\nval x" to "Before",
            "**" to ""
        )
        for ((raw, shown) in partials) {
            assertThat(MarkdownCleaner.cleanPartial(raw)).isEqualTo(shown)
        }
    }

    @Test
    fun `a growing answer never shows emphasis markers and ends as the complete answer`() {
        for (end in 1..answer.length) {
            assertThat(MarkdownCleaner.cleanPartial(answer.substring(0, end))).doesNotContain("*")
        }
        assertThat(MarkdownCleaner.cleanPartial(answer)).isEqualTo(MarkdownCleaner.clean(answer))
    }
}
