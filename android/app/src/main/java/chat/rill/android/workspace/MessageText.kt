package chat.rill.android.workspace

import android.text.Html
import android.text.style.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import chat.rill.android.ui.*
import chat.rill.core.alertRanges
import chat.rill.core.Downloads
import chat.rill.core.uploadLink
import java.net.URI
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

private val codeTag = Regex("<(\\/?)code(?:\\s[^>]*)?>", RegexOption.IGNORE_CASE)
private val emoji = Regex("""<img\b[^>]*\balt="([^"]*)"[^>]*>""", RegexOption.IGNORE_CASE)

private fun parse(html: String) = Html.fromHtml(
    html.replace(codeTag, "<$1tt>").replace(emoji) { it.groupValues[1] }, Html.FROM_HTML_MODE_COMPACT,
)

internal fun preview(html: String) = parse(html).toString().trim().replace('\n', ' ')

internal fun timeLabel(timestamp: Long, full: Boolean = false): String {
    val date = Instant.ofEpochSecond(timestamp).atZone(ZoneId.systemDefault())
    val time = date.format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT))
    if (date.toLocalDate() == LocalDate.now()) return time
    val day = date.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.SHORT))
    return if (full) "$day · $time" else day
}

@Composable
internal fun MessageText(html: String, organization: String, alerts: List<String> = emptyList()) {
    val link = palette.secondary
    val downloads = LocalDownloads.current
    val text = remember(html, organization, link, alerts, downloads) { annotated(html, organization, link, alerts, downloads) }
    Text(text, style = type.bodyLarge)
}

private fun annotated(html: String, organization: String, link: Color, alerts: List<String>, downloads: Downloads): AnnotatedString {
    val parsed = parse(html)
    return buildAnnotatedString {
        val visible = parsed.toString().trimEnd('\n')
        append(visible)
        for (range in alertRanges(visible, alerts)) {
            addStyle(SpanStyle(background = link.copy(alpha = .21f)), range.first, range.last + 1)
        }
        for (span in parsed.getSpans(0, parsed.length, CharacterStyle::class.java)) {
            val start = parsed.getSpanStart(span)
            val end = parsed.getSpanEnd(span).coerceAtMost(length)
            if (start >= end) continue
            when (span) {
                is StyleSpan -> addStyle(SpanStyle(
                    fontWeight = if (span.style and 1 != 0) FontWeight.Bold else null,
                    fontStyle = if (span.style and 2 != 0) FontStyle.Italic else null,
                ), start, end)
                is TypefaceSpan -> addStyle(SpanStyle(fontFamily = mono), start, end)
                is StrikethroughSpan -> addStyle(SpanStyle(textDecoration = TextDecoration.LineThrough), start, end)
                is URLSpan -> {
                    val upload = uploadLink(span.url, organization)
                    val style = TextLinkStyles(SpanStyle(color = link))
                    if (upload != null) {
                        addLink(LinkAnnotation.Clickable(upload.url, style) { downloads.open(upload) }, start, end)
                        continue
                    }
                    val url = runCatching { URI("https://$organization/").resolve(span.url) }.getOrNull() ?: continue
                    if (url.scheme !in setOf("http", "https") || url.host == null) continue
                    addLink(LinkAnnotation.Url(url.toString(), style), start, end)
                }
            }
        }
    }
}
