package com.hcyoni.vpn.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.google.android.material.tabs.TabLayout
import com.google.android.material.textfield.TextInputLayout
import com.hcyoni.vpn.R
import com.hcyoni.vpn.data.ConfigStore
import java.util.WeakHashMap

object TvModeHelper {

    private class TvFocusRingDrawable(
        density: Float,
        strokeColor: Int,
        fillColor: Int
    ) : GradientDrawable() {
        init {
            shape = RECTANGLE
            cornerRadius = 14f * density
            setColor(fillColor)
            setStroke((3.2f * density).toInt().coerceAtLeast(3), strokeColor)
        }
    }

    private val savedForegrounds = WeakHashMap<View, Drawable?>()
    private val highlightedViews = WeakHashMap<View, Boolean>()

    fun attachWindowFocusHighlighter(
        window: Window?,
        context: Context,
        isEnabledProvider: () -> Boolean,
        onFocusChanged: ((focusedView: View?, label: String) -> Unit)? = null
    ): ViewTreeObserver.OnGlobalFocusChangeListener? {
        val decor = window?.decorView ?: return null
        val density = context.resources.displayMetrics.density
        val cyan = ContextCompat.getColor(context, R.color.accent_cyan)
        val tintFill = Color.argb(42, 0, 240, 255)

        val listener = ViewTreeObserver.OnGlobalFocusChangeListener { oldFocus, newFocus ->
            clearViewHighlight(resolveVisualTarget(oldFocus))

            if (!isEnabledProvider()) {
                onFocusChanged?.invoke(null, "")
                return@OnGlobalFocusChangeListener
            }

            val target = resolveVisualTarget(newFocus)
            if (target != null) {
                applyViewHighlight(target, density, cyan, tintFill)
                try {
                    target.requestRectangleOnScreen(
                        Rect(0, 0, target.width, target.height),
                        false
                    )
                } catch (_: Exception) {
                }
                val label = extractFriendlyLabel(newFocus, target)
                onFocusChanged?.invoke(target, label)
            } else {
                onFocusChanged?.invoke(null, "Usa ▲▼◄► para moverte")
            }
        }

        decor.viewTreeObserver.addOnGlobalFocusChangeListener(listener)
        return listener
    }

    fun detachWindowFocusHighlighter(
        window: Window?,
        listener: ViewTreeObserver.OnGlobalFocusChangeListener?
    ) {
        if (listener == null) return
        val decor = window?.decorView ?: return
        try {
            if (decor.viewTreeObserver.isAlive) {
                decor.viewTreeObserver.removeOnGlobalFocusChangeListener(listener)
            }
        } catch (_: Exception) {
        }
    }

    fun enhanceDialog(context: Context, dialog: AlertDialog) {
        if (!ConfigStore.isTvModeEnabled(context)) return
        val win = dialog.window ?: return
        win.decorView.post {
            prepareInteractiveHierarchy(win.decorView, tvEnabled = true)
            val listener = attachWindowFocusHighlighter(
                window = win,
                context = context,
                isEnabledProvider = { ConfigStore.isTvModeEnabled(context) }
            )
            dialog.setOnDismissListener {
                detachWindowFocusHighlighter(win, listener)
            }
        }
    }

    fun prepareInteractiveHierarchy(root: View?, tvEnabled: Boolean) {
        if (root == null) return
        if (root is TabLayout) {
            val strip = root.getChildAt(0) as? ViewGroup
            if (strip != null) {
                for (i in 0 until strip.childCount) {
                    val tabView = strip.getChildAt(i)
                    tabView.isFocusable = true
                    if (tvEnabled) {
                        tabView.isFocusableInTouchMode = false
                    }
                }
            }
            return
        }

        if (root.isClickable) {
            root.isFocusable = true
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                prepareInteractiveHierarchy(root.getChildAt(i), tvEnabled)
            }
        }
    }

    fun clearAllHighlights(root: View?) {
        if (root == null) return
        clearViewHighlight(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                clearAllHighlights(root.getChildAt(i))
            }
        }
    }

    private fun resolveVisualTarget(view: View?): View? {
        if (view == null) return null
        val p1 = view.parent
        val p2 = p1?.parent
        if (view is EditText && p2 is TextInputLayout) {
            return p2
        }
        return view
    }

    private fun applyViewHighlight(target: View, density: Float, cyan: Int, fill: Int) {
        if (target.foreground !is TvFocusRingDrawable) {
            savedForegrounds[target] = target.foreground
        }
        target.foreground = TvFocusRingDrawable(density, cyan, fill)
        highlightedViews[target] = true

        if (target !is TextInputLayout && target.height in 1..420) {
            target.animate().scaleX(1.02f).scaleY(1.02f).setDuration(80).start()
        }
    }

    private fun clearViewHighlight(target: View?) {
        if (target == null) return
        if (highlightedViews.remove(target) == true || target.foreground is TvFocusRingDrawable) {
            val original = savedForegrounds.remove(target)
            target.foreground = original
            target.animate().scaleX(1f).scaleY(1f).setDuration(80).start()
        }
    }

    private fun extractFriendlyLabel(rawFocus: View?, target: View): String {
        val desc = target.contentDescription?.toString()?.trim().orEmpty()
        if (desc.isNotEmpty()) return desc

        if (target is TextInputLayout) {
            val hint = target.hint?.toString()?.trim().orEmpty()
            if (hint.isNotEmpty()) return "$hint (pulsa OK para escribir)"
        }
        if (rawFocus is EditText) {
            val hint = rawFocus.hint?.toString()?.trim().orEmpty()
            if (hint.isNotEmpty()) return "$hint (pulsa OK para escribir)"
            return "Campo de texto (pulsa OK para escribir)"
        }
        if (target is CheckBox) {
            return target.text?.toString()?.trim().orEmpty().ifBlank { "Casilla" }
        }
        if (target is Button) {
            return target.text?.toString()?.trim().orEmpty().ifBlank { "Botón" }
        }
        if (target is TextView) {
            return target.text?.toString()?.trim().orEmpty().ifBlank { "Opción" }
        }
        if (target is ViewGroup) {
            val firstText = findFirstTextViewText(target)
            if (firstText.isNotEmpty()) return firstText
        }
        return "Apartado seleccionado"
    }

    private fun findFirstTextViewText(group: ViewGroup): String {
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            if (child is TextView) {
                val txt = child.text?.toString()?.trim().orEmpty()
                if (txt.isNotEmpty() && txt.length > 1) return txt
            } else if (child is ViewGroup) {
                val nested = findFirstTextViewText(child)
                if (nested.isNotEmpty()) return nested
            }
        }
        return ""
    }
}
