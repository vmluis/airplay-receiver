package com.airplay.tv.app.settings

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.airplay.tv.app.R
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Building blocks for the Android TV settings UI. Every control is a plain `android.view`
 * widget (no Compose): rounded panels, large typography and a very visible D-pad focus
 * state (cyan border + brighter background + slight scale/elevation).
 *
 * The helper also owns the modal dialogs (choice / slider / text input) so they keep the
 * same visual language and are fully operable with the remote: D-pad up/down moves, OK
 * selects, BACK closes.
 */
class SettingsUi(private val activity: Activity) {

    private val inflater: LayoutInflater = LayoutInflater.from(activity)

    /** First focusable control built for the current section (focus target when entering). */
    var firstFocusable: View? = null
        private set

    fun beginSection() {
        firstFocusable = null
    }

    // ------------------------------------------------------------------------ utilities

    fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), activity.resources.displayMetrics).toInt()

    fun dp(value: Float): Int = dp(value.roundToInt())

    private fun color(resource: Int): Int = activity.getColor(resource)

    fun toast(message: String) {
        runCatching { Toast.makeText(activity, message, Toast.LENGTH_SHORT).show() }
    }

    private fun registerFirstFocus(view: View) {
        if (firstFocusable == null) firstFocusable = view
    }

    // ---------------------------------------------------------------------- scaffolding

    /** Adds the heading of a section (big title + one line description). */
    fun sectionHeader(root: LinearLayout, title: String, subtitle: String) {
        val header = TextView(activity, null, 0, R.style.Settings_SectionTitle)
        header.text = title
        root.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val description = TextView(activity, null, 0, R.style.Settings_SectionSubtitle)
        description.text = subtitle
        description.setLineSpacing(dp(2).toFloat(), 1f)
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(3)
        lp.bottomMargin = dp(14)
        root.addView(description, lp)
    }

    /** Adds a rounded card and returns the vertical container where rows are appended. */
    fun card(root: LinearLayout, title: String? = null): LinearLayout {
        val card = LinearLayout(activity)
        card.orientation = LinearLayout.VERTICAL
        card.setBackgroundResource(R.drawable.bg_card)
        card.clipChildren = false
        card.clipToPadding = false
        card.setPadding(dp(6), if (title != null) dp(4) else dp(6), dp(6), dp(6))
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.bottomMargin = dp(14)
        root.addView(card, lp)

        if (title != null) {
            val header = TextView(activity, null, 0, R.style.Settings_CardTitle)
            header.text = title
            header.letterSpacing = 0.12f
            val headerLp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            headerLp.setMargins(dp(10), dp(8), dp(10), dp(2))
            card.addView(header, headerLp)
        }
        return card
    }

    fun divider(card: LinearLayout) {
        val line = View(activity)
        line.setBackgroundResource(R.drawable.divider)
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
        lp.setMargins(dp(12), dp(2), dp(12), dp(2))
        card.addView(line, lp)
    }

    fun note(root: LinearLayout, text: String) {
        val note = TextView(activity)
        note.text = text
        note.setTextColor(color(R.color.settings_text_dim))
        note.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        note.setLineSpacing(dp(2).toFloat(), 1f)
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.bottomMargin = dp(10)
        root.addView(note, lp)
    }

    // ---------------------------------------------------------------------------- rows

    /** Row with title/summary, a right aligned current value and a chevron. Selectable. */
    inner class ChoiceRow internal constructor(
        val row: View,
        private val titleView: TextView,
        private val summaryView: TextView,
        private val valueView: TextView,
    ) {
        fun setValue(value: String) {
            valueView.text = value
            valueView.visibility = if (value.isEmpty()) View.GONE else View.VISIBLE
        }

        fun setSummary(summary: String) {
            summaryView.text = summary
            summaryView.visibility = if (summary.isEmpty()) View.GONE else View.VISIBLE
        }

        fun setTitle(title: String) {
            titleView.text = title
        }

        fun setOnClick(action: () -> Unit) {
            row.setOnClickListener { action() }
        }
    }

    fun choiceRow(
        card: LinearLayout,
        title: String,
        summary: String = "",
        value: String = "",
        showChevron: Boolean = true,
        onClick: () -> Unit,
    ): ChoiceRow {
        val row = inflater.inflate(R.layout.row_settings_choice, card, false)
        row.id = View.generateViewId()
        val titleView = row.findViewById<TextView>(R.id.row_title)
        val summaryView = row.findViewById<TextView>(R.id.row_summary)
        val valueView = row.findViewById<TextView>(R.id.row_value)
        val chevronView = row.findViewById<TextView>(R.id.row_chevron)

        titleView.text = title
        summaryView.text = summary
        summaryView.visibility = if (summary.isEmpty()) View.GONE else View.VISIBLE
        valueView.text = value
        valueView.visibility = if (value.isEmpty()) View.GONE else View.VISIBLE
        chevronView.visibility = if (showChevron) View.VISIBLE else View.GONE
        row.setOnClickListener { onClick() }
        attachRowFocus(row, titleView, valueView)
        card.addView(row)
        registerFirstFocus(row)
        return ChoiceRow(row, titleView, summaryView, valueView)
    }

    /** Plain action row (no value, chevron shown). */
    fun actionRow(card: LinearLayout, title: String, summary: String = "", onClick: () -> Unit): ChoiceRow =
        choiceRow(card, title, summary = summary, showChevron = true, onClick = onClick)

    /** Boolean toggle row; keeps [checked] and exposes the new value through [onChange]. */
    inner class ToggleRow internal constructor(
        private val binding: ChoiceRow,
        initial: Boolean,
    ) {
        private var checked: Boolean = initial

        fun isChecked(): Boolean = checked

        /** Updates the visual state (used by the 1 s refresh loop). Does not fire [onChange]. */
        fun setChecked(value: Boolean) {
            checked = value
            binding.setValue(if (value) "Sí" else "No")
        }

        /** Replaces the click action, e.g. to read the value from an external store. */
        fun setOnClick(action: () -> Unit) {
            binding.setOnClick(action)
        }
    }

    fun toggleRow(
        card: LinearLayout,
        title: String,
        summary: String = "",
        initial: Boolean,
        onChange: (Boolean) -> Unit,
    ): ToggleRow {
        val binding = choiceRow(
            card = card,
            title = title,
            summary = summary,
            value = if (initial) "Sí" else "No",
            showChevron = false,
            onClick = { },
        )
        val toggle = ToggleRow(binding, initial)
        binding.setOnClick {
            val newValue = !toggle.isChecked()
            toggle.setChecked(newValue)
            onChange(newValue)
        }
        return toggle
    }

    /** Slider row fully operable with the D-pad: LEFT/RIGHT edit, OK restores [defaultValue]. */
    inner class SliderRow internal constructor(
        val row: View,
        private val valueView: TextView,
        private val seek: SeekBar,
        private val min: Float,
        private val max: Float,
        private val step: Float,
        private val formatter: (Float) -> String,
        initial: Float,
    ) {
        var value: Float = initial
            private set

        fun setValue(newValue: Float) {
            value = newValue.coerceIn(min, max)
            seek.progress = (((value - min) / step).roundToInt()).coerceIn(0, seek.max)
            valueView.text = formatter(value)
        }
    }

    fun sliderRow(
        card: LinearLayout,
        title: String,
        summary: String,
        min: Float,
        max: Float,
        step: Float,
        initial: Float,
        defaultValue: Float,
        formatter: (Float) -> String,
        onChange: (Float) -> Unit,
    ): SliderRow {
        val row = inflater.inflate(R.layout.row_settings_slider, card, false)
        row.id = View.generateViewId()
        val titleView = row.findViewById<TextView>(R.id.row_title)
        val summaryView = row.findViewById<TextView>(R.id.row_summary)
        val valueView = row.findViewById<TextView>(R.id.row_value)
        val seek = row.findViewById<SeekBar>(R.id.row_seek)

        titleView.text = title
        summaryView.text = summary
        summaryView.visibility = if (summary.isEmpty()) View.GONE else View.VISIBLE

        val steps = (((max - min) / step).roundToInt()).coerceAtLeast(1)
        seek.max = steps
        seek.isFocusable = false
        seek.isFocusableInTouchMode = false
        seek.isClickable = false
        seek.isEnabled = false

        val binding = SliderRow(row, valueView, seek, min, max, step, formatter, initial)
        binding.setValue(initial)

        row.isFocusable = true
        row.isFocusableInTouchMode = true
        row.isClickable = false
        row.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    val newValue = (binding.value - step).coerceIn(min, max)
                    binding.setValue(newValue)
                    onChange(newValue)
                    true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    val newValue = (binding.value + step).coerceIn(min, max)
                    binding.setValue(newValue)
                    onChange(newValue)
                    true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    binding.setValue(defaultValue)
                    onChange(defaultValue)
                    toast("Valor restablecido: ${formatter(defaultValue)}")
                    true
                }
                else -> false
            }
        }
        attachRowFocus(row, titleView, valueView)
        card.addView(row)
        registerFirstFocus(row)
        return binding
    }

    /** Read-only label/value pair that the section refreshes once per second. */
    fun infoRow(card: LinearLayout, label: String, initialValue: String = "—"): TextView {
        val row = inflater.inflate(R.layout.row_settings_info, card, false)
        row.findViewById<TextView>(R.id.info_label).text = label
        val valueView = row.findViewById<TextView>(R.id.info_value)
        valueView.text = initialValue
        card.addView(row)
        return valueView
    }

    /** Adds a horizontal bar of D-pad buttons; the first one is highlighted as primary. */
    fun buttonBar(root: LinearLayout, buttons: List<Pair<String, () -> Unit>>) {
        val bar = LinearLayout(activity)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.END
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.bottomMargin = dp(16)
        root.addView(bar, lp)

        buttons.forEachIndexed { index, (label, action) ->
            val button = TextView(activity, null, 0, if (index == 0) R.style.Settings_Button_Primary else R.style.Settings_Button)
            button.text = label
            button.isFocusable = true
            button.isFocusableInTouchMode = true
            button.isClickable = true
            button.setOnClickListener { action() }
            attachButtonFocus(button, primary = index == 0)
            val buttonLp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            if (index > 0) buttonLp.marginStart = dp(10)
            bar.addView(button, buttonLp)
        }
    }

    // ------------------------------------------------------------------------ focus FX

    private fun attachRowFocus(row: View, titleView: TextView, valueView: TextView?) {
        row.setOnFocusChangeListener { view, hasFocus ->
            view.animate().cancel()
            view.animate()
                .scaleX(if (hasFocus) 1.02f else 1f)
                .scaleY(if (hasFocus) 1.02f else 1f)
                .setDuration(110)
                .start()
            view.elevation = if (hasFocus) dp(8).toFloat() else 0f
            titleView.setTextColor(color(if (hasFocus) R.color.accent else R.color.text_primary))
            valueView?.setTextColor(color(if (hasFocus) R.color.text_primary else R.color.accent))
        }
    }

    private fun attachButtonFocus(button: TextView, primary: Boolean) {
        button.setOnFocusChangeListener { view, hasFocus ->
            view.animate().cancel()
            view.animate()
                .scaleX(if (hasFocus) 1.04f else 1f)
                .scaleY(if (hasFocus) 1.04f else 1f)
                .setDuration(110)
                .start()
            when {
                primary && hasFocus -> button.setTextColor(color(R.color.settings_primary_button_text))
                primary -> button.setTextColor(color(R.color.text_primary))
                hasFocus -> button.setTextColor(color(R.color.accent))
                else -> button.setTextColor(color(R.color.text_primary))
            }
        }
    }

    // ------------------------------------------------------------------------ dialogs

    data class Choice(val label: String, val caption: String? = null)

    fun showChoiceDialog(
        title: String,
        choices: List<Choice>,
        selectedIndex: Int = 0,
        onSelected: (Int) -> Unit,
    ) {
        val dialog = Dialog(activity, android.R.style.Theme_Material_Dialog_Alert)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val content = inflater.inflate(R.layout.dialog_settings_choice, null)
        val options = content.findViewById<LinearLayout>(R.id.dialog_options)
        content.findViewById<TextView>(R.id.dialog_title).text = title

        // En TV la altura disponible es limitada (540dp): si hay muchas opciones el listado
        // se hace scrollable para que nunca quede recortado fuera de la pantalla.
        if (choices.size > 5) {
            val optionsScroll = content.findViewById<ScrollView>(R.id.dialog_options_scroll)
            val lp = optionsScroll.layoutParams
            lp.height = dp(300)
            optionsScroll.layoutParams = lp
        }

        val rows = ArrayList<View>()
        choices.forEachIndexed { index, choice ->
            val row = inflater.inflate(R.layout.item_choice_option, options, false)
            val label = row.findViewById<TextView>(R.id.option_label)
            val caption = row.findViewById<TextView>(R.id.option_caption)
            val indicator = row.findViewById<TextView>(R.id.option_indicator)
            label.text = choice.label
            if (!choice.caption.isNullOrEmpty()) {
                caption.text = choice.caption
                caption.visibility = View.VISIBLE
            }
            indicator.visibility = if (index == selectedIndex) View.VISIBLE else View.INVISIBLE
            row.setOnClickListener {
                onSelected(index)
                dialog.dismiss()
            }
            row.setOnFocusChangeListener { view, hasFocus ->
                view.animate().cancel()
                view.animate().scaleX(if (hasFocus) 1.015f else 1f).scaleY(if (hasFocus) 1.015f else 1f)
                    .setDuration(100).start()
                label.setTextColor(color(if (hasFocus) R.color.accent else R.color.text_primary))
                indicator.visibility = if (hasFocus || index == selectedIndex) View.VISIBLE else View.INVISIBLE
            }
            options.addView(row)
            rows.add(row)
        }

        dialog.setContentView(content)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.72f)
        }
        dialog.setOnShowListener {
            dialog.window?.setLayout(dp(620), WindowManager.LayoutParams.WRAP_CONTENT)
            (rows.getOrNull(selectedIndex) ?: rows.firstOrNull())?.requestFocus()
        }
        dialog.show()
    }

    fun showSliderDialog(
        title: String,
        subtitle: String,
        min: Float,
        max: Float,
        step: Float,
        initial: Float,
        formatter: (Float) -> String,
        onApply: (Float) -> Unit,
    ) {
        val dialog = Dialog(activity, android.R.style.Theme_Material_Dialog_Alert)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val content = inflater.inflate(R.layout.dialog_settings_slider, null)
        content.findViewById<TextView>(R.id.slider_dialog_title).text = title
        content.findViewById<TextView>(R.id.slider_dialog_subtitle).text = subtitle
        val valueView = content.findViewById<TextView>(R.id.slider_dialog_value)
        val seek = content.findViewById<SeekBar>(R.id.slider_dialog_seek)
        val cancel = content.findViewById<TextView>(R.id.slider_dialog_cancel)
        val apply = content.findViewById<TextView>(R.id.slider_dialog_apply)

        val steps = (((max - min) / step).roundToInt()).coerceAtLeast(1)
        seek.max = steps
        var value = initial.coerceIn(min, max)
        fun render(newValue: Float) {
            value = newValue.coerceIn(min, max)
            seek.progress = (((value - min) / step).roundToInt()).coerceIn(0, seek.max)
            valueView.text = formatter(value)
        }
        render(value)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                valueView.text = formatter(min + progress * step)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        cancel.setOnClickListener { dialog.dismiss() }
        apply.setOnClickListener {
            onApply(min + seek.progress * step)
            dialog.dismiss()
        }
        attachButtonFocus(cancel, primary = false)
        attachButtonFocus(apply, primary = true)

        dialog.setContentView(content)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.72f)
        }
        dialog.setOnShowListener {
            dialog.window?.setLayout(dp(680), WindowManager.LayoutParams.WRAP_CONTENT)
            seek.requestFocus()
        }
        dialog.show()
    }

    fun showInputDialog(
        title: String,
        subtitle: String,
        initialValue: String,
        hint: String,
        onApply: (String) -> Unit,
    ) {
        val dialog = Dialog(activity, android.R.style.Theme_Material_Dialog_Alert)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val content = inflater.inflate(R.layout.dialog_settings_input, null)
        content.findViewById<TextView>(R.id.input_dialog_title).text = title
        content.findViewById<TextView>(R.id.input_dialog_subtitle).text = subtitle
        val edit = content.findViewById<EditText>(R.id.input_dialog_edit)
        val cancel = content.findViewById<TextView>(R.id.input_dialog_cancel)
        val apply = content.findViewById<TextView>(R.id.input_dialog_apply)

        edit.hint = hint
        edit.setText(initialValue)
        edit.setSelection(edit.text.length)
        edit.imeOptions = EditorInfo.IME_ACTION_DONE
        edit.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                onApply(edit.text.toString().trim())
                dialog.dismiss()
                true
            } else {
                false
            }
        }

        cancel.setOnClickListener { dialog.dismiss() }
        apply.setOnClickListener {
            onApply(edit.text.toString().trim())
            dialog.dismiss()
        }
        attachButtonFocus(cancel, primary = false)
        attachButtonFocus(apply, primary = true)

        dialog.setContentView(content)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.72f)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        }
        dialog.setOnShowListener {
            dialog.window?.setLayout(dp(760), WindowManager.LayoutParams.WRAP_CONTENT)
            edit.requestFocus()
            edit.post {
                runCatching {
                    val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT)
                }
            }
        }
        dialog.show()
    }

    companion object {
        /** Avoids an "unused parameter" style warning for future custom reset labels. */
        fun nearlyEqual(a: Float, b: Float, tolerance: Float = 0.001f): Boolean = abs(a - b) < tolerance
    }
}
