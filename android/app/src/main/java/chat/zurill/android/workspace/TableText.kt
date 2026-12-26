package chat.zurill.android.workspace

import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextDirectionHeuristics
import android.text.style.AlignmentSpan
import chat.zurill.core.TableAlignment

/** StaticLayout exposes start/end, while Markdown left/right refer to physical edges.
 * Resolve each paragraph separately so wrapped lines and mixed-direction cells agree with Compose. */
internal fun CharSequence.withTableAlignment(alignment: TableAlignment?): CharSequence {
    if (alignment == null || alignment == TableAlignment.Default || isEmpty()) return this
    val value = this as? SpannableStringBuilder ?: SpannableStringBuilder(this)
    var start = 0
    while (start < length) {
        val end = indexOf('\n', start).let { if (it < 0) length else it + 1 }
        val position = if (alignment == TableAlignment.Center) Layout.Alignment.ALIGN_CENTER else {
            val rtl = TextDirectionHeuristics.FIRSTSTRONG_LTR.isRtl(this, start, end - start)
            if (rtl == (alignment == TableAlignment.Right)) Layout.Alignment.ALIGN_NORMAL else Layout.Alignment.ALIGN_OPPOSITE
        }
        value.setSpan(AlignmentSpan.Standard(position), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        start = end
    }
    return value
}
