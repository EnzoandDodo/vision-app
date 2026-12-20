package com.example.vision

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.graphics.Bitmap
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat

/**
 * 和網頁版相同風格的底部彈出設定頁：深色卡片、藍色分段標題、
 * 每列「標題＋灰色說明」配右邊的綠色開關、分隔線、圓角按鈕。
 */
class SheetUi(private val context: Context) {

    companion object {
        val CARD = Color.parseColor("#1E1E22")
        val LINE = Color.parseColor("#333333")
        val TEXT = Color.parseColor("#F2F2F2")
        val DIM = Color.parseColor("#9A9AA0")
        val ACCENT = Color.parseColor("#0A84FF")
        val RED = Color.parseColor("#FF453A")
        val GREEN = Color.parseColor("#30D158")
        val BUTTON = Color.parseColor("#34343A")
        val FIELD = Color.parseColor("#2A2A30")
        val SWITCH_OFF = Color.parseColor("#48484E")
    }

    enum class Kind { NORMAL, PRIMARY, DANGER }

    /** 底部按鈕。keepOpen：按了不自動關閉（例如要先檢查輸入） */
    class Btn(val label: String, val kind: Kind = Kind.NORMAL, val keepOpen: Boolean = false, val onClick: () -> Unit = {})

    /** 顯示後的對話框（項目被點時用來關閉） */
    var dialog: Dialog? = null
        private set

    fun dismiss() { dialog?.dismiss() }

    private val density = context.resources.displayMetrics.density
    fun dp(v: Int) = (v * density).toInt()

    /** 內容都加在這裡 */
    val body = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(16), dp(16), dp(8))
    }

    private fun rounded(color: Int, radius: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (stroke != null) setStroke(dp(1), stroke)
    }

    private fun text(t: CharSequence, sizeSp: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
        text = t
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setLineSpacing(0f, 1.25f)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    fun title(t: String) = body.addView(text(t, 19f, TEXT, bold = true).apply { setPadding(0, 0, 0, dp(10)) })

    fun section(t: String) = body.addView(text(t, 15f, ACCENT, bold = true).apply { setPadding(0, dp(18), 0, dp(4)) })

    fun note(t: String) = body.addView(text(t, 13f, DIM).apply { setPadding(0, dp(4), 0, dp(6)) })

    fun info(t: String, mono: Boolean = false) = body.addView(text(t, 15f, TEXT).apply {
        setPadding(0, dp(6), 0, dp(6))
        if (mono) { typeface = Typeface.MONOSPACE; setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f) }
    })

    private fun separator() = View(context).apply {
        setBackgroundColor(LINE)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
    }

    /** 一列：標題（和灰色說明）＋右邊的開關。disabledReason 不是 null 時開關停用，說明改成原因。 */
    fun toggle(label: String, sub: String? = null, get: () -> Boolean, set: (Boolean) -> Unit): SwitchCompat {
        val sw = SwitchCompat(context).apply {
            isChecked = get()
            showText = false
            thumbDrawable = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
                setSize(dp(26), dp(26))
                setStroke(dp(2), Color.TRANSPARENT)
            }
            trackDrawable = GradientDrawable().apply {
                cornerRadius = dp(15).toFloat()
                setSize(dp(50), dp(30))
                setColor(Color.WHITE)
            }
            thumbTintList = null
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(GREEN, SWITCH_OFF),
            )
            setOnCheckedChangeListener { _, v -> set(v) }
        }
        val texts = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(label, 16f, TEXT))
            if (sub != null) addView(text(sub, 12f, DIM).apply { setPadding(0, dp(2), 0, 0) })
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(10))
            addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(sw, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = dp(10) })
            setOnClickListener { sw.toggle() }
        }
        body.addView(row)
        body.addView(separator())
        return sw
    }

    /** 文字欄位（深色圓角） */
    fun field(label: String, value: String, hint: String = "", watcher: TextWatcher, secret: Boolean = false) {
        body.addView(text(label, 15f, TEXT).apply { setPadding(0, dp(8), 0, dp(4)) })
        body.addView(EditText(context).apply {
            setText(value)
            this.hint = hint
            setTextColor(TEXT)
            setHintTextColor(DIM)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            inputType = InputType.TYPE_CLASS_TEXT or
                if (secret) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_VARIATION_URI
            background = rounded(FIELD, 8, LINE)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            addTextChangedListener(watcher)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    fun button(label: String, kind: Kind = Kind.NORMAL, onClick: () -> Unit) = TextView(context).apply {
        text = label
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        gravity = Gravity.CENTER
        setPadding(dp(16), dp(10), dp(16), dp(10))
        background = rounded(when (kind) { Kind.PRIMARY -> ACCENT; Kind.DANGER -> RED; Kind.NORMAL -> BUTTON }, 10)
        isClickable = true
        setOnClickListener { onClick() }
    }

    /** 靠右的一排按鈕 */
    fun buttons(vararg views: View) {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(10), 0, dp(4))
        }
        views.forEachIndexed { i, v ->
            row.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { if (i > 0) marginStart = dp(8) })
        }
        body.addView(row)
    }

    /** 清單項目：點了先關閉這個對話框再執行 */
    fun item(label: CharSequence, sub: String? = null, onClick: (() -> Unit)? = null) {
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(13), dp(4), dp(13))
            addView(text(label, 16f, TEXT))
            if (sub != null) addView(text(sub, 12f, DIM).apply { setPadding(0, dp(2), 0, 0) })
            if (onClick != null) {
                isClickable = true
                background = android.graphics.drawable.StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_pressed), ColorDrawable(FIELD))
                }
                setOnClickListener { dismiss(); onClick() }
            }
        }
        body.addView(col)
        body.addView(separator())
    }

    /** 勾選框（同意登記、選自訂物品） */
    fun check(label: String, checked: Boolean, onChange: (CheckBox, Boolean) -> Unit = { _, _ -> }): CheckBox {
        val cb = CheckBox(context).apply {
            text = label
            isChecked = checked
            setTextColor(TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            buttonTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(ACCENT, DIM))
            setPadding(dp(6), dp(8), 0, dp(8))
            setOnCheckedChangeListener { v, c -> onChange(v as CheckBox, c) }
        }
        body.addView(cb)
        return cb
    }

    /** 單選（例如 貓／狗），回傳 RadioButton 清單 */
    fun choice(vararg options: String, selected: Int = 0): List<RadioButton> {
        val group = RadioGroup(context).apply { orientation = RadioGroup.HORIZONTAL; setPadding(0, dp(6), 0, dp(6)) }
        val list = options.mapIndexed { i, o ->
            RadioButton(context).apply {
                id = View.generateViewId()
                text = o
                setTextColor(TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                buttonTintList = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(ACCENT, DIM))
                setPadding(dp(4), 0, dp(20), 0)
            }.also { group.addView(it) }
        }
        list[selected].isChecked = true
        body.addView(group)
        return list
    }

    /** 文字輸入框 */
    fun input(hint: String, value: String = ""): EditText = EditText(context).apply {
        setText(value)
        this.hint = hint
        setTextColor(TEXT)
        setHintTextColor(DIM)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        inputType = InputType.TYPE_CLASS_TEXT
        background = rounded(FIELD, 8, LINE)
        setPadding(dp(10), dp(10), dp(10), dp(10))
    }.also {
        body.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(4); bottomMargin = dp(4) })
    }

    fun image(bmp: Bitmap?) {
        if (bmp == null) { note("（沒有照片）"); return }
        body.addView(ImageView(context).apply {
            adjustViewBounds = true
            setImageBitmap(bmp)
            clipToOutline = true
            background = rounded(CARD, 8)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(6); bottomMargin = dp(6) })
    }

    fun progress(): ProgressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 100
        progressTintList = ColorStateList.valueOf(ACCENT)
    }.also {
        body.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(8); bottomMargin = dp(8) })
    }

    /** 捲動區：內容少時剛好包住，多時最高到螢幕 88% */
    private inner class MaxHeightScroll(private val maxPx: Int) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxPx, MeasureSpec.AT_MOST))
        }
    }

    /** 從底部彈出（高度依內容，最高佔螢幕 88%），底部固定一排按鈕 */
    fun show(vararg bottom: Btn, cancelable: Boolean = true, onDismiss: (() -> Unit)? = null): Dialog {
        val d = Dialog(context)
        dialog = d
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        d.setCancelable(cancelable)
        onDismiss?.let { f -> d.setOnDismissListener { f() } }
        val dm = context.resources.displayMetrics
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(dp(16), dp(8), dp(16), dp(16))
        }
        bottom.forEachIndexed { i, b ->
            bar.addView(button(b.label, b.kind) { if (!b.keepOpen) d.dismiss(); b.onClick() },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { if (i > 0) marginStart = dp(8) })
        }
        val barHeight = dp(70)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(CARD)
                val r = dp(16).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            addView(MaxHeightScroll((dm.heightPixels * 0.88f).toInt() - barHeight).apply { addView(body) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            if (bottom.isNotEmpty()) addView(bar)
        }
        d.setContentView(root)
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(minOf(dm.widthPixels, dp(640)), ViewGroup.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.5f)
        }
        d.show()
        return d
    }
}
