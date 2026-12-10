package com.tanner.devconfig.action;

import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.project.Project;
import com.tanner.abs.AbstractAnAction;
import com.tanner.base.YonDevToolsPaths;
import com.tanner.ui.UapBackgroundTasks;
import com.tanner.ui.UapNotifications;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 清除客户端缓存
 */
public class ClearClientCacheAction extends AbstractAnAction {

    @Override
    public void doAction(AnActionEvent event) {
        Path cacheDir = Path.of(System.getProperty("user.home"), "NCCACHE");
        Project project = event.getProject();
        UapBackgroundTasks.run(
                project,
                "正在清除 NC 客户端缓存…",
                false,
                null,
                null,
                null,
                indicator -> {
                    if (Files.exists(cacheDir)) {
                        YonDevToolsPaths.deleteRecursivelyQuietly(cacheDir);
                        if (Files.exists(cacheDir)) {
                            throw new IllegalStateException("无法删除目录: " + cacheDir);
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
