package dev.remotegpt.app

import dev.remotegpt.client.HostProfile
import dev.remotegpt.client.SshEndpoint
import dev.remotegpt.client.TextFile
import org.junit.Assert.*
import org.junit.Test

class FileEditorStateTest {
    private val file = TextFile("/project/log", "initial", "v1")
    private val edited = HostWorkspace(editor = file, editorText = "first")

    @Test fun oldOpenCannotReplaceNewDraftEvenWhenPathIsTheSame() {
        val start = HostWorkspace()
        val old = start.openRequest(file.path)!!
        val busy = start.startEditorRequest(old)
        val latest = busy.openRequest(file.path)!!
        val opened = busy.startEditorRequest(latest).finishedEditorRequest(latest, file)
        val typed = opened.copy(editorText = "my edits")
        assertSame(typed, typed.finishedEditorRequest(old, file.copy(text = "stale")))
        assertNull(typed.openRequest("/other"))
        assertNull(typed.openRequest(file.path, reload = true))
    }

    @Test fun navigatingAwayInvalidatesFileReadAndLateDirectoryResult() {
        val original = HostWorkspace(selectedProject = "/work")
        val opening = original.startEditorRequest(original.openRequest(file.path)!!)
        val old = DirectoryRequest("/work", "a")
        val next = DirectoryRequest("/work", "b")
        val current = opening.beginListing(old).beginListing(next)
        assertNull(current.editorRequest)
        assertSame(current, current.listed(old, "a", emptyList()))
        assertTrue(current.loadingFiles)
        val ready = current.listed(next, "b", emptyList())
        assertFalse(ready.loadingFiles)
        assertSame(ready, ready.listed(old, "a", emptyList()))
        assertEquals("b", ready.projectFiles["/work"]?.path)
    }

    @Test fun repeatedSaveIsRejectedAndTypingDuringSaveRemainsDirtyWithNewBase() {
        val request = edited.saveRequest(false)!!
        val saving = edited.startEditorRequest(request)
        assertNull(saving.saveRequest(false))
        assertNull(saving.saveRequest(true))
        assertNull(saving.openRequest(file.path))
        val saved = TextFile(file.path, request.text, "v2")
        val result = saving.copy(editorText = "second").finishedEditorRequest(request, saved)
        assertEquals("second", result.editorText)
        assertTrue(result.dirtyEditor)
        assertEquals("v2", result.saveRequest(false)!!.original?.sha256)
        assertFalse(saving.finishedEditorRequest(request, saved).dirtyEditor)
        assertNull(result.saveRequest(true))
    }

    @Test fun onlyCurrentConflictAuthorizesOverwriteAndFailedReloadRetainsLocalEdits() {
        val save = edited.saveRequest(false)!!
        val conflict = edited.startEditorRequest(save).finishedEditorRequest(save, conflict = true)
        assertTrue(conflict.fileConflict)
        assertNull(conflict.saveRequest(false))
        assertNull(conflict.openRequest("/other", reload = true))
        val overwrite = conflict.saveRequest(true)!!
        val saving = conflict.startEditorRequest(overwrite)
        assertFalse(saving.fileConflict)
        assertNull(saving.saveRequest(true))
        assertSame(saving, saving.finishedEditorRequest(save, conflict = true))
        val reload = conflict.openRequest(file.path, reload = true)!!
        val reading = conflict.startEditorRequest(reload)
        assertEquals(edited, reading.finishedEditorRequest(reload))
        val changed = reading.copy(editorText = "new")
        assertEquals("new", changed.finishedEditorRequest(reload, file.copy(text = "remote")).editorText)
        val updated = reading.finishedEditorRequest(reload, file.copy(text = "remote"))
        assertEquals("remote", updated.editorText)
        assertFalse(updated.dirtyEditor)
    }

    @Test fun routingChangeProtectsDirtyDraftAndClearsCleanFileState() {
        val endpoint = SshEndpoint("example.invalid", 22, "reader", credentialId = "")
        val host = HostProfile(id = "example", name = "label", endpoint = endpoint)
        assertTrue(host.sameFileTarget(host.copy(name = "renamed", codexPath = "other")))
        assertFalse(host.sameFileTarget(host.copy(endpoint = endpoint.copy(username = "another"))))
        assertFalse(host.sameFileTarget(host.copy(endpoint = endpoint.copy(port = 2200))))
        assertFalse(host.sameFileTarget(host.copy(jumps = listOf(endpoint.copy(host = "jump.invalid")))))
        assertFalse(edited.canChangeFileTarget)
        assertFalse(HostWorkspace(restoringEditor = true).canChangeFileTarget)
        assertFalse(edited.startEditorRequest(edited.saveRequest(false)!!).copy(editorText = file.text).canChangeFileTarget)
        val clean = edited.copy(editorText = file.text, projectFiles = mapOf("/p" to ProjectFiles("old")))
        assertTrue(clean.canChangeFileTarget)
        assertNull(clean.resetFileTarget().editor)
        assertTrue(clean.resetFileTarget().projectFiles.isEmpty())
    }
}
