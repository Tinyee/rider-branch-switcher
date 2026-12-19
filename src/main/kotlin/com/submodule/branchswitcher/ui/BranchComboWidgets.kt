package com.submodule.branchswitcher.ui

import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import javax.swing.DefaultComboBoxModel
import javax.swing.JComboBox
import javax.swing.JTextField
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/**
 * Creates an editable branch-name combo with real-time filtering.
 * The full branch list is stored through [setComboOfferedBranches] and read through
 * [comboOfferedBranches]; typing filters the popup case-insensitively while preserving
 * caret position.
 */
fun makeBranchCombo(onDirty: () -> Unit): JComboBox<String> {
    val combo = JComboBox<String>()
    combo.isEditable = true
    combo.prototypeDisplayValue = "x".repeat(28)
    combo.addItemListener {
        val branch = combo.selectedItem?.toString()
        combo.toolTipText = branch
        onDirty()
    }
    val editor = combo.editor.editorComponent as? JTextField
    editor?.document?.addDocumentListener(
        object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = editorChanged()
            override fun removeUpdate(e: DocumentEvent) = editorChanged()
            override fun changedUpdate(e: DocumentEvent) = editorChanged()

            private fun editorChanged() {
                editor.toolTipText = editor.text
                combo.toolTipText = editor.text
                onDirty()
            }
        }
    )
    editor?.addKeyListener(object : KeyAdapter() {
        override fun keyReleased(e: KeyEvent) {
            when (e.keyCode) {
                KeyEvent.VK_UP, KeyEvent.VK_DOWN, KeyEvent.VK_ENTER,
                KeyEvent.VK_ESCAPE, KeyEvent.VK_LEFT, KeyEvent.VK_RIGHT,
                KeyEvent.VK_TAB, KeyEvent.VK_SHIFT, KeyEvent.VK_CONTROL,
                KeyEvent.VK_ALT, KeyEvent.VK_META -> return
            }
            filterBranchPopup(combo, editor)
        }
    })
    return combo
}

/**
 * Filters the combo popup to branches containing [editor.text] (case-insensitive).
 * Skips rebuild if the filtered list is identical to the current model.
 * Restores caret position after model swap.
 */
fun filterBranchPopup(combo: JComboBox<String>, editor: JTextField) {
    // Nothing loaded and an empty offer are different states: the first means "this combo has
    // no list yet", the second means "the list is genuinely empty". Both leave the popup alone,
    // so this reads as one guard.
    val all = comboOfferedBranches(combo)
    if (all.isEmpty()) return
    val text = editor.text ?: ""
    val caret = editor.caretPosition
    val filtered = if (text.isBlank()) all
                   else all.filter { it.contains(text, ignoreCase = true) }
    if (filtered.isEmpty()) {
        combo.isPopupVisible = false
        return
    }
    val same = combo.itemCount == filtered.size &&
        (0 until combo.itemCount).all { combo.getItemAt(it) == filtered[it] }
    if (!same) {
        val model = DefaultComboBoxModel(filtered.toTypedArray())
        model.selectedItem = text
        combo.model = model
        editor.text = text
        editor.caretPosition = minOf(caret, text.length)
    }
    if (combo.isShowing && editor.isFocusOwner) {
        combo.isPopupVisible = true
    }
}
