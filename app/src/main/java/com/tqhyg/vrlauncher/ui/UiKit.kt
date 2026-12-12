package com.tqhyg.vrlauncher.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.slider.Slider
import com.google.android.material.switchmaterial.SwitchMaterial

/**
 * Shared Material Design 2 UI builders with proper Android 15/16 edge-to-edge WindowInsets handling.
 */
object Md2Ui {
    val BG_COLOR = Color.parseColor("#0D1117")
    val TOOLBAR_BG = Color.parseColor("#141B29")
    val CARD_BG = Color.parseColor("#161D2C")
    val CARD_STROKE = Color.parseColor("#263248")
    val PRIMARY = Color.parseColor("#4FC3F7")
    val PRIMARY_DARK = Color.parseColor("#0288D1")
    val ON_PRIMARY = Color.parseColor("#08111E")
    val TEXT_PRIMARY = Color.parseColor("#F1F5F9")
    val TEXT_SECONDARY = Color.parseColor("#94A3B8")
    val SUCCESS = Color.parseColor("#4ADE80")
    val WARNING = Color.parseColor("#FBBF24")

    fun Context.dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    fun Context.dpF(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

    /**
     * Creates a full-screen MD2 scaffold with MaterialToolbar (inset-safe below status bar)
     * and a body container (inset-safe above navigation bar).
     */
    fun createScaffold(
        activity: AppCompatActivity,
        title: String,
        subtitle: String? = null,
        showBack: Boolean = false
    ): Triple<LinearLayout, MaterialToolbar, LinearLayout> {
        WindowCompat.setDecorFitsSystemWindows(activity.window, false)
        activity.window.statusBarColor = Color.TRANSPARENT
        activity.window.navigationBarColor = Color.TRANSPARENT

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG_COLOR)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val appBar = AppBarLayout(activity).apply {
            setBackgroundColor(TOOLBAR_BG)
            elevation = activity.dpF(4f)
        }

        val toolbar = MaterialToolbar(activity).apply {
            this.title = title
            if (!subtitle.isNullOrBlank()) {
                this.subtitle = subtitle
                setSubtitleTextColor(TEXT_SECONDARY)
            }
            setTitleTextColor(TEXT_PRIMARY)
            if (showBack) {
                setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
                navigationIcon?.setTint(TEXT_PRIMARY)
                setNavigationOnClickListener { activity.finish() }
            }
        }
        appBar.addView(
            toolbar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        root.addView(
            appBar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        val bodyHost = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        root.addView(bodyHost)

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            appBar.setPadding(bars.left, bars.top, bars.right, 0)
            bodyHost.setPadding(bars.left, 0, bars.right, bars.bottom)
            insets
        }

        return Triple(root, toolbar, bodyHost)
    }

    fun Context.makeScrollContainer(): Pair<ScrollView, LinearLayout> {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(28))
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        scroll.addView(content)
        return Pair(scroll, content)
    }

    fun Context.makeCard(innerPaddingDp: Int = 14): Pair<MaterialCardView, LinearLayout> {
        val card = MaterialCardView(this).apply {
            setCardBackgroundColor(CARD_BG)
            radius = dpF(14f)
            cardElevation = dpF(2f)
            strokeColor = CARD_STROKE
            strokeWidth = dp(1)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(innerPaddingDp), dp(innerPaddingDp), dp(innerPaddingDp), dp(innerPaddingDp))
        }
        card.addView(box, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return Pair(card, box)
    }

    fun Context.makeSectionTitle(text: String) = TextView(this).apply {
        this.text = text
        textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(PRIMARY)
        setPadding(dp(4), dp(6), dp(4), dp(8))
    }

    fun Context.makeBodyText(text: String, secondary: Boolean = false) = TextView(this).apply {
        this.text = text
        textSize = if (secondary) 13f else 14f
        setTextColor(if (secondary) TEXT_SECONDARY else TEXT_PRIMARY)
        setLineSpacing(dpF(2f), 1.0f)
    }

    fun Context.makeFilledButton(text: String, bgColor: Int = PRIMARY, textColor: Int = ON_PRIMARY, onClick: () -> Unit) =
        MaterialButton(this).apply {
            this.text = text
            isAllCaps = false
            cornerRadius = dp(10)
            backgroundTintList = ColorStateList.valueOf(bgColor)
            setTextColor(textColor)
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }

    fun Context.makeOutlinedButton(text: String, onClick: () -> Unit) =
        MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            this.text = text
            isAllCaps = false
            cornerRadius = dp(10)
            strokeColor = ColorStateList.valueOf(CARD_STROKE)
            strokeWidth = dp(1)
            setTextColor(TEXT_PRIMARY)
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }

    fun Context.makeSwitch(label: String, checked: Boolean, onChange: (Boolean) -> Unit) =
        SwitchMaterial(this).apply {
            text = label
            isChecked = checked
            textSize = 14f
            setTextColor(TEXT_PRIMARY)
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(PRIMARY, Color.parseColor("#CBD5E1"))
            )
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(Color.parseColor("#1E4E6E"), Color.parseColor("#334155"))
            )
            setOnCheckedChangeListener { _, isChecked -> onChange(isChecked) }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

    fun Context.makeSlider(
        from: Float,
        to: Float,
        step: Float,
        current: Float,
        onChange: (Float) -> Unit
    ) = Slider(this).apply {
        valueFrom = from
        valueTo = to
        stepSize = step
        val clamped = current.coerceIn(from, to)
        val snapped = if (step > 0f) {
            val steps = kotlin.math.round((clamped - from) / step)
            // Round to 4 decimals to avoid binary float drift failing BaseSlider.validateValues()
            (kotlin.math.round((from + steps * step) * 10000f) / 10000f).coerceIn(from, to)
        } else {
            clamped
        }
        value = snapped
        thumbTintList = ColorStateList.valueOf(PRIMARY)
        trackActiveTintList = ColorStateList.valueOf(PRIMARY)
        trackInactiveTintList = ColorStateList.valueOf(Color.parseColor("#334155"))
        addOnChangeListener { _, v, fromUser -> if (fromUser) onChange(v) }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    fun Context.makeOptionRow(title: String, valueView: TextView, actionText: String, onClick: () -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        left.addView(TextView(this).apply {
            text = title
            textSize = 14f
            setTextColor(TEXT_PRIMARY)
        })
        valueView.apply {
            textSize = 12.5f
            setTextColor(TEXT_SECONDARY)
            setPadding(0, dp(2), 0, 0)
        }
        left.addView(valueView)
        row.addView(left)

        val btn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = actionText
            isAllCaps = false
            cornerRadius = dp(8)
            minWidth = 0
            minimumWidth = 0
            strokeColor = ColorStateList.valueOf(PRIMARY)
            setTextColor(PRIMARY)
            setOnClickListener { onClick() }
        }
        row.addView(btn)
        return row
    }
}
