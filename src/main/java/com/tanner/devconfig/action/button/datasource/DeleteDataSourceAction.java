package com.tanner.devconfig.action.button.datasource;

import com.intellij.openapi.ui.MessageDialogBuilder;
import com.intellij.openapi.ui.MessageType;
import com.tanner.abs.AbstractButtonAction;
import com.tanner.abs.AbstractDialog;
import com.tanner.base.BusinessException;
import com.tanner.devconfig.DevConfigDialog;
import com.tanner.devconfig.util.DataSourceUtil;
import com.tanner.ui.UapNotifications;

import javax.swing.JButton;
import javax.swing.JComboBox;
import java.awt.event.ActionEvent;

/**
 * 删除数据源
 */
public class DeleteDataSourceAction extends AbstractButtonAction {

    public DeleteDataSourceAction(AbstractDialog dialog) {
        super(dialog);
    }

    @Override
    public void doAction(ActionEvent event) throws BusinessException {
        DevConfigDialog dialog = (DevConfigDialog) getDialog();
        DataSourceUtil.ensureDataSourceLoaded(dialog);
        if (dialog.getCurrMeta() == null) {
            throw new BusinessException("请先选择数据源");
        }
        JButton delBtn = dialog.getComponent(JButton.class, "delBtn");
        String dsName = dialog.getCurrMeta().getDataSourceName();
        if ("design".equals(dsName)) {
            UapNotifications.showInlineBalloon(delBtn, "开发数据源 (design) 不能删除", MessageType.WARNING);
            return;
        }
        JComboBox<String> box = dialog.databaseBox();
        int index = box.getSelectedIndex();
        int count = box.getItemCount();
        if (count <= 1) {
            UapNotifications.showInlineBalloon(delBtn, "至少需要保留一个数据源，无法删除", MessageType.WARNING);
            return;
        }
        boolean confirmed = MessageDialogBuilder.yesNo(
                        "删除数据源",
                        "确定要删除数据源 \"" + dsName + "\" 吗？此操作将直接更新 prop.xml。")
                .yesText("删除")
                .noText("取消")
                .asWarning()
                .ask(dialog.getContentPane());
        if (!confirmed) {
            return;
        }
        if (index == count - 1) {
            index = index - 1;
        }
        box.removeItem(dsName);
        box.setSelectedIndex(index);
        dialog.getDataSourceMetaMap().remove(dsName);
        DataSourceUtil.saveDesignDataSourceMeta(dialog);
        UapNotifications.showInlineBalloon(delBtn, "已删除数据源：" + dsName, MessageType.INFO);
    }

}
