package com.tanner.base

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.LangDataKeys
import com.intellij.openapi.module.Module
import com.intellij.openapi.project.Project

object BaseUtil {

    @JvmStatic
    @Throws(BusinessException::class)
    fun getProject(event: AnActionEvent): Project {
        val project = event.project
        if (project == null || project.isDisposed) {
            throw BusinessException("无法获取当前项目")
        }
        return project
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun getModule(event: AnActionEvent): Module {
        val module = event.getData(LangDataKeys.MODULE)
        if (module == null || module.isDisposed) {
            throw BusinessException("请选择模块")
        }
        return module
    }
}
