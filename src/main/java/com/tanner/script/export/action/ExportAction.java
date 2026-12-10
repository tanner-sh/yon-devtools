package com.tanner.script.export.action;

import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.tanner.abs.AbstractButtonAction;
import com.tanner.abs.AbstractDialog;
import com.tanner.base.BusinessException;
import com.tanner.devconfig.util.DataSourceUtil;
import com.tanner.devconfig.util.DataSourceUtil.ConnectionSettings;
import com.tanner.script.export.dlg.ScriptExportDlg;
import com.tanner.script.export.util.ScriptExportTool;
import com.tanner.ui.UapNotifications;
import org.apache.commons.lang3.StringUtils;
import org.jetbrains.annotations.NotNull;

import java.awt.event.ActionEvent;
import java.io.File;

public class ExportAction extends AbstractButtonAction {

    public ExportAction(AbstractDialog dialog) {
        super(dialog);
    }

    @Override
    public void doAction(ActionEvent event) throws BusinessException {
        ScriptExportDlg dlg = (ScriptExportDlg) getDialog();
        String exportPath = dlg.exportPathField().getText().trim();
        if (StringUtils.isEmpty(exportPath)) {
            throw new BusinessException("请选择脚本保存目录");
        }
        ConnectionSettings settings = DataSourceUtil.getConnectionSettings(dlg);
        String heavyNodeCode = dlg.heavyNodeCodeField().getText().trim();
        String lightNodeCode = dlg.lightNodeCodeField().getText().trim();
        String mdName = dlg.metadataNameField().getText().trim();
        String mdModule = dlg.metadataModuleField().getText().trim();
        int exportMode = dlg.exportModeBox().getSelectedIndex();
        boolean spiltGo = dlg.splitGoCheckBox().isSelected();
        Project project = getDialog().getProjectContext();
        dlg.setExporting(true);
        Task.Backgroundable task = new Task.Backgroundable(project, "正在导出 UAP SQL 脚本…",
                true) {
            private Exception failure;

            private boolean isUnavailable() {
                return dlg.isDialogDisposed() || project != null && project.isDisposed();
            }

            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                try {
                    indicator.setIndeterminate(true);
                    new ScriptExportTool(settings.homePath(), settings.driverClass(), settings.jdbcUrl(),
                            settings.user(), settings.password(), exportMode, spiltGo).export(exportPath,
                            heavyNodeCode, lightNodeCode, mdName, mdModule, indicator);
                } catch (ProcessCanceledException exception) {
                    throw exception;
                } catch (Exception exception) {
                    failure = exception;
                }
            }

            @Override
            public void onSuccess() {
                if (!isUnavailable()) {
                    dlg.setExporting(false);
                }
                if (failure != null) {
                    UapNotifications.error(project, "导出脚本失败",
                            StringUtils.defaultIfBlank(failure.getMessage(), "未知异常"));
                } else {
                    UapNotifications.notifyFileExported(
                            project,
                            "SQL 脚本导出完成",
                            "脚本已导出至 " + exportPath,
                            new File(exportPath)
                    );
                    if (!isUnavailable()) {
                        dlg.closeAfterExport();
                    }
                }
            }

            @Override
            public void onCancel() {
                if (!isUnavailable()) {
                    dlg.setExporting(false);
                }
            }

            @Override
            public void onThrowable(@NotNull Throwable error) {
                if (!isUnavailable()) {
                    dlg.setExporting(false);
                }
                String message = StringUtils.defaultIfBlank(
                        error.getMessage(), error.getClass().getName());
                UapNotifications.error(project, "导出脚本失败", message);
            }
        };
        ProgressManager.getInstance().run(task);
    }

}
