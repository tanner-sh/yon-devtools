package com.tanner.langsearch

import com.intellij.openapi.actionSystem.AnActionEvent
import com.tanner.abs.AbstractAnAction
import com.tanner.logwatcher.LogWatcherToolWindowFactory

class LangSearchAction : AbstractAnAction() {

    override fun doAction(event: AnActionEvent) {
        val project = event.project
        if (project != null && !project.isDisposed) {
            LogWatcherToolWindowFactory.activateLangSearchTab(project)
        }
    }
}
