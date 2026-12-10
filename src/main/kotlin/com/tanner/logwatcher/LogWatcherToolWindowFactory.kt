package com.tanner.logwatcher

import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory

class LogWatcherToolWindowFactory : ToolWindowFactory, DumbAware {

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        UapToolWindowContentBuilder.populate(project, toolWindow)
    }

    companion object {

        const val TOOL_WINDOW_ID: String = UapToolWindowContentBuilder.TOOL_WINDOW_ID

        @JvmStatic
        fun activateLangSearchTab(project: Project?) {
            UapToolWindowContentBuilder.activateLangSearchTab(project)
        }
    }
}
