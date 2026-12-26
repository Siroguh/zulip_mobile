package chat.zurill.android.workspace

import android.widget.Toast
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI
import java.time.ZoneId

internal val LocalProfiles = staticCompositionLocalOf<Profiles> { error("No workspace") }
internal val LocalEditPreview = staticCompositionLocalOf { false }
internal val LocalReadOnly = staticCompositionLocalOf { false }
internal val LocalMessageQuery = compositionLocalOf { "" }

@Composable
internal fun MessageText(body: MessageBody, organization: String, alerts: List<String> = emptyList(), linkedMedia: Boolean? = null) {
    val blocks = if (linkedMedia == true && !LocalReadOnly.current) remember(body, organization) {
        body.liveBlocks(organization)
    } else body.blocks
    CompositionLocalProvider(LocalLinkedMedia provides linkedMedia) {
        key(blocks) { BodyBlocks(blocks, organization, alerts) }
    }
}

@Composable
internal fun MessageSummary(message: Message, lines: Int, modifier: Modifier = Modifier, from: String? = null,
                            color: Color = Color.Unspecified) {
    val prefix = if (from != null) stringResource(R.string.preview, from, "") else ""
    val widget = message.widget
    if (widget != null) {
        SummaryText(widget.summaryRuns(), lines, modifier, prefix, color)
    } else key(message.id, message.html, message.match, message.previewsHidden, message.action, message.sender) {
        // Parsing cold HTML can outlast a fling. Never show a previous row's text while it runs.
        val summary by produceState<Pair<Boolean, List<Run>>?>(null) {
            value = withContext(Dispatchers.Default) {
                val body = message.body
                body.action to body.compactRuns
            }
        }
        val ready = summary
        if (ready == null) Spacer(modifier.height(20.dp))
        else {
            val (action, runs) = ready
            SummaryText(runs, lines, modifier, if (action) "" else prefix, color)
        }
    }
}

/** Summaries share typography with a message, but their entire row remains one tap target. */
@Composable
internal fun SummaryText(source: List<Run>, lines: Int, modifier: Modifier = Modifier, prefix: String = "",
                         color: Color = Color.Unspecified, query: String = "") {
    val theme = LocalEmojiStyle.current
    val runs = remember(source, lines, theme) { theme.runs(source.forSummaryLines(lines)) }
    val math = inlineMath(runs)
    val clock = LocalClock.current
    val zone = ZoneId.systemDefault()
    val colors = palette
    val equation = stringResource(R.string.equation_label)
    val text = remember(prefix, runs, theme, math.keys, colors, query, equation, clock, zone) {
        buildAnnotatedString {
            append(prefix)
            for ((index, run) in runs.withIndex()) {
                val start = length
                when {
                    index in math -> appendInlineContent("math:$index", run.text)
                    run.math != null -> append(equation)
                    else -> appendDisplay(run, index, theme, run.time?.atZone(zone)?.let(clock::global))
                }
                if (start < length) {
                    styleRun(run, start, colors)
                    if (run.href != null || run.mention != null || run.group != null)
                        addStyle(SpanStyle(color = colors.secondary), start, length)
                }
            }
            if (runs.isEmpty()) append("…")
            markMatches(query, colors)
        }
    }
    Text(text, modifier, color = color, style = messageType.bodyMedium, maxLines = lines, overflow = TextOverflow.Ellipsis,
        inlineContent = unicodeImages(runs) + math.mapKeys { "math:${it.key}" })
}

internal fun AnnotatedString.Builder.markMatches(query: String, colors: ColorScheme) {
    val term = query.trim().takeIf(String::isNotEmpty) ?: return
    val content = toAnnotatedString().text
    var start = content.indexOf(term, ignoreCase = true)
    while (start >= 0) {
        addStyle(SpanStyle(background = colors.secondary.copy(alpha = .24f)), start, start + term.length)
        start = content.indexOf(term, start + term.length, ignoreCase = true)
    }
}

private fun AnnotatedString.Builder.styleRun(run: Run, start: Int, colors: ColorScheme) {
    val code = run.code && run.math == null
    addStyle(SpanStyle(fontWeight = if (run.bold) FontWeight.Bold else null,
        fontStyle = if (run.italic) FontStyle.Italic else null,
        textDecoration = if (run.strike) TextDecoration.LineThrough else null,
        fontFamily = if (code) mono else null,
        background = when {
            code || run.time != null -> colors.surfaceContainerHighest
            run.highlight -> colors.secondary.copy(alpha = .12f)
            else -> Color.Unspecified
        }), start, length)
}

private fun AnnotatedString.Builder.appendDisplay(run: Run, index: Int, theme: EmojiStyle, label: String? = null) {
    val emoji = run.unicode
    val path = if (index < MAX_EMOJI_RUNS) emoji?.let(theme::asset) ?: run.emojiSource?.let { "custom:$it" } else null
    val text = label ?: emoji?.let(theme::label) ?: run.text
    if (path == null || theme.plain) append(text) else appendInlineContent(path, text)
}

@Composable
internal fun BodyBlocks(blocks: List<Block>, organization: String, alerts: List<String> = emptyList(),
                        savedImage: (@Composable (InlineImage) -> Unit)? = null) {
    val readOnly = LocalReadOnly.current
    val images = if (readOnly) savedImage != null else LocalLinkedMedia.current != false || LocalUploadReview.current
    val layout = remember(blocks, readOnly, images) { bodyLayout(blocks, readOnly, images) }
    // At large font sizes even a short inline formula may need its own scrollable row.
    var width by remember { mutableIntStateOf(0) }
    val viewport = if (layout.hasMath) Modifier.fillMaxWidth().onSizeChanged { width = it.width } else Modifier
    val spacing = Arrangement.spacedBy(7.dp)
    if (layout.paged) {
        // Keep the transcript's message key and enclosing selection/quote actions. The
        // inner list needs a finite height even inside an unbounded transcript item.
        LazyColumn(viewport.fillMaxWidth().heightIn(max = 400.dp), verticalArrangement = spacing) {
            items(layout.rows.size) { index ->
                // A missing thumbnail or invalid link can emit nothing. Always advance
                // the measure pass, even for a long sequence of unavailable previews.
                Column(Modifier.heightIn(min = 16.dp), verticalArrangement = spacing) {
                    BodyBlock(layout.rows[index], organization, alerts, width, savedImage)
                }
            }
        }
    } else Column(viewport, verticalArrangement = spacing) {
        for (block in layout.rows) BodyBlock(block, organization, alerts, width, savedImage)
    }
}

@Composable
private fun BodyBlock(block: Block, organization: String, alerts: List<String>, width: Int,
                      savedImage: (@Composable (InlineImage) -> Unit)?) {
    when (block) {
        is Block.Paragraph -> {
            val style = when (block.heading) {
                0 -> messageType.bodyLarge
                1 -> messageType.headlineMedium
                2 -> messageType.titleLarge
                else -> messageType.titleMedium
            }
            ParagraphText(block.spans, organization, alerts, style, width)
        }
        is Block.ImagePreview -> if (LocalReadOnly.current) savedImage?.invoke(block.image) else MessageImage(block.image, organization)
        is Block.LinkPreview -> if (!LocalReadOnly.current) LinkCard(block, organization)
        is Block.Item -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(block.marker, style = messageType.bodyLarge, color = palette.onSurfaceVariant)
            BodyBlocks(block.body, organization, alerts, savedImage)
        }
        is Block.Quote -> Box {
            // Match the measured body; lazy lists (including long code) have no intrinsic height.
            Spacer(Modifier.matchParentSize().wrapContentWidth(Alignment.Start).width(3.dp).background(palette.outline, control))
            Box(Modifier.padding(start = 13.dp)) {
                CompositionLocalProvider(LocalContentColor provides palette.onSurfaceVariant) {
                    BodyBlocks(block.body, organization, alerts, savedImage)
                }
            }
        }
        is Block.Code -> {
            val table = remember(block) { block.pipeTable() }
            if (table == null) CodeBlock(block) else MessageTable(table, organization, alerts, block)
        }
        is Block.Table -> MessageTable(block, organization, alerts)
        is Block.Spoiler -> {
            var open by rememberSaveable { mutableStateOf(false) }
            Column(Modifier.fillMaxWidth().border(1.dp, palette.outlineVariant, control)) {
                val action = stringResource(if (open) R.string.hide_spoiler else R.string.show_spoiler)
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClickLabel = action) { open = !open }
                    .padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(block.header.ifBlank { stringResource(R.string.spoiler) }, Modifier.weight(1f), style = messageType.titleSmall)
                    Symbol(if (open) R.drawable.ms_arrow_upward else R.drawable.ms_chevron_right, color = palette.onSurfaceVariant)
                }
                if (open) {
                    HorizontalDivider(color = palette.outlineVariant)
                    Box(Modifier.padding(12.dp)) { BodyBlocks(block.body, organization, alerts, savedImage) }
                }
            }
        }
        Block.Rule -> HorizontalDivider(color = palette.outline)
    }
}

@Composable
private fun ParagraphText(spans: List<Run>, organization: String, alerts: List<String>, style: TextStyle, width: Int) {
    var start = 0
    var images: MutableMap<MathExpression, Typeset>? = null
    for ((index, span) in spans.withIndex()) {
        val math = span.math ?: continue
        if (span.href != null) continue
        val preview = rememberMathPreview(math, inMessage = true)
        if (!math.needsRow(width, style.fontSize, preview)) {
            if (preview?.image != null) {
                if (images == null) images = mutableMapOf()
                images[math] = preview.image
            }
            continue
        }
        if (index > start) RichText(spans.subList(start, index), organization, alerts, style = style, images = images.orEmpty())
        DisplayMath(math, preview)
        start = index + 1
        images = null
    }
    if (start < spans.size) RichText(spans.subList(start, spans.size), organization, alerts, style = style, images = images.orEmpty())
}

@Composable
private fun LinkCard(block: Block.LinkPreview, organization: String) {
    val url = remember(block.href) { runCatching { URI(block.href) }.getOrNull() } ?: return
    val host = url.host ?: return
    if (url.userInfo != null || url.scheme !in setOf("http", "https")) return
    Column(Modifier.fillMaxWidth().border(1.dp, palette.outlineVariant, control).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (block.video) stringResource(R.string.video_host, host) else host, Modifier.weight(1f),
                style = type.labelMedium, color = palette.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            ShareFiles(emptyList(), R.string.share_web_link, block.href, R.string.share_web_link)
        }
        val title = block.title.ifBlank { block.href }
        if (LocalLinkedMedia.current == true && block.video) {
            remember(block, organization) { LinkedMedia.from(block, organization) }?.let { LinkedPicture(it) }
        }
        Text(styled(listOf(Run(title, href = block.href)), organization, emptyList()),
            style = messageType.titleSmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
        if (block.description.isNotBlank()) Text(block.description, style = messageType.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun MessageTable(table: Block.Table, organization: String, alerts: List<String>, source: Block.Code? = null) {
    var code by rememberSaveable(source) {
        // A search for the rule or delimiters can match only the source.
        mutableStateOf(source?.spans?.any { it.match } == true &&
            table.rows.none { row -> row.any { cell -> cell.spans.any { it.highlight } } })
    }
    if (source != null && code) {
        CodeBlock(source) { code = false }
        return
    }
    val font = messageType.bodyMedium.fontSize
    val scale = with(LocalDensity.current) { font.toDp().value } / type.bodyMedium.fontSize.value
    val widths = remember(table, scale) {
        val columns = IntArray(table.rows.maxOf { it.size })
        for (row in table.rows) row.forEachIndexed { index, cell ->
            columns[index] = maxOf(columns[index], cell.spans.sumOf { it.text.length })
        }
        columns.map { (it * 8 + 28).coerceIn(80, 224).dp * scale }
    }
    Row(Modifier.fillMaxWidth().padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.table), Modifier.weight(1f), style = type.labelMedium, color = palette.onSurfaceVariant)
        if (source != null) DisableSelection {
            TextButton({ code = true }) { Text(stringResource(R.string.view_code), style = type.labelMedium) }
        }
        ShareTable(table, source?.text)
    }
    // Give the grid its own surface: outgoing bubbles can match the subtle divider color.
    val line = palette.outline
    Column(Modifier.horizontalScroll(rememberScrollState()).background(palette.surfaceContainer, control).border(1.dp, line, control)) {
        table.rows.forEachIndexed { index, row ->
            if (index > 0) HorizontalDivider(color = line, modifier = Modifier.width(widths.fold(0.dp) { a, b -> a + b }))
            Row {
                row.forEachIndexed { col, cell ->
                    val style = if (cell.header) messageType.titleSmall else messageType.bodyMedium
                    val alignment = when (table.alignments.getOrNull(col)) {
                        TableAlignment.Left -> TextAlign.Left
                        TableAlignment.Center -> TextAlign.Center
                        TableAlignment.Right -> TextAlign.Right
                        TableAlignment.Default, null -> style.textAlign
                    }
                    val modifier = Modifier.width(widths[col]).padding(10.dp)
                    val aligned = style.copy(textAlign = alignment)
                    if (cell.spans.any { it.math != null }) {
                        val width = with(LocalDensity.current) { (widths[col] - 20.dp).roundToPx() }
                        Column(modifier) { ParagraphText(cell.spans, organization, alerts, aligned, width) }
                    } else RichText(cell.spans, organization, alerts, modifier, style = aligned)
                }
            }
        }
    }
}

@Composable
private fun RichText(runs: List<Run>, organization: String, alerts: List<String>, modifier: Modifier = Modifier, style: TextStyle,
                     images: Map<MathExpression, Typeset> = emptyMap()) {
    val theme = LocalEmojiStyle.current
    val spans = remember(runs, theme) { theme.runs(runs) }
    val catalog = LocalEmoji.current
    val sources = remember(spans, catalog, theme) {
        if (theme.plain) return@remember emptyList()
        spans.asSequence().mapNotNull { it.emojiSource }.distinct().mapNotNull { catalog.images[it] }.take(12).toList()
    }
    val inline = unicodeImages(spans).toMutableMap()
    for (item in sources) key(item.id) {
        val bitmap = emojiImage(item)
        if (bitmap != null) inline["custom:${item.source}"] = inlineEmoji(bitmap)
    }
    val math = inlineMath(spans, images)
    for ((index, content) in math) inline["math:$index"] = content
    Text(styled(spans, organization, alerts, math.keys), modifier, style = style, inlineContent = inline)
}

@Composable
private fun styled(spans: List<Run>, organization: String, alerts: List<String>, equations: Set<Int> = emptySet()): AnnotatedString {
    var review by remember(spans) { mutableStateOf<MathExpression?>(null) }
    review?.let { MathSource(it) { review = null } }
    val colors = palette
    val local = LocalReadOnly.current
    val profiles = if (local) null else LocalProfiles.current
    val groups = if (local) null else LocalUserGroups.current
    val downloads = if (local) null else LocalDownloads.current
    val conversations = if (local) null else LocalConversationLinks.current
    val chooseAccount = LocalPanelAccount.current
    val website = if (local) null else LocalWebsite.current
    val context = LocalContext.current
    val editing = LocalEditPreview.current
    val zone = ZoneId.systemDefault()
    val clock = LocalClock.current
    val theme = LocalEmojiStyle.current
    val query = LocalMessageQuery.current
    return remember(spans, organization, alerts, colors, profiles, groups, downloads, conversations, chooseAccount, website, context, zone, clock, editing, theme, equations, query) {
        val links = TextLinkStyles(SpanStyle(color = colors.secondary))
        buildAnnotatedString {
            for ((index, run) in spans.withIndex()) {
                val start = length
                val label = run.time?.atZone(zone)?.let(clock::global)
                if (index in equations) appendInlineContent("math:$index", run.text) else appendDisplay(run, index, theme, label)
                if (start == length) continue
                styleRun(run, start, colors)
                val id = run.mention
                val group = run.group
                val href = run.href
                val math = run.math
                if (math != null && href == null) {
                    addLink(LinkAnnotation.Clickable("math:$index") { review = math }, start, length)
                    continue
                }
                if (conversations == null || profiles == null || groups == null || downloads == null || website == null) continue
                // Navigating to another conversation or a profile would discard the open edit.
                val destination = href?.let { workspaceLink(it, conversations.origin) }
                val other = if (destination == null && href != null && '#' in href)
                    ExternalConversation.parse(href)?.takeIf { it.panel != null } else null
                if (editing && (id != null || group != null || destination != null || other != null)) {
                    addStyle(SpanStyle(color = colors.secondary), start, length)
                    continue
                }
                if (id != null && id > 0) addLink(LinkAnnotation.Clickable("user:$id", links) { profiles.open(id) }, start, length)
                else if (group != null && group > 0) addLink(LinkAnnotation.Clickable("group:$group", links) { groups.open(group) }, start, length)
                else if (href != null) {
                    val upload = uploadLink(href, organization)
                    if (upload != null) addLink(LinkAnnotation.Clickable(upload.url, links) { downloads.open(upload) }, start, length)
                    else {
                        val url = runCatching { URI("${conversations.origin}/").resolve(href) }.getOrNull() ?: continue
                        if (destination != null) addLink(LinkAnnotation.Clickable(href, links) { conversations.open(destination) }, start, length)
                        else if (other != null || url.scheme in setOf("http", "https") && url.host != null && url.userInfo == null)
                            addLink(LinkAnnotation.Url(url.toString(), links) {
                                if (other?.let(chooseAccount) != true && !website(url.toString()))
                                    Toast.makeText(context, R.string.link_failed, Toast.LENGTH_SHORT).show()
                            }, start, length)
                    }
                }
            }
            markMatches(query, colors)
            if (alerts.isNotEmpty()) for (range in alertRanges(toAnnotatedString().text, alerts)) {
                addStyle(SpanStyle(background = colors.secondary.copy(alpha = .21f)), range.first, range.last + 1)
            }
        }
    }
}
