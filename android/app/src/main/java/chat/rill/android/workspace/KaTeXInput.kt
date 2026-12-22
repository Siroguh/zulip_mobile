package chat.rill.android.workspace

import chat.rill.core.MathExpression

// Only notation. In particular no macro definitions, expansion primitives, HTML,
// URLs, colors, arbitrary dimensions or environments with user-specified counts.
private val commands = """
    begin end mathbf mathcal mathbb mathsf mathscr mathfrak mathit mathrm mathtt mathnormal boldsymbol bm
    text textrm textbf textit textsf texttt operatorname displaystyle textstyle scriptstyle scriptscriptstyle
    frac dfrac tfrac binom dbinom tbinom sqrt overline underline hat widehat tilde widetilde vec bar dot ddot
    overbrace underbrace overset underset boxed left right middle big Big bigg Bigg bigl bigr Bigl Bigr biggl biggr Biggl Biggr
    lbrace rbrace lvert rvert lVert rVert vert Vert lceil rceil lfloor rfloor langle rangle mid nmid parallel perp
    quad qquad enspace thinspace medspace thickspace space dots ldots cdots vdots ddots dotsc dotsb dotsm dotsi dotso
    alpha beta gamma delta epsilon varepsilon zeta eta theta vartheta iota kappa varkappa lambda mu nu xi omicron
    pi varpi rho varrho sigma varsigma tau upsilon phi varphi chi psi omega Gamma Delta Theta Lambda Xi Pi Sigma Upsilon Phi Psi Omega
    sin cos tan cot sec csc arcsin arccos arctan sinh cosh tanh coth exp log ln lg lim limsup liminf max min sup inf
    arg det dim ker gcd hom deg Pr mod bmod pmod pod sum prod coprod int iint iiint oint limits nolimits
    infty partial nabla forall exists nexists neg emptyset varnothing ell hbar Re Im aleph top bot angle triangle
    in notin ni subset subseteq subsetneq supset supseteq setminus smallsetminus cap cup bigcap bigcup land lor wedge vee
    pm mp cdot times div ast star circ bullet otimes oplus odot bigotimes bigoplus bigodot bigwedge bigvee
    lt gt le leq ge geq ne neq equiv approx sim simeq cong asymp propto ll gg prec succ not colon coloneqq iff implies
    to mapsto rightarrow leftarrow leftrightarrow Rightarrow Leftarrow Leftrightarrow longrightarrow Longrightarrow
    uparrow downarrow prime dagger check acute grave breve mathop mathrel mathbin mathord mathopen mathclose
""".trim().split(Regex("\\s+")).toSet()

private val environment = Regex("""\s*\{(?:[pbBvV]?matrix|smallmatrix|[dr]?cases|aligned|gathered|split|(?:align|gather|equation)\*?)\}""")
private val controlSequence = Regex("""\\([a-zA-Z]+|[\\{}|,;:! %&#_$])""")
private val rowGap = Regex("""\[\s*([0-9]{1,2}(?:\.[0-9]{1,3})?|\.[0-9]{1,3})\s*(pt|em|ex)\s*]""")

internal fun MathExpression.canUseKaTeX(): Boolean {
    if (layout != null || source.length !in 1..4096 || source.isBlank()) return false
    var depth = 0
    var controls = 0
    var rows = 1
    var cells = 1
    var groups = 0
    var i = 0
    while (i < source.length) {
        val c = source[i++]
        when (c) {
            '\\' -> {
                val match = controlSequence.matchAt(source, i - 1) ?: return false
                i = match.range.last + 1
                if (++controls > 256) return false
                val name = match.groupValues[1]
                if (name.first().isLetter() && name !in commands) return false
                if (name == "begin" || name == "end") {
                    if (!environment.matchesAt(source, i) || ++groups > 24) return false
                }
                if (name == "\\") {
                    if (++rows > 32) return false
                    while (source.getOrNull(i)?.isWhitespace() == true) i++
                    if (source.getOrNull(i) == '[') {
                        val gap = rowGap.matchAt(source, i) ?: return false
                        val limit = if (gap.groupValues[2] == "pt") 40 else 4
                        if (gap.groupValues[1].toFloat() > limit) return false
                        i = gap.range.last + 1
                    }
                }
            }
            '{' -> if (++depth > 24) return false
            '}' -> if (--depth < 0) return false
            '&' -> if (++cells > 96) return false
            '%' -> return false // Comments could change the tokens seen by the parser.
            else -> if (c.isISOControl() && c !in "\t\n\r") return false
        }
    }
    return depth == 0
}
