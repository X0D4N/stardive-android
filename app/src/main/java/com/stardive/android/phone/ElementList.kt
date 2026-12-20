package com.stardive.android.phone

import android.view.accessibility.AccessibilityNodeInfo
import com.stardive.android.protocol.ScreenElement

/**
 * Chooses which nodes of Android's accessibility tree a model is shown, and numbers them from 1
 * in tree order. The Android counterpart of
 * `Core/RunnerClient/Sources/RunnerClient/ElementList.swift`; the rules are the same, the node
 * kinds are Android's.
 *
 * An element is listed when all of these hold:
 * - Its kind is one a user acts on or reads ([kindOf]). Containers are not listed; their contents
 *   are.
 * - It is not part of an on-screen keyboard. Android's keyboard is its own window and is not in
 *   the app's tree at all; an app that draws its own keypad lists its keys as buttons.
 * - At least 4 points of it are on screen in each direction. The listed frame is clipped to the
 *   screen, so the centre a tap aims at is on screen.
 * - It has a label or an identifier (an editable field's contents count as its label).
 * - It adds something to the list: an image inside a listed control is part of it, and static text
 *   inside a listed control is dropped when that control's label already says it. An element with
 *   the same label and visible frame as one already listed is a duplicate.
 */
object ElementList {
    private const val minimumVisibleSide = 4.0

    fun elements(root: AccessibilityNodeInfo, screenWidth: Double, screenHeight: Double, density: Float): List<ScreenElement> {
        val listed = mutableListOf<ScreenElement>()
        val ancestors = mutableListOf<Ancestor>()
        walk(root, 0, screenWidth, screenHeight, density, listed, ancestors)
        return listed
    }

    private class Ancestor(val depth: Int, val bounds: Bounds, val listedLabel: String?)

    private class Bounds(val x: Double, val y: Double, val width: Double, val height: Double) {
        fun contains(other: Bounds): Boolean =
            other.x >= x && other.y >= y && other.x + other.width <= x + width && other.y + other.height <= y + height
    }

    private fun walk(
        node: AccessibilityNodeInfo,
        depth: Int,
        screenWidth: Double,
        screenHeight: Double,
        density: Float,
        listed: MutableList<ScreenElement>,
        ancestors: MutableList<Ancestor>,
    ) {
        while (ancestors.isNotEmpty() && ancestors.last().depth >= depth) ancestors.removeAt(ancestors.size - 1)
        try {
            val rect = android.graphics.Rect()
            node.getBoundsInScreen(rect)
            val x = rect.left / density.toDouble()
            val y = rect.top / density.toDouble()
            val right = minOf(rect.right / density.toDouble(), screenWidth)
            val bottom = minOf(rect.bottom / density.toDouble(), screenHeight)
            val width = right - maxOf(x, 0.0)
            val height = bottom - maxOf(y, 0.0)
            val visible = Bounds(maxOf(x, 0.0), maxOf(y, 0.0), maxOf(0.0, width), maxOf(0.0, height))
            // A clickable row that carries no text of its own (Android's settings rows, list
            // items) takes its label from what is inside it, and is listed as the control it is.
            // The iOS element list does the same: a cell is listed, and the text inside it is not.
            val ownLabel = oneLine(labelOf(node))
            val rawLabel = if (ownLabel.isEmpty() && node.isClickable) aggregateLabel(node) else ownLabel
            var kind = kindOf(node)
            if (kind == null && node.isClickable && rawLabel.isNotEmpty()) kind = "Button"
            val identifier = node.viewIdResourceName?.substringAfterLast('/') ?: ""
            var listedLabel: String? = null

            val isListed = kind != null && visible.width >= minimumVisibleSide && visible.height >= minimumVisibleSide &&
                (rawLabel.isNotEmpty() || identifier.isNotEmpty())
            if (isListed) {
                val enclosing = ancestors.filter { it.listedLabel != null && it.bounds.contains(visible) }
                var add = true
                if (kind == "Image" && enclosing.isNotEmpty()) add = false
                if (kind == "StaticText" && rawLabel.isNotEmpty() &&
                    enclosing.any { says(rawLabel, it.listedLabel ?: "") }
                ) {
                    add = false
                }
                if (add && listed.any { it.label == rawLabel && it.x == visible.x && it.y == visible.y && it.width == visible.width && it.height == visible.height }) {
                    add = false
                }
                if (add) {
                    listed += ScreenElement(
                        index = listed.size + 1,
                        kind = kind!!,
                        label = rawLabel,
                        identifier = identifier,
                        x = visible.x,
                        y = visible.y,
                        width = visible.width,
                        height = visible.height,
                    )
                    listedLabel = rawLabel
                }
            }
            ancestors += Ancestor(depth, visible, listedLabel)
        } catch (stale: IllegalStateException) {
            return
        }

        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            walk(child, depth + 1, screenWidth, screenHeight, density, listed, ancestors)
        }
    }

    /**
     * The text inside a clickable container, joined with commas: Android's settings rows are a
     * clickable LinearLayout holding a title and a summary, and the model needs the row, not the
     * two pieces of text.
     */
    private fun aggregateLabel(node: AccessibilityNodeInfo): String {
        val parts = mutableListOf<String>()
        fun collect(current: AccessibilityNodeInfo, depth: Int) {
            if (parts.size >= 4) return
            val text = current.text?.toString()?.takeIf { it.isNotBlank() }
                ?: current.contentDescription?.toString()?.takeIf { it.isNotBlank() }
            if (text != null) {
                val line = oneLine(text)
                if (line.isNotEmpty() && !parts.contains(line)) parts += line
            }
            if (depth < 2) for (index in 0 until current.childCount) {
                val child = current.getChild(index) ?: continue
                // A child that is itself a control is its own element: folding it into the row
                // would invent a button that presses three things.
                if (child.isClickable) continue
                collect(child, depth + 1)
            }
        }
        collect(node, 0)
        return parts.joinToString(", ")
    }

    /** The kind a model sees, or null for a container that is not worth listing. */
    private fun kindOf(node: AccessibilityNodeInfo): String? {
        val className = node.className?.toString() ?: return null
        val editable = node.isEditable
        return when {
            className.endsWith("EditText") ->
                if (node.isPassword) "SecureTextField" else "TextField"
            className.endsWith("AutoCompleteTextView") -> "TextField"
            className.endsWith("Button") || className.endsWith("ImageButton") -> "Button"
            className.endsWith("CheckBox") -> "CheckBox"
            className.endsWith("RadioButton") -> "RadioButton"
            className.endsWith("Switch") || className.endsWith("ToggleButton") -> "Switch"
            className.endsWith("SeekBar") || className.endsWith("ProgressBar") && node.isClickable -> "Slider"
            className.endsWith("Spinner") -> "PopUpButton"
            className.endsWith("TabWidget") -> null
            className.endsWith("TextView") || className.endsWith("TextClock") ->
                if (node.isClickable) "Button" else "StaticText"
            className.endsWith("ImageView") || className.endsWith("ImageButton") ->
                if (node.isClickable) "Button" else "Image"
            editable -> "TextField"
            node.isClickable && (node.contentDescription != null || node.text != null) -> "Button"
            else -> null
        }
    }

    /** The label shown to the model, with a field's contents folded in where they carry content. */
    private fun labelOf(node: AccessibilityNodeInfo): String {
        val text = node.text?.toString()?.takeIf { it.isNotEmpty() }
        val description = node.contentDescription?.toString()?.takeIf { it.isNotEmpty() }
        val hint = if (android.os.Build.VERSION.SDK_INT >= 26) {
            node.hintText?.toString()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        return when {
            node.isEditable && text != null && description != null -> "$description ($text)"
            node.isEditable -> text ?: description ?: hint ?: ""
            node.isCheckable && description != null -> "$description (${if (node.isChecked) "on" else "off"})"
            description != null && text != null && description != text -> "$description ($text)"
            text != null -> text
            description != null -> description
            hint != null -> hint
            else -> ""
        }
    }

    /** Whether `text` is all of `label` or a run of its comma-separated parts. */
    private fun says(text: String, label: String): Boolean {
        // Case is not meaning here: a control's description is often "Alarm" while the text inside
        // it reads "ALARM", and listing both tells the model there are two things.
        val lowerText = text.lowercase()
        val lowerLabel = label.lowercase()
        return lowerText == lowerLabel || lowerLabel.startsWith("$lowerText, ") ||
            lowerLabel.endsWith(", $lowerText") || lowerLabel.contains(", $lowerText, ")
    }

    private fun oneLine(text: String): String {
        if (!text.contains('\n')) return text
        return text.split('\n').map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")
    }
}
