package com.tanner.debug.action;

import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.vfs.VirtualFile;
import com.tanner.abs.AbstractAnAction;
import com.tanner.debug.util.CreatApplicationConfigurationUtil;
import com.tanner.ui.UapNotifications;
import org.apache.commons.lang3.StringUtils;
import org.jetbrains.annotations.NotNull;

public class NewClientApplicationAction extends AbstractAnAction {

    @Override
    public void doAction(@NotNull AnActionEvent event) {
        try {
            CreatApplicationConfigurationUtil.createApplicationConfiguration(event, false);
            UapNotifications.info(event.getProject(), "运行配置已创建", "已生成 UAP 客户端 (Client) 启动配置");
        } catch (Exception e) {
            UapNotifications.error(event.getProject(), "创建客户端运行配置失败",
                    StringUtils.defaultIfBlank(e.getMessage(), "请先检查 NC Home 配置"));
        }
    }

    @Override
    public void update(@NotNull AnActionEvent e) {
        VirtualFile file = e.getData(CommonDataKeys.VIRTUAL_FILE);
        boolean flag = isModuleChild(file, e);
        e.getPresentation().setEnabledAndVisible(flag);
    }
}
