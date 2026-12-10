package com.tanner.patcher.action;

import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.tanner.abs.AbstractAnAction;
import com.tanner.base.YonProjectStackDetector;
import org.jetbrains.annotations.NotNull;

public class ExportPatcherAction extends AbstractAnAction {

    @Override
    public void doAction(AnActionEvent event) {
        PatcherDialog dialog = new PatcherDialog(event);
        dialog.show();
    }

    @Override
    public void update(@NotNull AnActionEvent e) {
        Project project = e.getProject();
        VirtualFile[] selectFileArr = getSelectFileArr(e);
        boolean flag = project != null && selectFileArr != null && selectFileArr.length > 0;
        if (flag) {
            // Maven Web 模块仅在已配置 NC Home 或存在 UAP 模块的工程中允许走传统 UAP 补丁导出，
            // 避免误匹配 YonBIP 旗舰版 Maven 微服务工程（旗舰版应使用 YPR / QP 补丁构建）
            boolean allowClassicMavenWebPatch = YonProjectStackDetector.hasUapModuleOrHome(project);
            for (VirtualFile virtualFile : selectFileArr) {
                boolean isUapChild = isModuleChild(virtualFile, e);
                boolean isClassicMavenChild = allowClassicMavenWebPatch && isMavenModuleChild(virtualFile, e);
                if (virtualFile.getParent() == null || !(isUapChild || isClassicMavenChild)) {
                    flag = false;
                    break;
                }
            }
        }
        e.getPresentation().setEnabledAndVisible(flag);
    }
}
