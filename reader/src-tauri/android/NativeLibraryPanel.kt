package io.pagewise.reader

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject

internal fun nativeLibraryCanAct(
    closed: Boolean,
    failed: Boolean,
    loading: Boolean,
    mutating: Boolean,
    navigating: Boolean,
    fatalDatabase: Boolean,
) = !closed && !failed && !loading && !mutating && !navigating && !fatalDatabase

internal class NativeLibrarySearch {
    private var desired: String? = null
    private var inFlight = false
    private var closed = false
    val hasPending: Boolean get() = desired != null
    val canLeave: Boolean get() = desired == null && !inFlight

    fun edit(value: String) {
        if (!closed) desired = value
    }

    fun take(
        current: String,
        busy: Boolean,
    ): String? {
        if (closed || busy || inFlight) return null
        val value = desired ?: return null
        desired = null
        if (value == current) return null
        inFlight = true
        return value
    }

    fun settled() {
        inFlight = false
    }

    fun close() {
        closed = true
        desired = null
        inFlight = false
    }
}

/** UI selection/filter state only. Existing services/SQLite remain the sole persistent owners. */
internal class NativeLibraryUiState {
    var library = JSONObject()
    var reading = JSONObject()
    var mode = ""
    var tab = "reading"
    var viewMode = "list"
    var readingViewMode = "list"
    var manage = false
    var returnToId = ""
    var outcomeUnknown = false
    val selected = linkedSetOf<String>()
}

internal class NativeLibraryPanel(
    private val activity: Activity,
    private val request: (String, JSONObject, NativePageReply) -> Unit,
    private val ink: Int,
    private val english: Boolean,
    private val reading: Boolean,
    private val state: NativeLibraryUiState,
    private val makeButton: (String, () -> Unit) -> Button,
    private val makeCard: (JSONObject, () -> Unit, () -> Unit) -> View,
    private val openReader: (JSONObject) -> Unit,
    private val openDetails: (JSONObject) -> Unit,
    private val userAction: (String) -> Unit,
    private val repaint: () -> Unit,
    private val onFailure: () -> Unit = {},
    private val onSummary: (String?) -> Unit = {},
    private val onRecommendations: (() -> Unit)? = null,
    private val makeGridCard: ((JSONObject, () -> Unit, () -> Unit) -> View)? = null,
    private val resetScroll: () -> Unit = {},
    private val resolveCoverPath: (String) -> String = { _ -> "" },
    @Suppress("unused")
    private val openBookNotes: ((JSONObject) -> Unit)? = null,
) {
    private val main = Handler(Looper.getMainLooper())
    private val root = column()
    private val pageRoot = column()
    private var booksRecycler: androidx.recyclerview.widget.RecyclerView? = null
    private var booksAdapter: NativeRecyclerAdapter? = null
    private var activeBooksToken: Long = -1L
    private var activeBooksCardBuilder: ((JSONObject, () -> Unit, () -> Unit) -> View)? = null
    private var activeBooksReturnTargetFound = false
    private var keywordInput: EditText? = null
    private val keywordSearch = NativeLibrarySearch()
    private val searchCommit = Runnable { commitSearch() }
    private val status = text("")
    private val dialogs = linkedSetOf<AlertDialog>()
    private var closed = false
    private var loading = false
    private var failed = false
    private var fatalDatabase = false
    private val retry by lazy {
        makeButton(tr("重新加载", "Reload")) {
            if (!closed && !loading && !mutating && !navigating && !fatalDatabase) load()
        }.apply { visibility = View.GONE }
    }
    val notice: View by lazy {
        column().apply {
            addView(status)
            addView(retry)
            status.addTextChangedListener(
                object : TextWatcher {
                    override fun beforeTextChanged(
                        s: CharSequence?,
                        start: Int,
                        count: Int,
                        after: Int,
                    ) = Unit

                    override fun onTextChanged(
                        s: CharSequence?,
                        start: Int,
                        before: Int,
                        count: Int,
                    ) {
                        visibility =
                            if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                    }

                    override fun afterTextChanged(s: Editable?) = Unit
                },
            )
        }
    }
    private var mutating = false
    private var navigating = false
    private var epoch = 0L
    private var current = JSONObject()
    private var defaults = JSONObject()
    private var currentPageNumber = 1
    private var totalPageCount = 1
    private val selectionStatus = text("")
    private var batch: NativeSelectionBatch? = null
    private val session: JSONObject get() = if (reading) state.reading else state.library

    private fun tr(
        zh: String,
        en: String,
    ) = if (english) en else zh

    private fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

    private fun text(
        value: String,
        size: Float = 16f,
        bold: Boolean = false,
    ) = TextView(activity).apply {
        this.text = value
        textSize = size
        setTextColor(ink)
        setPadding(NativeUi.dp(activity, 4), NativeUi.dp(activity, 8), NativeUi.dp(activity, 4), NativeUi.dp(activity, 8))
        if (bold) setTypeface(null, android.graphics.Typeface.BOLD)
    }

    private fun canAct() = nativeLibraryCanAct(closed, failed, loading, mutating, navigating, fatalDatabase)

    fun turnPage(delta: Int): Boolean {
        if (!canAct() || totalPageCount <= 1) return false
        val target = (currentPageNumber + delta).coerceIn(1, totalPageCount)
        if (target == currentPageNumber) return false
        session.put("page", target)
        resetScroll()
        load(persist = !reading)
        return true
    }

    private fun button(
        value: String,
        action: () -> Unit,
    ) = makeButton(value) {
        if (canAct()) {
            action()
        }
    }

    private fun controls(
        parent: LinearLayout,
        values: List<Pair<String, () -> Unit>>,
    ) {
        val row = NativeActionFlow(activity)
        values.forEach { row.addView(button(it.first, it.second)) }
        parent.addView(row)
    }

    private fun tabs(
        parent: LinearLayout,
        values: List<Pair<String, () -> Unit>>,
        selected: Int = 0,
        archiveDividerIndex: Int = -1,
    ) {
        val bg = if (ink == android.graphics.Color.BLACK) android.graphics.Color.WHITE else android.graphics.Color.BLACK
        val row =
            LinearLayout(activity).apply {
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
        values.forEachIndexed { index, (title, action) ->
            if (index == archiveDividerIndex) {
                row.addView(NativeUi.railSeparator(activity, bg, heightDp = 18))
            }
            row.addView(
                button(title, action).apply {
                    isSelected = index == selected
                    textSize = 14.5f
                    fontFeatureSettings = "tnum"
                    NativeUi.styleEditorialTab(this, isSelected, ink, bg)
                },
                LinearLayout.LayoutParams(-2, -2).apply {
                    marginEnd = NativeUi.dp(activity, 4)
                },
            )
        }
        val stripHost =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = NativeUi.bottomRuleBackground(activity, bg, NativeUi.divider(bg), 1)
                layoutParams =
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = NativeUi.dp(activity, 4)
                    }
            }
        stripHost.addView(
            NativeUi.configureEinkHorizontalScroll(
                android.widget.HorizontalScrollView(activity).apply {
                    isHorizontalScrollBarEnabled = false
                    addView(row)
                },
            ),
        )
        parent.addView(stripHost)
    }

    private fun track(dialog: AlertDialog): AlertDialog {
        if (closed || failed) return dialog
        dialogs.add(dialog)
        if (dialog is NativeEinkDialog) {
            dialog.addOnDismiss { dialogs.remove(dialog) }
        } else {
            dialog.setOnDismissListener { dialogs.remove(dialog) }
        }
        dialog.show()
        return dialog
    }

    private fun settled(
        action: String,
        payload: JSONObject = JSONObject(),
        reply: NativePageReply,
    ) {
        try {
            request(action, payload) { result, error -> activity.runOnUiThread { reply(result, error) } }
        } catch (
            _: Exception,
        ) {
            reply(null, "request_outcome_unknown")
        }
    }

    private fun ask(
        action: String,
        payload: JSONObject = JSONObject(),
        reply: NativePageReply,
    ) {
        settled(action, payload) { result, error ->
            if (!closed) {
                reply(result, error)
                if (unsafeDatabase(error)) showFailure(error!!)
                repaint()
            }
        }
    }

    private fun installSearch() {
        if (reading || keywordInput != null) return
        val inputBg = if (ink == android.graphics.Color.BLACK) android.graphics.Color.WHITE else android.graphics.Color.BLACK
        val input =
            EditText(activity).apply {
                setText(session.optString("keyword"))
                setTextColor(ink)
                setHintTextColor(NativeUi.secondary(inputBg))
                hint = tr("搜索书名、作者、标签", "Search title, author, tags")
                isSingleLine = true
                background = null
                textSize = 14.5f
                imeOptions = EditorInfo.IME_ACTION_SEARCH
                setPadding(0, NativeUi.dp(activity, 6), 0, NativeUi.dp(activity, 6))
            }
        keywordInput = input
        val row =
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                background = NativeUi.editorialSearchBackground(activity, inputBg)
                setPadding(NativeUi.dp(activity, 2), NativeUi.dp(activity, 2), NativeUi.dp(activity, 2), NativeUi.dp(activity, 4))
                layoutParams =
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = NativeUi.dp(activity, 8)
                    }
            }
        row.addView(
            ImageView(activity).apply {
                setImageDrawable(NativeUi.glyph(activity, "search-library", NativeUi.secondary(inputBg), 16))
            },
            LinearLayout.LayoutParams(NativeUi.dp(activity, 16), NativeUi.dp(activity, 16)).apply {
                marginEnd = NativeUi.dp(activity, 8)
            },
        )
        row.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
        val clear =
            NativeUi.iconButton(
                activity,
                tr("清除搜索", "Clear search"),
                "close",
                ink,
                inputBg,
            ) { input.setText("") }
        clear.visibility = if (input.text.isEmpty()) View.GONE else View.VISIBLE
        row.addView(clear)
        input.addTextChangedListener(
            object : TextWatcher {
                override fun beforeTextChanged(
                    s: CharSequence?,
                    start: Int,
                    count: Int,
                    after: Int,
                ) = Unit

                override fun onTextChanged(
                    s: CharSequence?,
                    start: Int,
                    before: Int,
                    count: Int,
                ) {
                    if (closed) return
                    clear.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                    keywordSearch.edit(s?.toString() ?: "")
                    main.removeCallbacks(searchCommit)
                    // Defer search refresh while IME is still composing (e.g. Pinyin) to avoid E-Ink flicker.
                    if (s is android.text.Spannable && BaseInputConnection.getComposingSpanStart(s) >= 0) return
                    main.postDelayed(searchCommit, 550)
                }

                override fun afterTextChanged(s: Editable?) = Unit
            },
        )
        input.setOnEditorActionListener { _, action, _ ->
            if (action ==
                EditorInfo.IME_ACTION_SEARCH
            ) {
                main.removeCallbacks(searchCommit)
                keywordSearch.edit(input.text.toString())
                commitSearch()
                true
            } else {
                false
            }
        }
        pageRoot.addView(row, 0)
    }

    private fun disableOldResult(view: View = root) {
        view.isEnabled = false
        if (view is ViewGroup) for (i in 0 until view.childCount) disableOldResult(view.getChildAt(i))
    }

    private fun unsafeDatabase(code: String?) =
        code in
            setOf(
                "library_database_corrupt",
                "library_database_missing",
                "library_schema_mismatch",
                "canonical_state_missing",
                "native_state_schema_mismatch",
            )

    private fun showFailure(code: String) {
        epoch++
        failed = true
        loading = false
        keywordSearch.settled()
        fatalDatabase = fatalDatabase || unsafeDatabase(code)
        status.text = if (fatalDatabase) {
            tr(
                "书库数据异常，已停止本页写入。请先保留备份，勿清数据或反复重试。",
                "Library data is unsafe. Writes on this page are blocked. Preserve a backup; do not clear data or repeatedly retry.",
            )
        } else {
            tr("加载未成功；下面是上次结果，不能继续操作。请重新加载。", "Load failed; the previous results below are inactive. Reload to continue.")
        } + " [$code]"
        notice.visibility = View.VISIBLE
        status.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE
        retry.visibility = if (fatalDatabase) View.GONE else View.VISIBLE
        keywordInput?.isEnabled = false
        disableOldResult()
        dialogs.forEach { dialog ->
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.isEnabled = false
            dialog.listView?.isEnabled = false
        }
        onSummary(null)
        onFailure()
    }

    private fun commitSearch() {
        if (closed || loading || mutating || navigating || failed) return
        val value = keywordSearch.take(session.optString("keyword"), loading || mutating || navigating) ?: return
        session.put("keyword", value)
        filtersChanged()
    }

    private fun resumeSearchWhenIdle() {
        if (!closed && !loading && !mutating && !navigating && !failed && keywordSearch.hasPending) {
            main.removeCallbacks(searchCommit)
            main.post(searchCommit)
        }
    }

    fun render(): View {
        onSummary(null)
        pageRoot.addView(root)
        val mode = if (reading) "reading" else "library"
        if (state.mode != mode) {
            state.mode = mode
            state.manage = false
            state.selected.clear()
        }
        ask("library.sessionGet") { result, error ->
            if (error == "native_pages_not_ready") {
                if (defaults.length() == 0) {
                    defaults = JSONObject().put("page", 1).put("pageSize", 12).put("sortBy", "recent")
                }
                if (session.length() == 0) {
                    session.put("page", 1).put("pageSize", 12).put("sortBy", "recent")
                }
                installSearch()
                loadColdStartBooks()
                return@ask
            }
            if (error != null || result == null) {
                showFailure(error ?: "invalid_response")
                return@ask
            }
            defaults = JSONObject(result.getJSONObject("defaults").toString())
            val saved = JSONObject(result.getJSONObject("session").toString()).apply { remove("unavailableReturn") }
            if (!reading) state.library = saved
            if (state.returnToId.isNotEmpty() &&
                saved.optString("lastViewedBookId").isNotEmpty()
            ) {
                state.returnToId = saved.getString("lastViewedBookId")
            }
            installSearch()
            load(restore = state.returnToId.isNotEmpty())
        }
        return pageRoot
    }

    private fun load(
        persist: Boolean = false,
        restore: Boolean = false,
    ) {
        if (closed || fatalDatabase) return
        val token = ++epoch
        onSummary(null)
        loading = true
        failed = false
        notice.visibility = View.VISIBLE
        retry.visibility = View.GONE
        keywordInput?.isEnabled = true
        disableOldResult()
        status.text = tr("正在检索书库…", "Querying library…")
        if (root.childCount == 0) {
            val bg = if (ink == android.graphics.Color.BLACK) android.graphics.Color.WHITE else android.graphics.Color.BLACK
            root.addView(NativeUi.wireframeSkeleton(activity, bg, ink, rows = 4))
        }

        fun query() {
            ask(
                "library.page",
                JSONObject()
                    .put(
                        "mode",
                        if (reading) "reading" else "library",
                    ).put("tab", state.tab)
                    .put("session", session)
                    .put("restore", restore),
            ) { result, error ->
                if (token != epoch) return@ask
                loading = false
                keywordSearch.settled()
                if (error == "native_pages_not_ready") {
                    loadColdStartBooks()
                    return@ask
                }
                if (error != null || result == null || !result.optBoolean("ok")) {
                    showFailure(error ?: "invalid_response")
                    return@ask
                }

                fun present(value: JSONObject) {
                    if (closed || token != epoch) return
                    loading = false
                    try {
                        current = value
                        val next = JSONObject(value.getJSONObject("session").toString()).apply { remove("unavailableReturn") }
                        if (reading) state.reading = next else state.library = next
                        draw(value, token)
                    } catch (_: org.json.JSONException) {
                        showFailure("invalid_response")
                    }
                    resumeSearchWhenIdle()
                    repaint()
                }
                try {
                    present(result)
                } catch (_: org.json.JSONException) {
                    showFailure("invalid_response")
                    resumeSearchWhenIdle()
                }
            }
        }
        if (persist && !reading) {
            ask("library.sessionSave", JSONObject().put("session", session)) { _, error ->
                if (token != epoch) return@ask
                if (error != null) {
                    loading = false
                    keywordSearch.settled()
                    showFailure(error)
                    return@ask
                }
                query()
            }
        } else {
            query()
        }
    }

    private fun loadColdStartBooks() {
        if (closed || fatalDatabase) return
        val token = ++epoch
        loading = true
        failed = false
        val pageSize = session.optInt("pageSize", 12).coerceIn(1, 60)
        val reqPage = session.optInt("page", 1).coerceAtLeast(1)
        val sortRaw = session.optString("sortBy", "recent")
        val repoSort = if (sortRaw in setOf("recent", "title", "author", "added", "pinned")) sortRaw else "recent"
        val payload =
            JSONObject()
                .put("readingOnly", reading)
                .put("offset", (reqPage - 1) * pageSize)
                .put("limit", pageSize)
                .put("sort", repoSort)
        val kw = session.optString("keyword").trim()
        if (kw.isNotEmpty()) payload.put("query", kw)
        ask("library.books", payload) { result, error ->
            if (token != epoch) return@ask
            loading = false
            keywordSearch.settled()
            if (error != null || result == null) {
                showFailure(error ?: "invalid_response")
                return@ask
            }
            val rawItems = result.optJSONArray("items") ?: JSONArray()
            val normalizedItems = JSONArray()
            for (i in 0 until rawItems.length()) {
                val item = JSONObject(rawItems.getJSONObject(i).toString())
                if (!item.has("supported")) item.put("supported", true)
                if (!item.has("effectiveReadingStatus")) {
                    val explicit = item.optString("readingStatus", "").takeIf { it.isNotBlank() && it != "null" }
                    val effective =
                        explicit
                            ?: if (item.optLong("lastReadAt", 0L) > 0L) "reading" else "unmarked"
                    item.put("effectiveReadingStatus", effective)
                }
                normalizedItems.put(item)
            }
            val total = result.optInt("total", normalizedItems.length())
            val totalPages = if (total == 0) 1 else (total + pageSize - 1) / pageSize
            val safePage = reqPage.coerceIn(1, totalPages)
            val safeSession =
                JSONObject(session.toString())
                    .put("page", safePage)
                    .put("pageSize", pageSize)
                    .put("sortBy", sortRaw)
            val synthetic =
                JSONObject()
                    .put("ok", true)
                    .put("page", safePage)
                    .put("pageSize", pageSize)
                    .put("total", total)
                    .put("totalPages", totalPages)
                    .put("allCount", total)
                    .put("readingSeconds", 0.0)
                    .put(
                        "tabCounts",
                        JSONObject()
                            .put("reading", if (reading) total else 0)
                            .put("wanted", 0)
                            .put("paused", 0)
                            .put("finished", 0)
                            .put("abandoned", 0),
                    )
                    .put("selectionToken", "cold-start")
                    .put("session", safeSession)
                    .put("facets", JSONObject().put("categoryFilter", JSONArray()))
                    .put("items", normalizedItems)
            try {
                current = synthetic
                if (reading) state.reading = safeSession else state.library = safeSession
                status.text = ""
                draw(synthetic, token)
            } catch (_: org.json.JSONException) {
                showFailure("invalid_response")
            }
            resumeSearchWhenIdle()
            repaint()
        }
    }

    @Suppress("unused")
    private fun collectReadingPages(
        last: JSONObject,
        token: Long,
        present: (JSONObject) -> Unit,
    ) {
        loading = true
        val all = linkedMapOf<String, JSONObject>()
        val lastPage = last.getInt("page")
        val prefixSession = JSONObject(last.getJSONObject("session").toString())
        var selectionToken = last.getString("selectionToken")
        var page = 1

        fun fail(code: String) {
            showFailure(code)
            repaint()
        }

        fun next() {
            if (closed || epoch != token) return
            if (page == lastPage) {
                try {
                    val tail = last.getJSONArray("items")
                    for (i in 0 until tail.length()) {
                        val item = tail.getJSONObject(i)
                        all[item.getString("id")] = item
                    }
                    val expected = minOf(last.getLong("total"), lastPage.toLong() * last.getInt("pageSize"))
                    if (all.size.toLong() != expected) {
                        fail("reading_catalog_changed_refresh_required")
                        return
                    }
                    present(JSONObject(last.toString()).put("items", JSONArray(all.values.toList())).put("selectionToken", selectionToken))
                } catch (_: org.json.JSONException) {
                    fail("invalid_response")
                }
                return
            }
            status.text = tr("正在加载此前页面：", "Loading preceding pages: ") + "$page / $lastPage"
            ask(
                "library.page",
                JSONObject()
                    .put(
                        "mode",
                        "reading",
                    ).put("tab", state.tab)
                    .put("session", JSONObject(prefixSession.toString()).put("page", page))
                    .put("restore", false),
            ) { value, error ->
                if (closed || token != epoch) return@ask
                if (error != null || value?.optBoolean("ok") != true) {
                    fail(error ?: "invalid_response")
                    return@ask
                }
                try {
                    if (value.getInt("total") != last.getInt("total")) {
                        fail("reading_catalog_changed_refresh_required")
                        return@ask
                    }
                    val items = value.getJSONArray("items")
                    for (i in 0 until items.length()) {
                        val item = items.getJSONObject(i)
                        all[item.getString("id")] = item
                    }
                    selectionToken = value.getString("selectionToken")
                    page++
                    main.post { next() }
                } catch (_: org.json.JSONException) {
                    fail("invalid_response")
                }
            }
        }
        next()
    }

    private fun surfaceBg() = if (ink == android.graphics.Color.BLACK) android.graphics.Color.WHITE else android.graphics.Color.BLACK

    private fun activeViewMode(): String = if (reading) state.readingViewMode else state.viewMode

    private fun setActiveViewMode(mode: String) {
        if (reading) state.readingViewMode = mode else state.viewMode = mode
    }

    private fun toggleManage() {
        state.manage = !state.manage
        state.selected.clear()
        load()
    }

    private fun sortShortLabel(sortBy: String): String =
        when (sortBy) {
            "added" -> tr("加入", "Added")
            "published" -> tr("出版", "Pub")
            "title" -> tr("书名", "Title")
            "author" -> tr("作者", "Author")
            "progress" -> tr("进度", "Progress")
            else -> tr("最近", "Recent")
        }

    private fun activeAdvancedFilterCount(): Int {
        var count = 0
        for (key in listOf(
            "formatFilter",
            "languageFilter",
            "audienceFilter",
            "workCountryFilter",
            "workPeriodFilter",
            "availabilityFilter",
            "classificationStatusFilter",
            "textbookFilter",
            "ancientTextFilter",
        )) {
            val v = session.optString(key)
            if (v.isNotBlank() && v != "all") count++
        }
        val tags = session.optJSONArray("tagFilter")
        if (tags != null && tags.length() > 0) count++
        return count
    }

    private fun buildTopPagerBar(
        page: Int,
        pages: Int,
        total: Int,
        panelBg: Int,
    ): View {
        val bar =
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(NativeUi.dp(activity, 2), NativeUi.dp(activity, 6), NativeUi.dp(activity, 2), NativeUi.dp(activity, 4))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        val cue = if (pages > 1) " ▾" else ""
        val summary =
            TextView(activity).apply {
                text = tr("共", "Total ") + " $total " + tr("册", "items") + " · " + tr("第", "P.") + "$page/$pages$cue"
                textSize = 12.5f
                typeface = NativeUi.monoTypeface(false)
                fontFeatureSettings = "tnum"
                setTextColor(if (pages > 1) NativeUi.secondary(panelBg) else NativeUi.secondary(panelBg))
                if (pages > 1) {
                    setPadding(NativeUi.dp(activity, 2), NativeUi.dp(activity, 4), NativeUi.dp(activity, 8), NativeUi.dp(activity, 4))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        if (canAct()) openPageJumpDialog(page, pages)
                    }
                }
            }
        bar.addView(summary, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (pages > 1) {
            bar.addView(
                button(tr("‹ 上页", "‹ Prev")) {
                    session.put("page", page - 1)
                    resetScroll()
                    load(persist = !reading)
                }.apply {
                    isEnabled = page > 1
                    NativeUi.styleEditorialRailItem(this, false, ink, panelBg)
                    textSize = 13f
                },
            )
            bar.addView(NativeUi.railSeparator(activity, panelBg, heightDp = 14))
            bar.addView(
                button(tr("下页 ›", "Next ›")) {
                    session.put("page", page + 1)
                    resetScroll()
                    load(persist = !reading)
                }.apply {
                    isEnabled = page < pages
                    NativeUi.styleEditorialRailItem(this, false, ink, panelBg)
                    textSize = 13f
                },
            )
        }
        return bar
    }

    private fun buildResumeCard(lastRead: JSONObject): View {
        val stripBg = surfaceBg()
        val pct =
            if (!lastRead.isNull("progress") && lastRead.optDouble("progress").isFinite()) {
                (lastRead.optDouble("progress").coerceIn(0.0, 1.0) * 100).toInt()
            } else {
                0
            }
        val fill = android.graphics.drawable.GradientDrawable().apply { setColor(NativeUi.mutedSurface(stripBg)) }
        val topRule = android.graphics.drawable.GradientDrawable().apply { setColor(NativeUi.divider(stripBg)) }
        val bottomRule = android.graphics.drawable.GradientDrawable().apply { setColor(NativeUi.divider(stripBg)) }
        val leftRule = android.graphics.drawable.GradientDrawable().apply { setColor(ink) }
        val spotlightBg =
            android.graphics.drawable.LayerDrawable(arrayOf(fill, topRule, bottomRule, leftRule)).apply {
                setLayerHeight(1, NativeUi.dp(activity, 1))
                setLayerGravity(1, android.view.Gravity.TOP)
                setLayerHeight(2, NativeUi.dp(activity, 1))
                setLayerGravity(2, android.view.Gravity.BOTTOM)
                setLayerWidth(3, NativeUi.dp(activity, 3))
                setLayerGravity(3, android.view.Gravity.START)
            }
        val card =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = spotlightBg
                setPadding(
                    NativeUi.dp(activity, 14),
                    NativeUi.dp(activity, 10),
                    NativeUi.dp(activity, 10),
                    NativeUi.dp(activity, 10),
                )
                layoutParams =
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = NativeUi.dp(activity, 10)
                    }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    if (canAct()) remember(lastRead.getString("id")) { openReader(lastRead) }
                }
            }
        val mainRow =
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
        val infoCol = column()
        val captionParts = mutableListOf(tr("上次阅读", "Last read"))
        val author = lastRead.optString("author").takeIf { it.isNotBlank() && it != "null" }
        if (author != null) captionParts.add(author)
        if (pct > 0) captionParts.add("$pct%")
        infoCol.addView(
            TextView(activity).apply {
                text = captionParts.joinToString(" · ")
                textSize = 11.5f
                typeface = NativeUi.monoTypeface(false)
                fontFeatureSettings = "tnum"
                setTextColor(NativeUi.secondary(stripBg))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            },
        )
        infoCol.addView(
            TextView(activity).apply {
                text = lastRead.optString("title")
                textSize = 16f
                setTypeface(NativeUi.editorialTypeface(true), android.graphics.Typeface.BOLD)
                setTextColor(ink)
                setPadding(0, NativeUi.dp(activity, 2), 0, NativeUi.dp(activity, 2))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            },
        )
        if (pct > 0) {
            infoCol.addView(
                NativeUi.foreEdgeProgressBar(activity, pct, ink, stripBg, 96).apply {
                    (layoutParams as LinearLayout.LayoutParams).topMargin = NativeUi.dp(activity, 4)
                },
            )
        }
        mainRow.addView(infoCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val btnRow =
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
        btnRow.addView(
            button(tr("详情", "Details")) {
                remember(lastRead.getString("id")) { openDetails(lastRead) }
            }.apply {
                NativeUi.styleEditorialRailItem(this, false, ink, stripBg)
                textSize = 13f
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = NativeUi.dp(activity, 6) }
            },
        )
        btnRow.addView(
            NativeUi.primaryButton(activity, tr("继续", "Open"), ink, stripBg) {
                if (canAct()) remember(lastRead.getString("id")) { openReader(lastRead) }
            }.apply {
                textSize = 13f
                minHeight = NativeUi.dp(activity, 40)
                minimumHeight = NativeUi.dp(activity, 40)
                setPadding(NativeUi.dp(activity, 14), NativeUi.dp(activity, 6), NativeUi.dp(activity, 14), NativeUi.dp(activity, 6))
            },
        )
        mainRow.addView(btnRow)
        card.addView(mainRow)
        return card
    }

    private fun filtersChanged() {
        session.put("page", 1).put("orderedBookIds", JSONArray()).put("returnedFromReader", false)
        session.remove("lastViewedBookId")
        state.returnToId =
            ""
        state.selected.clear()
        resetScroll()
        load(persist = true)
    }

    private fun choose(
        title: String,
        values: List<Pair<String, String>>,
        selectedKey: String? = null,
        action: (String) -> Unit,
    ) {
        if (values.isEmpty() || !canAct()) return
        val owner = epoch
        val bg = surfaceBg()
        val list = column()
        lateinit var modal: NativeEinkDialog
        values.forEachIndexed { idx, (key, caption) ->
            val isCurrent = selectedKey != null && key == selectedKey
            val itemBtn =
                if (isCurrent) {
                    NativeUi.primaryButton(activity, caption, ink, bg) {
                        modal.dismiss()
                        if (owner == epoch && canAct()) action(key)
                    }
                } else {
                    button(caption) {
                        modal.dismiss()
                        if (owner == epoch && canAct()) action(key)
                    }
                }
            itemBtn.gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
            list.addView(
                itemBtn,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (idx < values.lastIndex) bottomMargin = NativeUi.dp(activity, 8)
                },
            )
        }
        modal =
            NativeEinkDialog(
                activity,
                title,
                list,
                ink,
                bg,
                listOf(AlertDialog.BUTTON_NEGATIVE to tr("取消", "Cancel")),
                onDismissed = repaint,
            )
        track(modal)
    }

    fun menuActions(): List<Pair<String, () -> Unit>> {
        if (!canAct()) return emptyList()
        val facets = current.optJSONObject("facets") ?: return emptyList()
        val owner = epoch
        val commands =
            listOf<Pair<String, () -> Unit>>(
                tr("排序", "Sort") to {
                    choose(
                        tr("排序", "Sort"),
                        listOf(
                            "added" to tr("加入时间", "Added"),
                            "recent" to tr("最近阅读", "Last read"),
                            "published" to tr("出版时间", "Publication"),
                            "title" to tr("书名", "Title"),
                            "author" to tr("作者", "Author"),
                            "progress" to tr("进度", "Progress"),
                        ),
                    ) {
                        session.put("sortBy", it)
                        filtersChanged()
                    }
                },
                tr("筛选", "Filters") to { advanced(facets) },
                tr("显示数量", "Page size") to {
                    choose(tr("每页数量", "Page size"), listOf("12" to "12", "24" to "24")) {
                        session.put("pageSize", it.toInt())
                        filtersChanged()
                    }
                },
                tr("管理 / 多选", "Manage / select") to {
                    toggleManage()
                },
            )
        val management =
            commands.drop(2) +
                listOf(
                    tr("导入", "Import") to { userAction("importBooks") },
                    tr("文件夹", "Folder") to { userAction("selectFolder") },
                    tr("重新扫描", "Rescan") to { userAction("recheckFolder") },
                )
        val actions =
            if (reading) {
                commands.drop(1)
            } else {
                listOf(tr("+ 导入", "+ Import") to { userAction("importBooks") }) +
                    commands.take(2) +
                    listOf(
                        tr("书单", "Booklists") to { chooseBooklist() },
                        tr("管理", "Manage") to {
                            choose(tr("管理", "Manage"), management.mapIndexed { index, entry -> index.toString() to entry.first }) {
                                management[it.toInt()].second()
                            }
                        },
                    )
            }
        return actions.map { action -> action.first to { if (owner == epoch && canAct()) action.second() } }
    }

    private fun draw(
        result: JSONObject,
        token: Long,
    ) {
        root.removeAllViews()
        root.isEnabled = true
        failed = false
        keywordInput?.isEnabled = true
        retry.visibility = View.GONE
        status.text =
            if (state.outcomeUnknown) {
                tr(
                    "上次批量结果未确认；不自动重放。请保留应用并核对。",
                    "Previous batch outcome is unconfirmed; it will not be replayed.",
                )
            } else {
                ""
            }
        notice.visibility = if (status.text.isEmpty()) View.GONE else View.VISIBLE
        onSummary(
            if (reading) {
                val tabCounts = result.optJSONObject("tabCounts") ?: JSONObject()
                val activeCount = tabCounts.optInt("reading", result.optInt("total"))
                "$activeCount " + tr("在读", "reading") + " · " + tr("累计", "Total") +
                    " ${(result.optDouble("readingSeconds", 0.0) / 60).toInt()} min"
            } else {
                "${result.getInt("allCount")} " + tr("本/篇", "books/papers") + " · " + tr("累计阅读", "Cumulative reading") +
                    " ${(result.optDouble("readingSeconds", 0.0) / 60).toInt()} min"
            },
        )
        currentPageNumber = result.optInt("page", 1).coerceAtLeast(1)
        totalPageCount = result.optInt("totalPages", 1).coerceAtLeast(1)
        if (!reading && !state.manage) {
            val lastRead = result.optJSONObject("lastReadBook")
            if (lastRead != null && lastRead.optString("id").isNotBlank()) {
                root.addView(buildResumeCard(lastRead))
            }
        }
        if (reading) {
            val counts = result.optJSONObject("tabCounts") ?: JSONObject()
            val tabDefs =
                listOf(
                    "reading" to tr("在读", "Reading"),
                    "recent" to tr("最近", "Recent"),
                    "wanted" to tr("想读", "Wanted"),
                    "paused" to tr("暂缓", "Paused"),
                    "finished" to tr("已读", "Finished"),
                    "abandoned" to tr("弃读", "Abandoned"),
                )
            for ((id, _) in tabDefs) {
                if (id != "recent" && counts.optInt(id, 0) < 0) {
                    throw org.json.JSONException("invalid_tab_count")
                }
            }
            val readingTabs =
                tabDefs.map { (id, label) ->
                    (if (id == "recent") tr("最近阅读", "Recent reading") else "$label (${counts.optInt(id, 0)})") to
                        {
                            state.tab = id
                            session.put("page", 1)
                            state.selected.clear()
                            load()
                        }
                } + (
                    if (onRecommendations != null) {
                        listOf(
                            tr("推荐", "Recommendations") to {
                                onRecommendations.invoke()
                            },
                        )
                    } else {
                        emptyList()
                    }
                )
            tabs(
                root,
                readingTabs,
                listOf("reading", "recent", "wanted", "paused", "finished", "abandoned").indexOf(state.tab),
                archiveDividerIndex = 3,
            )
            val readingBg = surfaceBg()
            val readingRailRow =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
            for ((modeKey, modeLabel) in listOf(
                "list" to tr("列表", "List"),
                "two-col" to tr("双列", "2-Col"),
                "grid" to tr("网格", "Grid"),
            )) {
                readingRailRow.addView(
                    button(modeLabel) {
                        if (activeViewMode() != modeKey) {
                            setActiveViewMode(modeKey)
                            draw(current, epoch)
                            repaint()
                        }
                    }.apply {
                        NativeUi.styleEditorialRailItem(this, activeViewMode() == modeKey, ink, readingBg)
                        textSize = 13.5f
                    },
                )
            }
            readingRailRow.addView(NativeUi.railSeparator(activity, readingBg))
            val currentReadingSort = session.optString("sortBy", "recent")
            readingRailRow.addView(
                button(tr("排序·", "Sort: ") + sortShortLabel(currentReadingSort) + " ▾") {
                    choose(
                        tr("排序", "Sort"),
                        listOf(
                            "recent" to tr("最近阅读", "Last read"),
                            "progress" to tr("进度", "Progress"),
                            "title" to tr("书名", "Title"),
                            "author" to tr("作者", "Author"),
                            "added" to tr("加入时间", "Added"),
                        ),
                        selectedKey = currentReadingSort,
                    ) { chosenSort ->
                        session.put("sortBy", chosenSort)
                        session.put("page", 1)
                        resetScroll()
                        load(persist = false)
                    }
                }.apply {
                    NativeUi.styleEditorialRailItem(this, false, ink, readingBg)
                    textSize = 13.5f
                },
            )
            readingRailRow.addView(NativeUi.railSeparator(activity, readingBg))
            readingRailRow.addView(
                button(tr("管理", "Manage")) { toggleManage() }.apply {
                    NativeUi.styleEditorialRailItem(this, state.manage, ink, readingBg)
                    textSize = 13.5f
                },
            )
            val readingRailHost =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = NativeUi.bottomRuleBackground(activity, readingBg, NativeUi.divider(readingBg), 1)
                    layoutParams =
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = NativeUi.dp(activity, 6)
                        }
                }
            readingRailHost.addView(
                NativeUi.configureEinkHorizontalScroll(
                    android.widget.HorizontalScrollView(activity).apply {
                        isHorizontalScrollBarEnabled = false
                        addView(readingRailRow)
                    },
                ),
            )
            root.addView(readingRailHost)
        }
        if (!reading) {
            val values = result.getJSONObject("facets").getJSONArray("categoryFilter")
            val categories =
                (0 until values.length()).map { values.getJSONObject(it) }.filter {
                    val count = it.getInt("count")
                    if (count < 0) throw org.json.JSONException("invalid_category_count")
                    count > 0
                }
            val visibleCategoryValues = categories.map { it.getString("value") }.toSet()
            if (categories.isNotEmpty()) {
                tabs(
                    root,
                    listOf(
                        (tr("全部", "All") + " (${result.getInt("allCount")})") to {
                            session.put("categoryFilter", "")
                            filtersChanged()
                        },
                    ) +
                        categories.map { category ->
                            "${category.getString("label")} (${category.getInt("count")})" to {
                                session.put("categoryFilter", category.getString("value"))
                                filtersChanged()
                            }
                        },
                    if (session.optString("categoryFilter").isEmpty()) {
                        0
                    } else {
                        1 +
                            categories.indexOfFirst {
                                it.getString("value") == session.optString("categoryFilter")
                            }
                    },
                )
            }
            val bg = surfaceBg()
            val facetsObj = result.optJSONObject("facets")
            val viewRailRow =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
            for ((modeKey, modeLabel) in listOf(
                "list" to tr("列表", "List"),
                "two-col" to tr("双列", "2-Col"),
                "grid" to tr("网格", "Grid"),
            )) {
                viewRailRow.addView(
                    button(modeLabel) {
                        if (activeViewMode() != modeKey) {
                            setActiveViewMode(modeKey)
                            draw(current, epoch)
                            repaint()
                        }
                    }.apply {
                        NativeUi.styleEditorialRailItem(this, activeViewMode() == modeKey, ink, bg)
                        textSize = 13.5f
                    },
                )
            }
            if (facetsObj != null) {
                viewRailRow.addView(NativeUi.railSeparator(activity, bg))
                val curSort = session.optString("sortBy", "recent")
                viewRailRow.addView(
                    button(tr("排序·", "Sort: ") + sortShortLabel(curSort) + " ▾") {
                        choose(
                            tr("排序", "Sort"),
                            listOf(
                                "added" to tr("加入时间", "Added"),
                                "recent" to tr("最近阅读", "Last read"),
                                "published" to tr("出版时间", "Publication"),
                                "title" to tr("书名", "Title"),
                                "author" to tr("作者", "Author"),
                                "progress" to tr("进度", "Progress"),
                            ),
                            selectedKey = curSort,
                        ) {
                            session.put("sortBy", it)
                            filtersChanged()
                        }
                    }.apply {
                        NativeUi.styleEditorialRailItem(this, false, ink, bg)
                        textSize = 13.5f
                    },
                )
                val advCount = activeAdvancedFilterCount()
                viewRailRow.addView(
                    button(if (advCount > 0) tr("筛选", "Filter") + " ($advCount)" else tr("筛选 ▾", "Filter ▾")) { advanced(facetsObj) }.apply {
                        NativeUi.styleEditorialRailItem(this, advCount > 0, ink, bg)
                        textSize = 13.5f
                    },
                )
                val activeId = session.optString("activeBooklistId")
                viewRailRow.addView(
                    button(tr("书单", "Booklists")) { chooseBooklist() }.apply {
                        NativeUi.styleEditorialRailItem(this, activeId.isNotBlank(), ink, bg)
                        textSize = 13.5f
                    },
                )
                viewRailRow.addView(NativeUi.railSeparator(activity, bg))
                val curStatus = session.optString("statusFilter", "")
                for ((statusKey, statusCaption) in listOf(
                    "reading" to tr("在读", "Reading"),
                    "wanted" to tr("想读", "Wanted"),
                    "finished" to tr("已读", "Finished"),
                )) {
                    viewRailRow.addView(
                        button(statusCaption) {
                            session.put("statusFilter", if (curStatus == statusKey) "" else statusKey)
                            filtersChanged()
                        }.apply {
                            NativeUi.styleEditorialRailItem(this, curStatus == statusKey, ink, bg)
                            textSize = 13.5f
                        },
                    )
                }
            }
            viewRailRow.addView(NativeUi.railSeparator(activity, bg))
            viewRailRow.addView(
                button(tr("管理", "Manage")) { toggleManage() }.apply {
                    NativeUi.styleEditorialRailItem(this, state.manage, ink, bg)
                    textSize = 13.5f
                },
            )
            viewRailRow.addView(
                button(tr("+ 导入", "+ Import")) { userAction("importBooks") }.apply {
                    NativeUi.styleEditorialRailItem(this, false, ink, bg)
                    textSize = 13.5f
                },
            )
            val viewRailHost =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = NativeUi.bottomRuleBackground(activity, bg, NativeUi.divider(bg), 1)
                    layoutParams =
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = NativeUi.dp(activity, 6)
                        }
                }
            viewRailHost.addView(
                NativeUi.configureEinkHorizontalScroll(
                    android.widget.HorizontalScrollView(activity).apply {
                        isHorizontalScrollBarEnabled = false
                        addView(viewRailRow)
                    },
                ),
            )
            root.addView(viewRailHost)

            val activeChips = collectActiveFilterChips(visibleCategoryValues)
            if (activeChips.isNotEmpty()) {
                val chipFlow =
                    NativeActionFlow(activity).apply {
                        layoutParams =
                            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                bottomMargin = NativeUi.dp(activity, 6)
                            }
                    }
                for ((chipLabel, clearAction) in activeChips) {
                    chipFlow.addView(
                        button("$chipLabel ×") { clearAction() }.apply {
                            NativeUi.styleEditorialRailItem(this, false, ink, bg)
                            textSize = 13f
                        },
                    )
                }
                chipFlow.addView(
                    NativeUi.outlinedActionButton(activity, tr("清空筛选", "Reset filters"), ink, bg) {
                        clearAllFilters()
                    },
                )
                root.addView(chipFlow)
            }
        }
        val items = result.getJSONArray("items")
        if (state.manage) management(result, items)
        if (items.length() == 0) {
            val emptyLibrary = result.getInt("allCount") == 0
            val bg = surfaceBg()
            val emptyCard =
                column().apply {
                    background = NativeUi.hairlineShape(activity, bg, true)
                    setPadding(NativeUi.dp(activity, 20), NativeUi.dp(activity, 20), NativeUi.dp(activity, 20), NativeUi.dp(activity, 20))
                    layoutParams =
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            topMargin = NativeUi.dp(activity, 12)
                            bottomMargin = NativeUi.dp(activity, 12)
                        }
                }
            emptyCard.addView(
                TextView(activity).apply {
                    text = "INDEX // EMPTY"
                    textSize = 12f
                    typeface = NativeUi.monoTypeface(true)
                    setTextColor(NativeUi.secondary(bg))
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
            )
            emptyCard.addView(
                text(if (emptyLibrary) tr("还没有藏书", "Your library is empty") else tr("没有匹配记录。", "No matching records."), 18f, true).apply {
                    typeface = NativeUi.editorialTypeface(true)
                },
            )
            emptyCard.addView(
                text(
                    if (emptyLibrary) {
                        tr(
                            "直接导入本地书籍，或添加文石监控文件夹开始阅读。",
                            "Import local books or add a monitored folder to start reading.",
                        )
                    } else {
                        tr("试试其他关键词、筛选条件或阅读状态。", "Try another search, filter or reading status.")
                    },
                ).apply {
                    setTextColor(NativeUi.secondary(bg))
                },
            )
            if (emptyLibrary && !reading) {
                val emptyActions =
                    NativeActionFlow(activity).apply {
                        layoutParams =
                            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                topMargin = NativeUi.dp(activity, 10)
                            }
                    }
                emptyActions.addView(
                    NativeUi.primaryButton(activity, tr("导入书籍", "Import books"), ink, bg) {
                        userAction("importBooks")
                    },
                )
                emptyActions.addView(
                    button(tr("选择监控文件夹", "Choose folder")) {
                        userAction("selectFolder")
                    },
                )
                emptyCard.addView(emptyActions)
            } else if (!emptyLibrary && !reading) {
                emptyCard.addView(
                    NativeUi.primaryButton(activity, tr("清除全部筛选", "Clear all filters"), ink, bg) {
                        clearAllFilters()
                    }.apply {
                        layoutParams =
                            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                topMargin = NativeUi.dp(activity, 10)
                            }
                    },
                )
            }
            root.addView(emptyCard)
        }
        val totalItems = result.optInt("total", 0)
        if (totalItems > 0 && totalPageCount > 1 && !state.manage) {
            root.addView(buildTopPagerBar(currentPageNumber, totalPageCount, totalItems, surfaceBg()))
        }
        val activeMode = activeViewMode()
        val widthDp = activity.resources.displayMetrics.widthPixels / activity.resources.displayMetrics.density
        val spanCount =
            when (activeMode) {
                "grid" -> (widthDp / 160f).toInt().coerceIn(2, 4)
                "two-col" -> if (widthDp >= 680f) 2 else 1
                else -> 1
            }
        val cardBuilder: (JSONObject, () -> Unit, () -> Unit) -> View =
            if (activeMode == "grid" && makeGridCard != null) makeGridCard else makeCard
        activeBooksToken = token
        activeBooksCardBuilder = cardBuilder
        activeBooksReturnTargetFound = false

        // D1: Typed reusable ViewHolder — zero removeAllViews() inside bindItemView.
        class BookSlotHolder(
            val root: LinearLayout,
            val check: CheckBox,
            val row: LinearLayout,
            val coverBox: android.widget.FrameLayout,
            val coverImage: ImageView,
            val coverFallback: TextView,
            val titleView: TextView,
            val metaView: TextView,
            val progressBar: View,
            val progressFill: View,
            val ctaBtn: Button,
            val detailBtn: Button,
            val bgColor: Int,
        ) {
            var boundBook: JSONObject? = null
            var boundId: String = ""
        }

        val adapter =
            booksAdapter
                ?: NativeRecyclerAdapter(
                    createItemView = { _, viewType ->
                        val isGrid = viewType == 1
                        val bg = surfaceBg()
                        val wrapper = column()
                        val check =
                            CheckBox(activity).apply {
                                setTextColor(ink)
                                visibility = View.GONE
                            }
                        wrapper.addView(check)
                        val cardRoot =
                            column().apply {
                                isFocusable = true
                                isClickable = true
                                setPadding(NativeUi.dp(activity, 4), NativeUi.dp(activity, 10), NativeUi.dp(activity, 4), NativeUi.dp(activity, 10))
                                background =
                                    if (isGrid) {
                                        android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
                                    } else {
                                        NativeUi.bookRowBackground(activity, bg, false)
                                    }
                            }
                        val coverBox =
                            android.widget.FrameLayout(activity).apply {
                                background = NativeUi.hairlineShape(activity, bg, true)
                                clipToOutline = true
                            }
                        val fallbackTitle =
                            TextView(activity).apply {
                                textSize = if (isGrid) 12f else 10.5f
                                setTextColor(ink)
                                gravity = android.view.Gravity.CENTER
                                maxLines = if (isGrid) 4 else 3
                                setPadding(NativeUi.dp(activity, 6), NativeUi.dp(activity, 8), NativeUi.dp(activity, 6), NativeUi.dp(activity, 8))
                            }
                        val coverImg = ImageView(activity).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
                        coverBox.addView(fallbackTitle, android.widget.FrameLayout.LayoutParams(-1, -1))
                        coverBox.addView(coverImg, android.widget.FrameLayout.LayoutParams(-1, -1))

                        val titleView =
                            TextView(activity).apply {
                                textSize = if (isGrid) 14.5f else 16f
                                setTextColor(ink)
                                setTypeface(NativeUi.editorialTypeface(true), android.graphics.Typeface.BOLD)
                                maxLines = 2
                                ellipsize = android.text.TextUtils.TruncateAt.END
                            }
                        val metaView =
                            TextView(activity).apply {
                                textSize = 12f
                                setTextColor(NativeUi.secondary(bg))
                                typeface = NativeUi.monoTypeface(false)
                                fontFeatureSettings = "tnum"
                                maxLines = 1
                                ellipsize = android.text.TextUtils.TruncateAt.END
                            }
                        val progressFill =
                            View(activity).apply {
                                setBackgroundColor(ink)
                            }
                        val progressBar =
                            LinearLayout(activity).apply {
                                orientation = LinearLayout.HORIZONTAL
                                setBackgroundColor(NativeUi.divider(bg))
                                visibility = View.GONE
                                addView(progressFill, LinearLayout.LayoutParams(0, NativeUi.dp(activity, 3), 0f))
                                addView(View(activity), LinearLayout.LayoutParams(0, NativeUi.dp(activity, 3), 1f))
                            }
                        val ctaBtn =
                            NativeUi.outlinedActionButton(activity, tr("阅读", "Read"), ink, bg) {}
                        val detailBtn =
                            NativeUi.outlinedActionButton(activity, tr("详情", "Details"), ink, bg) {}

                        if (isGrid) {
                            cardRoot.addView(coverBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, NativeUi.dp(activity, 196)).apply { bottomMargin = NativeUi.dp(activity, 6) })
                            cardRoot.addView(progressBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, NativeUi.dp(activity, 3)).apply { bottomMargin = NativeUi.dp(activity, 6) })
                            cardRoot.addView(titleView)
                            cardRoot.addView(metaView)
                            val gridActions = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.END }
                            detailBtn.text = "ⓘ"
                            detailBtn.minWidth = NativeUi.dp(activity, 48)
                            detailBtn.minimumWidth = NativeUi.dp(activity, 48)
                            detailBtn.minHeight = NativeUi.dp(activity, 48)
                            detailBtn.minimumHeight = NativeUi.dp(activity, 48)
                            gridActions.addView(detailBtn)
                            cardRoot.addView(gridActions)
                        } else {
                            val hRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
                            hRow.addView(coverBox, LinearLayout.LayoutParams(NativeUi.dp(activity, 58), NativeUi.dp(activity, 78)).apply { marginEnd = NativeUi.dp(activity, 14) })
                            val infoCol = column()
                            infoCol.addView(titleView)
                            infoCol.addView(metaView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = NativeUi.dp(activity, 3) })
                            infoCol.addView(progressBar, LinearLayout.LayoutParams(NativeUi.dp(activity, 120), NativeUi.dp(activity, 3)).apply { topMargin = NativeUi.dp(activity, 6) })
                            hRow.addView(infoCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                            ctaBtn.minHeight = NativeUi.dp(activity, 48)
                            ctaBtn.minimumHeight = NativeUi.dp(activity, 48)
                            hRow.addView(ctaBtn, LinearLayout.LayoutParams(-2, -2).apply { marginStart = NativeUi.dp(activity, 10) })
                            cardRoot.addView(hRow)
                        }
                        wrapper.addView(cardRoot)
                        wrapper.tag =
                            BookSlotHolder(
                                root = wrapper,
                                check = check,
                                row = cardRoot,
                                coverBox = coverBox,
                                coverImage = coverImg,
                                coverFallback = fallbackTitle,
                                titleView = titleView,
                                metaView = metaView,
                                progressBar = progressBar,
                                progressFill = progressFill,
                                ctaBtn = ctaBtn,
                                detailBtn = detailBtn,
                                bgColor = bg,
                            )
                        wrapper
                    },
                    bindItemView = { holder, item ->
                        val slot = holder.contentView?.tag as? BookSlotHolder ?: return@NativeRecyclerAdapter
                        val view = item.payload as? JSONObject ?: return@NativeRecyclerAdapter
                        val id = item.id
                        slot.boundBook = view
                        slot.boundId = id
                        val hasCompleteFields = view.has("fileName")
                        val isSelected = id in state.selected
                        slot.check.setOnCheckedChangeListener(null)
                        slot.check.text = tr("选择", "Select") + " · " + view.optString("title")
                        slot.check.isChecked = isSelected
                        slot.check.visibility = if (state.manage) View.VISIBLE else View.GONE
                        slot.check.setOnCheckedChangeListener { _, checked ->
                            if (!canAct()) return@setOnCheckedChangeListener
                            if (checked) state.selected.add(id) else state.selected.remove(id)
                            selectionStatus.text = tr("已选择", "Selected") + " ${state.selected.size}"
                            slot.row.isSelected = checked
                        }
                        slot.row.isSelected = isSelected
                        slot.titleView.text = view.optString("title")
                        slot.coverFallback.text = view.optString("title")
                        val author = view.optString("author").takeUnless { it.isBlank() || it == "null" } ?: tr("未知作者", "Unknown author")
                        val fmt = view.optString("format").uppercase()
                        val hasProgress = !view.isNull("progress") && view.optDouble("progress").isFinite()
                        val pct = if (hasProgress) (view.optDouble("progress").coerceIn(0.0, 1.0) * 100).toInt() else 0
                        val metaParts = mutableListOf(author)
                        if (fmt.isNotEmpty()) metaParts.add(fmt)
                        if (pct > 0) metaParts.add("$pct%")
                        if (!view.isNull("pinnedAt") && view.optLong("pinnedAt", 0L) > 0L) metaParts.add(tr("置顶", "Pinned"))
                        slot.metaView.text = metaParts.joinToString(" · ")
                        if (pct > 0) {
                            slot.progressBar.visibility = View.VISIBLE
                            val fillLp = slot.progressFill.layoutParams as LinearLayout.LayoutParams
                            fillLp.weight = pct.toFloat()
                            slot.progressFill.layoutParams = fillLp
                            val pb = slot.progressBar as LinearLayout
                            val emptyLp = pb.getChildAt(1).layoutParams as LinearLayout.LayoutParams
                            emptyLp.weight = (100 - pct).toFloat()
                            pb.getChildAt(1).layoutParams = emptyLp
                        } else {
                            slot.progressBar.visibility = View.GONE
                        }
                        val targetW = if (item.viewType == 1) 180 else 116
                        val targetH = if (item.viewType == 1) 240 else 156
                        NativeEinkCoverPipeline.bindCover(
                            slot.coverImage,
                            slot.coverFallback,
                            id,
                            view.optString("coverPath"),
                            targetW,
                            targetH,
                            repaint,
                        )
                        val openAction = {
                            if (!view.optBoolean("supported", true)) {
                                status.text = tr("此旧格式已停止阅读支持；元数据保留。", "This legacy format is no longer readable; metadata is retained.")
                            } else {
                                remember(id) { openReader(view) }
                            }
                        }
                        val detailAction = {
                            if (state.manage) {
                                if (canAct()) slot.check.isChecked = !slot.check.isChecked
                            } else {
                                remember(id) { openDetails(view) }
                            }
                        }
                        slot.ctaBtn.text = if (reading || pct > 0) tr("继续", "Continue") else tr("阅读", "Read")
                        slot.ctaBtn.visibility = if (state.manage || item.viewType == 1) View.GONE else View.VISIBLE
                        slot.ctaBtn.setOnClickListener { openAction() }
                        slot.detailBtn.setOnClickListener { detailAction() }
                        slot.row.setOnClickListener {
                            if (item.viewType == 1 && !state.manage) openAction() else detailAction()
                        }
                        if (hasCompleteFields && state.returnToId == id && !activeBooksReturnTargetFound) {
                            activeBooksReturnTargetFound = true
                            val targetToken = activeBooksToken
                            slot.row.post {
                                if (!closed && targetToken == epoch && slot.row.isAttachedToWindow) {
                                    slot.row.requestRectangleOnScreen(Rect(0, 0, slot.row.width, slot.row.height), true)
                                    state.returnToId = ""
                                }
                            }
                        }
                    },
                ).also { booksAdapter = it }

        val recycler =
            booksRecycler
                ?: (
                    if (spanCount > 1) {
                        NativeRecyclerList.createGrid(activity, spanCount, adapter)
                    } else {
                        NativeRecyclerList.createList(activity, adapter)
                    }
                ).also { booksRecycler = it }
        NativeRecyclerList.applyLayoutMode(recycler, spanCount)
        (recycler.parent as? ViewGroup)?.removeView(recycler)
        root.addView(
            recycler,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        fun withResolvedCover(raw: JSONObject, complete: Boolean): JSONObject {
            val id = raw.optString("id")
            if (complete && raw.optBoolean("hasCover") && !raw.has("coverPath")) {
                val safeId =
                    id.isNotEmpty() && id != "." && id != ".." &&
                        !id.contains('/') && !id.contains('\\') && !id.contains('\u0000')
                if (safeId) {
                    val localCover = resolveCoverPath(id)
                    if (localCover.isNotEmpty()) {
                        return JSONObject(raw.toString()).put("coverPath", localCover)
                    }
                }
            }
            return raw
        }

        val idArray = JSONArray()
        val initialList = ArrayList<NativeRecyclerItem>(items.length())
        val pendingById = LinkedHashMap<String, JSONObject>()
        for (i in 0 until items.length()) {
            val rawView = items.getJSONObject(i)
            val id = rawView.getString("id")
            val hasCompleteFields = rawView.has("fileName")
            val view = withResolvedCover(rawView, hasCompleteFields)
            val fp = itemFingerprint(activeMode, view, hasCompleteFields)
            initialList.add(NativeRecyclerItem(id, if (activeMode == "grid") 1 else 0, fp, view))
            if (!hasCompleteFields) {
                idArray.put(id)
                pendingById[id] = rawView
            }
        }
        adapter.submitList(initialList)

        if (pendingById.isNotEmpty()) {
            ask("library.booksByIds", JSONObject().put("ids", idArray)) { batchRes, err ->
                if (token != epoch) return@ask
                val booksObj = batchRes?.optJSONObject("books")
                val updatedList = ArrayList<NativeRecyclerItem>(initialList.size)
                for (entry in initialList) {
                    val pendingView = pendingById[entry.id]
                    if (pendingView == null) {
                        updatedList.add(entry)
                        continue
                    }
                    val rawBook = booksObj?.optJSONObject(entry.id)
                    if (err != null || rawBook == null) {
                        updatedList.add(entry)
                        continue
                    }
                    val hydrated =
                        JSONObject(rawBook.toString())
                            .put("effectiveReadingStatus", pendingView.getString("effectiveReadingStatus"))
                            .put("supported", pendingView.getBoolean("supported"))
                    val book = withResolvedCover(hydrated, true)
                    val fp = itemFingerprint(activeMode, book, true)
                    updatedList.add(NativeRecyclerItem(entry.id, entry.viewType, fp, book))
                }
                adapter.submitList(updatedList)
                repaint()
            }
        }
        val page = result.getInt("page")
        val pages = result.getInt("totalPages")
        val panelBg = surfaceBg()
        if (result.getInt("total") == 0) return
        if (pages > 1) {
            val pagingBar =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(NativeUi.dp(activity, 4), NativeUi.dp(activity, 14), NativeUi.dp(activity, 4), NativeUi.dp(activity, 10))
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                }
            val pageInfo =
                TextView(activity).apply {
                    text = "$page / $pages ▾ · " + tr("共", "Total ") + "${result.getInt("total")} " + tr("册", "items")
                    textSize = 13f
                    setTextColor(ink)
                    typeface = NativeUi.monoTypeface(false)
                    fontFeatureSettings = "tnum"
                    setPadding(NativeUi.dp(activity, 4), NativeUi.dp(activity, 8), NativeUi.dp(activity, 8), NativeUi.dp(activity, 8))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        if (canAct()) openPageJumpDialog(page, pages)
                    }
                }
            pagingBar.addView(pageInfo, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val pagerButtons =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.END
                }
            pagerButtons.addView(
                NativeUi.outlinedActionButton(activity, tr("‹ 上页", "‹ Previous"), ink, panelBg) {
                    if (canAct()) {
                        session.put("page", page - 1)
                        resetScroll()
                        load(persist = !reading)
                    }
                }.apply {
                    isEnabled = page > 1
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = NativeUi.dp(activity, 8)
                },
            )
            pagerButtons.addView(
                NativeUi.outlinedActionButton(activity, tr("下页 ›", "Next ›"), ink, panelBg) {
                    if (canAct()) {
                        session.put("page", page + 1)
                        resetScroll()
                        load(persist = !reading)
                    }
                }.apply {
                    isEnabled = page < pages
                },
            )
            pagingBar.addView(pagerButtons)
            root.addView(pagingBar)
        }
        root.addView(
            NativeUi.colophonTailpiece(
                activity,
                if (reading) "READING LEDGER · ${result.getInt("total")}" else "EX LIBRIS CATALOG · ${result.getInt("total")}",
                panelBg,
            ),
        )
    }

    private fun clearAllFilters() {
        val reset =
            JSONObject(defaults.toString())
                .put("pageSize", session.optInt("pageSize", 12))
                .put("orderedBookIds", JSONArray())
                .put("lastViewedBookId", "")
                .put("returnedFromReader", false)
        if (reading) state.reading = reset else state.library = reset
        keywordInput?.setText(this.session.optString("keyword"))
        state.selected.clear()
        load(persist = true)
    }

    // Row-1 category tabs already highlight and reset visible categories; keep chips only for hidden/orphan filters.
    private fun collectActiveFilterChips(visibleCategoryValues: Set<String> = emptySet()): List<Pair<String, () -> Unit>> {
        val chips = mutableListOf<Pair<String, () -> Unit>>()
        val kw = session.optString("keyword")
        if (kw.isNotBlank()) {
            chips.add((tr("关键词: ", "Query: ") + kw.take(18)) to {
                session.put("keyword", "")
                keywordInput?.setText("")
                filtersChanged()
            })
        }
        val cat = session.optString("categoryFilter")
        if (cat.isNotBlank() && cat !in visibleCategoryValues) {
            val catLabel =
                if (cat == "__unclassified__") {
                    tr("未分类", "Unclassified")
                } else {
                    val catList = current.optJSONObject("facets")?.optJSONArray("categoryFilter")
                    (0 until (catList?.length() ?: 0))
                        .map { catList!!.getJSONObject(it) }
                        .firstOrNull { it.optString("value") == cat }
                        ?.optString("label")
                        ?.takeIf { it.isNotBlank() } ?: cat
                }
            chips.add((tr("类别: ", "Category: ") + catLabel) to {
                session.put("categoryFilter", "")
                filtersChanged()
            })
        }
        for (key in listOf(
            "statusFilter",
            "availabilityFilter",
            "classificationStatusFilter",
            "textbookFilter",
            "ancientTextFilter",
            "formatFilter",
            "languageFilter",
            "audienceFilter",
            "workCountryFilter",
            "workPeriodFilter",
        )) {
            val valStr = session.optString(key)
            if (valStr.isNotBlank()) {
                val title =
                    when (key) {
                        "formatFilter" -> tr("格式", "Format")
                        "languageFilter" -> tr("语言", "Language")
                        "audienceFilter" -> tr("受众", "Audience")
                        "workCountryFilter" -> tr("国家", "Country")
                        "workPeriodFilter" -> tr("时期", "Period")
                        else -> filterTitle(key)
                    }
                chips.add("$title: ${filterSummary(valStr)}" to {
                    session.put(key, "")
                    filtersChanged()
                })
            }
        }
        val tags = session.optJSONArray("tagFilter")
        if (tags != null && tags.length() > 0) {
            chips.add((tr("标签: ", "Tags: ") + tags.length()) to {
                session.put("tagFilter", JSONArray())
                filtersChanged()
            })
        }
        val bl = session.optString("activeBooklistId")
        if (bl.isNotBlank()) {
            val blLabel = activeBooklistName.ifBlank { bl.take(12) }
            chips.add((tr("书单: ", "Booklist: ") + blLabel) to {
                activeBooklistName = ""
                session.put("activeBooklistId", "")
                filtersChanged()
            })
        }
        return chips
    }

    private var activeBooklistName = ""

    private fun openPageJumpDialog(
        currentPage: Int,
        totalPages: Int,
    ) {
        val owner = epoch
        val bg = surfaceBg()
        val form = column()
        val hint =
            text(tr("输入目标页码（1 - $totalPages）：", "Enter page number (1 - $totalPages):")).apply {
                setTextColor(NativeUi.secondary(bg))
            }
        val input =
            EditText(activity).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                setText(currentPage.toString())
                setSelection(text?.length ?: 0)
                setTextColor(ink)
            }
        form.addView(hint)
        form.addView(input)
        val dialog =
            NativeEinkDialog(
                activity,
                tr("跳转到指定页", "Jump to page"),
                form,
                ink,
                bg,
                listOf(
                    AlertDialog.BUTTON_NEGATIVE to tr("取消", "Cancel"),
                    AlertDialog.BUTTON_POSITIVE to tr("跳转", "Go"),
                ),
                onDismissed = repaint,
            )
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                val parsed = input.text?.toString()?.trim()?.toIntOrNull()
                if (parsed != null && owner == epoch && canAct()) {
                    dialog.dismiss()
                    val clamped = parsed.coerceIn(1, totalPages)
                    session.put("page", clamped)
                    resetScroll()
                    load(persist = !reading)
                }
            }
        }
        track(dialog)
    }

    private fun chooseBooklist() {
        if (!canAct()) return
        val owner = epoch
        settled("library.booklists", JSONObject()) { value, error ->
            if (closed || owner != epoch || error != null || value == null) return@settled
            val items = value.optJSONArray("items") ?: JSONArray()
            val namesById = linkedMapOf<String, String>()
            val choices = mutableListOf("" to tr("全部藏书", "All library books"))
            for (i in 0 until items.length()) {
                val obj = items.optJSONObject(i) ?: continue
                val id = obj.optString("id")
                val name = obj.optString("name").ifBlank { id }
                if (id.isNotBlank()) {
                    namesById[id] = name
                    choices.add(id to name)
                }
            }
            choose(tr("按书单筛选", "Filter by booklist"), choices, selectedKey = session.optString("activeBooklistId")) { chosen ->
                activeBooklistName = namesById[chosen] ?: ""
                session.put("activeBooklistId", chosen)
                filtersChanged()
            }
        }
    }

    private fun filterTitle(key: String) =
        when (key) {
            "statusFilter" -> tr("阅读状态", "Reading status")
            "availabilityFilter" -> tr("文件状态", "File availability")
            "classificationStatusFilter" -> tr("分类状态", "Classification status")
            "textbookFilter" -> tr("教材", "Textbook")
            "ancientTextFilter" -> tr("古籍", "Ancient text")
            else -> key
        }

    private fun filterSummary(value: String) =
        when (value) {
            "", "all" -> tr("全部", "All")
            "unmarked" -> tr("未标记", "Unmarked")
            "wanted" -> tr("想读", "Want to read")
            "reading" -> tr("在读", "Reading")
            "paused" -> tr("暂缓", "Paused")
            "finished" -> tr("已读", "Finished")
            "abandoned" -> tr("弃读", "Abandoned")
            "available" -> tr("可用", "Available")
            "unavailable" -> tr("不可用", "Unavailable")
            "missing" -> tr("缺失", "Missing")
            "permission-denied" -> tr("未授权", "Permission denied")
            "complete" -> tr("已分类", "Complete")
            "incomplete" -> tr("待完善", "Incomplete")
            "unclassified" -> tr("未分类", "Unclassified")
            "true" -> tr("是", "Yes")
            "false" -> tr("否", "No")
            "unknown" -> tr("未知", "Unknown")
            else -> value
        }

    private fun advanced(facets: JSONObject) {
        if (!canAct()) return
        val owner = epoch
        val bg = surfaceBg()

        fun ownsDraft() = owner == epoch && canAct()

        fun filterButton(
            value: String,
            action: (Button) -> Unit,
        ): Button {
            lateinit var btn: Button
            btn =
                button(value) { if (ownsDraft()) action(btn) }.apply {
                    gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                    layoutParams =
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = NativeUi.dp(activity, 8)
                        }
                }
            return btn
        }
        val session = JSONObject(this.session.toString()) // Cancel never applies a partially edited filter draft.
        val form = column()
        val options =
            listOf(
                "formatFilter" to tr("格式", "Format"),
                "languageFilter" to tr("语言", "Language"),
                "audienceFilter" to tr("受众", "Audience"),
                "workCountryFilter" to tr("作品国家", "Work country"),
                "workPeriodFilter" to tr("作品时期", "Work period"),
            )
        for ((key, title) in options) {
            form.addView(
                filterButton("$title: ${session.optString(key).ifEmpty { tr("全部", "All") }}") { btn ->
                    val values = facets.getJSONArray(key)
                    val choices =
                        listOf("" to tr("全部", "All")) +
                            (0 until values.length()).map {
                                val v = values.getJSONObject(it)
                                v.getString("value") to "${v.getString("label")} (${v.getInt("count")})"
                            }
                    choose(title, choices, selectedKey = session.optString(key)) { chosenVal ->
                        session.put(key, chosenVal)
                        btn.text = "$title: ${chosenVal.ifEmpty { tr("全部", "All") }}"
                        btn.contentDescription = btn.text
                    }
                },
            )
        }
        for ((key, values) in listOf(
            "statusFilter" to listOf("", "unmarked", "wanted", "reading", "paused", "finished", "abandoned"),
            "availabilityFilter" to listOf("", "available", "unavailable", "missing", "permission-denied"),
            "classificationStatusFilter" to listOf("", "complete", "incomplete", "unclassified"),
            "textbookFilter" to listOf("", "true", "false", "unknown"),
            "ancientTextFilter" to listOf("", "true", "false", "unknown"),
        )) {
            form.addView(
                filterButton("${filterTitle(key)}: ${filterSummary(session.optString(key))}") { btn ->
                    choose(
                        filterTitle(key),
                        values.map { it to filterSummary(it) },
                        selectedKey = session.optString(key),
                    ) { chosenVal ->
                        session.put(key, chosenVal)
                        btn.text = "${filterTitle(key)}: ${filterSummary(chosenVal)}"
                        btn.contentDescription = btn.text
                    }
                },
            )
        }
        val currentTagsCount = session.optJSONArray("tagFilter")?.length() ?: 0
        form.addView(
            filterButton(
                tr("主题 / 特征 / 旧标签筛选", "Topic / feature / legacy tag filter") +
                    if (currentTagsCount > 0) " ($currentTagsCount)" else "",
            ) { btn ->
                val tags = facets.getJSONArray("tagFilter")
                val selected = session.optJSONArray("tagFilter") ?: JSONArray()
                val chosen = (0 until selected.length()).map { selected.getString(it) }.toMutableSet()
                val tagBox = column()
                for (i in 0 until tags.length()) {
                    val tagVal = tags.getJSONObject(i).getString("value")
                    tagBox.addView(
                        CheckBox(activity).apply {
                            text = tagVal
                            textSize = 15f
                            minimumHeight = NativeUi.dp(activity, 48)
                            setTextColor(ink)
                            buttonTintList = android.content.res.ColorStateList.valueOf(ink)
                            isChecked = tagVal in chosen
                            setOnCheckedChangeListener { _, checked ->
                                if (!ownsDraft()) return@setOnCheckedChangeListener
                                if (checked) chosen.add(tagVal) else chosen.remove(tagVal)
                            }
                        },
                    )
                }
                if (tags.length() == 0) {
                    tagBox.addView(text(tr("暂无可用标签。", "No tags available.")))
                }
                val tagModal =
                    NativeEinkDialog(
                        activity,
                        tr("标签", "Tags"),
                        tagBox,
                        ink,
                        bg,
                        listOf(
                            AlertDialog.BUTTON_POSITIVE to tr("采用", "Apply"),
                            AlertDialog.BUTTON_NEGATIVE to tr("取消", "Cancel"),
                        ),
                        onDismissed = repaint,
                    )
                tagModal.setOnShowListener {
                    tagModal.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                        if (!ownsDraft()) return@setOnClickListener
                        session.put("tagFilter", JSONArray(chosen.toList()))
                        btn.text =
                            tr("主题 / 特征 / 旧标签筛选", "Topic / feature / legacy tag filter") +
                            if (chosen.isNotEmpty()) " (${chosen.size})" else ""
                        btn.contentDescription = btn.text
                        tagModal.dismiss()
                    }
                }
                track(tagModal)
            },
        )
        form.addView(
            filterButton(tr("标签条件：", "Tag mode: ") + session.optString("tagMode", "and").uppercase()) { btn ->
                choose(
                    tr("标签条件", "Tag mode"),
                    listOf("and" to "AND", "or" to "OR"),
                    selectedKey = session.optString("tagMode", "and"),
                ) { chosenMode ->
                    session.put("tagMode", chosenMode)
                    btn.text = tr("标签条件：", "Tag mode: ") + chosenMode.uppercase()
                    btn.contentDescription = btn.text
                }
            },
        )
        val filterDialog =
            NativeEinkDialog(
                activity,
                tr("高级筛选", "Advanced filters"),
                form,
                ink,
                bg,
                listOf(
                    AlertDialog.BUTTON_POSITIVE to tr("应用筛选", "Apply filters"),
                    AlertDialog.BUTTON_NEUTRAL to tr("清除筛选", "Clear filters"),
                    AlertDialog.BUTTON_NEGATIVE to tr("取消", "Cancel"),
                ),
                cancelableOutside = false,
                onDismissed = repaint,
            )
        filterDialog.setOnShowListener {
            filterDialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                if (!ownsDraft()) return@setOnClickListener
                if (reading) state.reading = session else state.library = session
                filterDialog.dismiss()
                filtersChanged()
            }
            filterDialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                if (!ownsDraft()) return@setOnClickListener
                val reset =
                    JSONObject(
                        defaults.toString(),
                    ).put(
                        "pageSize",
                        session.optInt("pageSize", 12),
                    ).put("orderedBookIds", JSONArray())
                        .put("lastViewedBookId", "")
                        .put("returnedFromReader", false)
                if (reading) state.reading = reset else state.library = reset
                keywordInput?.setText(this.session.optString("keyword"))
                state.selected.clear()
                filterDialog.dismiss()
                resetScroll()
                load(persist = true)
            }
        }
        track(filterDialog)
    }

    private fun ids(
        token: String,
        limit: Int = Int.MAX_VALUE,
        done: (List<String>?, String?) -> Unit,
    ) {
        val all = mutableListOf<String>()

        fun next() {
            ask("library.selectionPage", JSONObject().put("token", token).put("offset", all.size).put("limit", 500)) { value, error ->
                if (error != null || value == null) {
                    done(null, error ?: "invalid_response")
                    return@ask
                }
                val page = value.getJSONArray("ids")
                for (i in 0 until page.length()) if (all.size < limit) all.add(page.getString(i))
                if (all.size < minOf(value.getInt("total"), limit) && page.length() > 0) next() else done(all, null)
            }
        }
        next()
    }

    private fun itemFingerprint(
        activeMode: String,
        view: JSONObject,
        complete: Boolean,
    ): String {
        val id = view.optString("id")
        val progressNull = if (view.isNull("progress")) 1 else 0
        val tags = view.optJSONArray("tags")?.toString() ?: ""
        return buildString(160) {
            append(activeMode).append('|')
            append(if (state.manage) 1 else 0).append('|')
            append(if (id in state.selected) 1 else 0).append('|')
            append(if (complete) 1 else 0).append('|')
            append(view.optString("title")).append('|')
            append(view.optString("author")).append('|')
            append(view.optString("publisher")).append('|')
            append(view.optString("publicationDate")).append('|')
            append(view.optString("format")).append('|')
            append(view.optString("effectiveReadingStatus")).append('|')
            append(progressNull).append(':').append(view.optDouble("progress", 0.0)).append('|')
            append(view.optLong("pinnedAt", 0L)).append('|')
            append(view.optString("fileAvailability")).append('|')
            append(if (view.optBoolean("supported", true)) 1 else 0).append('|')
            append(view.optDouble("readingSeconds", 0.0)).append('|')
            append(view.optLong("lastReadAt", 0L)).append('|')
            append(if (view.optBoolean("hasCover")) 1 else 0).append('|')
            append(view.optString("coverPath")).append('|')
            append(tags)
        }
    }

    private fun remember(
        id: String,
        next: () -> Unit,
    ) {
        if (navigating || failed || !canLeave()) return
        if (current.optString("selectionToken") == "cold-start") {
            state.returnToId = id
            state.manage = false
            state.selected.clear()
            next()
            return
        }
        val token = epoch
        navigating = true
        val p =
            JSONObject(
                session.toString(),
            ).put("orderedBookIds", JSONArray()).put("lastViewedBookId", id).put("returnedFromReader", true)
        val payload = JSONObject().put("session", p).put("selectionToken", current.getString("selectionToken"))
        ask("library.sessionSave", payload) { _, failure ->
            navigating = false
            if (token != epoch || !canAct()) return@ask
            if (failure != null) {
                showFailure(failure)
            } else if (!keywordSearch.hasPending) {
                state.returnToId = id
                state.manage = false
                state.selected.clear()
                next()
            }
            // New typing is a newer stay/search intent; do not navigate with the old open intent.
            resumeSearchWhenIdle()
        }
    }

    private fun management(
        result: JSONObject,
        items: JSONArray,
    ) {
        selectionStatus.fontFeatureSettings = "tnum"
        selectionStatus.text = tr("已选择", "Selected") + " ${state.selected.size}"
        root.addView(selectionStatus)
        controls(
            root,
            listOf(
                tr("选择本页", "Select page") to
                    {
                        for (i in 0 until items.length()) state.selected.add(items.getJSONObject(i).getString("id"))
                        load()
                    },
                tr("选择全部筛选结果", "Select all matches") to
                    {
                        loading = true
                        ids(result.getString("selectionToken")) { selected, error ->
                            loading = false
                            if (error != null ||
                                selected == null
                            ) {
                                status.text = error
                            } else {
                                state.selected.addAll(selected)
                                load()
                            }
                            resumeSearchWhenIdle()
                        }
                    },
                tr("清空选择", "Clear selection") to {
                    state.selected.clear()
                    load()
                },
            ),
        )
        if (state.outcomeUnknown) return
        controls(
            root,
            listOf(
                tr("阅读状态", "Reading status") to
                    {
                        choose(
                            tr("设置阅读状态", "Set reading status"),
                            listOf("unmarked", "wanted", "reading", "paused", "finished", "abandoned").map {
                                it to filterSummary(it)
                            },
                        ) { mutate("status", it) }
                    },
                tr("置顶", "Pin") to { mutate("pin", "true") },
                tr("取消置顶", "Unpin") to { mutate("pin", "false") },
                tr("添加旧标签", "Add legacy tags") to { tagDialog(false) },
                tr("清除分类", "Clear classification") to { tagDialog(true) },
                tr("移除书目", "Remove books") to { confirmRemove() },
            ),
        )
    }

    private fun confirmRemove() {
        if (state.selected.isEmpty()) return
        val bg = surfaceBg()
        val msg =
            text(
                "${state.selected.size} " +
                    tr(
                        "本/篇及关联笔记将逐书提交移除；保留实际文件与阅读统计，关联监控文件夹的条目不移除。关闭应用不等于撤销，可能部分完成。",
                        "books/papers and notes are removed per book. Actual files/statistics remain; source-linked books are protected. Closing is not rollback; partial completion is possible.",
                    ),
                15f,
            ).apply { setLineSpacing(0f, 1.4f) }
        val modal =
            NativeEinkDialog(
                activity,
                tr("确认移除书目", "Confirm removal"),
                msg,
                ink,
                bg,
                listOf(
                    AlertDialog.BUTTON_POSITIVE to tr("确认移除", "Remove"),
                    AlertDialog.BUTTON_NEGATIVE to tr("取消", "Cancel"),
                ),
                cancelableOutside = false,
                onDismissed = repaint,
            )
        modal.setOnShowListener {
            modal.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                modal.dismiss()
                mutate("remove", "")
            }
        }
        track(modal)
    }

    private fun mutate(
        operation: String,
        value: String,
    ) {
        if (!canAct() || state.selected.isEmpty() || state.outcomeUnknown) return
        val selected = state.selected.toList()
        val stamp = System.currentTimeMillis()
        mutating = true
        batch =
            NativeSelectionBatch(selected, { task -> main.post { task() } }, { id, reply ->
                settled("library.book", JSONObject().put("id", id)) { result, error ->
                    if (error != null ||
                        result == null
                    ) {
                        reply(if (error == "book_not_found") error else "read:${error ?: "invalid_response"}")
                        return@settled
                    }
                    if (closed) {
                        reply("read:host_closed")
                        return@settled
                    }
                    val book = result.getJSONObject("book")
                    val payload = JSONObject().put("id", id).put("before", book)
                    if (operation !=
                        "remove"
                    ) {
                        payload.put(
                            "patch",
                            JSONObject().apply {
                                if (operation ==
                                    "status"
                                ) {
                                    put("readingStatus", value)
                                } else {
                                    put("pinnedAt", if (value == "true") stamp else JSONObject.NULL)
                                }
                            },
                        )
                    }
                    settled(
                        if (operation ==
                            "remove"
                        ) {
                            "library.bookRemove"
                        } else {
                            "library.bookPatch"
                        },
                        payload,
                    ) { saved, failure ->
                        reply(failure ?: if (saved == null) "commit_outcome_unknown" else null)
                    }
                }
            }, { complete, total ->
                status.text = "$complete / $total"
                repaint()
            }, { results, unknown ->
                val succeeded = results.count { it.second == null }
                results.filter { it.second == null }.forEach { state.selected.remove(it.first) }
                state.outcomeUnknown = unknown

                fun finish(orderError: String? = null) {
                    mutating = false
                    if (!closed) {
                        load()
                        val errors = results.filter { it.second != null }.take(5).joinToString { it.first + ":" + it.second }
                        val orderStatus =
                            if (orderError ==
                                null
                            ) {
                                ""
                            } else {
                                tr("\n置顶提交已确认，但排序刷新未完成：", "\nPin commits confirmed; order refresh incomplete: ") + orderError
                            }
                        report(succeeded, results.size, unknown, errors + orderStatus)
                    }
                }
                if (operation == "pin" && succeeded > 0) {
                    state.library.put("orderedBookIds", JSONArray())
                    settled(
                        "library.sessionSave",
                        JSONObject().put("session", JSONObject().put("orderedBookIds", JSONArray())),
                    ) { _, error -> finish(error) }
                } else {
                    finish()
                }
            }).also { it.start() }
    }

    private fun report(
        succeeded: Int,
        total: Int,
        unknown: Boolean,
        errors: String,
    ) {
        val bg = surfaceBg()
        val msg =
            text(
                "$succeeded / $total " + tr("项已确认成功。", "confirmed successful.") +
                    if (unknown) {
                        tr(
                            " 部分结果未知，未自动重放；请核对。",
                            " Some outcomes are unknown; no replay was attempted.",
                        ) + "\n$errors"
                    } else {
                        "\n$errors"
                    },
                15f,
            ).apply {
                fontFeatureSettings = "tnum"
                setLineSpacing(0f, 1.4f)
            }
        track(
            NativeEinkDialog(
                activity,
                tr("批量结果", "Batch result"),
                msg,
                ink,
                bg,
                listOf(AlertDialog.BUTTON_POSITIVE to tr("返回", "Back")),
                onDismissed = repaint,
            ),
        )
    }

    private fun tagDialog(clear: Boolean) {
        if (!canAct() || state.selected.isEmpty()) return
        val bg = surfaceBg()
        val form = column()
        val input =
            EditText(activity).apply {
                inputType = InputType.TYPE_CLASS_TEXT
                hint = tr("逗号或换行分隔", "Comma/newline separated")
                setTextColor(ink)
                setHintTextColor(NativeUi.disabled(bg))
                background = NativeUi.shape(activity, bg)
                minimumHeight = NativeUi.dp(activity, 48)
                setPadding(NativeUi.dp(activity, 10), NativeUi.dp(activity, 8), NativeUi.dp(activity, 10), NativeUi.dp(activity, 8))
            }
        val locked =
            CheckBox(activity).apply {
                text =
                    tr("明确允许清除现有分类、主题、特征及锁定项；保留旧标签。", "Explicitly clear categories/topics/features/locks; retain legacy tags.")
                textSize = 14f
                minimumHeight = NativeUi.dp(activity, 48)
                setTextColor(ink)
                buttonTintList = android.content.res.ColorStateList.valueOf(ink)
            }
        if (clear) form.addView(locked) else form.addView(input)
        val error = text("", 13f)
        form.addView(error)
        val alert =
            NativeEinkDialog(
                activity,
                if (clear) tr("清除分类", "Clear classification") else tr("添加旧标签", "Add legacy tags"),
                form,
                ink,
                bg,
                listOf(
                    AlertDialog.BUTTON_POSITIVE to tr("执行", "Apply"),
                    AlertDialog.BUTTON_NEGATIVE to tr("取消", "Cancel"),
                ),
                cancelableOutside = false,
                onDismissed = repaint,
            )
        alert.setOnShowListener {
            alert.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                if (!canAct()) return@setOnClickListener
                val tags =
                    input.text
                        .toString()
                        .split(Regex("[,，\\n]+"))
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                if ((clear && !locked.isChecked) ||
                    (!clear && tags.isEmpty())
                ) {
                    error.text =
                        if (clear) {
                            tr("请先勾选上方确认框再执行清除。", "Please check the confirmation box above.")
                        } else {
                            tr("请至少输入一个标签。", "Please enter at least one tag.")
                        }
                    return@setOnClickListener
                }
                alert.dismiss()
                tagBatch(clear, tags)
            }
        }
        track(alert)
    }

    private fun tagBatch(
        clear: Boolean,
        tags: List<String>,
    ) {
        if (!canAct() || state.outcomeUnknown) return
        val selected = state.selected.toList()
        mutating = true
        var succeeded = 0
        var position = 0

        fun finish(
            unknown: Boolean,
            error: String,
        ) {
            mutating = false
            state.outcomeUnknown = unknown
            if (!closed) {
                load()
                report(succeeded, selected.size, unknown, error)
            }
        }

        fun chunk() {
            if (position >= selected.size) {
                finish(false, "")
                return
            }
            val ids = selected.drop(position).take(128)
            val idList = JSONArray().apply { ids.forEach { put(it) } }
            ask("library.booksByIds", JSONObject().put("ids", idList)) { resp, error ->
                if (error != null || resp == null) {
                    finish(false, "read:${error ?: "invalid_response"}")
                    return@ask
                }
                val map = resp.optJSONObject("books") ?: JSONObject()
                val payload = JSONArray()
                for (bookId in ids) {
                    val dto = map.optJSONObject(bookId)
                    if (dto == null) {
                        finish(false, "read:book_not_found")
                        return@ask
                    }
                    payload.put(
                        JSONObject().put("id", bookId).put("expectedTags", dto.getJSONArray("tags")).put(
                            "expectedRevision",
                            dto.optJSONObject("classification")?.optInt("revision") ?: 0,
                        ),
                    )
                }
                ask(
                    "action.libraryTagBatch",
                    JSONObject()
                        .put(
                            "operation",
                            if (clear) "clear" else "add",
                        ).put("items", payload)
                        .put("tags", JSONArray(tags))
                        .put("confirmLockedChanges", clear),
                ) { result, failure ->
                    if (failure != null || result == null) {
                        finish(true, failure ?: "commit_outcome_unknown")
                        return@ask
                    }
                    val rows = result.getJSONArray("results")
                    var readFailed = false
                    for (i in 0 until rows.length()) {
                        val row = rows.getJSONObject(i)
                        if (row.optBoolean("ok")) {
                            succeeded++
                            state.selected.remove(row.getString("id"))
                        }
                        if (row.optString("code") == "book_read_failed") {
                            readFailed = true
                        }
                    }
                    if (result.optBoolean("outcomeUnknown") || readFailed) {
                        finish(result.optBoolean("outcomeUnknown"), result.toString().take(800))
                    } else {
                        position += ids.size
                        main.post { chunk() }
                    }
                }
            }
        }
        chunk()
    }

    fun canOperate() = canAct()

    fun canMutate() = canAct() && !state.outcomeUnknown

    fun canLeave() = !mutating && (failed || keywordSearch.canLeave)

    fun isEditing() = mutating || (!failed && !keywordSearch.canLeave) || dialogs.any { it.isShowing }

    fun handleBack(): Boolean {
        if (!canLeave()) return true
        if (dialogs.none { it.isShowing } && state.manage) {
            state.manage = false
            state.selected.clear()
            load()
            return true
        }
        val top =
            dialogs.lastOrNull { it.isShowing } ?: return false
        top.dismiss()
        return true
    }

    fun close() {
        closed = true
        main.removeCallbacks(searchCommit)
        keywordSearch.close()
        if (!mutating) {
            state.manage = false
            state.selected.clear()
        }
        epoch++
        batch?.stopAfterCurrent()
        dialogs.toList().forEach { it.dismiss() }
        dialogs.clear()
    }
}
