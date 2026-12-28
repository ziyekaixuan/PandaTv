package app.panda.tv.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import androidx.leanback.widget.VerticalGridView
import androidx.recyclerview.widget.RecyclerView
import app.panda.tv.data.SearchResults
import app.panda.tv.model.Copy
import app.panda.tv.model.MediaItem
import app.panda.tv.model.MediaType
import app.panda.tv.model.Rules
import app.panda.tv.model.StateAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class SearchResultsScreen(
    ctx: Context,
    nav: Navigator,
    private val query: String,
    saved: Bundle? = null,
) : Screen(ctx, nav) {
    override val showTopBar = false
    override val chromeFocusKey = "search"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val m = Theme.metrics(ctx)
    private val maxColumns = if (Theme.fontScale(ctx) > 1.2f) 2 else 3
    private val featureWidth = dp(248)
    private val posterWidth = dp(64)
    private val posterHeight = dp(96)
    private val root = Theme.headerFirstColumn(ctx)
    override val view: View get() = root
    private val back = Theme.pillButton(ctx, Copy.Search.EDIT, icon = TvIcon.BACK, padH = 13, padV = 7).apply {
        setOnClickListener { nav.back() }
    }
    private val heading = Theme.label(ctx, query, sp = 22f, bold = true)
    private val count = Theme.label(ctx, sp = 14f, color = Theme.PAPER_70)
    private val people = LinearLayout(ctx)
    private val body = FrameLayout(ctx).apply { clipChildren = true }
    private val filters = LinearLayout(ctx).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(m.pageH, 0, m.pageH, 0)
        visibility = View.GONE
    }
    private var result = SearchResults(emptyList())
    private var visibleItems: List<MediaItem> = emptyList()
    private var active = saved?.getString("category") ?: MediaType.fromWire(saved?.getString("type"))?.let(Copy.Nav::of)
    private var position = saved?.getInt("position", 0) ?: 0
    private var rememberSearch = saved == null
    private var searchJob: Job? = null
    private var silentRetryJob: Job? = null
    private var coverJob: Job? = null
    private var feature: View? = null
    private var columns = maxColumns
    private var grid = buildGrid()
    private val selectedFilter: View get() = filters.findViewWithTag<View>(active ?: Copy.Channel.ALL) ?: back

    private fun dp(value: Int) = Theme.dp(ctx, value)

    init {
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Theme.INK_950)
        }
        val titleRow = LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(m.pageH, m.safeV, m.pageH, dp(10))
            addView(back)
            addView(heading, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(dp(18), 0, dp(10), 0) })
            addView(people)
            addView(count)
        }
        header.addView(titleRow)
        header.addView(filters, LayoutParams(LayoutParams.MATCH_PARENT, dp(46)))
        root.addView(header, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        root.addView(body, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        load()
    }

    private fun buildGrid(): VerticalGridView {
        val leading = if (columns < maxColumns) featureWidth + m.gridGapH else 0
        val cardWidth = (m.innerW - leading - m.gridGapH * (columns - 1)) / columns
        return Theme.verticalGrid(ctx, body).apply {
            setHorizontalSpacing(m.gridGapH)
            setVerticalSpacing(dp(11))
            setPadding(m.pageH + leading, dp(8), m.pageH, dp(5))
            Theme.bindGridHeaderNavigation(this, columns) { selectedFilter }
            adapter = ResultAdapter(cardWidth)
        }
    }

    override fun saveRoute() = super.saveRoute().apply {
        putString("page", "searchResults")
        putString("query", query)
        putString("category", active)
        putInt("position", rememberedGridPosition(grid) ?: grid.selectedPosition.takeIf { it >= 0 } ?: position)
    }

    override fun onHidden() {
        silentRetryJob?.cancel()
    }

    override fun onDestroy() = scope.cancel()

    override fun dispatchRemoteKey(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> if (grid.hasFocus() && grid.selectedPosition % columns == 0) {
                return feature?.requestFocus() == true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (feature?.hasFocus() == true && grid.isShown) return grid.requestFocus()
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (feature?.hasFocus() == true) return selectedFilter.requestFocus()
                if (filters.hasFocus()) return back.requestFocus()
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if ((back.hasFocus() || people.hasFocus()) && filters.isShown) return selectedFilter.requestFocus()
                if (filters.hasFocus() || (back.hasFocus() || people.hasFocus()) && result.items.isNotEmpty()) return focusFirstResult()
            }
        }
        return false
    }

    private fun focusFirstResult() = feature?.requestFocus() ?: grid.requestFocus()

    private fun load() {
        if (searchJob?.isActive == true) return
        silentRetryJob?.cancel()
        body.removeAllViews()
        body.addView(Theme.loadingBox(ctx))
        searchJob = scope.launch {
            var previewed = false
            val found = try {
                awaitScreenRequest(scope) {
                    nav.app.douban.searchResults(query, preview = { films ->
                        withContext(Dispatchers.Main.immediate) {
                            applySearchResults(films)
                            previewed = true
                        }
                    }, findCredits = nav.app.playback::findCredits)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (previewed) return@launch
                body.removeAllViews()
                body.addView(Theme.emptyOrErrorBox(ctx, Copy.errorText(error), Copy.Action.RETRY, focusRetry = true) { load() })
                return@launch
            }
            if (!previewed || result != found) applySearchResults(found, preserveFocus = previewed)
            if (found.incomplete) scheduleSilentRetry()
        }
    }

    private fun applySearchResults(found: SearchResults, preserveFocus: Boolean = false) {
        if (preserveFocus && grid.selectedPosition >= 0) position = grid.selectedPosition
        val previous = when {
            !preserveFocus -> null
            feature?.hasFocus() == true -> result.items.firstOrNull { active == null || result.category(it) == active }?.id
            else -> visibleItems.getOrNull(position)?.id
        }
        result = found
        val keyword = found.keyword ?: query
        if (rememberSearch) {
            rememberSearch = false
            nav.saveUser(StateAction.AddSearch(keyword))
        }
        val titleText = if (found.items.singleOrNull()?.title == keyword) Copy.Search.RESULTS else keyword
        heading.text = titleText
        people.removeAllViews()
        for (actor in found.actors) {
            val person = actor.person
            val label = if (found.actors.size == 1 && person.name.equals(titleText, ignoreCase = true)) {
                Copy.Extra.PERSON_WORKS
            } else {
                person.name + " · " + Copy.Extra.PERSON_WORKS
            }
            val button = Theme.pillButton(ctx, label, padH = 10, padV = 6, maxTextWidthDp = 150)
            button.setOnClickListener { nav.openPerson(person.id, person.name) }
            people.addView(button, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(12) })
        }
        buildFilters()
        renderResults(previous)
    }

    private fun scheduleSilentRetry() {
        silentRetryJob?.cancel()
        silentRetryJob = scope.launch {
            delay(1500L)
            val refreshed = try {
                awaitScreenRequest(scope) { nav.app.douban.searchResults(query, findCredits = nav.app.playback::findCredits) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@launch
            }
            if (!refreshed.incomplete || refreshed.items.size > result.items.size || refreshed.actors.size > result.actors.size) {
                applySearchResults(refreshed, preserveFocus = true)
            }
        }
    }

    private fun buildFilters() {
        val categories = result.items.map(result::category).distinct()
        filters.removeAllViews()
        filters.visibility = if (categories.size > 1) View.VISIBLE else View.GONE
        active = active?.takeIf { it in categories && categories.size > 1 }
        if (categories.size < 2) return
        for (category in listOf(null) + categories) {
            val tab = Theme.optionLabel(ctx, sp = 14f).apply {
                setPadding(dp(15), dp(5), dp(15), dp(5))
                text = category ?: Copy.Channel.ALL
                tag = text.toString()
                isSelected = category == active
                setOnClickListener {
                    if (category == active) {
                        focusFirstResult()
                    } else {
                        selectedFilter.isSelected = false
                        active = category
                        isSelected = true
                        position = 0
                        renderResults()
                    }
                }
            }
            filters.addView(tab, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(8)
            })
        }
    }

    private fun renderResults(previousId: String? = null) {
        val items = result.items.filter { active == null || result.category(it) == active }
        count.text = if (items.isEmpty()) "" else "${items.size} 部"
        body.removeAllViews()
        coverJob?.cancel()
        feature = null
        if (items.isEmpty()) {
            visibleItems = emptyList()
            body.addView(Theme.emptyOrErrorBox(ctx, Copy.Search.EMPTY))
            back.requestFocus()
            return
        }
        val solo = items.size == 1
        val featured = solo || items.first().id == result.exactId
        visibleItems = if (featured) items.drop(1) else items
        grid.stopScroll()
        if (featured) {
            feature = featuredTitle(items.first(), solo)
            val width = if (solo) m.innerW else featureWidth
            body.addView(feature, FrameLayout.LayoutParams(width, LayoutParams.MATCH_PARENT).apply {
                setMargins(m.pageH, dp(8), m.pageH, m.safeV)
            })
        }
        val previous = visibleItems.indexOfFirst { it.id == previousId }
        if (!solo) {
            val needed = if (featured) maxColumns - 1 else maxColumns
            if (columns != needed) {
                columns = needed
                grid = buildGrid()
            }
            body.addView(grid, 0, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT).apply {
                bottomMargin = m.safeV - dp(5)
            })
            position = if (previous >= 0) previous else position.coerceIn(visibleItems.indices)
            grid.adapter?.notifyDataSetChanged()
            grid.selectedPosition = position
        }
        root.post {
            if (!root.isShown) return@post
            if (previous >= 0 || visibleItems.any { it.id == pendingFocus }) grid.requestFocus() else focusFirstResult()
            restoreRouteFocus()
        }
    }

    private fun bindResult(card: View, item: MediaItem) {
        card.tag = item.id
        card.setOnClickListener { nav.openDetail(item.id) }
    }

    private fun featuredTitle(item: MediaItem, solo: Boolean): View {
        val poster = FixedSizeImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        val summary = if (solo) Theme.label(ctx, item.synopsis.orEmpty(), sp = 15f, color = Theme.PAPER_70, maxLines = 5) else null
        nav.app.images.load(poster, item.poster ?: item.backdrop, featureWidth, dp(372))
        // Search listings often carry 120px thumbnails. Upgrade only the featured
        // poster, without blocking selection or replacing the thumbnail on failure.
        coverJob = scope.launch {
            val detail = try {
                awaitScreenRequest(scope, timeoutMs = 5000L) { nav.app.douban.subject(item.id) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@launch
            }
            if (summary != null && !detail.synopsis.isNullOrBlank()) summary.text = detail.synopsis
            if (detail.poster != null && detail.poster != item.poster) {
                nav.app.images.load(poster, detail.poster, featureWidth, dp(372)) { success ->
                    if (!success) nav.app.images.load(poster, item.poster ?: item.backdrop, featureWidth, dp(372))
                }
            }
        }
        val frame = FrameLayout(ctx).apply {
            background = Theme.box(Theme.INK_850, radiusDp = 10, ctx = ctx)
            clipToOutline = true
            addView(poster, FrameLayout.LayoutParams(if (solo) featureWidth else LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
        val caption = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            if (solo) {
                setPadding(dp(32), 0, dp(32), 0)
            } else {
                setPadding(dp(16), dp(44), dp(14), dp(17))
                background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(Color.TRANSPARENT, 0xDB0E0D0B.toInt(), 0xFA0E0D0B.toInt()))
            }
            addView(Theme.label(ctx, item.title, sp = if (solo) 25f else 21f, bold = true, maxLines = 2))
            val facts = LinearLayout(ctx).apply {
                addView(Theme.label(ctx, metadata(item), sp = 13f, color = Theme.PAPER_100))
                Rules.scoreText(item)?.let { score ->
                    addView(Theme.label(ctx, "${score}分", sp = 13f, color = Theme.AMBER_400, bold = true),
                        LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(10) })
                }
            }
            addView(facts, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
            if (summary != null) {
                addView(summary, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(20) })
            }
        }
        val align = if (solo) Gravity.CENTER_VERTICAL else Gravity.BOTTOM
        frame.addView(caption, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, align).apply {
            if (solo) leftMargin = featureWidth
        })
        return FrameLayout(ctx).apply {
            bindResult(this, item)
            isFocusable = true
            isFocusableInTouchMode = true
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = Theme.focusBox(ctx, Theme.FILL, Theme.INK_950, normalStroke = 0, radiusDp = 13, focusedStrokeDp = 3)
            addView(frame, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
    }

    private fun metadata(item: MediaItem) = listOfNotNull(item.year?.toString(), result.category(item)).joinToString(" · ")

    private inner class ResultAdapter(private val cardWidth: Int) : RecyclerView.Adapter<ResultAdapter.Holder>() {
        init { setHasStableIds(true) }

        override fun getItemId(position: Int) = visibleItems[position].id.hashCode().toLong()
        override fun getItemCount() = visibleItems.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(LinearLayout(ctx))
        override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(visibleItems[position])
        override fun onViewRecycled(holder: Holder) = nav.app.images.clear(holder.poster)

        inner class Holder(private val card: LinearLayout) : RecyclerView.ViewHolder(card) {
            val poster = FixedSizeImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = Theme.box(Theme.INK_850, radiusDp = 6, ctx = ctx)
                clipToOutline = true
            }
            private val title = Theme.label(ctx, sp = 15.5f, bold = true, maxLines = 2)
            private val metadata = Theme.label(ctx, sp = 12.5f, color = Theme.PAPER_70)
            private val score = Theme.label(ctx, sp = 13f, color = Theme.AMBER_400, bold = true)

            init {
                card.apply {
                    layoutParams = ViewGroup.MarginLayoutParams(cardWidth, dp(121))
                    gravity = Gravity.CENTER_VERTICAL
                    isFocusable = true
                    isFocusableInTouchMode = true
                    background = Theme.focusBox(ctx, Theme.FILL, Theme.INK_850, normalStroke = 0, radiusDp = 11)
                    setPadding(dp(10), 0, dp(14), 0)
                    addView(poster, posterWidth, posterHeight)
                }
                val info = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(title)
                    val facts = LinearLayout(ctx).apply {
                        gravity = Gravity.CENTER_VERTICAL
                        addView(metadata)
                        addView(score, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(10) })
                    }
                    addView(facts, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(9) })
                }
                card.addView(info, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(13) })
                Theme.focusScale(card, 1.018f)
            }

            fun bind(item: MediaItem) {
                bindResult(card, item)
                title.text = item.title
                metadata.text = metadata(item)
                score.text = Rules.scoreText(item)?.let { "${it}分" }.orEmpty()
                nav.app.images.load(poster, item.poster ?: item.backdrop, posterWidth, posterHeight)
            }
        }
    }
}
