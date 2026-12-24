package com.agent.lite

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.ClickableText
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

sealed interface MdBlock {
    data class Heading(val level: Int, val text: String) : MdBlock
    data class CodeFence(val language: String, val code: String, val closed: Boolean) : MdBlock
    data class Quote(val text: String) : MdBlock
    data class BulletList(val items: List<String>) : MdBlock
    data class OrderedList(val items: List<Pair<String, String>>) : MdBlock
    data class Table(val headers: List<String>, val rows: List<List<String>>) : MdBlock
    data object Divider : MdBlock
    data class Paragraph(val text: String) : MdBlock
}

/**
 * Streaming-safe, zero-dependency Markdown block parser.
 * Linear O(N) line scanner that gracefully handles unclosed ``` fences during live SSE output.
 */
object MarkdownParser {

    private val headingRegex = Regex("^(#{1,4})\\s+(.+)$")
    private val bulletRegex = Regex("^\\s*[-*+]\\s+(.+)$")
    private val orderedRegex = Regex("^\\s*(\\d+\\.)\\s+(.+)$")
    private val dividerRegex = Regex("^\\s*([-*_]){3,}\\s*$")
    private val tableSepRegex = Regex("^\\s*\\|?(?:\\s*:?-{2,}:?\\s*\\|)+\\s*:?-{2,}:?\\s*\\|?\\s*$")

    fun parseBlocks(raw: String): List<MdBlock> {
        if (raw.isEmpty()) return emptyList()
        val lines = raw.replace("\r\n", "\n").split('\n')
        val blocks = ArrayList<MdBlock>()
        var i = 0

        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()

            // 1. Blank line separator
            if (trimmed.isEmpty()) {
                i++
                continue
            }

            // 2. Code fence (supports ``` or ~~~, tolerates unclosed streaming fence)
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                val fenceMarker = trimmed.take(3)
                val lang = trimmed.drop(3).trim().substringBefore(' ')
                val codeBuf = StringBuilder()
                i++
                var closed = false
                while (i < lines.size) {
                    if (lines[i].trim().startsWith(fenceMarker)) {
                        closed = true
                        i++
                        break
                    }
                    if (codeBuf.isNotEmpty()) codeBuf.append('\n')
                    codeBuf.append(lines[i])
                    i++
                }
                blocks.add(MdBlock.CodeFence(language = lang, code = codeBuf.toString(), closed = closed))
                continue
            }

            // 3. Horizontal rule
            if (dividerRegex.matches(trimmed) && !bulletRegex.matches(line)) {
                blocks.add(MdBlock.Divider)
                i++
                continue
            }

            // 4. Heading (# .. ####)
            val headingMatch = headingRegex.matchEntire(trimmed)
            if (headingMatch != null) {
                val level = headingMatch.groupValues[1].length
                val title = headingMatch.groupValues[2].trim()
                blocks.add(MdBlock.Heading(level, title))
                i++
                continue
            }

            // 5. GFM Table (Header line containing '|' followed by alignment separator line)
            if (trimmed.contains('|') && i + 1 < lines.size && tableSepRegex.matches(lines[i + 1])) {
                val headers = splitTableCells(trimmed)
                if (headers.isNotEmpty()) {
                    i += 2
                    val rows = ArrayList<List<String>>()
                    while (i < lines.size && lines[i].trim().contains('|') && lines[i].trim().isNotEmpty()) {
                        val cells = splitTableCells(lines[i].trim())
                        rows.add(cells)
                        i++
                    }
                    blocks.add(MdBlock.Table(headers = headers, rows = rows))
                    continue
                }
            }

            // 6. Blockquote (> ...)
            if (trimmed.startsWith(">")) {
                val quoteBuf = StringBuilder()
                while (i < lines.size && lines[i].trim().startsWith(">")) {
                    val content = lines[i].trim().removePrefix(">").trimStart()
                    if (quoteBuf.isNotEmpty()) quoteBuf.append('\n')
                    quoteBuf.append(content)
                    i++
                }
                blocks.add(MdBlock.Quote(quoteBuf.toString()))
                continue
            }

            // 7. Bullet list
            if (bulletRegex.matches(line)) {
                val items = ArrayList<String>()
                while (i < lines.size) {
                    val m = bulletRegex.matchEntire(lines[i]) ?: break
                    items.add(m.groupValues[1].trim())
                    i++
                }
                blocks.add(MdBlock.BulletList(items))
                continue
            }

            // 8. Ordered list
            if (orderedRegex.matches(line)) {
                val items = ArrayList<Pair<String, String>>()
                while (i < lines.size) {
                    val m = orderedRegex.matchEntire(lines[i]) ?: break
                    items.add(m.groupValues[1] to m.groupValues[2].trim())
                    i++
                }
                blocks.add(MdBlock.OrderedList(items))
                continue
            }

            // 9. Regular Paragraph (merge consecutive plain lines until next structural block)
            val paraBuf = StringBuilder()
            while (i < lines.size) {
                val cur = lines[i]
                val curTrim = cur.trim()
                if (curTrim.isEmpty() ||
                    curTrim.startsWith("```") ||
                    curTrim.startsWith("~~~") ||
                    curTrim.startsWith(">") ||
                    headingRegex.matches(curTrim) ||
                    bulletRegex.matches(cur) ||
                    orderedRegex.matches(cur) ||
                    (dividerRegex.matches(curTrim)) ||
                    (curTrim.contains('|') && i + 1 < lines.size && tableSepRegex.matches(lines[i + 1]))
                ) {
                    break
                }
                if (paraBuf.isNotEmpty()) paraBuf.append('\n')
                paraBuf.append(cur)
                i++
            }
            if (paraBuf.isNotEmpty()) {
                blocks.add(MdBlock.Paragraph(paraBuf.toString()))
            } else {
                i++
            }
        }

        return blocks
    }

    private fun splitTableCells(line: String): List<String> {
        val stripped = line.trim().removePrefix("|").removeSuffix("|")
        return stripped.split('|').map { it.trim() }
    }

    /**
     * Non-backtracking inline span parser supporting:
     * `inline code`, **bold**, *italic*, ~~strikethrough~~, and [label](url).
     */
    fun parseInline(
        text: String,
        codeBg: Color,
        codeFg: Color,
        linkColor: Color
    ): AnnotatedString = buildAnnotatedString {
        var idx = 0
        val n = text.length

        while (idx < n) {
            val ch = text[idx]

            // 1. Inline code `...`
            if (ch == '`') {
                val close = text.indexOf('`', idx + 1)
                if (close > idx + 1) {
                    val start = length
                    append(text.substring(idx + 1, close))
                    addStyle(
                        SpanStyle(
                            fontFamily = FontFamily.Monospace,
                            background = codeBg,
                            color = codeFg,
                            fontSize = 13.5.sp
                        ),
                        start,
                        length
                    )
                    idx = close + 1
                    continue
                }
            }

            // 2. Bold **...**
            if (ch == '*' && idx + 1 < n && text[idx + 1] == '*') {
                val close = text.indexOf("**", idx + 2)
                if (close > idx + 2) {
                    val start = length
                    append(parseInline(text.substring(idx + 2, close), codeBg, codeFg, linkColor))
                    addStyle(SpanStyle(fontWeight = FontWeight.Bold), start, length)
                    idx = close + 2
                    continue
                }
            }

            // 3. Strikethrough ~~...~~
            if (ch == '~' && idx + 1 < n && text[idx + 1] == '~') {
                val close = text.indexOf("~~", idx + 2)
                if (close > idx + 2) {
                    val start = length
                    append(text.substring(idx + 2, close))
                    addStyle(SpanStyle(textDecoration = TextDecoration.LineThrough), start, length)
                    idx = close + 2
                    continue
                }
            }

            // 4. Italic *...* (single asterisk, non-space start)
            if (ch == '*' && idx + 1 < n && text[idx + 1] != ' ' && text[idx + 1] != '*') {
                val close = text.indexOf('*', idx + 1)
                if (close > idx + 1 && close - idx <= 120) {
                    val start = length
                    append(text.substring(idx + 1, close))
                    addStyle(SpanStyle(fontStyle = FontStyle.Italic), start, length)
                    idx = close + 1
                    continue
                }
            }

            // 5. Link [title](url)
            if (ch == '[') {
                val closeBracket = text.indexOf("](", idx + 1)
                if (closeBracket > idx) {
                    val closeParen = text.indexOf(')', closeBracket + 2)
                    if (closeParen > closeBracket + 2) {
                        val label = text.substring(idx + 1, closeBracket)
                        val url = text.substring(closeBracket + 2, closeParen).trim()
                        if (url.startsWith("http://") || url.startsWith("https://")) {
                            val start = length
                            append(label.ifBlank { url })
                            addStyle(
                                SpanStyle(
                                    color = linkColor,
                                    textDecoration = TextDecoration.Underline,
                                    fontWeight = FontWeight.Medium
                                ),
                                start,
                                length
                            )
                            addStringAnnotation("URL", url, start, length)
                            idx = closeParen + 1
                            continue
                        }
                    }
                }
            }

            append(ch)
            idx++
        }
    }
}

private val CODE_KEYWORDS = setOf(
    "fun", "val", "var", "class", "object", "interface", "return", "if", "else", "when", "for", "while",
    "private", "public", "internal", "override", "suspend", "data", "sealed", "import", "package",
    "true", "false", "null", "try", "catch", "finally", "throw", "def", "async", "await", "from",
    "const", "let", "function", "export", "default", "void", "int", "string", "boolean", "SELECT",
    "FROM", "WHERE", "INSERT", "UPDATE", "DELETE", "CREATE", "TABLE"
)

private val CODE_TOKEN_REGEX = Regex(
    """(//[^\n]*|#[^\n]*)|("([^"\\]|\\.)*"|'([^'\\]|\\.)*')|\b([A-Za-z_][A-Za-z0-9_]*)\b|\b(\d+(?:\.\d+)?)\b"""
)

private fun highlightCodeSyntax(
    code: String,
    isDark: Boolean
): AnnotatedString {
    val commentColor = if (isDark) Color(0xFF7F848E) else Color(0xFF6A737D)
    val stringColor = if (isDark) Color(0xFF98C379) else Color(0xFF22863A)
    val keywordColor = if (isDark) Color(0xFFC678DD) else Color(0xFFD73A49)
    val numberColor = if (isDark) Color(0xFFD19A66) else Color(0xFF005CC5)

    return buildAnnotatedString {
        append(code)
        // Cap highlighting at 12,000 chars so massive logs stay instant
        if (code.length > 12_000) return@buildAnnotatedString
        for (m in CODE_TOKEN_REGEX.findAll(code)) {
            val range = m.range
            when {
                m.groups[1] != null -> addStyle(SpanStyle(color = commentColor, fontStyle = FontStyle.Italic), range.first, range.last + 1)
                m.groups[2] != null -> addStyle(SpanStyle(color = stringColor), range.first, range.last + 1)
                m.groups[5] != null -> {
                    if (m.groupValues[5] in CODE_KEYWORDS) {
                        addStyle(SpanStyle(color = keywordColor, fontWeight = FontWeight.SemiBold), range.first, range.last + 1)
                    }
                }
                m.groups[6] != null -> addStyle(SpanStyle(color = numberColor), range.first, range.last + 1)
            }
        }
    }
}

@Composable
fun MarkdownContent(
    text: String,
    isStreaming: Boolean,
    copyLabel: String,
    onCopyCode: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val displayRaw = if (isStreaming) "$text ▍" else text
    val blocks = remember(displayRaw) { MarkdownParser.parseBlocks(displayRaw) }
    val codeBg = MaterialTheme.colorScheme.surfaceVariant
    val codeFg = MaterialTheme.colorScheme.primary
    val linkColor = MaterialTheme.colorScheme.primary
    val textColor = MaterialTheme.colorScheme.onBackground
    val uriHandler = LocalUriHandler.current

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        for (block in blocks) {
            when (block) {
                is MdBlock.Heading -> {
                    val fontSize = when (block.level) {
                        1 -> 19.sp
                        2 -> 17.sp
                        3 -> 16.sp
                        else -> 15.sp
                    }
                    val annotated = remember(block.text, codeBg, codeFg, linkColor) {
                        MarkdownParser.parseInline(block.text, codeBg, codeFg, linkColor)
                    }
                    Text(
                        text = annotated,
                        fontSize = fontSize,
                        lineHeight = (fontSize.value + 6).sp,
                        fontWeight = FontWeight.Bold,
                        color = textColor,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }

                is MdBlock.Paragraph -> {
                    InlineRichText(
                        raw = block.text,
                        codeBg = codeBg,
                        codeFg = codeFg,
                        linkColor = linkColor,
                        textColor = textColor,
                        onOpenUrl = { url -> runCatching { uriHandler.openUri(url) } }
                    )
                }

                is MdBlock.Quote -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Min)
                            .clip(RoundedCornerShape(6.dp))
                            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.7f))
                    ) {
                        Box(
                            modifier = Modifier
                                .width(3.5.dp)
                                .fillMaxHeight()
                                .background(MaterialTheme.colorScheme.primary)
                        )
                        Box(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                            InlineRichText(
                                raw = block.text,
                                codeBg = codeBg,
                                codeFg = codeFg,
                                linkColor = linkColor,
                                textColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                onOpenUrl = { url -> runCatching { uriHandler.openUri(url) } }
                            )
                        }
                    }
                }

                is MdBlock.BulletList -> {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        for (item in block.items) {
                            Row(verticalAlignment = Alignment.Top) {
                                Text(
                                    text = "• ",
                                    fontSize = 15.sp,
                                    lineHeight = 22.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                InlineRichText(
                                    raw = item,
                                    codeBg = codeBg,
                                    codeFg = codeFg,
                                    linkColor = linkColor,
                                    textColor = textColor,
                                    onOpenUrl = { url -> runCatching { uriHandler.openUri(url) } },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }

                is MdBlock.OrderedList -> {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        for ((num, item) in block.items) {
                            Row(verticalAlignment = Alignment.Top) {
                                Text(
                                    text = "$num ",
                                    fontSize = 15.sp,
                                    lineHeight = 22.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                InlineRichText(
                                    raw = item,
                                    codeBg = codeBg,
                                    codeFg = codeFg,
                                    linkColor = linkColor,
                                    textColor = textColor,
                                    onOpenUrl = { url -> runCatching { uriHandler.openUri(url) } },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }

                is MdBlock.CodeFence -> {
                    CodeFenceCard(
                        language = block.language,
                        code = block.code,
                        copyLabel = copyLabel,
                        onCopy = { onCopyCode(block.code.removeSuffix(" ▍")) }
                    )
                }

                is MdBlock.Table -> {
                    MarkdownTableCard(
                        headers = block.headers,
                        rows = block.rows
                    )
                }

                MdBlock.Divider -> {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        thickness = 1.dp,
                        modifier = Modifier.padding(vertical = 4.dp)
                    )
                }
            }
        }
    }
}

@Suppress("DEPRECATION")
@Composable
private fun InlineRichText(
    raw: String,
    codeBg: Color,
    codeFg: Color,
    linkColor: Color,
    textColor: Color,
    onOpenUrl: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val annotated = remember(raw, codeBg, codeFg, linkColor) {
        MarkdownParser.parseInline(raw, codeBg, codeFg, linkColor)
    }
    val hasLinks = remember(annotated) {
        annotated.getStringAnnotations("URL", 0, annotated.length).isNotEmpty()
    }
    if (hasLinks) {
        ClickableText(
            text = annotated,
            style = TextStyle(
                color = textColor,
                fontSize = 15.sp,
                lineHeight = 23.sp
            ),
            modifier = modifier,
            onClick = { offset ->
                annotated.getStringAnnotations("URL", offset, offset)
                    .firstOrNull()
                    ?.let { onOpenUrl(it.item) }
            }
        )
    } else {
        Text(
            text = annotated,
            color = textColor,
            fontSize = 15.sp,
            lineHeight = 23.sp,
            modifier = modifier
        )
    }
}

@Composable
private fun CodeFenceCard(
    language: String,
    code: String,
    copyLabel: String,
    onCopy: () -> Unit
) {
    val isDark = isSystemInDarkTheme()
    val highlighted = remember(code, isDark) { highlightCodeSyntax(code, isDark) }

    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(10.dp))
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f))
                    .padding(horizontal = 12.dp, vertical = 5.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = language.ifBlank { "code" },
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = copyLabel,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .clickable { onCopy() }
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(12.dp)
            ) {
                Text(
                    text = highlighted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

@Composable
private fun MarkdownTableCard(
    headers: List<String>,
    rows: List<List<String>>
) {
    val colCount = maxOf(headers.size, rows.maxOfOrNull { it.size } ?: 0)
    if (colCount == 0) return

    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp))
    ) {
        Column(
            modifier = Modifier.horizontalScroll(rememberScrollState())
        ) {
            // Header Row
            Row(
                modifier = Modifier
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f))
                    .padding(vertical = 6.dp, horizontal = 8.dp)
            ) {
                for (c in 0 until colCount) {
                    Text(
                        text = headers.getOrNull(c).orEmpty(),
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .widthIn(min = 88.dp, max = 220.dp)
                            .padding(horizontal = 6.dp)
                    )
                }
            }
            // Data Rows
            rows.forEachIndexed { rIdx, row ->
                HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant, thickness = 0.5.dp)
                Row(
                    modifier = Modifier
                        .background(
                            if (rIdx % 2 == 1) MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.2f)
                            else Color.Transparent
                        )
                        .padding(vertical = 6.dp, horizontal = 8.dp)
                ) {
                    for (c in 0 until colCount) {
                        Text(
                            text = row.getOrNull(c).orEmpty(),
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier
                                .widthIn(min = 88.dp, max = 220.dp)
                                .padding(horizontal = 6.dp)
                        )
                    }
                }
            }
        }
    }
}
