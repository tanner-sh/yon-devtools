package com.tanner.devconfig.action;

import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.project.Project;
import com.tanner.abs.AbstractAnAction;
import com.tanner.ui.UapBackgroundTasks;
import com.tanner.ui.UapNotifications;
import org.apache.commons.io.FileUtils;

import java.io.File;
import java.io.IOException;

/**
 * 清除客户端缓存
 */
public class ClearClientCacheAction extends AbstractAnAction {

    @Override
    public void doAction(AnActionEvent event) {
        String cacheDirPath = System.getProperty("user.home") + File.separator + "NCCACHE";
        File cacheDir = new File(cacheDirPath);
        Project project = event.getProject();
        UapBackgroundTasks.run(
                project,
                "正在清除 NC 客户端缓存…",
                false,
                null,
                null,
                null,
                indicator -> {
                    if (cacheDir.exists()) {
                        try {
                            FileUtils.deleteDirectory(cacheDir);
                        } catch (IOException e) {
                            throw new IllegalStateException(e.getMessage(), e);
                        }
                    }
                    return true;
                },
                ignored -> {
                    UapNotifications.info(project, "客户端缓存已清除", "已清理用户目录下的 NCCACHE 缓存");
                    return kotlin.Unit.INSTANCE;
                },
                null,
                null,
                "清除客户端缓存失败"
        );
    }
}
