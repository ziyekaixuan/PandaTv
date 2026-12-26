package app.panda.tv.ui

import android.content.Context
import android.graphics.Color
import android.text.Editable
import android.text.InputFilter
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import app.panda.tv.data.TitleSearchIndex
import app.panda.tv.model.Copy
import app.panda.tv.model.MediaType
import app.panda.tv.model.StateAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class SearchScreen(ctx: Context, nav: Navigator, initialQuery: String = "") : Screen(ctx, nav) {
    override val chromeFocusKey = "search"
    override val showTopBar = false
    private val m = Theme.metrics(ctx)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val root = LinearLayout(ctx).apply {
        setPadding(m.pageH, m.safeV, m.pageH, m.safeV)
        clipChildren = false
        clipToPadding = false
    }
    override val view: View get() = root
    private val input = EditText(ctx).apply {
        id = View.generateViewId()
        tag = "search:input"
        hint = Copy.Extra.SEARCH_INITIALS_PLACEHOLDER
        setHintTextColor(Theme.PAPER_52)
        setTextColor(Theme.PAPER_50)
        setTextSize(TypedValue.COMPLEX_UNIT_PX, Theme.textPx(ctx, 17f))
        isSingleLine = true
        filters = arrayOf(InputFilter.LengthFilter(100))
        Theme.applyTypeface(this)
        showSoftInputOnFocus = false
        imeOptions = EditorInfo.IME_ACTION_SEARCH
        isFocusable = true
        isFocusableInTouchMode = true
        setPadding(dp(42), 0, dp(14), 0)
        background = Theme.focusBox(ctx, Theme.INK_850, Theme.INK_850, Theme.LINE_2, radiusDp = 10)
    }
    private val clearInput = Theme.pillButton(ctx, Copy.Action.CLEAR_INPUT, padH = 10, padV = 6, sp = 13f, quiet = true).apply {
        visibility = View.GONE
        setOnClickListener { clearQuery() }
    }
    private val pad = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private val words = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private val scroll = Theme.focusScrollView(ctx).apply {
        isFocusable = false
        isVerticalScrollBarEnabled = false
        descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        Theme.configureScrollView(ctx, this)
        addView(words, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }
    private var lastKey: View? = null
    private var firstWord: View? = null
    private var focusWordWhenReady = false
    private var hotTerms: List<String> = emptyList()
    private var displayedSearches: List<String>? = null
    private var suggestionJob: Job? = null
    private var destroyed = false
    private val query: String get() = input.text.toString().trim()

    private fun dp(value: Int) = Theme.dp(ctx, value)

    init {
        val editor = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        root.addView(editor, LayoutParams((m.innerW * .39f).toInt(), LayoutParams.MATCH_PARENT))
        root.addView(Theme.hairline(ctx), LayoutParams(1, LayoutParams.MATCH_PARENT).apply {
            setMargins(dp(32), 0, dp(32), 0)
        })
        root.addView(scroll, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        buildEditor(editor)
        buildKeypad()
        if (initialQuery.isBlank()) {
            showDiscovery()
        } else {
            input.setText(initialQuery)
            input.setSelection(input.length())
        }
        scope.launch {
            hotTerms = runCatching { nav.app.douban.hotSearches() }.getOrNull() ?: return@launch
            if (!destroyed && query.isEmpty() && !words.hasFocus()) showDiscovery()
        }
        root.post {
            if (!root.isShown || destroyed) return@post
            focusPad()
            restoreRouteFocus()
        }
    }

    override fun saveRoute() = super.saveRoute().apply { putString("query", query) }

    override fun onShown() {
        if (query.isEmpty()) {
            if (displayedSearches != nav.app.userStore.get().searches) {
                val key = saveFocusKey()
                showDiscovery()
                if (key != null) words.findViewWithTag<View>(key)?.let { rememberControlFocus(it) }
            }
        } else if (suggestionJob == null) {
            suggest(query)
        }
    }

    override fun onHidden() {
        hideIme()
        focusWordWhenReady = false
        if (suggestionJob?.isActive == true) {
            suggestionJob?.cancel()
            suggestionJob = null
        }
    }

    override fun onDestroy() {
        destroyed = true
        scope.cancel()
    }

    override fun onBackPressed(): Boolean {
        if (input.length() == 0) return false
        clearQuery()
        return true
    }

    private fun clearQuery() {
        hideIme()
        focusPad()
        input.text.clear()
    }

    private fun focusPad(): Boolean = (lastKey ?: pad.findViewWithTag<View>("pad:A")).requestFocus()

    private fun focusWords(): Boolean {
        val first = firstWord
        if (first != null) return first.requestFocus()
        focusWordWhenReady = suggestionJob?.isActive == true
        return true
    }

    override fun dispatchRemoteKey(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        focusWordWhenReady = false
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> if (query.isNotEmpty() && words.hasFocus()) return focusPad()
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (clearInput.hasFocus()) return focusWords()
            in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z, in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9,
            KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_DEL -> if (!input.hasFocus()) input.requestFocus()
        }
        return false
    }

    private fun buildEditor(editor: LinearLayout) {
        val header = LinearLayout(ctx).apply { gravity = Gravity.CENTER_VERTICAL }
        val back = Theme.pillButton(ctx, "", icon = TvIcon.BACK, padH = 9, padV = 9).apply {
            contentDescription = Copy.Action.BACK
            setOnClickListener { nav.back() }
        }
        header.addView(back)
        header.addView(Theme.label(ctx, Copy.Search.LABEL, sp = 22f, bold = true), LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = dp(12)
        })
        editor.addView(header, LayoutParams(LayoutParams.MATCH_PARENT, dp(40)))
        val field = FrameLayout(ctx).apply {
            addView(input, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            addView(TvIconView(ctx, TvIcon.SEARCH, Theme.BAMBOO_300), FrameLayout.LayoutParams(dp(19), dp(19), Gravity.CENTER_VERTICAL).apply {
                leftMargin = dp(14)
            })
            addView(clearInput, FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL).apply {
                rightMargin = dp(6)
            })
        }
        editor.addView(field, LayoutParams(LayoutParams.MATCH_PARENT, dp(48)).apply { setMargins(0, dp(15), 0, dp(16)) })
        editor.addView(pad, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        input.setOnClickListener { openSystemKeyboard() }
        input.setOnFocusChangeListener { _, focused -> if (!focused && input.showSoftInputOnFocus) hideIme() }
        input.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEARCH || action == EditorInfo.IME_ACTION_DONE) {
                submit(query)
                true
            } else false
        }
        input.setOnKeyListener { _, code, event ->
            when (code) {
                KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_DPAD_CENTER -> {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                        if (code == KeyEvent.KEYCODE_DPAD_CENTER || query.isEmpty()) openSystemKeyboard()
                        else submit(query)
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> event.action == KeyEvent.ACTION_DOWN && focusPad()
                KeyEvent.KEYCODE_DPAD_RIGHT -> event.action == KeyEvent.ACTION_DOWN &&
                    input.selectionStart == input.length() && clearInput.isShown && clearInput.requestFocus()
                else -> false
            }
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                clearInput.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                input.setPadding(dp(42), 0, dp(if (s.isNullOrEmpty()) 14 else 68), 0)
                suggestionJob?.cancel()
                clearWords()
                if (query.isEmpty()) showDiscovery() else suggest(query)
            }
        })
    }

    private fun hideIme() {
        if (!input.showSoftInputOnFocus) return
        input.showSoftInputOnFocus = false
        val ime = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        ime?.hideSoftInputFromWindow(input.windowToken, 0)
    }

    private fun openSystemKeyboard() {
        input.showSoftInputOnFocus = true
        input.requestFocus()
        input.post {
            if (!input.isShown || !input.hasFocus() || !input.showSoftInputOnFocus) return@post
            val ime = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            if (ime?.showSoftInput(input, 0) != true) {
                nav.toast(Copy.Search.IME_UNAVAILABLE)
                focusPad()
            }
        }
    }

    private fun buildKeypad() {
        val rows = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789".map { it.toString() }.chunked(6) +
            listOf(listOf("空格", "退格", Copy.Search.LABEL))
        for ((rowIndex, keys) in rows.withIndex()) {
            val line = LinearLayout(ctx)
            for ((column, key) in keys.withIndex()) {
                val action = rowIndex == rows.lastIndex
                val search = key == Copy.Search.LABEL
                val cell = Theme.optionLabel(ctx, if (action) 15f else 18f, Theme.FILL).apply {
                    text = key
                    tag = "pad:$key"
                    if (search) {
                        background = Theme.focusBox(ctx, Theme.BAMBOO_SOFT, Theme.BAMBOO_400, normalStroke = 0, focusedStroke = 0)
                        isSelected = true
                    }
                    setOnFocusChangeListener { v, focused -> if (focused) lastKey = v }
                    setOnKeyListener { _, code, event ->
                        if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                        when (code) {
                            KeyEvent.KEYCODE_DPAD_UP -> rowIndex == 0 && input.requestFocus()
                            KeyEvent.KEYCODE_DPAD_RIGHT -> column == keys.lastIndex && focusWords()
                            else -> false
                        }
                    }
                    setOnClickListener {
                        val text = input.text
                        when (key) {
                            "退格" -> if (text.isNotEmpty()) {
                                val length = Character.charCount(Character.codePointBefore(text, text.length))
                                text.delete(text.length - length, text.length)
                            }
                            "空格" -> text.append(' ')
                            Copy.Search.LABEL -> submit(query)
                            else -> text.append(key)
                        }
                        input.setSelection(input.length())
                    }
                }
                line.addView(cell, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply {
                    if (column > 0) leftMargin = dp(7)
                })
            }
            pad.addView(line, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply {
                if (rowIndex > 0) topMargin = dp(7)
            })
        }
    }

    private fun submit(raw: String) {
        val term = TitleSearchIndex.queryText(raw).take(100)
        if (term.isEmpty()) {
            focusPad()
            return
        }
        nav.openSearchResults(term)
    }

    private fun clearWords() {
        words.removeAllViews()
        firstWord = null
        focusWordWhenReady = false
        scroll.scrollTo(0, 0)
    }

    private fun suggest(text: String) {
        displayedSearches = null
        if (words.childCount == 0) {
            words.addView(Theme.sectionHeader(ctx, Copy.Search.SUGGESTIONS, 0, dp(14)))
        }
        if (text.matches(Regex("[a-zA-Z0-9]"))) {
            if (words.childCount == 1) words.addView(Theme.label(ctx, Copy.Search.MORE_INPUT, color = Theme.PAPER_52))
            return
        }
        suggestionJob = scope.launch {
            val data = nav.app.douban
            val keyword = try {
                data.suggestedKeyword(text)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                text
            }
            if (firstWord == null) addSuggestion(keyword)
            if (focusWordWhenReady && root.isShown) focusWords()
            focusWordWhenReady = false
            delay(300L)
            try {
                val matches = awaitScreenRequest(scope, timeoutMs = 5000L) { data.suggest(text) }
                val key = TitleSearchIndex.titleKey(keyword)
                val related = matches.filter {
                    TitleSearchIndex.titleKey(it.title) != key && it.title.length <= 100
                }
                if (related.isEmpty()) return@launch
                nav.app.playback.availableSuggestions(related, onUpdate = { available ->
                    if (destroyed || query != text) return@availableSuggestions
                    for (item in available) {
                        val tag = "word:" + TitleSearchIndex.titleKey(item.title)
                        if (words.findViewWithTag<View>(tag) == null) addSuggestion(item.title)
                    }
                }, hintsFor = data::workHints)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The local keyword remains actionable when the optional catalogue lookup fails.
            }
        }
    }

    private fun addSuggestion(title: String) {
        val icon = TvIconView(ctx, TvIcon.SEARCH, Theme.PAPER_52)
        val label = Theme.label(ctx, title, sp = 17f, bold = firstWord == null)
        val arrow = TvIconView(ctx, TvIcon.CHEVRON_RIGHT, Theme.INK_950).apply { visibility = View.INVISIBLE }
        val row = LinearLayout(ctx).apply {
            tag = "word:" + TitleSearchIndex.titleKey(title)
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isFocusableInTouchMode = true
            setPadding(dp(14), 0, dp(14), 0)
            background = Theme.focusBox(ctx, Color.TRANSPARENT, Theme.PAPER_50, normalStroke = 0, focusedStroke = 0)
            addView(icon, dp(18), dp(18))
            addView(label, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(dp(15), 0, dp(10), 0) })
            addView(arrow, dp(16), dp(16))
            setOnFocusChangeListener { _, focused ->
                label.setTextColor(if (focused) Theme.INK_950 else Theme.PAPER_100)
                icon.setTint(if (focused) Theme.INK_700 else Theme.PAPER_52)
                arrow.visibility = if (focused) View.VISIBLE else View.INVISIBLE
            }
            setOnClickListener { submit(title) }
        }
        if (firstWord == null) firstWord = row
        words.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, dp(55)).apply { bottomMargin = dp(3) })
        restoreRouteFocus()
    }

    private fun showDiscovery() {
        clearWords()
        val recent = nav.app.userStore.get().searches
        displayedSearches = recent
        if (recent.isNotEmpty()) {
            val clear = Theme.pillButton(ctx, Copy.Action.CLEAR, icon = TvIcon.TRASH, padH = 10, padV = 5, sp = 13f, quiet = true).apply {
                setOnClickListener {
                    nav.confirm(Copy.SettingsCopy.CLEAR_SEARCHES_TITLE, Copy.Action.CLEAR, destructive = true) {
                        nav.saveUser(StateAction.ClearSearches) {
                            if (!destroyed && query.isEmpty()) {
                                focusPad()
                                showDiscovery()
                            }
                        }
                    }
                }
            }
            words.addView(Theme.sectionHeader(ctx, Copy.Search.RECENT, 0, dp(10), clear))
            addTerms(recent, ranked = false)
        }
        if (hotTerms.isNotEmpty()) {
            val source = Theme.label(ctx, Copy.Extra.HOT_SEARCH_SOURCE, sp = 12f, color = Theme.PAPER_52)
            words.addView(Theme.sectionHeader(ctx, Copy.Search.HOT, 0, dp(8), source))
            addTerms(hotTerms, ranked = true)
        } else if (recent.isEmpty()) {
            val titles = MediaType.entries.mapNotNull { nav.app.douban.channelPreview(it)?.title }.distinct()
            if (titles.isNotEmpty()) {
                words.addView(Theme.sectionHeader(ctx, "频道精选", 0))
                addTerms(titles, ranked = false)
            }
        }
        restoreRouteFocus()
    }

    private fun addTerms(terms: List<String>, ranked: Boolean) {
        for ((index, pair) in terms.chunked(2).withIndex()) {
            val line = LinearLayout(ctx)
            for ((column, term) in pair.withIndex()) {
                val number = index * 2 + column + 1
                val accent = if (number <= 3) Theme.BAMBOO_300 else Theme.PAPER_52
                val label = Theme.label(ctx, term, sp = 15f)
                val rank = if (ranked) Theme.label(ctx, number.toString(), sp = 14f, color = accent, bold = true) else null
                val button = LinearLayout(ctx).apply {
                    tag = if (ranked) "hot:$term" else "recent:$term"
                    gravity = Gravity.CENTER_VERTICAL
                    isFocusable = true
                    isFocusableInTouchMode = true
                    setPadding(dp(11), 0, dp(11), 0)
                    background = Theme.focusBox(ctx, if (ranked) Color.TRANSPARENT else Theme.FILL,
                        Theme.PAPER_50, normalStroke = 0, focusedStroke = 0, radiusDp = 9)
                    if (rank != null) addView(rank, dp(30), LayoutParams.WRAP_CONTENT)
                    addView(label, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                    setOnFocusChangeListener { _, focused ->
                        label.setTextColor(if (focused) Theme.INK_950 else Theme.PAPER_100)
                        rank?.setTextColor(if (focused) Theme.INK_700 else accent)
                    }
                    setOnClickListener { submit(term) }
                }
                if (firstWord == null) firstWord = button
                line.addView(button, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply {
                    if (column > 0) leftMargin = dp(10)
                })
            }
            if (pair.size == 1) line.addView(View(ctx), LayoutParams(0, 1, 1f))
            words.addView(line, LayoutParams(LayoutParams.MATCH_PARENT, dp(if (ranked) 44 else 39)).apply {
                bottomMargin = dp(if (ranked) 2 else 7)
            })
        }
        if (!ranked) words.addView(View(ctx), 1, dp(16))
    }
}
