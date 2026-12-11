package com.tanner.ui

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project

object UapBackgroundTasks {

    @JvmStatic
    @JvmOverloads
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
        errorNotificationTitle: String = "操作执行失败",
        onFinally: (() -> Unit)? = null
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

            override fun onFinished() {
                onFinally?.invoke()
            }
        }
        ProgressManager.getInstance().run(task)
    }

    /**
     * Runs lightweight background work on IDEA's pooled executor and delivers UI callbacks via
     * `ModalityState.any()` so callbacks execute immediately even inside open modal `DialogWrapper`
     * or Settings dialogs (where `Task.Backgroundable.onSuccess` would stay blocked in `NON_MODAL`).
     */
    @JvmStatic
    fun <T> runModalSafe(
        project: Project?,
        isDisposedCheck: (() -> Boolean)? = null,
        onUiPrepare: (() -> Unit)? = null,
        onUiRestore: (() -> Unit)? = null,
        backgroundWork: () -> T,
        onSuccess: (T) -> Unit,
        onFailure: ((Throwable) -> Unit)? = null,
        errorNotificationTitle: String = "操作执行失败"
    ) {
        onUiPrepare?.invoke()
        val app = ApplicationManager.getApplication()
        app.executeOnPooledThread {
            var result: T? = null
            var failure: Throwable? = null
            try {
                result = backgroundWork()
            } catch (t: Throwable) {
                failure = t
            }
            app.invokeLater({
                val unavailable = (isDisposedCheck?.invoke() == true) || (project != null && project.isDisposed)
                if (unavailable) {
                    return@invokeLater
                }
                onUiRestore?.invoke()
                val err = failure
                if (err != null) {
                    if (onFailure != null) {
                        onFailure.invoke(err)
                    } else {
                        UapNotifications.error(
                            project,
                            errorNotificationTitle,
                            err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                        )
                    }
                    return@invokeLater
                }
                @Suppress("UNCHECKED_CAST")
                onSuccess(result as T)
            }, ModalityState.any())
        }
    }
}
