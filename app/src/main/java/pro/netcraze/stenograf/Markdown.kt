package pro.netcraze.stenograf

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.em
import org.commonmark.node.Block
import org.commonmark.node.BlockQuote
import org.commonmark.node.Code
import org.commonmark.node.Document
import org.commonmark.node.Emphasis
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.LinkReferenceDefinition
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text
import org.commonmark.node.ThematicBreak
import org.commonmark.parser.Parser

private val markdownParser by lazy { Parser.builder().build() }

@Composable
internal fun markdownText(source: String): AnnotatedString = remember(source) { renderMarkdown(source) }

/** Безопасный рендер Markdown в spans: заголовки, списки, жирный/курсив, код. Без картинок и HTML-исполнения. */
internal fun renderMarkdown(source: String): AnnotatedString = buildAnnotatedString {
    fun children(parent: Node, depth: Int) {
        var current = parent.firstChild
        var ordinal = (parent as? OrderedList)?.markerStartNumber ?: 1
        while (current != null) {
            val node = current
            current = node.next
            val style = when (node) {
                is Heading -> SpanStyle(
                    fontFamily = FontFamily.Serif,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = (1.42f - (node.level - 1).coerceAtLeast(0) * 0.10f).em,
                )
                is StrongEmphasis -> SpanStyle(fontWeight = FontWeight.Bold)
                is Emphasis -> SpanStyle(fontStyle = FontStyle.Italic)
                is Code, is FencedCodeBlock, is IndentedCodeBlock -> SpanStyle(fontFamily = FontFamily.Monospace)
                is Link -> SpanStyle(textDecoration = TextDecoration.Underline)
                else -> null
            }
            if (style != null) pushStyle(style)
            when (node) {
                is Text -> append(node.literal)
                is Code -> append(node.literal)
                is SoftLineBreak, is HardLineBreak -> append("\n")
                is ThematicBreak -> append("────────")
                is FencedCodeBlock -> append(node.literal.trimEnd('\n'))
                is IndentedCodeBlock -> append(node.literal.trimEnd('\n'))
                is HtmlBlock -> append(node.literal.trimEnd('\n'))
                is HtmlInline -> append(node.literal)
                is LinkReferenceDefinition -> Unit
                else -> {
                    if (node is BlockQuote) append("│ ")
                    if (node is ListItem) {
                        append("  ".repeat(depth))
                        append(if (parent is OrderedList) "${ordinal++}. " else "• ")
                    }
                    children(node, if (node is ListItem) depth + 1 else depth)
                }
            }
            if (style != null) pop()
            if (node is Block && current != null && node !is LinkReferenceDefinition) {
                append(if (parent is Document) "\n\n" else "\n")
            }
        }
    }
    children(markdownParser.parse(source), 0)
}
