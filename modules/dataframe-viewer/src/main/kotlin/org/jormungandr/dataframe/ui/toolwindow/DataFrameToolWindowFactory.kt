package org.jormungandr.dataframe.ui.toolwindow

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.content.ContentFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.jormungandr.dataframe.model.DataFrame
import org.jormungandr.dataframe.service.DataFrameService
import org.jormungandr.dataframe.ui.DataFrameGridPanel
import java.awt.BorderLayout
import javax.swing.JPanel

class DataFrameToolWindowFactory : ToolWindowFactory, DumbAware {

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val rootPanel = JPanel(BorderLayout())
        val gridPanel = DataFrameGridPanel(DataFrame.empty("No Dataset Active"))
        rootPanel.add(gridPanel, BorderLayout.CENTER)

        val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
        val service = ApplicationManager.getApplication().getService(DataFrameService::class.java)
        service?.activeDataFrame?.value?.let { df ->
            gridPanel.dataFrame = df
        }
        if (service != null) {
            scope.launch {
                service.activeDataFrame.collectLatest { df ->
                    if (df != null && gridPanel.dataFrame !== df) {
                        gridPanel.dataFrame = df
                    }
                }
            }
        }

        val content = ContentFactory.getInstance().createContent(rootPanel, "Data Grid", false)
        content.setDisposer(Disposable {
            scope.cancel()
            gridPanel.dispose()
        })
        toolWindow.contentManager.addContent(content)
    }
}
