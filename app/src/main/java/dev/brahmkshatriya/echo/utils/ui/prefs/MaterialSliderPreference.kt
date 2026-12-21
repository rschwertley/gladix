package dev.brahmkshatriya.echo.utils.ui.prefs

import android.app.AlertDialog
import android.content.Context
import android.widget.EditText
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.LabelFormatter
import com.google.android.material.slider.Slider
import dev.brahmkshatriya.echo.R
import dev.brahmkshatriya.echo.utils.ui.UiUtils.isTv
import kotlin.math.max
import kotlin.math.min
import dev.brahmkshatriya.echo.utils.ui.UiUtils.setTvRowRing

class MaterialSliderPreference(
    context: Context,
    private val from: Int,
    private val to: Int,
    private val steps: Int? = null,
    private val allowOverride: Boolean = false
) : Preference(context) {
    init {
        layoutResource = R.layout.preference_slider
    }

    private var customSummary: CharSequence? = null
    private var defaultValue: Int? = null

    override fun onSetInitialValue(defaultValue: Any?) {
        customSummary = summary
        this.defaultValue = defaultValue as? Int
        updateSummary()
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        val slider = holder.itemView.findViewById<Slider>(R.id.preferences_slider)
        // ⚠️ TV: THE ROW GIVES UP FOCUS SO THE D-PAD LANDS ON THE SLIDER (2026-10-31). Preference.onBindViewHolder
        // makes the row focusable (isSelectable), and the Slider inside it was then unreachable: focus stopped
        // on the row, where Left/Right do nothing, so Crossfade could not be turned on with a remote.
        // Everything else is Material's own: BaseSlider (Material 1.14.0) is focusable and clickable from its
        // constructor, steps by stepSize on DPAD_LEFT/RIGHT in onKeyDown (about 20 steps across the range once
        // the key reports a long press), draws its halo while focused, and dispatches those changes with
        // fromUser = true to the SAME change listener below - so a D-pad step persists exactly as a drag does.
        // Up/Down are not consumed, so they move between rows; Left/Right are consumed even at either end.
        // Center/OK reaches View's default press/performClick with no click listener, so it does nothing.
        // The row stays the same view across the summary updates below: PreferenceGroupAdapter rebinds with a
        // payload (androidx.preference 1.2.1), so focus is not lost per step.
        // Re-applied on every bind because super re-sets it. Phone: isTv() is false, nothing changes.
        // [CORRECTED 2026-12-21] "draws its halo while focused" is wrong: the Material 3 halo is transparent, so nothing showed
        // which slider had focus. setTvRowRing draws the row ring; slider_ring_padding in preference_slider is its room.
        if (context.isTv()) holder.itemView.isFocusable = false
        slider.setTvRowRing()
        // ⚠️ ONE LISTENER PER BIND, CLEARED BEFORE THE VALUE WRITES BELOW (2026-10-31). Each bind used to ADD a
        // listener and never remove one, and every summary update rebinds this row, so they piled up by one per
        // value change. Cleared FIRST because BaseSlider.setValuesInternal (Material 1.14.0) dispatches to every
        // attached listener when slider.value is set: a stale listener left by a DIFFERENT slider preference on
        // a recycled row (Crossfade and Cache size share this layout) would have persisted this row's value
        // under its own key. Nothing else attaches listeners to this Slider.
        slider.clearOnChangeListeners()
        val current = getPersistedInt(defaultValue ?: from)
        val min = if (allowOverride) min(from, current) else from
        slider.valueFrom = min.toFloat()
        val max = if (allowOverride) max(to, current) else to
        slider.valueTo = max.toFloat()
        slider.value = min(max(current, min), max).toFloat()
        slider.stepSize = steps?.toFloat() ?: 1f
        // TV: no floating value label (2026-10-31). It drew over the row above while the D-pad changed the value
        // (1158, Settings -> Player -> Crossfade), and the row's summary already shows the value - updateSummary
        // writes "Value : N" after every change. Phone keeps Material's default floating label.
        if (context.isTv()) slider.labelBehavior = LabelFormatter.LABEL_GONE

        slider.addOnChangeListener { _, value, byUser ->
            persistInt(value.toInt())
            // ⚠⚠ NOTIFIED AFTER PERSISTING, AND THE RESULT IS IGNORED ON PURPOSE. The
            // Preference contract is "ask the listener, persist if it returns true", but the slider has
            // ALREADY moved by the time this runs - refusing the value would leave the thumb and the
            // stored value disagreeing. So this is a notification, not a veto, and the three other
            // MaterialSliderPreference instances (which register no listener) behave exactly as before.
            // Added 2026-10-15 so Settings -> Player's Crossfade slider can show/hide the album switch
            // live; without it setOnPreferenceChangeListener on a slider never fires at all.
            callChangeListener(value.toInt())
            slider.post {
                runCatching {
                    updateSummary()
                    if (allowOverride && !dialogOpened && byUser && value == slider.valueTo)
                        showOverrideDialog(slider, value)
                }
            }
        }

        if (allowOverride) holder.itemView.setOnClickListener {
            showOverrideDialog(slider, slider.value)
        }
    }

    private var dialogOpened = false
    private fun showOverrideDialog(slider: Slider, value: Float) {
        dialogOpened = true
        val dialog = MaterialAlertDialogBuilder(context)
            .setView(R.layout.item_edit_text)
            .setPositiveButton(R.string.okay, null)
            .setNegativeButton(R.string.cancel, null)
            .setTitle(title)
            .create()

        dialog.setOnShowListener {
            val editText = dialog.findViewById<EditText>(R.id.edit_text)
            editText?.inputType = android.text.InputType.TYPE_CLASS_NUMBER
            editText?.setText(value.toInt().toString())
            editText?.hint = customSummary

            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val newMaxValue = editText?.text?.toString()?.toIntOrNull()
                if (newMaxValue != null && (allowOverride || newMaxValue in from..to)) {
                    slider.valueTo = newMaxValue.toFloat()
                    slider.value = newMaxValue.toFloat()
                    dialog.dismiss()
                } else {
                    editText?.error = context.getString(R.string.error_x, if (!allowOverride) "$from - $to" else "")

                }
            }

            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                dialog.dismiss()
            }
        }
        dialog.setOnDismissListener { dialogOpened = false }
        dialog.show()
    }

    private fun updateSummary() {
        val value = context.getString(R.string.value)
        val entry = getPersistedInt(defaultValue ?: 0)
        val sum = customSummary?.let { "\n\n$it" } ?: ""
        summary = "$value : $entry$sum".trimIndent()
    }
}