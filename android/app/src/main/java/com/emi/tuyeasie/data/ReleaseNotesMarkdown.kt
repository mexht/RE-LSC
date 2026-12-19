package com.emi.tuyeasie.data

sealed interface MarkdownBlock {
    data class Heading(val level: Int, val text: String) : MarkdownBlock
    data class Bullet(val text: String) : MarkdownBlock
    data class Numbered(val marker: String, val text: String) : MarkdownBlock
    data class Paragraph(val text: String) : MarkdownBlock
    data class CodeBlock(val code: String) : MarkdownBlock
    data object Divider : MarkdownBlock
}

sealed interface InlineToken {
    data class Text(val value: String) : InlineToken
    data class Bold(val value: String) : InlineToken
    data class Italic(val value: String) : InlineToken
    data class Code(val value: String) : InlineToken
    data class Link(val label: String, val url: String) : InlineToken
}

object ReleaseNotesMarkdown {
    private val headingRegex = Regex("^(#{1,6})\\s+(.+?)(?:\\s+#+)?$")
    private val bulletRegex = Regex("^\\s*[-*+]\\s+(.+)$")
    private val numberedRegex = Regex("^\\s*(\\d+\\.)\\s+(.+)$")
    private val ruleRegex = Regex("""^\s*(?:---+|\*\*\*+|___+)\s*$""")
    private val fenceRegex = Regex("""^\s*```.*$""")

    private val inlineRegex = Regex(
        """`([^`]+)`|\[([^\]]+)]\((https?://[^)\s]+)\)|\*\*([^*]+)\*\*|(?<!\*)\*([^*]+)\*(?!\*)|(https?://[^\s<>)\]"']+)"""
    )

    fun parseBlocks(markdown: String): List<MarkdownBlock> {
        val blocks = mutableListOf<MarkdownBlock>()
        val paragraph = mutableListOf<String>()
        var inCodeFence = false
        val codeLines = mutableListOf<String>()

        fun flushParagraph() {
            if (paragraph.isNotEmpty()) {
                blocks += MarkdownBlock.Paragraph(paragraph.joinToString(" "))
                paragraph.clear()
            }
        }

        for (rawLine in markdown.lines()) {
            val line = rawLine.trimEnd()
            if (fenceRegex.matches(line)) {
                flushParagraph()
                if (inCodeFence) {
                    if (codeLines.isNotEmpty()) {
                        blocks += MarkdownBlock.CodeBlock(codeLines.joinToString("\n"))
                        codeLines.clear()
                    }
                    inCodeFence = false
                } else {
                    inCodeFence = true
                }
                continue
            }
            if (inCodeFence) {
                codeLines += line
                continue
            }
            if (line.isBlank()) {
                flushParagraph()
                continue
            }
            if (ruleRegex.matches(line)) {
                flushParagraph()
                blocks += MarkdownBlock.Divider
                continue
            }
            val heading = headingRegex.matchEntire(line.trimStart())
            if (heading != null) {
                flushParagraph()
                blocks += MarkdownBlock.Heading(heading.groupValues[1].length, heading.groupValues[2].trim())
                continue
            }
            val bullet = bulletRegex.matchEntire(line)
            if (bullet != null) {
                flushParagraph()
                blocks += MarkdownBlock.Bullet(bullet.groupValues[1].trim())
                continue
            }
            val numbered = numberedRegex.matchEntire(line)
            if (numbered != null) {
                flushParagraph()
                blocks += MarkdownBlock.Numbered(numbered.groupValues[1], numbered.groupValues[2].trim())
                continue
            }
            paragraph += line.trim()
        }
        if (codeLines.isNotEmpty()) {
            blocks += MarkdownBlock.CodeBlock(codeLines.joinToString("\n"))
        }
        flushParagraph()
        return blocks
    }

    fun parseInline(text: String): List<InlineToken> {
        val tokens = mutableListOf<InlineToken>()
        var cursor = 0
        for (match in inlineRegex.findAll(text)) {
            if (match.range.first > cursor) {
                tokens += InlineToken.Text(text.substring(cursor, match.range.first))
            }
            val g = match.groupValues
            when {
                g[1].isNotEmpty() -> tokens += InlineToken.Code(g[1])
                g[2].isNotEmpty() -> tokens += InlineToken.Link(g[2], g[3])
                g[4].isNotEmpty() -> tokens += InlineToken.Bold(g[4])
                g[5].isNotEmpty() -> tokens += InlineToken.Italic(g[5])
                g[6].isNotEmpty() -> {
                    val trimmed = g[6].trimEnd('.', ',', ';', ':', '!', '?')
                    val trailing = g[6].substring(trimmed.length)
                    tokens += InlineToken.Link(trimmed, trimmed)
                    if (trailing.isNotEmpty()) tokens += InlineToken.Text(trailing)
                }
            }
            cursor = match.range.last + 1
        }
        if (cursor < text.length) {
            tokens += InlineToken.Text(text.substring(cursor))
        }
        return tokens
    }
}
