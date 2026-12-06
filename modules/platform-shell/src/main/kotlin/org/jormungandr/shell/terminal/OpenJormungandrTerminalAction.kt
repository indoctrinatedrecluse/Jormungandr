/*
 * Copyright (c) 2025-2026 indoctrinatedrecluse
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.jormungandr.shell.terminal

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.wm.ToolWindowManager
import org.jormungandr.shell.icon.JormungandrIcons
import java.io.File

/**
 * Action opening the integrated terminal pre-configured with the active Python virtualenv and uv hook.
 */
class OpenJormungandrTerminalAction : AnAction(
    "Jörmungandr Terminal (Python / uv Activated)",
    "Open the integrated terminal with automatic virtual environment activation and Jörmungandr shell branding",
    JormungandrIcons.APP_ICON
) {

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val toolWindowManager = ToolWindowManager.getInstance(project)
        val terminalWindow = toolWindowManager.getToolWindow("Terminal")
        val basePath = project.basePath
        val venvDir = basePath?.let { detectVirtualEnvPath(File(it)) }
        terminalWindow?.activate {
            if (venvDir != null && basePath != null) {
                runCatching {
                    val managerClass = Class.forName("org.jetbrains.plugins.terminal.TerminalToolWindowManager")
                    val getInstance = managerClass.getMethod("getInstance", com.intellij.openapi.project.Project::class.java)
                    val termManager = getInstance.invoke(null, project)
                    val createShellWidget = managerClass.getMethod(
                        "createShellWidget",
                        String::class.java,
                        String::class.java,
                        Boolean::class.javaPrimitiveType,
                        Boolean::class.javaPrimitiveType
                    )
                    val widget = createShellWidget.invoke(termManager, basePath, "Jörmungandr (${venvDir.name})", true, true)
                    val isWin = System.getProperty("os.name").lowercase().contains("win")
                    val activateCmd = if (isWin) {
                        "& \"${File(venvDir, "Scripts/Activate.ps1").absolutePath}\""
                    } else {
                        "source \"${File(venvDir, "bin/activate").absolutePath}\""
                    }
                    widget.javaClass.getMethod("sendCommandToExecute", String::class.java).invoke(widget, activateCmd)
                }
            }
        }
    }

    companion object {
        fun detectVirtualEnvPath(baseDir: File): File? {
            val candidates = listOf(
                File(baseDir, ".venv"),
                File(baseDir, "venv"),
                File(baseDir, "env")
            )
            return candidates.firstOrNull { it.exists() && it.isDirectory }
        }
    }
}
