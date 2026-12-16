package works.merc.keryx.app.platform

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext
import java.awt.Dialog
import java.awt.FileDialog
import java.awt.Frame
import java.awt.KeyboardFocusManager
import java.awt.Window
import java.io.File
import javax.swing.JFileChooser
import javax.swing.JOptionPane
import javax.swing.filechooser.FileNameExtensionFilter

/**
 * The native widgets backing one [FilePicker] call, hiding which toolkit drew them. Two exist
 * because no single one works everywhere: see [AwtFilePickerBackend] and [SwingFilePickerBackend].
 * Every method is blocking and must be called on the EDT.
 */
internal interface FilePickerBackend {
    /**
     * Opens a file selection dialog.
     *
     * @param request The open-file request containing the dialog title and extension filters.
     * @param owner The window that owns the dialog, or `null` for no owner.
     * @return The absolute path of the selected file, or `null` if selection is canceled.
     */
    fun pickOpen(request: OpenFileRequest, owner: Window?): String?

    /**
     * Displays a save-file dialog.
     *
     * @param request The save dialog configuration.
     * @param owner The window that owns the dialog, or `null` for no owner.
     * @return The selected absolute file path, or `null` if no file is selected.
     */
    fun pickSave(request: SaveFileRequest, owner: Window?): String?
}

/**
 * `java.awt.FileDialog` backend, used on macOS and Windows where AWT maps it onto the real native
 * panel (`NSSavePanel` / `GetOpenFileName`), including native overwrite prompting — so
 * [SaveFileRequest]'s `overwrite*` fields are unused here, and [OpenFileRequest.filterLabel] has
 * no UI to attach to (AWT's filter callback has no description slot).
 */
internal object AwtFilePickerBackend : FilePickerBackend {
    /**
     * Creates a file dialog with the specified owner, title, and mode.
     *
     * @param owner The window that owns the dialog, or `null` for no owner.
     * @param title The dialog title.
     * @param mode The dialog mode, such as open or save.
     * @return The configured file dialog.
     */
    private fun newFileDialog(owner: Window?, title: String, mode: Int): FileDialog = when (owner) {
        is Frame -> FileDialog(owner, title, mode)
        is Dialog -> FileDialog(owner, title, mode)
        else -> FileDialog(null as Frame?, title, mode)
    }

    /**
     * Opens a file-selection dialog and retrieves the selected file path.
     *
     * @param request The dialog title and optional filename extensions to display.
     * @param owner The window that owns the dialog, or `null` for no owner.
     * @return The selected file's absolute path, or `null` if no file is selected.
     */
    override fun pickOpen(request: OpenFileRequest, owner: Window?): String? {
        val dialog = newFileDialog(owner, request.title, FileDialog.LOAD)
        if (request.extensions.isNotEmpty()) {
            // Already a no-op on Windows (WFileDialogPeer ignores FilenameFilter) — pre-existing,
            // not a regression from this change.
            dialog.setFilenameFilter { _, name -> hasAnyExtension(name, request.extensions) }
        }
        dialog.isVisible = true
        return dialog.pickedPath()
    }

    /**
     * Opens a native save dialog and returns the selected file path.
     *
     * @param request The save dialog title and default filename.
     * @param owner The window that owns the dialog, or `null` for no owner.
     * @return The absolute path of the selected file, or `null` if no file was selected.
     */
    override fun pickSave(request: SaveFileRequest, owner: Window?): String? {
        val dialog = newFileDialog(owner, request.title, FileDialog.SAVE)
        dialog.file = request.defaultName
        dialog.isVisible = true
        return dialog.pickedPath()
    }
}

/**
 * `javax.swing.JFileChooser` backend, used on Linux. AWT's `FileDialog` there routes through
 * `sun.awt.X11.GtkFileDialogPeer`, whose native GTK callbacks dereference a NULL `JNU_GetEnv`
 * result once WebKitGTK (the article reader's WebView) is a second GTK consumer sharing the
 * process's default `GMainContext` — a JVM-crashing SIGSEGV in `libawt_xawt.so` (see "Native file
 * dialogs" in `docs/app-architecture.md`). `JFileChooser` is pure Swing on every Look & Feel, including the
 * FlatLaf-failed system-L&F fallback (`GTKLookAndFeel`'s `GTKFileChooserUI` is itself pure Swing),
 * so it never reaches that native code, and it picks up FlatLaf like the rest of this app's Linux UI.
 */
internal object SwingFilePickerBackend : FilePickerBackend {
    /**
     * Opens a file selection dialog for the specified request.
     *
     * @param request The dialog title and optional filename extensions.
     * @param owner The window that owns the dialog.
     * @return The selected file's absolute path, or `null` if no file is selected.
     */
    override fun pickOpen(request: OpenFileRequest, owner: Window?): String? {
        val chooser = JFileChooser().apply {
            dialogTitle = request.title
            fileSelectionMode = JFileChooser.FILES_ONLY
            isMultiSelectionEnabled = false
            if (request.extensions.isNotEmpty()) {
                // FileNameExtensionFilter (not a hand-rolled FileFilter): it also accepts
                // directories, without which the chooser could not be navigated at all.
                val filter = FileNameExtensionFilter(request.filterLabel, *request.extensions.toTypedArray())
                addChoosableFileFilter(filter)
                fileFilter = filter
                // "All files" stays available too: a hand-renamed export must still be importable.
            }
        }
        return if (chooser.showOpenDialog(owner) == JFileChooser.APPROVE_OPTION) {
            chooser.selectedFile?.absolutePath
        } else {
            null
        }
    }

    /**
     * Opens a save dialog and resolves the selected file path.
     *
     * @param request The save request containing the dialog title and default filename.
     * @param owner The window that owns the dialog, if available.
     * @return The selected file path, or `null` if the dialog is cancelled.
     */
    override fun pickSave(request: SaveFileRequest, owner: Window?): String? {
        val chooser = JFileChooser().apply {
            dialogTitle = request.title
            fileSelectionMode = JFileChooser.FILES_ONLY
            selectedFile = File(currentDirectory, request.defaultName)
        }
        while (true) {
            if (chooser.showSaveDialog(owner) != JFileChooser.APPROVE_OPTION) return null
            val resolved = resolveSavePath(
                path = chooser.selectedFile.absolutePath,
                exists = { File(it).exists() },
                confirmOverwrite = { confirmOverwrite(owner, request) },
            )
            if (resolved != null) return resolved
            // Overwrite declined: loop back to the chooser rather than cancelling the export.
        }
    }

    /**
     * Prompts the user to confirm replacing an existing file.
     *
     * @param owner The window that owns the confirmation dialog.
     * @param request The save request containing the dialog text and button labels.
     * @return `true` if the user confirms replacement, `false` otherwise.
     */
    private fun confirmOverwrite(owner: Window?, request: SaveFileRequest): Boolean {
        // Explicit option labels rather than YES_NO_OPTION: that constant's button text comes from
        // Swing's own locale bundles, which need jdk.localedata for ja in a jlinked runtime (see
        // the module list in build.gradle.kts) — explicit labels sidestep that entirely.
        val options = arrayOf(request.overwriteReplaceLabel, request.overwriteCancelLabel)
        val choice = JOptionPane.showOptionDialog(
            owner,
            request.overwriteMessage,
            request.overwriteTitle,
            JOptionPane.DEFAULT_OPTION,
            JOptionPane.WARNING_MESSAGE,
            null,
            options,
            options[OVERWRITE_CANCEL_OPTION],
        )
        return choice == OVERWRITE_REPLACE_OPTION
    }
}

/**
 * Determines whether a filename ends with one of the specified extensions.
 *
 * @param name The filename to check.
 * @param extensions The file extensions to match, without leading periods.
 * @return `true` if the filename matches an extension, `false` otherwise.
 */
internal fun hasAnyExtension(name: String, extensions: List<String>): Boolean =
    extensions.any { name.endsWith(".$it", ignoreCase = true) }

/**
 * Resolves a selected save path, requesting confirmation before replacing an existing file.
 *
 * @param path The selected save path.
 * @param exists Determines whether the path already exists.
 * @param confirmOverwrite Confirms replacement of an existing file.
 * @return The selected path, or `null` if overwrite is declined.
 */
internal fun resolveSavePath(path: String, exists: (String) -> Boolean, confirmOverwrite: () -> Boolean): String? =
    if (!exists(path) || confirmOverwrite()) path else null

/** The absolute path the user picked in this (already closed) dialog, or `null` if it was cancelled. */
private fun FileDialog.pickedPath(): String? {
    val dir = directory
    val file = file
    return if (dir != null && file != null) File(dir, file).absolutePath else null
}

/** Builds the backend appropriate to the current platform. */
internal fun defaultFilePickerBackend(linux: Boolean = isLinux): FilePickerBackend =
    if (linux) SwingFilePickerBackend else AwtFilePickerBackend

/**
 * The window a native dialog should be owned by: the active (focused) top-level window, falling
 * back to any showing frame, falling back to null (AWT's shared hidden frame).
 */
internal fun <W> chooseDialogOwner(active: W?, showingFrames: List<W>): W? = active ?: showingFrames.firstOrNull()

/**
 * Resolves the window to use as the owner for a file picker dialog.
 *
 * KeyboardFocusManager is EDT-affine (see AppMenuBarHost.kt's own use of it), so this is only ever
 * called from inside the `Dispatchers.Swing` blocks below.
 *
 * @return The active window, the first visible frame, or `null` when no suitable owner exists.
 */
private fun resolveDialogOwner(): Window? = chooseDialogOwner(
    KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow,
    Frame.getFrames().filter { it.isShowing },
)

/**
 * The desktop [PickedFile]: every backend above resolves to an absolute filesystem path, so reading
 * and writing is plain [FileIO]. The path stays inside this class — callers only ever see the
 * [PickedFile] contract, which an Android target can satisfy with a `content://` Uri instead.
 */
internal class PathPickedFile(private val path: String) : PickedFile {
    /**
     * Reads the file at this location as text.
     *
     * @return The file's contents, or `null` if it could not be read.
     */
    override suspend fun readText(): String? = FileIO.readText(path)

    /**
     * Writes text to the file at this location, replacing any existing contents.
     *
     * @param text The text to write.
     */
    override suspend fun writeText(text: String) = FileIO.writeText(path, text)
}

/** The overwrite confirmation's option indices, in the order its `options` array lists them. */
private const val OVERWRITE_REPLACE_OPTION = 0
private const val OVERWRITE_CANCEL_OPTION = 1

actual object FilePicker {
    /**
     * Opens a file selection dialog using the requested title and extension filters.
     *
     * @param request The open-file dialog configuration.
     * @return A handle to the selected file, or `null` if the dialog is canceled.
     */
    actual suspend fun pickOpenFile(request: OpenFileRequest): PickedFile? =
        withContext(Dispatchers.Swing) { defaultFilePickerBackend().pickOpen(request, resolveDialogOwner()) }
            ?.let(::PathPickedFile)

    /**
     * Opens a save-file dialog and returns a handle to the selected file.
     *
     * @param request The save-file request containing the dialog title and default filename.
     * @return A handle to the selected file, or `null` if selection is canceled.
     */
    actual suspend fun pickSaveFile(request: SaveFileRequest): PickedFile? =
        withContext(Dispatchers.Swing) { defaultFilePickerBackend().pickSave(request, resolveDialogOwner()) }
            ?.let(::PathPickedFile)
}
