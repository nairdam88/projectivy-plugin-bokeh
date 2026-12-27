package tv.projectivy.plugin.wallpaperprovider.bokeh

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ReplacementSpan
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.FragmentActivity
import androidx.leanback.app.GuidedStepSupportFragment
import androidx.leanback.widget.GuidanceStylist.Guidance
import androidx.leanback.widget.GuidedAction
import androidx.lifecycle.Lifecycle
import java.util.concurrent.Executors

/** Settings on top of a live preview, drawn by the same code that renders the video. */
class SettingsActivity : FragmentActivity() {
    private lateinit var preview: Preview
    private lateinit var root: FrameLayout

    var config: BokehConfig
        get() = Prefs.load(this)
        set(value) { Prefs.save(this, value); show(value) }

    /** Shows a look without saving it. */
    fun show(config: BokehConfig) { preview.config = config }

    fun setPreviewRunning(running: Boolean) { preview.running = running }

    private fun showInSoftware() {
        if (isDestroyed || preview is SoftwarePreview) return
        val old = preview
        old.onPause()
        preview = SoftwarePreview(this, old.config).also { it.running = old.running }
        root.removeView(old.view)
        root.addView(preview.view, 0)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) preview.onResume()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        preview = if (GpuPreview.isSupported(this)) GpuPreview(this, config) { runOnUiThread { showInSoftware() } } else SoftwarePreview(this, config)
        val container = FrameLayout(this).apply { id = R.id.settings_container }
        root = FrameLayout(this).apply { addView(preview.view); addView(container) }
        setContentView(root)
        if (savedInstanceState == null) {
            GuidedStepSupportFragment.addAsRoot(this, MainStep(), R.id.settings_container)
        }
    }

    override fun onResume() { super.onResume(); preview.onResume() }
    override fun onStart() { super.onStart(); LoopStore.onSettingsVisible(this, true) }
    override fun onStop() {
        LoopStore.onSettingsVisible(this, false)
        super.onStop()
        // Home only hides this screen, and the preview would hold on to its graphics memory
        if (!isChangingConfigurations) LoopStore.whenIdle { if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) finish() }
    }
    override fun onPause() {
        preview.onPause()
        if (LoopStore.pending) RenderService.start(this)
        super.onPause()
    }

    /** Left and right move the slider while it has the focus. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val direction = when (event.keyCode) { KeyEvent.KEYCODE_DPAD_LEFT -> -1; KeyEvent.KEYCODE_DPAD_RIGHT -> 1; else -> 0 }
        val step = GuidedStepSupportFragment.getCurrentGuidedStepSupportFragment(supportFragmentManager)
        if (direction != 0 && step is MainStep && step.isSliderSelected) {
            if (event.action == KeyEvent.ACTION_DOWN) step.slide(direction)
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}

abstract class Step : GuidedStepSupportFragment() {
    protected val host get() = requireActivity() as SettingsActivity

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // Let the preview show through
        view.setBackgroundColor(0)
        for (id in intArrayOf(androidx.leanback.R.id.guidedstep_background, androidx.leanback.R.id.guidedstep_background_view_root)) {
            view.findViewById<View>(id)?.setBackgroundColor(0)
        }
        view.findViewById<View>(androidx.leanback.R.id.action_fragment_background)?.setBackgroundColor(0xB0101014.toInt())
    }

    protected fun action(id: Long, title: String, description: CharSequence? = null, icon: Drawable? = null): GuidedAction =
        GuidedAction.Builder(requireContext()).id(id).title(title).description(description).icon(icon).build()

    protected fun slider(percent: Int): CharSequence = SpannableString("- $percent%").apply {
        setSpan(SliderSpan(percent), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    protected fun swatch(vararg colors: Int): Drawable =
        GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, if (colors.size == 1) intArrayOf(colors[0], colors[0]) else colors).apply {
            cornerRadius = 12f
            setStroke(2, 0x80FFFFFF.toInt())
            setSize(72, 72)
        }
}

class MainStep : Step() {
    private val names = mapOf(
        MOTION to listOf("Collide", "Float", "Lava lamp"), SHAPE to listOf("Circles", "Hexagons", "Rings", "Mixed"),
        AMOUNT to listOf("Few", "Normal", "Many"), SIZE to listOf("Small", "Normal", "Large"),
        PHOTO_SPEED to listOf("Very slow", "Slow", "Normal", "Fast"),
        SPEED to listOf("Slow", "Normal", "Fast"), BRIGHTNESS to listOf("Dim", "Normal", "Bright")
    )

    override fun onCreateGuidance(savedInstanceState: Bundle?) = Guidance(
        getString(R.string.plugin_name),
        "Changes are previewed live.\nChoose Apply to turn them into your wallpaper.",
        "v" + BuildConfig.VERSION_NAME, null
    )

    override fun onCreateActions(actions: MutableList<GuidedAction>, savedInstanceState: Bundle?) { actions += build() }

    private fun build(): List<GuidedAction> {
        val c = host.config
        val palette = BokehConfig.PALETTES.firstOrNull {
            it.background == c.background && it.color1 == c.color1 && it.color2 == c.color2
        }?.name ?: "Custom"
        val hasPhoto = c.photo.isNotEmpty()
        return listOfNotNull(
            GuidedAction.Builder(requireContext()).id(APPLY).title("Apply").description("Render and use this look").multilineDescription(true).build(),
            action(PHOTO, "Photo background", if (hasPhoto) "On" else "None"),
            if (hasPhoto) action(BLUR, "Photo blur", slider(c.blur)) else null,
            if (hasPhoto) action(PHOTO_MOTION, "Photo motion", PhotoMotionStep.CHOICES.first { it.first == c.photoMotion }.second) else null,
            if (hasPhoto && c.photoMotion != BokehConfig.STILL) action(PHOTO_SPEED, "Photo speed", names.getValue(PHOTO_SPEED)[c.photoSpeed]) else null,
            action(PALETTE, "Palette", palette, swatch(c.background, c.color1, c.color2)),
            if (hasPhoto) null else action(BACKGROUND, "Background color", "#" + BokehConfig.hex(c.background), swatch(c.background)),
            action(COLOR1, "Bubble color 1", "#" + BokehConfig.hex(c.color1), swatch(c.color1)),
            action(COLOR2, "Bubble color 2", "#" + BokehConfig.hex(c.color2), swatch(c.color2)),
            action(MOTION, if (hasPhoto) "Bubble motion" else "Motion", names.getValue(MOTION)[c.motion]),
            action(SHUFFLE, "Shuffle", "New random sizes and paths"),
            action(SHAPE, "Shape", names.getValue(SHAPE)[c.shape] + " (not used by Lava lamp)"),
            action(TRANSPARENCY, "Bubble transparency", slider(c.transparency)),
            action(AMOUNT, "Amount", names.getValue(AMOUNT)[c.amount]),
            action(SIZE, "Size", names.getValue(SIZE)[c.size]),
            action(SPEED, if (hasPhoto) "Bubble speed" else "Speed", names.getValue(SPEED)[c.speed]),
            action(BRIGHTNESS, "Brightness", names.getValue(BRIGHTNESS)[c.brightness]),
        )
    }

    override fun onResume() {
        super.onResume()
        host.show(host.config)
        // The settings were closed and opened again meanwhile
        if (LoopStore.rendering) add(parentFragmentManager, RenderStep(), R.id.settings_container)
        val selected = selectedActionPosition
        actions = build()
        selectedActionPosition = selected
    }

    private val selectedId get() = actions.getOrNull(selectedActionPosition)?.id
    val isSliderSelected get() = selectedId == BLUR || selectedId == TRANSPARENCY

    fun slide(direction: Int) {
        val id = selectedId ?: return
        val old = host.config
        val new = if (id == BLUR) old.copy(blur = (old.blur + 5 * direction).coerceIn(0, 100))
            else old.copy(transparency = (old.transparency + 5 * direction).coerceIn(0, 95))
        if (new == old) return
        host.config = new
        findActionById(id)?.description = slider(if (id == BLUR) new.blur else new.transparency)
        notifyActionChanged(findActionPositionById(id))
    }

    private val askForPhotos = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted || Photos.builtIn(requireContext()).isNotEmpty()) openPhotos() else {
            findActionById(PHOTO)?.description = "Needs access to photos (Android settings > Apps > Bokeh)"
            notifyActionChanged(findActionPositionById(PHOTO))
        }
    }

    private fun openPhotos() { add(parentFragmentManager, PhotoStep(), R.id.settings_container) }

    override fun onGuidedActionClicked(action: GuidedAction) {
        val c = host.config
        fun next(level: Int) = (level + 1) % names.getValue(action.id).size
        when (action.id) {
            APPLY -> {
                if (!LoopStore.rendering) LoopStore.render(host, c)
                add(parentFragmentManager, RenderStep(), R.id.settings_container)
            }
            SHUFFLE -> host.config = c.copy(seed = kotlin.random.Random.nextInt(1, BokehConfig.MAX_SEED))
            PHOTO -> if (Photos.allowed(requireContext())) openPhotos() else askForPhotos.launch(Photos.permission)
            PHOTO_MOTION -> add(parentFragmentManager, PhotoMotionStep(), R.id.settings_container)
            BLUR, TRANSPARENCY -> Unit // left and right, see slide()
            PALETTE -> add(parentFragmentManager, PaletteStep(), R.id.settings_container)
            BACKGROUND, COLOR1, COLOR2 -> add(
                parentFragmentManager,
                ColorStep().apply { arguments = Bundle().apply { putLong("target", action.id) } },
                R.id.settings_container
            )
            else -> {
                host.config = when (action.id) {
                    MOTION -> c.copy(motion = next(c.motion))
                    SHAPE -> c.copy(shape = next(c.shape))
                    AMOUNT -> c.copy(amount = next(c.amount))
                    SIZE -> c.copy(size = next(c.size))
                    SPEED -> c.copy(speed = next(c.speed))
                    PHOTO_SPEED -> c.copy(photoSpeed = next(c.photoSpeed))
                    else -> c.copy(brightness = next(c.brightness))
                }
                val new = host.config
                val level = when (action.id) { MOTION -> new.motion; SHAPE -> new.shape; AMOUNT -> new.amount; SIZE -> new.size; SPEED -> new.speed; PHOTO_SPEED -> new.photoSpeed; else -> new.brightness }
                // Not the clicked object: after a sub-menu the row can still hold one from the previous list
                findActionById(action.id)?.description = names.getValue(action.id)[level] + if (action.id == SHAPE) " (not used by Lava lamp)" else ""
                notifyActionChanged(findActionPositionById(action.id))
            }
        }
    }

    companion object {
        const val APPLY = 1L
        const val PALETTE = 2L
        const val BACKGROUND = 3L
        const val COLOR1 = 4L
        const val COLOR2 = 5L
        const val AMOUNT = 6L
        const val SIZE = 7L
        const val SPEED = 8L
        const val BRIGHTNESS = 9L
        const val MOTION = 10L
        const val SHAPE = 11L
        const val SHUFFLE = 12L
        const val PHOTO = 13L
        const val BLUR = 14L
        const val PHOTO_MOTION = 15L
        const val PHOTO_SPEED = 16L
        const val TRANSPARENCY = 17L
    }
}

/** Shown from Apply until the loop is done. Going back would hide what is still going on, so the only way out is to cancel it. */
class RenderStep : Step() {
    private val stay = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() { selectedActionPosition = findActionPositionById(LEAVE) }
    }

    override fun onCreateGuidance(savedInstanceState: Bundle?) = Guidance(
        "Your new wallpaper", "You can press Home at any time. It will be finished in the background and then appear by itself.",
        getString(R.string.plugin_name), null
    )

    // The first one has the focus, so that pressing OK twice on Apply does not cancel
    override fun onCreateActions(actions: MutableList<GuidedAction>, savedInstanceState: Bundle?) {
        actions += GuidedAction.Builder(requireContext()).id(STATE).title("Rendering…").multilineDescription(true).build()
        actions += action(LEAVE, "Cancel rendering", "Your wallpaper stays as it is")
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, stay)
    }

    override fun onResume() {
        super.onResume()
        LoopStore.listener = { show() }
        show()
    }

    override fun onPause() {
        LoopStore.listener = null
        host.setPreviewRunning(true)
        super.onPause()
    }

    private fun show() {
        val percent = LoopStore.progress ?: return parentFragmentManager.popBackStack() // the app was restarted meanwhile
        val busy = LoopStore.rendering
        stay.isEnabled = busy
        host.setPreviewRunning(!busy)
        findActionById(STATE)?.apply {
            title = if (busy) "Rendering…" else if (percent == 100) "Done" else "Rendering failed"
            description = when {
                busy -> slider(percent)
                percent == 100 && LoopStore.inSoftware -> "Press Home to see it.\nIt is in 720p, because this TV could not make it in 1080p."
                percent == 100 -> "Press Home to see it."
                else -> "${Build.MODEL}, Android ${Build.VERSION.RELEASE}:\n${LoopStore.error}"
            }
        }
        notifyActionChanged(findActionPositionById(STATE))
        if (!busy) {
            findActionById(LEAVE)?.apply { title = "Back to the settings"; description = null }
            notifyActionChanged(findActionPositionById(LEAVE))
        }
    }

    override fun onGuidedActionClicked(action: GuidedAction) {
        if (action.id != LEAVE) return
        if (LoopStore.rendering) LoopStore.cancel()
        parentFragmentManager.popBackStack()
    }

    private companion object {
        const val STATE = 1L
        const val LEAVE = 2L
    }
}

class PaletteStep : Step() {
    override fun onCreateGuidance(savedInstanceState: Bundle?) =
        Guidance("Palette", "Move through the list to preview, press OK to choose.", getString(R.string.plugin_name), null)

    override fun onCreateActions(actions: MutableList<GuidedAction>, savedInstanceState: Bundle?) {
        BokehConfig.PALETTES.forEachIndexed { i, p ->
            actions += action(i.toLong(), p.name, if (p.background and 0xFFFFFF == 0) "Pure black background" else null, icon = swatch(p.background, p.color1, p.color2))
        }
    }

    private fun with(action: GuidedAction) = BokehConfig.PALETTES[action.id.toInt()].applyTo(host.config)

    override fun onGuidedActionFocused(action: GuidedAction) = host.show(with(action))
    override fun onGuidedActionClicked(action: GuidedAction) {
        host.config = with(action)
        parentFragmentManager.popBackStack()
    }
}

/** A slider drawn inside a line of text. */
private class SliderSpan(private val percent: Int) : ReplacementSpan() {
    override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, metrics: Paint.FontMetricsInt?) = (paint.textSize * 14).toInt()

    override fun draw(canvas: Canvas, text: CharSequence?, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
        val unit = paint.textSize
        val middle = y - unit * 0.35f
        val from = x + unit * 0.4f
        val to = x + unit * 13f
        val knob = from + (to - from) * percent / 100
        val line = Paint(paint).apply { strokeWidth = unit * 0.22f; strokeCap = Paint.Cap.ROUND }
        val alpha = line.alpha
        line.alpha = alpha / 3
        canvas.drawLine(from, middle, to, middle, line)
        line.alpha = alpha
        canvas.drawLine(from, middle, knob, middle, line)
        canvas.drawCircle(knob, middle, unit * 0.4f, line)
    }
}

class PhotoMotionStep : Step() {
    override fun onCreateGuidance(savedInstanceState: Bundle?) =
        Guidance("Photo motion", "Move through the list to preview, press OK to choose.", getString(R.string.plugin_name), null)

    override fun onCreateActions(actions: MutableList<GuidedAction>, savedInstanceState: Bundle?) {
        for ((id, name, description) in CHOICES) actions += action(id.toLong(), name, description)
    }

    // Only possible once the list is on screen
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        selectedActionPosition = CHOICES.indexOfFirst { it.first == host.config.photoMotion }
    }

    override fun onGuidedActionFocused(action: GuidedAction) = host.show(host.config.copy(photoMotion = action.id.toInt()))
    override fun onGuidedActionClicked(action: GuidedAction) {
        host.config = host.config.copy(photoMotion = action.id.toInt())
        parentFragmentManager.popBackStack()
    }

    companion object {
        val CHOICES = listOf(
            Triple(BokehConfig.STILL, "Still", "Only the bubbles move"),
            Triple(BokehConfig.DRIFT, "Drift", "Slow circles"),
            Triple(BokehConfig.ZOOM, "Zoom", "In and out"),
            Triple(BokehConfig.KEN_BURNS, "Ken Burns", "Zoom while moving across"),
            Triple(BokehConfig.PAN, "Pan", "Side to side"),
            Triple(BokehConfig.PAN_VERTICAL, "Pan up and down", null),
            Triple(BokehConfig.SWAY, "Sway", "Like leaves in the wind"),
            Triple(BokehConfig.RIPPLE, "Ripple", "Like looking through water"),
        )
    }
}

class PhotoStep : Step() {
    private val worker = Executors.newSingleThreadExecutor()
    private val importer = Executors.newSingleThreadExecutor()
    private var photos = emptyList<Photos.Entry>()
    private var focused = NONE

    override fun onCreateGuidance(savedInstanceState: Bundle?) =
        Guidance("Photo background", "Move through the list to preview, press OK to choose. The bubble colors are picked from the photo.", getString(R.string.plugin_name), null)

    override fun onCreateActions(actions: MutableList<GuidedAction>, savedInstanceState: Bundle?) {
        photos = Photos.list(requireContext())
        actions += action(NONE, "None", if (photos.isEmpty()) "No photos found on this device" else null)
        photos.forEachIndexed { i, photo -> actions += action(i.toLong(), photo.name, icon = swatch(0xFF202428.toInt())) }
        val app = requireContext().applicationContext
        photos.forEachIndexed { i, photo ->
            worker.execute {
                val picture = Photos.thumbnail(app, photo) ?: return@execute
                view?.post {
                    if (!isAdded) return@post
                    findActionById(i.toLong())?.icon = BitmapDrawable(resources, picture)
                    notifyActionChanged(findActionPositionById(i.toLong()))
                }
            }
        }
    }

    /** Reads the photo in the background, then hands over the look that uses it. */
    private fun with(id: Long, use: (BokehConfig) -> Unit) {
        val config = host.config
        if (id == NONE) return use(config.copy(photo = ""))
        val app = requireContext().applicationContext
        val photo = photos[id.toInt()]
        importer.execute {
            if (focused != id) return@execute
            val look = runCatching {
                val name = Photos.import(app, photo)
                val (color1, color2) = Photos.colors(Photos.load(app, name!!, halfSize = true)!!)
                config.copy(photo = name, color1 = color1, color2 = color2)
            }.getOrNull()
            view?.post {
                if (!isAdded) return@post
                if (look == null) {
                    findActionById(id)?.description = "Can't open this photo"
                    notifyActionChanged(findActionPositionById(id))
                } else if (focused == id) use(look)
            }
        }
    }

    override fun onGuidedActionFocused(action: GuidedAction) { focused = action.id; with(action.id) { host.show(it) } }
    override fun onGuidedActionClicked(action: GuidedAction) {
        focused = action.id
        with(action.id) { host.config = it; parentFragmentManager.popBackStack() }
    }

    override fun onDestroy() { worker.shutdownNow(); importer.shutdown(); super.onDestroy() }

    private companion object { const val NONE = 1000L }
}

class ColorStep : Step() {
    private val target get() = requireArguments().getLong("target")
    private val colors get() = if (target == MainStep.BACKGROUND) DARK else LIGHT

    override fun onCreateGuidance(savedInstanceState: Bundle?) = Guidance(
        when (target) { MainStep.BACKGROUND -> "Background color"; MainStep.COLOR1 -> "Bubble color 1"; else -> "Bubble color 2" },
        "Move through the list to preview, press OK to choose, or enter your own hex code.",
        getString(R.string.plugin_name), null
    )

    override fun onCreateActions(actions: MutableList<GuidedAction>, savedInstanceState: Bundle?) {
        colors.forEachIndexed { i, (name, color) -> actions += action(i.toLong(), name, icon = swatch(color)) }
        val c = host.config
        val now = "#" + BokehConfig.hex(when (target) { MainStep.BACKGROUND -> c.background; MainStep.COLOR1 -> c.color1; else -> c.color2 })
        actions += GuidedAction.Builder(requireContext()).id(HEX).title("Hex code").description(now)
            .editDescription(now).descriptionEditable(true).build()
    }

    private fun with(color: Int) = host.config.let {
        when (target) {
            MainStep.BACKGROUND -> it.copy(background = color)
            MainStep.COLOR1 -> it.copy(color1 = color)
            else -> it.copy(color2 = color)
        }
    }

    override fun onGuidedActionFocused(action: GuidedAction) =
        host.show(if (action.id == HEX) host.config else with(colors[action.id.toInt()].second))

    override fun onGuidedActionClicked(action: GuidedAction) {
        if (action.id == HEX) return // handled when editing ends
        host.config = with(colors[action.id.toInt()].second)
        parentFragmentManager.popBackStack()
    }

    override fun onGuidedActionEditedAndProceed(action: GuidedAction): Long {
        val color = BokehConfig.parseColor(action.editDescription?.toString().orEmpty())
        if (color == null) {
            action.description = "Use six digits, for example #7A5CFF"
        } else {
            host.config = with(color)
            action.description = "#" + BokehConfig.hex(color)
        }
        notifyActionChanged(findActionPositionById(HEX))
        return GuidedAction.ACTION_ID_CURRENT
    }

    private companion object {
        const val HEX = 100L
        val DARK = listOf(
            "Night violet" to 0xFF14122B, "Midnight blue" to 0xFF0A1430, "Deep teal" to 0xFF06202E, "Dark green" to 0xFF0B2018,
            "Wine" to 0xFF2A0F1E, "Dark brown" to 0xFF24140C, "Charcoal" to 0xFF14161A, "Black (for OLED)" to 0xFF000000
        ).map { it.first to it.second.toInt() }
        val LIGHT = listOf(
            "Red" to 0xFFFF4D4D, "Orange" to 0xFFFF8A3C, "Gold" to 0xFFFFC46B, "Lime" to 0xFFB6E36B, "Green" to 0xFF3FBF7F,
            "Turquoise" to 0xFF1FC9B6, "Sky blue" to 0xFF45B3FF, "Blue" to 0xFF4C6DFF, "Violet" to 0xFF7A5CFF,
            "Magenta" to 0xFFD65CFF, "Pink" to 0xFFFF6FB5, "White" to 0xFFFFFFFF
        ).map { it.first to it.second.toInt() }
    }
}
