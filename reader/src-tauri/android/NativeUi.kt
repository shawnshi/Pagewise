package io.pagewise.reader

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Monochrome UI primitives; business state and persistence remain with their existing owners. */
internal object NativeUi {
    internal var isSpeechActive: () -> Boolean = { false }
    internal var onDialogDismissRepaint: () -> Unit = {}

    private val coverBitmapCache =
        object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
            override fun sizeOf(
                key: String,
                value: Bitmap,
            ): Int = value.allocationByteCount.coerceAtLeast(1)
        }

    fun cachedCoverBitmap(path: String): Bitmap? =
        if (path.isBlank()) null else coverBitmapCache.get(path)?.takeIf { !it.isRecycled }

    fun putCachedCoverBitmap(
        path: String,
        bitmap: Bitmap,
    ) {
        if (path.isNotBlank() && !bitmap.isRecycled) {
            coverBitmapCache.put(path, bitmap)
        }
    }

    fun configureEinkScroll(scroll: ScrollView): ScrollView =
        scroll.apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalFadingEdgeEnabled = false
            isSmoothScrollingEnabled = false
        }

    fun configureEinkHorizontalScroll(scroll: HorizontalScrollView): HorizontalScrollView =
        scroll.apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            isHorizontalFadingEdgeEnabled = false
            isSmoothScrollingEnabled = false
        }

    fun stepScroll(
        scroll: ScrollView,
        direction: Int,
    ): Boolean {
        val dir = if (direction == View.FOCUS_UP || direction < 0) -1 else 1
        val child = scroll.getChildAt(0) ?: return false
        val viewportH = (scroll.height - scroll.paddingTop - scroll.paddingBottom).coerceAtLeast(0)
        val maxY = (child.height - viewportH).coerceAtLeast(0)
        val curY = scroll.scrollY
        if ((dir > 0 && curY >= maxY) || (dir < 0 && curY <= 0)) return false
        val overlap = dp(scroll.context, 48)
        val step = (viewportH - overlap).coerceAtLeast(dp(scroll.context, 120))
        scroll.scrollBy(0, dir * step)
        return true
    }

    fun dp(
        context: Context,
        value: Int,
    ) = (value * context.resources.displayMetrics.density + 0.5f).toInt()

    fun surface(background: Int) = nativeEinkPalette(background).background

    fun mutedSurface(background: Int) = nativeEinkPalette(background).surface

    fun border(background: Int) = nativeEinkPalette(background).outline

    fun divider(background: Int) = nativeEinkPalette(background).divider

    fun secondary(background: Int) = nativeEinkPalette(background).secondary

    fun disabled(background: Int) = nativeEinkPalette(background).disabled

    fun activeSubtle(background: Int) = nativeEinkPalette(background).highlight

    fun editorialTypeface(bold: Boolean = true): Typeface =
        Typeface.create(Typeface.SERIF, if (bold) Typeface.BOLD else Typeface.NORMAL)

    fun monoTypeface(bold: Boolean = false): Typeface =
        Typeface.create(Typeface.MONOSPACE, if (bold) Typeface.BOLD else Typeface.NORMAL)

    fun shape(
        context: Context,
        background: Int,
        outlined: Boolean = true,
    ): GradientDrawable =
        GradientDrawable().apply {
            setColor(surface(background))
            if (outlined) setStroke(dp(context, 1), border(background))
            cornerRadius = 0f
        }

    fun hairlineShape(
        context: Context,
        background: Int,
        sunken: Boolean = false,
    ): GradientDrawable =
        GradientDrawable().apply {
            setColor(if (sunken) mutedSurface(background) else surface(background))
            setStroke(dp(context, 1), divider(background))
            cornerRadius = 0f
        }

    private fun actionable(
        context: Context,
        background: Int,
        selected: Boolean = false,
        outlined: Boolean = true,
    ): StateListDrawable {
        val ink = if (Color.red(background) > 128) Color.BLACK else Color.WHITE
        return StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_pressed),
                GradientDrawable().apply {
                    setColor(ink)
                    setStroke(dp(context, 2), ink)
                    cornerRadius = 0f
                },
            )
            addState(intArrayOf(android.R.attr.state_focused), shape(context, background).apply { setStroke(dp(context, 2), ink) })
            addState(intArrayOf(), shape(context, background, outlined).apply { if (selected) setColor(activeSubtle(background)) })
        }
    }

    fun button(
        context: Context,
        value: String,
        ink: Int,
        background: Int,
        click: () -> Unit,
    ): Button =
        Button(context).apply {
            text = value
            contentDescription = value
            textSize = 14f
            isAllCaps = false
            stateListAnimator = null
            elevation = 0f
            includeFontPadding = true
            minWidth = dp(context, 48)
            minimumWidth = dp(context, 48)
            minHeight = dp(context, 48)
            minimumHeight = dp(context, 48)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(
                android.content.res.ColorStateList(
                    arrayOf(
                        intArrayOf(-android.R.attr.state_enabled),
                        intArrayOf(android.R.attr.state_pressed),
                        intArrayOf(),
                    ),
                    intArrayOf(disabled(background), surface(background), ink),
                ),
            )
            this.background = actionable(context, background)
            setPadding(dp(context, 12), dp(context, 6), dp(context, 12), dp(context, 6))
            setOnTouchListener { v, event ->
                if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
                    (v.context as? MainActivity)?.pulseViewDirtyRect(v, "du")
                }
                false
            }
            setOnClickListener { click() }
        }

    fun glyph(
        context: Context,
        kind: String,
        ink: Int,
        size: Int = 20,
    ): Drawable =
        NativeUiIcon(context, kind, ink).apply {
            setBounds(0, 0, dp(context, size), dp(context, size))
        }

    fun iconTextButton(
        context: Context,
        label: String,
        kind: String,
        ink: Int,
        background: Int,
        click: () -> Unit,
    ): Button =
        button(context, label, ink, background, click).apply {
            val icon =
                NativeUiIcon(context, kind, ink, pressedInk = surface(background)).apply {
                    setBounds(0, 0, dp(context, 18), dp(context, 18))
                }
            setCompoundDrawablesRelative(icon, null, null, null)
            compoundDrawablePadding = dp(context, 6)
        }

    fun primaryButton(
        context: Context,
        label: String,
        ink: Int,
        background: Int,
        click: () -> Unit,
    ): Button =
        button(context, label, surface(background), background, click).apply {
            setTextColor(
                android.content.res.ColorStateList(
                    arrayOf(
                        intArrayOf(-android.R.attr.state_enabled),
                        intArrayOf(android.R.attr.state_pressed),
                        intArrayOf(),
                    ),
                    intArrayOf(disabled(background), ink, surface(background)),
                ),
            )
            val fill =
                GradientDrawable().apply {
                    setColor(ink)
                    cornerRadius = 0f
                }
            this.background =
                StateListDrawable().apply {
                    addState(intArrayOf(-android.R.attr.state_enabled), shape(context, background))
                    addState(
                        intArrayOf(android.R.attr.state_pressed),
                        GradientDrawable().apply {
                            setColor(surface(background))
                            setStroke(dp(context, 2), ink)
                            cornerRadius = 0f
                        },
                    )
                    addState(
                        intArrayOf(android.R.attr.state_focused),
                        fill.constantState!!.newDrawable().mutate().apply {
                            (this as GradientDrawable).setStroke(dp(context, 2), surface(background))
                        },
                    )
                    addState(intArrayOf(), fill)
                }
        }

    fun subtleButton(
        context: Context,
        label: String,
        ink: Int,
        background: Int,
        click: () -> Unit,
    ): Button =
        button(context, label, ink, background, click).apply {
            this.background =
                StateListDrawable().apply {
                    addState(intArrayOf(-android.R.attr.state_enabled), shape(context, background))
                    addState(
                        intArrayOf(android.R.attr.state_pressed),
                        GradientDrawable().apply {
                            setColor(ink)
                            setStroke(dp(context, 2), ink)
                            cornerRadius = 0f
                        },
                    )
                    addState(
                        intArrayOf(android.R.attr.state_focused),
                        GradientDrawable().apply {
                            setColor(mutedSurface(background))
                            setStroke(dp(context, 2), ink)
                            cornerRadius = 0f
                        },
                    )
                    addState(intArrayOf(), hairlineShape(context, background, sunken = true))
                }
        }

    fun outlinedActionButton(
        context: Context,
        label: String,
        ink: Int,
        background: Int,
        click: () -> Unit,
    ): Button =
        button(context, label, ink, background, click).apply {
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            minHeight = dp(context, 48)
            minimumHeight = dp(context, 48)
            minWidth = dp(context, 64)
            minimumWidth = dp(context, 64)
            setPadding(dp(context, 14), dp(context, 6), dp(context, 14), dp(context, 6))
            val normal =
                android.graphics.drawable.LayerDrawable(arrayOf(shape(context, background, outlined = true))).apply {
                    setLayerInset(0, 0, dp(context, 4), 0, dp(context, 4))
                }
            val focused =
                android.graphics.drawable.LayerDrawable(
                    arrayOf(shape(context, background).apply { setStroke(dp(context, 2), ink) }),
                ).apply {
                    setLayerInset(0, 0, dp(context, 4), 0, dp(context, 4))
                }
            val pressed =
                android.graphics.drawable.LayerDrawable(
                    arrayOf(
                        GradientDrawable().apply {
                            setColor(ink)
                            setStroke(dp(context, 2), ink)
                            cornerRadius = 0f
                        },
                    ),
                ).apply {
                    setLayerInset(0, 0, dp(context, 4), 0, dp(context, 4))
                }
            val disabledDrawable =
                android.graphics.drawable.LayerDrawable(arrayOf(hairlineShape(context, background, false))).apply {
                    setLayerInset(0, 0, dp(context, 4), 0, dp(context, 4))
                }
            this.background =
                StateListDrawable().apply {
                    addState(intArrayOf(-android.R.attr.state_enabled), disabledDrawable)
                    addState(intArrayOf(android.R.attr.state_pressed), pressed)
                    addState(intArrayOf(android.R.attr.state_focused), focused)
                    addState(intArrayOf(), normal)
                }
        }

    fun railSeparator(
        context: Context,
        background: Int,
        heightDp: Int = 16,
    ): View =
        View(context).apply {
            setBackgroundColor(divider(background))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams =
                LinearLayout.LayoutParams(dp(context, 1), dp(context, heightDp)).apply {
                    marginStart = dp(context, 6)
                    marginEnd = dp(context, 6)
                }
        }

    fun bottomRuleBackground(
        context: Context,
        background: Int,
        ruleColor: Int = divider(background),
        ruleHeightDp: Int = 1,
    ): Drawable {
        val fill = shape(context, background, false).apply { cornerRadius = 0f }
        val rule = GradientDrawable().apply { setColor(ruleColor) }
        return android.graphics.drawable.LayerDrawable(arrayOf(fill, rule)).apply {
            setLayerHeight(1, dp(context, ruleHeightDp))
            setLayerGravity(1, Gravity.BOTTOM)
        }
    }

    fun editorialSearchBackground(
        context: Context,
        background: Int,
    ): Drawable = bottomRuleBackground(context, background, border(background), 1)

    fun bookRowBackground(
        context: Context,
        background: Int,
        @Suppress("UNUSED_PARAMETER")
        reading: Boolean,
    ): Drawable {
        val fill = shape(context, background, false).apply { cornerRadius = 0f }
        val line = GradientDrawable().apply { setColor(divider(background)) }
        val normal =
            android.graphics.drawable.LayerDrawable(arrayOf(fill, line)).apply {
                setLayerHeight(1, dp(context, 1))
                setLayerGravity(1, Gravity.BOTTOM)
            }
        return StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_pressed),
                shape(context, background, false).apply { setColor(mutedSurface(background)) },
            )
            addState(
                intArrayOf(android.R.attr.state_focused),
                shape(context, background).apply {
                    setStroke(
                        dp(context, 2),
                        if (Color.red(background) > 128) Color.BLACK else Color.WHITE,
                    )
                },
            )
            addState(
                intArrayOf(android.R.attr.state_selected),
                shape(context, background).apply {
                    setStroke(
                        dp(context, 2),
                        if (Color.red(background) > 128) Color.BLACK else Color.WHITE,
                    )
                },
            )
            addState(intArrayOf(), normal)
        }
    }

    fun iconButton(
        context: Context,
        label: String,
        kind: String,
        ink: Int,
        background: Int,
        click: () -> Unit,
    ): ImageButton =
        ImageButton(context).apply {
            contentDescription = label
            stateListAnimator = null
            elevation = 0f
            scaleType = ImageView.ScaleType.FIT_XY
            setImageDrawable(NativeUiIcon(context, kind, ink, pressedInk = surface(background)))
            this.background = actionable(context, background, outlined = false)
            setPadding(dp(context, 12), dp(context, 12), dp(context, 12), dp(context, 12))
            minimumWidth = dp(context, 48)
            minimumHeight = dp(context, 48)
            layoutParams = LinearLayout.LayoutParams(dp(context, 48), dp(context, 48))
            setOnTouchListener { v, event ->
                if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
                    (v.context as? MainActivity)?.pulseViewDirtyRect(v, "du")
                }
                false
            }
            setOnClickListener { click() }
        }

    fun navigationItem(
        context: Context,
        label: String,
        page: String,
        selected: Boolean,
        ink: Int,
        background: Int,
        click: () -> Unit,
    ): View =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            minimumHeight = dp(context, 60)
            setPadding(dp(context, 4), dp(context, 4), dp(context, 4), dp(context, 6))
            val pressState =
                StateListDrawable().apply {
                    addState(
                        intArrayOf(android.R.attr.state_pressed),
                        GradientDrawable().apply {
                            setColor(ink)
                            cornerRadius = 0f
                        },
                    )
                    addState(
                        intArrayOf(android.R.attr.state_focused),
                        GradientDrawable().apply {
                            setColor(surface(background))
                            setStroke(dp(context, 2), ink)
                            cornerRadius = 0f
                        },
                    )
                    addState(intArrayOf(), GradientDrawable().apply { setColor(Color.TRANSPARENT) })
                }
            this.background = pressState
            contentDescription = label
            isSelected = selected
            isFocusable = true
            isClickable = true
            accessibilityDelegate =
                object : View.AccessibilityDelegate() {
                    override fun onInitializeAccessibilityNodeInfo(
                        host: View,
                        info: android.view.accessibility.AccessibilityNodeInfo,
                    ) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.className = Button::class.java.name
                    }
                }
            val currentColor = if (selected) ink else secondary(background)
            addView(
                View(context).apply {
                    setBackgroundColor(ink)
                    visibility = if (selected) View.VISIBLE else View.INVISIBLE
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(dp(context, 28), dp(context, 2)).apply { bottomMargin = dp(context, 4) },
            )
            addView(
                ImageView(context).apply {
                    scaleType = ImageView.ScaleType.FIT_XY
                    isDuplicateParentStateEnabled = true
                    setImageDrawable(
                        NativeUiIcon(
                            context,
                            if (page == "annotations") "notes" else page,
                            currentColor,
                            selected,
                            pressedInk = surface(background),
                        ),
                    )
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(dp(context, 26), dp(context, 26)),
            )
            addView(
                TextView(context).apply {
                    text = label
                    textSize = 12.5f
                    gravity = Gravity.CENTER
                    setLineSpacing(0f, 1.25f)
                    isDuplicateParentStateEnabled = true
                    setTextColor(
                        android.content.res.ColorStateList(
                            arrayOf(intArrayOf(android.R.attr.state_pressed), intArrayOf()),
                            intArrayOf(surface(background), currentColor),
                        ),
                    )
                    setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
            setOnTouchListener { v, event ->
                if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
                    (v.context as? MainActivity)?.pulseViewDirtyRect(v, "du")
                }
                false
            }
            setOnClickListener { click() }
        }

    fun card(
        context: Context,
        background: Int,
        padding: Int = 16,
    ): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            this.background = shape(context, background)
            setPadding(dp(context, padding), dp(context, padding), dp(context, padding), dp(context, padding))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(context, 14) }
        }

    /** Ex Libris Double-Rule Archival Card: 2dp outer border + 3dp paper margin + 1dp inner hairline frame. */
    fun exLibrisCard(
        context: Context,
        background: Int,
        headerLabel: String = "",
        badgeLabel: String = "",
        padding: Int = 16,
    ): LinearLayout {
        val outer =
            GradientDrawable().apply {
                setColor(surface(background))
                setStroke(dp(context, 2), border(background))
                cornerRadius = 0f
            }
        val inner =
            GradientDrawable().apply {
                setColor(surface(background))
                setStroke(dp(context, 1), divider(background))
                cornerRadius = 0f
            }
        val inset = dp(context, 3)
        val framed =
            android.graphics.drawable.LayerDrawable(arrayOf(outer, inner)).apply {
                setLayerInset(1, inset, inset, inset, inset)
            }
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            this.background = framed
            val p = dp(context, padding)
            setPadding(p, dp(context, 12), p, p)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(context, 16) }
            if (headerLabel.isNotEmpty() || badgeLabel.isNotEmpty()) {
                addView(
                    LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, 0, 0, dp(context, 8))
                        addView(
                            TextView(context).apply {
                                text = headerLabel
                                textSize = 12f
                                typeface = monoTypeface(true)
                                fontFeatureSettings = "tnum"
                                setTextColor(secondary(background))
                                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                            },
                            LinearLayout.LayoutParams(0, -2, 1f),
                        )
                        if (badgeLabel.isNotEmpty()) {
                            addView(
                                TextView(context).apply {
                                    text = badgeLabel
                                    textSize = 12f
                                    typeface = monoTypeface(true)
                                    fontFeatureSettings = "tnum"
                                    setTextColor(border(background))
                                    this.background = shape(context, background)
                                    setPadding(dp(context, 6), dp(context, 2), dp(context, 6), dp(context, 2))
                                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                                },
                            )
                        }
                    },
                )
                addView(
                    View(context).apply {
                        setBackgroundColor(divider(background))
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    LinearLayout.LayoutParams(-1, dp(context, 1)).apply { bottomMargin = dp(context, 10) },
                )
            }
        }
    }

    /** Page-stack fore-edge progress gauge with 25% / 50% / 75% tick marks and tabular percentage. */
    fun foreEdgeProgressBar(
        context: Context,
        percent: Int,
        ink: Int,
        background: Int,
        barWidthDp: Int = 108,
    ): View {
        val clamped = percent.coerceIn(0, 100)
        return object : View(context) {
            private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)

            init {
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                layoutParams = LinearLayout.LayoutParams(dp(context, barWidthDp), dp(context, 8))
            }

            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val w = width.toFloat()
                val h = height.toFloat()
                val stroke = dp(context, 1).toFloat().coerceAtLeast(1f)
                paint.style = android.graphics.Paint.Style.FILL
                paint.color = mutedSurface(background)
                canvas.drawRect(0f, 0f, w, h, paint)
                if (clamped > 0) {
                    paint.color = ink
                    canvas.drawRect(0f, 0f, w * (clamped / 100f), h, paint)
                }
                paint.color = divider(background)
                paint.strokeWidth = stroke
                for (q in intArrayOf(25, 50, 75)) {
                    val x = w * (q / 100f)
                    canvas.drawLine(x, 0f, x, h, paint)
                }
                paint.style = android.graphics.Paint.Style.STROKE
                paint.color = border(background)
                paint.strokeWidth = stroke
                val half = stroke / 2f
                canvas.drawRect(half, half, w - half, h - half, paint)
            }
        }
    }

    /** Printer's ornament / colophon tailpiece at the end of a catalog page. */
    fun colophonTailpiece(
        context: Context,
        caption: String,
        background: Int,
    ): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(context, 14), 0, dp(context, 8))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            addView(
                TextView(context).apply {
                    text = "──────  ◇  ──────"
                    textSize = 12f
                    typeface = monoTypeface(false)
                    setTextColor(disabled(background))
                    gravity = Gravity.CENTER
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
            )
            if (caption.isNotEmpty()) {
                addView(
                    TextView(context).apply {
                        text = caption
                        textSize = 12f
                        typeface = monoTypeface(false)
                        fontFeatureSettings = "tnum"
                        setTextColor(secondary(background))
                        gravity = Gravity.CENTER
                        setPadding(0, dp(context, 2), 0, 0)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                )
            }
        }

    fun styleTab(
        view: Button,
        selected: Boolean,
        ink: Int,
        background: Int,
    ) {
        val context = view.context
        view.isSelected = selected
        view.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        if (selected) {
            view.setTextColor(
                android.content.res.ColorStateList(
                    arrayOf(
                        intArrayOf(-android.R.attr.state_enabled),
                        intArrayOf(android.R.attr.state_pressed),
                        intArrayOf(),
                    ),
                    intArrayOf(disabled(background), ink, surface(background)),
                ),
            )
            view.background =
                StateListDrawable().apply {
                    addState(intArrayOf(-android.R.attr.state_enabled), shape(context, background))
                    addState(
                        intArrayOf(android.R.attr.state_pressed),
                        GradientDrawable().apply {
                            setColor(surface(background))
                            setStroke(dp(context, 2), ink)
                            cornerRadius = 0f
                        },
                    )
                    addState(
                        intArrayOf(android.R.attr.state_focused),
                        GradientDrawable().apply {
                            setColor(ink)
                            setStroke(dp(context, 2), surface(background))
                            cornerRadius = 0f
                        },
                    )
                    addState(
                        intArrayOf(),
                        GradientDrawable().apply {
                            setColor(ink)
                            cornerRadius = 0f
                        },
                    )
                }
        } else {
            view.setTextColor(
                android.content.res.ColorStateList(
                    arrayOf(
                        intArrayOf(-android.R.attr.state_enabled),
                        intArrayOf(android.R.attr.state_pressed),
                        intArrayOf(),
                    ),
                    intArrayOf(disabled(background), surface(background), secondary(background)),
                ),
            )
            view.background =
                StateListDrawable().apply {
                    addState(intArrayOf(-android.R.attr.state_enabled), shape(context, background))
                    addState(
                        intArrayOf(android.R.attr.state_pressed),
                        GradientDrawable().apply {
                            setColor(ink)
                            setStroke(dp(context, 2), ink)
                            cornerRadius = 0f
                        },
                    )
                    addState(
                        intArrayOf(android.R.attr.state_focused),
                        GradientDrawable().apply {
                            setColor(surface(background))
                            setStroke(dp(context, 2), ink)
                            cornerRadius = 0f
                        },
                    )
                    addState(intArrayOf(), hairlineShape(context, background, false))
                }
        }
    }

    fun styleEditorialTab(
        view: Button,
        selected: Boolean,
        ink: Int,
        background: Int,
    ) {
        val context = view.context
        view.isSelected = selected
        view.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        view.minWidth = dp(context, 48)
        view.minimumWidth = dp(context, 48)
        view.minHeight = dp(context, 48)
        view.minimumHeight = dp(context, 48)
        view.setPadding(dp(context, 10), dp(context, 8), dp(context, 10), dp(context, 10))
        view.setTextColor(
            android.content.res.ColorStateList(
                arrayOf(
                    intArrayOf(-android.R.attr.state_enabled),
                    intArrayOf(android.R.attr.state_pressed),
                    intArrayOf(),
                ),
                intArrayOf(disabled(background), ink, if (selected) ink else secondary(background)),
            ),
        )
        val baseDrawable: Drawable =
            if (selected) {
                val fill = GradientDrawable().apply { setColor(Color.TRANSPARENT) }
                val bar = GradientDrawable().apply { setColor(ink) }
                android.graphics.drawable.LayerDrawable(arrayOf(fill, bar)).apply {
                    setLayerHeight(1, dp(context, 3))
                    setLayerGravity(1, Gravity.BOTTOM)
                    setLayerInsetStart(1, dp(context, 6))
                    setLayerInsetEnd(1, dp(context, 6))
                }
            } else {
                android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            }
        view.background =
            StateListDrawable().apply {
                addState(
                    intArrayOf(android.R.attr.state_pressed),
                    GradientDrawable().apply { setColor(mutedSurface(background)) },
                )
                addState(
                    intArrayOf(android.R.attr.state_focused),
                    shape(context, background).apply { setStroke(dp(context, 2), ink) },
                )
                addState(intArrayOf(), baseDrawable)
            }
    }

    fun styleEditorialRailItem(
        view: Button,
        active: Boolean,
        ink: Int,
        background: Int,
    ) {
        val context = view.context
        view.isSelected = active
        view.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
        view.minWidth = dp(context, 48)
        view.minimumWidth = dp(context, 48)
        view.minHeight = dp(context, 48)
        view.minimumHeight = dp(context, 48)
        view.setPadding(dp(context, 10), dp(context, 6), dp(context, 10), dp(context, 6))
        if (active) {
            view.setTextColor(
                android.content.res.ColorStateList(
                    arrayOf(
                        intArrayOf(-android.R.attr.state_enabled),
                        intArrayOf(android.R.attr.state_pressed),
                        intArrayOf(),
                    ),
                    intArrayOf(disabled(background), ink, surface(background)),
                ),
            )
            val activePill =
                android.graphics.drawable.LayerDrawable(
                    arrayOf(
                        GradientDrawable().apply {
                            setColor(ink)
                            cornerRadius = 0f
                        },
                    ),
                ).apply {
                    setLayerInset(0, 0, dp(context, 5), 0, dp(context, 5))
                }
            val pressedBox =
                android.graphics.drawable.LayerDrawable(
                    arrayOf(
                        GradientDrawable().apply {
                            setColor(surface(background))
                            setStroke(dp(context, 2), ink)
                            cornerRadius = 0f
                        },
                    ),
                ).apply {
                    setLayerInset(0, 0, dp(context, 5), 0, dp(context, 5))
                }
            view.background =
                StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_pressed), pressedBox)
                    addState(intArrayOf(android.R.attr.state_focused), activePill)
                    addState(intArrayOf(), activePill)
                }
        } else {
            view.setTextColor(
                android.content.res.ColorStateList(
                    arrayOf(
                        intArrayOf(-android.R.attr.state_enabled),
                        intArrayOf(android.R.attr.state_pressed),
                        intArrayOf(),
                    ),
                    intArrayOf(disabled(background), ink, ink),
                ),
            )
            view.background =
                StateListDrawable().apply {
                    addState(
                        intArrayOf(android.R.attr.state_pressed),
                        GradientDrawable().apply { setColor(mutedSurface(background)) },
                    )
                    addState(
                        intArrayOf(android.R.attr.state_focused),
                        shape(context, background).apply { setStroke(dp(context, 2), ink) },
                    )
                    addState(intArrayOf(), android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
                }
        }
    }

    fun editorialSectionHeader(
        context: Context,
        title: String,
        ink: Int,
        background: Int,
        trailing: View? = null,
        topRule: Boolean = true,
    ): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            if (topRule) {
                addView(
                    View(context).apply {
                        setBackgroundColor(divider(background))
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    LinearLayout.LayoutParams(-1, dp(context, 1)).apply {
                        topMargin = dp(context, 14)
                        bottomMargin = dp(context, 12)
                    },
                )
            }
            addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, if (topRule) 0 else dp(context, 6), 0, dp(context, 8))
                    addView(
                        TextView(context).apply {
                            text = title
                            textSize = 17f
                            typeface = editorialTypeface(true)
                            setTextColor(ink)
                            if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
                        },
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                    )
                    if (trailing != null) {
                        addView(trailing)
                    }
                },
            )
        }

    fun editorialDetailPair(
        context: Context,
        keyLabel: String,
        valueText: String,
        ink: Int,
        background: Int,
    ): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(context, 4), dp(context, 8), dp(context, 6))
            addView(
                TextView(context).apply {
                    text = keyLabel
                    textSize = 11.5f
                    typeface = monoTypeface(false)
                    fontFeatureSettings = "tnum"
                    setTextColor(secondary(background))
                    setPadding(0, 0, 0, dp(context, 2))
                },
            )
            addView(
                TextView(context).apply {
                    text = valueText
                    textSize = 14.5f
                    fontFeatureSettings = "tnum"
                    setTextColor(ink)
                    setTextIsSelectable(true)
                    setLineSpacing(0f, 1.35f)
                },
            )
        }

    fun editorialBackButton(
        context: Context,
        label: String,
        ink: Int,
        background: Int,
        click: () -> Unit,
    ): Button =
        button(context, label, ink, background, click).apply {
            val icon =
                NativeUiIcon(context, "back", ink, pressedInk = surface(background)).apply {
                    setBounds(0, 0, dp(context, 18), dp(context, 18))
                }
            setCompoundDrawablesRelative(icon, null, null, null)
            compoundDrawablePadding = dp(context, 6)
            minHeight = dp(context, 48)
            minimumHeight = dp(context, 48)
            minWidth = dp(context, 48)
            minimumWidth = dp(context, 48)
            setPadding(dp(context, 4), dp(context, 6), dp(context, 10), dp(context, 6))
            this.background =
                StateListDrawable().apply {
                    addState(
                        intArrayOf(android.R.attr.state_pressed),
                        GradientDrawable().apply { setColor(ink) },
                    )
                    addState(
                        intArrayOf(android.R.attr.state_focused),
                        shape(context, background).apply { setStroke(dp(context, 2), ink) },
                    )
                    addState(intArrayOf(), android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
                }
        }

    fun section(
        context: Context,
        label: String,
        ink: Int,
    ): TextView =
        TextView(context).apply {
            text = label
            textSize = 17f
            typeface = editorialTypeface(true)
            setTextColor(ink)
            setPadding(0, dp(context, 16), 0, dp(context, 8))
        }

    fun pillBadge(
        context: Context,
        label: String,
        ink: Int,
        background: Int,
        emphasized: Boolean = false,
    ): TextView =
        TextView(context).apply {
            text = label
            textSize = 12f
            typeface = monoTypeface(emphasized)
            fontFeatureSettings = "tnum"
            setTextColor(if (emphasized) surface(background) else ink)
            this.background =
                GradientDrawable().apply {
                    setColor(if (emphasized) ink else mutedSurface(background))
                    setStroke(dp(context, 1), if (emphasized) ink else border(background))
                    cornerRadius = 0f
                }
            setPadding(dp(context, 8), dp(context, 3), dp(context, 8), dp(context, 3))
        }

    /** Static E-Ink wireframe skeleton (zero animation, fixed geometry to prevent layout jump). */
    fun wireframeSkeleton(
        context: Context,
        background: Int,
        ink: Int,
        statusText: String = "",
        rows: Int = 3,
    ): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(context, 4), 0, dp(context, 8))
            if (statusText.isNotEmpty()) {
                addView(
                    TextView(context).apply {
                        text = statusText
                        textSize = 13f
                        typeface = monoTypeface(false)
                        setTextColor(secondary(background))
                        setPadding(0, dp(context, 4), 0, dp(context, 8))
                    },
                )
            }
            repeat(rows.coerceIn(1, 6)) {
                addView(
                    LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        this.background = hairlineShape(context, background, sunken = false)
                        setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
                        layoutParams =
                            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                bottomMargin = dp(context, 8)
                            }
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        addView(
                            View(context).apply {
                                this.background = hairlineShape(context, background, sunken = true)
                                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                            },
                            LinearLayout.LayoutParams(dp(context, 42), dp(context, 56)).apply { marginEnd = dp(context, 12) },
                        )
                        addView(
                            LinearLayout(context).apply {
                                orientation = LinearLayout.VERTICAL
                                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                                addView(
                                    View(context).apply {
                                        setBackgroundColor(mutedSurface(background))
                                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                                    },
                                    LinearLayout.LayoutParams(dp(context, 180), dp(context, 14)).apply { bottomMargin = dp(context, 8) },
                                )
                                addView(
                                    View(context).apply {
                                        setBackgroundColor(divider(background))
                                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                                    },
                                    LinearLayout.LayoutParams(dp(context, 112), dp(context, 10)),
                                )
                            },
                            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                        )
                    },
                )
            }
        }

    fun settingRow(
        context: Context,
        label: String,
        value: String,
        ink: Int,
        background: Int,
        click: () -> Unit,
    ): View =
        NativeSettingRow(context).apply {
            val fill = shape(context, background, false)
            val rule = GradientDrawable().apply { setColor(divider(background)) }
            this.background =
                android.graphics.drawable.LayerDrawable(arrayOf(fill, rule)).apply {
                    setLayerHeight(1, dp(context, 1))
                    setLayerGravity(1, Gravity.BOTTOM)
                }
            setPadding(0, dp(context, 6), 0, dp(context, 6))
            addView(
                TextView(context).apply {
                    text = label
                    textSize = 15f
                    setTextColor(ink)
                    setPadding(0, dp(context, 8), dp(context, 12), dp(context, 8))
                },
            )
            addView(
                button(context, value.ifEmpty { "—" }, ink, background, click).apply {
                    contentDescription = "$label: $value"
                    typeface = monoTypeface(false)
                    fontFeatureSettings = "tnum"
                },
            )
        }

    fun settingToggleRow(
        context: Context,
        label: String,
        enabled: Boolean,
        value: String,
        ink: Int,
        background: Int,
        click: () -> Unit,
    ): View =
        NativeSettingRow(context).apply {
            val fill = shape(context, background, false)
            val rule = GradientDrawable().apply { setColor(divider(background)) }
            this.background =
                android.graphics.drawable.LayerDrawable(arrayOf(fill, rule)).apply {
                    setLayerHeight(1, dp(context, 1))
                    setLayerGravity(1, Gravity.BOTTOM)
                }
            setPadding(0, dp(context, 6), 0, dp(context, 6))
            addView(
                TextView(context).apply {
                    text = label
                    textSize = 15f
                    setTextColor(ink)
                    setPadding(0, dp(context, 8), dp(context, 12), dp(context, 8))
                },
            )
            val badgeText = (if (enabled) "● " else "○ ") + value.ifEmpty { "—" }
            val actionBtn =
                if (enabled) {
                    primaryButton(context, badgeText, ink, background, click)
                } else {
                    button(context, badgeText, ink, background, click)
                }
            addView(
                actionBtn.apply {
                    contentDescription = "$label: $value"
                    typeface = monoTypeface(enabled)
                    fontFeatureSettings = "tnum"
                },
            )
        }
}

internal class NativeContentColumn(
    context: Context,
) : LinearLayout(context) {
    var maxContentDp: Int = 1200
        set(value) {
            require(value > 0)
            field = value
            requestLayout()
        }

    init {
        orientation = VERTICAL
    }

    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        val width = nativeContentWidth(MeasureSpec.getSize(widthMeasureSpec), NativeUi.dp(context, maxContentDp))
        super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.getMode(widthMeasureSpec)), heightMeasureSpec)
    }
}

/** Existing page content and rail switch using measured width; neither child is recreated on resize. */
internal class NativeReferencePane(
    context: Context,
    private val collapseWidthDp: Int = 552,
) : LinearLayout(context) {
    private var stacked: Boolean? = null

    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        val stack =
            nativeStackForWidth(
                MeasureSpec.getSize(widthMeasureSpec),
                resources.displayMetrics.density,
                resources.configuration.fontScale,
                collapseWidthDp,
            )
        if (stacked != stack && childCount == 3) {
            stacked = stack
            orientation = if (stack) VERTICAL else HORIZONTAL
            gravity = Gravity.TOP
            getChildAt(0).visibility = if (stack) GONE else VISIBLE
            getChildAt(0).layoutParams =
                LayoutParams(NativeUi.dp(context, 200), LayoutParams.WRAP_CONTENT).apply { marginEnd = NativeUi.dp(context, 20) }
            getChildAt(1).visibility = if (stack) VISIBLE else GONE
            getChildAt(1).layoutParams =
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = NativeUi.dp(context, 10) }
            getChildAt(2).layoutParams =
                if (stack) {
                    LayoutParams(
                        LayoutParams.MATCH_PARENT,
                        LayoutParams.WRAP_CONTENT,
                    )
                } else {
                    LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
                }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

/** Buttons reflow; horizontal scrolling is reserved explicitly for tabs and category chips. */
internal class NativeActionFlow(
    context: Context,
) : ViewGroup(context) {
    private var rects = emptyList<NativeFlowRect>()
    private val gap = NativeUi.dp(context, 8)
    var centerRows: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
        }

    override fun generateDefaultLayoutParams() = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)

    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val rawWidth = MeasureSpec.getSize(widthMeasureSpec)
        val available =
            if (widthMode == MeasureSpec.UNSPECIFIED) {
                resources.displayMetrics.widthPixels.coerceAtLeast(1)
            } else {
                (rawWidth - paddingLeft - paddingRight).coerceAtLeast(0)
            }
        val visible = (0 until childCount).map { getChildAt(it) }.filter { it.visibility != GONE }
        for (child in visible) {
            val lp = child.layoutParams
            val childWSpec =
                if (lp != null && lp.width >= 0) {
                    MeasureSpec.makeMeasureSpec(lp.width.coerceAtMost(available), MeasureSpec.EXACTLY)
                } else {
                    MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST)
                }
            val childHSpec =
                if (lp != null && lp.height >= 0) {
                    MeasureSpec.makeMeasureSpec(lp.height, MeasureSpec.EXACTLY)
                } else {
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                }
            child.measure(childWSpec, childHSpec)
        }
        rects = nativeFlowRects(available, visible.map { NativeFlowSize(it.measuredWidth, it.measuredHeight) }, gap)
        val contentWidth = (rects.maxOfOrNull { it.right } ?: 0) + paddingLeft + paddingRight
        val desiredWidth = if (widthMode == MeasureSpec.EXACTLY) rawWidth else contentWidth
        val height = (rects.maxOfOrNull { it.bottom } ?: 0) + paddingTop + paddingBottom
        setMeasuredDimension(resolveSize(desiredWidth, widthMeasureSpec), resolveSize(height, heightMeasureSpec))
    }

    override fun onLayout(
        changed: Boolean,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
    ) {
        val visible = (0 until childCount).map { getChildAt(it) }.filter { it.visibility != GONE }
        val width = (right - left - paddingLeft - paddingRight).coerceAtLeast(0)
        val rowWidths = rects.groupBy { it.top }.mapValues { entry -> entry.value.maxOf { it.right } }
        val rowHeights = rects.groupBy { it.top }.mapValues { entry -> entry.value.maxOf { it.bottom - it.top } }
        visible.forEachIndexed { index, child ->
            val rect = rects.getOrNull(index) ?: return@forEachIndexed
            val shift = if (centerRows) ((width - rowWidths.getValue(rect.top)) / 2).coerceAtLeast(0) else 0
            val childH = rect.bottom - rect.top
            val dy = ((rowHeights[rect.top] ?: childH) - childH) / 2
            val x = if (layoutDirection == LAYOUT_DIRECTION_RTL) width - rect.right - shift else rect.left + shift
            child.layout(paddingLeft + x, paddingTop + rect.top + dy, paddingLeft + x + rect.right - rect.left, paddingTop + rect.top + dy + childH)
        }
    }
}

internal class NativeBookHeading(
    context: Context,
) : LinearLayout(context) {
    private var stacked: Boolean? = null

    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        val stack =
            nativeStackForWidth(
                MeasureSpec.getSize(widthMeasureSpec),
                resources.displayMetrics.density,
                resources.configuration.fontScale,
                430,
            )
        if (stacked != stack && childCount == 2) {
            stacked = stack
            orientation = if (stack) VERTICAL else HORIZONTAL
            gravity = Gravity.TOP
            getChildAt(0).layoutParams =
                if (stack) {
                    LayoutParams(
                        LayoutParams.MATCH_PARENT,
                        LayoutParams.WRAP_CONTENT,
                    )
                } else {
                    LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
                }
            getChildAt(1).layoutParams =
                LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    marginStart =
                        if (stack) 0 else NativeUi.dp(context, 16)
                }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

internal class NativeBookActions(
    context: Context,
) : LinearLayout(context) {
    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        val vertical =
            nativeStackForWidth(
                MeasureSpec.getSize(widthMeasureSpec),
                resources.displayMetrics.density,
                resources.configuration.fontScale,
                520,
            )
        orientation = if (vertical) VERTICAL else HORIZONTAL
        gravity = Gravity.CENTER
        for (i in 1 until childCount) {
            val child = getChildAt(i)
            (child.layoutParams as? LayoutParams)?.apply {
                marginStart = if (vertical) 0 else NativeUi.dp(context, 8)
                topMargin = if (vertical) NativeUi.dp(context, 6) else 0
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

internal class NativeBookHero(
    context: Context,
) : LinearLayout(context) {
    private var stacked: Boolean? = null

    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        val narrow =
            nativeStackForWidth(
                MeasureSpec.getSize(widthMeasureSpec),
                resources.displayMetrics.density,
                resources.configuration.fontScale,
                592,
            )
        val stack = childCount < 2 || narrow
        if (stacked != stack && childCount > 0) {
            stacked = stack
            orientation = if (stack) VERTICAL else HORIZONTAL
            gravity = if (stack) Gravity.CENTER_HORIZONTAL else Gravity.TOP
            if (childCount > 1) {
                val cover = getChildAt(0)
                cover.layoutParams =
                    LayoutParams(NativeUi.dp(context, 140), NativeUi.dp(context, 196)).apply {
                        marginEnd = if (stack) 0 else NativeUi.dp(context, 24)
                        bottomMargin = if (stack) NativeUi.dp(context, 16) else 0
                    }
            }
            getChildAt(childCount - 1).layoutParams =
                if (stack) {
                    LayoutParams(
                        LayoutParams.MATCH_PARENT,
                        LayoutParams.WRAP_CONTENT,
                    )
                } else {
                    LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
                }
        }
        (getChildAt(childCount - 1) as? ViewGroup)?.let { identity ->
            for (i in 0 until identity.childCount) {
                val child = identity.getChildAt(i)
                if (child is NativeActionFlow) child.centerRows = narrow
                if (child is TextView && child !is Button) {
                    child.textAlignment = if (narrow) TEXT_ALIGNMENT_CENTER else TEXT_ALIGNMENT_VIEW_START
                    child.gravity = Gravity.TOP or if (narrow) Gravity.CENTER_HORIZONTAL else Gravity.START
                }
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

internal class NativeStatsDashboard(
    context: Context,
) : ViewGroup(context) {
    private var rects = emptyList<NativeFlowRect>()

    override fun generateDefaultLayoutParams() = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)

    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val available = (width - paddingLeft - paddingRight).coerceAtLeast(0)
        val wide = !nativeStackForWidth(available, resources.displayMetrics.density, resources.configuration.fontScale, 904)
        val gap = NativeUi.dp(context, 20)
        val side = minOf(NativeUi.dp(context, 340), available)
        val main = (available - side - gap).coerceAtLeast(0)
        if (childCount == 5) {
            for (i in 0..4) {
                val childWidth =
                    if (!wide || i == 3) {
                        available
                    } else if (i == 0 || i == 2) {
                        main
                    } else {
                        side
                    }
                getChildAt(
                    i,
                ).measure(
                    MeasureSpec.makeMeasureSpec(childWidth, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                )
            }
            rects = nativeStatsRects(available, (0..4).map { getChildAt(it).measuredHeight }, wide, side, gap)
        } else {
            rects = emptyList()
        }
        setMeasuredDimension(
            resolveSize(width, widthMeasureSpec),
            resolveSize((rects.maxOfOrNull { it.bottom } ?: 0) + paddingTop + paddingBottom, heightMeasureSpec),
        )
    }

    override fun onLayout(
        changed: Boolean,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
    ) {
        val width = right - left - paddingLeft - paddingRight
        rects.forEachIndexed { index, rect ->
            val x = if (layoutDirection == LAYOUT_DIRECTION_RTL) width - rect.right else rect.left
            getChildAt(index).layout(
                paddingLeft + x,
                paddingTop + rect.top,
                paddingLeft + x + rect.right - rect.left,
                paddingTop + rect.bottom,
            )
        }
    }
}

internal class NativeMetadataGrid(
    context: Context,
    private val breakpointDp: Int = 700,
    spacingDp: Int = 12,
) : ViewGroup(context) {
    private var rects = emptyList<NativeFlowRect>()
    private val gap = NativeUi.dp(context, spacingDp)

    override fun generateDefaultLayoutParams() = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)

    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val available = (width - paddingLeft - paddingRight).coerceAtLeast(0)
        val columns =
            if (nativeStackForWidth(
                    available,
                    resources.displayMetrics.density,
                    resources.configuration.fontScale,
                    breakpointDp,
                )
            ) {
                1
            } else {
                2
            }
        val cell = ((available - gap * (columns - 1)).coerceAtLeast(0)) / columns
        val children = (0 until childCount).map { getChildAt(it) }.filter { it.visibility != GONE }
        children.forEach {
            it.measure(MeasureSpec.makeMeasureSpec(cell, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        }
        rects = nativeMetadataRects(available, children.map { it.measuredHeight }, columns, gap)
        setMeasuredDimension(
            resolveSize(width, widthMeasureSpec),
            resolveSize((rects.maxOfOrNull { it.bottom } ?: 0) + paddingTop + paddingBottom, heightMeasureSpec),
        )
    }

    override fun onLayout(
        changed: Boolean,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
    ) {
        val width = (right - left - paddingLeft - paddingRight).coerceAtLeast(0)
        val children = (0 until childCount).map { getChildAt(it) }.filter { it.visibility != GONE }
        children.forEachIndexed { index, child ->
            val rect = rects.getOrNull(index) ?: return@forEachIndexed
            val x = if (layoutDirection == LAYOUT_DIRECTION_RTL) width - rect.right else rect.left
            child.layout(paddingLeft + x, paddingTop + rect.top, paddingLeft + x + rect.right - rect.left, paddingTop + rect.bottom)
        }
    }
}

private class NativeSettingRow(
    context: Context,
) : LinearLayout(context) {
    private var stacked: Boolean? = null

    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        val available = MeasureSpec.getSize(widthMeasureSpec)
        val stack = available < NativeUi.dp(context, (480 * resources.configuration.fontScale).toInt())
        if (stacked != stack && childCount == 2) {
            stacked = stack
            orientation = if (stack) VERTICAL else HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            getChildAt(0).layoutParams =
                if (stack) {
                    LayoutParams(
                        LayoutParams.MATCH_PARENT,
                        LayoutParams.WRAP_CONTENT,
                    )
                } else {
                    LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
                }
            getChildAt(1).layoutParams =
                LayoutParams(if (stack) LayoutParams.MATCH_PARENT else LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
            (getChildAt(1) as TextView).maxWidth = if (stack) Int.MAX_VALUE else minOf(NativeUi.dp(context, 240), available / 2)
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

/** Built-in outline glyphs; paths are never supplied by document content. */
internal fun nativeIconVectorXml(
    kind: String,
    emphasis: Boolean = false,
): String {
    val name =
        when (kind) {
            "reading" -> "currently-reading"
            "history" -> "reading-history"
            "stats" -> "reading-history"
            "toc" -> "table-of-contents"
            "search" -> "search-library"
            "searchInBook" -> "search-in-book"
            "ai" -> "reading-assistant"
            "audio" -> "read-aloud"
            "readingModes" -> "reading-modes"
            "bookmarkBorder" -> "bookmarks"
            "recovery" -> "reading-history"
            else -> kind
        }
    val paths =
        when (name) {
            "library" -> listOf("M4 3h6v18H4z", "M14 4l5-1 3 17-5 1z")
            "currently-reading" -> listOf("M12 5C9 3 5 3 2 5v15c3-2 7-2 10 0 3-2 7-2 10 0V5c-3-2-7-2-10 0Z", "M12 5v15")
            "notes" -> listOf("M4 3h13v17H4z", "M8 7h5M8 11h5M8 15h3M17 6h3v16H7")
            "reading-history" -> listOf("M4 7A9 9 0 1 1 3 15", "M3 3v5h5M12 7v5l3 2")
            "settings" -> listOf("M9 3h6l1 3 3 1 2 5-2 5-3 1-1 3H9l-1-3-3-1-2-5 2-5 3-1Z", "M15 12a3 3 0 1 1-6 0 3 3 0 0 1 6 0")
            "table-of-contents" -> listOf("M4 6h.1M4 12h.1M4 18h.1", "M9 6h11M9 12h11M9 18h11")
            "annotations" -> listOf("M4 3h12l4 4v14H4z", "M15 3v5h5M8 12h8M8 16h6")
            "bookmarks" -> listOf("M6 3h12v18l-6-4-6 4Z")
            "read-aloud" -> listOf("M4 9h4l5-5v16l-5-5H4z", "M17 8c3 2 3 6 0 8")
            "reading-assistant" -> listOf("M3 4h14v12H9l-6 5Z", "M19 2v6M16 5h6")
            "search-in-book" -> listOf("M3 4h12v16H3z", "M7 8h4", "M20 15a4 4 0 1 1-8 0 4 4 0 0 1 8 0M19 18l3 4")
            "reading-modes" -> listOf("M3 4h18v16H3z", "M12 4v16M7 8h1M7 12h1M16 8h1M16 12h1")
            "typography" -> listOf("M3 20 9 4l6 16M5 15h8", "M16 20l3-8 3 8M17 17h4")
            "search-library" -> listOf("M17 10a7 7 0 1 1-14 0 7 7 0 0 1 14 0M15 15l6 6")
            "singlePage" -> listOf("M5 3h14v18H5z")
            "facingPages" -> listOf("M3 4h7v16H3zM14 4h7v16h-7z")
            "folder" -> listOf("M3 6h7l2 3h9v11H3z")
            "refresh" -> listOf("M4 9a8 8 0 0 1 13-4l3 3M20 3v5h-5", "M20 15a8 8 0 0 1-13 4l-3-3M4 21v-5h5")
            "info" -> listOf("M21 12a9 9 0 1 1-18 0 9 9 0 0 1 18 0", "M12 7v.1M12 11v6")
            "back" -> listOf("M10 5 3 12l7 7M3 12h18")
            "fullscreen" -> listOf("M3 9V3h6M15 3h6v6M21 15v6h-6M9 21H3v-6")
            "fullscreenExit" -> listOf("M9 3v6H3M15 3v6h6M21 15h-6v6M3 15h6v6")
            "more" -> listOf("M5 12h.1M12 12h.1M19 12h.1")
            "next" -> listOf("M8 4l8 8-8 8")
            "thumbnails" -> listOf("M3 3h7v7H3zM14 3h7v7h-7zM3 14h7v7H3zM14 14h7v7h-7z")
            "zoomIn" -> listOf("M17 10a7 7 0 1 1-14 0 7 7 0 0 1 14 0M15 15l6 6", "M6 10h8M10 6v8")
            "zoomOut" -> listOf("M17 10a7 7 0 1 1-14 0 7 7 0 0 1 14 0M15 15l6 6", "M6 10h8")
            "print" -> listOf("M6 8V3h12v5M6 17H3V8h18v9h-3", "M6 14h12v7H6z")
            "slideshow" -> listOf("M3 3h18v14H3z", "M10 6l6 4-6 4zM12 17v4M8 21h8")
            "close" -> listOf("M5 5l14 14M19 5 5 19")
            "delete" -> listOf("M3 6h18M8 6V3h8v3M5 6l1 15h12l1-15", "M10 10v7M14 10v7")
            "pin" -> listOf("M8 3h8l-1 7 4 4H5l4-4z", "M12 14v7")
            "bookmark" -> listOf("M6 3h12v18l-6-4-6 4Z", "M9 9l2 2 4-4")
            "menu" -> listOf("M3 6h18M3 12h18M3 18h18")
            else -> listOf("M21 12a9 9 0 1 1-18 0 9 9 0 0 1 18 0", "M12 7v.1M12 11v6")
        }
    val stroke = if (emphasis) "2" else "1.5"
    val data =
        paths.joinToString("") {
            """<path android:fillColor="#00000000" android:strokeColor="#ff000000" android:strokeWidth="$stroke" android:pathData="$it"/>"""
        }
    return """<vector xmlns:android="http://schemas.android.com/apk/res/android" android:width="24dp" android:height="24dp" android:viewportWidth="24" android:viewportHeight="24">$data</vector>"""
}

private class NativeUiIcon(
    context: Context,
    kind: String,
    private val normalInk: Int,
    emphasis: Boolean = false,
    private val pressedInk: Int? = null,
) : Drawable() {
    private data class Segment(
        val path: android.graphics.Path,
        val width: Float,
    )

    private val density = context.resources.displayMetrics.density
    private val paint =
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = normalInk
            style = android.graphics.Paint.Style.STROKE
            strokeCap = android.graphics.Paint.Cap.ROUND
            strokeJoin = android.graphics.Paint.Join.ROUND
        }

    override fun isStateful(): Boolean = pressedInk != null

    override fun onStateChange(stateSet: IntArray): Boolean {
        val next =
            if (pressedInk != null && android.R.attr.state_pressed in stateSet) {
                pressedInk
            } else {
                normalInk
            }
        if (paint.color != next) {
            paint.color = next
            invalidateSelf()
            return true
        }
        return false
    }
    private companion object {
        val segmentCache = java.util.concurrent.ConcurrentHashMap<String, List<Segment>>()
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    }

    private val segments: List<Segment> =
        segmentCache.getOrPut("$kind:$emphasis") {
            buildList {
                val parser =
                    android.util.Xml
                        .newPullParser()
                        .apply { setInput(java.io.StringReader(nativeIconVectorXml(kind, emphasis))) }
                while (parser.eventType != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                    if (parser.eventType == org.xmlpull.v1.XmlPullParser.START_TAG && parser.name == "path") {
                        add(
                            Segment(
                                requireNotNull(
                                    androidx.core.graphics.PathParser.createPathFromPathData(
                                        requireNotNull(parser.getAttributeValue(ANDROID_NS, "pathData")),
                                    ),
                                ),
                                parser.getAttributeValue(ANDROID_NS, "strokeWidth").toFloat(),
                            ),
                        )
                    }
                    parser.next()
                }
            }
        }

    override fun draw(canvas: Canvas) {
        val scale = minOf(bounds.width(), bounds.height()) / 24f
        if (scale <= 0f) return
        val saved = canvas.save()
        canvas.translate(bounds.left + (bounds.width() - 24f * scale) / 2f, bounds.top + (bounds.height() - 24f * scale) / 2f)
        canvas.scale(scale, scale)
        for (segment in segments) {
            paint.strokeWidth = nativeIconStrokeWidth(segment.width, density, scale)
            canvas.drawPath(segment.path, paint)
        }
        canvas.restoreToCount(saved)
    }

    override fun getIntrinsicWidth() = 24

    override fun getIntrinsicHeight() = 24

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Android")
    override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}

/** Responsive measured-width multi-column grid for cover shelf and dual-column archival cards. */
internal class NativeBookGridLayout(
    context: Context,
    private val minCellDp: Int = 156,
    private val maxColumns: Int = 4,
    private val spacingDp: Int = 12,
) : ViewGroup(context) {
    private var rects = emptyList<NativeFlowRect>()
    private val gap = NativeUi.dp(context, spacingDp)

    override fun generateDefaultLayoutParams() = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)

    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val available = (width - paddingLeft - paddingRight).coerceAtLeast(0)
        val minCellPx = NativeUi.dp(context, minCellDp).coerceAtLeast(1)
        val cols = ((available + gap) / (minCellPx + gap)).coerceIn(1, maxColumns)
        val cellWidth = ((available - gap * (cols - 1)).coerceAtLeast(0)) / cols
        val children = (0 until childCount).map { getChildAt(it) }.filter { it.visibility != GONE }
        children.forEach {
            it.measure(MeasureSpec.makeMeasureSpec(cellWidth, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        }
        val placed = ArrayList<NativeFlowRect>(children.size)
        var y = 0
        for (row in children.indices.chunked(cols)) {
            val rowH = row.maxOf { children[it].measuredHeight }
            row.forEachIndexed { col, idx ->
                val left = col * (cellWidth + gap)
                val rect = NativeFlowRect(left, y, (left + cellWidth).coerceAtMost(available), y + rowH)
                placed.add(rect)
                if (children[idx].measuredHeight != rowH) {
                    children[idx].measure(
                        MeasureSpec.makeMeasureSpec(rect.right - rect.left, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(rowH, MeasureSpec.EXACTLY),
                    )
                }
            }
            y += rowH + gap
        }
        rects = placed
        val totalHeight = (placed.maxOfOrNull { it.bottom } ?: 0) + paddingTop + paddingBottom
        setMeasuredDimension(resolveSize(width, widthMeasureSpec), resolveSize(totalHeight, heightMeasureSpec))
    }

    override fun onLayout(
        changed: Boolean,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
    ) {
        val width = (right - left - paddingLeft - paddingRight).coerceAtLeast(0)
        val children = (0 until childCount).map { getChildAt(it) }.filter { it.visibility != GONE }
        children.forEachIndexed { index, child ->
            val rect = rects.getOrNull(index) ?: return@forEachIndexed
            val x = if (layoutDirection == LAYOUT_DIRECTION_RTL) width - rect.right else rect.left
            child.layout(paddingLeft + x, paddingTop + rect.top, paddingLeft + x + rect.right - rect.left, paddingTop + rect.bottom)
        }
    }
}

/** Zero-dim, zero-animation E-Ink modal dialog with 2dp solid border and bounded 80% height. */
internal class NativeEinkDialog(
    activity: Activity,
    title: String,
    content: View,
    private val ink: Int,
    private val background: Int,
    captions: List<Pair<Int, String>>,
    private val cancelableOutside: Boolean = true,
    private val onDismissed: () -> Unit = {},
) : AlertDialog(activity) {
    val scrollView: ScrollView
    private val actions: Map<Int, Button>
    private val dismissHooks = mutableListOf<() -> Unit>()

    init {
        dismissHooks.add(onDismissed)
        val innerContent =
            if (content is ScrollView && content.childCount == 1) {
                content.getChildAt(0).also { content.removeViewAt(0) }
            } else {
                content
            }
        val heading =
            TextView(activity).apply {
                text = title
                textSize = 19f
                typeface = NativeUi.editorialTypeface(true)
                setTextColor(ink)
                setPadding(0, 0, 0, NativeUi.dp(activity, 10))
                if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
            }
        val titleRule =
            View(activity).apply {
                setBackgroundColor(NativeUi.divider(this@NativeEinkDialog.background))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
        scrollView =
            NativeUi.configureEinkScroll(
                ScrollView(activity).apply {
                    isFillViewport = false
                    addView(
                        LinearLayout(activity).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(
                                NativeUi.dp(activity, 18),
                                NativeUi.dp(activity, 14),
                                NativeUi.dp(activity, 18),
                                NativeUi.dp(activity, 12),
                            )
                            addView(heading)
                            addView(
                                titleRule,
                                LinearLayout.LayoutParams(-1, NativeUi.dp(activity, 1)).apply {
                                    bottomMargin = NativeUi.dp(activity, 12)
                                },
                            )
                            addView(innerContent)
                        },
                    )
                },
            )
        actions =
            captions.associate { (which, caption) ->
                val btn =
                    if (which == BUTTON_POSITIVE && captions.size > 1) {
                        NativeUi.primaryButton(activity, caption, ink, background) { dismiss() }
                    } else {
                        NativeUi.outlinedActionButton(activity, caption, ink, background) { dismiss() }
                    }
                which to
                    btn.apply {
                        id =
                            when (which) {
                                BUTTON_POSITIVE -> android.R.id.button1
                                BUTTON_NEGATIVE -> android.R.id.button2
                                else -> android.R.id.button3
                            }
                    }
            }
        val footer =
            NativeActionFlow(activity).apply {
                val fill = NativeUi.shape(activity, this@NativeEinkDialog.background, false)
                val topRule = GradientDrawable().apply { setColor(NativeUi.divider(this@NativeEinkDialog.background)) }
                this.background =
                    android.graphics.drawable.LayerDrawable(arrayOf(fill, topRule)).apply {
                        setLayerHeight(1, NativeUi.dp(activity, 1))
                        setLayerGravity(1, Gravity.TOP)
                    }
                setPadding(
                    NativeUi.dp(activity, 14),
                    NativeUi.dp(activity, 10),
                    NativeUi.dp(activity, 14),
                    NativeUi.dp(activity, 10),
                )
                actions.values.forEach { addView(it) }
            }
        setView(BoundedContent(activity, scrollView, footer))
        setCanceledOnTouchOutside(cancelableOutside)
        super.setOnDismissListener {
            dismissHooks.toList().forEach { it() }
            NativeUi.onDialogDismissRepaint()
        }
    }

    fun addOnDismiss(hook: () -> Unit) {
        dismissHooks.add(hook)
    }

    override fun getButton(whichButton: Int): Button? = actions[whichButton] ?: super.getButton(whichButton)

    fun disableContentButtons() {
        fun walk(view: View) {
            if (view is Button) view.isEnabled = false
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i))
            }
        }
        walk(scrollView)
    }

    private fun isVolumePagingAllowed(): Boolean =
        context.getSharedPreferences("pagewise_native_ui", Context.MODE_PRIVATE).getBoolean("volume_keys_paging", true)

    fun pageScroll(direction: Int): Boolean {
        if (currentFocus is android.widget.EditText) return false
        return NativeUi.stepScroll(scrollView, direction)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (currentFocus is android.widget.EditText) return super.dispatchKeyEvent(event)
        val audioActive =
            NativeUi.isSpeechActive() ||
                ((context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager)?.isMusicActive == true)
        val volAllowed = !audioActive && isVolumePagingAllowed()
        val direction =
            when (event.keyCode) {
                KeyEvent.KEYCODE_PAGE_DOWN -> View.FOCUS_DOWN
                KeyEvent.KEYCODE_PAGE_UP -> View.FOCUS_UP
                KeyEvent.KEYCODE_VOLUME_DOWN -> if (volAllowed) View.FOCUS_DOWN else return super.dispatchKeyEvent(event)
                KeyEvent.KEYCODE_VOLUME_UP -> if (volAllowed) View.FOCUS_UP else return super.dispatchKeyEvent(event)
                else -> return super.dispatchKeyEvent(event)
            }
        if (event.action == KeyEvent.ACTION_DOWN) {
            NativeUi.stepScroll(scrollView, direction)
        }
        return true
    }

    override fun onStart() {
        super.onStart()
        window?.apply {
            clearFlags(
                android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM,
            )
            setWindowAnimations(0)
            setDimAmount(0f)
            setBackgroundDrawable(
                GradientDrawable().apply {
                    setColor(NativeUi.surface(background))
                    setStroke(NativeUi.dp(context, 2), ink)
                    cornerRadius = 0f
                },
            )
        }
    }

    private class BoundedContent(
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
                if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) {
                    (resources.displayMetrics.heightPixels * 0.8f).toInt()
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
