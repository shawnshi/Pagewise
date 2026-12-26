package io.pagewise.reader

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure-UI touch-friendly E-Ink Knowledge Sheet (R1-S4).
 * Zero persistence imports; all queries and actions are delegated via callbacks to NativePagesController.
 */
internal class NativeKnowledgeSheet(
    private val activity: Activity,
    private val fgColor: Int,
    private val bgColor: Int,
    private val isEnglish: Boolean,
    private val onDismissed: () -> Unit = {},
) {
    private val handler = Handler(Looper.getMainLooper())
    private var activeDialog: AlertDialog? = null

    private fun tr(
        zh: String,
        en: String,
    ): String = if (isEnglish) en else zh

    private fun dp(value: Int): Int = NativeUi.dp(activity, value)

    private fun hardBorder(): GradientDrawable =
        GradientDrawable().apply {
            setColor(bgColor)
            setStroke(dp(2), fgColor)
        }

    private fun dismissCurrent() {
        activeDialog?.dismiss()
        activeDialog = null
    }

    private fun showDialog(
        title: String,
        content: View,
        neutralLabel: String? = null,
        onNeutral: (() -> Unit)? = null,
    ): AlertDialog {
        dismissCurrent()
        val root =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = hardBorder()
                setPadding(dp(16), dp(14), dp(16), dp(14))
            }
        val head =
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, dp(10))
            }
        head.addView(
            TextView(activity).apply {
                text = title
                textSize = 18f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(fgColor)
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            },
        )
        head.addView(
            NativeUi.outlinedActionButton(activity, tr("关闭", "Close"), fgColor, bgColor) {
                dismissCurrent()
            },
        )
        root.addView(head)
        root.addView(
            View(activity).apply {
                setBackgroundColor(fgColor)
                layoutParams = LinearLayout.LayoutParams(-1, dp(1))
            },
        )
        root.addView(content, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        if (neutralLabel != null && onNeutral != null) {
            val footer =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                    setPadding(0, dp(10), 0, 0)
                }
            footer.addView(
                NativeUi.outlinedActionButton(activity, neutralLabel, fgColor, bgColor) {
                    onNeutral()
                },
            )
            root.addView(footer)
        }
        val dialog =
            AlertDialog
                .Builder(activity)
                .setView(root)
                .create()
        dialog.window?.setWindowAnimations(0)
        dialog.window?.setDimAmount(0f)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.setOnDismissListener {
            if (activeDialog === dialog) activeDialog = null
            onDismissed()
        }
        activeDialog = dialog
        dialog.show()
        return dialog
    }

    /**
     * Touch-first cross-library knowledge search backed by native `library.searchKnowledge`.
     */
    fun openKnowledgeSearch(
        search: (query: String, callback: (JSONObject?, String?) -> Unit) -> Unit,
        onOpenBook: (bookId: String) -> Unit,
        onOpenLocator: (bookId: String, locator: String) -> Unit,
    ) {
        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val input =
            EditText(activity).apply {
                hint = tr("搜索书名、作者、批注或 AI 卡片…", "Search books, notes, or AI cards…")
                isSingleLine = true
                textSize = 15f
                setTextColor(fgColor)
                setHintTextColor(NativeUi.secondary(bgColor))
                background = NativeUi.hairlineShape(activity, bgColor, true)
                setPadding(dp(12), dp(12), dp(12), dp(12))
                imeOptions = EditorInfo.IME_ACTION_SEARCH
                minHeight = dp(48)
            }
        val status =
            TextView(activity).apply {
                text = tr("输入关键词即时检索本地书库与知识卡片。", "Type to search your local library and knowledge cards.")
                textSize = 13f
                setTextColor(NativeUi.secondary(bgColor))
                setPadding(0, dp(8), 0, dp(6))
            }
        val resultsHost = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll =
            ScrollView(activity).apply {
                addView(resultsHost)
                layoutParams = LinearLayout.LayoutParams(-1, dp(340))
            }
        body.addView(input)
        body.addView(status)
        body.addView(scroll)

        var pending: Runnable? = null
        var seq = 0

        fun addHitRow(
            badge: String,
            title: String,
            subtitle: String,
            onClick: () -> Unit,
        ) {
            val row =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    minimumHeight = dp(48)
                    setPadding(dp(6), dp(10), dp(6), dp(10))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        dismissCurrent()
                        onClick()
                    }
                }
            row.addView(
                TextView(activity).apply {
                    text = "[$badge] $title"
                    textSize = 14f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(fgColor)
                },
            )
            if (subtitle.isNotBlank()) {
                row.addView(
                    TextView(activity).apply {
                        text = subtitle.take(120)
                        textSize = 12.5f
                        setTextColor(NativeUi.secondary(bgColor))
                        setPadding(0, dp(2), 0, 0)
                    },
                )
            }
            resultsHost.addView(row)
            resultsHost.addView(
                View(activity).apply {
                    setBackgroundColor(NativeUi.divider(bgColor))
                    layoutParams = LinearLayout.LayoutParams(-1, dp(1))
                },
            )
        }

        fun runQuery(raw: String) {
            val q = raw.trim()
            if (q.isEmpty()) {
                resultsHost.removeAllViews()
                status.text = tr("输入关键词即时检索本地书库与知识卡片。", "Type to search your local library and knowledge cards.")
                return
            }
            val token = ++seq
            status.text = tr("正在检索…", "Searching…")
            search(q) { res, err ->
                if (token != seq) return@search
                resultsHost.removeAllViews()
                if (err != null || res == null) {
                    status.text = tr("检索失败：$err", "Search failed: $err")
                    return@search
                }
                val books = res.optJSONArray("books") ?: JSONArray()
                val annotations = res.optJSONArray("annotations") ?: JSONArray()
                val artifacts = res.optJSONArray("artifacts") ?: JSONArray()
                var count = 0
                for (i in 0 until books.length()) {
                    val b = books.optJSONObject(i) ?: continue
                    val bid = b.optString("id")
                    addHitRow(tr("书", "Book"), b.optString("title"), b.optString("author")) {
                        if (bid.isNotEmpty()) onOpenBook(bid)
                    }
                    count++
                }
                for (i in 0 until annotations.length()) {
                    val a = annotations.optJSONObject(i) ?: continue
                    val bid = a.optString("bookId")
                    val cfi = a.optString("cfi")
                    val snippet = a.optString("note").ifBlank { a.optString("text") }
                    addHitRow(tr("笔记", "Note"), a.optString("bookTitle", tr("标注", "Annotation")), snippet) {
                        if (bid.isNotEmpty()) {
                            if (cfi.isNotEmpty()) onOpenLocator(bid, cfi) else onOpenBook(bid)
                        }
                    }
                    count++
                }
                for (i in 0 until artifacts.length()) {
                    val art = artifacts.optJSONObject(i) ?: continue
                    val bid = art.optString("bookId")
                    addHitRow(tr("AI 卡", "AI"), art.optString("title", "AI"), art.optString("content")) {
                        if (bid.isNotEmpty()) onOpenBook(bid)
                    }
                    count++
                }
                status.text =
                    if (count == 0) {
                        tr("未找到匹配项。", "No matches found.")
                    } else {
                        tr("共找到 $count 条结果。", "$count matches found.")
                    }
            }
        }

        input.addTextChangedListener(
            object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit

                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit

                override fun afterTextChanged(s: Editable?) {
                    pending?.let { handler.removeCallbacks(it) }
                    val r = Runnable { runQuery(s?.toString().orEmpty()) }
                    pending = r
                    handler.postDelayed(r, 220L)
                }
            },
        )
        showDialog(tr("全库知识搜", "Knowledge Search"), body)
    }

    /**
     * Shows single-book contextual catch-up and annotation cluster synthesis with export handoff.
     */
    fun openBookAiSummary(
        bookTitle: String,
        loadCatchUp: (callback: (JSONObject?, String?) -> Unit) -> Unit,
        loadSynthesis: (callback: (JSONObject?, String?) -> Unit) -> Unit,
        onOpenExport: () -> Unit,
    ) {
        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val status =
            TextView(activity).apply {
                text = tr("点击下方按钮生成断点前情提要或批注聚类综述。", "Choose catch-up or annotation synthesis below.")
                textSize = 13f
                setTextColor(NativeUi.secondary(bgColor))
                setPadding(0, 0, 0, dp(8))
            }
        val actions = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val output =
            TextView(activity).apply {
                textSize = 14f
                setTextColor(fgColor)
                setLineSpacing(dp(3).toFloat(), 1.1f)
                setPadding(0, dp(10), 0, 0)
            }
        val scroll =
            ScrollView(activity).apply {
                addView(output)
                layoutParams = LinearLayout.LayoutParams(-1, dp(300))
            }
        actions.addView(
            NativeUi.outlinedActionButton(activity, tr("前情提要", "Catch-up"), fgColor, bgColor) {
                status.text = tr("正在整理断点前情提要…", "Preparing catch-up…")
                loadCatchUp { res, err ->
                    if (err != null || res == null) {
                        status.text = tr("无法生成：$err", "Failed: $err")
                    } else {
                        status.text = tr("前情提要已就绪", "Catch-up ready")
                        val lines = mutableListOf<String>()
                        res.optString("whereYouLeftOff").takeIf { it.isNotBlank() }?.let { lines.add(it) }
                        res.optString("nextStepSuggestion").takeIf { it.isNotBlank() }?.let { lines.add("\n${tr("下一步建议：", "Next: ")}$it") }
                        res.optString("summary").takeIf { it.isNotBlank() && lines.isEmpty() }?.let { lines.add(it) }
                        output.text = lines.joinToString("\n").ifBlank { tr("暂无足够阅读记录。", "No sufficient reading records yet.") }
                    }
                }
            },
        )
        actions.addView(
            NativeUi.outlinedActionButton(activity, tr("批注综述", "Synthesize"), fgColor, bgColor) {
                status.text = tr("正在聚类综述本书批注…", "Synthesizing annotations…")
                loadSynthesis { res, err ->
                    if (err != null || res == null) {
                        status.text = tr("无法生成：$err", "Failed: $err")
                    } else {
                        status.text = tr("已生成并保存至 AI 卡片库", "Generated and saved to AI cards")
                        val md = res.optString("markdown").ifBlank { res.optString("summary") }
                        output.text = md.ifBlank { tr("暂无可综述内容。", "Nothing to synthesize.") }
                    }
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) }
            },
        )
        body.addView(status)
        body.addView(actions)
        body.addView(scroll)
        showDialog(
            "${tr("AI 综述 · ", "AI Summary · ")}$bookTitle",
            body,
            neutralLabel = tr("学术导出", "Academic export"),
            onNeutral = {
                dismissCurrent()
                onOpenExport()
            },
        )
    }

    /**
     * Single-tap academic PKM export format chooser (Obsidian / Obsidian Bundle / BibTeX / CSL-JSON / Anki TSV).
     */
    fun openAcademicExportChooser(
        bookTitle: String,
        onExport: (format: String, callback: (JSONObject?, String?) -> Unit) -> Unit,
    ) {
        val options =
            listOf(
                "obsidian_bundle" to tr("Obsidian 知识包（深链 + AI 卡 + 墨迹 SVG）", "Obsidian Bundle (Deep-Link + SVG)"),
                "obsidian" to tr("Obsidian Markdown (.md)", "Obsidian Markdown (.md)"),
                "bibtex" to tr("BibTeX 参考文献 (.bib)", "BibTeX (.bib)"),
                "csl" to tr("CSL-JSON 书目 (.csl.json)", "CSL-JSON (.csl.json)"),
                "anki" to tr("Anki 复习卡片 (.tsv)", "Anki Deck (.tsv)"),
            )
        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val status =
            TextView(activity).apply {
                text = tr("选择导出格式并直接写入设备存储：", "Choose format to save to device:")
                textSize = 13f
                setTextColor(NativeUi.secondary(bgColor))
                setPadding(0, 0, 0, dp(8))
            }
        body.addView(status)
        for ((fmt, labelText) in options) {
            body.addView(
                NativeUi.outlinedActionButton(activity, labelText, fgColor, bgColor) {
                    status.text = tr("正在导出…", "Exporting…")
                    onExport(fmt) { res, err ->
                        status.text =
                            when {
                                err != null -> tr("导出失败：$err", "Export failed: $err")
                                res?.optBoolean("cancelled") == true -> tr("已取消导出", "Export cancelled")
                                else -> tr("已保存到设备存储", "Saved to device storage")
                            }
                    }
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    minimumHeight = dp(48)
                },
            )
        }
        showDialog("${tr("学术导出 · ", "Export · ")}$bookTitle", body)
    }

    /**
     * Cross-book dialectical matrix backed by `action.crossBookDialecticalMatrix`.
     */
    fun openCrossBookDialectics(
        runMatrix: (topic: String, callback: (JSONObject?, String?) -> Unit) -> Unit,
        onOpenBook: (bookId: String) -> Unit,
        onOpenLocator: (bookId: String, locator: String) -> Unit,
    ) {
        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val inputRow =
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
        val input =
            EditText(activity).apply {
                hint = tr("输入思辨议题，如：激励机制、慢性病管理…", "Enter a topic to compare across books…")
                isSingleLine = true
                textSize = 14.5f
                setTextColor(fgColor)
                setHintTextColor(NativeUi.secondary(bgColor))
                background = NativeUi.hairlineShape(activity, bgColor, true)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                imeOptions = EditorInfo.IME_ACTION_SEARCH
                minHeight = dp(48)
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            }
        val status =
            TextView(activity).apply {
                text = tr("跨书检索已授权（L1+）索引段落并生成带引用对照矩阵。", "Compares indexed passages across authorized (L1+) books.")
                textSize = 12.5f
                setTextColor(NativeUi.secondary(bgColor))
                setPadding(0, dp(8), 0, dp(6))
            }
        val resultsHost = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll =
            ScrollView(activity).apply {
                addView(resultsHost)
                layoutParams = LinearLayout.LayoutParams(-1, dp(340))
            }

        fun addHeading(titleText: String) {
            resultsHost.addView(
                TextView(activity).apply {
                    text = titleText
                    textSize = 13.5f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(fgColor)
                    setPadding(0, dp(10), 0, dp(4))
                },
            )
        }

        fun addBodyLine(lineText: String) {
            resultsHost.addView(
                TextView(activity).apply {
                    text = lineText
                    textSize = 13f
                    setTextColor(fgColor)
                    setLineSpacing(dp(2).toFloat(), 1.1f)
                    setPadding(dp(4), dp(2), dp(4), dp(4))
                },
            )
        }

        fun executeTopic() {
            val topic = input.text?.toString()?.trim().orEmpty()
            if (topic.isEmpty()) {
                status.text = tr("请先输入议题关键词。", "Enter a topic first.")
                return
            }
            resultsHost.removeAllViews()
            status.text = tr("正在跨书检索并生成思辨矩阵…", "Generating cross-book dialectical matrix…")
            runMatrix(topic) { res, err ->
                resultsHost.removeAllViews()
                if (err != null || res == null) {
                    status.text = tr("生成失败：$err", "Failed: $err")
                    return@runMatrix
                }
                val modeTag = if (res.optString("mode") == "ai") tr("AI 综论", "AI Synthesis") else tr("本地对照", "Local Fallback")
                val evidence = res.optJSONArray("evidence") ?: JSONArray()
                status.text = "$modeTag · ${tr("共引用 ${evidence.length()} 条原文证据", "${evidence.length()} evidence refs")}"

                val consensus = res.optJSONArray("consensus") ?: JSONArray()
                if (consensus.length() > 0) {
                    addHeading(tr("共识与主线", "Consensus"))
                    for (i in 0 until consensus.length()) addBodyLine("• ${consensus.optString(i)}")
                }
                val tensions = res.optJSONArray("tensions") ?: JSONArray()
                if (tensions.length() > 0) {
                    addHeading(tr("张力与分歧", "Tensions"))
                    for (i in 0 until tensions.length()) {
                        val t = tensions.optJSONObject(i) ?: continue
                        addBodyLine("[${t.optString("dimension")}]")
                        val positions = t.optJSONArray("positions") ?: JSONArray()
                        for (j in 0 until positions.length()) {
                            val p = positions.optJSONObject(j) ?: continue
                            val refsArr = p.optJSONArray("evidenceRefs") ?: JSONArray()
                            val refs = (0 until refsArr.length()).joinToString(",") { refsArr.optString(it) }
                            addBodyLine("  - 《${p.optString("bookTitle")}》[$refs]：${p.optString("stance")}")
                        }
                    }
                }
                val openQuestions = res.optJSONArray("openQuestions") ?: JSONArray()
                if (openQuestions.length() > 0) {
                    addHeading(tr("待证伪追问", "Open Questions"))
                    for (i in 0 until openQuestions.length()) addBodyLine("? ${openQuestions.optString(i)}")
                }
                if (evidence.length() > 0) {
                    addHeading(tr("可核验原文坐标（点击跳转）", "Evidence Citations (Tap to jump)"))
                    for (i in 0 until evidence.length()) {
                        val ev = evidence.optJSONObject(i) ?: continue
                        val bid = ev.optString("bookId")
                        val loc = ev.optString("locator")
                        val rowLabel = "[${ev.optString("refId")}] 《${ev.optString("bookTitle")}》${ev.optString("chapter").takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""}"
                        val row =
                            LinearLayout(activity).apply {
                                orientation = LinearLayout.VERTICAL
                                minimumHeight = dp(48)
                                setPadding(dp(6), dp(8), dp(6), dp(8))
                                isClickable = true
                                isFocusable = true
                                setOnClickListener {
                                    dismissCurrent()
                                    if (loc.isNotEmpty()) onOpenLocator(bid, loc) else onOpenBook(bid)
                                }
                            }
                        row.addView(
                            TextView(activity).apply {
                                text = rowLabel
                                textSize = 13f
                                setTypeface(typeface, android.graphics.Typeface.BOLD)
                                setTextColor(fgColor)
                            },
                        )
                        row.addView(
                            TextView(activity).apply {
                                text = ev.optString("excerpt").take(140)
                                textSize = 12f
                                setTextColor(NativeUi.secondary(bgColor))
                                setPadding(0, dp(2), 0, 0)
                            },
                        )
                        resultsHost.addView(row)
                        resultsHost.addView(
                            View(activity).apply {
                                setBackgroundColor(NativeUi.divider(bgColor))
                                layoutParams = LinearLayout.LayoutParams(-1, dp(1))
                            },
                        )
                    }
                }
            }
        }

        val submitBtn =
            NativeUi.outlinedActionButton(activity, tr("生成思辨矩阵", "Analyze"), fgColor, bgColor) {
                executeTopic()
            }.apply {
                minimumHeight = dp(48)
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) }
            }
        inputRow.addView(input)
        inputRow.addView(submitBtn)
        body.addView(inputRow)
        body.addView(status)
        body.addView(scroll)
        showDialog(tr("跨书思辨矩阵", "Cross-Book Dialectics"), body)
    }

    /**
     * Dual-voice audio briefing preview and lock-screen speech trigger backed by `action.audioBriefingGenerate`.
     */
    fun openAudioBriefing(
        bookTitle: String,
        generateScript: (play: Boolean, callback: (JSONObject?, String?) -> Unit) -> Unit,
    ) {
        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val status =
            TextView(activity).apply {
                text = tr("正在生成双声道导读脚本…", "Preparing dual-voice briefing script…")
                textSize = 13f
                setTextColor(NativeUi.secondary(bgColor))
                setPadding(0, 0, 0, dp(8))
            }
        val transcriptView =
            TextView(activity).apply {
                textSize = 13.5f
                setTextColor(fgColor)
                setLineSpacing(dp(3).toFloat(), 1.15f)
                setPadding(dp(4), dp(4), dp(4), dp(8))
            }
        val scroll =
            ScrollView(activity).apply {
                addView(transcriptView)
                layoutParams = LinearLayout.LayoutParams(-1, dp(310))
            }
        val actionBar = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        actionBar.addView(
            NativeUi.outlinedActionButton(activity, tr("重新生成", "Regenerate"), fgColor, bgColor) {
                status.text = tr("正在重新编排脚本…", "Regenerating script…")
                generateScript(false) { res, err ->
                    if (err != null || res == null) {
                        status.text = tr("生成失败：$err", "Failed: $err")
                    } else {
                        val mins = res.optInt("estimatedMinutes", 1)
                        val modeTag = if (res.optString("modeUsed") == "ai") tr("AI 对谈", "AI Dialogue") else tr("本地脚本", "Local Script")
                        status.text = "$modeTag · ${tr("约 $mins 分钟", "~$mins min")}"
                        transcriptView.text = res.optString("plainTranscript")
                    }
                }
            }.apply { minimumHeight = dp(48) },
        )
        actionBar.addView(
            NativeUi.outlinedActionButton(activity, tr("锁屏朗读", "Play Audio"), fgColor, bgColor) {
                status.text = tr("正在交由系统朗读服务播放…", "Sending to NativeSpeechService…")
                generateScript(true) { res, err ->
                    if (err != null || res == null) {
                        status.text = tr("启动朗读失败：$err", "Playback failed: $err")
                    } else {
                        status.text = tr("已提交至锁屏朗读队列", "Queued for lock-screen playback")
                        if (transcriptView.text.isNullOrBlank()) {
                            transcriptView.text = res.optString("plainTranscript")
                        }
                    }
                }
            }.apply {
                minimumHeight = dp(48)
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) }
            },
        )
        body.addView(status)
        body.addView(actionBar)
        body.addView(scroll)
        showDialog("${tr("双声道导读 · ", "Audio Briefing · ")}$bookTitle", body)

        generateScript(false) { res, err ->
            if (err != null || res == null) {
                status.text = tr("生成失败：$err", "Failed: $err")
            } else {
                val mins = res.optInt("estimatedMinutes", 1)
                val modeTag = if (res.optString("modeUsed") == "ai") tr("AI 对谈", "AI Dialogue") else tr("本地脚本", "Local Script")
                status.text = "$modeTag · ${tr("约 $mins 分钟", "~$mins min")}"
                transcriptView.text = res.optString("plainTranscript")
            }
        }
    }

    /**
     * Daily 3-Card Marginalia Recall deck backed by `library.srsCardListDue` and `library.srsCardReview`.
     */
    fun openDailyRecallDeck(
        loadDue: (callback: (JSONObject?, String?) -> Unit) -> Unit,
        submitReview: (cardId: String, rating: Int, callback: (JSONObject?, String?) -> Unit) -> Unit,
        onOpenLocator: (bookId: String, locator: String) -> Unit,
    ) {
        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val status =
            TextView(activity).apply {
                text = tr("正在加载今日待复习卡片…", "Loading due recall cards…")
                textSize = 13f
                setTextColor(NativeUi.secondary(bgColor))
                setPadding(0, 0, 0, dp(8))
            }
        val cardHost = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        body.addView(status)
        body.addView(cardHost)
        showDialog(tr("每日 3 卡记忆复盘", "Daily 3-Card Recall"), body)

        var cards: MutableList<JSONObject> = mutableListOf()
        var currentIndex = 0
        var answerShown = false

        fun renderCard() {
            cardHost.removeAllViews()
            if (currentIndex >= cards.size) {
                status.text = tr("今日复盘已完成", "All caught up for today")
                cardHost.addView(
                    TextView(activity).apply {
                        text =
                            if (cards.isEmpty()) {
                                tr("当前没有到期的批注卡片。继续划线记录批注即可自动加入间隔复习。", "No cards due right now. Add highlights or notes to build your deck.")
                            } else {
                                tr("已完成本轮 ${cards.size} 张卡片复盘。", "Completed ${cards.size} cards this session.")
                            }
                        textSize = 14f
                        setTextColor(fgColor)
                        setPadding(0, dp(12), 0, dp(12))
                    },
                )
                return
            }
            val card = cards[currentIndex]
            val cardId = card.optString("id")
            val bookId = card.optString("bookId")
            val bookTitle = card.optString("bookTitle").ifBlank { tr("书库批注", "Library Note") }
            val locator = card.optString("locator")
            status.text = "${currentIndex + 1} / ${cards.size} · 《$bookTitle》"

            val scroll =
                ScrollView(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(-1, dp(230))
                }
            val contentCol =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                    background = NativeUi.hairlineShape(activity, bgColor, true)
                }
            contentCol.addView(
                TextView(activity).apply {
                    text = card.optString("front")
                    textSize = 15f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(fgColor)
                    setLineSpacing(dp(3).toFloat(), 1.15f)
                },
            )
            if (answerShown) {
                contentCol.addView(
                    View(activity).apply {
                        setBackgroundColor(NativeUi.divider(bgColor))
                        layoutParams = LinearLayout.LayoutParams(-1, dp(1)).apply {
                            topMargin = dp(10)
                            bottomMargin = dp(10)
                        }
                    },
                )
                contentCol.addView(
                    TextView(activity).apply {
                        text = card.optString("back")
                        textSize = 14f
                        setTextColor(fgColor)
                        setLineSpacing(dp(3).toFloat(), 1.15f)
                    },
                )
            }
            scroll.addView(contentCol)
            cardHost.addView(scroll)

            if (!answerShown) {
                val revealRow =
                    LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(0, dp(10), 0, 0)
                    }
                revealRow.addView(
                    NativeUi.outlinedActionButton(activity, tr("显示批注 / 答案", "Reveal Answer"), fgColor, bgColor) {
                        answerShown = true
                        renderCard()
                    }.apply {
                        minimumHeight = dp(48)
                        layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                    },
                )
                cardHost.addView(revealRow)
            } else {
                if (bookId.isNotEmpty() && locator.isNotEmpty()) {
                    cardHost.addView(
                        NativeUi.outlinedActionButton(activity, tr("跳回原文", "Open Source"), fgColor, bgColor) {
                            dismissCurrent()
                            onOpenLocator(bookId, locator)
                        }.apply {
                            minimumHeight = dp(48)
                            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
                        },
                    )
                }
                val ratingRow =
                    LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(0, dp(10), 0, 0)
                    }
                val ratings =
                    listOf(
                        1 to tr("重来", "Again"),
                        2 to tr("困难", "Hard"),
                        3 to tr("良好", "Good"),
                        4 to tr("轻松", "Easy"),
                    )
                ratings.forEachIndexed { idx, (score, lbl) ->
                    ratingRow.addView(
                        NativeUi.outlinedActionButton(activity, lbl, fgColor, bgColor) {
                            status.text = tr("正在保存复习调度…", "Saving review…")
                            submitReview(cardId, score) { _, err ->
                                if (err != null) {
                                    status.text = tr("提交失败：$err", "Failed: $err")
                                } else {
                                    currentIndex++
                                    answerShown = false
                                    renderCard()
                                }
                            }
                        }.apply {
                            minimumHeight = dp(48)
                            layoutParams =
                                LinearLayout.LayoutParams(0, -2, 1f).apply {
                                    if (idx > 0) leftMargin = dp(6)
                                }
                        },
                    )
                }
                cardHost.addView(ratingRow)
            }
        }

        loadDue { res, err ->
            if (err != null || res == null) {
                status.text = tr("加载失败：$err", "Load failed: $err")
                return@loadDue
            }
            val arr = res.optJSONArray("cards") ?: JSONArray()
            cards = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.toMutableList()
            currentIndex = 0
            answerShown = false
            renderCard()
        }
    }

    fun dismiss() {
        dismissCurrent()
    }
}
