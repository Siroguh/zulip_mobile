package com.makeramen.merfolk.android

import android.graphics.Typeface
import com.makeramen.merfolk.core.MermaidDiagram
import com.makeramen.merfolk.core.MermaidFont
import com.makeramen.merfolk.core.MermaidStyle

// Zurill gives each retained scene its own renderer and measurer. No global font
// registry, view, streaming renderer or shared diagram cache is needed.
internal val MermaidFont.typeface: Typeface get() = Typeface.DEFAULT
internal val MermaidDiagram.prepared: PreparedScene? get() = null
internal val MermaidDiagram.measuredWith: StaticLayoutTextMeasurer? get() = null

internal fun MermaidStyle.palette(dark: Boolean, diagram: MermaidDiagram, high: Boolean) =
    palette(dark, high, diagram.scene, diagram::palettes)
