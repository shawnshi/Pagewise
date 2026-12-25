package io.pagewise.reader

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

internal class NativeStatsSettingsUi(
    private val context: Context,
    val ink: Int,
    val paper: Int,
) {
    private val dark = ink == Color.WHITE
    val primary = if (dark) Color.WHITE else Color.BLACK
    val body = Color.parseColor(if (dark) "#EEEEEE" else "#111111")
    val secondary = Color.parseColor(if (dark) "#CCCCCC" else "#444444")
    val hairline = Color.parseColor(if (dark) "#555555" else "#BBBBBB")
    val sunkenSurface = Color.parseColor(if (dark) "#222222" else "#EEEEEE")
    val selectedSurface = Color.parseColor(if (dark) "#333333" else "#DDDDDD")

    fun dp(value: Int) = NativeUi.dp(context, value)

    fun text(
        value: String,
        size: Float = 16f,
        strong: Boolean = false,
    ): TextView =
        TextView(context).apply {
            text = value
            textSize = size
            setTextColor(if (strong) primary else body)
            typeface =
                if (strong && android.os.Build.VERSION.SDK_INT >= 28) Typeface.create(Typeface.DEFAULT, 500, false) else Typeface.DEFAULT
            setPadding(0, dp(6), 0, dp(6))
            if (android.os.Build.VERSION.SDK_INT >= 28) lineHeight = (size * resources.displayMetrics.scaledDensity * 1.5f).toInt()
        }

    fun field() =
        android.widget.EditText(context).apply {
            textSize = 16f
            minimumHeight = dp(56)
            minimumWidth = dp(48)
            setTextColor(body)
            setHintTextColor(secondary)
            backgroundTintList = ColorStateList.valueOf(primary)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }

    fun note(value: String) = text(value, 13f).apply { setTextColor(secondary) }

    fun heading(value: String) =
        text(value, 18f, true).apply {
            typeface = NativeUi.editorialTypeface(true)
        }

    fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    fun metric(
        value: String,
        label: String,
    ): View =
        column().apply {
            addView(
                note("EX LIBRIS · $label").apply {
                    typeface = NativeUi.monoTypeface(true)
                    fontFeatureSettings = "tnum"
                },
            )
            addView(
                text(value, 36f).apply {
                    typeface = NativeUi.editorialTypeface(true)
                    fontFeatureSettings = "'tnum' 1"
                    text =
                        SpannableString(value).apply {
                            Regex("\\b(?:h|min|s)\\b").findAll(value).forEach {
                                setSpan(RelativeSizeSpan(.45f), it.range.first, it.range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                            }
                        }
                    contentDescription = "$label: $value"
                },
            )
        }

    fun editorialMetricHero(
        value: String,
        label: String,
    ): View =
        column().apply {
            addView(
                note(label).apply {
                    textSize = 12f
                    typeface = NativeUi.monoTypeface(false)
                    setTextColor(secondary)
                    setPadding(0, 0, 0, dp(2))
                },
            )
            addView(
                text(value, 44f).apply {
                    typeface = NativeUi.editorialTypeface(true)
                    fontFeatureSettings = "'tnum' 1"
                    setPadding(0, dp(2), 0, dp(4))
                    text =
                        SpannableString(value).apply {
                            Regex("\\b(?:h|min|s)\\b").findAll(value).forEach {
                                setSpan(RelativeSizeSpan(.42f), it.range.first, it.range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                            }
                        }
                    contentDescription = "$label: $value"
                },
            )
        }

    fun editorialSection(
        title: String? = null,
        trailing: View? = null,
        topRule: Boolean = true,
    ): LinearLayout =
        column().apply {
            setPadding(0, dp(if (topRule) 16 else 8), 0, dp(16))
            if (topRule) {
                val fill = GradientDrawable().apply { setColor(paper) }
                val rule = GradientDrawable().apply { setColor(hairline) }
                this.background =
                    android.graphics.drawable.LayerDrawable(arrayOf(fill, rule)).apply {
                        setLayerHeight(1, dp(1))
                        setLayerGravity(1, Gravity.TOP)
                    }
            }
            if (title != null || trailing != null) {
                addView(
                    LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, 0, 0, dp(10))
                        if (title != null) {
                            addView(
                                TextView(context).apply {
                                    text = title
                                    textSize = 18f
                                    typeface = NativeUi.editorialTypeface(true)
                                    setTextColor(primary)
                                },
                                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                            )
                        } else {
                            addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
                        }
                        if (trailing != null) {
                            addView(trailing)
                        }
                    },
                )
            }
        }

    fun editorialKpiCell(
        title: String,
        value: String,
        hint: String = "",
        showEndDivider: Boolean = false,
    ): LinearLayout =
        column().apply {
            setPadding(dp(4), dp(4), dp(12), dp(4))
            if (showEndDivider) {
                val fill = GradientDrawable().apply { setColor(paper) }
                val rule = GradientDrawable().apply { setColor(hairline) }
                this.background =
                    android.graphics.drawable.LayerDrawable(arrayOf(fill, rule)).apply {
                        setLayerWidth(1, dp(1))
                        setLayerGravity(1, Gravity.END)
                        setLayerInset(1, 0, dp(4), 0, dp(4))
                    }
            }
            addView(
                note(title).apply {
                    textSize = 11.5f
                    typeface = NativeUi.monoTypeface(false)
                    fontFeatureSettings = "tnum"
                    setPadding(0, 0, 0, dp(2))
                },
            )
            addView(
                text(value, 22f, true).apply {
                    typeface = NativeUi.editorialTypeface(true)
                    fontFeatureSettings = "tnum"
                    setPadding(0, 0, 0, dp(2))
                    text =
                        SpannableString(value).apply {
                            Regex("(?:\\b(?:h|min|s)\\b|天|本/篇)").findAll(value).forEach {
                                setSpan(RelativeSizeSpan(.62f), it.range.first, it.range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                            }
                        }
                },
            )
            if (hint.isNotEmpty()) {
                addView(
                    note(hint).apply {
                        textSize = 11.5f
                        typeface = NativeUi.monoTypeface(false)
                        fontFeatureSettings = "tnum"
                        setPadding(0, dp(2), 0, 0)
                    },
                )
            }
        }

    fun editorialNavItem(
        title: String,
        summary: String,
        selected: Boolean = false,
        click: () -> Unit,
    ): LinearLayout =
        column().apply {
            minimumHeight = dp(56)
            setPadding(dp(14), dp(10), dp(12), dp(10))
            isClickable = true
            isFocusable = true
            contentDescription = "$title: $summary"
            addView(
                TextView(context).apply {
                    text = title
                    textSize = 15f
                    setPadding(0, 0, 0, dp(2))
                },
            )
            addView(
                TextView(context).apply {
                    text = summary
                    textSize = 12f
                    typeface = NativeUi.monoTypeface(false)
                    fontFeatureSettings = "tnum"
                    setTextColor(secondary)
                },
            )
            updateEditorialNavItem(this, title, summary, selected)
            setOnClickListener { click() }
        }

    fun updateEditorialNavItem(
        item: LinearLayout,
        title: String,
        summary: String,
        selected: Boolean,
    ) {
        item.isSelected = selected
        item.contentDescription = "$title: $summary"
        (item.getChildAt(0) as? TextView)?.apply {
            text = title
            setTextColor(if (selected) primary else body)
            typeface =
                if (selected && android.os.Build.VERSION.SDK_INT >= 28) {
                    Typeface.create(Typeface.DEFAULT, 600, false)
                } else {
                    Typeface.create(Typeface.DEFAULT, if (selected) Typeface.BOLD else Typeface.NORMAL)
                }
        }
        (item.getChildAt(1) as? TextView)?.apply {
            text = summary
            setTextColor(secondary)
        }
        val baseDrawable: android.graphics.drawable.Drawable =
            if (selected) {
                val fill = GradientDrawable().apply { setColor(paper) }
                val leftBar = GradientDrawable().apply { setColor(primary) }
                val bottomRule = GradientDrawable().apply { setColor(hairline) }
                android.graphics.drawable.LayerDrawable(arrayOf(fill, bottomRule, leftBar)).apply {
                    setLayerHeight(1, dp(1))
                    setLayerGravity(1, Gravity.BOTTOM)
                    setLayerWidth(2, dp(3))
                    setLayerGravity(2, Gravity.START)
                    setLayerInset(2, 0, dp(6), 0, dp(6))
                }
            } else {
                val fill = GradientDrawable().apply { setColor(paper) }
                val bottomRule = GradientDrawable().apply { setColor(hairline) }
                android.graphics.drawable.LayerDrawable(arrayOf(fill, bottomRule)).apply {
                    setLayerHeight(1, dp(1))
                    setLayerGravity(1, Gravity.BOTTOM)
                }
            }
        item.background =
            StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), shape(sunkenSurface, primary, 1))
                addState(intArrayOf(android.R.attr.state_focused), shape(paper, primary, 2))
                addState(intArrayOf(), baseDrawable)
            }
    }

    fun editorialFrontLightGauge(
        percent: Int,
        enabled: Boolean,
    ): View {
        val clamped = percent.coerceIn(0, 100)
        return object : View(context) {
            private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)

            init {
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                minimumHeight = dp(6)
            }

            override fun onMeasure(
                widthMeasureSpec: Int,
                heightMeasureSpec: Int,
            ) {
                val h = dp(8)
                setMeasuredDimension(resolveSize(dp(120), widthMeasureSpec), resolveSize(h, heightMeasureSpec))
            }

            override fun onDraw(canvas: android.graphics.Canvas) {
                super.onDraw(canvas)
                val w = width.toFloat()
                val h = height.toFloat()
                val stroke = dp(1).toFloat().coerceAtLeast(1f)
                paint.style = android.graphics.Paint.Style.FILL
                paint.color = sunkenSurface
                canvas.drawRect(0f, 0f, w, h, paint)
                if (clamped > 0) {
                    paint.color = if (enabled) primary else hairline
                    canvas.drawRect(0f, 0f, w * (clamped / 100f), h, paint)
                }
                paint.color = hairline
                paint.strokeWidth = stroke
                for (q in intArrayOf(25, 50, 75)) {
                    val x = w * (q / 100f)
                    canvas.drawLine(x, 0f, x, h, paint)
                }
                paint.style = android.graphics.Paint.Style.STROKE
                paint.color = primary
                paint.strokeWidth = stroke
                val half = stroke / 2f
                canvas.drawRect(half, half, w - half, h - half, paint)
            }
        }
    }

    fun factBox(
        title: String,
        value: String,
        hint: String = "",
    ): View =
        column().apply {
            background = shape(paper, hairline, 1)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            addView(
                note(title).apply {
                    textSize = 11f
                    typeface = NativeUi.monoTypeface(true)
                    fontFeatureSettings = "tnum"
                    setPadding(0, 0, 0, dp(2))
                },
            )
            addView(
                text(value, 20f, true).apply {
                    typeface = NativeUi.editorialTypeface(true)
                    fontFeatureSettings = "tnum"
                    setPadding(0, 0, 0, dp(2))
                },
            )
            if (hint.isNotEmpty()) {
                addView(
                    note(hint).apply {
                        textSize = 11f
                        typeface = NativeUi.monoTypeface(false)
                        setPadding(0, 0, 0, 0)
                    },
                )
            }
        }

    fun shape(
        fill: Int,
        stroke: Int,
        width: Int = 1,
    ) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = 0f
        setStroke(dp(width), stroke)
    }

    private fun states(
        selected: Boolean,
        outlined: Boolean,
    ) = StateListDrawable().apply {
        addState(intArrayOf(-android.R.attr.state_enabled), shape(selectedSurface, secondary))
        addState(intArrayOf(android.R.attr.state_pressed), shape(primary, primary, 2))
        addState(intArrayOf(android.R.attr.state_focused), shape(if (selected) selectedSurface else paper, primary, 2))
        addState(intArrayOf(), shape(if (selected) selectedSurface else paper, if (outlined || selected) secondary else paper))
    }

    fun decorate(
        view: View,
        selected: Boolean = false,
        outlined: Boolean = true,
    ) {
        view.background = states(selected, outlined)
        view.elevation = 0f
        view.stateListAnimator = null
        view.isSelected = selected
        if (view is TextView) {
            view.setTextColor(
                ColorStateList(
                    arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf(android.R.attr.state_pressed), intArrayOf()),
                    intArrayOf(secondary, paper, primary),
                ),
            )
        }
    }

    fun button(
        label: String,
        selected: Boolean = false,
        click: () -> Unit,
    ): Button =
        NativeUi.button(context, label, ink, paper, click).apply {
            textSize = 16f
            minimumHeight = dp(56)
            minHeight = dp(56)
            maxLines = Int.MAX_VALUE
            setPadding(dp(12), dp(8), dp(12), dp(8))
            decorate(this, selected)
        }

    fun card(
        title: String? = null,
        emphatic: Boolean = false,
    ): LinearLayout =
        column().apply {
            setPadding(dp(20), dp(16), dp(20), dp(16))
            if (emphatic) {
                val outer = shape(paper, primary, 2)
                val inner = shape(paper, hairline, 1)
                val inset = dp(3)
                background =
                    android.graphics.drawable.LayerDrawable(arrayOf(outer, inner)).apply {
                        setLayerInset(1, inset, inset, inset, inset)
                    }
            } else {
                background = shape(paper, primary, 1)
            }
            layoutParams = ViewGroup.MarginLayoutParams(-1, -2).apply { bottomMargin = dp(20) }
            if (title != null) addView(heading(title))
        }

    fun settingRow(
        label: String,
        summary: String,
        badgeState: String = "",
        quickToggle: (() -> Unit)? = null,
        showBottomRule: Boolean = true,
        click: () -> Unit,
    ): View =
        ScopedSettingRow(context, hairline, showBottomRule).apply {
            minimumHeight = dp(56)
            setPadding(dp(8), dp(10), dp(8), dp(10))
            addView(text(label, 15.5f, true))
            val isOn = badgeState == "on"
            val isOff = badgeState == "off"
            val displaySummary =
                when {
                    isOn -> "● " + summary.ifBlank { "—" }
                    isOff -> "○ " + summary.ifBlank { "—" }
                    else -> summary.ifBlank { "—" } + " ›"
                }
            val valueView =
                note(displaySummary).apply {
                    typeface = NativeUi.monoTypeface(isOn)
                    fontFeatureSettings = "tnum"
                    if (isOn || isOff) {
                        setPadding(dp(10), dp(5), dp(10), dp(5))
                        val pillDrawable =
                            if (isOn) {
                                shape(primary, primary, 1)
                            } else {
                                shape(paper, secondary, 1)
                            }
                        background =
                            android.graphics.drawable.LayerDrawable(arrayOf(pillDrawable)).apply {
                                setLayerInset(0, 0, dp(4), 0, dp(4))
                            }
                    } else {
                        setPadding(dp(8), dp(6), dp(4), dp(6))
                        background = null
                    }
                    if (quickToggle != null) {
                        isClickable = true
                        isFocusable = true
                        minimumHeight = dp(48)
                        minHeight = dp(48)
                        gravity = Gravity.CENTER_VERTICAL
                        setOnClickListener { quickToggle() }
                    }
                }
            addView(valueView)
            for (i in 0 until childCount) {
                (getChildAt(i) as? TextView)?.apply {
                    isDuplicateParentStateEnabled = i == 0 || quickToggle == null
                    setTextColor(
                        ColorStateList(
                            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf(android.R.attr.state_pressed), intArrayOf()),
                            intArrayOf(
                                secondary,
                                paper,
                                when {
                                    i == 0 -> primary
                                    isOn -> paper
                                    else -> secondary
                                },
                            ),
                        ),
                    )
                }
            }
            isClickable = true
            isFocusable = true
            contentDescription = "$label: $summary"
            decorate(this, outlined = false)
            setOnClickListener { click() }
        }

    private class ScopedSettingRow(
        context: Context,
        private val ruleColor: Int,
        private val showBottomRule: Boolean = true,
    ) : LinearLayout(context) {
        private val rulePaint = android.graphics.Paint().apply { color = ruleColor }

        init {
            setWillNotDraw(false)
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            if (showBottomRule) {
                val h = NativeUi.dp(context, 1).toFloat()
                canvas.drawRect(0f, height - h, width.toFloat(), height.toFloat(), rulePaint)
            }
        }

        override fun onMeasure(
            widthMeasureSpec: Int,
            heightMeasureSpec: Int,
        ) {
            val width = MeasureSpec.getSize(widthMeasureSpec)
            val stacked = width < NativeUi.dp(context, (480 * resources.configuration.fontScale).toInt())
            orientation = if (stacked) VERTICAL else HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            if (childCount == 2) {
                getChildAt(0).layoutParams = if (stacked) LayoutParams(-1, -2) else LayoutParams(0, -2, 1f)
                getChildAt(1).layoutParams = LayoutParams(if (stacked) -1 else -2, -2)
                (getChildAt(1) as TextView).maxWidth = if (stacked) Int.MAX_VALUE else width / 2
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }
}

internal class NativeSettingsUiState {
    var requested: String? = null
    var group = "general"
    var directory = true
    val positions = mutableMapOf<String, Int>()
}

internal class NativeSettingsPageLayout(
    context: Context,
    private val navigation: View,
    private val content: View,
) : ViewGroup(context) {
    var directory: Boolean = true
        set(value) {
            field = value
            requestLayout()
        }
    var wide: Boolean = false
        private set
    var onWideChanged: ((Boolean) -> Unit)? = null

    private val dividerPaint =
        android.graphics.Paint().apply {
            val bg =
                (background as? android.graphics.drawable.ColorDrawable)?.color
                    ?: android.graphics.Color.WHITE
            color = NativeUi.divider(bg)
        }

    init {
        setWillNotDraw(false)
        addView(navigation)
        addView(content)
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        super.onDraw(canvas)
        if (wide && navigation.visibility == View.VISIBLE && content.visibility == View.VISIBLE) {
            val x = (navigation.measuredWidth + NativeUi.dp(context, 12)).toFloat()
            val w = NativeUi.dp(context, 1).toFloat().coerceAtLeast(1f)
            canvas.drawRect(x, 0f, x + w, height.toFloat(), dividerPaint)
        }
    }

    fun scrollActive(direction: Int): Boolean {
        val activeScroll = (if (directory && !wide) navigation else content) as? ScrollView ?: return false
        return NativeUi.stepScroll(activeScroll, direction)
    }

    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height =
            if (MeasureSpec.getMode(heightMeasureSpec) ==
                MeasureSpec.UNSPECIFIED
            ) {
                resources.displayMetrics.heightPixels
            } else {
                MeasureSpec.getSize(heightMeasureSpec)
            }
        // Lowered to 640dp (D4) so 10.3" E-Ink tablets show persistent two-pane navigation.
        wide = width >= NativeUi.dp(context, 640)
        onWideChanged?.invoke(wide)
        navigation.visibility = if (wide || directory) View.VISIBLE else View.GONE
        content.visibility = if (wide || !directory) View.VISIBLE else View.GONE
        val navWidth = if (wide) NativeUi.dp(context, 232) else width
        if (navigation.visibility ==
            View.VISIBLE
        ) {
            navigation.measure(
                MeasureSpec.makeMeasureSpec(navWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
            )
        }
        val contentWidth = if (wide) (width - navWidth - NativeUi.dp(context, 24)).coerceAtLeast(0) else width
        if (content.visibility ==
            View.VISIBLE
        ) {
            content.measure(
                MeasureSpec.makeMeasureSpec(contentWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
            )
        }
        setMeasuredDimension(width, height)
    }

    override fun onLayout(
        changed: Boolean,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
    ) {
        if (navigation.visibility == View.VISIBLE) navigation.layout(0, 0, navigation.measuredWidth, height)
        if (content.visibility == View.VISIBLE) {
            val x = if (wide) navigation.measuredWidth + NativeUi.dp(context, 24) else 0
            content.layout(x, 0, width, height)
        }
    }
}

internal class NativeStatsSettingsDialog(
    activity: Activity,
    title: String,
    content: View,
    ui: NativeStatsSettingsUi,
    captions: List<Pair<Int, String>>,
) : AlertDialog(activity) {
    private val paper = ui.paper
    private val borderInk = ui.primary
    private val borderWidthPx = ui.dp(2)
    private val bodyScroll: ScrollView
    private val dismissHooks = mutableListOf<() -> Unit>()
    private var externalDismissListener: android.content.DialogInterface.OnDismissListener? = null
    private val actions =
        captions.associate { (which, caption) ->
            which to
                (
                    if (which == BUTTON_POSITIVE && captions.size > 1) {
                        NativeUi.primaryButton(activity, caption, ui.primary, ui.paper) { dismiss() }
                    } else {
                        NativeUi.outlinedActionButton(activity, caption, ui.primary, ui.paper) {
                            if (which == BUTTON_NEGATIVE) dismiss()
                        }
                    }
                ).apply {
                    id =
                        when (which) {
                            BUTTON_POSITIVE -> android.R.id.button1
                            BUTTON_NEGATIVE -> android.R.id.button2
                            else -> android.R.id.button3
                        }
                }
        }

    init {
        bodyScroll =
            NativeUi.configureEinkScroll(
                ScrollView(activity).apply {
                    isFillViewport = false
                    addView(
                        ui.column().apply {
                            setPadding(ui.dp(18), ui.dp(12), ui.dp(18), ui.dp(12))
                            addView(ui.heading(title))
                            addView(
                                View(activity).apply {
                                    setBackgroundColor(ui.hairline)
                                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                                },
                                LinearLayout.LayoutParams(-1, ui.dp(1)).apply {
                                    topMargin = ui.dp(4)
                                    bottomMargin = ui.dp(12)
                                },
                            )
                            addView(content)
                        },
                    )
                },
            )
        val footer =
            NativeActionFlow(activity).apply {
                val fill = GradientDrawable().apply { setColor(ui.paper) }
                val topRule = GradientDrawable().apply { setColor(ui.hairline) }
                this.background =
                    android.graphics.drawable.LayerDrawable(arrayOf(fill, topRule)).apply {
                        setLayerHeight(1, ui.dp(1))
                        setLayerGravity(1, Gravity.TOP)
                    }
                setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10))
                actions.values.forEach { addView(it) }
            }
        setView(BoundedDialogContent(activity, bodyScroll, footer))
        setCanceledOnTouchOutside(false)
        super.setOnDismissListener {
            externalDismissListener?.onDismiss(this)
            dismissHooks.toList().forEach { it() }
            NativeUi.onDialogDismissRepaint()
        }
    }

    override fun setOnDismissListener(listener: android.content.DialogInterface.OnDismissListener?) {
        externalDismissListener = listener
    }

    fun addOnDismiss(hook: () -> Unit) {
        dismissHooks.add(hook)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (currentFocus is android.widget.EditText) return super.dispatchKeyEvent(event)
        val volPref =
            context.getSharedPreferences("pagewise_native_ui", Context.MODE_PRIVATE).getBoolean("volume_keys_paging", true)
        val audioActive =
            NativeUi.isSpeechActive() ||
                ((context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager)?.isMusicActive == true)
        val volAllowed = !audioActive && volPref
        val direction =
            when (event.keyCode) {
                KeyEvent.KEYCODE_PAGE_DOWN -> View.FOCUS_DOWN
                KeyEvent.KEYCODE_PAGE_UP -> View.FOCUS_UP
                KeyEvent.KEYCODE_VOLUME_DOWN -> if (volAllowed) View.FOCUS_DOWN else return super.dispatchKeyEvent(event)
                KeyEvent.KEYCODE_VOLUME_UP -> if (volAllowed) View.FOCUS_UP else return super.dispatchKeyEvent(event)
                else -> return super.dispatchKeyEvent(event)
            }
        if (event.action == KeyEvent.ACTION_DOWN) {
            NativeUi.stepScroll(bodyScroll, direction)
        }
        return true
    }

    override fun getButton(whichButton: Int): Button? = actions[whichButton] ?: super.getButton(whichButton)

    override fun onStart() {
        super.onStart()
        window?.setWindowAnimations(0)
        window?.setDimAmount(0f)
        window?.setBackgroundDrawable(
            android.graphics.drawable.GradientDrawable().apply {
                setColor(paper)
                setStroke(borderWidthPx, borderInk)
                cornerRadius = 0f
            },
        )
    }

    private class BoundedDialogContent(
        context: Context,
        private val body: View,
        private val footer: View,
    ) : ViewGroup(context) {
        init {
            addView(body)
            addView(footer)
        }

        override fun onMeasure(
            widthMeasureSpec: Int,
            heightMeasureSpec: Int,
        ) {
            val width = resolveSize(resources.displayMetrics.widthPixels, widthMeasureSpec)
            val limit =
                if (MeasureSpec.getMode(heightMeasureSpec) ==
                    MeasureSpec.UNSPECIFIED
                ) {
                    (resources.displayMetrics.heightPixels * .8f).toInt()
                } else {
                    MeasureSpec.getSize(heightMeasureSpec)
                }
            val childWidth = MeasureSpec.makeMeasureSpec((width - paddingLeft - paddingRight).coerceAtLeast(0), MeasureSpec.EXACTLY)
            val available = (limit - paddingTop - paddingBottom).coerceAtLeast(0)
            footer.measure(childWidth, MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST))
            body.measure(childWidth, MeasureSpec.makeMeasureSpec((available - footer.measuredHeight).coerceAtLeast(0), MeasureSpec.AT_MOST))
            setMeasuredDimension(
                width,
                resolveSize(body.measuredHeight + footer.measuredHeight + paddingTop + paddingBottom, heightMeasureSpec),
            )
        }

        override fun onLayout(
            changed: Boolean,
            left: Int,
            top: Int,
            right: Int,
            bottom: Int,
        ) {
            val footerTop = (height - paddingBottom - footer.measuredHeight).coerceAtLeast(paddingTop)
            body.layout(paddingLeft, paddingTop, width - paddingRight, minOf(paddingTop + body.measuredHeight, footerTop))
            footer.layout(paddingLeft, footerTop, width - paddingRight, footerTop + footer.measuredHeight)
        }
    }
}

internal class NativeStatsResponsive(
    context: Context,
    private val large: View,
    private val small: View,
    private val minWidthDp: Int,
) : ViewGroup(context) {
    init {
        addView(large)
        addView(small)
    }

    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val useLarge = width >= NativeUi.dp(context, (minWidthDp * resources.configuration.fontScale.coerceAtLeast(1f)).toInt())
        large.visibility = if (useLarge) View.VISIBLE else View.GONE
        small.visibility = if (useLarge) View.GONE else View.VISIBLE
        val active = if (useLarge) large else small
        active.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightMeasureSpec)
        setMeasuredDimension(width, active.measuredHeight)
    }

    override fun onLayout(
        changed: Boolean,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
    ) {
        val active = if (large.visibility == View.VISIBLE) large else small
        active.layout(0, 0, width, active.measuredHeight)
    }
}

internal class NativeStatsOverviewLayout(
    context: Context,
) : ViewGroup(context) {
    private var wide = false
    private val gap get() = NativeUi.dp(context, 24)

    init {
        clipToPadding = false
    }

    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        wide = width >= NativeUi.dp(context, (912 * resources.configuration.fontScale.coerceAtLeast(1f)).toInt())
        val primaryWidth = if (wide) (width - gap) * 2 / 3 else width
        for (i in 0 until childCount) {
            getChildAt(i).measure(
                MeasureSpec.makeMeasureSpec(
                    if (wide &&
                        i > 0
                    ) {
                        width - primaryWidth - gap
                    } else {
                        primaryWidth
                    },
                    MeasureSpec.EXACTLY,
                ),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
            )
        }
        val total =
            if (wide) {
                maxOf(getChildAt(0)?.measuredHeight ?: 0, (1 until childCount).sumOf { getChildAt(it).measuredHeight + gap })
            } else {
                (
                    0 until
                        childCount
                ).sumOf { getChildAt(it).measuredHeight + gap }
            }
        setMeasuredDimension(width, total)
    }

    override fun onLayout(
        changed: Boolean,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
    ) {
        var y = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (wide && i == 0) {
                child.layout(0, 0, child.measuredWidth, child.measuredHeight)
            } else {
                val x = if (wide) getChildAt(0).measuredWidth + gap else 0
                child.layout(x, y, x + child.measuredWidth, y + child.measuredHeight)
                y += child.measuredHeight + gap
            }
        }
    }
}

internal class NativeStatsGoalRule(
    context: Context,
    private val ui: NativeStatsSettingsUi,
    ratio: Double,
) : View(context) {
    private val fraction = ratio.also { if (!it.isFinite()) throw org.json.JSONException("invalid_goal_ratio") }.coerceIn(0.0, 1.0)
    private val paint = android.graphics.Paint()

    override fun onDraw(canvas: android.graphics.Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val stroke = ui.dp(1).toFloat().coerceAtLeast(1f)
        paint.style = android.graphics.Paint.Style.FILL
        paint.color = ui.sunkenSurface
        canvas.drawRect(0f, 0f, w, h, paint)
        if (fraction > 0.0) {
            paint.color = ui.primary
            canvas.drawRect(0f, 0f, (w * fraction).toFloat(), h, paint)
        }
        paint.color = ui.hairline
        paint.strokeWidth = stroke
        for (q in intArrayOf(25, 50, 75)) {
            val x = w * (q / 100f)
            canvas.drawLine(x, 0f, x, h, paint)
        }
        paint.style = android.graphics.Paint.Style.STROKE
        paint.color = ui.primary
        paint.strokeWidth = stroke
        val half = stroke / 2f
        canvas.drawRect(half, half, w - half, h - half, paint)
    }
}
