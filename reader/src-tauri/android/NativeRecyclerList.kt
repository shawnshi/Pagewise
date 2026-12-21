package io.pagewise.reader

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.max

/**
 * Reusable E-Ink-friendly RecyclerView virtualization utilities (D3).
 *
 * Enforces:
 * - Zero item animation (itemAnimator = null) to prevent ghosting/flicker.
 * - No overscroll glow or fading edge.
 * - DiffUtil-backed ListAdapter keyed by stable item id + fingerprint.
 * - When embedded inside a parent ScrollView with WRAP_CONTENT +
 *   isNestedScrollingEnabled = false, items are laid out eagerly without
 *   viewport recycling (preserving in-place DiffUtil updates); call stepPage()
 *   only when the RecyclerView owns a bounded scrollable viewport.
 */
internal data class NativeRecyclerItem(
    val id: String,
    val viewType: Int,
    val fingerprint: String,
    val payload: Any? = null,
)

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
        private val DIFF_CALLBACK =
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
    private fun configureEink(recycler: RecyclerView): RecyclerView =
        recycler.apply {
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalFadingEdgeEnabled = false
            isHorizontalFadingEdgeEnabled = false
            isNestedScrollingEnabled = false
            layoutParams =
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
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
