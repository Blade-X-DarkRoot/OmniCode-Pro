package com.omnicode.ai.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Small, dependency-free Markdown renderer for agent replies:
 * headings, bold/italic, inline code, bullet/numbered lists and
 * fenced code blocks with a copy button. Anything it does not
 * understand is shown as plain text, so it never crashes on
 * unexpected model output.
 */
@Composable
fun MarkdownText(text: String, modifier: Modifier = Modifier) {
    val lines = text.lines()
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()
            when {
                trimmed.startsWith("```") -> {
                    val lang = trimmed.removePrefix("```").trim()
                    val code = StringBuilder()
                    i++
                    while (i < lines.size && !lines[i].trim().startsWith("```")) {
                        code.append(lines[i]).append('\n')
                        i++
                    }
                    CodeBlock(code.toString().trimEnd('\n'), lang)
                }
                trimmed.startsWith("### ") ->
                    Text(inlineMarkdown(trimmed.removePrefix("### ")),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold)
                trimmed.startsWith("## ") ->
                    Text(inlineMarkdown(trimmed.removePrefix("## ")),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold)
                trimmed.startsWith("# ") ->
                    Text(inlineMarkdown(trimmed.removePrefix("# ")),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold)
                trimmed.startsWith("- ") || trimmed.startsWith("* ") ->
                    Row {
                        Text("•  ", style = MaterialTheme.typography.bodyMedium)
                        Text(inlineMarkdown(trimmed.substring(2)),
                            style = MaterialTheme.typography.bodyMedium)
                    }
                NUMBERED.containsMatchIn(trimmed) ->
                    Row {
                        val num = trimmed.substringBefore('.')
                        Text("$num.  ", style = MaterialTheme.typography.bodyMedium)
                        Text(inlineMarkdown(trimmed.substringAfter(". ").trim()),
                            style = MaterialTheme.typography.bodyMedium)
                    }
                trimmed.isEmpty() -> Spacer(Modifier.height(2.dp))
                else ->
                    Text(inlineMarkdown(line), style = MaterialTheme.typography.bodyMedium)
            }
            i++
        }
    }
}

private val NUMBERED = Regex("^\\d+\\.\\s+.*")

@Composable
private fun CodeBlock(code: String, lang: String) {
    val clipboard = LocalClipboardManager.current
    Surface(
        color = Color(0xFF010409),
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    lang.ifBlank { "code" },
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFF8B949E)
                )
                IconButton(
                    onClick = { clipboard.setText(AnnotatedString(code)) },
                    modifier = Modifier.size(28.dp)
                ) {
                    Icon(
                        Icons.Default.ContentCopy,
                        contentDescription = "Copy code",
                        tint = Color(0xFF8B949E),
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
            Text(
                code,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                color = Color(0xFFC9D1D9),
                modifier = Modifier
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            )
        }
    }
}

/** Handles **bold**, *italic* and `inline code` inside one line. */
private fun inlineMarkdown(text: String): AnnotatedString = buildAnnotatedString {
    var rest = text
    while (rest.isNotEmpty()) {
        val boldAt = rest.indexOf("**")
        val codeAt = rest.indexOf('`')
        val italicAt = findItalic(rest)
        val next = listOf(boldAt, codeAt, italicAt).filter { it >= 0 }.minOrNull()
        if (next == null) {
            append(rest)
            break
        }
        append(rest.substring(0, next))
        rest = rest.substring(next)
        when {
            rest.startsWith("**") -> {
                val end = rest.indexOf("**", 2)
                if (end < 0) { append(rest); break }
                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                    append(rest.substring(2, end))
                }
                rest = rest.substring(end + 2)
            }
            rest.startsWith("`") -> {
                val end = rest.indexOf('`', 1)
                if (end < 0) { append(rest); break }
                withStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        background = Color(0xFF21262D)
                    )
                ) { append(rest.substring(1, end)) }
                rest = rest.substring(end + 1)
            }
            else -> { // *italic*
                val end = rest.indexOf('*', 1)
                if (end < 0) { append(rest); break }
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                    append(rest.substring(1, end))
                }
                rest = rest.substring(end + 1)
            }
        }
    }
}

private fun findItalic(text: String): Int {
    var i = 0
    while (i < text.length) {
        if (text[i] == '*' && (i + 1 >= text.length || text[i + 1] != '*')) return i
        if (text[i] == '*' && i + 1 < text.length && text[i + 1] == '*') i++
        i++
    }
    return -1
}
