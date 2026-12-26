package chat.zurill.android.account

import chat.zurill.core.*
import org.json.JSONArray
import java.time.Instant

/** Local format v6. Encode presentation primitives explicitly so new link and media fields
 * cannot silently become part of the encrypted history. No server markup is replayed. */
internal object OfflineLayout {
    private fun array(vararg values: Any?) = JSONArray().apply { values.forEach { put(it) } }
    private fun <T> List<T>.pack(write: (T) -> JSONArray) = JSONArray().also { out -> forEach { out.put(write(it)) } }
    private fun <T> JSONArray.unpack(read: (JSONArray) -> T) = List(length()) { read(getJSONArray(it)) }

    fun encode(row: OfflineRow): JSONArray? {
        row.widget?.let { widget ->
            return array(widget.kind.name, widget.title, widget.items.pack { array(it.label, it.description, it.completed, it.votes) })
        }
        return row.blocks.takeIf { it.isNotEmpty() }?.let { array("body", it.pack(::block)) }
    }

    fun decode(row: OfflineRow, layout: JSONArray): OfflineRow {
        val kind = layout.getString(0)
        if (kind == "body") return row.copy(blocks = layout.getJSONArray(1).unpack(::readBlock))
        val items = layout.getJSONArray(2)
        return row.copy(widget = MessageWidget(WidgetKind.valueOf(kind), layout.getString(1), List(items.length()) { index ->
            val item = items.getJSONArray(index)
            WidgetItem(index.toString(), item.getString(0), item.getString(1), item.getBoolean(2), savedVotes = item.getInt(3))
        }))
    }

    private fun block(value: Block): JSONArray = when (value) {
        is Block.Paragraph -> array("p", value.heading, value.spans.pack(::span))
        is Block.Quote -> array("quote", value.body.pack(::block))
        is Block.Item -> array("item", value.marker, value.body.pack(::block))
        is Block.Code -> array("code", value.language, value.text, value.deferDiagram, value.spans.pack {
            array(it.start, it.end, it.syntax?.name.orEmpty(), it.match)
        })
        is Block.Table -> array("table", value.rows.pack { row -> row.pack { array(it.header, it.spans.pack(::span)) } }).apply {
            if (value.alignments.isNotEmpty()) put(JSONArray(value.alignments.map { it.name }))
        }
        Block.Rule -> array("rule")
        is Block.LinkPreview, is Block.ImagePreview, is Block.Spoiler -> error("Unexpected offline block")
    }

    private fun readBlock(data: JSONArray): Block = when (data.getString(0)) {
        "p" -> Block.Paragraph(data.getJSONArray(2).unpack(::readSpan), data.getInt(1))
        "quote" -> Block.Quote(data.getJSONArray(1).unpack(::readBlock))
        "item" -> Block.Item(data.getString(1), data.getJSONArray(2).unpack(::readBlock))
        "code" -> Block.Code(data.getString(1), data.getString(2), data.getJSONArray(4).unpack {
            CodeSpan(it.getInt(0), it.getInt(1), it.getString(2).takeIf(String::isNotEmpty)?.let(Syntax::valueOf), it.getBoolean(3))
        }, data.getBoolean(3))
        "table" -> {
            val rows = data.getJSONArray(1).unpack { row -> row.unpack { Cell(it.getBoolean(0), it.getJSONArray(1).unpack(::readSpan)) } }
            // Earlier v6 tables end after the rows. Ignore surplus or unknown formatting.
            val saved = data.optJSONArray(2)
            val alignments = if (saved == null) emptyList() else List(minOf(saved.length(), rows.maxOfOrNull { it.size } ?: 0)) { i ->
                val name = saved.opt(i)
                TableAlignment.entries.find { it.name == name } ?: TableAlignment.Default
            }
            Block.Table(rows, alignments)
        }
        "rule" -> Block.Rule
        else -> error("Unknown offline block")
    }

    private fun span(run: Run): JSONArray {
        var flags = 0
        if (run.bold) flags = flags or 1
        if (run.italic) flags = flags or 2
        if (run.strike) flags = flags or 4
        if (run.code) flags = flags or 8
        if (run.highlight) flags = flags or 16
        val data = array(run.text, flags)
        run.time?.let { data.put(2, it.toString()) }
        run.unicode?.let { data.put(3, array(it.name, it.code)) }
        run.math?.let { data.put(4, array(it.display, it.layout?.let(::math))) }
        return data
    }

    private fun readSpan(data: JSONArray): Run {
        val text = data.getString(0)
        val flags = data.getInt(1)
        return Run(text, flags and 1 != 0, flags and 2 != 0, flags and 4 != 0, flags and 8 != 0, flags and 16 != 0,
            time = if (data.isNull(2)) null else Instant.parse(data.getString(2)),
            unicode = data.optJSONArray(3)?.let { Emoji(it.getString(0), it.getString(1)) },
            math = data.optJSONArray(4)?.let { MathExpression(text, it.getBoolean(0), it.optJSONArray(1)?.let(::readMath)) })
    }

    // Keep the server's actual math layout; the local TeX parser supports a smaller subset.
    private fun math(value: MathNode): JSONArray = when (value) {
        is MathNode.Glyph -> array("g", value.text, value.italic, value.operator)
        is MathNode.Space -> array("s", value.em)
        is MathNode.Row -> array("r", value.items.pack(::math))
        is MathNode.Fraction -> array("f", math(value.top), math(value.bottom))
        is MathNode.Radical -> array("root", math(value.body), value.index?.let(::math))
        is MathNode.Scripts -> array("scripts", math(value.base), value.sub?.let(::math), value.sup?.let(::math), value.stacked)
        is MathNode.Matrix -> array("matrix", value.rows.pack { it.pack(::math) }, value.fence.name)
        is MathNode.Aligned -> array("aligned", value.rows.pack { it.pack(::math) }, JSONArray(value.labels))
    }

    private fun readMath(data: JSONArray): MathNode = when (data.getString(0)) {
        "g" -> MathNode.Glyph(data.getString(1), data.getBoolean(2), data.getBoolean(3))
        "s" -> MathNode.Space(data.getDouble(1).toFloat())
        "r" -> MathNode.Row(data.getJSONArray(1).unpack(::readMath))
        "f" -> MathNode.Fraction(readMath(data.getJSONArray(1)), readMath(data.getJSONArray(2)))
        "root" -> MathNode.Radical(readMath(data.getJSONArray(1)), data.optJSONArray(2)?.let(::readMath))
        "scripts" -> MathNode.Scripts(readMath(data.getJSONArray(1)), data.optJSONArray(2)?.let(::readMath),
            data.optJSONArray(3)?.let(::readMath), data.getBoolean(4))
        "matrix" -> MathNode.Matrix(data.getJSONArray(1).unpack { it.unpack(::readMath) }, MatrixFence.valueOf(data.getString(2)))
        "aligned" -> MathNode.Aligned(data.getJSONArray(1).unpack { it.unpack(::readMath) },
            data.optJSONArray(2)?.let { labels -> List(labels.length()) { labels.getString(it) } }.orEmpty())
        else -> error("Unknown offline formula")
    }
}
