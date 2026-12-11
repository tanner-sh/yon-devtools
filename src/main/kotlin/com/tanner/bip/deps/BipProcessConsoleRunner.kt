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
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.tanner.base.BusinessException
import java.awt.BorderLayout
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JPanel

/**
 * Executes isolated child processes (Maven / npm / ypr-ctl) either interactively inside
 * IDEA's native Run ToolWindow console or synchronously inside background tasks.
 * Never mutates global environment variables.
 */
object BipProcessConsoleRunner {

    /**
     * [OSProcessHandler] subclass that distinguishes user-initiated termination (`Stop` action, tab close
     * termination, or project disposal calling [destroyProcess] / [detachProcess]) from natural non-zero exits.
     */
    class TrackedOSProcessHandler(commandLine: GeneralCommandLine) : OSProcessHandler(commandLine) {
        private val stoppedByUserFlag = AtomicBoolean(false)

        val isStoppedByUser: Boolean
            get() = stoppedByUserFlag.get()

        fun markStoppedByUser() {
            stoppedByUserFlag.set(true)
        }

        override fun destroyProcessImpl() {
            stoppedByUserFlag.set(true)
            super.destroyProcessImpl()
        }

        override fun detachProcessImpl() {
            stoppedByUserFlag.set(true)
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
        runInRunToolWindowWithOutcome(
            project = project,
            tabTitle = tabTitle,
            commandLine = commandLine,
            onTerminated = if (onFinished != null) { code, _ -> onFinished(code) } else null
        )

    @JvmStatic
    fun runInRunToolWindowWithOutcome(
        project: Project,
        tabTitle: String,
        commandLine: GeneralCommandLine,
        onTerminated: ((exitCode: Int, stoppedByUser: Boolean) -> Unit)? = null
    ): TrackedOSProcessHandler {
        commandLine.charset = StandardCharsets.UTF_8
        val handler = TrackedOSProcessHandler(commandLine)
        ProcessTerminatedListener.attach(handler)

        val finishedNotified = AtomicBoolean(false)
        val notifyFinishedOnce: (Int, Boolean) -> Unit = { code, stopped ->
            if (onTerminated != null && finishedNotified.compareAndSet(false, true)) {
                onTerminated.invoke(code, stopped)
            }
        }

        if (onTerminated != null) {
            handler.addProcessListener(object : ProcessListener {
                override fun processTerminated(event: ProcessEvent) {
                    notifyFinishedOnce(event.exitCode, handler.isStoppedByUser)
                }
            })
        }

        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) {
                handler.markStoppedByUser()
                if (!handler.isProcessTerminated) {
                    handler.destroyProcess()
                }
                notifyFinishedOnce(-1, true)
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
