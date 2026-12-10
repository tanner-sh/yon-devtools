package com.tanner.datadictionary.action;

import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.tanner.abs.AbstractButtonAction;
import com.tanner.abs.AbstractDialog;
import com.tanner.base.BusinessException;
import com.tanner.base.ClassLoaderUtil;
import com.tanner.base.DbUtil;
import com.tanner.datadictionary.engine.IEngine;
import com.tanner.datadictionary.entity.TableInfo;
import com.tanner.devconfig.util.DataSourceUtil;
import com.tanner.devconfig.util.DataSourceUtil.ConnectionSettings;
import com.tanner.ui.UapNotifications;
import org.apache.commons.lang3.StringUtils;
import org.jetbrains.annotations.NotNull;

import javax.swing.*;
import java.awt.event.ActionEvent;
import java.sql.Connection;
import java.net.URLClassLoader;
import java.util.List;
import java.util.ArrayList;

public class LoadAction extends AbstractButtonAction {

    public LoadAction(AbstractDialog dialog) {
        super(dialog);
    }

    @Override
    public void doAction(ActionEvent event) throws BusinessException {
        DataDictionaryExportDlg dlg = (DataDictionaryExportDlg) getDialog();
        JButton loadButton = dlg.loadButton();
        if (!loadButton.isEnabled()) {
            return;
        }
        ConnectionSettings connectionSettings = DataSourceUtil.getConnectionSettings(dlg);
        JTable dbTable = dlg.table();
        JTextField filterTextField = dlg.filterField();
        String[] tableNamePattern = StringUtils.split(filterTextField.getText(), ";");
        dlg.clearTableList("正在加载数据表…");
        Project project = getDialog().getProjectContext();
        JLabel statusLabel = dlg.statusLabel();
        loadButton.setEnabled(false);
        filterTextField.setEnabled(false);
        if (dbTable instanceof com.intellij.ui.table.JBTable jbTable) {
            jbTable.setPaintBusy(true);
        }
        Task.Backgroundable task = new Task.Backgroundable(project, "正在加载数据表…",
                true) {
            private List<TableInfo> result;
            private Exception failure;

            private boolean isUnavailable() {
                return dlg.isDialogDisposed() || project != null && project.isDisposed();
            }

            private void restoreUi() {
                if (isUnavailable()) {
                    return;
                }
                loadButton.setEnabled(true);
                filterTextField.setEnabled(true);
                if (dbTable instanceof com.intellij.ui.table.JBTable jbTable) {
                    jbTable.setPaintBusy(false);
                }
            }

            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                try (URLClassLoader classLoader =
                             ClassLoaderUtil.getUapJdbcClassLoader(connectionSettings.homePath());
                     Connection connection = DbUtil.getConnection(classLoader,
                             connectionSettings.driverClass(), connectionSettings.jdbcUrl(),
                             connectionSettings.user(), connectionSettings.password())) {
                    indicator.setIndeterminate(true);
                    IEngine engine = DbUtil.getEngine(connection);
                    result = engine.getAllTableInfo(
                            connection, connectionSettings.user(), tableNamePattern, indicator);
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
                        statusLabel.setText("加载失败：" + StringUtils.defaultIfBlank(failure.getMessage(), "连接异常"));
                        UapNotifications.error(project, "加载数据表失败",
                                StringUtils.defaultIfBlank(failure.getMessage(), "未知错误"));
                    }
                    return;
                }
                List<Object[]> rows = new ArrayList<>(result.size());
                for (int i = 0; i < result.size(); i++) {
                    rows.add(new Object[]{i + 1, true, result.get(i).getTableName(),
                            result.get(i).getComment()});
                }
                dlg.showLoadedTables(connectionSettings, rows);
            }

            @Override
            public void onCancel() {
                if (isUnavailable()) {
                    return;
                }
                restoreUi();
                if (dlg.isCurrentConnection(connectionSettings)) {
                    statusLabel.setText("已取消加载");
                }
            }

            @Override
            public void onThrowable(@NotNull Throwable error) {
                if (isUnavailable()) {
                    return;
                }
                restoreUi();
                if (!dlg.isCurrentConnection(connectionSettings)) {
                    return;
                }
                statusLabel.setText("加载失败");
                String message = StringUtils.defaultIfBlank(
                        error.getMessage(), error.getClass().getName());
                UapNotifications.error(project, "加载数据表失败", message);
            }
        };
        ProgressManager.getInstance().run(task);
    }

}
