package com.tanner.devconfig.action.button.datasource;

import com.intellij.notification.Notification;
import com.intellij.notification.NotificationType;
import com.intellij.notification.Notifications;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.tanner.abs.AbstractButtonAction;
import com.tanner.abs.AbstractDataSourceDialog;
import com.tanner.abs.AbstractDialog;
import com.tanner.base.BusinessException;
import com.tanner.base.ClassLoaderUtil;
import com.tanner.base.DbUtil;
import com.tanner.devconfig.util.DataSourceUtil;
import com.tanner.devconfig.util.DataSourceUtil.ConnectionSettings;
import org.jetbrains.annotations.NotNull;

import java.awt.event.ActionEvent;
import java.sql.Connection;
import java.net.URLClassLoader;

/**
 * 测试数据源连接
 */
public class TestConnectionAction extends AbstractButtonAction {

    public TestConnectionAction(AbstractDialog dialog) {
        super(dialog);
    }

    @Override
    public void doAction(ActionEvent event) throws BusinessException {
        Project project = getDialog().getProjectContext();
        AbstractDataSourceDialog dlg = (AbstractDataSourceDialog) getDialog();
        ConnectionSettings settings = DataSourceUtil.getConnectionSettings(dlg);
        // 创建一个后台任务
        Task.Backgroundable task = new Task.Backgroundable(project, "正在测试数据源连接…", true) {
            public void run(@NotNull ProgressIndicator indicator) {
                // 设置初始进度
                if (testConnection(settings)) {
                    Notification notification = new Notification(
                            "Task Notification Group", "连接成功", "数据源连接测试通过",
                            NotificationType.INFORMATION);
                    Notifications.Bus.notify(notification, project);
                } else {
                    Notification notification = new Notification(
                            "Task Notification Group", "连接失败", "数据源连接测试失败",
                            NotificationType.ERROR);
                    Notifications.Bus.notify(notification, project);
                }
            }
        };
        // 显示进度条并开始执行任务
        ProgressManager.getInstance().run(task);
    }

    private boolean testConnection(ConnectionSettings settings) {
        try (URLClassLoader classLoader =
                     ClassLoaderUtil.getUapJdbcClassLoader(settings.homePath());
             Connection connection = DbUtil.getConnection(classLoader, settings.driverClass(),
                     settings.jdbcUrl(), settings.user(), settings.password())) {
            return true;
        } catch (Exception e) {
            return false;
        }
    }

}
