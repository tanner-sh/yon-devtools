package com.tanner.devconfig.action.button;

import com.intellij.openapi.ui.MessageType;
import com.tanner.abs.AbstractButtonAction;
import com.tanner.abs.AbstractDialog;
import com.tanner.base.BusinessException;
import com.tanner.devconfig.DevConfigDialog;
import com.tanner.library.action.LibrariesUtil;
import com.tanner.ui.UapNotifications;

import javax.swing.JButton;
import java.awt.event.ActionEvent;

public class SetLibraryAction extends AbstractButtonAction {

    public SetLibraryAction(AbstractDialog dialog) {
        super(dialog);
    }

    @Override
    public void doAction(ActionEvent event) throws BusinessException {
        DevConfigDialog dialog = (DevConfigDialog) getDialog();
        String homePath = dialog.homeField().getText().trim();
        LibrariesUtil.setLibrariesWithProgress(dialog.getProjectContext(), homePath);
        dialog.setLibFlag(true);
        JButton setLibBtn = dialog.getComponent(JButton.class, "setLibBtn");
        if (setLibBtn != null && setLibBtn.isShowing()) {
            UapNotifications.showInlineBalloon(setLibBtn, "项目 UAP 类路径已同步完成", MessageType.INFO);
        } else {
            UapNotifications.info(dialog.getProjectContext(), "类路径配置完成", "项目 UAP 类路径已同步更新");
        }
    }
}
