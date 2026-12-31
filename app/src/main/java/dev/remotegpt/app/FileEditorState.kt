package dev.remotegpt.app

import dev.remotegpt.client.HostProfile
import dev.remotegpt.client.RemoteFile
import dev.remotegpt.client.TextFile

// Request identity matters even when the user opens the same path twice.
class DirectoryRequest internal constructor(val project: String, val path: String?)
class EditorRequest internal constructor(
    val path: String, val original: TextFile?, val text: String,
    val saving: Boolean, val overwrite: Boolean = false,
)

internal val HostWorkspace.loadingFiles get() = directoryRequest != null
internal val HostWorkspace.dirtyEditor get() = editor != null && editor.text != editorText
internal val HostWorkspace.canChangeFileTarget get() = !restoringEditor && !dirtyEditor && editorRequest?.saving != true

internal fun HostProfile.sameFileTarget(other: HostProfile): Boolean {
    fun HostProfile.route() = (jumps + endpoint).map { Triple(it.host, it.port, it.username) }
    return route() == other.route()
}

internal fun HostWorkspace.resetFileTarget(): HostWorkspace {
    check(canChangeFileTarget)
    return copy(directoryRequest = null, filePath = selectedProject.orEmpty(), files = emptyList(),
        projectFiles = emptyMap(), projectThreads = emptyMap(), editorRequest = null, editor = null, editorText = "", fileConflict = false)
}

internal fun HostWorkspace.beginListing(request: DirectoryRequest) = copy(
    directoryRequest = request,
    // Navigating away while a file is opening must not pop up the old file later.
    editorRequest = editorRequest.takeIf { editor != null },
)

internal fun HostWorkspace.listed(request: DirectoryRequest, path: String, entries: List<RemoteFile>): HostWorkspace {
    if (directoryRequest !== request || selectedProject != request.project) return this
    return copy(filePath = path, files = entries, directoryRequest = null,
        projectFiles = projectFiles + (request.project to ProjectFiles(path, entries)))
}

internal fun HostWorkspace.openRequest(path: String, reload: Boolean = false): EditorRequest? {
    if (restoringEditor || editorRequest?.saving == true) return null
    if (reload) {
        if (!fileConflict || editor?.path != path || editorRequest != null) return null
    } else if (editor != null) return null
    return EditorRequest(path, editor, editorText, saving = false)
}

internal fun HostWorkspace.saveRequest(overwrite: Boolean): EditorRequest? {
    val file = editor ?: return null
    if (restoringEditor || editorRequest != null || !dirtyEditor || overwrite != fileConflict) return null
    return EditorRequest(file.path, file, editorText, saving = true, overwrite = overwrite)
}

internal fun HostWorkspace.startEditorRequest(request: EditorRequest) =
    copy(editorRequest = request, fileConflict = false)

internal fun HostWorkspace.finishedEditorRequest(request: EditorRequest, result: TextFile? = null, conflict: Boolean = false): HostWorkspace {
    if (editorRequest !== request || editor !== request.original) return this
    val ready = copy(editorRequest = null, fileConflict = conflict)
    if (result == null) return ready
    // A successful save advances the base version. Preserve edits typed during the remote write.
    // A late reload must never replace newer text, even when the path has not changed.
    if (editorText != request.text) return if (request.saving) ready.copy(editor = result) else ready
    return ready.copy(editor = result, editorText = result.text)
}
