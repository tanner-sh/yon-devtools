package com.tanner.ui

import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project

object UapBackgroundTasks {

    @JvmStatic
    fun <T> run(
        project: Project?,
        title: String,
        cancellable: Boolean = true,
        isDisposedCheck: (() -> Boolean)? = null,
        onUiPrepare: (() -> Unit)? = null,
        onUiRestore: (() -> Unit)? = null,
        backgroundWork: (ProgressIndicator) -> T,
        onSuccess: (T) -> Unit,
        onFailure: ((Throwable) -> Unit)? = null,
        onCanceled: (() -> Unit)? = null,
        errorNotificationTitle: String = "操作执行失败"
    ) {
        onUiPrepare?.invoke()
        val task = object : Task.Backgroundable(project, title, cancellable) {
            private var value: T? = null
            private var failure: Throwable? = null

            private fun isUnavailable(): Boolean =
                (isDisposedCheck?.invoke() == true) || (project != null && project.isDisposed)

            override fun run(indicator: ProgressIndicator) {
                try {
                    value = backgroundWork(indicator)
                } catch (canceled: ProcessCanceledException) {
                    throw canceled
                } catch (error: Throwable) {
                    failure = error
                }
            }

            override fun onSuccess() {
                if (!isUnavailable()) {
                    onUiRestore?.invoke()
                }
                val err = failure
                if (err != null) {
                    if (!isUnavailable() && onFailure != null) {
                        onFailure.invoke(err)
                    } else {
                        UapNotifications.error(
                            project,
                            errorNotificationTitle,
                            err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                        )
                    }
                    return
                }
                if (!isUnavailable()) {
                    @Suppress("UNCHECKED_CAST")
                    onSuccess(value as T)
                }
            }

            override fun onCancel() {
                if (!isUnavailable()) {
                    onUiRestore?.invoke()
                    onCanceled?.invoke()
                }
            }

            override fun onThrowable(error: Throwable) {
                if (!isUnavailable()) {
                    onUiRestore?.invoke()
                    if (onFailure != null) {
                        onFailure.invoke(error)
                    } else {
                        UapNotifications.error(
                            project,
                            errorNotificationTitle,
                            error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
                        )
                    }
                }
            }
        }
        ProgressManager.getInstance().run(task)
    }
}
