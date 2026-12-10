package com.tanner.devconfig.action.button.datasource;

import com.intellij.openapi.ui.MessageType;
import com.tanner.abs.AbstractButtonAction;
import com.tanner.abs.AbstractDialog;
import com.tanner.base.BusinessException;
import com.tanner.devconfig.DevConfigDialog;
import com.tanner.devconfig.util.DataSourceUtil;
import com.tanner.prop.entity.DataSourceMeta;
import com.tanner.ui.UapNotifications;

import javax.swing.JButton;
import java.awt.event.ActionEvent;
import java.util.Map;

/**
 * 设为基准库
 */
public class SetBaseDataSourceAction extends AbstractButtonAction {

    public SetBaseDataSourceAction(AbstractDialog dialog) {
        super(dialog);
    }

    @Override
    public void doAction(ActionEvent event) throws BusinessException {
        DevConfigDialog dialog = (DevConfigDialog) getDialog();
        DataSourceUtil.ensureDataSourceLoaded(dialog);
        Map<String, DataSourceMeta> map = dialog.getDataSourceMetaMap();
        DataSourceMeta currMeta = dialog.getCurrMeta();
        if (currMeta == null) {
            throw new BusinessException("请先选择数据源");
        }
        JButton setBaseBtn = dialog.getComponent(JButton.class, "setBaseBtn");
        if (currMeta.isDesign()) {
            UapNotifications.showInlineBalloon(setBaseBtn, "开发数据源 (design) 不能设为基准库", MessageType.WARNING);
            return;
        }
        for (DataSourceMeta meta : map.values()) {
            meta.setBase(meta == currMeta);
        }
        dialog.baseDataSourceCheckBox().setSelected(true);
        dialog.developmentDataSourceCheckBox().setSelected(false);
        DataSourceUtil.saveDesignDataSourceMeta(dialog);
        UapNotifications.showInlineBalloon(setBaseBtn, "已将 \"" + currMeta.getDataSourceName() + "\" 设为基准库", MessageType.INFO);
    }
}
