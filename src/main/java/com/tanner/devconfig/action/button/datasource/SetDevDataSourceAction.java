package com.tanner.devconfig.action.button.datasource;

import com.intellij.openapi.ui.MessageType;
import com.tanner.abs.AbstractButtonAction;
import com.tanner.abs.AbstractDialog;
import com.tanner.base.BusinessException;
import com.tanner.devconfig.DevConfigDialog;
import com.tanner.devconfig.util.DataSourceUtil;
import com.tanner.prop.entity.DataSourceMeta;
import com.tanner.ui.UapNotifications;
import org.apache.commons.lang3.StringUtils;

import javax.swing.JButton;
import javax.swing.JComboBox;
import java.awt.event.ActionEvent;
import java.util.Map;

/**
 * 设为开发库
 */
public class SetDevDataSourceAction extends AbstractButtonAction {

    public SetDevDataSourceAction(AbstractDialog dialog) {
        super(dialog);
    }

    @Override
    public void doAction(ActionEvent event) throws BusinessException {
        DevConfigDialog dialog = (DevConfigDialog) getDialog();
        DataSourceUtil.ensureDataSourceLoaded(dialog);
        String dsname = (String) dialog.databaseBox().getSelectedItem();
        int index = dialog.databaseBox().getSelectedIndex();
        JButton setDevBtn = dialog.getComponent(JButton.class, "setDevBtn");
        if (index < 0 || "design".equals(dsname)) {
            UapNotifications.showInlineBalloon(setDevBtn, "当前已经是开发数据源 (design)", MessageType.INFO);
            return;
        }
        if (StringUtils.isNotBlank(dsname)) {
            try {
                DataSourceUtil.syncCurrDataSourceValue(dialog);
                Map<String, DataSourceMeta> dataSourceMetaMap = dialog.getDataSourceMetaMap();
                DataSourceMeta meta = (DataSourceMeta) dataSourceMetaMap.get(dsname).clone();
                meta.setDataSourceName("design");
                meta.setBase(false);
                JComboBox<String> dbBox = dialog.databaseBox();
                boolean hasDesign = dataSourceMetaMap.containsKey("design");
                dataSourceMetaMap.put("design", meta);
                if (!hasDesign) {
                    dbBox.insertItemAt("design", 0);
                }
                dbBox.setSelectedItem("design");
                DataSourceUtil.saveDesignDataSourceMeta(dialog);
                UapNotifications.showInlineBalloon(setDevBtn, "已将 \"" + dsname + "\" 同步为开发数据源 (design)", MessageType.INFO);
            } catch (CloneNotSupportedException e) {
                throw new BusinessException("复制 design 数据源失败: " + e.getMessage());
            }
        }
    }
}
