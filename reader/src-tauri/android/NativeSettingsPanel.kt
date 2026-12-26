package io.pagewise.reader

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject

/** Typed native controls. Schema/presets and every durable mutation belong to the shared JS owners. */
internal class NativeSettingsPanel(
    private val activity: Activity,
    private val request: (String, JSONObject, NativePageReply) -> Unit,
    private val preferences: JSONObject,
    private val ink: Int,
    private val background: Int,
    private val changed: () -> Unit,
    private val repaint: () -> Unit,
    private val onLocalChange: () -> Unit = changed,
    private val onPreferencesSynced: (String) -> Unit = {},
) {
    private var closed = false
    private var busy = false
    private var recoveryNeeded = false
    private var dialog: AlertDialog? = null
    private var subDialog: AlertDialog? = null
    private var recoveryParent: AlertDialog? = null
    private var providers = JSONArray()
    private val ui = NativeStatsSettingsUi(activity, ink, background)
    private var pageLayout: NativeSettingsPageLayout? = null
    private var pageUiState: NativeSettingsUiState? = null
    private var frontLightStep = 10
    private val english = preferences.optString("language") == "en"
    private var statusView: TextView? = null
    private var recoveryBanner: View? = null
    private var searchField: EditText? = null
    private var searchResultsContainer: LinearLayout? = null
    private var groupHostsContainer: LinearLayout? = null
    private var searchQuery: String = ""
    private var cachedFieldsArray: JSONArray? = null
    private var refreshSearchResults: (() -> Unit)? = null
    private val navSummaryUpdaters = linkedMapOf<String, () -> Unit>()
    private val groupBuilders = linkedMapOf<String, () -> Unit>()
    private var feedbackEpoch = 0L
    private var waitingForWebReady = false
    private var retrySchemaLoader: (() -> Unit)? = null
    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    private fun tr(
        zh: String,
        en: String,
    ) = if (english) en else zh

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()

    private fun column() =
        LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }

    private fun text(
        value: String,
        size: Float = 14f,
    ) = ui.text(value, size)

    private fun button(
        title: String,
        action: () -> Unit,
    ) = ui.button(title) { if (!busy && !closed) action() }

    private fun perform(
        action: String,
        payload: JSONObject,
        success: (JSONObject) -> Unit,
        failure: (String) -> Unit,
    ) {
        if (busy || closed) return
        busy = true
        dialog?.setCancelable(false)
        dialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
        dialog?.getButton(AlertDialog.BUTTON_NEGATIVE)?.isEnabled = false
        val completed: NativePageReply = { result, error ->
            activity.runOnUiThread {
                busy = false
                if (!closed) {
                    dialog?.setCancelable(true)
                    dialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = true
                    dialog?.getButton(AlertDialog.BUTTON_NEGATIVE)?.isEnabled = true
                    if (error != null || result == null ||
                        !result.optBoolean("ok")
                    ) {
                        val errCode = error ?: result?.optString("code", "native_action_error") ?: "native_action_error"
                        if (errCode == "settings_recovery_required" || errCode == "native_settings_unsaved") {
                            recoveryNeeded = true
                        }
                        failure(errCode)
                    } else {
                        success(result)
                    }
                    repaint()
                }
            }
        }
        try {
            request("action.$action", payload, completed)
        } catch (_: Exception) {
            completed(null, "native_action_error")
        }
    }

    fun render(
        extraSections: Map<String, View> = emptyMap(),
        onSection: (String, View) -> Unit = { _, _ -> },
    ): View {
        val root = column()
        val status = text(tr("正在加载设置定义…", "Loading settings schema…"))
        root.addView(status)
        val recRow =
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.END
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(8) }
            }
        recRow.addView(
            button(tr("核对未保存设置 / 恢复", "Inspect unsaved settings / recovery")) { recovery() }.apply {
                textSize = 13f
                setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(6))
            },
        )
        root.addView(recRow)
        val applySchema: (JSONObject) -> Unit = { schema ->
            waitingForWebReady = false
            retrySchemaLoader = null
            cachedSchemaJson = schema
            groupBuilders.clear()
            root.removeAllViews()
            val recRowSettled =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.END
                    visibility = View.GONE
                    layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(8) }
                }
            recRowSettled.addView(
                button(tr("核对未保存设置 / 恢复", "Inspect unsaved settings / recovery")) { recovery() }.apply {
                    textSize = 13f
                    setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(6))
                },
            )
            root.addView(recRowSettled)
            val feedbackView =
                text("").apply {
                    visibility = View.GONE
                    setPadding(ui.dp(4), ui.dp(2), ui.dp(4), ui.dp(6))
                }
            statusView = feedbackView
            recoveryBanner = recRowSettled
            recRowSettled.visibility = if (recoveryNeeded) View.VISIBLE else View.GONE
            root.addView(feedbackView)
            providers = schema.getJSONArray("providers")
            val fields = schema.getJSONArray("fields")
            cachedFieldsArray = fields
            fun buildGroup(
                group: String,
                title: String,
                section: LinearLayout,
            ) {
                section.removeAllViews()
                section.addView(
                    ui.heading(title).apply {
                        textSize = 20f
                        background = NativeUi.bottomRuleBackground(activity, this@NativeSettingsPanel.background)
                        setPadding(0, ui.dp(2), 0, ui.dp(10))
                        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(8) }
                    },
                )
                extraSections[group]?.let { extra ->
                    (extra.parent as? android.view.ViewGroup)?.removeView(extra)
                    section.addView(extra)
                }
                if (extraSections.containsKey(group)) return
                if (group == "eink") {
                    renderEinkSchemaFields(section, fields)
                    renderEinkHardwareSection(section, fields)
                    return
                }
                if (group == "reading") {
                    val readerCfg = preferences.optJSONObject("reader") ?: JSONObject()
                    val previewSize = readerCfg.optDouble("fontSize", 18.0).toFloat().coerceIn(12f, 28f)
                    val previewLh = readerCfg.optDouble("lineHeight", 1.6).toFloat().coerceIn(1.1f, 2.6f)
                    val previewLs = readerCfg.optDouble("letterSpacing", 0.0).toFloat().coerceIn(0f, 0.3f)
                    val previewJustify = readerCfg.optBoolean("justify", false)
                    val previewFont = readerCfg.optString("fontFamily", "serif")
                    val einkOn = preferences.optJSONObject("readingMode")?.optJSONObject("eink")?.optBoolean("enabled") == true
                    val flowPaged = readerCfg.optString("flow", "paginated") != "scrolled"
                    val themeLight = readerCfg.optString("theme", "light") == "light"
                    val maxCols = readerCfg.optInt("maxColumnCount", 1)
                    val pdfPaged = preferences.optJSONObject("pdf")?.optString("mode") == "paged"
                    val alignLabel = if (previewJustify) tr("两端对齐", "Justify") else tr("左对齐", "Left")
                    val previewTypeface =
                        when {
                            previewFont.contains("sans", ignoreCase = true) -> android.graphics.Typeface.SANS_SERIF
                            previewFont.contains("mono", ignoreCase = true) -> NativeUi.monoTypeface(false)
                            else -> NativeUi.editorialTypeface(false)
                        }
                    val specimenTop = GradientDrawable().apply { setColor(ui.paper) }
                    val specimenRuleTop = GradientDrawable().apply { setColor(ui.hairline) }
                    val specimenRuleBottom = GradientDrawable().apply { setColor(ui.hairline) }
                    val specimenLeftInk = GradientDrawable().apply { setColor(ui.primary) }
                    val specimenBg =
                        android.graphics.drawable.LayerDrawable(arrayOf(specimenTop, specimenRuleTop, specimenRuleBottom, specimenLeftInk)).apply {
                            setLayerHeight(1, ui.dp(1))
                            setLayerGravity(1, android.view.Gravity.TOP)
                            setLayerHeight(2, ui.dp(1))
                            setLayerGravity(2, android.view.Gravity.BOTTOM)
                            setLayerWidth(3, ui.dp(3))
                            setLayerGravity(3, android.view.Gravity.START)
                            setLayerInset(3, 0, ui.dp(12), 0, ui.dp(12))
                        }
                    val sandbox =
                        ui.column().apply {
                            background = specimenBg
                            setPadding(ui.dp(14), ui.dp(12), ui.dp(8), ui.dp(6))
                            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(10) }
                            addView(
                                LinearLayout(activity).apply {
                                    orientation = LinearLayout.HORIZONTAL
                                    gravity = android.view.Gravity.CENTER_VERTICAL
                                    addView(
                                        TextView(activity).apply {
                                            text = tr("排版校准样张 · SPECIMEN", "TYPOGRAPHY SPECIMEN")
                                            textSize = 11.5f
                                            typeface = NativeUi.monoTypeface(true)
                                            setTextColor(ui.secondary)
                                        },
                                        LinearLayout.LayoutParams(0, -2, 1f),
                                    )
                                    addView(
                                        TextView(activity).apply {
                                            text = String.format(java.util.Locale.ROOT, "%.0fsp · %.1fx · %s", previewSize, previewLh, alignLabel)
                                            textSize = 11.5f
                                            typeface = NativeUi.monoTypeface(false)
                                            fontFeatureSettings = "tnum"
                                            setTextColor(ui.secondary)
                                        },
                                    )
                                },
                            )
                            addView(
                                TextView(activity).apply {
                                    text = "在现代数字阅读（Digital Typography）中，中文方块字与拉丁字母（如 Pagewise 渲染引擎）混排时，基线对齐、中西文自动间距与行高设定决定了长时间阅读的视觉舒适度。"
                                    textSize = previewSize
                                    typeface = previewTypeface
                                    letterSpacing = previewLs
                                    setLineSpacing(0f, previewLh)
                                    if (android.os.Build.VERSION.SDK_INT >= 26 && previewJustify) {
                                        justificationMode = android.text.Layout.JUSTIFICATION_MODE_INTER_WORD
                                    }
                                    setTextColor(ui.body)
                                    setPadding(0, ui.dp(10), 0, ui.dp(8))
                                },
                            )
                            val quickTuneRow =
                                NativeActionFlow(activity).apply {
                                    setPadding(0, ui.dp(2), 0, ui.dp(4))
                                }
                            quickTuneRow.addView(
                                button("A−") {
                                    stepReadingSetting(fields, "reading", "reader.fontSize", -1.0)
                                }.apply {
                                    NativeUi.styleEditorialRailItem(this, false, ink, this@NativeSettingsPanel.background)
                                    textSize = 13f
                                    isEnabled = previewSize > 12f
                                },
                            )
                            quickTuneRow.addView(
                                button("A+") {
                                    stepReadingSetting(fields, "reading", "reader.fontSize", 1.0)
                                }.apply {
                                    NativeUi.styleEditorialRailItem(this, false, ink, this@NativeSettingsPanel.background)
                                    textSize = 13f
                                    isEnabled = previewSize < 64f
                                },
                            )
                            quickTuneRow.addView(NativeUi.railSeparator(activity, this@NativeSettingsPanel.background))
                            quickTuneRow.addView(
                                button(tr("行距 −", "Line −")) {
                                    stepReadingSetting(fields, "reading", "reader.lineHeight", -0.1)
                                }.apply {
                                    NativeUi.styleEditorialRailItem(this, false, ink, this@NativeSettingsPanel.background)
                                    textSize = 13f
                                    isEnabled = previewLh > 1.05f
                                },
                            )
                            quickTuneRow.addView(
                                button(tr("行距 +", "Line +")) {
                                    stepReadingSetting(fields, "reading", "reader.lineHeight", 0.1)
                                }.apply {
                                    NativeUi.styleEditorialRailItem(this, false, ink, this@NativeSettingsPanel.background)
                                    textSize = 13f
                                    isEnabled = previewLh < 2.95f
                                },
                            )
                            addView(quickTuneRow)
                        }
                    section.addView(sandbox)
                    val presetRail =
                        NativeActionFlow(activity).apply {
                            background = NativeUi.bottomRuleBackground(activity, this@NativeSettingsPanel.background)
                            setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(8))
                            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(6) }
                        }
                    presetRail.addView(
                        TextView(activity).apply {
                            text = tr("快捷预设", "Presets")
                            textSize = 12f
                            typeface = NativeUi.monoTypeface(false)
                            setTextColor(ui.secondary)
                            setPadding(ui.dp(4), ui.dp(10), ui.dp(6), ui.dp(10))
                        },
                    )
                    val isEinkPreset = einkOn && flowPaged && themeLight
                    val isLargePreset = kotlin.math.abs(previewSize - 22f) < 0.5f && kotlin.math.abs(previewLh - 1.8f) < 0.05f && maxCols == 1
                    val isAcademicPreset = kotlin.math.abs(previewSize - 16f) < 0.5f && kotlin.math.abs(previewLh - 1.5f) < 0.05f && maxCols == 2 && pdfPaged
                    presetRail.addView(
                        button(tr("墨水屏专注", "E-Ink Focus")) {
                            applyReadingPreset(
                                fields,
                                tr("墨水屏专注", "E-Ink Focus"),
                                listOf(
                                    "readingMode.eink.enabled" to true,
                                    "reader.flow" to "paginated",
                                    "reader.theme" to "light",
                                ),
                            )
                        }.apply {
                            NativeUi.styleEditorialRailItem(this, isEinkPreset, ink, this@NativeSettingsPanel.background)
                            textSize = 13f
                        },
                    )
                    presetRail.addView(NativeUi.railSeparator(activity, this@NativeSettingsPanel.background))
                    presetRail.addView(
                        button(tr("大字护眼", "Large Print")) {
                            applyReadingPreset(
                                fields,
                                tr("大字护眼", "Large Print"),
                                listOf(
                                    "reader.fontSize" to 22,
                                    "reader.lineHeight" to 1.8,
                                    "reader.maxColumnCount" to 1,
                                ),
                            )
                        }.apply {
                            NativeUi.styleEditorialRailItem(this, isLargePreset, ink, this@NativeSettingsPanel.background)
                            textSize = 13f
                        },
                    )
                    presetRail.addView(NativeUi.railSeparator(activity, this@NativeSettingsPanel.background))
                    presetRail.addView(
                        button(tr("学术双栏", "Academic Two-Col")) {
                            applyReadingPreset(
                                fields,
                                tr("学术双栏", "Academic Two-Col"),
                                listOf(
                                    "reader.fontSize" to 16,
                                    "reader.lineHeight" to 1.5,
                                    "reader.maxColumnCount" to 2,
                                    "pdf.mode" to "paged",
                                ),
                            )
                        }.apply {
                            NativeUi.styleEditorialRailItem(this, isAcademicPreset, ink, this@NativeSettingsPanel.background)
                            textSize = 13f
                        },
                    )
                    section.addView(presetRail)
                }
                if (group == "ai") {
                    section.addView(
                        ui.settingRow(
                            tr("服务商", "Provider"),
                            provider()?.optString("label").orEmpty().ifEmpty { preferences.optString("aiProvider") },
                        ) {
                            if (!busy &&
                                !closed
                            ) {
                                selectProvider()
                            }
                        },
                    )
                    section.addView(
                        ui.note(
                            tr(
                                "只使用自有密钥；切换服务不复制密钥或新增伴读授权。",
                                "Own keys only. Switching providers never copies keys or grants companion consent.",
                            ),
                        ).apply {
                            setPadding(ui.dp(8), ui.dp(6), ui.dp(8), ui.dp(8))
                        },
                    )
                }
                for (i in 0 until fields.length()) {
                    val rule = fields.getJSONObject(i)
                    if (rule.getString("group") != group) continue
                    val path = rule.getJSONArray("path")
                    val parent = parentOf(path) ?: continue
                    val key = path.getString(path.length() - 1)
                    if (key == "localVoiceId") continue
                    if (!parent.has(key)) continue
                    val value = parent.get(key)
                    val label = rule.getString(if (english) "labelEn" else "label")
                    val summary =
                        if (key == "httpProxy") {
                            maskProxySummary(value.toString())
                        } else if (rule.optBoolean("secret")) {
                            if (value.toString().isEmpty()) tr("未设置", "Not set") else "••••••••"
                        } else {
                            value.toString().take(100)
                        }
                    val display = if (rule.optBoolean("secret")) summary else optionLabel(rule, value)
                    val isBool = rule.optString("kind") == "boolean"
                    val kind = rule.optString("kind")
                    val opts = if (kind == "enum") rule.optJSONArray("options") else null
                    val hasInlineEnum = kind == "enum" && opts != null && opts.length() in 2..5
                    val currentNum =
                        if (kind == "number" && !rule.optBoolean("secret")) {
                            (value as? Number)?.toDouble() ?: value.toString().toDoubleOrNull()
                        } else {
                            null
                        }
                    val hasInlineNumber = currentNum != null
                    val badgeState =
                        if (!isBool) {
                            ""
                        } else if (value == true || value.toString() == "true") {
                            "on"
                        } else {
                            "off"
                        }
                    val quickToggle: (() -> Unit)? =
                        if (isBool && !rule.optBoolean("secret")) {
                            {
                                if (!busy && !closed) {
                                    quickPatchBoolean(rule, value)
                                }
                            }
                        } else {
                            null
                        }
                    section.addView(
                        ui.settingRow(
                            label,
                            display,
                            badgeState,
                            quickToggle,
                            showBottomRule = !hasInlineEnum && !hasInlineNumber,
                        ) {
                            if (!busy &&
                                !closed
                            ) {
                                edit(rule, value)
                            }
                        },
                    )
                    if (hasInlineEnum && opts != null) {
                        val chipRow =
                            NativeActionFlow(activity).apply {
                                background = NativeUi.bottomRuleBackground(activity, this@NativeSettingsPanel.background)
                                setPadding(ui.dp(6), ui.dp(0), ui.dp(6), ui.dp(8))
                            }
                        for (j in 0 until opts.length()) {
                            val optVal = opts.get(j)
                            val selectedOpt = optVal.toString() == value.toString()
                            if (j > 0) chipRow.addView(NativeUi.railSeparator(activity, this@NativeSettingsPanel.background))
                            chipRow.addView(
                                button(optionLabel(rule, optVal)) {
                                    if (!selectedOpt) quickPatchValue(rule, value, optVal)
                                }.apply {
                                    NativeUi.styleEditorialRailItem(this, selectedOpt, ink, this@NativeSettingsPanel.background)
                                    textSize = 13f
                                },
                            )
                        }
                        section.addView(chipRow)
                    } else if (hasInlineNumber && currentNum != null) {
                        val minNum = rule.optDouble("min", 0.0)
                        val maxNum = rule.optDouble("max", 9999.0)
                        val isInt = rule.optBoolean("integer")
                        val step =
                            when (key) {
                                "dailyGoalMinutes", "autoReadSeconds" -> 5.0
                                "lineHeight", "ttsRate" -> 0.1
                                "letterSpacing" -> 0.02
                                else -> 1.0
                            }
                        val decLabel =
                            when {
                                step == 0.02 -> "−0.02"
                                step == 0.1 -> "−0.1"
                                else -> "−${step.toInt()}"
                            }
                        val incLabel =
                            when {
                                step == 0.02 -> "+0.02"
                                step == 0.1 -> "+0.1"
                                else -> "+${step.toInt()}"
                            }
                        val valLabel =
                            when {
                                isInt -> currentNum.toInt().toString()
                                step == 0.02 -> String.format(java.util.Locale.ROOT, "%.2f", currentNum)
                                else -> String.format(java.util.Locale.ROOT, "%.1f", currentNum)
                            }
                        val stepRow =
                            LinearLayout(activity).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL
                                background = NativeUi.bottomRuleBackground(activity, this@NativeSettingsPanel.background)
                                setPadding(ui.dp(8), 0, ui.dp(8), ui.dp(8))
                            }
                        stepRow.addView(
                            NativeUi.outlinedActionButton(activity, decLabel, ink, this@NativeSettingsPanel.background) {
                                if (!busy && !closed) {
                                    val candidate = (currentNum - step).coerceIn(minNum, maxNum)
                                    val nextVal: Any =
                                        if (isInt) candidate.toInt() else kotlin.math.round(candidate * 100.0) / 100.0
                                    if (nextVal.toString() != value.toString()) quickPatchValue(rule, value, nextVal)
                                }
                            }.apply {
                                isEnabled = currentNum > minNum + 0.0001
                                fontFeatureSettings = "tnum"
                            },
                            LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ui.dp(6) },
                        )
                        stepRow.addView(
                            TextView(activity).apply {
                                text = valLabel
                                textSize = 14f
                                typeface = NativeUi.monoTypeface(true)
                                fontFeatureSettings = "tnum"
                                setTextColor(ui.primary)
                                setPadding(ui.dp(8), 0, ui.dp(8), 0)
                            },
                        )
                        stepRow.addView(
                            NativeUi.outlinedActionButton(activity, incLabel, ink, this@NativeSettingsPanel.background) {
                                if (!busy && !closed) {
                                    val candidate = (currentNum + step).coerceIn(minNum, maxNum)
                                    val nextVal: Any =
                                        if (isInt) candidate.toInt() else kotlin.math.round(candidate * 100.0) / 100.0
                                    if (nextVal.toString() != value.toString()) quickPatchValue(rule, value, nextVal)
                                }
                            }.apply {
                                isEnabled = currentNum < maxNum - 0.0001
                                fontFeatureSettings = "tnum"
                            },
                        )
                        section.addView(stepRow)
                    }
                }
                if (group == "library") {
                    val libActions = NativeActionFlow(activity).apply { setPadding(0, ui.dp(12), 0, 0) }
                    libActions.addView(
                        NativeUi.outlinedActionButton(activity, tr("藏书每页显示数量", "Library page size"), ink, this@NativeSettingsPanel.background) {
                            if (!busy && !closed) libraryDisplay()
                        },
                    )
                    section.addView(libActions)
                }
                if (group == "reading") {
                    val readingActions = NativeActionFlow(activity).apply { setPadding(0, ui.dp(14), 0, ui.dp(4)) }
                    readingActions.addView(
                        NativeUi.outlinedActionButton(activity, tr("物理尺寸校准", "Physical display calibration"), ink, this@NativeSettingsPanel.background) {
                            if (!busy && !closed) calibration()
                        },
                    )
                    readingActions.addView(
                        NativeUi.outlinedActionButton(activity, tr("清除显示校准", "Clear display calibration"), ink, this@NativeSettingsPanel.background) {
                            if (!busy && !closed) {
                                confirmMutation(
                                    "settingsCalibrationClear",
                                    tr("清除手动尺标校准；不删除书籍或排版覆盖。", "Clear manual ruler calibration without deleting books or overrides."),
                                    tr("清除校准", "Clear calibration"),
                                )
                            }
                        },
                    )
                    readingActions.addView(
                        NativeUi.outlinedActionButton(activity, tr("恢复默认排版", "Reset reader typography"), ink, this@NativeSettingsPanel.background) {
                            if (!busy && !closed) {
                                confirmMutation(
                                    "settingsResetReader",
                                    tr(
                                        "仅恢复默认阅读排版；书籍、批注、密钥及单书/语言配置保留。",
                                        "Reset reader defaults only; books, notes, keys and book/language overrides remain.",
                                    ),
                                    tr("恢复默认排版", "Reset defaults"),
                                )
                            }
                        },
                    )
                    section.addView(readingActions)
                }
                if (group == "ai") {
                    val aiActions = NativeActionFlow(activity).apply { setPadding(0, ui.dp(14), 0, ui.dp(4)) }
                    aiActions.addView(
                        NativeUi.outlinedActionButton(activity, tr("测试 AI 连接（发送 OK 请求）", "Test AI connection (send OK request)"), ink, this@NativeSettingsPanel.background) {
                            if (!busy && !closed) probe("settingsTestAi")
                        },
                    )
                    provider()?.optString("docsUrl")?.takeIf { it.isNotEmpty() }?.let { url ->
                        aiActions.addView(
                            NativeUi.outlinedActionButton(activity, tr("服务商文档 / 获取密钥", "Provider documentation / keys"), ink, this@NativeSettingsPanel.background) {
                                if (!busy && !closed) openLink(url, status)
                            },
                        )
                    }
                    section.addView(aiActions)
                }
                if (group == "network") {
                    val netActions = NativeActionFlow(activity).apply { setPadding(0, ui.dp(14), 0, ui.dp(4)) }
                    netActions.addView(
                        NativeUi.outlinedActionButton(activity, tr("测试代理连接", "Test proxy connection"), ink, this@NativeSettingsPanel.background) {
                            if (!busy && !closed) probe("settingsTestProxy")
                        },
                    )
                    section.addView(netActions)
                }
            }
            for ((group, title) in listOf(
                "general" to tr("通用", "General"),
                "eink" to tr("墨水屏与硬件", "E-Ink & Hardware"),
                "folder" to tr("监控文件夹", "Monitored folder"),
                "library" to tr("藏书显示", "Library display"),
                "reading" to tr("阅读与声音", "Reading and speech"),
                "ai" to tr("AI 服务", "AI service"),
                "network" to tr("网络", "Network"),
                "data" to tr("数据", "Data"),
                "about" to tr("关于", "About"),
            )) {
                if (group in listOf("folder", "data", "about") && !extraSections.containsKey(group)) continue
                val section = ui.editorialSection(topRule = false)
                root.addView(section)
                onSection(group, section)
                groupBuilders[group] = { buildGroup(group, title, section) }
                buildGroup(group, title, section)
            }
            status.text = ""
            feedbackView.text = ""
            feedbackView.visibility = View.GONE
            repaint()
        }
        val retryRow =
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.START
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(8) }
            }
        var loadSchemaFn: (() -> Unit)? = null
        val retryBtn =
            button(tr("重试", "Retry")) {
                retryRow.visibility = View.GONE
                status.text = tr("正在加载设置定义…", "Loading settings schema…")
                loadSchemaFn?.invoke()
            }.apply {
                textSize = 13f
                setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(6))
            }
        retryRow.addView(retryBtn)
        root.addView(retryRow)
        val loadSchema: () -> Unit = {
            perform("settingsSchema", JSONObject(), { schema ->
                applySchema(schema)
                inspectRecoveryStateQuietly()
            }) { code ->
                if (code == "native_pages_not_ready") {
                    waitingForWebReady = true
                    status.text = tr("正在初始化设置引擎…", "Initializing settings…")
                    retryRow.visibility = View.GONE
                    mainHandler.postDelayed({
                        if (!closed && waitingForWebReady) {
                            retryRow.visibility = View.VISIBLE
                            repaint()
                        }
                    }, 8000L)
                } else {
                    waitingForWebReady = false
                    status.text = tr("设置定义加载失败：", "Schema load failed: ") + code
                    retryRow.visibility = View.VISIBLE
                }
            }
        }
        loadSchemaFn = loadSchema
        retrySchemaLoader = loadSchema
        val cached = cachedSchemaJson
        if (cached != null) {
            applySchema(cached)
            inspectRecoveryStateQuietly()
        } else {
            loadSchema()
        }
        return root
    }

    fun onWebReady() {
        activity.runOnUiThread {
            if (!closed && waitingForWebReady && !busy) {
                waitingForWebReady = false
                retrySchemaLoader?.invoke()
            }
        }
    }

    private fun inspectRecoveryStateQuietly() {
        try {
            request("action.settingsRecoveryInspect", JSONObject()) { inspectRes, err ->
                activity.runOnUiThread {
                    if (closed || err != null || inspectRes == null) return@runOnUiThread
                    val state = inspectRes.optString("state")
                    if (state == "decision_required" || state == "unresolved") {
                        markRecoveryRequired(state)
                    } else {
                        recoveryNeeded = false
                        recoveryBanner?.visibility = View.GONE
                    }
                    repaint()
                }
            }
        } catch (_: Exception) { /* non-blocking inspection */ }
    }

    fun markRecoveryRequired(code: String) {
        recoveryNeeded = true
        recoveryBanner?.visibility = View.VISIBLE
        statusView?.apply {
            text =
                tr(
                    "存在未确认的设置变更（$code），请点击「核对未保存设置 / 恢复」查看与处理。",
                    "Unconfirmed settings change ($code); tap Inspect / Recovery above.",
                )
            visibility = View.VISIBLE
        }
    }

    private fun syncPreferencesFromRaw(raw: String) {
        try {
            val parsed = JSONObject(raw)
            val existingKeys = mutableListOf<String>()
            val curKeys = preferences.keys()
            while (curKeys.hasNext()) existingKeys.add(curKeys.next())
            for (k in existingKeys) preferences.remove(k)
            val newKeys = parsed.keys()
            while (newKeys.hasNext()) {
                val k = newKeys.next()
                preferences.put(k, parsed.get(k))
            }
            onPreferencesSynced(raw)
            navSummaryUpdaters.values.forEach { it() }
        } catch (_: Exception) { /* ignore malformed raw */ }
    }

    private fun showSaveConfirmation(message: String) {
        val token = ++feedbackEpoch
        statusView?.apply {
            text = "✓ $message"
            visibility = View.VISIBLE
        }
        mainHandler.postDelayed({
            if (!closed && feedbackEpoch == token && statusView?.text?.startsWith("✓ ") == true) {
                statusView?.apply {
                    text = ""
                    visibility = View.GONE
                }
                repaint()
            }
        }, 2600L)
    }

    private fun handlePatchFailure(
        group: String,
        code: String,
        fallback: (() -> Unit)? = null,
    ) {
        if (code == "settings_conflict") {
            statusView?.apply {
                text = tr("检测到状态差异，正在同步最新设置…", "Syncing latest settings…")
                visibility = View.VISIBLE
            }
            try {
                request("state.settingsGet", JSONObject()) { stateRes, err ->
                    activity.runOnUiThread {
                        if (closed) return@runOnUiThread
                        val raw = if (err == null) stateRes?.optString("raw").orEmpty() else ""
                        if (raw.isNotEmpty()) {
                            syncPreferencesFromRaw(raw)
                            groupBuilders[group]?.invoke()
                            refreshSearchResults?.invoke()
                            statusView?.apply {
                                text = tr("已自动同步最新设置，请再次点击调整。", "Synced to latest settings; please tap again.")
                                visibility = View.VISIBLE
                            }
                        } else {
                            showInlineError(code)
                        }
                        repaint()
                    }
                }
            } catch (_: Exception) {
                showInlineError(code)
            }
            return
        }
        if (code == "settings_recovery_required" || code == "native_settings_unsaved") {
            markRecoveryRequired(code)
            return
        }
        showInlineError(code)
        fallback?.invoke()
    }

    private fun maskProxySummary(raw: String): String {
        if (raw.isBlank()) return tr("未设置", "Not set")
        val schemeIdx = raw.indexOf("://")
        val prefix = if (schemeIdx >= 0) raw.substring(0, schemeIdx + 3) else ""
        val rest = if (schemeIdx >= 0) raw.substring(schemeIdx + 3) else raw
        val atIdx = rest.lastIndexOf('@')
        val hostPart = if (atIdx >= 0) "•••@" + rest.substring(atIdx + 1) else rest
        return (prefix + hostPart).take(80)
    }

    private fun findRule(
        fields: JSONArray,
        pathDot: String,
    ): JSONObject? {
        for (i in 0 until fields.length()) {
            val r = fields.getJSONObject(i)
            val p = r.getJSONArray("path")
            val joined = (0 until p.length()).joinToString(".") { p.getString(it) }
            if (joined == pathDot) return r
        }
        return null
    }

    private fun showInlineError(code: String) {
        statusView?.apply {
            text = tr("保存失败：", "Save failed: ") + code
            visibility = View.VISIBLE
        }
    }

    private fun setPreferenceAtPath(
        path: JSONArray,
        value: Any,
    ) {
        var cur = preferences
        for (i in 0 until path.length() - 1) {
            val seg = path.getString(i)
            var child = cur.optJSONObject(seg)
            if (child == null) {
                child = JSONObject()
                cur.put(seg, child)
            }
            cur = child
        }
        cur.put(path.getString(path.length() - 1), value)
    }

    private fun requiresFullReload(path: JSONArray): Boolean {
        val joined = (0 until path.length()).joinToString(".") { path.getString(it) }
        return joined in setOf("language", "theme", "appearance", "readingMode.eink.enabled", "reader.theme")
    }

    private fun commitSinglePatch(
        group: String,
        path: JSONArray,
        afterValue: Any,
        result: JSONObject? = null,
        feedbackText: String? = null,
    ) {
        val syncedRaw = result?.optString("raw").orEmpty()
        if (syncedRaw.isNotEmpty()) {
            syncPreferencesFromRaw(syncedRaw)
        } else {
            setPreferenceAtPath(path, afterValue)
            navSummaryUpdaters.values.forEach { it() }
        }
        if (requiresFullReload(path)) {
            changed()
            return
        }
        groupBuilders[group]?.invoke()
        refreshSearchResults?.invoke()
        if (feedbackText != null) {
            showSaveConfirmation(feedbackText)
        } else {
            statusView?.apply {
                text = ""
                visibility = View.GONE
            }
        }
        repaint()
        onLocalChange()
    }

    private fun stepReadingSetting(
        fields: JSONArray,
        group: String,
        pathDot: String,
        delta: Double,
    ) {
        val rule = findRule(fields, pathDot) ?: return
        val path = rule.getJSONArray("path")
        val parent = parentOf(path) ?: return
        val key = path.getString(path.length() - 1)
        if (!parent.has(key)) return
        val currentVal = parent.get(key)
        val curNum = (currentVal as? Number)?.toDouble() ?: currentVal.toString().toDoubleOrNull() ?: return
        val minNum = rule.optDouble("min", 0.0)
        val maxNum = rule.optDouble("max", 100.0)
        val isInt = rule.optBoolean("integer")
        val candidate = (curNum + delta).coerceIn(minNum, maxNum)
        val nextVal: Any = if (isInt) kotlin.math.round(candidate).toLong() else kotlin.math.round(candidate * 100.0) / 100.0
        if (nextVal.toString() == currentVal.toString()) return
        val patch =
            JSONObject()
                .put("path", path)
                .put("before", JSONObject().put("present", true).put("value", currentVal))
                .put("after", JSONObject().put("present", true).put("value", nextVal))
        val label = rule.getString(if (english) "labelEn" else "label")
        perform("settingsPatch", JSONObject().put("patches", JSONArray().put(patch)), { res ->
            commitSinglePatch(group, path, nextVal, res, "$label → $nextVal")
        }, { code -> handlePatchFailure(group, code) })
    }

    private fun applyReadingPreset(
        fields: JSONArray,
        presetLabel: String,
        entries: List<Pair<String, Any>>,
    ) {
        val patches = JSONArray()
        var needsReload = false
        for ((pathDot, targetVal) in entries) {
            val rule = findRule(fields, pathDot) ?: continue
            val path = rule.getJSONArray("path")
            val parent = parentOf(path)
            val key = path.getString(path.length() - 1)
            val hasKey = parent != null && parent.has(key)
            val beforeVal = if (hasKey) parent!!.get(key) else null
            if (hasKey && beforeVal.toString() == targetVal.toString()) continue
            if (requiresFullReload(path)) needsReload = true
            patches.put(
                JSONObject()
                    .put("path", path)
                    .put("before", JSONObject().put("present", hasKey).apply { if (hasKey) put("value", beforeVal) })
                    .put("after", JSONObject().put("present", true).put("value", targetVal)),
            )
        }
        if (patches.length() == 0) {
            showSaveConfirmation(tr("已处于预设：$presetLabel", "Already on preset: $presetLabel"))
            repaint()
            return
        }
        perform("settingsPatch", JSONObject().put("patches", patches), { res ->
            val raw = res.optString("raw")
            if (raw.isNotEmpty()) syncPreferencesFromRaw(raw)
            if (needsReload) {
                changed()
            } else {
                groupBuilders["reading"]?.invoke()
                groupBuilders["eink"]?.invoke()
                refreshSearchResults?.invoke()
                showSaveConfirmation(tr("已应用预设：$presetLabel", "Preset applied: $presetLabel"))
                repaint()
                onLocalChange()
            }
        }, { code -> handlePatchFailure("reading", code) })
    }

    private fun renderEinkSchemaFields(
        section: LinearLayout,
        fields: JSONArray,
    ) {
        for (pathDot in listOf("readingMode.eink.enabled", "readingMode.eink.volumeKeysEnabled", "readingMode.eink.sleepCover")) {
            val rule = findRule(fields, pathDot) ?: continue
            val path = rule.getJSONArray("path")
            val parent = parentOf(path)
            val key = path.getString(path.length() - 1)
            val hasKey = parent != null && parent.has(key)
            val defaultVal = pathDot == "readingMode.eink.volumeKeysEnabled"
            val currentVal = if (parent != null && parent.has(key)) parent.optBoolean(key, defaultVal) else defaultVal
            val label = rule.getString(if (english) "labelEn" else "label")
            val badgeState = if (currentVal) "on" else "off"
            val display = optionLabel(rule, currentVal)
            val toggleAction = {
                if (!busy && !closed) {
                    val patch =
                        JSONObject()
                            .put("path", path)
                            .put(
                                "before",
                                JSONObject().put("present", hasKey).apply { if (hasKey) put("value", currentVal) },
                            ).put("after", JSONObject().put("present", true).put("value", !currentVal))
                    perform("settingsPatch", JSONObject().put("patches", JSONArray().put(patch)), { res ->
                        commitSinglePatch("eink", path, !currentVal, res, "$label → ${optionLabel(rule, !currentVal)}")
                    }, { code -> handlePatchFailure("eink", code) })
                }
            }
            section.addView(ui.settingRow(label, display, badgeState, toggleAction, click = toggleAction))
            if (pathDot == "readingMode.eink.enabled") {
                section.addView(
                    ui.note(
                        if (currentVal) {
                            tr(
                                "已启用墨水屏预设：纯黑白高对比、字重 +100、零动画翻页，可搭配前光或夜间模式使用。",
                                "E-Ink preset active: monochrome high contrast, +100 font weight, zero-motion refresh.",
                            )
                        } else {
                            tr(
                                "开启后自动切换纯黑白高对比、字重 +100 与无动画刷新（退出时自动恢复原排版）。",
                                "Automatically applies monochrome high contrast, +100 font weight, and zero-motion refresh.",
                            )
                        },
                    ),
                )
            }
        }
        val tapRule = findRule(fields, "readingMode.eink.tapZoneLayout")
        if (tapRule != null) {
            val tapPath = tapRule.getJSONArray("path")
            val tapParent = parentOf(tapPath)
            val tapKey = tapPath.getString(tapPath.length() - 1)
            val hasTap = tapParent != null && tapParent.has(tapKey)
            val currentTap = if (tapParent != null && tapParent.has(tapKey)) tapParent.optString(tapKey, "standard") else "standard"
            section.addView(
                ui.note(tapRule.getString(if (english) "labelEn" else "label")).apply {
                    setPadding(ui.dp(8), ui.dp(12), ui.dp(8), ui.dp(4))
                },
            )
            val tapRow =
                NativeActionFlow(activity).apply {
                    background = NativeUi.bottomRuleBackground(activity, this@NativeSettingsPanel.background)
                    setPadding(ui.dp(4), 0, ui.dp(4), ui.dp(8))
                }
            val opts = tapRule.optJSONArray("options") ?: JSONArray().put("standard").put("left").put("right")
            for (i in 0 until opts.length()) {
                val optVal = opts.getString(i)
                if (i > 0) tapRow.addView(NativeUi.railSeparator(activity, this@NativeSettingsPanel.background))
                tapRow.addView(
                    button(optionLabel(tapRule, optVal)) {
                        if (!busy && !closed && optVal != currentTap) {
                            val patch =
                                JSONObject()
                                    .put("path", tapPath)
                                    .put(
                                        "before",
                                        JSONObject().put("present", hasTap).apply { if (hasTap) put("value", currentTap) },
                                    ).put("after", JSONObject().put("present", true).put("value", optVal))
                            perform("settingsPatch", JSONObject().put("patches", JSONArray().put(patch)), { res ->
                                commitSinglePatch("eink", tapPath, optVal, res, "${tapRule.getString(if (english) "labelEn" else "label")} → ${optionLabel(tapRule, optVal)}")
                            }, { code -> handlePatchFailure("eink", code) })
                        }
                    }.apply {
                        NativeUi.styleEditorialRailItem(this, optVal == currentTap, ink, this@NativeSettingsPanel.background)
                        textSize = 13f
                    },
                )
            }
            section.addView(tapRow)
        }
    }

    private fun renderEinkHardwareSection(
        section: LinearLayout,
        fields: JSONArray,
    ) {
        val mainActivity = activity as? MainActivity
        val bridge = mainActivity?.onyxBridgeInstance()
        val epd = runCatching { JSONObject(bridge?.epdStatus() ?: "{}") }.getOrDefault(JSONObject())
        val fl = runCatching { JSONObject(bridge?.getFrontLightStateJson() ?: "{}") }.getOrDefault(JSONObject())
        val gcRule = findRule(fields, "readingMode.eink.gcIntervalPages")
        val einkObj = preferences.optJSONObject("readingMode")?.optJSONObject("eink")
        val interval = einkObj?.optInt("gcIntervalPages", epd.optInt("gcIntervalPages", 10)) ?: epd.optInt("gcIntervalPages", 10)
        section.addView(
            ui.note(tr("EPD 全屏清残影间隔（页数）", "EPD full-refresh (GC16) interval (pages)")).apply {
                setPadding(ui.dp(8), ui.dp(12), ui.dp(8), ui.dp(4))
            },
        )
        val gcRow =
            NativeActionFlow(activity).apply {
                background = NativeUi.bottomRuleBackground(activity, this@NativeSettingsPanel.background)
                setPadding(ui.dp(4), 0, ui.dp(4), ui.dp(8))
            }
        val gcPages = listOf(0, 5, 10, 15, 20, 30)
        gcPages.forEachIndexed { idx, pages ->
            val caption = if (pages == 0) tr("关闭", "Off") else "$pages" + tr(" 页", " p")
            if (idx > 0) gcRow.addView(NativeUi.railSeparator(activity, this@NativeSettingsPanel.background))
            gcRow.addView(
                button(caption) {
                    if (gcRule != null) {
                        val gcPath = gcRule.getJSONArray("path")
                        val hasGc = einkObj != null && einkObj.has("gcIntervalPages")
                        val prevGc = if (einkObj != null && hasGc) einkObj.getInt("gcIntervalPages") else 0
                        val patch =
                            JSONObject()
                                .put("path", gcPath)
                                .put(
                                    "before",
                                    JSONObject().put("present", hasGc).apply {
                                        if (hasGc) put("value", prevGc)
                                    },
                                ).put("after", JSONObject().put("present", true).put("value", pages))
                        perform("settingsPatch", JSONObject().put("patches", JSONArray().put(patch)), { res ->
                            bridge?.configureGcInterval(pages)
                            commitSinglePatch("eink", gcPath, pages, res, "GC16 → $caption")
                        }, { code ->
                            handlePatchFailure("eink", code)
                            groupBuilders["eink"]?.invoke()
                            repaint()
                        })
                    } else {
                        bridge?.configureGcInterval(pages)
                        groupBuilders["eink"]?.invoke()
                        repaint()
                    }
                }.apply {
                    fontFeatureSettings = "tnum"
                    NativeUi.styleEditorialRailItem(this, interval == pages, ink, this@NativeSettingsPanel.background)
                    textSize = 13f
                },
            )
        }
        section.addView(gcRow)
        section.addView(
            NativeUi.outlinedActionButton(activity, tr("立即全屏清残影 (GC16)", "Full Screen Refresh Now (GC16)"), ink, background) {
                mainActivity?.repaintManagementNow("gc")
            }.apply {
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(10); bottomMargin = ui.dp(10) }
            },
        )
        if (fl.optBoolean("supported", false)) {
            val flEnabled = fl.optBoolean("enabled", true)
            val ctmSupported = fl.optBoolean("ctmSupported", true)
            val cold = fl.optInt("cold", 45)
            val warm = fl.optInt("warm", 35)
            val summary =
                if (ctmSupported) {
                    tr("前光与双色温控制（冷光 $cold% · 暖光 $warm%）", "Frontlight & CTM (Cold $cold% · Warm $warm%)")
                } else {
                    tr("前光亮度控制（冷光 $cold%）", "Frontlight Brightness (Cold $cold%)")
                }
            section.addView(
                NativeUi.editorialSectionHeader(
                    activity,
                    summary,
                    ink,
                    background,
                    topRule = true,
                ),
            )
            val refreshEinkSection = {
                section.removeAllViews()
                section.addView(
                    ui.heading(tr("墨水屏与硬件", "E-Ink & Hardware")).apply {
                        textSize = 20f
                        background = NativeUi.bottomRuleBackground(activity, this@NativeSettingsPanel.background)
                        setPadding(0, ui.dp(2), 0, ui.dp(10))
                        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(8) }
                    },
                )
                renderEinkSchemaFields(section, fields)
                renderEinkHardwareSection(section, fields)
                repaint()
            }
            val presetRow =
                NativeActionFlow(activity).apply {
                    background = NativeUi.bottomRuleBackground(activity, this@NativeSettingsPanel.background)
                    setPadding(ui.dp(2), 0, ui.dp(2), ui.dp(8))
                    layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(8) }
                }
            presetRow.addView(
                button(if (flEnabled) tr("前光已开", "Light On") else tr("前光已关", "Light Off")) {
                    bridge?.setFrontLightEnabled(!flEnabled)
                    refreshEinkSection()
                }.apply {
                    NativeUi.styleEditorialRailItem(this, flEnabled, ink, this@NativeSettingsPanel.background)
                    textSize = 13f
                },
            )
            if (ctmSupported) {
                presetRow.addView(NativeUi.railSeparator(activity, this@NativeSettingsPanel.background))
                presetRow.addView(
                    button(tr("日间清透", "Daylight")) {
                        bridge?.setFrontLightEnabled(true)
                        bridge?.setColdLightPercent(55)
                        bridge?.setWarmLightPercent(15)
                        refreshEinkSection()
                    }.apply {
                        NativeUi.styleEditorialRailItem(this, flEnabled && cold == 55 && warm == 15, ink, this@NativeSettingsPanel.background)
                        textSize = 13f
                    },
                )
                presetRow.addView(
                    button(tr("夜间暖光", "Night Warm")) {
                        bridge?.setFrontLightEnabled(true)
                        bridge?.setColdLightPercent(15)
                        bridge?.setWarmLightPercent(75)
                        refreshEinkSection()
                    }.apply {
                        NativeUi.styleEditorialRailItem(this, flEnabled && cold == 15 && warm == 75, ink, this@NativeSettingsPanel.background)
                        textSize = 13f
                    },
                )
            }
            presetRow.addView(NativeUi.railSeparator(activity, this@NativeSettingsPanel.background))
            presetRow.addView(
                TextView(activity).apply {
                    text = tr("步长", "Step")
                    textSize = 12f
                    typeface = NativeUi.monoTypeface(false)
                    setTextColor(ui.secondary)
                    setPadding(ui.dp(4), ui.dp(10), ui.dp(2), ui.dp(10))
                },
            )
            for (s in listOf(1, 5, 10)) {
                presetRow.addView(
                    button("$s%") {
                        frontLightStep = s
                        refreshEinkSection()
                    }.apply {
                        fontFeatureSettings = "tnum"
                        NativeUi.styleEditorialRailItem(this, frontLightStep == s, ink, this@NativeSettingsPanel.background)
                        textSize = 13f
                    },
                )
            }
            section.addView(presetRow)
            var coldLabelView: TextView? = null
            var warmLabelView: TextView? = null
            var coldGaugeContainer: LinearLayout? = null
            var warmGaugeContainer: LinearLayout? = null
            var coldDecBtn: Button? = null
            var coldIncBtn: Button? = null
            var warmDecBtn: Button? = null
            var warmIncBtn: Button? = null
            fun updateLightGaugeInPlace(
                isWarm: Boolean,
                nextPercent: Int,
                enabled: Boolean,
            ) {
                val label = if (isWarm) coldLabelView.let { warmLabelView } else coldLabelView
                val container = if (isWarm) warmGaugeContainer else coldGaugeContainer
                val decBtn = if (isWarm) warmDecBtn else coldDecBtn
                val incBtn = if (isWarm) warmIncBtn else coldIncBtn
                label?.text =
                    if (isWarm) tr("暖光 $nextPercent%", "Warm $nextPercent%")
                    else tr("冷光 $nextPercent%", "Cold $nextPercent%")
                decBtn?.isEnabled = nextPercent > 0
                incBtn?.isEnabled = nextPercent < 100
                container?.let { host ->
                    host.removeAllViews()
                    host.addView(
                        ui.editorialFrontLightGauge(nextPercent, enabled),
                        LinearLayout.LayoutParams(-1, -2),
                    )
                }
            }
            var curCold = cold
            var curWarm = warm
            var curFlEnabled = flEnabled
            fun lightGaugeRow(
                labelText: String,
                percent: Int,
                isWarm: Boolean,
                onDec: () -> Unit,
                onInc: () -> Unit,
            ): LinearLayout =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4))
                    val labelView =
                        TextView(activity).apply {
                            text = labelText
                            textSize = 13f
                            typeface = NativeUi.monoTypeface(true)
                            fontFeatureSettings = "tnum"
                            setTextColor(ui.primary)
                        }
                    val gaugeSlot =
                        LinearLayout(activity).apply {
                            orientation = LinearLayout.VERTICAL
                            addView(
                                ui.editorialFrontLightGauge(percent, curFlEnabled),
                                LinearLayout.LayoutParams(-1, -2),
                            )
                        }
                    val decBtn =
                        NativeUi.outlinedActionButton(activity, "−$frontLightStep%", ink, this@NativeSettingsPanel.background) { onDec() }.apply {
                            isEnabled = percent > 0
                            fontFeatureSettings = "tnum"
                        }
                    val incBtn =
                        NativeUi.outlinedActionButton(activity, "+$frontLightStep%", ink, this@NativeSettingsPanel.background) { onInc() }.apply {
                            isEnabled = percent < 100
                            fontFeatureSettings = "tnum"
                        }
                    if (isWarm) {
                        warmLabelView = labelView
                        warmGaugeContainer = gaugeSlot
                        warmDecBtn = decBtn
                        warmIncBtn = incBtn
                    } else {
                        coldLabelView = labelView
                        coldGaugeContainer = gaugeSlot
                        coldDecBtn = decBtn
                        coldIncBtn = incBtn
                    }
                    addView(labelView, LinearLayout.LayoutParams(ui.dp(76), -2))
                    addView(
                        gaugeSlot,
                        LinearLayout.LayoutParams(0, -2, 1f).apply {
                            marginStart = ui.dp(8)
                            marginEnd = ui.dp(10)
                        },
                    )
                    addView(decBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ui.dp(6) })
                    addView(incBtn)
                }
            section.addView(
                lightGaugeRow(
                    tr("冷光 $cold%", "Cold $cold%"),
                    cold,
                    false,
                    {
                        curCold = (curCold - frontLightStep).coerceIn(0, 100)
                        bridge?.setColdLightPercent(curCold)
                        updateLightGaugeInPlace(false, curCold, curFlEnabled)
                    },
                    {
                        curFlEnabled = true
                        curCold = (curCold + frontLightStep).coerceIn(0, 100)
                        bridge?.setFrontLightEnabled(true)
                        bridge?.setColdLightPercent(curCold)
                        updateLightGaugeInPlace(false, curCold, curFlEnabled)
                    },
                ),
            )
            if (ctmSupported) {
                section.addView(
                    lightGaugeRow(
                        tr("暖光 $warm%", "Warm $warm%"),
                        warm,
                        true,
                        {
                            curWarm = (curWarm - frontLightStep).coerceIn(0, 100)
                            bridge?.setWarmLightPercent(curWarm)
                            updateLightGaugeInPlace(true, curWarm, curFlEnabled)
                        },
                        {
                            curFlEnabled = true
                            curWarm = (curWarm + frontLightStep).coerceIn(0, 100)
                            bridge?.setFrontLightEnabled(true)
                            bridge?.setWarmLightPercent(curWarm)
                            updateLightGaugeInPlace(true, curWarm, curFlEnabled)
                        },
                    ),
                )
            }
        }
    }

    fun renderPage(
        extraSections: Map<String, View>,
        requested: String?,
        state: NativeSettingsUiState,
    ): View {
        val sections = linkedMapOf<String, View>()
        val captions =
            listOf(
                "general" to tr("通用", "General"),
                "eink" to tr("墨水屏与硬件", "E-Ink & Hardware"),
                "folder" to tr("文件夹与扫描", "Folders and scans"),
                "library" to tr("书库显示", "Library display"),
                "reading" to tr("阅读与声音", "Reading and speech"),
                "ai" to tr("AI 服务", "AI service"),
                "network" to tr("网络", "Network"),
                "data" to tr("文件与数据", "Files and data"),
                "about" to tr("关于与帮助", "About and help"),
            )
        val incoming = if (requested == "library-display") "library" else requested
        if (incoming != null && captions.any { it.first == incoming }) {
            state.group = incoming
            state.directory = false
        }
        if (captions.none { it.first == state.group }) state.group = "general"
        val nav =
            ui.column().apply {
                setPadding(ui.dp(4), 0, ui.dp(4), ui.dp(16))
                addView(
                    ui.heading(tr("设置目录", "Settings directory")).apply {
                        background = NativeUi.bottomRuleBackground(activity, this@NativeSettingsPanel.background)
                        setPadding(ui.dp(10), ui.dp(6), ui.dp(10), ui.dp(10))
                    },
                )
            }
        val content = ui.column()
        val initialPosition = state.positions[state.group] ?: 0
        var restoring = true
        val contentScroll =
            NativeUi.configureEinkScroll(
                ScrollView(activity).apply {
                    isFillViewport = false
                    addView(content)
                    setOnScrollChangeListener { _, _, y, _, _ -> if (!restoring) state.positions[state.group] = y }
                },
            )
        val navScroll = NativeUi.configureEinkScroll(ScrollView(activity).apply { addView(nav) })
        val layout = NativeSettingsPageLayout(activity, navScroll, contentScroll).apply { directory = state.directory }
        pageLayout = layout
        pageUiState = state
        val navItems = linkedMapOf<String, LinearLayout>()

        fun select(group: String) {
            if (closed || busy) return
            val position = state.positions[group] ?: 0
            state.positions[state.group] = contentScroll.scrollY
            restoring = true
            state.group = group
            state.directory = false
            layout.directory = false
            sections.forEach { (id, view) -> view.visibility = if (id == group) View.VISIBLE else View.GONE }
            navItems.forEach { (id, itemView) ->
                val caption = captions.firstOrNull { it.first == id }?.second ?: id
                ui.updateEditorialNavItem(itemView, caption, "", selected = id == group)
                navSummaryUpdaters[id]?.invoke()
            }
            content.post {
                if (!closed && state.group == group) contentScroll.scrollTo(0, position)
                restoring = false
            }
        }
        val backToDirBtn =
            button(tr("← 返回设置目录", "← Settings directory")) {
                if (!closed && !busy) {
                    state.directory = true
                    layout.directory = true
                    navScroll.requestFocus()
                }
            }.apply {
                NativeUi.styleEditorialRailItem(this, false, ink, this@NativeSettingsPanel.background)
                gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(8) }
            }
        layout.onWideChanged = { isWide ->
            backToDirBtn.visibility = if (isWide) View.GONE else View.VISIBLE
        }
        fun groupSummaryText(id: String): String {
            val readerObj = preferences.optJSONObject("reader")
            val einkObj = preferences.optJSONObject("readingMode")?.optJSONObject("eink")
            return when (id) {
                "general" -> {
                    val lang = if (preferences.optString("language") == "en") "EN" else "中文"
                    val app = when (preferences.optString("appearance", "system")) {
                        "dark" -> tr("深色", "Dark")
                        "light" -> tr("浅色", "Light")
                        else -> tr("跟随系统", "System")
                    }
                    val goal = preferences.optInt("dailyGoalMinutes", 0)
                    if (goal > 0) "$lang · $app · ${goal}m" else "$lang · $app"
                }
                "eink" -> {
                    val on = if (einkObj?.optBoolean("enabled") == true) tr("已开启", "On") else tr("未开启", "Off")
                    val gc = einkObj?.optInt("gcIntervalPages", 10) ?: 10
                    "$on · GC ${gc}p"
                }
                "reading" -> {
                    val fs = readerObj?.optInt("fontSize", 18) ?: 18
                    val lh = readerObj?.optDouble("lineHeight", 1.6) ?: 1.6
                    val flow = if (readerObj?.optString("flow") == "scrolled") tr("滚动", "Scroll") else tr("分页", "Paged")
                    "${fs}sp · ${String.format(java.util.Locale.ROOT, "%.1f", lh)}x · $flow"
                }
                "ai" -> {
                    val prov = provider()?.optString("label").orEmpty().ifEmpty { preferences.optString("aiProvider", "—") }
                    val needsKey = provider()?.optBoolean("needsKey", true) ?: true
                    val hasKey = preferences.optString("aiApiKey").isNotBlank()
                    when {
                        !needsKey && !hasKey -> "$prov · ${tr("本地免密", "No key required")}"
                        hasKey -> "$prov · ${tr("已配密钥", "Key set")}"
                        else -> "$prov · ${tr("未设密钥", "No key")}"
                    }
                }
                "network" -> {
                    if (preferences.optString("httpProxy").isNotBlank()) tr("已配置代理", "Proxy set") else tr("直连", "Direct")
                }
                "folder" -> tr("扫描与权限", "Folder & scan")
                "library" -> tr("布局与页容", "Layout & page")
                "data" -> tr("备份与恢复", "Backup & restore")
                else -> tr("版本与手册", "Version & manual")
            }
        }
        val searchBoxRow =
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                background = NativeUi.editorialSearchBackground(activity, this@NativeSettingsPanel.background)
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(10) }
            }
        val searchInput =
            ui.field().apply {
                hint = tr("搜索设置项（字号、前光、翻页、AI、代理…）", "Search settings (font, light, paging, AI…)")
                textSize = 14f
                isSingleLine = true
                background = null
                setPadding(ui.dp(6), ui.dp(10), ui.dp(6), ui.dp(10))
                imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            }
        searchField = searchInput
        val clearSearchBtn =
            button("×") {
                searchInput.setText("")
                searchInput.clearFocus()
            }.apply {
                NativeUi.styleEditorialRailItem(this, false, ink, this@NativeSettingsPanel.background)
                textSize = 16f
                visibility = View.GONE
            }
        searchBoxRow.addView(searchInput, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = ui.dp(4) })
        searchBoxRow.addView(clearSearchBtn)
        content.addView(backToDirBtn)
        content.addView(searchBoxRow)
        val searchResults = ui.column().apply { visibility = View.GONE }
        searchResultsContainer = searchResults
        val groupHosts = ui.column()
        groupHostsContainer = groupHosts
        content.addView(searchResults)
        navSummaryUpdaters.clear()
        for ((id, caption) in captions) {
            val itemView =
                ui.editorialNavItem(caption, groupSummaryText(id), selected = state.group == id) { select(id) }
            navSummaryUpdaters[id] = {
                ui.updateEditorialNavItem(itemView, caption, groupSummaryText(id), selected = state.group == id)
            }
            navItems[id] = itemView
            nav.addView(itemView, LinearLayout.LayoutParams(-1, -2))
        }
        fun rebuildSearchResults() {
            val q = searchQuery.trim().lowercase(java.util.Locale.ROOT)
            clearSearchBtn.visibility = if (q.isEmpty()) View.GONE else View.VISIBLE
            if (q.isEmpty()) {
                searchResults.visibility = View.GONE
                searchResults.removeAllViews()
                groupHosts.visibility = View.VISIBLE
                return
            }
            searchResults.removeAllViews()
            searchResults.visibility = View.VISIBLE
            groupHosts.visibility = View.GONE
            val fields = cachedFieldsArray
            if (fields == null) return
            val groupNameMap = captions.toMap()
            var hits = 0
            val card = ui.editorialSection(tr("匹配设置项", "Matching settings"), topRule = false)
            for (i in 0 until fields.length()) {
                val rule = fields.getJSONObject(i)
                val path = rule.getJSONArray("path")
                val parent = parentOf(path) ?: continue
                val key = path.getString(path.length() - 1)
                if (key == "localVoiceId" || !parent.has(key)) continue
                val label = rule.getString(if (english) "labelEn" else "label")
                val labelAlt = rule.getString(if (english) "label" else "labelEn")
                val group = rule.optString("group")
                val groupTitle = groupNameMap[group] ?: group
                val pathStr = (0 until path.length()).joinToString(".") { path.getString(it) }
                if (!label.lowercase(java.util.Locale.ROOT).contains(q) &&
                    !labelAlt.lowercase(java.util.Locale.ROOT).contains(q) &&
                    !groupTitle.lowercase(java.util.Locale.ROOT).contains(q) &&
                    !pathStr.lowercase(java.util.Locale.ROOT).contains(q)
                ) {
                    continue
                }
                hits++
                val value = parent.get(key)
                val display =
                    if (key == "httpProxy") {
                        maskProxySummary(value.toString())
                    } else if (rule.optBoolean("secret")) {
                        if (value.toString().isEmpty()) tr("未设置", "Not set") else "••••••••"
                    } else {
                        optionLabel(rule, value)
                    }
                val isBool = rule.optString("kind") == "boolean"
                val badge =
                    if (!isBool) "" else if (value == true || value.toString() == "true") "on" else "off"
                val quickToggle: (() -> Unit)? =
                    if (isBool && !rule.optBoolean("secret")) {
                        { if (!busy && !closed) quickPatchBoolean(rule, value) }
                    } else {
                        null
                    }
                card.addView(
                    ui.settingRow("$groupTitle · $label", display, badge, quickToggle) {
                        if (!busy && !closed) edit(rule, value)
                    },
                )
            }
            if (hits == 0) {
                card.addView(ui.note(tr("没有匹配的设置项；可尝试输入“字号 / 前光 / 代理 / API / 语言”。", "No matching settings. Try font, light, proxy, API, or language.")))
            }
            searchResults.addView(card)
        }
        refreshSearchResults = { rebuildSearchResults() }
        var pendingSearchRunnable: Runnable? = null
        val searchHandler = android.os.Handler(android.os.Looper.getMainLooper())
        searchInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) {
                if (s != null && android.view.inputmethod.BaseInputConnection.getComposingSpanStart(s) >= 0) return
                val next = s?.toString() ?: ""
                if (next != searchQuery) {
                    searchQuery = next
                    pendingSearchRunnable?.let { searchHandler.removeCallbacks(it) }
                    if (next.isBlank()) {
                        rebuildSearchResults()
                        repaint()
                    } else {
                        val r = Runnable {
                            if (!closed) {
                                rebuildSearchResults()
                                repaint()
                            }
                        }
                        pendingSearchRunnable = r
                        searchHandler.postDelayed(r, 280L)
                    }
                }
            }
        })
        groupHosts.addView(
            render(extraSections) { id, view ->
                sections[id] = view
                view.visibility = if (id == state.group) View.VISIBLE else View.GONE
                if (id == state.group) {
                    content.post {
                        if (!closed) contentScroll.scrollTo(0, initialPosition)
                        restoring = false
                    }
                }
            },
        )
        content.addView(groupHosts)
        return layout
    }

    private fun optionLabel(
        rule: JSONObject,
        value: Any,
    ): String {
        val options = if (rule.optString("kind") == "boolean") JSONArray().put(false).put(true) else rule.optJSONArray("options")
        val index = options?.let { (0 until it.length()).firstOrNull { i -> it.get(i).toString() == value.toString() } }
        val labels = rule.optJSONArray(if (english) "optionLabelsEn" else "optionLabels")
        if (index != null && labels != null && index < labels.length()) return labels.getString(index)
        return when (value.toString()) {
            "true" -> tr("开启", "On")
            "false" -> tr("关闭", "Off")
            "zh" -> "中文"
            "en" -> "English"
            else -> value.toString().take(100)
        }
    }

    private fun parentOf(path: JSONArray): JSONObject? {
        var parent = preferences
        for (i in 0 until path.length() - 1) parent = parent.optJSONObject(path.getString(i)) ?: return null
        return parent
    }

    private fun provider(): JSONObject? =
        (0 until providers.length()).map { providers.getJSONObject(it) }.firstOrNull {
            it.optString("id") ==
                preferences.optString("aiProvider")
        }

    private fun modal(
        title: String,
        content: View,
        confirmLabel: String = tr("保存", "Save"),
        save: (AlertDialog) -> Unit,
    ): AlertDialog {
        dialog?.dismiss()
        val buttons =
            buildList {
                add(AlertDialog.BUTTON_NEGATIVE to tr("关闭（不撤销已提交操作）", "Close (does not cancel submitted work)"))
                if (recoveryNeeded) add(AlertDialog.BUTTON_NEUTRAL to tr("核对恢复", "Recovery"))
                add(AlertDialog.BUTTON_POSITIVE to confirmLabel)
            }
        val alert =
            NativeStatsSettingsDialog(
                activity,
                title,
                content,
                ui,
                buttons,
            )
        dialog = alert
        alert.setCanceledOnTouchOutside(false)
        alert.addOnDismiss { if (dialog === alert) dialog = null }
        alert.setOnShowListener {
            alert.getButton(AlertDialog.BUTTON_NEGATIVE)?.setOnClickListener { if (!busy) alert.dismiss() }
            alert.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener { if (!busy) save(alert) }
            alert.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener { if (!busy) recovery() }
        }
        alert.show()
        return alert
    }

    /** Shared recovery surface; deliberately independent of normal route/action barriers. */
    fun showRecovery() {
        if (closed || busy || dialog?.isShowing == true) return
        recovery()
    }

    private fun recovery() {
        if (busy || closed || recoveryParent != null) return
        val parent = dialog
        val form = column()
        val status =
            text(tr("只查询回执及当前设置；不会重发、撤销或丢弃输入。", "Inspect receipts and current settings only; no replay, cancellation or input discard."))
        var token: String? = null
        var retryable = false
        var resolved = false
        val alert =
            NativeStatsSettingsDialog(
                activity,
                tr("设置恢复", "Settings recovery"),
                form,
                ui,
                listOf(AlertDialog.BUTTON_NEGATIVE to tr("返回原输入", "Return to input")),
            )
        recoveryParent = parent
        dialog = alert
        alert.setCanceledOnTouchOutside(false)
        alert.addOnDismiss {
            if (dialog === alert) dialog = if (!closed && parent?.isShowing == true) parent else null
            recoveryParent = null
        }

        fun display(report: JSONObject) {
            token = report.optJSONObject("decision")?.optString("token")
            retryable = report.optJSONObject("decision")?.optBoolean("retryable") == true
            val state = report.optString("state")
            resolved = state == "clean"
            recoveryNeeded = state == "decision_required" || state == "unresolved"
            status.text =
                when (state) {
                    "clean" -> {
                        tr(
                            "结果已核对，无待处理编辑。原窗口输入仍保留；可返回，或明确关闭原输入并刷新。",
                            "Outcome resolved; no retained edits. Original form input is still retained. Return, or explicitly close that input and refresh.",
                        )
                    }

                    "decision_required" -> {
                        val paths = report.optJSONArray("unsavedPaths") ?: JSONArray()
                        val failed = report.optJSONArray("failedCommits") ?: JSONArray()
                        tr("结果已核对。未保存路径数：", "Outcome resolved. Unsaved paths: ") + paths.length() +
                            tr("；失败提交数：", "; failed commits: ") + failed.length() +
                            tr(
                                "。已明确拒绝的提交不会自行重试。重新应用使用当前设置；不重放服务商/密钥/授权快照。结构编辑可能需要重新输入。丢弃仅删除已知内存草稿，不取消已接受的提交。",
                                ". Known rejected commits are not retried automatically. Reapply uses current settings, not provider/key/consent snapshots. Structural edits may require re-entry. Discard drops known in-memory drafts only; it cannot cancel accepted work.",
                            )
                    }

                    "unresolved" -> {
                        tr(
                            "提交结果未知（无回执不等于未保存）。只能再次核对，不能重发或丢弃；已接受的操作不会被取消。",
                            "Commit outcome unknown (no receipt does not mean unsaved). Inspect again only; no retry or discard, and accepted work is not cancelled.",
                        )
                    }

                    else -> {
                        tr(
                            "暂时无法核对，输入仍保留。恢复查询可用后再次核对；不能推断提交失败。",
                            "Inspection unavailable; input retained. Inspect again when available; do not assume rejection.",
                        )
                    }
                }
        }

        fun inspect() {
            token = null
            resolved = false
            perform("settingsRecoveryInspect", JSONObject(), { display(it) }, {
                status.text = tr("核对未完成；输入保留，请稍后再核对。", "Inspection incomplete; input retained. Inspect again later.")
            })
        }

        fun decide(choice: String) {
            val selected = token
            if (selected == null || (choice == "retry" && !retryable)) {
                status.text = tr("请先重新核对；结构编辑须丢弃后重新输入。", "Inspect first; unsupported structural edits require discard and re-entry.")
                return
            }
            token = null
            resolved = false
            perform("settingsRecoveryDecide", JSONObject().put("token", selected).put("choice", choice).put("confirm", true), {
                display(it)
            }, {
                status.text =
                    tr(
                        "决定未完成或设置已变化。草稿保留，请重新核对后再选择；不能将关闭视为取消。",
                        "Decision incomplete or settings changed. Drafts retained; inspect again before choosing. Closing is not cancellation.",
                    )
            })
        }
        form.addView(status)
        form.addView(button(tr("仅重新核对", "Inspect only")) { inspect() })
        form.addView(button(tr("明确重新应用保留编辑", "Explicitly reapply retained edits")) { decide("retry") })
        form.addView(button(tr("明确丢弃已知内存草稿", "Explicitly discard known in-memory drafts")) { decide("discard") })
        form.addView(
            button(tr("完成并刷新（关闭原输入）", "Finish and refresh (close original input)")) {
                if (resolved) {
                    alert.dismiss()
                    parent?.dismiss()
                    changed()
                }
            },
        )
        alert.show()
        inspect()
    }

    private fun quickPatchValue(
        rule: JSONObject,
        before: Any,
        afterValue: Any,
    ) {
        val path = rule.getJSONArray("path")
        val group = rule.optString("group")
        val patch =
            JSONObject()
                .put("path", path)
                .put("before", JSONObject().put("present", true).put("value", before))
                .put("after", JSONObject().put("present", true).put("value", afterValue))
        perform("settingsPatch", JSONObject().put("patches", JSONArray().put(patch)), { res ->
            commitSinglePatch(group, path, afterValue, res, "${rule.getString(if (english) "labelEn" else "label")} → ${optionLabel(rule, afterValue)}")
        }, { code ->
            handlePatchFailure(group, code) {
                edit(rule, before)
            }
        })
    }

    private fun quickPatchBoolean(
        rule: JSONObject,
        before: Any,
    ) {
        val currentBool = before == true || before.toString() == "true"
        val nextBool = !currentBool
        val path = rule.getJSONArray("path")
        val group = rule.optString("group")
        val patch =
            JSONObject()
                .put("path", path)
                .put("before", JSONObject().put("present", true).put("value", currentBool))
                .put("after", JSONObject().put("present", true).put("value", nextBool))
        perform("settingsPatch", JSONObject().put("patches", JSONArray().put(patch)), { res ->
            commitSinglePatch(group, path, nextBool, res, "${rule.getString(if (english) "labelEn" else "label")} → ${optionLabel(rule, nextBool)}")
        }, { code ->
            handlePatchFailure(group, code) {
                edit(rule, before)
            }
        })
    }

    private fun edit(
        rule: JSONObject,
        before: Any,
    ) {
        val path = rule.getJSONArray("path")
        val label = rule.getString(if (english) "labelEn" else "label")
        val form = column()
        val error = text("")
        var secretVisible = false
        val input =
            ui.field().apply {
                setText(before.toString())
                isSingleLine = true
                inputType =
                    when {
                        rule.optBoolean("secret") -> {
                            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                        }

                        rule.getString("kind") == "number" -> {
                            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or
                                InputType.TYPE_NUMBER_FLAG_SIGNED
                        }

                        else -> {
                            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                        }
                    }
            }
        form.addView(input)
        if (rule.optBoolean("secret")) {
            lateinit var revealBtn: Button
            revealBtn =
                button(tr("显示明文", "Show value")) {
                    secretVisible = !secretVisible
                    val selStart = input.selectionStart.coerceAtLeast(0)
                    val selEnd = input.selectionEnd.coerceAtLeast(0)
                    input.inputType =
                        if (secretVisible) {
                            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                        } else {
                            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                        }
                    input.setSelection(selStart.coerceAtMost(input.text.length), selEnd.coerceAtMost(input.text.length))
                    revealBtn.text = if (secretVisible) tr("隐藏明文", "Hide value") else tr("显示明文", "Show value")
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(6) }
                }
            form.addView(revealBtn)
        }
        form.addView(error)
        if (path.length() == 1 && path.getString(0) == "aiModel") {
            val models = provider()?.optJSONArray("models") ?: JSONArray()
            if (models.length() > 0) {
                form.addView(
                    button(tr("选择预设模型", "Choose preset model")) {
                        val pickerForm = column()
                        lateinit var pickerDialog: NativeStatsSettingsDialog
                        for (mIndex in 0 until models.length()) {
                            val item = models.getJSONObject(mIndex)
                            val modelId = item.getString("id")
                            pickerForm.addView(
                                button(item.getString("label")) {
                                    input.setText(modelId)
                                    pickerDialog.dismiss()
                                }.apply {
                                    gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                                    layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                                        if (mIndex < models.length() - 1) bottomMargin = ui.dp(6)
                                    }
                                },
                            )
                        }
                        pickerDialog =
                            NativeStatsSettingsDialog(
                                activity,
                                tr("预设模型", "Preset model"),
                                pickerForm,
                                ui,
                                listOf(AlertDialog.BUTTON_NEGATIVE to tr("取消", "Cancel")),
                            ).also { dlg ->
                                subDialog = dlg
                                dlg.addOnDismiss { if (subDialog === dlg) subDialog = null }
                                dlg.show()
                            }
                    },
                )
            }
        }
        if (path.length() == 2 && path.getString(0) == "reader" && path.getString(1) == "fontFamily") {
            val presetRow = NativeActionFlow(activity)
            for ((fontVal, fontCap) in listOf(
                "auto" to tr("自动", "Auto"),
                "songti" to tr("宋体 / 衬线", "Songti / Serif"),
                "sans" to tr("无衬线黑体", "Sans-serif"),
                "mono" to tr("等宽体", "Monospace"),
            )) {
                presetRow.addView(
                    button(fontCap) { input.setText(fontVal) },
                )
            }
            form.addView(presetRow)
        } else if (path.length() == 1 && (path.getString(0) == "edgeVoice" || path.getString(0) == "ttsVoice")) {
            val presetRow = NativeActionFlow(activity)
            for (voiceId in listOf("zh-TW-HsiaoChenNeural", "zh-CN-XiaoxiaoNeural", "zh-CN-YunxiNeural", "en-US-JennyNeural")) {
                presetRow.addView(
                    button(voiceId) { input.setText(voiceId) },
                )
            }
            form.addView(presetRow)
        }
        val options = if (rule.getString("kind") == "boolean") JSONArray().put(false).put(true) else rule.optJSONArray("options")
        if (options != null) {
            input.visibility = View.GONE
            val choices = android.widget.RadioGroup(activity)
            for (i in 0 until options.length()) {
                choices.addView(
                    android.widget.RadioButton(activity).apply {
                        id = View.generateViewId()
                        tag = i
                        text = optionLabel(rule, options.get(i))
                        textSize = 16f
                        setTextColor(ui.body)
                        minimumHeight = dp(56)
                        minimumWidth = dp(48)
                        buttonTintList =
                            android.content.res.ColorStateList
                                .valueOf(ui.primary)
                        isChecked = options.get(i).toString() == before.toString()
                    },
                )
            }
            choices.setOnCheckedChangeListener { group, id ->
                val selected = group.findViewById<android.widget.RadioButton>(id)?.tag as? Int
                if (selected != null) input.setText(options.get(selected).toString())
            }
            form.addView(choices)
        }
        modal(label, form) { alert ->
            val raw = input.text.toString()
            val value: Any =
                when (rule.getString("kind")) {
                    "boolean" -> {
                        raw == "true"
                    }

                    "enum" -> {
                        (0 until (options?.length() ?: 0)).map { options!!.get(it) }.firstOrNull { it.toString() == raw }
                            ?: run {
                                error.text = "invalid_setting_value"
                                return@modal
                            }
                    }

                    "number" -> {
                        val number = raw.toDoubleOrNull()
                        if (number == null || !number.isFinite() || number < rule.getDouble("min") || number > rule.getDouble("max") ||
                            (rule.optBoolean("integer") && number != kotlin.math.floor(number))
                        ) {
                            error.text = "invalid_setting_value"
                            return@modal
                        }
                        if (rule.optBoolean("integer")) number.toLong() else number
                    }

                    else -> {
                        raw
                    }
                }
            val patch =
                JSONObject()
                    .put(
                        "path",
                        path,
                    ).put(
                        "before",
                        JSONObject().put("present", true).put("value", before),
                    ).put("after", JSONObject().put("present", true).put("value", value))
            perform("settingsPatch", JSONObject().put("patches", JSONArray().put(patch)), { res ->
                alert.dismiss()
                commitSinglePatch(rule.optString("group"), path, value, res, "$label → ${optionLabel(rule, value)}")
            }, { code ->
                if (code == "settings_conflict") {
                    alert.dismiss()
                    handlePatchFailure(rule.optString("group"), code)
                } else {
                    error.text = code
                }
            })
        }
    }

    private fun libraryDisplay() {
        perform("librarySessionGet", JSONObject(), { result ->
            var selected = result.getJSONObject("session").getInt("pageSize")
            val form = column()
            val error = text("")
            form.addView(text(tr("现有每页数量：", "Current page size: ") + selected))
            val choices = android.widget.RadioGroup(activity)
            for (size in listOf(12, 24)) {
                choices.addView(
                    android.widget.RadioButton(activity).apply {
                        id = size
                        text = size.toString()
                        textSize = 16f
                        minimumHeight = ui.dp(48)
                        minimumWidth = ui.dp(48)
                        setTextColor(ink)
                        buttonTintList = android.content.res.ColorStateList.valueOf(ui.primary)
                    },
                )
            }
            if (selected in listOf(12, 24)) choices.check(selected)
            choices.setOnCheckedChangeListener { _, value -> selected = value }
            form.addView(choices)
            form.addView(error)
            modal(tr("藏书显示", "Library display"), form) { alert ->
                if (selected !in listOf(12, 24)) {
                    error.text = "invalid_setting_value"
                    return@modal
                }
                perform(
                    "librarySessionSave",
                    JSONObject().put(
                        "session",
                        JSONObject()
                            .put(
                                "pageSize",
                                selected,
                            ).put("page", 1)
                            .put("orderedBookIds", JSONArray())
                            .put("returnedFromReader", false),
                    ),
                    { res ->
                        alert.dismiss()
                        val raw = res.optString("raw")
                        if (raw.isNotEmpty()) syncPreferencesFromRaw(raw)
                        changed()
                    },
                    { error.text = it },
                )
            }
        }, { code -> modal(tr("显示设置未完成", "Display setting unavailable"), text(code)) { it.dismiss() } })
    }

    private fun selectProvider() {
        val form = column()
        val error = text("")
        var selected =
            (0 until providers.length()).firstOrNull { providers.getJSONObject(it).getString("id") == preferences.optString("aiProvider") }
                ?: -1
        val choices = android.widget.RadioGroup(activity)
        for (i in 0 until providers.length()) {
            choices.addView(
                android.widget.RadioButton(activity).apply {
                    id = i + 1
                    text =
                        providers.getJSONObject(i).getString("label")
                    textSize = 16f
                    minimumHeight = ui.dp(48)
                    minimumWidth = ui.dp(48)
                    setTextColor(ink)
                    buttonTintList = android.content.res.ColorStateList.valueOf(ui.primary)
                },
            )
        }
        if (selected >= 0) choices.check(selected + 1)
        choices.setOnCheckedChangeListener { _, id -> selected = id - 1 }
        form.addView(choices)
        form.addView(error)
        modal(tr("切换 AI 服务", "Switch AI provider"), form) { alert ->
            if (selected !in 0 until providers.length()) {
                error.text = "invalid_provider"
                return@modal
            }
            val nextProvider = providers.getJSONObject(selected).getString("id")
            perform("selectAiProvider", JSONObject().put("provider", nextProvider), { res ->
                alert.dismiss()
                val raw = res.optString("raw")
                if (raw.isNotEmpty()) {
                    syncPreferencesFromRaw(raw)
                } else {
                    preferences.put("aiProvider", nextProvider)
                    navSummaryUpdaters.values.forEach { it() }
                }
                if (groupBuilders.containsKey("ai")) {
                    groupBuilders["ai"]?.invoke()
                    refreshSearchResults?.invoke()
                    showSaveConfirmation(tr("已切换 AI 服务商", "AI provider switched"))
                    repaint()
                    onLocalChange()
                } else {
                    changed()
                }
            }, { code ->
                error.text =
                    code
            })
        }
    }

    private fun confirmMutation(
        action: String,
        explanation: String,
        confirmLabel: String = tr("确认", "Confirm"),
    ) {
        val form = column()
        val error = text("")
        form.addView(text(explanation))
        form.addView(error)
        modal(confirmLabel, form, confirmLabel = confirmLabel) { alert ->
            perform(action, JSONObject().put("confirm", true), { res ->
                alert.dismiss()
                val raw = res.optString("raw")
                if (raw.isNotEmpty()) syncPreferencesFromRaw(raw)
                changed()
            }, {
                error.text =
                    it
            })
        }
    }

    private fun calibration() {
        val form = column()
        val error = text("")
        val input =
            ui.field().apply {
                hint =
                    tr("实测毫米数", "Measured millimetres")
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            }
        val instruction =
            text(
                tr(
                    "用实体尺量下方横线的实际长度（毫米），不要使用系统报告的 DPI。",
                    "Measure the line below with a physical ruler in millimetres; do not use reported DPI.",
                ),
            )
        form.addView(instruction)
        form.addView(input)
        form.addView(error)
        perform("settingsCalibrationInfo", JSONObject(), { info ->
            val dpr = info.getDouble("dpr")
            form.addView(text(tr("校准状态：", "Calibration status: ") + info.getString("status")))
            val ruler = Ruler(dpr) { input.setText("") }
            form.addView(ruler, 1, LinearLayout.LayoutParams(-1, dp(72)))
            modal(tr("物理显示校准", "Physical display calibration"), form) { alert ->
                val mm = input.text.toString().toDoubleOrNull()
                if (mm == null || !mm.isFinite() || mm < 5 || mm > 300 ||
                    ruler.cssWidth < 40
                ) {
                    error.text = "invalid_ruler_measurement"
                    return@modal
                }
                perform(
                    "settingsCalibrationCommit",
                    JSONObject()
                        .put(
                            "token",
                            info.getString("token"),
                        ).put("widthCss", ruler.cssWidth)
                        .put("measuredMm", mm),
                    { res ->
                        alert.dismiss()
                        val raw = res.optString("raw")
                        if (raw.isNotEmpty()) syncPreferencesFromRaw(raw)
                        changed()
                    },
                    {
                        error.text =
                            it
                    },
                )
            }
        }, { code ->
            form.addView(text(code))
            modal(tr("校准不可用", "Calibration unavailable"), form) { it.dismiss() }
        })
    }

    private inner class Ruler(
        private val dpr: Double,
        private val resized: () -> Unit,
    ) : View(activity) {
        private val paint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = ink
                strokeWidth = dp(2).toFloat().coerceAtLeast(1f)
            }
        var cssWidth = 0.0
            private set

        override fun onSizeChanged(
            w: Int,
            h: Int,
            oldw: Int,
            oldh: Int,
        ) {
            super.onSizeChanged(w, h, oldw, oldh)
            cssWidth =
                ((w - dp(24)).coerceAtLeast(0).toDouble() / dpr).coerceAtMost(1000.0)
            if (w != oldw) resized()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val x = dp(12).toFloat()
            val y =
                height / 2f
            val end =
                x + (cssWidth * dpr).toFloat()
            canvas.drawLine(x, y, end, y, paint)
            canvas.drawLine(x, y - dp(10), x, y + dp(10), paint)
            canvas.drawLine(
                end,
                y - dp(10),
                end,
                y + dp(10),
                paint,
            )
        }
    }

    private fun probe(action: String) {
        val form = column()
        val status = text(tr("连接测试会访问当前配置的服务，不发送书籍或笔记内容。", "This test contacts the configured service without book or note content."))
        form.addView(status)
        modal(tr("连接测试", "Connection test"), form) { alert ->
            perform(action, JSONObject().put("confirm", true), { result ->
                status.text =
                    tr("连接成功：", "Connected: ") + result.getLong("elapsedMs") + " ms"
                ; alert.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled =
                    false
            }, { status.text = it })
        }
    }

    private fun openLink(
        url: String,
        error: TextView,
    ) {
        val uri = Uri.parse(url)
        if (uri.scheme != "https" || uri.host.isNullOrEmpty()) return
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (
            _: android.content.ActivityNotFoundException,
        ) {
            error.text = tr("无法打开链接", "Cannot open link")
        }
    }

    fun canLeave() = !busy

    fun isEditing() = busy || dialog?.isShowing == true || subDialog?.isShowing == true || searchField?.hasFocus() == true

    fun handleBack(): Boolean {
        if (busy) return true
        if (searchQuery.isNotEmpty()) {
            searchField?.setText("")
            searchField?.clearFocus()
            return true
        }
        subDialog?.let {
            it.dismiss()
            subDialog = null
            return true
        }
        dialog?.let {
            it.dismiss()
            return true
        }
        val layout = pageLayout
        val state = pageUiState
        if (layout != null && state != null && !layout.wide && !state.directory) {
            state.directory = true
            layout.directory = true
            return true
        }
        return false
    }

    fun pageScroll(direction: Int): Boolean {
        if (busy || dialog?.isShowing == true || subDialog?.isShowing == true) return false
        return pageLayout?.scrollActive(direction) == true
    }

    fun close() {
        closed = true
        waitingForWebReady = false
        retrySchemaLoader = null
        val parent = recoveryParent
        subDialog?.dismiss()
        subDialog = null
        dialog?.dismiss()
        parent?.dismiss()
        recoveryParent = null
        dialog = null // An accepted mutation continues in its existing owner.
    }

    companion object {
        @Volatile
        private var cachedSchemaJson: JSONObject? = null
    }
}
