package com.tanner.datadictionary.action;

import com.intellij.openapi.fileChooser.FileChooser;
import com.intellij.openapi.fileChooser.FileChooserDescriptor;
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import com.tanner.abs.AbstractButtonAction;
import com.tanner.abs.AbstractDialog;
import com.tanner.base.BusinessException;
import com.tanner.base.ClassLoaderUtil;
import com.tanner.base.DbUtil;
import com.tanner.datadictionary.entity.TableInfo;
import com.tanner.datadictionary.tool.DataDictionaryExportTool;
import com.tanner.devconfig.util.DataSourceUtil.ConnectionSettings;
import com.tanner.ui.UapNotifications;
import org.apache.commons.lang3.StringUtils;
import org.jetbrains.annotations.NotNull;

import javax.swing.*;
import java.awt.event.ActionEvent;
import java.io.File;
import java.sql.Connection;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.List;

public class ExportAction extends AbstractButtonAction {

    public ExportAction(AbstractDialog dialog) {
        super(dialog);
    }

    @Override
    public void doAction(ActionEvent event) throws BusinessException {
        DataDictionaryExportDlg dlg = (DataDictionaryExportDlg) getDialog();
        ConnectionSettings connectionSettings = dlg.connectionForExport();
        JTable dbTable = dlg.table();
        List<TableInfo> selectedTables = new ArrayList<>();
        for (int row = 0; row < dbTable.getModel().getRowCount(); row++) {
            boolean selected = (boolean) dbTable.getModel().getValueAt(row, 1);
            if (selected) {
                String tableName = (String) dbTable.getModel().getValueAt(row, 2);
                String comment = (String) dbTable.getModel().getValueAt(row, 3);
                selectedTables.add(new TableInfo(tableName, comment));
            }
        }
        if (selectedTables.isEmpty()) {
            UapNotifications.warn(getDialog().getProjectContext(), "未勾选数据表", "请至少勾选一张需要导出的数据表");
            return;
        }
        File desktopPath = new File(System.getProperty("user.home") + File.separator + "Desktop");
        FileChooserDescriptor descriptor = FileChooserDescriptorFactory.createSingleFolderDescriptor()
                .withTitle("选择数据字典保存目录");
        VirtualFile virtualFile = FileChooser.chooseFile(descriptor,
                getDialog().getProjectContext(),
                LocalFileSystem.getInstance().findFileByIoFile(desktopPath));
        if (virtualFile == null) {
            return;
        }
        String exportAs = (String) dlg.exportFormatBox().getSelectedItem();
        boolean needFilterDefField = dlg.filterDefaultFieldsCheckBox().isSelected();
        JProgressBar progressBar = dlg.progressBar();
        progressBar.setIndeterminate(true);
        JLabel statusLabel = dlg.statusLabel();
        dlg.setExporting(true);
        if (dlg.isCurrentConnection(connectionSettings)) {
            statusLabel.setText("正在导出数据字典…");
        }
        Project project = getDialog().getProjectContext();
        Task.Backgroundable task = new Task.Backgroundable(project, "正在导出数据字典…",
                true) {
            private Exception failure;

            private boolean isUnavailable() {
                return dlg.isDialogDisposed() || project != null && project.isDisposed();
            }

            private void restoreUi() {
                if (isUnavailable()) {
                    return;
                }
                progressBar.setIndeterminate(false);
                dlg.setExporting(false);
            }

            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                try (URLClassLoader classLoader =
                             ClassLoaderUtil.getUapJdbcClassLoader(connectionSettings.homePath());
                     Connection connection = DbUtil.getConnection(classLoader,
                             connectionSettings.driverClass(), connectionSettings.jdbcUrl(),
                             connectionSettings.user(), connectionSettings.password())) {
                    new DataDictionaryExportTool(connection, indicator)
                            .export(virtualFile.getPath(), selectedTables, exportAs,
                                    needFilterDefField);
                } catch (ProcessCanceledException exception) {
                    throw exception;
                } catch (Exception exception) {
                    failure = exception;
                }
            }

            @Override
            public void onSuccess() {
                if (isUnavailable()) {
                    return;
                }
                restoreUi();
                if (failure != null) {
                    if (dlg.isCurrentConnection(connectionSettings)) {
                        statusLabel.setText("导出失败");
                    }
                    UapNotifications.error(project, "导出数据字典失败",
                            StringUtils.defaultIfBlank(failure.getMessage(), "导出过程发生异常"));
                } else {
                    progressBar.setValue(100);
                    if (dlg.isCurrentConnection(connectionSettings)) {
                        statusLabel.setText("导出完成（共 " + selectedTables.size() + " 张表）");
                    }
                    UapNotifications.notifyFileExported(
                            project,
                            "数据字典导出完成",
                            "已导出 " + selectedTables.size() + " 张表的数据字典 (" + exportAs + ")",
                            new File(virtualFile.getPath())
                    );
                }
            }

            @Override
            public void onCancel() {
                if (isUnavailable()) {
                    return;
                }
                restoreUi();
                if (dlg.isCurrentConnection(connectionSettings)) {
                    statusLabel.setText("已取消导出");
                }
            }

            @Override
            public void onThrowable(@NotNull Throwable error) {
                if (isUnavailable()) {
                    return;
                }
                restoreUi();
                if (dlg.isCurrentConnection(connectionSettings)) {
                    statusLabel.setText("导出失败");
                }
                String message = StringUtils.defaultIfBlank(
                        error.getMessage(), error.getClass().getName());
                UapNotifications.error(project, "导出数据字典失败", message);
            }
        };
        ProgressManager.getInstance().run(task);
    }

}
