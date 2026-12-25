package io.pagewise.reader

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.max

/**
 * Reusable E-Ink-friendly RecyclerView virtualization utilities (D1/D3).
 *
 * Enforces:
 * - Zero item animation (itemAnimator = null) to prevent ghosting/flicker.
 * - No overscroll glow or fading edge.
 * - DiffUtil-backed ListAdapter keyed by stable item id + fingerprint.
 * - True typed ViewHolder recycling (TypedRecyclerAdapter) with zero removeAllViews() on bind.
 * - Viewport-bounded list/grid helpers (createViewportList / createViewportGrid) and
 *   whole-item aligned stepViewportPage() so hardware page keys never slice a card mid-row.
 */
internal data class NativeRecyclerItem(
    val id: String,
    val viewType: Int,
    val fingerprint: String,
    val payload: Any? = null,
)

internal class TypedRecyclerAdapter<T, VH : RecyclerView.ViewHolder>(
    diff: DiffUtil.ItemCallback<T>,
    private val create: (ViewGroup, Int) -> VH,
    private val bind: (VH, T) -> Unit,
    private val viewTypeOf: (T) -> Int = { 0 },
) : ListAdapter<T, VH>(diff) {
    override fun getItemViewType(position: Int): Int = viewTypeOf(getItem(position))

    override fun onCreateViewHolder(
        parent: ViewGroup,
        viewType: Int,
    ): VH = create(parent, viewType)

    override fun onBindViewHolder(
        holder: VH,
        position: Int,
    ) {
        bind(holder, getItem(position))
    }
}

internal class NativeRecyclerAdapter(
    private val createItemView: (parent: ViewGroup, viewType: Int) -> View,
    private val bindItemView: (holder: ViewHolder, item: NativeRecyclerItem) -> Unit,
) : ListAdapter<NativeRecyclerItem, NativeRecyclerAdapter.ViewHolder>(DIFF_CALLBACK) {
    class ViewHolder(val container: FrameLayout) : RecyclerView.ViewHolder(container) {
        var contentView: View? = null
    }

    init {
        setHasStableIds(false)
    }

    override fun getItemViewType(position: Int): Int = getItem(position).viewType

    override fun onCreateViewHolder(
        parent: ViewGroup,
        viewType: Int,
    ): ViewHolder {
        val container =
            FrameLayout(parent.context).apply {
                layoutParams =
                    RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
            }
        val child = createItemView(container, viewType)
        container.addView(
            child,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        return ViewHolder(container).apply { contentView = child }
    }

    override fun onBindViewHolder(
        holder: ViewHolder,
        position: Int,
    ) {
        bindItemView(holder, getItem(position))
    }

    companion object {
        val DIFF_CALLBACK =
            object : DiffUtil.ItemCallback<NativeRecyclerItem>() {
                override fun areItemsTheSame(
                    oldItem: NativeRecyclerItem,
                    newItem: NativeRecyclerItem,
                ): Boolean = oldItem.viewType == newItem.viewType && oldItem.id == newItem.id

                override fun areContentsTheSame(
                    oldItem: NativeRecyclerItem,
                    newItem: NativeRecyclerItem,
                ): Boolean = oldItem.fingerprint == newItem.fingerprint
            }
    }
}

internal object NativeRecyclerList {
    private fun configureEink(
        recycler: RecyclerView,
        viewportBounded: Boolean = false,
    ): RecyclerView =
        recycler.apply {
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalFadingEdgeEnabled = false
            isHorizontalFadingEdgeEnabled = false
            isNestedScrollingEnabled = viewportBounded
            setItemViewCacheSize(8)
            layoutParams =
                if (viewportBounded) {
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        0,
                        1f,
                    )
                } else {
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                }
        }

    fun createList(
        context: Context,
        adapter: RecyclerView.Adapter<*>,
    ): RecyclerView =
        configureEink(
            RecyclerView(context).apply {
                layoutManager = LinearLayoutManager(context, RecyclerView.VERTICAL, false)
                this.adapter = adapter
            },
            viewportBounded = false,
        )

    fun createGrid(
        context: Context,
        spanCount: Int,
        adapter: RecyclerView.Adapter<*>,
    ): RecyclerView =
        configureEink(
            RecyclerView(context).apply {
                layoutManager = GridLayoutManager(context, max(1, spanCount))
                this.adapter = adapter
            },
            viewportBounded = false,
        )

    fun createViewportList(
        context: Context,
        adapter: RecyclerView.Adapter<*>,
    ): RecyclerView =
        configureEink(
            RecyclerView(context).apply {
                layoutManager = LinearLayoutManager(context, RecyclerView.VERTICAL, false)
                this.adapter = adapter
            },
            viewportBounded = true,
        )

    fun createViewportGrid(
        context: Context,
        spanCount: Int,
        adapter: RecyclerView.Adapter<*>,
    ): RecyclerView =
        configureEink(
            RecyclerView(context).apply {
                layoutManager = GridLayoutManager(context, max(1, spanCount))
                this.adapter = adapter
            },
            viewportBounded = true,
        )

    fun applyLayoutMode(
        recycler: RecyclerView,
        spanCount: Int,
    ) {
        val safeSpan = max(1, spanCount)
        val current = recycler.layoutManager
        if (safeSpan <= 1) {
            if (current !is LinearLayoutManager || current is GridLayoutManager) {
                recycler.layoutManager = LinearLayoutManager(recycler.context, RecyclerView.VERTICAL, false)
            }
        } else {
            if (current is GridLayoutManager) {
                if (current.spanCount != safeSpan) current.spanCount = safeSpan
            } else {
                recycler.layoutManager = GridLayoutManager(recycler.context, safeSpan)
            }
        }
    }

    /**
     * Whole-item aligned discrete paging: snaps cleanly to the next/previous full row so
     * hardware page keys never slice a book card mid-row on E-Ink displays.
     */
    fun stepViewportPage(
        recycler: RecyclerView,
        direction: Int,
    ): Boolean {
        if (direction == 0 || recycler.height <= 0) return false
        val lm = recycler.layoutManager as? LinearLayoutManager ?: return stepPage(recycler, direction)
        val itemCount = recycler.adapter?.itemCount ?: 0
        if (itemCount <= 0) return false
        if (direction > 0) {
            if (!recycler.canScrollVertically(1)) return false
            val lastComplete = lm.findLastCompletelyVisibleItemPosition()
            val firstVis = lm.findFirstVisibleItemPosition()
            val target =
                when {
                    lastComplete in 0 until (itemCount - 1) -> lastComplete + 1
                    firstVis in 0 until (itemCount - 1) -> firstVis + 1
                    else -> return false
                }
            lm.scrollToPositionWithOffset(target, 0)
            return true
        } else {
            if (!recycler.canScrollVertically(-1)) return false
            val firstComplete = lm.findFirstCompletelyVisibleItemPosition()
            val firstVis = lm.findFirstVisibleItemPosition()
            val span = if (lm is GridLayoutManager) max(1, lm.spanCount) else 1
            val visibleSpanCount =
                if (firstComplete >= 0 && lm.findLastCompletelyVisibleItemPosition() >= firstComplete) {
                    max(span, lm.findLastCompletelyVisibleItemPosition() - firstComplete + 1)
                } else {
                    span
                }
            val target = (max(0, if (firstComplete >= 0) firstComplete else firstVis) - visibleSpanCount).coerceAtLeast(0)
            val aligned = (target / span) * span
            lm.scrollToPositionWithOffset(aligned, 0)
            return true
        }
    }

    fun stepPage(
        recycler: RecyclerView,
        direction: Int,
    ): Boolean {
        if (direction == 0 || recycler.height <= 0) return false
        val overlap = NativeUi.dp(recycler.context, 48)
        val delta = max(overlap, recycler.height - overlap) * if (direction > 0) 1 else -1
        if (!recycler.canScrollVertically(if (direction > 0) 1 else -1)) return false
        recycler.scrollBy(0, delta)
        return true
    }
}
