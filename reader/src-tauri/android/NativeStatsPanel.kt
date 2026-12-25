package io.pagewise.reader

import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.graphics.Canvas
import android.graphics.Paint
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale

/** UI-only state, retained on reader/book return. Statistics and goals retain their existing canonical owners. */
internal class NativeStatsUiState {
    var view = "overview"
    val positions = mutableMapOf<String, Int>()
    var period = "month"
    var anchor = ""
    var kind = "all"
    var calendarMonth = ""
    var heatmapYear = "recent"
    var heatmapSlice = "auto"
    var from = ""
    var to = ""
    var offset = 0
    var bookOffset = 0

    fun changePeriod(
        value: String,
        day: String = anchor,
    ) {
        period = value
        anchor = day
        offset = 0
        bookOffset = 0
    }
}

internal class NativeStatsPanel(
    private val activity: Activity,
    private val request: (String, JSONObject, NativePageReply) -> Unit,
    private val navigate: (String) -> Unit,
    private val ink: Int,
    private val state: NativeStatsUiState,
    private val bars: (List<Pair<String, Double>>) -> View,
    private val repaint: () -> Unit,
    private val recoverSettings: () -> Unit,
    initialEnglish: Boolean = false,
) {
    private val ui =
        NativeStatsSettingsUi(
            activity,
            ink,
            if (ink ==
                android.graphics.Color.WHITE
            ) {
                android.graphics.Color.BLACK
            } else {
                android.graphics.Color.WHITE
            },
        )
    private val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private var dayBody: LinearLayout? = null
    private var dayDialog: AlertDialog? = null
    private val status = text("")
    private var current = JSONObject()
    private var english = initialEnglish
    private var confirmed = false
    private val goalButtons = mutableListOf<View>()
    private var recoveryRow: NativeActionFlow? = null
    private val retryButton by lazy { button(tr("重试读取", "Retry loading")) { load() } }
    private var closed = false
    private var saving = false
    private var epoch = 0L
    private var dialog: AlertDialog? = null

    private fun tr(
        zh: String,
        en: String,
    ) = if (english) en else zh

    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()

    private fun text(
        value: String,
        size: Float = 16f,
    ) = ui.text(value, size)

    private fun button(
        value: String,
        action: () -> Unit,
    ) = ui.button(value) {
        if (!closed && !saving) action()
    }

    private fun compactDuration(seconds: Double): String {
        val whole = seconds.toLong().coerceAtLeast(0L)
        val mins = whole / 60L
        return when {
            whole <= 0L -> "0s"
            whole < 60L -> "${whole}s"
            mins >= 60L -> "${mins / 60L}h${mins % 60L}m"
            else -> "${mins}m"
        }
    }

    private fun duration(seconds: Double): String {
        val whole = seconds.toLong().coerceAtLeast(0)
        val minutes = whole / 60
        return if (whole < 60) {
            "$whole s"
        } else if (minutes >= 60) {
            "${minutes / 60} h ${minutes % 60} min"
        } else {
            "$minutes min"
        }
    }

    fun render(): View {
        closed = false
        root.addView(status)
        recoveryEntry()
        load()
        return root
    }

    private fun payload(
        selected: String? = null,
        dayBookOffset: Int = 0,
    ): JSONObject {
        val p =
            JSONObject()
                .put(
                    "period",
                    state.period,
                ).put("kind", state.kind)
                .put("offset", state.offset)
                .put("bookOffset", state.bookOffset)
                .put("limit", 20)
        p.put("heatmapYear", state.heatmapYear)
        if (state.anchor.isNotEmpty()) p.put("anchor", state.anchor)
        if (state.calendarMonth.isNotEmpty()) p.put("calendarMonth", state.calendarMonth)
        if (state.period == "range") p.put("from", state.from).put("to", state.to)
        if (selected != null) p.put("selectedDay", selected).put("dayBookOffset", dayBookOffset)
        return p
    }

    private fun load(
        selected: String? = null,
        dayBookOffset: Int = 0,
    ) {
        val token = ++epoch
        confirmed = false
        goalButtons.forEach { it.isEnabled = false }
        (retryButton.parent as? ViewGroup)?.removeView(retryButton)
        if (root.childCount == 0) root.addView(status)
        status.text = tr("正在读取已确认的阅读记录…", "Loading confirmed reading records…")
        request("library.statisticsSummary", payload(selected, dayBookOffset)) { result, error ->
            activity.runOnUiThread {
                if (closed || token != epoch) return@runOnUiThread
                if (error != null || result == null ||
                    !result.optBoolean("ok")
                ) {
                    showReadFailure(error ?: "invalid_statistics_response")
                    return@runOnUiThread
                }
                try {
                    current = result
                    english = result.optString("language") == "en"
                    if (state.anchor.isEmpty()) state.anchor = result.getString("today")
                    if (state.calendarMonth.isEmpty()) state.calendarMonth = state.anchor.take(7)
                    draw(result)
                    confirmed = true
                    if (selected != null) showDay(result.getJSONObject("selectedDay"))
                } catch (_: org.json.JSONException) {
                    showReadFailure("invalid_statistics_response")
                }
                repaint()
            }
        }
    }

    private fun showReadFailure(code: String) {
        confirmed = false
        goalButtons.forEach { it.isEnabled = false }
        status.text = tr(
            "阅读统计读取失败。页面可能包含上次结果，不代表最新状态；没有把错误当作零条记录。",
            "Statistics could not be loaded. Any retained results are not current; this error is not an empty history.",
        ) + "\n" + code
        if (retryButton.parent == null) root.addView(retryButton, 1)
        repaint()
    }

    private fun recoveryEntry() {
        val row =
            NativeActionFlow(activity).apply {
                visibility = View.GONE
            }
        row.addView(
            button(tr("核对设置提交 / 恢复", "Inspect settings / recovery")) { recoverSettings() }.apply {
                textSize = 13f
            },
        )
        recoveryRow = row
        root.addView(row)
    }

    private fun draw(result: JSONObject) {
        goalButtons.clear()
        root.removeAllViews()
        status.text = ""
        root.addView(status)
        val background = ui.paper
        val how =
            button(tr("ⓘ 如何计时", "ⓘ Timing info")) {
                if (!closed && !saving && dialog?.isShowing != true) {
                    val infoMsg =
                        ui.text(
                            tr(
                                "阅读时长来自现有阅读计时记录，不由本页重新计算。每天累计至少 60 秒计为活跃日；较早的累计差额不伪装成逐日记录。阅读目标、重置和导入仍由原有所有者处理。",
                                "This page reads existing timing records. An active day requires at least 60 seconds; older cumulative differences are not fabricated as daily records. Goals, reset and imports retain their existing owners.",
                            ),
                            15f,
                        ).apply { setLineSpacing(0f, 1.4f) }
                    dialog =
                        NativeStatsSettingsDialog(
                            activity,
                            tr("如何计时", "How timing works"),
                            infoMsg,
                            ui,
                            listOf(AlertDialog.BUTTON_POSITIVE to tr("返回", "Back")),
                        ).also { it.show() }
                }
            }.apply {
                NativeUi.styleEditorialRailItem(this, false, ink, background)
                textSize = 13f
            }
        val tabBar =
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                this.background = NativeUi.bottomRuleBackground(activity, background, ui.hairline, 1)
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
            }
        val tabRow =
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
        for ((id, label) in listOf("overview" to tr("概览", "Overview"), "trend" to tr("趋势", "Trends"), "calendar" to tr("年历", "Calendar"))) {
            tabRow.addView(
                button(label) {
                    if (!closed && !saving && state.view != id) {
                        val scroll = generateSequence(root.parent) { it.parent }.filterIsInstance<ScrollView>().firstOrNull()
                        state.positions[state.view] = scroll?.scrollY ?: 0
                        state.view = id
                        draw(current)
                        root.post { if (!closed) scroll?.scrollTo(0, state.positions[id] ?: 0) }
                    }
                }.apply {
                    NativeUi.styleEditorialTab(this, state.view == id, ink, background)
                    textSize = 15f
                },
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(4) },
            )
        }
        tabBar.addView(tabRow, LinearLayout.LayoutParams(0, -2, 1f))
        tabBar.addView(how)
        root.addView(tabBar)
        recoveryEntry()
        val today = result.getString("today")
        val overview = result.getJSONObject("overview")
        val period = result.getJSONObject("period")
        if (overview.getJSONObject("milestones").optDouble("totalSeconds", 0.0) <= 0 && result.optDouble("legacySeconds", 0.0) <= 0) {
            val empty =
                ui.card(emphatic = false).apply {
                    setPadding(NativeUi.dp(activity, 24), NativeUi.dp(activity, 20), NativeUi.dp(activity, 24), NativeUi.dp(activity, 20))
                }
            empty.addView(
                TextView(activity).apply {
                    text = "INDEX // EMPTY LEDGER"
                    textSize = 11f
                    typeface = NativeUi.monoTypeface(true)
                    setTextColor(ui.secondary)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
            )
            empty.addView(
                text(tr("还没有阅读记录", "No reading records yet"), 18f).apply {
                    typeface = NativeUi.editorialTypeface(true)
                    setPadding(0, dp(4), 0, dp(4))
                },
            )
            empty.addView(
                text(tr("从藏书打开一本书后，阅读记录将在这里汇总。", "Open a book from Library to start accumulating reading records."), 13f).apply {
                    setTextColor(ui.secondary)
                    setPadding(0, 0, 0, dp(14))
                },
            )
            val actions = NativeActionFlow(activity)
            actions.addView(
                NativeUi.primaryButton(activity, tr("前往藏书", "Go to Library"), ink, background) { navigate("/library") },
            )
            actions.addView(
                NativeUi.outlinedActionButton(activity, tr("设置阅读目标", "Set reading goal"), ink, background) { editGoal() }.also { goalButtons.add(it) },
            )
            empty.addView(actions)
            root.addView(empty)
            root.addView(NativeUi.colophonTailpiece(activity, "READING REGISTER · NO DATA", background))
            return
        }
        val goalMinutes = result.getInt("goalMinutes")
        val todaySec = overview.getDouble("todaySeconds")
        val yesterdaySec = overview.getDouble("yesterdaySeconds")
        val streakCurrent = overview.getJSONObject("streak").getInt("current")
        val week = overview.getJSONArray("week")
        val todayWeek =
            (0 until week.length()).map { week.getJSONObject(it) }.firstOrNull { it.getBoolean("isToday") }
                ?: throw org.json.JSONException("missing_today")
        val marks = overview.getJSONObject("milestones")
        val cal = result.getJSONObject("calendar")

        if (state.view == "overview") {
            val todaySection = ui.editorialSection(topRule = false)
            val heroRow =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.BOTTOM
                }
            heroRow.addView(
                ui.editorialMetricHero(duration(todaySec), tr("今日阅读", "Today's reading") + " · $today"),
                LinearLayout.LayoutParams(0, -2, 1f),
            )
            val badgeCol =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = android.view.Gravity.END
                }
            if (goalMinutes > 0) {
                val pct = ((todaySec / (goalMinutes * 60.0)) * 100.0).toInt().coerceAtLeast(0)
                badgeCol.addView(
                    TextView(activity).apply {
                        text = if (pct >= 100) tr("已达标 ", "Goal ") + "$pct%" else tr("目标 ", "Goal ") + "$pct%"
                        textSize = 12.5f
                        typeface = NativeUi.monoTypeface(true)
                        fontFeatureSettings = "tnum"
                        setTextColor(if (pct >= 100) background else ui.primary)
                        this.background = ui.shape(if (pct >= 100) ui.primary else ui.paper, if (pct >= 100) ui.primary else ui.hairline, 1)
                        setPadding(dp(10), dp(4), dp(10), dp(4))
                    },
                )
            }
            val deltaSec = todaySec - yesterdaySec
            val deltaSign =
                when {
                    deltaSec >= 60.0 -> "↑ +" + duration(deltaSec)
                    deltaSec <= -60.0 -> "↓ −" + duration(-deltaSec)
                    else -> tr("较昨日持平", "Even vs yest.")
                }
            badgeCol.addView(
                TextView(activity).apply {
                    text = "$deltaSign · " + tr("连续", "Streak") + " $streakCurrent " + tr("天", "d")
                    textSize = 12f
                    typeface = NativeUi.monoTypeface(false)
                    fontFeatureSettings = "tnum"
                    setTextColor(ui.secondary)
                    setPadding(0, dp(6), 0, 0)
                },
            )
            heroRow.addView(badgeCol)
            todaySection.addView(heroRow)

            if (goalMinutes > 0) {
                todaySection.addView(
                    NativeStatsGoalRule(activity, ui, todayWeek.getDouble("ratio")).apply {
                        contentDescription =
                            tr("今日目标进度", "Today's goal progress") + ": ${(todayWeek.getDouble("ratio") * 100).toInt().coerceIn(0, 100)}%"
                    },
                    LinearLayout.LayoutParams(-1, dp(8)).apply {
                        topMargin = dp(10)
                        bottomMargin = dp(8)
                    },
                )
            }

            val goalRailRow =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
            goalRailRow.addView(
                button(tr("每日目标", "Goal") + ": ${goalMinutes}m ▾") { editGoal() }.apply {
                    NativeUi.styleEditorialRailItem(this, false, ink, background)
                    textSize = 13f
                    typeface = NativeUi.monoTypeface(true)
                    fontFeatureSettings = "tnum"
                }.also { goalButtons.add(it) },
            )
            goalRailRow.addView(NativeUi.railSeparator(activity, background))
            for (presetMin in listOf(15, 30, 45, 60)) {
                goalRailRow.addView(
                    button("${presetMin}m") {
                        quickPatchGoal(presetMin)
                    }.apply {
                        NativeUi.styleEditorialRailItem(this, goalMinutes == presetMin, ink, background)
                        textSize = 13f
                        typeface = NativeUi.monoTypeface(goalMinutes == presetMin)
                        fontFeatureSettings = "tnum"
                    }.also { goalButtons.add(it) },
                )
            }
            val goalStatusCaption =
                if (goalMinutes <= 0) {
                    tr("未设目标 · ≥60s 计为活跃日", "No daily goal · ≥60s active day")
                } else if (todayWeek.getBoolean("met")) {
                    tr("今日目标已达成", "Today's goal met")
                } else {
                    tr("距目标尚差 ", "Remaining: ") + duration(goalMinutes * 60.0 - todaySec)
                }
            val goalControlWrap =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
            goalControlWrap.addView(
                NativeUi.configureEinkHorizontalScroll(
                    android.widget.HorizontalScrollView(activity).apply {
                        isHorizontalScrollBarEnabled = false
                        addView(goalRailRow)
                    },
                ),
                LinearLayout.LayoutParams(0, -2, 1f),
            )
            goalControlWrap.addView(
                TextView(activity).apply {
                    text = goalStatusCaption
                    textSize = 12f
                    typeface = NativeUi.monoTypeface(false)
                    fontFeatureSettings = "tnum"
                    setTextColor(ui.secondary)
                    setPadding(dp(8), 0, 0, 0)
                },
            )
            todaySection.addView(goalControlWrap)

            result.optJSONObject("continueBook")?.let { recent ->
                if (!recent.isNull("readerPath")) {
                    val fill = android.graphics.drawable.GradientDrawable().apply { setColor(ui.sunkenSurface) }
                    val topR = android.graphics.drawable.GradientDrawable().apply { setColor(ui.hairline) }
                    val botR = android.graphics.drawable.GradientDrawable().apply { setColor(ui.hairline) }
                    val leftR = android.graphics.drawable.GradientDrawable().apply { setColor(ink) }
                    val spotlightBg =
                        android.graphics.drawable.LayerDrawable(arrayOf(fill, topR, botR, leftR)).apply {
                            setLayerHeight(1, dp(1))
                            setLayerGravity(1, android.view.Gravity.TOP)
                            setLayerHeight(2, dp(1))
                            setLayerGravity(2, android.view.Gravity.BOTTOM)
                            setLayerWidth(3, dp(3))
                            setLayerGravity(3, android.view.Gravity.START)
                        }
                    val continueBar =
                        LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = android.view.Gravity.CENTER_VERTICAL
                            this.background = spotlightBg
                            setPadding(dp(14), dp(10), dp(10), dp(10))
                            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }
                            isClickable = true
                            isFocusable = true
                            setOnClickListener {
                                if (!closed && !saving) navigate(recent.getString("readerPath"))
                            }
                        }
                    val leftInfo =
                        ui.column().apply {
                            addView(
                                TextView(activity).apply {
                                    text = tr("继续阅读", "Continue reading")
                                    textSize = 11.5f
                                    typeface = NativeUi.monoTypeface(false)
                                    setTextColor(ui.secondary)
                                },
                            )
                            addView(
                                TextView(activity).apply {
                                    text = recent.getString("title")
                                    textSize = 15.5f
                                    typeface = NativeUi.editorialTypeface(true)
                                    setTextColor(ui.primary)
                                    maxLines = 1
                                    ellipsize = android.text.TextUtils.TruncateAt.END
                                    setPadding(0, dp(2), 0, 0)
                                },
                            )
                        }
                    continueBar.addView(leftInfo, LinearLayout.LayoutParams(0, -2, 1f))
                    continueBar.addView(
                        NativeUi.primaryButton(activity, tr("继续", "Open"), ink, background) {
                            if (!closed && !saving) navigate(recent.getString("readerPath"))
                        }.apply {
                            textSize = 13f
                            minHeight = dp(40)
                            minimumHeight = dp(40)
                            setPadding(dp(14), dp(6), dp(14), dp(6))
                        },
                    )
                    todaySection.addView(continueBar)
                }
            }
            if (result.optDouble("legacySeconds") > 0 && marks.getDouble("totalSeconds") <= 0) {
                todaySection.addView(
                    text(
                        tr("书目保留累计阅读时间：", "Books retain cumulative reading time: ") + duration(result.getDouble("legacySeconds")) +
                            tr("；不虚构每日分布。", "; no daily distribution is fabricated."),
                        13f,
                    ).apply { setTextColor(ui.secondary) },
                )
            }
            root.addView(todaySection)

            var weekTotalSec = 0.0
            var weekMetCount = 0
            var weekMaxSec = 0.0
            for (i in 0 until week.length()) {
                val d = week.getJSONObject(i)
                val sec = d.getDouble("seconds")
                weekTotalSec += sec
                if (sec > weekMaxSec) weekMaxSec = sec
                if (d.getBoolean("met")) weekMetCount++
            }
            val weekAvgSec = if (week.length() > 0) weekTotalSec / week.length() else 0.0
            val weekPeakSec = maxOf(goalMinutes * 60.0, weekMaxSec, 60.0)
            val weekSummary =
                TextView(activity).apply {
                    text =
                        tr("累计 ", "Total ") + duration(weekTotalSec) +
                        " · " + tr("达标 ", "Met ") + "$weekMetCount/${week.length()}" + tr(" 天", "d") +
                        " · " + tr("日均 ", "Avg ") + duration(weekAvgSec)
                    textSize = 12.5f
                    typeface = NativeUi.monoTypeface(false)
                    fontFeatureSettings = "tnum"
                    setTextColor(ui.secondary)
                }
            val weekSection = ui.editorialSection(tr("本周记录", "This week"), trailing = weekSummary)
            val weekStrip =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    weightSum = week.length().coerceAtLeast(1).toFloat()
                    layoutParams =
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            topMargin = dp(2)
                            bottomMargin = dp(2)
                        }
                }
            for (i in 0 until week.length()) {
                val d = week.getJSONObject(i)
                val sec = d.getDouble("seconds")
                val met = d.getBoolean("met")
                val isToday = d.optBoolean("isToday")
                val dayStr = d.getString("day")
                val tile =
                    LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = android.view.Gravity.CENTER_HORIZONTAL
                        minimumHeight = dp(104)
                        isClickable = true
                        isFocusable = true
                        val borderCol = if (isToday) ink else ui.hairline
                        val borderW = if (isToday) 2 else 1
                        val baseBg =
                            if (isToday) {
                                ui.shape(ui.sunkenSurface, borderCol, borderW)
                            } else {
                                ui.shape(background, borderCol, borderW)
                            }
                        this.background =
                            android.graphics.drawable.StateListDrawable().apply {
                                addState(intArrayOf(android.R.attr.state_pressed), ui.shape(ui.selectedSurface, ink, 2))
                                addState(intArrayOf(android.R.attr.state_focused), ui.shape(ui.sunkenSurface, ink, 2))
                                addState(intArrayOf(), baseBg)
                            }
                        setPadding(dp(4), dp(8), dp(4), dp(8))
                        setOnClickListener { if (!closed && !saving) load(dayStr) }
                        val barStage =
                            object : View(activity) {
                                private val p = Paint(Paint.ANTI_ALIAS_FLAG)

                                override fun onDraw(canvas: Canvas) {
                                    super.onDraw(canvas)
                                    val w = width.toFloat()
                                    val h = height.toFloat()
                                    val barW = minOf(w * 0.45f, dp(18).toFloat()).coerceAtLeast(dp(6).toFloat())
                                    val cx = w / 2f
                                    if (goalMinutes > 0) {
                                        val goalRatio = ((goalMinutes * 60.0) / weekPeakSec).toFloat().coerceIn(0f, 1f)
                                        val goalY = h - h * goalRatio
                                        p.style = Paint.Style.STROKE
                                        p.strokeWidth = dp(1).toFloat().coerceAtLeast(1f)
                                        p.color = ui.hairline
                                        canvas.drawLine(dp(4).toFloat(), goalY, w - dp(4).toFloat(), goalY, p)
                                    }
                                    p.style = Paint.Style.STROKE
                                    p.strokeWidth = dp(1).toFloat().coerceAtLeast(1f)
                                    p.color = ui.hairline
                                    canvas.drawLine(dp(4).toFloat(), h - 0.5f, w - dp(4).toFloat(), h - 0.5f, p)
                                    p.style = Paint.Style.FILL
                                    if (sec <= 0.0) {
                                        p.color = ui.hairline
                                        canvas.drawRect(cx - barW / 2f, h - dp(2), cx + barW / 2f, h, p)
                                    } else {
                                        val ratio = (sec / weekPeakSec).toFloat().coerceIn(0.06f, 1f)
                                        val topY = h - (h - dp(2)) * ratio
                                        p.color = if (met) ink else ui.secondary
                                        canvas.drawRect(cx - barW / 2f, topY, cx + barW / 2f, h, p)
                                    }
                                }
                            }
                        addView(barStage, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)))
                        addView(
                            TextView(activity).apply {
                                text = compactDuration(sec)
                                textSize = 12f
                                typeface = NativeUi.monoTypeface(met || isToday)
                                fontFeatureSettings = "tnum"
                                gravity = android.view.Gravity.CENTER
                                setTextColor(if (sec > 0.0) ui.primary else ui.secondary)
                                setPadding(0, dp(6), 0, dp(2))
                            },
                        )
                        addView(
                            TextView(activity).apply {
                                text = if (isToday) dayStr.takeLast(5) + "·" + tr("今", "T") else dayStr.takeLast(5)
                                textSize = 11.5f
                                typeface = NativeUi.monoTypeface(isToday)
                                fontFeatureSettings = "tnum"
                                gravity = android.view.Gravity.CENTER
                                setTextColor(if (isToday) ink else ui.secondary)
                            },
                        )
                    }
                weekStrip.addView(
                    tile,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = if (i == 0) 0 else dp(3)
                        marginEnd = if (i == week.length() - 1) 0 else dp(3)
                    },
                )
            }
            weekSection.addView(weekStrip)
            root.addView(weekSection)

            val marksSection = ui.editorialSection(tr("阅读档案", "Reading register"))
            val bestDayObj = marks.optJSONObject("bestDay")
            val bestDaySec = bestDayObj?.getDouble("seconds") ?: 0.0
            val bestDayDate = bestDayObj?.getString("day") ?: "—"

            fun buildBestDayCell(endDiv: Boolean): LinearLayout =
                ui.editorialKpiCell(
                    tr("单日最长", "Best day"),
                    if (bestDaySec > 0) duration(bestDaySec) else "—",
                    if (bestDaySec > 0) "$bestDayDate ↗" else bestDayDate,
                    showEndDivider = endDiv,
                ).apply {
                    if (bestDaySec > 0 && bestDayDate != "—") {
                        isClickable = true
                        isFocusable = true
                        setOnClickListener { load(bestDayDate) }
                    }
                }

            val fourCol =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(ui.editorialKpiCell(tr("累计时长", "Total time"), duration(marks.getDouble("totalSeconds")), tr("全部馆藏", "All books"), showEndDivider = true), LinearLayout.LayoutParams(0, -2, 1f))
                    addView(ui.editorialKpiCell(tr("活跃阅读日", "Active days"), "${marks.getInt("activeDays")} " + tr("天", "days"), tr("每天至少60秒", "Min 60s/day"), showEndDivider = true), LinearLayout.LayoutParams(0, -2, 1f))
                    addView(ui.editorialKpiCell(tr("最长连续", "Longest streak"), "${marks.getInt("longestStreak")} " + tr("天", "days"), tr("打卡记录", "Streak record"), showEndDivider = true), LinearLayout.LayoutParams(0, -2, 1f))
                    addView(buildBestDayCell(false), LinearLayout.LayoutParams(0, -2, 1f))
                }
            val twoByTwo =
                ui.column().apply {
                    addView(
                        LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            addView(ui.editorialKpiCell(tr("累计时长", "Total time"), duration(marks.getDouble("totalSeconds")), tr("全部馆藏", "All books"), showEndDivider = true), LinearLayout.LayoutParams(0, -2, 1f))
                            addView(ui.editorialKpiCell(tr("活跃阅读日", "Active days"), "${marks.getInt("activeDays")} " + tr("天", "days"), tr("每天至少60秒", "Min 60s/day"), showEndDivider = false), LinearLayout.LayoutParams(0, -2, 1f))
                        },
                    )
                    addView(
                        LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }
                            addView(ui.editorialKpiCell(tr("最长连续", "Longest streak"), "${marks.getInt("longestStreak")} " + tr("天", "days"), tr("打卡记录", "Streak record"), showEndDivider = true), LinearLayout.LayoutParams(0, -2, 1f))
                            addView(buildBestDayCell(false), LinearLayout.LayoutParams(0, -2, 1f))
                        },
                    )
                }
            marksSection.addView(NativeStatsResponsive(activity, fourCol, twoByTwo, 580))

            marks.optJSONObject("topBook")?.let { topBk ->
                val fillTop = android.graphics.drawable.GradientDrawable().apply { setColor(background) }
                val ruleTop = android.graphics.drawable.GradientDrawable().apply { setColor(ui.hairline) }
                val topBookDivider =
                    android.graphics.drawable.LayerDrawable(arrayOf(fillTop, ruleTop)).apply {
                        setLayerHeight(1, dp(1))
                        setLayerGravity(1, android.view.Gravity.TOP)
                    }
                val topRow =
                    LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                        this.background = topBookDivider
                        setPadding(dp(2), dp(12), dp(2), dp(4))
                        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
                        val bkId = topBk.optString("bookId")
                        if (bkId.isNotEmpty() && !topBk.isNull("bookId")) {
                            isClickable = true
                            isFocusable = true
                            setOnClickListener { if (!closed && !saving) navigate("/book/${android.net.Uri.encode(bkId)}") }
                        }
                    }
                topRow.addView(
                    TextView(activity).apply {
                        text = tr("读得最久", "Top book")
                        textSize = 12f
                        typeface = NativeUi.monoTypeface(false)
                        setTextColor(ui.secondary)
                        setPadding(0, 0, dp(10), 0)
                    },
                )
                topRow.addView(
                    TextView(activity).apply {
                        text = topBk.getString("title")
                        textSize = 15.5f
                        typeface = NativeUi.editorialTypeface(true)
                        setTextColor(ui.primary)
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(0, -2, 1f),
                )
                topRow.addView(
                    TextView(activity).apply {
                        val suffix = if (topBk.optString("bookId").isNotEmpty() && !topBk.isNull("bookId")) " ›" else ""
                        text = duration(topBk.getDouble("seconds")) + suffix
                        textSize = 13f
                        typeface = NativeUi.monoTypeface(true)
                        fontFeatureSettings = "tnum"
                        setTextColor(ui.primary)
                        setPadding(dp(10), 0, 0, 0)
                    },
                )
                marksSection.addView(topRow)
            }
            root.addView(marksSection)
            root.addView(NativeUi.colophonTailpiece(activity, "READING REGISTER · ${duration(marks.getDouble("totalSeconds"))}", background))
        } else if (state.view == "trend") {
            val trendSection = ui.editorialSection(topRule = false)
            val filterRail =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
            listOf(
                "week" to tr("周", "Week"),
                "month" to tr("月", "Month"),
                "year" to tr("年", "Year"),
                "all" to tr("全部", "All"),
                "range" to tr("日期范围 ▾", "Date range ▾"),
            ).forEach { (id, label) ->
                filterRail.addView(
                    button(label) {
                        if (id == "range") {
                            range()
                        } else {
                            state.changePeriod(id)
                            load()
                        }
                    }.apply {
                        NativeUi.styleEditorialRailItem(this, state.period == id, ink, background)
                        textSize = 13.5f
                    },
                )
            }
            filterRail.addView(NativeUi.railSeparator(activity, background))
            for ((kId, kLabel) in listOf(
                "all" to tr("全部", "All kinds"),
                "book" to tr("图书", "Books"),
                "paper" to tr("论文", "Papers"),
            )) {
                filterRail.addView(
                    button(kLabel) {
                        if (state.kind != kId) {
                            state.kind = kId
                            state.offset = 0
                            state.bookOffset = 0
                            load()
                        }
                    }.apply {
                        NativeUi.styleEditorialRailItem(this, state.kind == kId, ink, background)
                        textSize = 13.5f
                    },
                )
            }
            filterRail.addView(NativeUi.railSeparator(activity, background))
            filterRail.addView(
                button(tr("选择年份 ▾", "Year ▾")) {
                    val years = period.getJSONArray("years")
                    choose((0 until years.length()).map { years.getInt(it).toString() }) {
                        state.changePeriod("year", "$it-01-01")
                        load()
                    }
                }.apply {
                    NativeUi.styleEditorialRailItem(this, false, ink, background)
                    textSize = 13.5f
                },
            )
            val filterRailHost =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    this.background = NativeUi.bottomRuleBackground(activity, background, ui.hairline, 1)
                    layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
                }
            filterRailHost.addView(
                NativeUi.configureEinkHorizontalScroll(
                    android.widget.HorizontalScrollView(activity).apply {
                        isHorizontalScrollBarEnabled = false
                        addView(filterRail)
                    },
                ),
            )
            trendSection.addView(filterRailHost)

            val canShiftPeriod = state.period in listOf("week", "month", "year")
            val canNextPeriod = canShiftPeriod && state.anchor < today
            val navBar =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
                }
            navBar.addView(
                button(tr("‹ 上一期", "‹ Prev")) { shift(-1) }.apply {
                    NativeUi.styleEditorialRailItem(this, false, ink, background)
                    isEnabled = canShiftPeriod
                    textSize = 13f
                },
            )
            navBar.addView(
                TextView(activity).apply {
                    text =
                        period.getString("from") + " — " + period.getString("to") + " · " +
                        when (state.kind) {
                            "all" -> tr("全部", "All")
                            "book" -> tr("图书", "Books")
                            "paper" -> tr("论文", "Papers")
                            else -> ""
                        }
                    textSize = 13.5f
                    typeface = NativeUi.monoTypeface(true)
                    fontFeatureSettings = "tnum"
                    gravity = android.view.Gravity.CENTER
                    setTextColor(ui.primary)
                },
                LinearLayout.LayoutParams(0, -2, 1f),
            )
            navBar.addView(
                button(tr("当前期", "Current")) {
                    state.changePeriod(if (canShiftPeriod) state.period else "month", today)
                    load()
                }.apply {
                    NativeUi.styleEditorialRailItem(this, false, ink, background)
                    textSize = 13f
                },
            )
            navBar.addView(NativeUi.railSeparator(activity, background, heightDp = 14))
            navBar.addView(
                button(tr("下一期 ›", "Next ›")) { shift(1) }.apply {
                    NativeUi.styleEditorialRailItem(this, false, ink, background)
                    isEnabled = canNextPeriod
                    textSize = 13f
                },
            )
            trendSection.addView(navBar)

            val cmpObj = period.optJSONObject("comparison")
            val cmpHint =
                if (cmpObj != null) {
                    val deltaText = if (cmpObj.isNull("deltaRatio")) "" else " (${String.format(Locale.ROOT, "%+.1f%%", cmpObj.getDouble("deltaRatio") * 100)})"
                    tr("同期 ", "Prev ") + duration(cmpObj.getDouble("prevSeconds")) + deltaText
                } else {
                    tr("全区间累计", "Selected range")
                }
            val periodKpiRow =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4); bottomMargin = dp(10) }
                    addView(
                        ui.editorialKpiCell(tr("本期时长", "Period time"), duration(period.getDouble("seconds")), cmpHint, showEndDivider = true),
                        LinearLayout.LayoutParams(0, -2, 1f),
                    )
                    addView(
                        ui.editorialKpiCell(
                            tr("活跃天数", "Active days"),
                            "${period.getInt("activeDays")} " + tr("天", "days"),
                            tr("活跃日均 ", "Avg ") + duration(period.getDouble("activeAverageSeconds")),
                            showEndDivider = true,
                        ),
                        LinearLayout.LayoutParams(0, -2, 1f),
                    )
                    addView(
                        ui.editorialKpiCell(
                            tr("涉猎书目", "Books read"),
                            "${period.getInt("bookCount")} " + tr("本/篇", "items"),
                            tr("活跃≥60s/天", "Min 60s/day"),
                            showEndDivider = false,
                        ),
                        LinearLayout.LayoutParams(0, -2, 1f),
                    )
                }
            trendSection.addView(periodKpiRow)

            val trend = period.getJSONArray("trend")
            if (trend.length() > 0) {
                trendSection.addView(
                    bars(
                        (0 until trend.length()).map {
                            val item = trend.getJSONObject(it)
                            item.getString("label").takeLast(5) to item.getDouble("seconds")
                        },
                    ),
                    LinearLayout.LayoutParams(
                        -1,
                        dp((196 * activity.resources.configuration.fontScale.coerceAtLeast(1f)).toInt()),
                    ).apply { topMargin = dp(4) },
                )
            }
            root.addView(trendSection)

            val books = result.getJSONObject("books")
            val items = books.getJSONArray("items")
            val maxBookSec =
                (0 until items.length()).maxOfOrNull { items.getJSONObject(it).getDouble("seconds") }?.coerceAtLeast(1.0) ?: 1.0
            val rankCountLabel =
                TextView(activity).apply {
                    text = "${books.getInt("total")} " + tr("本/篇", "items")
                    textSize = 12.5f
                    typeface = NativeUi.monoTypeface(false)
                    fontFeatureSettings = "tnum"
                    setTextColor(ui.secondary)
                }
            val rankSection = ui.editorialSection(tr("本期书目排行", "Period book ranking"), trailing = rankCountLabel)
            if (items.length() == 0) {
                rankSection.addView(ui.note(tr("本期暂无书目阅读记录。", "No books recorded in this period.")))
            }
            for (i in 0 until items.length()) {
                val bk = items.getJSONObject(i)
                val rankNum = state.bookOffset + i + 1
                val bkSec = bk.getDouble("seconds")
                val ratioPct = ((bkSec / maxBookSec) * 100.0).toInt().coerceIn(2, 100)
                val bkId = bk.optString("bookId")
                val rowBg = NativeUi.bottomRuleBackground(activity, background, ui.hairline, 1)
                val holder =
                    ui.column().apply {
                        this.background = rowBg
                        setPadding(dp(2), dp(10), dp(2), dp(10))
                        if (bkId.isNotEmpty() && !bk.isNull("bookId")) {
                            isClickable = true
                            isFocusable = true
                            setOnClickListener { if (!closed && !saving) navigate("/book/${android.net.Uri.encode(bkId)}") }
                        }
                    }
                val topLine =
                    LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                    }
                topLine.addView(
                    TextView(activity).apply {
                        text = String.format(Locale.ROOT, "#%02d", rankNum)
                        textSize = 12.5f
                        typeface = NativeUi.monoTypeface(true)
                        fontFeatureSettings = "tnum"
                        setTextColor(ui.secondary)
                        setPadding(0, 0, dp(10), 0)
                    },
                )
                topLine.addView(
                    TextView(activity).apply {
                        text = bk.getString("title")
                        textSize = 15.5f
                        typeface = NativeUi.editorialTypeface(true)
                        setTextColor(ui.primary)
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(0, -2, 1f),
                )
                topLine.addView(
                    TextView(activity).apply {
                        val cue = if (bkId.isNotEmpty() && !bk.isNull("bookId")) " ›" else ""
                        text = duration(bkSec) + cue
                        textSize = 13f
                        typeface = NativeUi.monoTypeface(true)
                        fontFeatureSettings = "tnum"
                        setTextColor(ui.primary)
                        setPadding(dp(10), 0, 0, 0)
                    },
                )
                holder.addView(topLine)
                holder.addView(
                    NativeUi.foreEdgeProgressBar(activity, ratioPct, ink, ui.paper, 220).apply {
                        layoutParams = LinearLayout.LayoutParams(-1, dp(5)).apply { topMargin = dp(6) }
                    },
                )
                rankSection.addView(holder)
            }
            pager(books, state.bookOffset, {
                state.bookOffset = it
                load()
            }, rankSection)
            root.addView(rankSection)

            val days = result.getJSONObject("days")
            val rows = days.getJSONArray("items")
            val daysCountLabel =
                TextView(activity).apply {
                    text = "${days.getInt("total")} " + tr("天", "days")
                    textSize = 12.5f
                    typeface = NativeUi.monoTypeface(false)
                    fontFeatureSettings = "tnum"
                    setTextColor(ui.secondary)
                }
            val daysSection = ui.editorialSection(tr("逐日记录", "Daily records"), trailing = daysCountLabel)
            if (days.getInt("total") == 0) {
                daysSection.addView(ui.note(tr("此范围没有已记录的阅读时间。", "No recorded reading time in this range.")))
            }
            val maxDaySec =
                (0 until rows.length()).maxOfOrNull { rows.getJSONObject(it).getDouble("seconds") }?.coerceAtLeast(1.0) ?: 1.0
            for (i in 0 until rows.length()) {
                val d = rows.getJSONObject(i)
                val sec = d.getDouble("seconds")
                val dayPct = ((sec / maxDaySec) * 100.0).toInt().coerceIn(2, 100)
                val mark = if (goalMinutes > 0 && sec >= goalMinutes * 60.0) "■" else if (sec >= 60.0) "▣" else "□"
                val dayWrap =
                    ui.column().apply {
                        this.background = NativeUi.bottomRuleBackground(activity, background, ui.hairline, 1)
                        setPadding(dp(2), dp(10), dp(2), dp(10))
                        isClickable = true
                        isFocusable = true
                        setOnClickListener { if (!closed && !saving) load(d.getString("day")) }
                    }
                dayWrap.addView(
                    LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                        addView(
                            TextView(activity).apply {
                                text = "$mark  ${d.getString("day")}"
                                textSize = 14f
                                typeface = NativeUi.monoTypeface(true)
                                fontFeatureSettings = "tnum"
                                setTextColor(ui.primary)
                            },
                            LinearLayout.LayoutParams(0, -2, 1f),
                        )
                        addView(
                            TextView(activity).apply {
                                text = duration(sec) + " ›"
                                textSize = 13.5f
                                typeface = NativeUi.monoTypeface(false)
                                fontFeatureSettings = "tnum"
                                setTextColor(ui.secondary)
                            },
                        )
                    },
                )
                dayWrap.addView(
                    NativeUi.foreEdgeProgressBar(activity, dayPct, ink, ui.paper, 220).apply {
                        layoutParams = LinearLayout.LayoutParams(-1, dp(5)).apply { topMargin = dp(6) }
                    },
                )
                daysSection.addView(dayWrap)
            }
            pager(days, state.offset, {
                state.offset = it
                load()
            }, daysSection)
            root.addView(daysSection)
            root.addView(NativeUi.colophonTailpiece(activity, "TRENDS LEDGER · ${period.getString("from")} — ${period.getString("to")}", background))
        } else {
            val yearScopeText = if (state.heatmapYear == "recent") tr("最近一年", "Recent year") else state.heatmapYear
            val pickDayAction =
                button(tr("选日明细", "Pick day")) { pickDay() }.apply {
                    NativeUi.styleEditorialRailItem(this, false, ink, background)
                    textSize = 13.5f
                }
            val heatmapSection = ui.editorialSection(topRule = false)
            val heatHeader =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(0, 0, 0, dp(4))
                }
            heatHeader.addView(
                button(tr("年度热力图", "Year heatmap") + " · $yearScopeText ▾") {
                    val years = period.getJSONArray("years")
                    choose(
                        listOf("recent") + (0 until years.length()).map { years.getInt(it).toString() },
                        listOf(tr("最近一年", "Recent year")) + (0 until years.length()).map { years.getInt(it).toString() },
                    ) {
                        state.heatmapYear = it
                        load()
                    }
                }.apply {
                    NativeUi.styleEditorialRailItem(this, false, ink, background)
                    textSize = 17f
                    typeface = NativeUi.editorialTypeface(true)
                    setPadding(0, dp(4), dp(8), dp(4))
                },
                LinearLayout.LayoutParams(0, -2, 1f).apply {
                    // Preserve left alignment
                },
            )
            (heatHeader.getChildAt(0) as? Button)?.gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
            heatHeader.addView(pickDayAction)
            heatmapSection.addView(heatHeader)

            val heat = cal.getJSONArray("heatmap")
            val heatmapView = YearHeatmap(heat)
            val sliceRow =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
            val sliceChoices =
                listOf(
                    "auto" to tr("自适应", "Auto"),
                    "h1" to tr("上半年", "H1"),
                    "h2" to tr("下半年", "H2"),
                    "all" to tr("全年", "Full year"),
                )
            val sliceButtons = mutableListOf<Button>()
            sliceChoices.forEach { (id, caption) ->
                val btn =
                    button(caption) {
                        state.heatmapSlice = id
                        sliceButtons.forEachIndexed { idx, b ->
                            NativeUi.styleEditorialRailItem(b, sliceChoices[idx].first == state.heatmapSlice, ink, background)
                        }
                        heatmapView.requestLayout()
                        heatmapView.invalidate()
                    }.apply {
                        NativeUi.styleEditorialRailItem(this, state.heatmapSlice == id, ink, background)
                        textSize = 13f
                    }
                sliceButtons.add(btn)
                sliceRow.addView(btn)
            }
            val sliceLegendRow =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) }
                }
            sliceLegendRow.addView(sliceRow, LinearLayout.LayoutParams(0, -2, 1f))
            val hasGoal = current.optInt("goalMinutes", 0) > 0
            val legendRow =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL
                }
            legendRow.addView(
                ui.note(tr("少 ", "Less ")).apply {
                    textSize = 11.5f
                    setPadding(0, 0, dp(4), 0)
                },
            )
            val swatches =
                if (hasGoal) {
                    listOf(
                        ui.paper to ui.secondary,
                        ui.selectedSurface to ui.hairline,
                        ui.secondary to ui.secondary,
                        ui.primary to ui.primary,
                    )
                } else {
                    listOf(
                        ui.paper to ui.secondary,
                        ui.selectedSurface to ui.hairline,
                        ui.secondary to ui.secondary,
                    )
                }
            for ((fill, stroke) in swatches) {
                legendRow.addView(
                    View(activity).apply { setBackground(ui.shape(fill, stroke, 1)) },
                    LinearLayout.LayoutParams(dp(11), dp(11)).apply { marginEnd = dp(3) },
                )
            }
            legendRow.addView(
                ui.note(if (hasGoal) tr(" 达标", " Goal") else tr(" 多", " More")).apply {
                    textSize = 11.5f
                    setPadding(dp(2), 0, 0, 0)
                },
            )
            sliceLegendRow.addView(legendRow)
            heatmapSection.addView(sliceLegendRow)
            heatmapSection.addView(
                heatmapView,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(2)
                    bottomMargin = dp(4)
                },
            )
            heatmapSection.addView(
                ui.note(
                    tr(
                        "活跃日 ≥ 60 秒；点击热力图格子或月历日期可查看当天阅读书目。",
                        "Active ≥ 60s; tap any heatmap square or calendar day for details.",
                    ),
                ).apply { textSize = 12f },
            )
            root.addView(heatmapSection)

            val monthNav =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
            monthNav.addView(
                button(tr("‹ 上月", "‹ Prev")) { shiftMonth(-1) }.apply {
                    NativeUi.styleEditorialRailItem(this, false, ink, background)
                    textSize = 13f
                },
            )
            monthNav.addView(NativeUi.railSeparator(activity, background, heightDp = 14))
            monthNav.addView(
                button(tr("本月", "This mo.")) {
                    state.calendarMonth = today.take(7)
                    load()
                }.apply {
                    NativeUi.styleEditorialRailItem(this, false, ink, background)
                    textSize = 13f
                },
            )
            monthNav.addView(NativeUi.railSeparator(activity, background, heightDp = 14))
            monthNav.addView(
                button(tr("下月 ›", "Next ›")) { shiftMonth(1) }.apply {
                    NativeUi.styleEditorialRailItem(this, false, ink, background)
                    textSize = 13f
                },
            )
            val calendarSection = ui.editorialSection(tr("月历", "Calendar") + " · " + cal.getString("month"), trailing = monthNav)
            calendar(cal, today, calendarSection)
            root.addView(calendarSection)
            root.addView(NativeUi.colophonTailpiece(activity, "CALENDAR LEDGER · ${cal.getString("month")}", background))
        }
    }

    private fun pager(
        dto: JSONObject,
        offset: Int,
        move: (Int) -> Unit,
        parent: LinearLayout = root,
    ) {
        val total = dto.getInt("total")
        val limit = dto.getInt("limit")
        if (total == 0 || (total <= limit && offset == 0)) return
        val bar =
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, dp(10), 0, dp(4))
            }
        bar.addView(
            TextView(activity).apply {
                text = "${offset + 1}–${(offset + limit).coerceAtMost(total)} / $total"
                textSize = 12.5f
                typeface = NativeUi.monoTypeface(false)
                fontFeatureSettings = "tnum"
                setTextColor(ui.secondary)
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        bar.addView(
            NativeUi.outlinedActionButton(activity, tr("‹ 上页", "‹ Prev"), ink, ui.paper) {
                if (!closed && !saving) move((offset - limit).coerceAtLeast(0))
            }.apply {
                isEnabled = offset > 0
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) }
            },
        )
        bar.addView(
            NativeUi.outlinedActionButton(activity, tr("下页 ›", "Next ›"), ink, ui.paper) {
                if (!closed && !saving) move(offset + limit)
            }.apply {
                isEnabled = offset + limit < total
            },
        )
        parent.addView(bar)
    }

    private fun addBook(
        parent: LinearLayout,
        book: JSONObject,
        prefix: String = "",
    ) {
        val title = prefix + book.getString("title") + " · " + duration(book.getDouble("seconds"))
        val id = book.optString("bookId")
        if (book.isNull("bookId") ||
            id.isEmpty()
        ) {
            parent.addView(text(title))
        } else {
            parent.addView(
                ui.settingRow(prefix + book.getString("title"), duration(book.getDouble("seconds"))) {
                    if (!closed &&
                        !saving
                    ) {
                        navigate("/book/${android.net.Uri.encode(id)}")
                    }
                },
            )
        }
    }

    private fun calendar(
        data: JSONObject,
        today: String,
        parent: LinearLayout = root,
    ) {
        val grid = ui.column()
        val list = ui.column()
        val header =
            LinearLayout(activity).apply {
                this.background = NativeUi.bottomRuleBackground(activity, ui.paper, ui.hairline, 1)
                setPadding(0, dp(2), 0, dp(6))
            }
        listOf(tr("一", "Mon"), tr("二", "Tue"), tr("三", "Wed"), tr("四", "Thu"), tr("五", "Fri"), tr("六", "Sat"), tr("日", "Sun")).forEach {
            header.addView(
                ui.note(it).apply {
                    textSize = 12f
                    typeface = NativeUi.monoTypeface(false)
                    gravity = android.view.Gravity.CENTER
                    setPadding(0, dp(2), 0, dp(2))
                },
                LinearLayout.LayoutParams(0, -2, 1f),
            )
        }
        grid.addView(header)
        val rows = data.getJSONArray("rows")
        var monthTotalSec = 0.0
        var monthActiveDays = 0
        var monthMetDays = 0
        for (r in 0 until rows.length()) {
            val cells = rows.getJSONArray(r)
            for (c in 0 until cells.length()) {
                if (cells.isNull(c)) continue
                val d = cells.getJSONObject(c)
                val sec = d.getDouble("seconds")
                monthTotalSec += sec
                if (sec >= 60.0) monthActiveDays++
                if (d.optBoolean("met", false)) monthMetDays++
            }
        }
        parent.addView(
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2); bottomMargin = dp(10) }
                addView(
                    ui.editorialKpiCell(tr("本月累计", "Month time"), duration(monthTotalSec), showEndDivider = true),
                    LinearLayout.LayoutParams(0, -2, 1f),
                )
                addView(
                    ui.editorialKpiCell(tr("活跃天数", "Active"), "$monthActiveDays " + tr("天", "days"), showEndDivider = true),
                    LinearLayout.LayoutParams(0, -2, 1f),
                )
                addView(
                    ui.editorialKpiCell(tr("达标天数", "Goal met"), "$monthMetDays " + tr("天", "days"), showEndDivider = false),
                    LinearLayout.LayoutParams(0, -2, 1f),
                )
            },
        )
        for (r in 0 until rows.length()) {
            val row =
                LinearLayout(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) }
                }
            val cells = rows.getJSONArray(r)
            for (c in 0 until cells.length()) {
                val cell =
                    if (cells.isNull(c)) {
                        LinearLayout(activity).apply {
                            minimumHeight = dp(58)
                            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        }
                    } else {
                        val d = cells.getJSONObject(c)
                        val day = d.getString("day")
                        val sec = d.getDouble("seconds")
                        val met = d.optBoolean("met", false)
                        val active = sec >= 60.0
                        val isToday = day == today
                        val statusTag =
                            when {
                                met -> tr("达标", "Goal met")
                                active -> tr("活跃", "Active")
                                else -> tr("未满60秒", "<60s")
                            }
                        list.addView(
                            ui.settingRow(
                                "$day · $statusTag" + if (isToday) " · ${tr("今天", "Today")}" else "",
                                duration(sec),
                            ) { if (!closed && !saving) load(day) },
                        )
                        val fill =
                            when {
                                met -> ui.primary
                                active -> ui.sunkenSurface
                                else -> ui.paper
                            }
                        val fgColor = if (met) ui.paper else if (active) ui.primary else ui.secondary
                        val borderCol = if (isToday || met) ui.primary else ui.hairline
                        val strokeW = if (isToday) 2 else 1
                        val baseCellDrawable: android.graphics.drawable.Drawable =
                            if (active && !met && !isToday) {
                                val box = ui.shape(fill, borderCol, 1)
                                val bar = android.graphics.drawable.GradientDrawable().apply { setColor(ui.primary) }
                                android.graphics.drawable.LayerDrawable(arrayOf(box, bar)).apply {
                                    setLayerHeight(1, dp(2))
                                    setLayerGravity(1, android.view.Gravity.BOTTOM)
                                }
                            } else {
                                ui.shape(fill, borderCol, strokeW)
                            }
                        val fgStates =
                            android.content.res.ColorStateList(
                                arrayOf(intArrayOf(android.R.attr.state_pressed), intArrayOf()),
                                intArrayOf(ui.paper, fgColor),
                            )
                        val subFgStates =
                            android.content.res.ColorStateList(
                                arrayOf(intArrayOf(android.R.attr.state_pressed), intArrayOf()),
                                intArrayOf(ui.paper, if (met) ui.paper else ui.secondary),
                            )
                        LinearLayout(activity).apply {
                            orientation = LinearLayout.VERTICAL
                            gravity = android.view.Gravity.CENTER
                            minimumHeight = dp(58)
                            isClickable = true
                            isFocusable = true
                            this.background =
                                android.graphics.drawable.StateListDrawable().apply {
                                    addState(intArrayOf(android.R.attr.state_pressed), ui.shape(ui.primary, ui.primary, 2))
                                    addState(intArrayOf(android.R.attr.state_focused), ui.shape(fill, ui.primary, 2))
                                    addState(intArrayOf(), baseCellDrawable)
                                }
                            setPadding(dp(2), dp(6), dp(2), dp(6))
                            contentDescription = "$day ($statusTag): ${duration(sec)}"
                            setOnClickListener { if (!closed && !saving) load(day) }
                            addView(
                                TextView(activity).apply {
                                    text = day.takeLast(2)
                                    textSize = 13.5f
                                    typeface = NativeUi.monoTypeface(met || active || isToday)
                                    fontFeatureSettings = "tnum"
                                    gravity = android.view.Gravity.CENTER
                                    isDuplicateParentStateEnabled = true
                                    setTextColor(fgStates)
                                },
                            )
                            addView(
                                TextView(activity).apply {
                                    text = if (sec > 0.0) compactDuration(sec) else "·"
                                    textSize = 11f
                                    typeface = NativeUi.monoTypeface(false)
                                    fontFeatureSettings = "tnum"
                                    gravity = android.view.Gravity.CENTER
                                    isDuplicateParentStateEnabled = true
                                    setTextColor(subFgStates)
                                    setPadding(0, dp(2), 0, 0)
                                },
                            )
                        }
                    }
                row.addView(cell, LinearLayout.LayoutParams(0, -2, 1f).apply { if (c < cells.length() - 1) marginEnd = dp(6) })
            }
            grid.addView(row)
        }
        parent.addView(NativeStatsResponsive(activity, grid, list, 440))
    }

    private fun shift(delta: Int) {
        if (state.period !in listOf("week", "month", "year")) return
        val c = date(state.anchor)
        c.add(
            when (state.period) {
                "week" -> Calendar.DAY_OF_MONTH
                "month" -> Calendar.MONTH
                else -> Calendar.YEAR
            },
            if (state.period ==
                "week"
            ) {
                delta * 7
            } else {
                delta
            },
        )
        state.changePeriod(state.period, iso(c))
        load()
    }

    private fun shiftMonth(delta: Int) {
        val c = date(state.calendarMonth + "-01")
        c.add(Calendar.MONTH, delta)
        state.calendarMonth =
            iso(c).take(7)
        load()
    }

    private fun date(value: String) =
        Calendar.getInstance().apply {
            set(value.take(4).toInt(), value.substring(5, 7).toInt() - 1, value.takeLast(2).toInt(), 12, 0, 0)
        }

    private fun iso(c: Calendar) =
        String.format(Locale.ROOT, "%04d-%02d-%02d", c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH))

    private fun choose(
        options: List<String>,
        labels: List<String> = options,
        action: (String) -> Unit,
    ) {
        if (options.isEmpty()) return
        dialog?.dismiss()
        dayBody = null
        dayDialog = null
        val list = ui.column()
        lateinit var pickerDialog: NativeStatsSettingsDialog
        options.forEachIndexed { index, value ->
            list.addView(
                button(labels.getOrElse(index) { value }) {
                    pickerDialog.dismiss()
                    action(value)
                }.apply {
                    gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                        if (index < options.lastIndex) bottomMargin = dp(8)
                    }
                },
            )
        }
        pickerDialog =
            NativeStatsSettingsDialog(
                activity,
                tr("选择范围或年份", "Select option"),
                list,
                ui,
                listOf(AlertDialog.BUTTON_NEGATIVE to tr("取消", "Cancel")),
            ).also {
                dialog = it
                it.show()
            }
    }

    private fun createStyledDatePicker(
        title: String,
        year: Int,
        month: Int,
        day: Int,
        onDate: (Int, Int, Int) -> Unit,
    ): DatePickerDialog {
        val listener = DatePickerDialog.OnDateSetListener { _, y, m, d -> onDate(y, m, d) }
        @Suppress("DEPRECATION")
        val picker =
            runCatching {
                DatePickerDialog(activity, android.R.style.Theme_Holo_Light_Dialog_NoActionBar, listener, year, month, day)
            }.getOrElse {
                DatePickerDialog(activity, listener, year, month, day)
            }
        picker.setTitle(title)
        runCatching {
            @Suppress("DEPRECATION")
            picker.datePicker.calendarViewShown = false
            @Suppress("DEPRECATION")
            picker.datePicker.spinnersShown = true
        }
        picker.setCanceledOnTouchOutside(false)
        picker.setOnDismissListener { NativeUi.onDialogDismissRepaint() }
        picker.setOnShowListener {
            picker.window?.apply {
                setWindowAnimations(0)
                setDimAmount(0f)
            }
        }
        return picker
    }

    private fun range() {
        val c = date(state.anchor)
        val first =
            createStyledDatePicker(
                tr("选择开始日期", "Select start date"),
                c.get(Calendar.YEAR),
                c.get(Calendar.MONTH),
                c.get(Calendar.DAY_OF_MONTH),
            ) { y, m, d ->
                val from = String.format(Locale.ROOT, "%04d-%02d-%02d", y, m + 1, d)
                val second =
                    createStyledDatePicker(
                        tr("选择结束日期", "Select end date"),
                        y,
                        m,
                        d,
                    ) { ey, em, ed ->
                        val to = String.format(Locale.ROOT, "%04d-%02d-%02d", ey, em + 1, ed)
                        state.from = minOf(from, to)
                        state.to = maxOf(from, to)
                        state.changePeriod("range")
                        load()
                    }
                dialog = second
                second.show()
            }
        dialog = first
        first.show()
    }

    private fun pickDay() {
        val c = date(state.anchor)
        val picker =
            createStyledDatePicker(
                tr("选择日期", "Select date"),
                c.get(Calendar.YEAR),
                c.get(Calendar.MONTH),
                c.get(Calendar.DAY_OF_MONTH),
            ) { y, m, d ->
                load(String.format(Locale.ROOT, "%04d-%02d-%02d", y, m + 1, d))
            }
        dialog = picker
        picker.show()
    }

    private inner class YearHeatmap(
        private val columns: JSONArray,
    ) : View(activity) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var downX = 0f
        private var downY = 0f

        init {
            contentDescription =
                tr("年度阅读热力图，点击方块、月历或选日可查看当天详情。", "Year reading calendar heatmap; tap a cell or use month/day controls for day details.")
            val touchSlop = android.view.ViewConfiguration.get(activity).scaledTouchSlop.toFloat()
            setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        downX = ev.x
                        downY = ev.y
                        true
                    }
                    android.view.MotionEvent.ACTION_UP -> {
                        if (kotlin.math.abs(ev.x - downX) <= touchSlop && kotlin.math.abs(ev.y - downY) <= touchSlop) {
                            val tappedDay = dayAt(ev.x, ev.y)
                            if (!tappedDay.isNullOrEmpty() && !closed && !saving) {
                                load(tappedDay)
                            }
                        }
                        true
                    }
                    else -> false
                }
            }
        }

        private fun sliceRange(viewWidth: Int): IntRange {
            val count = columns.length()
            if (count <= 1) return 0 until count
            val half = count / 2
            val mode =
                if (state.heatmapSlice == "auto") {
                    if (viewWidth > 0 && viewWidth < dp(520)) "h2" else "all"
                } else {
                    state.heatmapSlice
                }
            return when (mode) {
                "h1" -> 0 until half.coerceAtLeast(1)
                "h2" -> half until count
                else -> 0 until count
            }
        }

        private fun leftLabelWidthPx(): Float = dp(22).toFloat()

        private fun dayAt(
            x: Float,
            y: Float,
        ): String? {
            if (columns.length() == 0 || width <= 0) return null
            val range = sliceRange(width)
            val span = (range.last - range.first + 1).coerceAtLeast(1)
            val topBand = dp(18).toFloat()
            val leftLabelW = leftLabelWidthPx()
            val availW = (width - leftLabelW).coerceAtLeast(1f)
            val cell = minOf(dp(22).toFloat(), availW / span)
            if (x < leftLabelW || y < topBand) return null
            val colOffset = ((x - leftLabelW) / cell).toInt()
            val rowOffset = ((y - topBand) / cell).toInt()
            val colIdx = range.first + colOffset
            if (colIdx !in range || rowOffset !in 0..6) return null
            val col = columns.optJSONArray(colIdx) ?: return null
            if (rowOffset >= col.length() || col.isNull(rowOffset)) return null
            return col.optJSONObject(rowOffset)?.optString("day")
        }

        override fun onMeasure(
            widthMeasureSpec: Int,
            heightMeasureSpec: Int,
        ) {
            val w = MeasureSpec.getSize(widthMeasureSpec)
            val desiredH =
                if (w > 0 && columns.length() > 0) {
                    val range = sliceRange(w)
                    val span = (range.last - range.first + 1).coerceAtLeast(1)
                    val leftLabelW = leftLabelWidthPx()
                    val availW = (w - leftLabelW).coerceAtLeast(1f)
                    val cell = minOf(dp(22).toFloat(), availW / span)
                    (dp(18) + cell * 7f + dp(6)).toInt()
                } else {
                    dp(140)
                }
            setMeasuredDimension(w, resolveSize(desiredH, heightMeasureSpec))
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (columns.length() == 0 || width <= 0) return
            val range = sliceRange(width)
            val span = (range.last - range.first + 1).coerceAtLeast(1)
            val topBand = dp(18).toFloat()
            val leftLabelW = leftLabelWidthPx()
            val availW = (width - leftLabelW).coerceAtLeast(1f)
            val cell = minOf(dp(22).toFloat(), availW / span)
            val inset = dp(1).toFloat().coerceAtLeast(1f)
            paint.typeface = NativeUi.monoTypeface(false)
            paint.textSize = 10.5f * resources.displayMetrics.scaledDensity
            val weekdayLabels = if (english) listOf("M", "", "W", "", "F", "", "S") else listOf("一", "", "三", "", "五", "", "日")
            paint.style = Paint.Style.FILL
            paint.color = ui.secondary
            paint.textAlign = Paint.Align.LEFT
            for (r in weekdayLabels.indices) {
                if (weekdayLabels[r].isNotEmpty()) {
                    canvas.drawText(weekdayLabels[r], 0f, topBand + r * cell + cell * 0.72f, paint)
                }
            }
            var lastMonth = ""
            var lastLabelX = -1000f
            val minLabelGap = dp(28).toFloat()
            for (rawX in range) {
                val drawX = rawX - range.first
                val column = columns.getJSONArray(rawX)
                var monthSample = ""
                for (y in 0 until column.length()) {
                    if (!column.isNull(y)) {
                        val obj = column.getJSONObject(y)
                        val dayVal = obj.optString("day")
                        if (monthSample.isEmpty() && dayVal.length >= 7) {
                            monthSample = dayVal.substring(5, 7)
                        }
                        val seconds = obj.getDouble("seconds")
                        val goalSec = current.optInt("goalMinutes", 0).coerceAtLeast(0) * 60.0
                        val level =
                            when {
                                seconds <= 0.0 -> 0
                                goalSec > 0.0 ->
                                    when {
                                        seconds < maxOf(60.0, goalSec * 0.5) -> 1
                                        seconds < goalSec -> 2
                                        else -> 3
                                    }
                                seconds < 900.0 -> 1
                                else -> 2
                            }
                        paint.color =
                            when (level) {
                                0 -> ui.paper
                                1 -> ui.selectedSurface
                                2 -> ui.secondary
                                else -> ui.primary
                            }
                        val left = leftLabelW + drawX * cell + inset
                        val top = topBand + y * cell + inset
                        val right = leftLabelW + (drawX + 1) * cell - inset
                        val bottom = topBand + (y + 1) * cell - inset
                        paint.style = Paint.Style.FILL
                        canvas.drawRect(left, top, right, bottom, paint)
                        if (level == 1) {
                            paint.color = ui.primary
                            canvas.drawCircle((left + right) / 2f, (top + bottom) / 2f, maxOf(1.5f, cell * 0.14f), paint)
                        } else if (level == 2) {
                            paint.color = ui.paper
                            paint.style = Paint.Style.STROKE
                            paint.strokeWidth = maxOf(1.2f, inset)
                            canvas.drawLine(left + inset, bottom - inset, right - inset, top + inset, paint)
                        }
                        if (level < 3) {
                            paint.color = ui.secondary
                            paint.style = Paint.Style.STROKE
                            paint.strokeWidth = inset
                            canvas.drawRect(left, top, right, bottom, paint)
                        }
                    }
                }
                val labelX = leftLabelW + drawX * cell + inset
                if (monthSample.isNotEmpty() && monthSample != lastMonth && labelX - lastLabelX >= minLabelGap) {
                    paint.style = Paint.Style.FILL
                    paint.color = ui.secondary
                    canvas.drawText(if (english) monthSample else "${monthSample}月", labelX, dp(12).toFloat(), paint)
                    lastMonth = monthSample
                    lastLabelX = labelX
                }
            }
        }
    }

    private fun showDay(day: JSONObject) {
        val reuse = dayBody != null && dialog === dayDialog && dayDialog?.isShowing == true
        val focusTitle = if (reuse) (dayDialog?.currentFocus as? Button)?.text?.toString() else null
        val form = if (reuse) dayBody!! else ui.column().also { dayBody = it }
        form.removeAllViews()
        form.addView(ui.metric(duration(day.getDouble("seconds")), day.getString("day")))
        val books = day.getJSONArray("books")
        for (i in 0 until books.length()) addBook(form, books.getJSONObject(i))
        val offset = day.getInt("offset")
        val total = day.getInt("totalBooks")
        val limit = day.getInt("limit")
        pager(JSONObject().put("total", total).put("limit", limit), offset, { load(day.getString("day"), it) }, form)
        if (books.length() == 0) form.addView(ui.note(tr("当天没有已记录的阅读时间。", "No recorded reading time on this day.")))
        if (focusTitle != null) {
            form.post {
                fun find(view: View): Button? {
                    if (view is Button && view.text.toString() == focusTitle && view.isEnabled) return view
                    if (view is android.view.ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i))?.let { return it }
                    return null
                }
                (find(form) ?: dayDialog?.getButton(AlertDialog.BUTTON_NEGATIVE))?.requestFocusFromTouch()
            }
        }
        if (!reuse) {
            dialog?.dismiss()
            dayDialog =
                NativeStatsSettingsDialog(
                    activity,
                    tr("当日详情", "Day details"),
                    form,
                    ui,
                    listOf(AlertDialog.BUTTON_NEGATIVE to tr("返回", "Back")),
                ).also { it.show() }
            dialog = dayDialog
        }
    }

    private fun quickPatchGoal(minutes: Int) {
        if (!confirmed || closed || saving) return
        if (current.optInt("goalMinutes", -1) == minutes) return
        saving = true
        goalButtons.forEach { it.isEnabled = false }
        val patch =
            JSONObject()
                .put("path", JSONArray().put("dailyGoalMinutes"))
                .put("before", JSONObject().put("present", true).put("value", current.get("goalBefore")))
                .put("after", JSONObject().put("present", true).put("value", minutes))
        request("action.settingsPatch", JSONObject().put("patches", JSONArray().put(patch))) { result, failure ->
            activity.runOnUiThread {
                saving = false
                if (!closed) {
                    goalButtons.forEach { it.isEnabled = true }
                    if (failure != null || result?.optBoolean("ok") != true) {
                        status.text = tr("目标保存失败：", "Goal save failed: ") + (failure ?: "settings_commit_unconfirmed")
                        repaint()
                    } else {
                        load()
                    }
                }
            }
        }
    }

    private fun editGoal() {
        if (!confirmed || closed || saving) return
        val input =
            ui.field().apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                setText(current.getInt("goalMinutes").toString())
                hint =
                    "0–1440 min"
            }
        val error = text("")
        val form =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(input)
                addView(error)
            }
        dayBody = null
        val alert: AlertDialog =
            NativeStatsSettingsDialog(
                activity,
                tr("每日目标（0 为不设目标）", "Daily goal (0 disables goal)"),
                form,
                ui,
                listOf(
                    AlertDialog.BUTTON_NEGATIVE to tr("取消", "Cancel"),
                    AlertDialog.BUTTON_NEUTRAL to tr("核对恢复", "Recovery"),
                    AlertDialog.BUTTON_POSITIVE to tr("保存", "Save"),
                ),
            )
        dialog = alert
        alert.setCanceledOnTouchOutside(false)
        alert.setOnShowListener {
            alert.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { if (!saving) recoverSettings() }
            alert.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (saving) return@setOnClickListener
                val value = input.text.toString().toIntOrNull()
                if (value == null || value !in 0..1440) {
                    error.text = tr("请输入 0–1440 之间的整数分钟。", "Enter whole minutes from 0 to 1440.")
                    return@setOnClickListener
                }
                saving = true
                alert.setCancelable(false)
                alert.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
                alert.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled =
                    false
                val patch =
                    JSONObject()
                        .put(
                            "path",
                            JSONArray().put("dailyGoalMinutes"),
                        ).put(
                            "before",
                            JSONObject().put("present", true).put("value", current.get("goalBefore")),
                        ).put("after", JSONObject().put("present", true).put("value", value))
                request("action.settingsPatch", JSONObject().put("patches", JSONArray().put(patch))) { result, failure ->
                    activity.runOnUiThread {
                        saving = false
                        if (!closed) {
                            alert.setCancelable(true)
                            alert.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                            alert.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled =
                                true
                            if (failure != null ||
                                result?.optBoolean("ok") != true
                            ) {
                                error.text = failure ?: "settings_commit_unconfirmed"
                            } else {
                                alert.dismiss()
                                load()
                            }
                        }
                    }
                }
            }
        }
        alert.show()
    }

    fun canLeave() = !saving

    fun isEditing() = saving || dialog?.isShowing == true

    fun handleBack(): Boolean {
        if (saving) return true
        if (dialog?.isShowing == true) {
            dialog?.dismiss()
            return true
        }
        return false
    }

    fun close() {
        closed = true
        epoch++
        dialog?.dismiss()
        dialog = null
    }
}
