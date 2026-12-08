package com.vscodroid.keyboard

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.edit
import com.vscodroid.R
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persists and edits user preferences for [ExtraKeyRow]:
 * - compact row height (dp)
 * - key min width (dp) so tablets fit many keys per row
 * - custom list/order/visibility of keys and shortcuts
 * - quick toggle for activity Fullscreen mode
 */
object ExtraKeyCustomizer {
    const val SETTINGS_KEY_VALUE = "__VSCODROID_EXTRA_KEY_SETTINGS__"

    private const val PREFS_NAME = "extra_key_row_prefs"
    private const val KEY_ROW_HEIGHT_DP = "row_height_dp"
    private const val KEY_MIN_WIDTH_DP = "key_min_width_dp"
    private const val KEY_CUSTOM_KEYS = "custom_keys_json"

    data class CustomKeyEntry(
        val label: String,
        val value: String,
        val isToggle: Boolean = false,
        val isTrackpad: Boolean = false,
        val ctrl: Boolean = false,
        val alt: Boolean = false,
        val shift: Boolean = false,
        val enabled: Boolean = true,
        val isBuiltIn: Boolean = true,
    )

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun isTablet(context: Context): Boolean =
        context.resources.configuration.smallestScreenWidthDp >= 600

    fun getRowHeightDp(context: Context): Int {
        val defaultHeight = if (isTablet(context)) 38 else 46
        return prefs(context).getInt(KEY_ROW_HEIGHT_DP, defaultHeight).coerceIn(30, 64)
    }

    fun setRowHeightDp(context: Context, dp: Int) {
        prefs(context).edit { putInt(KEY_ROW_HEIGHT_DP, dp.coerceIn(30, 64)) }
    }

    fun getKeyMinWidthDp(context: Context): Int {
        val defaultWidth = if (isTablet(context)) 40 else 46
        return prefs(context).getInt(KEY_MIN_WIDTH_DP, defaultWidth).coerceIn(32, 64)
    }

    fun setKeyMinWidthDp(context: Context, dp: Int) {
        prefs(context).edit { putInt(KEY_MIN_WIDTH_DP, dp.coerceIn(32, 64)) }
    }

    fun defaultEntries(): List<CustomKeyEntry> {
        val list = mutableListOf<CustomKeyEntry>()
        for (page in KeyPages.defaults) {
            for (item in page.items) {
                when (item) {
                    is KeyItem.GesturePad -> list.add(
                        CustomKeyEntry(
                            label = "◀▲▼▶",
                            value = "__TRACKPAD__",
                            isTrackpad = true,
                            enabled = true,
                            isBuiltIn = true,
                        )
                    )
                    is KeyItem.Button -> list.add(
                        CustomKeyEntry(
                            label = item.label,
                            value = item.value,
                            isToggle = item.isToggle,
                            ctrl = item.fixedModifiers?.ctrl == true,
                            alt = item.fixedModifiers?.alt == true,
                            shift = item.fixedModifiers?.shift == true,
                            enabled = true,
                            isBuiltIn = true,
                        )
                    )
                }
            }
        }
        return list
    }

    fun loadEntries(context: Context): MutableList<CustomKeyEntry> {
        val raw = prefs(context).getString(KEY_CUSTOM_KEYS, null) ?: return defaultEntries().toMutableList()
        return try {
            val arr = JSONArray(raw)
            val result = mutableListOf<CustomKeyEntry>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                result.add(
                    CustomKeyEntry(
                        label = obj.optString("label", ""),
                        value = obj.optString("value", ""),
                        isToggle = obj.optBoolean("isToggle", false),
                        isTrackpad = obj.optBoolean("isTrackpad", false),
                        ctrl = obj.optBoolean("ctrl", false),
                        alt = obj.optBoolean("alt", false),
                        shift = obj.optBoolean("shift", false),
                        enabled = obj.optBoolean("enabled", true),
                        isBuiltIn = obj.optBoolean("isBuiltIn", false),
                    )
                )
            }
            if (result.isEmpty()) defaultEntries().toMutableList() else result
        } catch (_: Exception) {
            defaultEntries().toMutableList()
        }
    }

    fun saveEntries(context: Context, entries: List<CustomKeyEntry>) {
        val arr = JSONArray()
        for (e in entries) {
            arr.put(
                JSONObject().apply {
                    put("label", e.label)
                    put("value", e.value)
                    put("isToggle", e.isToggle)
                    put("isTrackpad", e.isTrackpad)
                    put("ctrl", e.ctrl)
                    put("alt", e.alt)
                    put("shift", e.shift)
                    put("enabled", e.enabled)
                    put("isBuiltIn", e.isBuiltIn)
                }
            )
        }
        prefs(context).edit { putString(KEY_CUSTOM_KEYS, arr.toString()) }
    }

    fun reset(context: Context) {
        prefs(context).edit { clear() }
    }

    /**
     * Packs enabled keys into pages sized for the current window width [windowWidthDp]
     * and configured [getKeyMinWidthDp]. Always includes a compact settings gear button.
     */
    fun buildPages(context: Context, windowWidthDp: Int): List<KeyPage> {
        val widthDp = if (windowWidthDp <= 0) 360 else windowWidthDp
        val minWidthDp = getKeyMinWidthDp(context)
        val maxTenths = ((widthDp * 10) / minWidthDp).coerceAtLeast(KEY_WEIGHT_TENTHS)

        // Lookup built-in alternates & descriptions by (label, value)
        val builtInMap = HashMap<Pair<String, String>, KeyItem.Button>()
        for (page in KeyPages.defaults) {
            for (item in page.items) {
                if (item is KeyItem.Button) {
                    builtInMap[item.label to item.value] = item
                }
            }
        }

        val entries = loadEntries(context).filter { it.enabled }
        val items = mutableListOf<KeyItem>()
        for (e in entries) {
            if (e.isTrackpad) {
                items.add(KeyItem.GesturePad)
            } else {
                val builtIn = builtInMap[e.label to e.value]
                val fixed = if (e.ctrl || e.alt || e.shift) {
                    KeyModifiers(ctrl = e.ctrl, alt = e.alt, shift = e.shift)
                } else {
                    builtIn?.fixedModifiers
                }
                items.add(
                    KeyItem.Button(
                        label = e.label,
                        value = e.value,
                        contentDescriptionRes = builtIn?.contentDescriptionRes ?: R.string.key_desc_tab,
                        isToggle = e.isToggle,
                        alternates = builtIn?.alternates ?: emptyList(),
                        fixedModifiers = fixed,
                        customDescription = if (builtIn == null) e.label else null,
                    )
                )
            }
        }

        val settingsButton = KeyItem.Button(
            label = "⚙",
            value = SETTINGS_KEY_VALUE,
            contentDescriptionRes = R.string.key_desc_quick_commands,
            customDescription = "Customize Extra Key Row",
        )

        if (items.isEmpty()) {
            return listOf(KeyPage(listOf(settingsButton)))
        }

        val packed = mutableListOf<MutableList<KeyItem>>()
        var current = mutableListOf<KeyItem>()
        var tenths = 0
        for (item in items) {
            val share = when (item) {
                is KeyItem.Button -> KEY_WEIGHT_TENTHS
                is KeyItem.GesturePad -> PAD_WEIGHT_TENTHS
            }
            // Reserve space on the first page for the settings gear button
            val limit = if (packed.isEmpty()) (maxTenths - KEY_WEIGHT_TENTHS).coerceAtLeast(KEY_WEIGHT_TENTHS) else maxTenths
            if (current.isNotEmpty() && tenths + share > limit) {
                packed.add(current)
                current = mutableListOf()
                tenths = 0
            }
            current.add(item)
            tenths += share
        }
        if (current.isNotEmpty()) packed.add(current)
        packed.first().add(settingsButton)
        return packed.map { KeyPage(it) }
    }

    fun showDialog(
        activity: Activity,
        isFullScreen: Boolean,
        onToggleFullScreen: (Boolean) -> Unit,
        onChanged: () -> Unit,
    ) {
        val dp = { v: Int -> (v * activity.resources.displayMetrics.density + 0.5f).toInt() }
        val entries = loadEntries(activity)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(8))
        }

        // Fullscreen toggle
        val fullScreenBox = CheckBox(activity).apply {
            text = "Fullscreen (скрыть статус-бар и нав-бар)"
            isChecked = isFullScreen
            setOnCheckedChangeListener { _, checked -> onToggleFullScreen(checked) }
        }
        root.addView(fullScreenBox)

        // Height selector
        val heightLabel = TextView(activity).apply {
            text = "Высота панели (dp):"
            setPadding(0, dp(10), 0, dp(4))
            setTypeface(null, Typeface.BOLD)
        }
        root.addView(heightLabel)

        val heightRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val heightOptions = listOf(32, 38, 44, 52)
        val heightButtons = mutableListOf<Button>()
        fun refreshHeightButtons() {
            val cur = getRowHeightDp(activity)
            heightOptions.forEachIndexed { idx, h ->
                heightButtons[idx].alpha = if (h == cur) 1.0f else 0.45f
            }
        }
        for (h in heightOptions) {
            val b = Button(activity).apply {
                text = "${h}dp"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(6), dp(4), dp(6), dp(4))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    setRowHeightDp(activity, h)
                    refreshHeightButtons()
                    onChanged()
                }
            }
            heightButtons.add(b)
            heightRow.addView(b)
        }
        refreshHeightButtons()
        root.addView(heightRow)

        // Key width selector
        val widthLabel = TextView(activity).apply {
            text = "Размер кнопок (кол-во в ряду):"
            setPadding(0, dp(8), 0, dp(4))
            setTypeface(null, Typeface.BOLD)
        }
        root.addView(widthLabel)

        val widthRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val widthOptions = listOf("Компакт (36dp)" to 36, "Средние (42dp)" to 42, "Крупные (50dp)" to 50)
        val widthButtons = mutableListOf<Button>()
        fun refreshWidthButtons() {
            val cur = getKeyMinWidthDp(activity)
            widthOptions.forEachIndexed { idx, (_, w) ->
                widthButtons[idx].alpha = if (w == cur) 1.0f else 0.45f
            }
        }
        for ((title, w) in widthOptions) {
            val b = Button(activity).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(dp(4), dp(4), dp(4), dp(4))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    setKeyMinWidthDp(activity, w)
                    refreshWidthButtons()
                    onChanged()
                }
            }
            widthButtons.add(b)
            widthRow.addView(b)
        }
        refreshWidthButtons()
        root.addView(widthRow)

        // Keys list header
        val keysHeader = TextView(activity).apply {
            text = "Кнопки на панели (вкл/выкл и порядок):"
            setPadding(0, dp(10), 0, dp(4))
            setTypeface(null, Typeface.BOLD)
        }
        root.addView(keysHeader)

        val listContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(260))
            addView(listContainer)
        }
        root.addView(scroll)

        fun rebuildList() {
            listContainer.removeAllViews()
            entries.forEachIndexed { index, entry ->
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(2), 0, dp(2))
                }
                val cb = CheckBox(activity).apply {
                    val mod = buildString {
                        if (entry.ctrl) append("Ctrl+")
                        if (entry.alt) append("Alt+")
                        if (entry.shift) append("Shift+")
                    }
                    text = if (entry.isTrackpad) "Трекпад (стрелки)" else "${entry.label}  [$mod${entry.value}]"
                    isChecked = entry.enabled
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    setOnCheckedChangeListener { _, checked ->
                        entries[index] = entries[index].copy(enabled = checked)
                        saveEntries(activity, entries)
                        onChanged()
                    }
                }
                val upBtn = Button(activity).apply {
                    text = "▲"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    minWidth = 0
                    minimumWidth = 0
                    setPadding(dp(8), dp(2), dp(8), dp(2))
                    isEnabled = index > 0
                    setOnClickListener {
                        if (index > 0) {
                            val tmp = entries[index - 1]
                            entries[index - 1] = entries[index]
                            entries[index] = tmp
                            saveEntries(activity, entries)
                            rebuildList()
                            onChanged()
                        }
                    }
                }
                val downBtn = Button(activity).apply {
                    text = "▼"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    minWidth = 0
                    minimumWidth = 0
                    setPadding(dp(8), dp(2), dp(8), dp(2))
                    isEnabled = index < entries.lastIndex
                    setOnClickListener {
                        if (index < entries.lastIndex) {
                            val tmp = entries[index + 1]
                            entries[index + 1] = entries[index]
                            entries[index] = tmp
                            saveEntries(activity, entries)
                            rebuildList()
                            onChanged()
                        }
                    }
                }
                row.addView(cb)
                row.addView(upBtn)
                row.addView(downBtn)
                if (!entry.isBuiltIn) {
                    val delBtn = Button(activity).apply {
                        text = "✕"
                        setTextColor(Color.parseColor("#FF6B6B"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        minWidth = 0
                        minimumWidth = 0
                        setPadding(dp(8), dp(2), dp(8), dp(2))
                        setOnClickListener {
                            entries.removeAt(index)
                            saveEntries(activity, entries)
                            rebuildList()
                            onChanged()
                        }
                    }
                    row.addView(delBtn)
                }
                listContainer.addView(row)
            }
        }
        rebuildList()

        AlertDialog.Builder(activity)
            .setTitle("Настройки экрана и панели клавиш")
            .setView(root)
            .setPositiveButton("Готово", null)
            .setNeutralButton("+ Добавить кнопку") { _, _ ->
                showAddKeyDialog(activity) { newEntry ->
                    entries.add(0, newEntry)
                    saveEntries(activity, entries)
                    onChanged()
                    showDialog(activity, fullScreenBox.isChecked, onToggleFullScreen, onChanged)
                }
            }
            .setNegativeButton("Сбросить") { _, _ ->
                reset(activity)
                onChanged()
            }
            .show()
    }

    private fun showAddKeyDialog(activity: Activity, onAdd: (CustomKeyEntry) -> Unit) {
        val dp = { v: Int -> (v * activity.resources.displayMetrics.density + 0.5f).toInt() }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(4))
        }
        val labelInput = EditText(activity).apply { hint = "Подпись на кнопке (напр. ^Z или =>)" }
        val valueInput = EditText(activity).apply { hint = "Клавиша/символ (напр. z, F5, =>, Escape)" }
        val ctrlCb = CheckBox(activity).apply { text = "Ctrl" }
        val altCb = CheckBox(activity).apply { text = "Alt" }
        val shiftCb = CheckBox(activity).apply { text = "Shift" }
        val modRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(ctrlCb)
            addView(altCb)
            addView(shiftCb)
        }
        box.addView(labelInput)
        box.addView(valueInput)
        box.addView(modRow)

        AlertDialog.Builder(activity)
            .setTitle("Добавить кнопку")
            .setView(box)
            .setPositiveButton("Добавить") { _, _ ->
                val label = labelInput.text.toString().trim()
                val value = valueInput.text.toString().trim().ifEmpty { label }
                if (label.isNotEmpty() && value.isNotEmpty()) {
                    onAdd(
                        CustomKeyEntry(
                            label = label,
                            value = value,
                            ctrl = ctrlCb.isChecked,
                            alt = altCb.isChecked,
                            shift = shiftCb.isChecked,
                            enabled = true,
                            isBuiltIn = false,
                        )
                    )
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }
}
