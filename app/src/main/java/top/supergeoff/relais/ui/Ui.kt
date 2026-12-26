package top.supergeoff.relais.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.StateListDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.Editable
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.TextUtils
import android.text.style.ReplacementSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.graphics.drawable.LayerDrawable
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.Switch
import android.widget.TextView
import top.supergeoff.relais.R

/** The Stack UI components of the screen, with the measures of dictee. */
class Ui(private val context: Context) {
    private val figtree = context.resources.getFont(R.font.figtree)

    fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()

    private fun color(id: Int) = context.getColor(id)

    private fun box(fill: Int, radius: Int, stroke: Int? = null, width: Int = 1) = GradientDrawable().apply {
        setColor(color(fill))
        cornerRadius = dp(radius).toFloat()
        stroke?.let { setStroke(dp(width), color(it)) }
    }

    private fun states(fill: Int, pressed: Int, radius: Int) = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), box(pressed, radius))
        addState(intArrayOf(android.R.attr.state_focused), box(fill, radius, R.color.focus, 2))
        addState(intArrayOf(), box(fill, radius))
    }

    fun text(
        content: String, size: Int, weight: Int, color: Int = R.color.foreground, line: Float = 1.3f, tracking: Float = 0f,
    ) = TextView(context).apply {
        text = content
        style(size, weight, color, line, tracking)
    }

    private fun TextView.style(size: Int, weight: Int, color: Int, line: Float, tracking: Float = 0f) {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size.toFloat())
        typeface = Typeface.create(figtree, weight, false)
        setTextColor(color(color))
        letterSpacing = tracking
        lineHeight = (textSize * line).toInt()
    }

    fun title(content: String) = text(content, 18, 700, tracking = -0.01f)

    fun body(content: String) = text(content, 15, 400, R.color.muted_foreground, 1.5f)

    fun column(gap: Int, vararg children: View) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        spaced(gap)
        children.forEach { addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }
    }

    private fun LinearLayout.spaced(gap: Int) {
        showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
        dividerDrawable = GradientDrawable().apply { setSize(dp(gap), dp(gap)) }
    }

    fun icon(id: Int, size: Int, tint: Int?) = ImageView(context).apply {
        setImageResource(id)
        tint?.let { imageTintList = ColorStateList.valueOf(color(it)) }
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
    }

    enum class Kind(val fill: Int, val pressed: Int, val text: Int) {
        PRIMARY(R.color.primary, R.color.primary_pressed, R.color.primary_foreground),
        SECONDARY(R.color.secondary, R.color.secondary_pressed, R.color.foreground),
        DANGER(R.color.destructive_surface, R.color.destructive_pressed, R.color.destructive),
        GHOST(android.R.color.transparent, R.color.secondary_pressed, R.color.muted_foreground),
    }

    /** 44 dp high, or 36 when [compact]; the inset keeps a touch target of 48 dp. */
    fun button(label: String, kind: Kind = Kind.SECONDARY, compact: Boolean = true, icon: Int? = null, action: () -> Unit) =
        Button(context, null, 0, 0).apply {
            text = label
            style(if (compact) 13 else 15, 600, kind.text, 1.1f)
            gravity = Gravity.CENTER
            isFocusable = true
            minHeight = dp(48)
            val inset = dp(if (compact) 6 else 2)
            background = InsetDrawable(states(kind.fill, kind.pressed, 10), 0, inset, 0, inset)
            setPadding(dp(if (compact) 14 else 18), 0, dp(if (compact) 14 else 18), 0)
            icon?.let { iconBefore(context.getDrawable(it)!!, 18, kind.text) }
            setOnClickListener { action() }
        }

    /** Draws the icon in the text itself, so that a wide button keeps both centered together. */
    private fun Button.iconBefore(drawable: Drawable, size: Int, tint: Int) {
        drawable.mutate().setTint(color(tint))
        drawable.setBounds(0, 0, dp(size), dp(size))
        val label = SpannableString("\u00A0$text")
        label.setSpan(IconSpan(drawable, dp(8)), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        contentDescription = text
        text = label
    }

    /** Centered on the capitals. An ImageSpan would make the line taller and push the text down. */
    private class IconSpan(private val icon: Drawable, private val gap: Int) : ReplacementSpan() {
        override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?) =
            icon.bounds.width() + gap

        override fun draw(
            canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint,
        ) {
            val capitals = Rect().also { paint.getTextBounds("E", 0, 1, it) }
            canvas.save()
            canvas.translate(x, y - (capitals.height() + icon.bounds.height()) / 2f)
            icon.draw(canvas)
            canvas.restore()
        }
    }

    fun switch(label: String, on: Boolean, flip: (Boolean) -> Unit) = Switch(context).apply {
        isChecked = on
        contentDescription = label
        showText = false
        minHeight = dp(48)
        switchMinWidth = dp(44)
        trackDrawable = StateListDrawable().apply {
            fun track(fill: Int) = box(fill, 12).apply { setSize(dp(44), dp(24)) }
            addState(intArrayOf(android.R.attr.state_checked), track(R.color.primary))
            addState(intArrayOf(), track(R.color.switch_bg_off))
        }
        thumbDrawable = InsetDrawable(
            GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color(R.color.card))
                setSize(dp(18), dp(18))
            },
            dp(3),
        )
        background = null
        setOnCheckedChangeListener { _, checked -> flip(checked) }
    }

    /** Choices side by side. Each one is 48 dp high to the finger, 40 to the eye. */
    fun segmented(label: String, options: List<String>, selected: Int, choose: (Int) -> Unit) =
        LinearLayout(context).apply {
            background = box(R.color.muted, 12)
            setPadding(dp(4), 0, dp(4), 0)
            contentDescription = label
            options.forEachIndexed { index, option ->
                val choice = RadioButton(context).apply {
                    text = option
                    buttonDrawable = null
                    gravity = Gravity.CENTER
                    isChecked = index == selected
                    style(13, 600, if (index == selected) R.color.foreground else R.color.muted_foreground, 1.1f)
                    val fill = if (index == selected) box(R.color.card, 8, R.color.border) else box(android.R.color.transparent, 8)
                    background = InsetDrawable(fill, dp(2), dp(4), dp(2), dp(4))
                    setPadding(dp(4), 0, dp(4), 0)
                    minHeight = dp(48)
                    setOnClickListener { choose(index) }
                }
                addView(choice, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            }
        }

    /** One line of a list of choices, with its round mark. */
    fun option(name: String, detail: String?, selected: Boolean, choose: () -> Unit) = RadioButton(context).apply {
        val label = SpannableString(if (detail == null) name else "$name\n$detail")
        if (detail != null) {
            label.setSpan(RelativeSizeSpan(13f / 15f), name.length, label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            label.setSpan(
                ForegroundColorSpan(color(R.color.muted_foreground)),
                name.length, label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        text = label
        style(15, 500, R.color.foreground, 1.3f)
        isChecked = selected
        minHeight = dp(52)
        gravity = Gravity.CENTER_VERTICAL
        buttonDrawable = null
        background = states(android.R.color.transparent, R.color.accent, 0)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        val mark = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setStroke(dp(if (selected) 6 else 2), color(if (selected) R.color.foreground else R.color.muted_foreground))
            setSize(dp(20), dp(20))
        }
        compoundDrawablePadding = dp(12)
        setCompoundDrawablesRelativeWithIntrinsicBounds(mark, null, null, null)
        setOnClickListener { choose() }
    }

    fun input(label: String, value: String, hint: String, typed: (String) -> Unit, done: () -> Unit) =
        EditText(context).apply {
            setText(value)
            this.hint = hint
            contentDescription = label
            style(15, 400, R.color.foreground, 1.3f)
            setHintTextColor(color(R.color.muted_foreground))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            minHeight = dp(48)
            background = box(R.color.secondary, 10, R.color.border)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable) = typed(s.toString())
            })
            setOnEditorActionListener { _, action, _ ->
                (action == EditorInfo.IME_ACTION_GO).also { if (it) done() }
            }
        }

    fun back(action: () -> Unit) = ImageButton(context).apply {
        setImageResource(R.drawable.ic_back)
        imageTintList = ColorStateList.valueOf(color(R.color.foreground))
        contentDescription = "Retour"
        background = states(android.R.color.transparent, R.color.accent, 24)
        scaleType = ImageView.ScaleType.CENTER
        layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        setOnClickListener { action() }
    }

    fun row(vararg children: View, gap: Int = 8) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        spaced(gap)
        children.forEach { addView(it, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)) }
    }

    /** The bars of the level of the microphone, the latest at the right. */
    inner class Level {
        private val bars = List(BARS) {
            View(context).apply { background = box(R.color.foreground, 4) }
        }
        val view = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            contentDescription = "Niveau du micro"
            minimumHeight = dp(32)
            spaced(4)
            bars.forEach { addView(it, LinearLayout.LayoutParams(dp(4), dp(4))) }
        }

        fun show(levels: List<Int>) {
            val padded = List(BARS - levels.size) { 0 } + levels.takeLast(BARS)
            bars.zip(padded).forEach { (bar, level) ->
                val height = dp(4 + level.coerceIn(0, 100) * 28 / 100)
                if (bar.layoutParams.height == height) return@forEach
                bar.layoutParams = bar.layoutParams.apply { this.height = height }
            }
        }
    }

    /** Of the list of choices that rises from the bottom. */
    fun sheetBackground() = box(R.color.card, 0).apply {
        val round = dp(24).toFloat()
        cornerRadii = floatArrayOf(round, round, round, round, 0f, 0f, 0f, 0f)
    }

    fun pill() = text("", 12, 600, line = 1.2f).apply {
        minHeight = dp(26)
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setPadding(dp(10), dp(3), dp(10), dp(3))
    }

    /** With [dot], full when the badge is linked and hollow otherwise. */
    fun paint(pill: TextView, label: String, tone: Tone, dot: Boolean = false) {
        if (pill.tag == label to tone) return
        pill.tag = label to tone
        val (fill, ink) = when (tone) {
            Tone.SUCCESS -> R.color.success_surface to R.color.success
            Tone.DANGER -> R.color.destructive_surface to R.color.destructive
            else -> R.color.muted to R.color.muted_foreground
        }
        pill.text = label
        pill.setTextColor(color(ink))
        pill.background = box(fill, 13)
        if (!dot) return
        val mark = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            if (tone == Tone.NEUTRAL) setStroke(dp(3) / 2, color(ink)) else setColor(color(ink))
            setBounds(0, 0, dp(7), dp(7))
        }
        pill.compoundDrawablePadding = dp(6)
        pill.setCompoundDrawablesRelative(mark, null, null, null)
    }

    inner class Notice(vararg buttons: Button) {
        private val message = text("", 14, 400, line = 1.45f)
        val view = column(6, message).apply {
            setPadding(dp(16), dp(14), dp(16), dp(if (buttons.isEmpty()) 14 else 8))
            // Stacked, so that a large font never cuts a label.
            buttons.forEach { addView(it, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)) }
        }

        fun show(content: String?, tone: Tone) {
            view.visibility = if (content == null) View.GONE else View.VISIBLE
            if (content == null || message.text.toString() == content) return
            message.text = content
            view.background = when (tone) {
                Tone.WARNING -> box(R.color.warning_surface, 12, R.color.warning_border)
                Tone.DANGER -> box(R.color.destructive_surface, 12, R.color.destructive_border)
                else -> box(R.color.muted, 12)
            }
        }
    }

    inner class Row(name: String, detail: String? = null, trailing: View? = null, action: (() -> Unit)? = null) {
        val title = text(name, 15, 500)
        val sub = text(detail.orEmpty(), 13, 500, R.color.muted_foreground, 1.45f).apply {
            if (detail == null) visibility = View.GONE
        }
        val view = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            // A button brings its own 6 dp above and below.
            val vertical = dp(if (trailing is Button) 6 else 12)
            setPadding(dp(14), vertical, dp(14), vertical)
            spaced(12)
            val texts = column(0, title, sub).apply { setPadding(0, dp(12) - vertical, 0, dp(12) - vertical) }
            addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            trailing?.let { addView(it) }
            action?.let { act ->
                background = states(android.R.color.transparent, R.color.accent, 0)
                isFocusable = true
                setOnClickListener { act() }
                // TalkBack calls it a button.
                accessibilityDelegate = object : View.AccessibilityDelegate() {
                    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.className = Button::class.java.name
                    }
                }
            }
        }
    }

    /** A card of lines, under its name when [name] is not empty. */
    fun section(name: String, vararg rows: View): View {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = box(R.color.card, 16, R.color.border)
            clipToOutline = true
            elevation = dp(1).toFloat()
            showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
            dividerDrawable = box(R.color.border, 0).apply { setSize(0, dp(1)) }
            rows.forEach { addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }
        }
        if (name.isEmpty()) return card
        val title = text(name.uppercase(), 12, 700, R.color.muted_foreground, 1.2f, 0.06f).apply {
            setPadding(dp(4), 0, dp(4), 0)
            isAccessibilityHeading = true
        }
        return column(8, title, card).apply { clipChildren = false }
    }

    /** The round picture of the welcome message. */
    fun disc(id: Int) = LinearLayout(context).apply {
        gravity = Gravity.CENTER
        background = box(R.color.muted, 36)
        addView(icon(id, 28, R.color.foreground))
    }
}

private const val BARS = 16
