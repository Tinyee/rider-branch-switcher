package com.submodule.branchswitcher.ui

import com.intellij.ui.JBColor
import com.submodule.branchswitcher.Bundle
import com.submodule.branchswitcher.log.AppLogger
import com.submodule.branchswitcher.log.logFailure
import com.submodule.branchswitcher.model.Preset
import com.submodule.branchswitcher.switch.shortLabel
import java.awt.Component
import java.awt.Container
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.File
import java.nio.file.Path
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingUtilities

/** Explicit lifecycle of one submodule row's branch list. */
internal enum class BranchLoadState {
    /** No branch load has been started yet, or a cancelled load left the row unready. */
    NOT_LOADED,
    /** A load is in flight; the combo currently shows the placeholder. */
    LOADING,
    /** The load succeeded and its branch list was applied to the combo. */
    LOADED,
    /** The last load failed and the row needs another attempt. */
    FAILED,
}

/**
 * Manages submodule rows within a [PresetEditor]: build, add, remove, and state sync.
 * Extracted from PresetEditor to keep it focused.
 */
internal class SubmoduleRowManager(
    private val gitRoot: Path,
    private val branchLoads: BranchLoadCoordinator,
    private val body: JPanel,
    private val log: AppLogger,
    private val onDirty: () -> Unit,
    private val onSwitchOnly: (path: String, target: String) -> Unit = { _, _ -> },
    private val scheduleUi: ((() -> Unit) -> Unit) = edtSchedule,
    private val cache: RemoteBranchCache? = null,
) {
    /** One submodule row: path, branch combo, panel, and tracking state. */
    class SubRow(
        val path: String,
        val combo: JComboBox<String>,
        val panel: JPanel,
        var deleted: Boolean = false,
        var state: BranchLoadState = BranchLoadState.NOT_LOADED,
        val statusDot: JLabel,
    )

    val subRows = LinkedHashMap<String, SubRow>()
    private var loadedOnce = false
    private val pathUrls = mutableMapOf<String, String?>()

    /** Records each row path's registered submodule URL for `ls-remote` discovery. */
    fun setPathUrls(urls: Map<String, String?>) {
        val previous = pathUrls.toMap()
        pathUrls.clear()
        pathUrls.putAll(urls)
        // Self-heal: a row already loaded against a missing/stale URL re-runs discovery once
        // its URL becomes available or changes, so a first expand that raced the `.gitmodules`
        // resolution still ends up listing remote heads (selection is preserved).
        for ((path, url) in urls) {
            if (previous[path] == url) continue
            val row = subRows[path] ?: continue
            if (row.deleted || row.state == BranchLoadState.NOT_LOADED || row.state == BranchLoadState.FAILED) continue
            reloadRow(row)
        }
    }

    /** Called by [PresetEditor] when first expand occurs. */
    fun onFirstExpand() { loadedOnce = true }

    /** Creates and registers a submodule row UI + data. */
    fun buildSubRow(path: String, initialBranch: String): SubRow {
        val combo = makeBranchCombo(onDirty)
        combo.selectedItem = initialBranch
        val dot = JLabel("●").apply {
            font = font.deriveFont(8f)
            foreground = JBColor(0x9E9E9E, 0x757575)
        }
        val labelPanel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            isOpaque = false
            add(dot)
            add(Box.createHorizontalStrut(4))
            add(ShrinkableLabel(shortLabel(path)).apply {
                toolTipText = path
            })
        }
        val rowPanel = responsiveFormRow(labelPanel, combo)
        installContextMenu(rowPanel, path)
        val row = SubRow(path, combo, rowPanel, statusDot = dot)
        subRows[path] = row
        return row
    }

    private fun installContextMenu(rowPanel: JPanel, path: String) {
        val listener = object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                if (e.isPopupTrigger) showContextMenu(rowPanel, e, path)
            }

            override fun mouseReleased(e: MouseEvent) {
                if (e.isPopupTrigger) showContextMenu(rowPanel, e, path)
            }
        }
        addContextMenuListener(rowPanel, listener)
    }

    private fun addContextMenuListener(component: Component, listener: MouseAdapter) {
        component.addMouseListener(listener)
        if (component is Container) {
            component.components.forEach { addContextMenuListener(it, listener) }
        }
    }

    private fun removeRow(path: String) {
        val row = subRows[path] ?: return
        if (cancelComboBranchLoad(row.combo)) row.state = BranchLoadState.NOT_LOADED
        row.deleted = true
        row.panel.isVisible = false
        onDirty()
        body.revalidate()
        body.repaint()
    }

    /**
     * Shows a popup to add a new submodule from .gitmodules paths not yet in the preset.
     * The topology query runs in the background (never on the EDT) and the menu is
     * assembled on the UI thread once the paths are available.
     */
    fun showAddSubmoduleMenu(anchor: JButton, currentPreset: Preset) {
        branchLoads.discover(
            { client -> client.listSubmodulePaths(gitRoot.toFile()) },
        ) { result ->
            scheduleUi {
                // The Tool Window may have been disposed while the query ran; a popup
                // anchored to an orphaned component must not be shown.
                if (!anchor.isDisplayable) return@scheduleUi
                val all = result.getOrElse { error ->
                    // A topology discovery failure (e.g. unresolvable project root) must not
                    // crash the popup action; route through logFailure so environment failures
                    // stay WARN while programming defects still surface as errors.
                    log.logFailure("cannot discover submodule paths", error)
                    return@scheduleUi
                }
                val current = subRows.values.filter { !it.deleted }.map { it.path }.toSet()
                val available = all.filter { it !in current }
                if (available.isEmpty()) {
                    log.debug(Bundle.msg("log.no.submodules.available", currentPreset.name))
                    return@scheduleUi
                }
                val popup = javax.swing.JPopupMenu()
                available.forEach { path ->
                    popup.add(javax.swing.JMenuItem(shortLabel(path)).apply {
                        toolTipText = path
                        addActionListener { addSubmoduleFromMenu(path) }
                    })
                }
                popup.show(anchor, 0, anchor.height)
            }
        }
    }

    /** Adds a submodule row for [path], reactivating deleted rows or creating new ones. */
    fun addSubmoduleFromMenu(path: String) {
        val existing = subRows[path]
        if (existing != null && existing.deleted) {
            existing.deleted = false
            existing.panel.isVisible = true
            if (loadedOnce &&
                (existing.state == BranchLoadState.NOT_LOADED || existing.state == BranchLoadState.FAILED)
            ) {
                loadComboBranches(existing.combo, gitRoot.resolve(path).toFile(),
                    comboBranchSelection(existing.combo).orEmpty(), row = existing, submodule = submoduleSource(path))
            }
            onDirty()
            body.revalidate()
            body.repaint()
            return
        }
        val row = buildSubRow(path, "")
        val actionsIndex = body.componentCount - 1
        body.add(row.panel, actionsIndex)
        val dir = gitRoot.resolve(path).toFile()
        loadComboBranches(
            combo = row.combo,
            dir = dir,
            current = "",
            discoverCurrent = dir.exists(),
            loadChoices = loadedOnce,
            row = row,
            submodule = submoduleSource(path),
        )
        body.revalidate()
        body.repaint()
    }

    /** Syncs subRows to match [preset]'s submodule map. Restores rows and adds new ones. */
    fun applyPresetToUI(preset: Preset) {
        val removedPaths = mutableListOf<String>()
        subRows.values.forEach { row ->
            if (preset.submodules.containsKey(row.path)) {
                row.deleted = false
                row.panel.isVisible = true
                // Restoring the saved branch also retires any seed a cancelled load left behind.
                row.combo.selectedItem = preset.submodules[row.path]
                row.combo.clearLoadSelectionSeed()
            } else {
                removedPaths += row.path
            }
        }
        removedPaths.forEach { path ->
            val row = subRows.remove(path) ?: return@forEach
            cancelComboBranchLoad(row.combo)
            body.remove(row.panel)
        }
        body.revalidate()
        body.repaint()
    }

    /** Removes deleted rows from [body] and [subRows]. */
    fun removeDeletedRows() {
        subRows.entries.removeAll { (_, row) ->
            if (row.deleted) {
                cancelComboBranchLoad(row.combo)
                body.remove(row.panel)
                true
            } else {
                false
            }
        }
    }

    /** Loads branch combos for all unloaded visible rows. Must be guarded by loadedOnce. */
    fun loadAllBranches(preset: Preset) {
        subRows.values.forEach { row ->
            if (row.deleted || row.state == BranchLoadState.LOADING || row.state == BranchLoadState.LOADED) {
                return@forEach
            }
            val dir = gitRoot.resolve(row.path).toFile()
            // [preset] is the caller's live draft ([PresetEditor.loadBranches] passes
            // buildEditedPreset()), so its branches already carry unsaved edits — reading the
            // combo here instead would let an empty combo shadow a real branch value.
            val branch = preset.submodules[row.path] ?: ""
            loadComboBranches(row.combo, dir, branch, row = row, submodule = submoduleSource(row.path))
        }
    }

    /**
     * Applies freshly listed branch unions (from the global refresh) directly to the matching
     * loaded rows — no fetch, no relist, and each row's current selection is preserved. Rows
     * not present in [branches] are left untouched. Returns how many rows were updated.
     */
    fun fillRows(branches: Map<String, List<String>>): Int {
        var updated = 0
        subRows.values.forEach { row ->
            if (row.deleted || row.state != BranchLoadState.LOADED) return@forEach
            val list = branches[row.path] ?: return@forEach
            // The state is the primary source of truth, but a load completion that could
            // not apply (for example a not-displayable combo) must still be left to its
            // own retry path instead of being force-enabled from the global refresh.
            if (!row.combo.isEnabled || row.combo.selectedItem == LOADING_BRANCH) return@forEach
            // Read through the placeholder-safe accessor so a branch the user typed but has not
            // committed yet is carried into the rebuilt model instead of being dropped for the
            // last committed value.
            val current = comboBranchSelection(row.combo).orEmpty()
            val merged = mergeBranchChoices(current, list)
            row.combo.model = DefaultComboBoxModel(merged.toTypedArray())
            row.combo.selectedItem = current
            setComboOfferedBranches(row.combo, merged)
            row.combo.isEnabled = true
            updated++
        }
        return updated
    }

    var loadingCount = 0
        internal set

    /** Asynchronously loads branch names into [combo]; a failed load resets [row]'s loaded state. */
    private fun loadComboBranches(
        combo: JComboBox<String>,
        dir: File,
        current: String,
        discoverCurrent: Boolean = false,
        loadChoices: Boolean = true,
        row: SubRow? = null,
        submodule: SubmoduleSource? = null,
    ) {
        loadComboBranches(
            combo,
            ComboBranchTarget(dir, current, discoverCurrent, loadChoices, submodule),
            branchLoads, log,
            onLoadStart = {
                loadingCount++
                if (row != null && loadChoices) row.state = BranchLoadState.LOADING
            },
            onLoadEnd = { succeeded, superseded ->
                loadingCount--
                if (row != null && !superseded) {
                    row.state = when {
                        !succeeded -> BranchLoadState.FAILED
                        loadChoices -> BranchLoadState.LOADED
                        else -> BranchLoadState.NOT_LOADED
                    }
                }
                onDirty()
            },
            scheduleUi = scheduleUi,
            cache = cache,
        )
    }

    /** Builds the discovery inputs for a submodule row, carrying its registered URL (if any). */
    private fun submoduleSource(path: String): SubmoduleSource =
        SubmoduleSource(gitRoot.toFile(), path, pathUrls[path])

    /** Re-runs discovery for an already-loaded row, preserving its current selection. */
    private fun reloadRow(row: SubRow) {
        val dir = gitRoot.resolve(row.path).toFile()
        val current = comboBranchSelection(row.combo).orEmpty()
        loadComboBranches(
            combo = row.combo,
            dir = dir,
            current = current,
            row = row,
            submodule = submoduleSource(row.path),
        )
    }

    /** True when any visible row is missing its loaded branch list (e.g. a failed load). */
    fun hasUnloadedRows(): Boolean = subRows.values.any {
        !it.deleted && (it.state == BranchLoadState.NOT_LOADED || it.state == BranchLoadState.FAILED)
    }

    /** Cancels branch discovery for rows that are no longer visible. */
    fun cancelBranchLoads(): Boolean {
        var cancelledAny = false
        subRows.values.forEach { row ->
            if (cancelComboBranchLoad(row.combo)) {
                row.state = BranchLoadState.NOT_LOADED
                cancelledAny = true
            }
        }
        return cancelledAny
    }

    private fun showContextMenu(rowPanel: JPanel, e: MouseEvent, path: String) {
        val popup = javax.swing.JPopupMenu()
        popup.add(javax.swing.JMenuItem(Bundle.msg("action.refresh.submodule")).apply {
            addActionListener { refreshSubmoduleRow(path) }
        })
        popup.addSeparator()
        popup.add(javax.swing.JMenuItem(Bundle.msg("action.remove.submodule")).apply {
            addActionListener { removeRow(path) }
        })
        popup.addSeparator()
        popup.add("${Bundle.msg("menu.switch.only")} ($path)").addActionListener {
            requestSwitchOnly(path)
        }
        popup.add(Bundle.msg("menu.open.explorer")).addActionListener {
            val dir = gitRoot.resolve(path).toFile()
            if (dir.exists()) java.awt.Desktop.getDesktop().open(dir)
        }
        val point = SwingUtilities.convertPoint(e.component, e.point, rowPanel)
        popup.show(rowPanel, point.x, point.y)
    }

    /**
     * Refreshes the branch combo for one submodule row: fetches when checked out, then
     * relists local branches and unions fresh `ls-remote` heads. An uninitialized submodule
     * (no local `.git`) lists its remote branches without fetching.
     */
    fun refreshSubmoduleRow(path: String) {
        val row = subRows[path] ?: return
        if (row.deleted) return
        refreshRowBranches(row, comboBranchSelection(row.combo).orEmpty(), submoduleSource(path))
    }

    private fun refreshRowBranches(row: SubRow, current: String, submodule: SubmoduleSource) {
        cancelComboBranchLoad(row.combo)
        refreshComboBranches(
            combo = row.combo,
            dir = gitRoot.resolve(row.path).toFile(),
            current = current,
            branchLoads = branchLoads,
            log = log,
            onLoadStart = {
                loadingCount++
                row.state = BranchLoadState.LOADING
            },
            onLoadEnd = { succeeded, superseded ->
                loadingCount--
                if (!superseded) {
                    row.state = if (succeeded) BranchLoadState.LOADED else BranchLoadState.FAILED
                }
                onDirty()
            },
            scheduleUi = scheduleUi,
            submodule = submodule,
            cache = cache,
        )
    }

    internal fun requestSwitchOnly(path: String) {
        val row = subRows[path] ?: return
        val target = comboBranchSelection(row.combo)?.trim().orEmpty()
        if (target.isEmpty()) {
            log.warn("[switch] $path: target branch is empty")
            return
        }
        onSwitchOnly(path, target)
    }
}
