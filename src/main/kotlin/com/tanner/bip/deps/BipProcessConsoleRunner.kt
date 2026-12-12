package com.tanner.bip.deps

import com.intellij.execution.Executor
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutput
import com.intellij.execution.process.ProcessTerminatedListener
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.execution.ui.RunContentManager
import com.intellij.execution.ui.actions.CloseAction
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.tanner.base.BusinessException
import java.awt.BorderLayout
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JPanel

/**
 * Executes isolated child processes (Maven / npm / ypr-ctl) either interactively inside
 * IDEA's native Run ToolWindow console or synchronously inside background tasks.
 * Never mutates global environment variables.
 */
object BipProcessConsoleRunner {

    enum class TerminationKind {
        NORMAL,
        STOPPED,
        DETACHED
    }

    data class ProcessRunOutcome @JvmOverloads constructor(
        val exitCode: Int,
        val terminationKind: TerminationKind,
        val osProcess: Process? = null
    ) {
        val isNormalExit: Boolean
            get() = terminationKind == TerminationKind.NORMAL

        val isCancelledOrDetached: Boolean
            get() = terminationKind != TerminationKind.NORMAL

        val isSuccess: Boolean
            get() = terminationKind == TerminationKind.NORMAL && exitCode == 0
    }

    /**
     * Runs [cleanupAction] immediately if [osProcess] is null or has already terminated; otherwise defers
     * [cleanupAction] until [osProcess] actually exits in the OS, so a detached process never loses its working
     * directory or build lock while still alive. If [disposableParent] is disposed first, forcibly terminates
     * [osProcess] (and any child processes) before running [cleanupAction].
     */
    @JvmStatic
    @JvmOverloads
    fun runCleanupWhenProcessExits(
        osProcess: Process?,
        disposableParent: Disposable? = null,
        cleanupAction: Runnable
    ) {
        if (osProcess == null || !osProcess.isAlive) {
            cleanupAction.run()
            return
        }
        val executed = AtomicBoolean(false)
        var guardRef: Disposable? = null
        val runOnce = Runnable {
            if (executed.compareAndSet(false, true)) {
                try {
                    cleanupAction.run()
                } finally {
                    guardRef?.let { guard -> runCatching { Disposer.dispose(guard) } }
                }
            }
        }

        if (disposableParent != null) {
            val guard = Disposable {
                if (!executed.get()) {
                    terminateProcessTreeQuietly(osProcess)
                    if (executed.compareAndSet(false, true)) {
                        cleanupAction.run()
                    }
                }
            }
            val registered = runCatching {
                Disposer.register(disposableParent, guard)
                true
            }.getOrDefault(false)
            if (!registered) {
                terminateProcessTreeQuietly(osProcess)
                runOnce.run()
                return
            }
            guardRef = guard
        }

        try {
            osProcess.onExit().whenComplete { _, _ -> runOnce.run() }
        } catch (_: UnsupportedOperationException) {
            Thread({
                runCatching { osProcess.waitFor() }
                runOnce.run()
            }, "yon-devtools-detached-proc-cleanup").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun terminateProcessTreeQuietly(process: Process) {
        runCatching {
            process.toHandle().descendants().forEach { child ->
                runCatching { child.destroyForcibly() }
            }
        }
        runCatching { process.destroyForcibly() }
        runCatching { process.waitFor(2, TimeUnit.SECONDS) }
    }

    /**
     * [OSProcessHandler] subclass that distinguishes natural process exit ([TerminationKind.NORMAL]) from
     * explicit stop ([TerminationKind.STOPPED]) and console process detach ([TerminationKind.DETACHED], where
     * IntelliJ's [OSProcessHandler.detachProcess] fires `processTerminated` with `exitCode = 0`).
     */
    class TrackedOSProcessHandler(commandLine: GeneralCommandLine) : OSProcessHandler(commandLine) {
        private val terminationKindRef = AtomicReference(TerminationKind.NORMAL)

        val terminationKind: TerminationKind
            get() = terminationKindRef.get()

        val isStoppedByUser: Boolean
            get() = terminationKindRef.get() != TerminationKind.NORMAL

        fun markStoppedByUser() {
            terminationKindRef.set(TerminationKind.STOPPED)
        }

        override fun destroyProcessImpl() {
            terminationKindRef.set(TerminationKind.STOPPED)
            super.destroyProcessImpl()
        }

        override fun detachProcessImpl() {
            terminationKindRef.compareAndSet(TerminationKind.NORMAL, TerminationKind.DETACHED)
            super.detachProcessImpl()
        }
    }

    @JvmStatic
    fun runInRunToolWindow(
        project: Project,
        tabTitle: String,
        commandLine: GeneralCommandLine,
        onFinished: ((exitCode: Int) -> Unit)? = null
    ): TrackedOSProcessHandler =
        runInRunToolWindowWithProcessOutcome(
            project = project,
            tabTitle = tabTitle,
            commandLine = commandLine,
            onCompleted = if (onFinished != null) {
                { outcome -> onFinished(if (outcome.isNormalExit) outcome.exitCode else -1) }
            } else {
                null
            }
        )

    @JvmStatic
    fun runInRunToolWindowWithOutcome(
        project: Project,
        tabTitle: String,
        commandLine: GeneralCommandLine,
        onTerminated: ((exitCode: Int, stoppedByUser: Boolean) -> Unit)? = null
    ): TrackedOSProcessHandler =
        runInRunToolWindowWithProcessOutcome(
            project = project,
            tabTitle = tabTitle,
            commandLine = commandLine,
            onCompleted = if (onTerminated != null) {
                { outcome -> onTerminated(outcome.exitCode, outcome.isCancelledOrDetached) }
            } else {
                null
            }
        )

    @JvmStatic
    fun runInRunToolWindowWithProcessOutcome(
        project: Project,
        tabTitle: String,
        commandLine: GeneralCommandLine,
        onCompleted: ((ProcessRunOutcome) -> Unit)? = null
    ): TrackedOSProcessHandler {
        commandLine.charset = StandardCharsets.UTF_8
        val handler = TrackedOSProcessHandler(commandLine)
        ProcessTerminatedListener.attach(handler)

        val finishedNotified = AtomicBoolean(false)
        val notifyFinishedOnce: (ProcessRunOutcome) -> Unit = { outcome ->
            if (onCompleted != null && finishedNotified.compareAndSet(false, true)) {
                onCompleted.invoke(outcome)
            }
        }

        if (onCompleted != null) {
            handler.addProcessListener(object : ProcessListener {
                override fun processTerminated(event: ProcessEvent) {
                    notifyFinishedOnce(
                        ProcessRunOutcome(
                            exitCode = event.exitCode,
                            terminationKind = handler.terminationKind,
                            osProcess = runCatching { handler.process }.getOrNull()
                        )
                    )
                }
            })
        }

        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) {
                handler.markStoppedByUser()
                if (!handler.isProcessTerminated) {
                    handler.destroyProcess()
                }
                notifyFinishedOnce(
                    ProcessRunOutcome(
                        exitCode = -1,
                        terminationKind = TerminationKind.STOPPED,
                        osProcess = runCatching { handler.process }.getOrNull()
                    )
                )
                return@invokeLater
            }
            val executor: Executor = DefaultRunExecutor.getRunExecutorInstance()
            val consoleView = TextConsoleBuilderFactory.getInstance().createBuilder(project).console
            consoleView.attachToProcess(handler)

            val panel = JPanel(BorderLayout())
            val actionGroup = DefaultActionGroup()
            val stopAction = object : AnAction("停止进程", "终止当前运行的任务进程", AllIcons.Actions.Suspend) {
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = !handler.isProcessTerminated && !handler.isProcessTerminating
                }
                override fun actionPerformed(e: AnActionEvent) {
                    handler.markStoppedByUser()
                    handler.destroyProcess()
                }
            }
            actionGroup.add(stopAction)

            val descriptor = RunContentDescriptor(consoleView, handler, panel, tabTitle, AllIcons.Nodes.Console)
            actionGroup.add(CloseAction(executor, descriptor, project))
            actionGroup.addAll(*consoleView.createConsoleActions())

            val toolbar = ActionManager.getInstance()
                .createActionToolbar(ActionPlaces.RUNNER_TOOLBAR, actionGroup, false)
            toolbar.targetComponent = consoleView.component
            panel.add(toolbar.component, BorderLayout.WEST)
            panel.add(consoleView.component, BorderLayout.CENTER)

            RunContentManager.getInstance(project).showRunContent(executor, descriptor)
            if (!handler.isStartNotified) {
                handler.startNotify()
            }
        }
        return handler
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun runCapturing(
        commandLine: GeneralCommandLine,
        indicator: ProgressIndicator? = null,
        timeoutMs: Int = 10 * 60 * 1000
    ): ProcessOutput {
        commandLine.charset = StandardCharsets.UTF_8
        val handler = CapturingProcessHandler(commandLine)
        val output = if (indicator != null) {
            handler.runProcessWithProgressIndicator(indicator, timeoutMs)
        } else {
            handler.runProcess(timeoutMs)
        }
        if (output.isCancelled) {
            throw BusinessException("命令执行已取消")
        }
        if (output.isTimeout) {
            throw BusinessException("命令执行超时 (${commandLine.commandLineString})")
        }
        return output
    }
}
