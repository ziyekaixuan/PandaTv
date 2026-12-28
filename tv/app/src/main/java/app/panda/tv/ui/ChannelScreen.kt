package app.panda.tv.ui

import android.content.Context
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.recyclerview.widget.RecyclerView
import app.panda.tv.model.ChannelQuery
import app.panda.tv.model.Copy
import app.panda.tv.model.MediaItem
import app.panda.tv.model.MediaType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class ChannelScreen(ctx: Context, nav: Navigator, val type: MediaType, restoredPage: ChannelPageState? = null, saved: android.os.Bundle? = null) : Screen(ctx, nav) {
    override val activeTab: String = type.wire

    private val m = Theme.metrics(ctx)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val root = FrameLayout(ctx)
    private val page = Theme.headerFirstColumn(ctx).apply {
        clipChildren = true
    }
    private val headerWrap = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Theme.INK_950)
        clipChildren = false
        clipToPadding = false
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }
    private val barRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        clipChildren = false
        clipToPadding = false
        setPadding(m.pageH, Theme.dp(ctx, 12), m.pageH, Theme.dp(ctx, 10))
    }
    private val contentBox = FrameLayout(ctx).apply {
        clipChildren = true
        clipToPadding = true
    }
    private val grid = Theme.verticalGrid(ctx, contentBox).apply {
        setHorizontalSpacing(m.gridGapH)
        setVerticalSpacing(m.gridGapV)
        setPadding(m.pageH, Theme.dp(ctx, 12), m.pageH, Theme.dp(ctx, 10))
        Theme.bindGridHeaderNavigation(this, columns = COLUMNS, onReachEnd = ::onGridEnd, onManualScroll = ::onGridScroll) {
            setHeaderVisible(true)
            filterBtn
        }
    }
    private val pageFooter = PosterPageFooter(ctx, grid) { loadMore(retry = true) }

    private fun android.os.Bundle?.savedFilters(key: String): Set<String> = this?.getStringArrayList("${key}s")?.toSet()
        ?: setOfNotNull(this?.getString(key))

    private var query = restoredPage?.query ?: if (saved != null) {
        ChannelQuery(saved.getString("sort") ?: "hot", saved.savedFilters("genre"), saved.savedFilters("region"), saved.savedFilters("year"))
    } else {
        nav.app.channelFilters.load(type)
    }
    private var restorePosition = saved?.getInt("position", -1) ?: -1

    override fun saveRoute() = super.saveRoute().apply {
        putString("sort", query.sort)
        putStringArrayList("genres", ArrayList(query.genres))
        putStringArrayList("regions", ArrayList(query.regions))
        putStringArrayList("years", ArrayList(query.years))
        putInt("position", grid.selectedPosition)
    }
    private val items = ArrayList<MediaItem>()
    private var nextCursor: String? = null
    private var loading = false
    private var initialLoaded = false
    private var destroyed = false
    private var loadJob: Job? = null

    private val sortButtons = LinkedHashMap<String, LinearLayout>()
    private val summaryLabel = Theme.label(ctx, sp = 13f, color = Theme.PAPER_70)
    private lateinit var filterBtn: LinearLayout
    private lateinit var clearBtn: LinearLayout

    private var filterPanel: ChannelFilterPanel? = null
    private val gridAdapter = GridAdapter()

    override val view: View get() = root

    init {
        buildFilterBar()
        grid.adapter = gridAdapter
        contentBox.addView(grid, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        headerWrap.addView(barRow)
        page.addView(headerWrap)
        page.addView(contentBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        page.addView(pageFooter)
        root.addView(page, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        refreshLabels()
        if (restoredPage?.loaded == true) {
            items.addAll(restoredPage.items)
            nextCursor = restoredPage.nextCursor
            initialLoaded = true
            showItems()
            if (items.isNotEmpty()) {
                grid.selectedPosition = restoredPage.selectedPosition.coerceIn(items.indices)
                restoredPage.layoutState?.let { grid.layoutManager?.onRestoreInstanceState(it) }
                restoredPage.focusPosition?.let { rememberGridFocus(grid, it) }
            }
            if (restoredPage.pageFailed) pageFooter.show(Copy.Channel.LOAD_MORE_FAILED, retryable = true)
            restoredPage.controlFocus?.let { key -> controlForKey(key)?.let { rememberControlFocus(it) } }
            android.util.Log.i("PandaTV", "[navigation] restore type=${type.wire} selected=${restoredPage.selectedPosition} focus=${restoredPage.focusPosition} control=${restoredPage.controlFocus}")
        } else reload()
    }

    override fun onShown() {
        if (!initialLoaded || loading || items.isEmpty()) return
        val visible = nav.app.douban.recommendedItems(items)
        if (visible.size == items.size) return
        items.clear()
        items.addAll(visible)
        if (items.isNotEmpty()) gridAdapter.notifyDataSetChanged()
        else if (nextCursor != null) reload()
        else showItems()
    }

    fun savePageState(): ChannelPageState {
        val saved = ChannelPageState(
            query = query,
            items = items.toList(),
            nextCursor = nextCursor,
            loaded = initialLoaded,
            layoutState = grid.layoutManager?.onSaveInstanceState(),
            selectedPosition = grid.selectedPosition,
            focusPosition = rememberedGridPosition(grid),
            controlFocus = rememberedControlKey(),
            pageFailed = pageFooter.failed,
        )
        android.util.Log.i("PandaTV", "[navigation] save type=${type.wire} selected=${saved.selectedPosition} focus=${saved.focusPosition} control=${saved.controlFocus}")
        return saved
    }

    private fun rememberedControlKey(): String? {
        val target = rememberedContentTarget() ?: return null
        sortButtons.entries.firstOrNull { it.value === target }?.let { return "sort:${it.key}" }
        return when (target) {
            filterBtn -> "filter"
            clearBtn -> "clear"
            pageFooter.retry -> "page-retry"
            else -> null
        }
    }

    private fun controlForKey(key: String): View? = if (key.startsWith("sort:")) sortButtons[key.removePrefix("sort:")] else when (key) {
        "filter", "genre", "region", "year" -> filterBtn
        "clear" -> clearBtn
        "page-retry" -> pageFooter.retry
        else -> null
    }

    override fun onBackPressed(): Boolean {
        if (filterPanel?.visibility == View.VISIBLE) {
            closeFilter()
            return true
        }
        return headerWrap.visibility == View.GONE && focusFilter()
    }

    override fun onHidden() {
        if (filterPanel?.visibility == View.VISIBLE) closeFilter(restoreFocus = false)
    }

    override fun onDestroy() {
        destroyed = true
        loadJob?.cancel()
        scope.cancel()
    }

    fun focusFilter(): Boolean {
        grid.stopScroll()
        setHeaderVisible(true)
        return filterBtn.requestFocus()
    }

    private fun onGridScroll() {
        if (destroyed || !grid.isShown || filterPanel?.isShown == true || grid.childCount == 0) return
        restorePosition = -1
        val first = grid.findViewHolderForAdapterPosition(0)?.itemView
        val offset = first?.let { grid.paddingTop - it.top } ?: Int.MAX_VALUE
        if (offset >= Theme.dp(ctx, 32)) setHeaderVisible(false)
        else if (offset <= Theme.dp(ctx, 3)) setHeaderVisible(true)
    }

    private fun setHeaderVisible(visible: Boolean) {
        if (visible == (headerWrap.visibility == View.VISIBLE)) return
        val height = headerWrap.height.toFloat()
        val offset = contentBox.translationY
        headerWrap.visibility = if (visible) View.VISIBLE else View.GONE
        // Remeasure only once per transition. The grid keeps its selected column
        // and scroll offset while the compositor moves the viewport edge.
        contentBox.animate().cancel()
        contentBox.translationY = 0f
        if (height > 0 && page.isShown && TvMotion.enabled(ctx)) {
            // Reverse from the current visual position when a key repeat crosses
            // the threshold again before the previous move has finished.
            contentBox.translationY = offset + if (visible) -height else height
            contentBox.animate().translationY(0f).setDuration(170).setInterpolator(Theme.settle).start()
            if (visible) Theme.reveal(headerWrap, -Theme.dp(ctx, 6))
        }
    }

    private fun openFilter() {
        val panel = filterPanel ?: ChannelFilterPanel(ctx, Copy.Nav.of(type), nav.app.douban.filters(type), ::applyFilters) { closeFilter() }
            .also {
                filterPanel = it
                headerWrap.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        barRow.visibility = View.GONE
        contentBox.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        contentBox.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        panel.open(query)
    }

    private fun closeFilter(restoreFocus: Boolean = true) {
        barRow.visibility = View.VISIBLE
        if (restoreFocus) focusFilter()
        filterPanel?.visibility = View.GONE
        contentBox.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        contentBox.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    }

    private fun buildFilterBar() {
        val upToTopBar = View.OnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                nav.focusTopBar()
                true
            } else false
        }

        barRow.addView(Theme.label(ctx, Copy.Nav.of(type), sp = 25f, color = Theme.PAPER_50, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = Theme.dp(ctx, 16)
            }
        })
        filterBtn = Theme.pillButton(ctx, "筛选", icon = TvIcon.LINE, padH = 14, padV = 7, sp = 13f).apply {
            setOnKeyListener { button, code, event ->
                if (event.action == KeyEvent.ACTION_DOWN && code == KeyEvent.KEYCODE_DPAD_DOWN) {
                    grid.isShown && grid.requestFocus()
                } else upToTopBar.onKey(button, code, event)
            }
            setOnClickListener { openFilter() }
        }
        barRow.addView(filterBtn)
        barRow.addView(summaryLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = Theme.dp(ctx, 14)
            rightMargin = Theme.dp(ctx, 12)
        })
        summaryLabel.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left != oldRight - oldLeft) updateSummary()
        }
        for ((key, label) in listOf("hot" to Copy.Channel.SORT_HOT, "new" to Copy.Channel.SORT_NEW, "score" to Copy.Channel.SORT_SCORE)) {
            val btn = Theme.pillButton(ctx, label, padH = 12, padV = 6, sp = 14f, quiet = true).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = Theme.dp(ctx, 7)
                }
                setOnKeyListener(upToTopBar)
                setOnClickListener {
                    if (query.sort != key) {
                        applyFilters(query.copy(sort = key))
                    }
                }
            }
            sortButtons[key] = btn
            barRow.addView(btn)
        }

        clearBtn = Theme.pillButton(ctx, Copy.Action.CLEAR_FILTERS, padH = 13, padV = 6, sp = 13f).apply {
            setOnKeyListener(upToTopBar)
            setOnClickListener {
                focusFilter()
                applyFilters(ChannelQuery(sort = query.sort))
            }
        }
        barRow.addView(clearBtn)
    }

    private fun applyFilters(next: ChannelQuery) {
        if (next == query) return
        query = next
        nav.app.channelFilters.save(type, next)
        restorePosition = -1
        refreshLabels()
        reload(changingFilters = filterPanel?.isShown == true)
    }

    private fun refreshLabels() {
        for ((key, button) in sortButtons) Theme.setPillSelected(button, query.sort == key)
        Theme.setPillSelected(filterBtn, query.filtered)
        updateSummary()
        clearBtn.visibility = if (query.filtered) View.VISIBLE else View.GONE
    }

    private fun updateSummary() {
        val groups = listOf(query.genres, query.regions, query.years).filter { it.isNotEmpty() }
        summaryLabel.text = channelSummary(groups, summaryLabel.width, summaryLabel.paint::measureText)
        summaryLabel.contentDescription = groups.joinToString("，") { it.joinToString("、") }
    }

    private fun reload(changingFilters: Boolean = false) {
        setHeaderVisible(true)
        loadJob?.cancel()
        initialLoaded = false
        pageFooter.show()
        nextCursor = null
        if (!changingFilters || grid.parent == null) {
            contentBox.removeAllViews()
            contentBox.addView(posterPageLoading(ctx, grid))
        }
        loadPage(initial = true, changingFilters = changingFilters)
    }

    private fun showItems() {
        contentBox.removeAllViews()
        if (items.isEmpty()) {
            contentBox.addView(Theme.emptyOrErrorBox(ctx, Copy.Channel.EMPTY))
        } else {
            gridAdapter.notifyDataSetChanged()
            grid.selectedPosition = 0
            contentBox.addView(grid, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
    }

    private fun onGridEnd(position: Int, isNewPress: Boolean) {
        if (loading) return
        if (nextCursor == null) pageFooter.show(Copy.Channel.END)
        else pageFooter.onGridEnd(position, isNewPress) { loadMore() }
    }

    private fun loadMore(retry: Boolean = false) {
        if (destroyed || !grid.isAttachedToWindow || loading || nextCursor == null || (pageFooter.failed && !retry)) return
        loadPage(initial = false)
    }

    private fun loadPage(initial: Boolean, changingFilters: Boolean = false) {
        loading = true
        loadJob = scope.launch {
            try {
                if (changingFilters) delay(140)
                val data = nav.app.douban
                val mediaType = type
                val requestQuery = query
                val cursor = if (initial) null else nextCursor
                val seen = if (initial) hashSetOf() else items.mapTo(HashSet()) { it.id }
                val (added, next) = awaitScreenRequest(scope, timeoutMs = 30_000L) {
                    var offset = cursor
                    var batch: List<MediaItem>
                    do {
                        val page = data.channel(mediaType, requestQuery, offset)
                        batch = page.items.filter { seen.add(it.id) }
                        offset = page.next?.takeUnless { it == offset }
                    } while (batch.isEmpty() && offset != null)
                    batch to offset
                }
                if (destroyed || requestQuery != query) return@launch
                if (initial) items.clear()
                val startPos = items.size
                items.addAll(added)
                nextCursor = next
                loading = false
                if (initial) {
                    initialLoaded = true
                    showItems()
                } else {
                    pageFooter.show()
                    if (added.isNotEmpty()) gridAdapter.notifyItemRangeInserted(startPos, added.size)
                }
                if (restorePosition >= 0) {
                    if (restorePosition >= items.size && nextCursor != null) loadPage(initial = false)
                    else {
                        if (items.isNotEmpty()) grid.selectedPosition = restorePosition.coerceIn(items.indices)
                        restorePosition = -1
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (t: Throwable) {
                android.util.Log.w("PandaTV", "[channel] initial=$initial count=${items.size}: ${t.message}")
                loading = false
                if (!destroyed) {
                    if (initial) {
                        contentBox.removeAllViews()
                        contentBox.addView(Theme.emptyOrErrorBox(ctx, Copy.errorText(t), Copy.Action.RETRY) { reload() })
                    } else {
                        pageFooter.show(Copy.Channel.LOAD_MORE_FAILED, retryable = true)
                    }
                }
            }
        }
    }

    private inner class GridAdapter : RecyclerView.Adapter<GridAdapter.VH>() {
        init {
            setHasStableIds(true)
        }

        override fun getItemId(position: Int): Long = items[position].id.hashCode().toLong()

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val card = MediaCardView(ctx, wide = false)
            val holder = VH(card)
            // Focus can return to an already selected poster without a selection change.
            val highlight = card.onFocusChangeListener
            card.setOnFocusChangeListener { view, focused ->
                highlight?.onFocusChange(view, focused)
                val position = holder.bindingAdapterPosition
                if (focused && position >= 0 && !grid.isInTouchMode && filterPanel?.isShown != true) {
                    setHeaderVisible(position < COLUMNS)
                }
            }
            return holder
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            // A cached page may resume immediately on Main.immediate. Posting
            // keeps its adapter notification outside RecyclerView's bind/layout.
            if (position >= items.size - 12) grid.post {
                if (holder.bindingAdapterPosition >= items.size - 12 && holder.bindingAdapterPosition >= 0) loadMore()
            }
            val item = items[position]
            holder.card.bind(nav.app, item)
            holder.card.setOnClickListener {
                if (filterPanel?.isShown != true && initialLoaded) nav.openDetail(item.id)
            }
        }

        inner class VH(val card: MediaCardView) : RecyclerView.ViewHolder(card)
    }

    private companion object {
        const val COLUMNS = 6
    }
}
