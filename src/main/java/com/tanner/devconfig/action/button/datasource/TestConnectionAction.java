package com.tanner.devconfig.action.button.datasource;

import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.MessageType;
import com.tanner.abs.AbstractButtonAction;
import com.tanner.abs.AbstractDataSourceDialog;
import com.tanner.abs.AbstractDialog;
import com.tanner.base.BusinessException;
import com.tanner.base.ClassLoaderUtil;
import com.tanner.base.DbUtil;
import com.tanner.devconfig.util.DataSourceUtil;
import com.tanner.devconfig.util.DataSourceUtil.ConnectionSettings;
import com.tanner.ui.UapNotifications;
import org.apache.commons.lang3.StringUtils;
import org.jetbrains.annotations.NotNull;

import javax.swing.JButton;
import java.awt.event.ActionEvent;
import java.net.URLClassLoader;
import java.sql.Connection;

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
        JButton testButton = dlg.getComponent(JButton.class, "testBtn");
        if (testButton != null) {
            testButton.setEnabled(false);
        }
        Task.Backgroundable task = new Task.Backgroundable(project, "正在测试数据源连接…", true) {
            private String failureReason;

            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                indicator.setIndeterminate(true);
                failureReason = testConnectionError(settings);
            }

            @Override
            public void onFinished() {
                if (!dlg.isDialogDisposed() && testButton != null) {
                    testButton.setEnabled(true);
                }
            }

            @Override
            public void onSuccess() {
                if (failureReason == null) {
                    if (testButton != null && testButton.isShowing()) {
                        UapNotifications.showInlineBalloon(testButton, "数据源连接测试通过", MessageType.INFO);
                    } else {
                        UapNotifications.info(project, "连接成功", "数据源连接测试通过");
                    }
                } else {
                    String msg = "连接失败：" + failureReason;
                    if (testButton != null && testButton.isShowing()) {
                        UapNotifications.showInlineBalloon(testButton, msg, MessageType.ERROR);
                    } else {
                        UapNotifications.error(project, "连接失败", failureReason);
                    }
                }
            }
        };
        ProgressManager.getInstance().run(task);
    }

    private String testConnectionError(ConnectionSettings settings) {
        try (URLClassLoader classLoader =
                     ClassLoaderUtil.getUapJdbcClassLoader(settings.homePath());
             Connection ignored = DbUtil.getConnection(classLoader, settings.driverClass(),
                     settings.jdbcUrl(), settings.user(), settings.password())) {
            return null;
        } catch (Exception e) {
            return StringUtils.defaultIfBlank(e.getMessage(), e.getClass().getSimpleName());
        }
    }

}
