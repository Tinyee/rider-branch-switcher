package com.submodule.branchswitcher.ui

import javax.swing.JComboBox
import javax.swing.JTextField

/**
 * JComboBox client-property key storing the unfiltered branch list behind the filtered popup.
 * Private because [comboOfferedBranches] and [setComboOfferedBranches] are the interface: a
 * caller asking what a combo offers should not have to know where the answer is kept, and the
 * key being a `String` meant every reader cast the value back itself.
 */
private const val KEY_ALL_BRANCHES = "submodule.branchswitcher.allBranches"
private const val KEY_BRANCH_LOAD_SEED = "submodule.branchswitcher.branchLoadSeed"

/**
 * The branches this combo offers, in the order the popup presents them — the full list the
 * load or refresh installed, before the popup's type-to-filter narrows what is shown.
 *
 * Empty when nothing has been loaded, which is the honest answer: a combo that has never
 * loaded offers nothing, and [LOADING_BRANCH] is a placeholder rather than a branch.
 */
internal fun comboOfferedBranches(combo: JComboBox<String>): List<String> =
    @Suppress("UNCHECKED_CAST")
    (combo.getClientProperty(KEY_ALL_BRANCHES) as? List<String>) ?: emptyList()

/** Installs [branches] as what [combo] offers. The one place the storage is written. */
internal fun setComboOfferedBranches(combo: JComboBox<String>, branches: List<String>) {
    combo.putClientProperty(KEY_ALL_BRANCHES, branches)
}

/**
 * The branch a combo currently stands for. A combo being loaded shows the literal
 * [LOADING_BRANCH] placeholder instead of its selection, so the value the load displaced is
 * remembered in [KEY_BRANCH_LOAD_SEED] and read back here. Without this, a draft read while a
 * load is in flight (a collapse cancels every load, leaving the placeholder behind) would
 * capture the placeholder as a branch name or, worse, let a re-expand write it into the preset.
 *
 * An editable combo's [JComboBox.getSelectedItem] only catches up with the field when the edit
 * is committed (Enter, or focus moving away), so a cleared branch would read as unchanged until
 * the user happened to click elsewhere — the editor would call a draft valid while the field
 * showed it empty, and enable switch on it. The editor's live text is therefore the answer
 * whenever the combo is editable and not mid-load; the placeholder state above is excluded
 * because there the editor holds "Loading...", not a branch.
 */
internal fun comboBranchSelection(combo: JComboBox<String>): String? {
    val selected = combo.selectedItem as? String
    if (selected == null || selected == LOADING_BRANCH) {
        return combo.getClientProperty(KEY_BRANCH_LOAD_SEED) as? String
    }
    val editor = if (combo.isEditable) combo.editor?.editorComponent as? JTextField else null
    return editor?.text ?: selected
}

/** Records the selection [displaced] by a load starting on [combo]. */
internal fun JComboBox<String>.seedLoadSelection(displaced: String) {
    putClientProperty(KEY_BRANCH_LOAD_SEED, displaced)
}

/** Drops the load seed once the combo carries a real selection again. */
internal fun JComboBox<String>.clearLoadSelectionSeed() {
    putClientProperty(KEY_BRANCH_LOAD_SEED, null)
}
