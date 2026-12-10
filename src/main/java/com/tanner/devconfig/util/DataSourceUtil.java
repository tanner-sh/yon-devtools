package com.tanner.devconfig.util;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.tanner.abs.AbstractDataSourceDialog;
import com.tanner.base.BusinessException;
import com.tanner.base.UapProjectEnvironment;
import com.tanner.dbdriver.entity.DatabaseDriverInfo;
import com.tanner.dbdriver.entity.DriverInfo;
import com.tanner.devconfig.DevConfigDialog;
import com.tanner.prop.entity.DataSourceMeta;
import com.tanner.prop.entity.ToolUtils;
import com.tanner.prop.xml.PropXml;
import com.tanner.ui.UapNotifications;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

import javax.swing.*;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.MessageFormat;
import java.util.Map;

/**
 * 数据源初始化工具类
 */
public class DataSourceUtil {

    public static void initDataSource(AbstractDataSourceDialog dialog) {
        dialog.beginDataSourceLoad();
        String homePath = getHomePath(dialog);
        if (StringUtils.isBlank(homePath)) {
            return;
        }
        try {
            DataSourceSnapshot snapshot = loadDataSourceSnapshot(homePath);
            applyDataSourceSnapshot(dialog, snapshot);
            dialog.markDataSourcesLoaded(homePath, snapshot.propXml());
            dialog.reportDataSourceLoadStatus("已加载 " + snapshot.sourceMetas().length + " 个数据源", false);
        } catch (Exception exception) {
            dialog.reportDataSourceLoadStatus("加载数据源配置失败：" + exception.getMessage(), true);
        }
    }

    public static void initDataSourceAsync(AbstractDataSourceDialog dialog) {
        long loadVersion = dialog.beginDataSourceLoad();
        String homePath = getHomePath(dialog);
        if (StringUtils.isBlank(homePath)) {
            setLoading(dialog, false);
            dialog.reportDataSourceLoadStatus("请选择包含 ierp/bin/prop.xml 的 NC Home 目录", false);
            return;
        }
        setLoading(dialog, true);
        dialog.reportDataSourceLoadStatus("正在读取数据源配置…", false);
        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            DataSourceSnapshot snapshot = null;
            Exception failure = null;
            try {
                snapshot = loadDataSourceSnapshot(homePath);
                if (dialog instanceof DevConfigDialog && snapshot.propXml() == null) {
                    throw new BusinessException("找不到数据源配置: " + homePath + "/ierp/bin/prop.xml");
                }
            } catch (Exception exception) {
                failure = exception;
            }
            DataSourceSnapshot finalSnapshot = snapshot;
            Exception finalFailure = failure;
            ApplicationManager.getApplication().invokeLater(() -> {
                if (dialog.isDialogDisposed()
                        || (dialog.getProjectContext() != null
                        && dialog.getProjectContext().isDisposed())) {
                    return;
                }
                if (!dialog.isCurrentDataSourceLoad(loadVersion)) {
                    return;
                }
                if (!Strings.CS.equals(homePath, getHomePath(dialog))) {
                    setLoading(dialog, false);
                    return;
                }
                try {
                    if (finalFailure != null) {
                        dialog.reportDataSourceLoadStatus(finalFailure.getMessage(), true);
                    } else {
                        applyDataSourceSnapshot(dialog, finalSnapshot);
                        if (dialog.isCurrentDataSourceLoad(loadVersion)) {
                            dialog.markDataSourcesLoaded(homePath, finalSnapshot.propXml());
                            dialog.reportDataSourceLoadStatus(
                                    "已加载 " + finalSnapshot.sourceMetas().length + " 个数据源", false);
                        }
                    }
                } catch (RuntimeException exception) {
                    dialog.reportDataSourceLoadStatus("更新数据源界面失败：" + exception.getMessage(), true);
                } finally {
                    if (dialog.isCurrentDataSourceLoad(loadVersion)) {
                        setLoading(dialog, false);
                    }
                }
            }, ModalityState.any());
        });
    }

    private static String getHomePath(AbstractDataSourceDialog dialog) {
        String homePath;
        if (dialog instanceof DevConfigDialog devConfigDialog) {
            homePath = devConfigDialog.homeField().getText();
        } else {
            homePath = UapProjectEnvironment.getInstance(dialog.getProjectContext()).getUapHomePath();
        }
        return homePath;
    }

    static DataSourceSnapshot loadDataSourceSnapshot(String homePath) throws Exception {
        PropXml propXml = new PropXml();
        DatabaseDriverInfo[] driverInfos = propXml.getDriverSet(homePath).getDatabase();
        DataSourceMeta[] sourceMetas = new DataSourceMeta[0];
        Path file = Path.of(homePath, "ierp", "bin", "prop.xml");
        byte[] content = null;
        if (Files.exists(file)) {
            content = Files.readAllBytes(file);
            sourceMetas = propXml.getDSMetaWithDesign(content, homePath);
        }
        return new DataSourceSnapshot(driverInfos, sourceMetas, content);
    }

    private static void applyDataSourceSnapshot(AbstractDataSourceDialog dialog,
                                                DataSourceSnapshot snapshot) {
        dialog.getDatabaseDriverInfoMap().clear();
        dialog.getDriverInfoMap().clear();
        dialog.getDataSourceMetaMap().clear();
        dialog.setCurrMeta(null);
        dialog.databaseTypeBox().setModel(new DefaultComboBoxModel<>());
        dialog.driverBox().setModel(new DefaultComboBoxModel<>());
        dialog.databaseBox().setModel(new DefaultComboBoxModel<>());
        fillCombo(dialog.databaseTypeBox(),
                snapshot.driverInfos(), dialog);
        fillCombo(dialog.databaseBox(),
                snapshot.sourceMetas(), dialog);
        JComboBox<String> dbBox = dialog.databaseBox();
        dbBox.setSelectedIndex(-1);
        if (dbBox.getItemCount() > 0) {
            dbBox.setSelectedIndex(0);
        }
    }

    private static void setLoading(AbstractDataSourceDialog dialog, boolean loading) {
        dialog.setDataSourceLoading(loading);
        for (String key : new String[]{
                "dbBox", "dbTypeBox", "driverBox",
                "hostText", "portText", "dbNameText", "oidText", "userText", "pwdText",
                "testBtn", "copyBtn", "delBtn", "setDevBtn", "setBaseBtn",
                "loadBtn"
        }) {
            JComponent component = dialog.getComponent(JComponent.class, key);
            if (component != null) {
                component.setEnabled(!loading);
            }
        }
        JComboBox<String> dbBox = dialog.databaseBox();
        if (loading && dbBox != null) {
            dialog.setCurrMeta(null);
            dialog.getDatabaseDriverInfoMap().clear();
            dialog.getDriverInfoMap().clear();
            dialog.getDataSourceMetaMap().clear();
            dialog.databaseTypeBox().setModel(new DefaultComboBoxModel<>());
            dialog.driverBox().setModel(new DefaultComboBoxModel<>());
            dbBox.setModel(new DefaultComboBoxModel<>(new String[]{"正在加载…"}));
            for (JTextField field : new JTextField[]{
                    dialog.hostField(), dialog.portField(), dialog.databaseNameField(),
                    dialog.oidField(), dialog.userField(), dialog.passwordField()
            }) {
                if (field != null) {
                    field.setText("");
                }
            }
            JCheckBox baseCheckBox = dialog.baseDataSourceCheckBox();
            JCheckBox devCheckBox = dialog.developmentDataSourceCheckBox();
            if (baseCheckBox != null) {
                baseCheckBox.setSelected(false);
            }
            if (devCheckBox != null) {
                devCheckBox.setSelected(false);
            }
        } else if (dbBox != null && dbBox.getItemCount() == 1
                && "正在加载…".equals(dbBox.getItemAt(0))) {
            dbBox.setModel(new DefaultComboBoxModel<>());
        }
    }

    record DataSourceSnapshot(DatabaseDriverInfo[] driverInfos,
                              DataSourceMeta[] sourceMetas, byte[] propXml) {
    }

    public static void fillCombo(JComboBox<String> combo, Object[] objects,
                                 AbstractDataSourceDialog dlg) {
        if (combo == dlg.databaseBox()) {
            dlg.getDataSourceMetaMap().clear();
        } else if (combo == dlg.databaseTypeBox()) {
            dlg.getDatabaseDriverInfoMap().clear();
        } else if (combo == dlg.driverBox()) {
            dlg.getDriverInfoMap().clear();
        }
        if (objects == null) {
            combo.setModel(new DefaultComboBoxModel<>());
            return;
        }
        String[] items = new String[objects.length];
        for (int i = 0; i < objects.length; i++) {
            Object obj = objects[i];
            items[i] = obj.toString();
            if (combo == dlg.databaseBox()) {
                dlg.getDataSourceMetaMap().put(items[i], (DataSourceMeta) obj);
            } else if (combo == dlg.databaseTypeBox()) {
                dlg.getDatabaseDriverInfoMap().put(items[i], (DatabaseDriverInfo) obj);
            } else if (combo == dlg.driverBox()) {
                dlg.getDriverInfoMap().put(items[i], (DriverInfo) obj);
            }
        }
        combo.setModel(new DefaultComboBoxModel<>(items));
    }

    /**
     * 更新当前选中数据源
     *
     * @param dlg
     */
    public static void syncCurrDataSourceValue(DevConfigDialog dlg) throws BusinessException {
        DataSourceMeta meta = dlg.getCurrMeta();
        if (meta == null) {
            throw new BusinessException("请选择数据源");
        }
        ConnectionSettings connection = getConnectionSettings(dlg);
        meta.setDatabaseUrl(connection.jdbcUrl());
        meta.setUser(connection.user());
        meta.setPassword(connection.password());
        meta.setDriverClassName(connection.driverClass());
        String databaseType = (String) dlg.databaseTypeBox().getSelectedItem();
        if (!Strings.CS.equals(databaseType, StringUtils.substringBefore(meta.getDatabaseType(), "-"))) {
            meta.setDatabaseType(databaseType);
        }
        meta.setOidMark(dlg.oidField().getText());
        dlg.getDataSourceMetaMap().put(meta.getDataSourceName(), meta);
    }

    public static ConnectionSettings getConnectionSettings(AbstractDataSourceDialog dialog)
            throws BusinessException {
        ensureDataSourceLoaded(dialog);
        DriverInfo driver = dialog.getDriverInfoMap().get(dialog.driverBox().getSelectedItem());
        if (driver == null || StringUtils.isBlank(driver.getDriverClass())) {
            throw new BusinessException("请选择数据库驱动");
        }
        String url = resolveConnectionUrl(dialog.getCurrMeta(), driver, dialog.hostField().getText(),
                dialog.portField().getText(), dialog.databaseNameField().getText());
        return new ConnectionSettings(getHomePath(dialog), driver.getDriverClass(), url,
                dialog.userField().getText(), dialog.passwordField().getText());
    }

    static String resolveConnectionUrl(DataSourceMeta meta, DriverInfo driver, String host,
                                       String port, String database) throws BusinessException {
        String original = meta != null && Strings.CS.equals(meta.getDriverClassName(), driver.getDriverClass())
                ? StringUtils.defaultIfBlank(meta.getDatabaseUrl(), null) : null;
        String template = StringUtils.defaultIfBlank(original, driver.getDriverUrl());
        if (StringUtils.isBlank(template)) {
            throw new BusinessException("数据库驱动缺少连接地址模板");
        }
        if (!ToolUtils.isJDBCUrl(template)) {
            if (original != null && Strings.CS.equals(ToolUtils.getODBCDBName(original), database)) {
                return original;
            }
            return ToolUtils.getODBCUrl(template, database);
        }
        String[] originalParts = ToolUtils.getJDBCInfo(template);
        if (original != null && host.equals(StringUtils.defaultString(originalParts[0]))
                && port.equals(StringUtils.defaultString(originalParts[1]))
                && database.equals(StringUtils.defaultString(originalParts[2]))) {
            return original;
        }
        if (originalParts[0] == null) {
            throw new BusinessException("无法使用主机、端口和库名编辑当前 JDBC 地址");
        }
        return ToolUtils.getJDBCUrl(template, database, host, port);
    }

    public record ConnectionSettings(String homePath, String driverClass, String jdbcUrl,
                                     String user, String password) {
        @Override
        public String toString() {
            return "ConnectionSettings[driverClass=" + driverClass + "]";
        }
    }

    private static String findDriverType(String driverClass, DriverInfo[] infos) {
        if (driverClass != null && infos != null) {
            for (DriverInfo info : infos) {
                if (driverClass.equals(info.getDriverClass())) {
                    return info.getDriverType();
                }
            }
        }
        return null;
    }

    /**
     * 填充数据源信息到界面
     *
     * @param dlg dlg
     */
    public static void fillDataSourceMeta(AbstractDataSourceDialog dlg) {
        DataSourceMeta meta = dlg.getCurrMeta();
        if (meta != null) {
            String type = StringUtils.substringBefore(meta.getDatabaseType(), "-");
            DatabaseDriverInfo data = dlg.getDatabaseDriverInfoMap().get(type);
            if (data != null) {
                dlg.databaseTypeBox().setSelectedItem(type);
                DriverInfo[] infos = data.getDatabase();
                fillCombo(dlg.driverBox(), infos, dlg);
                dlg.driverBox().setSelectedItem(findDriverType(meta.getDriverClassName(), infos));
            } else {
                dlg.databaseTypeBox().setSelectedIndex(-1);
                fillCombo(dlg.driverBox(), null, dlg);
                if (type != null) {
                    dlg.reportDataSourceLoadStatus(
                            MessageFormat.format("当前 NC Home 未找到数据库类型驱动定义：{0}", type), true);
                    UapNotifications.warn(dlg.getProjectContext(), "未找到驱动类型",
                            MessageFormat.format("当前 NC Home 未找到数据源类型：{0}", type));
                }
            }
            fillDBConnUrl(dlg, meta.getDatabaseUrl());
            dlg.oidField().setText((meta.getOidMark() != null) ? meta.getOidMark() : "XX");
            dlg.userField().setText((meta.getUser() != null) ? meta.getUser() : "sa");
            dlg.passwordField().setText(
                    (meta.getPassword() != null) ? meta.getPassword() : "sa");
            JCheckBox baseCheckBox = dlg.baseDataSourceCheckBox();
            JCheckBox devCheckBox = dlg.developmentDataSourceCheckBox();
            if (baseCheckBox != null) {
                baseCheckBox.setSelected(meta.isBase());
            }
            if (devCheckBox != null) {
                devCheckBox.setSelected(meta.isDesign());
            }
        }

    }

    /**
     * 填充数据库地址信息
     *
     * @param dlg dlg
     * @param url url
     */
    private static void fillDBConnUrl(AbstractDataSourceDialog dlg, String url) {
        if (ToolUtils.isJDBCUrl(url)) {
            String[] jdbc = ToolUtils.getJDBCInfo(url);
            dlg.hostField().setText(jdbc[0]);
            dlg.portField().setText(jdbc[1]);
            dlg.databaseNameField().setText(jdbc[2]);
        } else {
            dlg.hostField().setText("");
            dlg.portField().setText("");
            dlg.databaseNameField().setText(url == null ? "" : ToolUtils.getODBCDBName(url));
        }

    }

    public static void fillDBConnByInfo(AbstractDataSourceDialog dialog, String driverUrl) {
        if (ToolUtils.isJDBCUrl(driverUrl)) {
            String[] jdbc = ToolUtils.getJDBCInfo(driverUrl);
            dialog.portField().setText(jdbc[1]);
        } else {
            dialog.portField().setText("");
        }
    }


    /**
     * 数据源保存
     *
     * @param dlg dlg
     */
    public static void saveDesignDataSourceMeta(DevConfigDialog dlg) throws BusinessException {
        ensureDataSourceLoaded(dlg);
        try {
            if (dlg.getCurrMeta() != null) {
                syncCurrDataSourceValue(dlg);
            }
            String nchome = getHomePath(dlg);
            String filename = nchome + "/ierp/bin/prop.xml";
            File file = new File(filename);
            if (!file.exists()) {
                throw new BusinessException("找不到数据源配置: " + filename);
            }
            JComboBox<String> dbBox = dlg.databaseBox();
            DataSourceMeta[] metas = collectDataSourcesForSave(dbBox,
                    dlg.getDataSourceMetaMap());
            byte[] snapshot = dlg.getLoadedPropXml();
            if (snapshot == null) {
                throw new BusinessException("当前 NC Home 的 prop.xml 尚未成功加载");
            }
            byte[] updated = PropXml.saveMeta(filename, metas, nchome, snapshot);
            dlg.markDataSourcesLoaded(nchome, updated);
        } catch (Exception e) {
            if (e instanceof BusinessException businessException) {
                throw businessException;
            }
            throw new BusinessException("保存数据源配置失败:\n" + e.getMessage());
        }
    }

    public static void ensureDataSourceLoaded(AbstractDataSourceDialog dialog)
            throws BusinessException {
        if (dialog.isDataSourceLoading()) {
            throw new BusinessException("数据源配置正在加载，请稍候");
        }
        String homePath = getHomePath(dialog);
        if (StringUtils.isBlank(homePath)) {
            throw new BusinessException("请先设置 NC Home");
        }
        if (!dialog.isDataSourceLoadedFor(homePath)) {
            throw new BusinessException("当前 NC Home 的数据源配置尚未成功加载");
        }
    }

    static DataSourceMeta[] collectDataSourcesForSave(JComboBox<String> dbBox,
                                                       Map<String, DataSourceMeta> sourceMap)
            throws BusinessException {
        DataSourceMeta[] metas = new DataSourceMeta[dbBox.getItemCount()];
        for (int i = 0; i < metas.length; i++) {
            Object item = dbBox.getItemAt(i);
            metas[i] = sourceMap.get(String.valueOf(item));
            if (metas[i] == null) {
                throw new BusinessException("数据源列表与配置不一致: " + item);
            }
        }
        return metas;
    }

}
