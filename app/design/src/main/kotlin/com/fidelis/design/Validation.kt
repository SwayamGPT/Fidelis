package com.fidelis.design

/**
 * Checks a token set before it reaches the UI. Contrast is measured on the colours as they are
 * actually seen: translucent surfaces are flattened over every backdrop that can lie beneath them
 * (background, gradient stops, and a white or black blurred cover). WCAG 2: text 4.5:1;
 * controls, outlines and focus 3:1; disabled text and decorative dividers are exempt.
 */
object ThemeValidator {
    fun validate(t: DesignTokens): List<String> {
        val p = mutableListOf<String>()
        val c = t.colors
        val name = "${t.style}/${if (t.dark) "dark" else "light"}"
        fun need(what: String, fg: Int, bg: Int, min: Double) {
            val r = Colour.contrast(fg, bg)
            if (r < min - 1e-9) p += "$name: $what ${Colour.hex(fg)} on ${Colour.hex(bg)} is %.2f:1 (needs %.1f)".format(r, min)
        }
        if (!t.style.availableOn(t.platform)) p += "$name is not offered on ${t.platform}"
        if (!Colour.isOpaque(c.background)) p += "$name: background must be opaque"
        if (!Colour.isOpaque(c.surfaceOverlay)) p += "$name: menus and dialogs (surfaceOverlay) must be opaque"

        val under = t.underlays
        val layers = buildList {
            under.forEach { add("background" to it) }
            listOf("surface" to c.surface, "surfaceRaised" to c.surfaceRaised).forEach { (n, s) -> under.forEach { u -> add(n to Colour.over(s, u)) } }
            add("surfaceOverlay" to c.surfaceOverlay)
        }
        for ((layer, bg) in layers) {
            need("text on $layer", c.onSurface, bg, 4.5)
            need("secondary text on $layer", c.textSecondary, bg, 4.5)
            need("tertiary text on $layer", c.textTertiary, bg, 4.5)
            need("success on $layer", c.success, bg, 4.5)
            need("warning on $layer", c.warning, bg, 4.5)
            need("error on $layer", c.error, bg, 4.5)
            need("accent on $layer", c.primary, bg, if (layer == "background") 4.5 else 3.0)
            need("outline on $layer", c.outline, bg, 3.0)
            need("focus on $layer", c.focus, bg, 3.0)
        }
        need("text on accent", c.onPrimary, c.primary, 4.5)
        for (s in listOf(c.surface, c.surfaceRaised)) for (u in under)
            need("text on accent container", c.onPrimaryContainer, Colour.over(c.primaryContainer, Colour.over(s, u)), 4.5)

        with(t.shapes) { if (listOf(small, medium, large).any { it < 0f || it > 48f }) p += "$name: corner radius out of range" }
        with(t.spacing) { if (listOf(page, gap, card, row).any { it <= 0f || it > 96f }) p += "$name: spacing out of range" }
        if (t.border.width < 0f || t.border.width > 4f) p += "$name: border width out of range"
        if (t.type.headingWeight !in 100..900 || t.type.bodyWeight !in 100..900 || t.type.titleWeight !in 100..900) p += "$name: font weight out of range"
        if (t.type.scale !in 0.8f..1.4f) p += "$name: type scale out of range"
        t.effects.gradient?.let { if (it.size < 2) p += "$name: a gradient needs two or more stops" }
        if (t.effects.blurArtwork && t.effects.artworkAlpha !in 0.01f..0.6f) p += "$name: artwork opacity out of range"
        return p
    }
}
