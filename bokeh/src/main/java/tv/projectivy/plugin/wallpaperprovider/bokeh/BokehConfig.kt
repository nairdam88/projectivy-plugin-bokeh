package tv.projectivy.plugin.wallpaperprovider.bokeh

import android.content.Context
import android.graphics.Color
import org.json.JSONObject

/** [motion] and [amount] are only set by palettes that need them for their look; the others keep what was chosen. */
data class Palette(
    val name: String, val background: Int, val color1: Int, val color2: Int, val motion: Int? = null, val amount: Int? = null
) {
    fun applyTo(c: BokehConfig) =
        c.copy(background = background, color1 = color1, color2 = color2, motion = motion ?: c.motion, amount = amount ?: c.amount)
}

/** Everything that determines how a loop looks. Levels are 0 (low), 1 (normal), 2 (high). */
data class BokehConfig(
    val background: Int = PALETTES[0].background,
    val color1: Int = PALETTES[0].color1,
    val color2: Int = PALETTES[0].color2,
    val amount: Int = 1,
    val size: Int = 1,
    val speed: Int = 1,
    val brightness: Int = 1,
    val motion: Int = LAVA,
    val shape: Int = 0,
    /** Picks the random arrangement of sizes, places and paths. */
    val seed: Int = 0,
    /** Of the bubbles, in percent: 50 is the designed look, 0 twice as strong, 100 invisible. */
    val transparency: Int = 50,
    /** Name of a picture in [Photos] to use as background, or empty for the plain one. */
    val photo: String = "",
    /** 0 (sharp) to 100 (only patches of colour). */
    val blur: Int = 25,
    val photoMotion: Int = DRIFT,
    val photoSpeed: Int = 1,
) {
    /** On a black background only the shapes give light, so that OLED TVs can switch off all other pixels. */
    val pureBlack: Boolean get() = photo.isEmpty() && background and 0xFFFFFF == 0

    /** File-name-safe id; a new look gets a new URI, so the launcher never reuses a stale video. */
    val key: String
        get() = "v$LOOK_VERSION-${hex(background)}-${hex(color1)}-${hex(color2)}-$amount$size$speed$brightness$motion$shape-$seed".lowercase() +
            (if (transparency == 50) "" else "-t$transparency") +
            (if (pureBlack) "-black" else "") +
            (if (photo.isEmpty()) "" else "-${photo.removeSuffix(".jpg")}-$blur-$photoMotion$photoSpeed")

    fun toJson(): String = JSONObject()
        .put("background", hex(background)).put("color1", hex(color1)).put("color2", hex(color2))
        .put("amount", amount).put("size", size).put("speed", speed).put("brightness", brightness)
        .put("motion", motion).put("shape", shape).put("seed", seed)
        .put("transparency", transparency).put("photo", photo).put("blur", blur).put("photoMotion", photoMotion).put("photoSpeed", photoSpeed)
        .toString()

    companion object {
        /** Bump when the renderer changes. */
        private const val LOOK_VERSION = 5

        const val COLLIDE = 0
        const val FLOAT = 1
        const val LAVA = 2
        const val MAX_SEED = 9999
        const val MIXED = 3

        const val STILL = 0
        const val DRIFT = 1
        const val ZOOM = 2
        const val PAN = 3
        const val SWAY = 4
        const val RIPPLE = 5
        const val PAN_VERTICAL = 6
        const val KEN_BURNS = 7

        /** The first one is the starting look; green, to go with the built-in wallpaper. */
        val PALETTES = listOf(
            Palette("Forest", 0xFF0B2018.toInt(), 0xFF3FBF7F.toInt(), 0xFFC6E36B.toInt()),
            Palette("Twilight", 0xFF14122B.toInt(), 0xFF7A5CFF.toInt(), 0xFFFF6FB5.toInt()),
            Palette("Ocean", 0xFF06202E.toInt(), 0xFF1FB6C9.toInt(), 0xFF4C7DFF.toInt()),
            Palette("Ember", 0xFF24100C.toInt(), 0xFFFF7A3C.toInt(), 0xFFFFC46B.toInt()),
            Palette("Rose", 0xFF2A0F1E.toInt(), 0xFFFF5C8A.toInt(), 0xFFFFB3A1.toInt()),
            Palette("Aurora", 0xFF081A2B.toInt(), 0xFF39E0A0.toInt(), 0xFF9A6BFF.toInt()),
            Palette("Champagne", 0xFF1F1912.toInt(), 0xFFE8C48A.toInt(), 0xFFFFF0D2.toInt()),
            Palette("Graphite", 0xFF14161A.toInt(), 0xFF8794A8.toInt(), 0xFFC9D2DE.toInt()),
            Palette("OLED Amber", 0xFF000000.toInt(), 0xFFFF8A2B.toInt(), 0xFFFFC46B.toInt(), FLOAT, 0),
            Palette("OLED Teal", 0xFF000000.toInt(), 0xFF12B5A6.toInt(), 0xFF3F9BFF.toInt(), FLOAT, 0),
        )

        fun hex(color: Int) = "%06X".format(color and 0xFFFFFF)

        fun parseColor(text: String): Int? =
            Regex("#?([0-9a-fA-F]{6})").matchEntire(text.trim())
                ?.let { Color.parseColor("#" + it.groupValues[1]) }

        fun fromJson(text: String): BokehConfig {
            val json = JSONObject(text)
            val d = BokehConfig()
            fun color(name: String, default: Int) = parseColor(json.optString(name)) ?: default
            fun level(name: String) = json.optInt(name, 1).coerceIn(0, 2)
            return BokehConfig(
                color("background", d.background), color("color1", d.color1), color("color2", d.color2),
                level("amount"), level("size"), level("speed"), level("brightness"),
                json.optInt("motion", d.motion).coerceIn(0, LAVA), json.optInt("shape", d.shape).coerceIn(0, MIXED),
                json.optInt("seed", 0).coerceIn(0, MAX_SEED),
                json.optInt("transparency", d.transparency).coerceIn(0, 95),
                json.optString("photo").takeIf { Photos.isName(it) } ?: "",
                json.optInt("blur", d.blur).coerceIn(0, 100), json.optInt("photoMotion", d.photoMotion).coerceIn(0, KEN_BURNS),
                json.optInt("photoSpeed", d.photoSpeed).coerceIn(0, 3)
            )
        }
    }
}

object Prefs {
    private fun prefs(context: Context) = context.getSharedPreferences("bokeh", Context.MODE_PRIVATE)

    fun load(context: Context): BokehConfig = prefs(context).getString("config", null)
        ?.let { runCatching { BokehConfig.fromJson(it) }.getOrNull() } ?: BokehConfig()

    fun save(context: Context, config: BokehConfig) =
        prefs(context).edit().putString("config", config.toJson()).apply()
}
