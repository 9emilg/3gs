package com.emilgigov.threegs

/** Physical print style drawn around the developed photo. */
enum class FrameStyle { NONE, POLAROID, FILM }

/**
 * A look is a fixed grade applied by the same shader to the viewfinder and to the saved photo.
 * Values are in display space (0..1). Tints are added, gains multiplied.
 */
data class Look(
    val name: String,
    /** Colour(s) for the picker swatch; two colours draw a split circle. */
    val swatch: IntArray,
    val mono: Boolean = false,
    val monoMix: FloatArray = floatArrayOf(0.2126f, 0.7152f, 0.0722f),
    val gain: FloatArray = floatArrayOf(1f, 1f, 1f),
    val saturation: Float = 1f,
    /** 0 = linear, 1 = full smoothstep S-curve. */
    val contrast: Float = 0f,
    val shadowTint: FloatArray = floatArrayOf(0f, 0f, 0f),
    val highlightTint: FloatArray = floatArrayOf(0f, 0f, 0f),
    /** Lifted black point. */
    val fade: Float = 0f,
    /** Pulls the white point down so highlights never hit pure white. */
    val highlightCap: Float = 0f,
    val halation: Float = 0f,
    val vignette: Float = 0f,
    val grain: Float = 0f,
    /** Grain clump size in output pixels of a 12 MP frame. */
    val grainSize: Float = 1.5f,
    /** 0 = monochrome grain, 1 = fully independent per channel. */
    val grainChroma: Float = 0f,
    val frame: FrameStyle = FrameStyle.NONE,
    /** Long side over short side the look always shoots at; null follows the 3:2 / 4:3 setting. */
    val ratio: Float? = null,
)

object Looks {
    /** Order the looks had before they were saved by name; only for reading old settings. */
    val legacyOrder = listOf("Noir", "Ember", "Tide", "Flash", "Film", "Polaroid", "Clean")

    val all = listOf(
        // First on purpose: a tap on the filter name always comes back here.
        Look(name = "Clean", swatch = intArrayOf()),
        Look(
            name = "Noir",
            swatch = intArrayOf(0xFFEDEDED.toInt(), 0xFF1A1A1A.toInt()),
            mono = true,
            monoMix = floatArrayOf(0.40f, 0.48f, 0.12f),
            contrast = 0.6f,
            fade = 0.03f,
            highlightCap = 0.02f,
            vignette = 0.38f,
            grain = 0.11f,
            grainSize = 1.8f,
        ),
        Look(
            name = "Ember",
            swatch = intArrayOf(0xFFD98A3D.toInt()),
            gain = floatArrayOf(1.06f, 1.0f, 0.89f),
            saturation = 0.92f,
            contrast = 0.32f,
            shadowTint = floatArrayOf(0.0f, 0.008f, 0.014f),
            highlightTint = floatArrayOf(0.03f, 0.012f, -0.02f),
            fade = 0.045f,
            highlightCap = 0.03f,
            halation = 0.24f,
            vignette = 0.24f,
            grain = 0.065f,
            grainSize = 1.5f,
            grainChroma = 0.25f,
        ),
        Look(
            name = "Tide",
            swatch = intArrayOf(0xFF3F7F88.toInt()),
            gain = floatArrayOf(0.96f, 1.0f, 1.04f),
            saturation = 0.82f,
            contrast = 0.42f,
            shadowTint = floatArrayOf(-0.02f, 0.014f, 0.03f),
            highlightTint = floatArrayOf(0.035f, 0.014f, -0.02f),
            fade = 0.03f,
            highlightCap = 0.02f,
            halation = 0.12f,
            vignette = 0.3f,
            grain = 0.055f,
            grainSize = 1.3f,
            grainChroma = 0.2f,
        ),
        Look(
            name = "Flash",
            swatch = intArrayOf(0xFFC79AA6.toInt()),
            gain = floatArrayOf(1.0f, 1.02f, 0.97f),
            saturation = 1.1f,
            contrast = 0.5f,
            shadowTint = floatArrayOf(0.0f, 0.02f, 0.01f),
            highlightTint = floatArrayOf(0.02f, 0.0f, 0.012f),
            fade = 0.07f,
            highlightCap = 0.025f,
            halation = 0.3f,
            vignette = 0.32f,
            grain = 0.085f,
            grainSize = 1.7f,
            grainChroma = 0.3f,
        ),
        Look(
            name = "Film",
            swatch = intArrayOf(0xFFE0AE3E.toInt()),
            gain = floatArrayOf(1.05f, 1.02f, 0.9f),
            saturation = 1.12f,
            contrast = 0.45f,
            shadowTint = floatArrayOf(-0.01f, 0.01f, 0.02f),
            highlightTint = floatArrayOf(0.03f, 0.02f, -0.025f),
            fade = 0.03f,
            highlightCap = 0.02f,
            halation = 0.2f,
            vignette = 0.2f,
            grain = 0.08f,
            grainSize = 1.6f,
            grainChroma = 0.3f,
            frame = FrameStyle.FILM,
            ratio = 1.5f,
        ),
        Look(
            name = "Polaroid",
            swatch = intArrayOf(0xFFA6C8BC.toInt()),
            gain = floatArrayOf(1.02f, 1.0f, 0.95f),
            saturation = 0.82f,
            contrast = 0.25f,
            shadowTint = floatArrayOf(-0.01f, 0.03f, 0.035f),
            highlightTint = floatArrayOf(0.03f, 0.02f, 0.0f),
            fade = 0.09f,
            highlightCap = 0.05f,
            halation = 0.08f,
            vignette = 0.28f,
            grain = 0.035f,
            grainSize = 1.2f,
            grainChroma = 0.15f,
            frame = FrameStyle.POLAROID,
            ratio = 1f,
        ),
        // A bar terrace under sodium lamps: white balance handed back to the lamps, so skin and walls
        // go amber and red, the dark falls away to warm black, and the lights bloom into the haze.
        Look(
            name = "Keva",
            swatch = intArrayOf(0xFFE2761B.toInt()),
            gain = floatArrayOf(1.04f, 0.69f, 0.40f),
            saturation = 1.08f,
            contrast = 0.8f,
            shadowTint = floatArrayOf(0.015f, -0.004f, -0.01f),
            highlightTint = floatArrayOf(0.03f, 0.02f, 0.02f),
            fade = 0.008f,
            highlightCap = 0.04f,
            halation = 0.42f,
            vignette = 0.36f,
            grain = 0.07f,
            grainSize = 1.7f,
            grainChroma = 0.3f,
        ),
    )

    val clean get() = all.indexOfFirst { it.name == "Clean" }.coerceAtLeast(0)
}
