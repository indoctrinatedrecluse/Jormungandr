package org.jormungandr.jupyter.actions

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import org.jormungandr.jupyter.format.NotebookFormat
import org.jormungandr.jupyter.icon.JupyterIcons
import org.jormungandr.jupyter.model.NotebookModel

/**
 * Action to create a new interactive Jupyter Notebook (.ipynb) in the current directory.
 */
class NewNotebookAction : AnAction("Jupyter Notebook (.ipynb)", "Create a new interactive Jupyter notebook", JupyterIcons.NOTEBOOK_16) {

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val currentDir = e.getData(CommonDataKeys.VIRTUAL_FILE)?.let {
            if (it.isDirectory) it else it.parent
        } ?: project.basePath?.let { LocalFileSystem.getInstance().findFileByPath(it) } ?: return

        val rawInput = Messages.showInputDialog(
            project,
            "Enter notebook name:",
            "New Jupyter Notebook",
            Messages.getQuestionIcon(),
            "Untitled",
            null
        ) ?: return

        val trimmed = rawInput.trim()
        if (trimmed.isEmpty() || trimmed.any { it in "/\\:*?\"<>|" }) {
            Messages.showErrorDialog(project, "Invalid notebook filename.", "New Jupyter Notebook")
            return
        }

        val name = if (!trimmed.endsWith(".ipynb", ignoreCase = true)) "$trimmed.ipynb" else trimmed
        val existing = currentDir.findChild(name)
        if (existing != null) {
            Messages.showWarningDialog(project, "Notebook '$name' already exists; opening existing file.", "New Jupyter Notebook")
            FileEditorManager.getInstance(project).openFile(existing, true)
            return
        }

        val initialContent = NotebookFormat.writeNotebook(NotebookModel.createDefaultPythonNotebook())

        val newFile = ApplicationManager.getApplication().runWriteAction<com.intellij.openapi.vfs.VirtualFile> {
            val file = currentDir.createChildData(this, name)
            VfsUtil.saveText(file, initialContent)
            file
        }

        if (newFile != null) {
            FileEditorManager.getInstance(project).openFile(newFile, true)
        }
    }
}
