package com.reellits.app.templates

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import androidx.recyclerview.widget.RecyclerView
import com.reellits.app.core.CinemaLookParams
import com.reellits.app.databinding.ItemPresetCardBinding

class PresetAdapter(
    private val onTapInactive: (CinemaLookParams) -> Unit,
    private val onTapActive: (CinemaLookParams) -> Unit,
    private val onTapAdd: () -> Unit,
    private val isBuiltIn: (String) -> Boolean = { false },
    private val onEnterDeleteMode: () -> Unit = {},
    private val onExitDeleteMode: () -> Unit = {},
    private val onBlockedBuiltInLongPress: () -> Unit = {},
    private val onRequestDeletePreset: (CinemaLookParams) -> Unit = {}
) : RecyclerView.Adapter<PresetAdapter.VH>() {

    private var items: List<CinemaLookParams> = emptyList()
    private var selectedId: String = "raw_clean"

    var isDeleteMode: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            notifyDataSetChanged()
        }

    fun hasDeletablePresets(): Boolean = items.any { !isBuiltIn(it.id) }

    fun submit(presets: List<CinemaLookParams>, activeId: String) {
        items = presets
        selectedId = activeId
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemPresetCardBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        if (position == items.size) {
            holder.bindAdd()
        } else {
            val item = items[position]
            holder.bind(item, item.id == selectedId, position)
        }
    }

    override fun onViewRecycled(holder: VH) {
        holder.stopJiggle()
        super.onViewRecycled(holder)
    }

    override fun onViewDetachedFromWindow(holder: VH) {
        holder.stopJiggle()
        super.onViewDetachedFromWindow(holder)
    }

    // +1 trailing "+" add-preset pill (matching phosLit)
    override fun getItemCount(): Int = items.size + 1

    inner class VH(private val b: ItemPresetCardBinding) : RecyclerView.ViewHolder(b.root) {
        private var jiggleAnimator: ObjectAnimator? = null

        fun stopJiggle() {
            jiggleAnimator?.cancel()
            jiggleAnimator = null
            b.presetJiggleContainer.rotation = 0f
            b.presetJiggleContainer.scaleX = 1f
            b.presetJiggleContainer.scaleY = 1f
            b.btnDeletePreset.animate().cancel()
        }

        private fun startJiggle(position: Int) {
            stopJiggle()
            val startAngle = if (position % 2 == 0) -2.5f else 2.5f
            val dur = 115L + (position % 3) * 10L
            jiggleAnimator = ObjectAnimator.ofFloat(
                b.presetJiggleContainer,
                View.ROTATION,
                startAngle,
                -startAngle
            ).apply {
                duration = dur
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                interpolator = AccelerateDecelerateInterpolator()
                start()
            }
        }

        fun bind(preset: CinemaLookParams, isSelected: Boolean, position: Int) {
            b.presetName.text = preset.name
            b.presetGlyph.text = glyphFor(preset.iconKey)
            b.presetGlyph.textSize = 11f

            val accentColor = runCatching { Color.parseColor(preset.accentHex) }
                .getOrDefault(0xFFFF9F0A.toInt())

            val ring = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (isSelected) 0xFF2C2C2E.toInt() else 0xFF1C1C1E.toInt())
                setStroke(
                    if (isSelected) dp(2) else dp(1),
                    if (isSelected) accentColor else 0x26FFFFFF
                )
            }
            b.presetRing.background = ring
            b.presetGlyph.setTextColor(if (isSelected) accentColor else 0xFFD1D1D6.toInt())
            b.presetName.setTextColor(if (isSelected) 0xFFFFFFFF.toInt() else 0xFFA1A1A6.toInt())

            val deletable = !isBuiltIn(preset.id)
            if (isDeleteMode && deletable) {
                b.btnDeletePreset.animate().cancel()
                b.btnDeletePreset.visibility = View.VISIBLE
                b.btnDeletePreset.scaleX = 0.6f
                b.btnDeletePreset.scaleY = 0.6f
                b.btnDeletePreset.alpha = 0f
                b.btnDeletePreset.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .alpha(1f)
                    .setDuration(140L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
                b.btnDeletePreset.setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    onRequestDeletePreset(preset)
                }
                startJiggle(position)
            } else {
                stopJiggle()
                b.btnDeletePreset.visibility = View.GONE
                b.btnDeletePreset.scaleX = 1f
                b.btnDeletePreset.scaleY = 1f
                b.btnDeletePreset.alpha = 1f
                b.btnDeletePreset.setOnClickListener(null)
            }

            b.presetCardBody.setOnClickListener {
                if (isDeleteMode) {
                    onExitDeleteMode()
                } else if (isSelected) {
                    onTapActive(preset)
                } else {
                    onTapInactive(preset)
                }
            }
            b.presetCardBody.setOnLongClickListener { view ->
                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                if (!isDeleteMode) {
                    if (hasDeletablePresets()) {
                        onEnterDeleteMode()
                    } else {
                        onBlockedBuiltInLongPress()
                    }
                }
                true
            }
        }

        fun bindAdd() {
            stopJiggle()
            b.presetName.text = "New"
            b.presetGlyph.text = "+"
            b.presetGlyph.textSize = 20f
            b.presetGlyph.setTextColor(0xFFFF9F0A.toInt())
            b.presetName.setTextColor(0xFFA1A1A6.toInt())
            b.presetRing.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF1C1C1E.toInt())
                setStroke(dp(1), 0x66FF9F0A)
            }
            b.btnDeletePreset.visibility = View.GONE
            b.btnDeletePreset.setOnClickListener(null)
            b.presetCardBody.setOnLongClickListener(null)
            b.presetCardBody.setOnClickListener {
                if (isDeleteMode) {
                    onExitDeleteMode()
                } else {
                    onTapAdd()
                }
            }
        }

        private fun dp(v: Int): Int = (v * b.root.resources.displayMetrics.density).toInt()
    }

    companion object {
        fun glyphFor(iconKey: String): String = when (iconKey) {
            "raw" -> "RAW"
            "reel" -> "8MM"
            "cinema" -> "35"
            "night" -> "T8"
            "warm" -> "94"
            "matte" -> "MT"
            "daylight" -> "SUN"
            "transit" -> "JD"
            "neon" -> "NE"
            "cool" -> "CB"
            "mono" -> "BW"
            else -> "LUT"
        }
    }
}
