package com.tanner.devconfig.action.button.datasource;

import com.intellij.openapi.ui.InputValidatorEx;
import com.intellij.openapi.ui.MessageType;
import com.intellij.openapi.ui.Messages;
import com.tanner.abs.AbstractButtonAction;
import com.tanner.abs.AbstractDialog;
import com.tanner.base.BusinessException;
import com.tanner.devconfig.DevConfigDialog;
import com.tanner.devconfig.util.DataSourceUtil;
import com.tanner.prop.entity.DataSourceMeta;
import com.tanner.ui.UapNotifications;
import org.apache.commons.lang3.StringUtils;
import org.jetbrains.annotations.Nullable;

import javax.swing.JButton;
import javax.swing.JComboBox;
import java.awt.event.ActionEvent;

/**
 * 复制数据源（使用 IntelliJ 原生带实时校验的输入弹窗）
 */
public class CopyDataSourceAction extends AbstractButtonAction {

    public CopyDataSourceAction(AbstractDialog dialog) {
        super(dialog);
    }

    @Override
    public void doAction(ActionEvent event) throws BusinessException {
        DevConfigDialog dialog = (DevConfigDialog) getDialog();
        DataSourceUtil.ensureDataSourceLoaded(dialog);
        DataSourceMeta current = dialog.getCurrMeta();
        if (current == null) {
            throw new BusinessException("请先选择要复制的数据源");
        }
        String suggestedName = current.getDataSourceName() + "_copy";
        int suffix = 2;
        while (dialog.getDataSourceMetaMap().containsKey(suggestedName)) {
            suggestedName = current.getDataSourceName() + "_copy" + suffix++;
        }

        String newName = Messages.showInputDialog(
                dialog.getContentPane(),
                "请输入新数据源名称：",
                "复制数据源",
                null,
                suggestedName,
                new InputValidatorEx() {
                    @Override
                    public @Nullable String getErrorText(String inputString) {
                        String trimmed = StringUtils.trimToEmpty(inputString);
                        if (trimmed.isEmpty()) {
                            return "数据源名称不能为空";
                        }
                        if (!trimmed.matches("[A-Za-z0-9_.-]+")) {
                            return "数据源名称仅支持字母、数字、下划线、点或短横线";
                        }
                        if (dialog.getDataSourceMetaMap().containsKey(trimmed)) {
                            return "数据源名称已存在";
                        }
                        return null;
                    }

                    @Override
                    public boolean checkInput(String inputString) {
                        return getErrorText(inputString) == null;
                    }

                    @Override
                    public boolean canClose(String inputString) {
                        return checkInput(inputString);
                    }
                }
        );
        if (StringUtils.isBlank(newName)) {
            return;
        }
        String trimmedName = newName.trim();
        try {
            DataSourceMeta newMeta = (DataSourceMeta) current.clone();
            newMeta.setBase(false);
            newMeta.setDataSourceName(trimmedName);
            dialog.getDataSourceMetaMap().put(trimmedName, newMeta);
            JComboBox<String> box = dialog.databaseBox();
            box.addItem(trimmedName);
            box.setSelectedItem(trimmedName);
            dialog.setCurrMeta(newMeta);
            dialog.developmentDataSourceCheckBox().setSelected("design".equals(trimmedName));
            dialog.baseDataSourceCheckBox().setSelected(false);
            DataSourceUtil.saveDesignDataSourceMeta(dialog);
            JButton copyBtn = dialog.getComponent(JButton.class, "copyBtn");
            UapNotifications.showInlineBalloon(copyBtn, "已复制数据源：" + trimmedName, MessageType.INFO);
        } catch (CloneNotSupportedException e) {
            throw new BusinessException("复制数据源失败：" + e.getMessage());
        }
    }

}
