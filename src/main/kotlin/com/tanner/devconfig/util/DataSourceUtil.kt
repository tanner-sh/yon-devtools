package com.tanner.devconfig.util;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.tanner.base.BusinessException;
import com.tanner.dbdriver.entity.DatabaseDriverInfo;
import com.tanner.dbdriver.entity.DriverInfo;
import com.tanner.devconfig.ui.DataSourceViewHost;
import com.tanner.prop.entity.DataSourceMeta;
import com.tanner.prop.entity.ToolUtils;
import com.intellij.openapi.util.text.StringUtil;
import com.tanner.prop.xml.PropXml;
import com.tanner.ui.UapNotifications;

import javax.swing.*;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.MessageFormat;
import java.util.Map;
import java.util.Objects;

/**
 * 数据源初始化工具类
 */
public class DataSourceUtil {

    public static void initDataSource(DataSourceViewHost host) {
        host.beginDataSourceLoad();
        String homePath = host.resolveHomePath();
        if (StringUtil.isEmptyOrSpaces(homePath)) {
            return;
        }
        try {
            DataSourceSnapshot snapshot = loadDataSourceSnapshot(homePath);
            applyDataSourceSnapshot(host, snapshot);
            host.markDataSourcesLoaded(homePath, snapshot.propXml());
            host.reportDataSourceLoadStatus("已加载 " + snapshot.sourceMetas().length + " 个数据源", false);
        } catch (Exception exception) {
            host.reportDataSourceLoadStatus("加载数据源配置失败：" + exception.getMessage(), true);
        }
    }

    public static void initDataSourceAsync(DataSourceViewHost host) {
        long loadVersion = host.beginDataSourceLoad();
        String homePath = host.resolveHomePath();
        if (StringUtil.isEmptyOrSpaces(homePath)) {
            setLoading(host, false);
            host.reportDataSourceLoadStatus("请选择包含 ierp/bin/prop.xml 的 NC Home 目录", false);
            return;
        }
        setLoading(host, true);
        host.reportDataSourceLoadStatus("正在读取数据源配置…", false);
        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            DataSourceSnapshot snapshot = null;
            Exception failure = null;
            try {
                snapshot = loadDataSourceSnapshot(homePath);
                if (host.getRequirePropXmlFile() && snapshot.propXml() == null) {
                    throw new BusinessException("找不到数据源配置: " + homePath + "/ierp/bin/prop.xml");
                }
            } catch (Exception exception) {
                failure = exception;
            }
            DataSourceSnapshot finalSnapshot = snapshot;
            Exception finalFailure = failure;
            ApplicationManager.getApplication().invokeLater(() -> {
                if (host.isHostDisposed()
                        || (host.getProjectContext() != null
                        && host.getProjectContext().isDisposed())) {
                    return;
                }
                if (!host.isCurrentDataSourceLoad(loadVersion)) {
                    return;
                }
                if (!Objects.equals(homePath, host.resolveHomePath())) {
                    setLoading(host, false);
                    return;
                }
                try {
                    if (finalFailure != null) {
                        host.reportDataSourceLoadStatus(finalFailure.getMessage(), true);
                    } else {
                        applyDataSourceSnapshot(host, finalSnapshot);
                        if (host.isCurrentDataSourceLoad(loadVersion)) {
                            host.markDataSourcesLoaded(homePath, finalSnapshot.propXml());
                            host.reportDataSourceLoadStatus(
                                    "已加载 " + finalSnapshot.sourceMetas().length + " 个数据源", false);
                        }
                    }
                } catch (RuntimeException exception) {
                    host.reportDataSourceLoadStatus("更新数据源界面失败：" + exception.getMessage(), true);
                } finally {
                    if (host.isCurrentDataSourceLoad(loadVersion)) {
                        setLoading(host, false);
                    }
                }
            }, ModalityState.any());
        });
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

    private static void applyDataSourceSnapshot(DataSourceViewHost host,
                                                DataSourceSnapshot snapshot) {
        host.getDatabaseDriverInfoMap().clear();
        host.getDriverInfoMap().clear();
        host.getDataSourceMetaMap().clear();
        host.setCurrMeta(null);
        host.databaseTypeBox().setModel(new DefaultComboBoxModel<>());
        host.driverBox().setModel(new DefaultComboBoxModel<>());
        host.databaseBox().setModel(new DefaultComboBoxModel<>());
        fillCombo(host.databaseTypeBox(),
                snapshot.driverInfos(), host);
        fillCombo(host.databaseBox(),
                snapshot.sourceMetas(), host);
        JComboBox<String> dbBox = host.databaseBox();
        dbBox.setSelectedIndex(-1);
        if (dbBox.getItemCount() > 0) {
            dbBox.setSelectedIndex(0);
        }
    }

    private static void setLoading(DataSourceViewHost host, boolean loading) {
        host.setDataSourceLoading(loading);
        host.setControlsEnabled(!loading);
        JComboBox<String> dbBox = host.databaseBox();
        if (loading && dbBox != null) {
            host.setCurrMeta(null);
            host.getDatabaseDriverInfoMap().clear();
            host.getDriverInfoMap().clear();
            host.getDataSourceMetaMap().clear();
            host.databaseTypeBox().setModel(new DefaultComboBoxModel<>());
            host.driverBox().setModel(new DefaultComboBoxModel<>());
            dbBox.setModel(new DefaultComboBoxModel<>(new String[]{"正在加载…"}));
            for (JTextField field : new JTextField[]{
                    host.hostField(), host.portField(), host.databaseNameField(),
                    host.oidField(), host.userField(), host.passwordField()
            }) {
                if (field != null) {
                    field.setText("");
                }
            }
            JCheckBox baseCheckBox = host.baseDataSourceCheckBox();
            JCheckBox devCheckBox = host.developmentDataSourceCheckBox();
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
                                 DataSourceViewHost host) {
        if (combo == host.databaseBox()) {
            host.getDataSourceMetaMap().clear();
        } else if (combo == host.databaseTypeBox()) {
            host.getDatabaseDriverInfoMap().clear();
        } else if (combo == host.driverBox()) {
            host.getDriverInfoMap().clear();
        }
        if (objects == null) {
            combo.setModel(new DefaultComboBoxModel<>());
            return;
        }
        String[] items = new String[objects.length];
        for (int i = 0; i < objects.length; i++) {
            Object obj = objects[i];
            items[i] = obj.toString();
            if (combo == host.databaseBox()) {
                host.getDataSourceMetaMap().put(items[i], (DataSourceMeta) obj);
            } else if (combo == host.databaseTypeBox()) {
                host.getDatabaseDriverInfoMap().put(items[i], (DatabaseDriverInfo) obj);
            } else if (combo == host.driverBox()) {
                host.getDriverInfoMap().put(items[i], (DriverInfo) obj);
            }
        }
        combo.setModel(new DefaultComboBoxModel<>(items));
    }

    public static void syncCurrDataSourceValue(DataSourceViewHost host) throws BusinessException {
        DataSourceMeta meta = host.getCurrMeta();
        if (meta == null) {
            throw new BusinessException("请选择数据源");
        }
        ConnectionSettings connection = getConnectionSettings(host);
        meta.setDatabaseUrl(connection.jdbcUrl());
        meta.setUser(connection.user());
        meta.setPassword(connection.password());
        meta.setDriverClassName(connection.driverClass());
        String databaseType = (String) host.databaseTypeBox().getSelectedItem();
        if (!Objects.equals(databaseType, substringBefore(meta.getDatabaseType(), "-"))) {
            meta.setDatabaseType(databaseType);
        }
        meta.setOidMark(host.oidField().getText());
        host.getDataSourceMetaMap().put(meta.getDataSourceName(), meta);
    }

    public static ConnectionSettings getConnectionSettings(DataSourceViewHost host)
            throws BusinessException {
        ensureDataSourceLoaded(host);
        DriverInfo driver = host.getDriverInfoMap().get(host.driverBox().getSelectedItem());
        if (driver == null || StringUtil.isEmptyOrSpaces(driver.getDriverClass())) {
            throw new BusinessException("请选择数据库驱动");
        }
        String url = resolveConnectionUrl(host.getCurrMeta(), driver, host.hostField().getText(),
                host.portField().getText(), host.databaseNameField().getText());
        return new ConnectionSettings(host.resolveHomePath(), driver.getDriverClass(), url,
                host.userField().getText(), host.passwordField().getText());
    }

    static String resolveConnectionUrl(DataSourceMeta meta, DriverInfo driver, String host,
                                       String port, String database) throws BusinessException {
        String original = meta != null && Objects.equals(meta.getDriverClassName(), driver.getDriverClass())
                ? defaultIfBlank(meta.getDatabaseUrl(), null) : null;
        String template = defaultIfBlank(original, driver.getDriverUrl());
        if (StringUtil.isEmptyOrSpaces(template)) {
            throw new BusinessException("数据库驱动缺少连接地址模板");
        }
        if (!ToolUtils.isJDBCUrl(template)) {
            if (original != null && Objects.equals(ToolUtils.getODBCDBName(original), database)) {
                return original;
            }
            return ToolUtils.getODBCUrl(template, database);
        }
        String[] originalParts = ToolUtils.getJDBCInfo(template);
        if (original != null && host.equals(Objects.toString(originalParts[0], ""))
                && port.equals(Objects.toString(originalParts[1], ""))
                && database.equals(Objects.toString(originalParts[2], ""))) {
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

    public static void fillDataSourceMeta(DataSourceViewHost host) {
        DataSourceMeta meta = host.getCurrMeta();
        if (meta != null) {
            String type = substringBefore(meta.getDatabaseType(), "-");
            DatabaseDriverInfo data = host.getDatabaseDriverInfoMap().get(type);
            if (data != null) {
                host.databaseTypeBox().setSelectedItem(type);
                DriverInfo[] infos = data.getDatabase();
                fillCombo(host.driverBox(), infos, host);
                host.driverBox().setSelectedItem(findDriverType(meta.getDriverClassName(), infos));
            } else {
                host.databaseTypeBox().setSelectedIndex(-1);
                fillCombo(host.driverBox(), null, host);
                if (type != null) {
                    host.reportDataSourceLoadStatus(
                            MessageFormat.format("当前 NC Home 未找到数据库类型驱动定义：{0}", type), true);
                    UapNotifications.warn(host.getProjectContext(), "未找到驱动类型",
                            MessageFormat.format("当前 NC Home 未找到数据源类型：{0}", type));
                }
            }
            fillDBConnUrl(host, meta.getDatabaseUrl());
            host.oidField().setText((meta.getOidMark() != null) ? meta.getOidMark() : "XX");
            host.userField().setText((meta.getUser() != null) ? meta.getUser() : "sa");
            host.passwordField().setText(
                    (meta.getPassword() != null) ? meta.getPassword() : "sa");
            JCheckBox baseCheckBox = host.baseDataSourceCheckBox();
            JCheckBox devCheckBox = host.developmentDataSourceCheckBox();
            if (baseCheckBox != null) {
                baseCheckBox.setSelected(meta.isBase());
            }
            if (devCheckBox != null) {
                devCheckBox.setSelected(meta.isDesign());
            }
        }
    }

    private static void fillDBConnUrl(DataSourceViewHost host, String url) {
        if (ToolUtils.isJDBCUrl(url)) {
            String[] jdbc = ToolUtils.getJDBCInfo(url);
            host.hostField().setText(jdbc[0]);
            host.portField().setText(jdbc[1]);
            host.databaseNameField().setText(jdbc[2]);
        } else {
            host.hostField().setText("");
            host.portField().setText("");
            host.databaseNameField().setText(url == null ? "" : ToolUtils.getODBCDBName(url));
        }
    }

    public static void fillDBConnByInfo(DataSourceViewHost host, String driverUrl) {
        if (ToolUtils.isJDBCUrl(driverUrl)) {
            String[] jdbc = ToolUtils.getJDBCInfo(driverUrl);
            host.portField().setText(jdbc[1]);
        } else {
            host.portField().setText("");
        }
    }

    public static void saveDesignDataSourceMeta(DataSourceViewHost host) throws BusinessException {
        ensureDataSourceLoaded(host);
        try {
            if (host.getCurrMeta() != null) {
                syncCurrDataSourceValue(host);
            }
            String nchome = host.resolveHomePath();
            String filename = nchome + "/ierp/bin/prop.xml";
            File file = new File(filename);
            if (!file.exists()) {
                throw new BusinessException("找不到数据源配置: " + filename);
            }
            JComboBox<String> dbBox = host.databaseBox();
            DataSourceMeta[] metas = collectDataSourcesForSave(dbBox,
                    host.getDataSourceMetaMap());
            byte[] snapshot = host.getLoadedPropXml();
            if (snapshot == null) {
                throw new BusinessException("当前 NC Home 的 prop.xml 尚未成功加载");
            }
            byte[] updated = PropXml.saveMeta(filename, metas, nchome, snapshot);
            host.markDataSourcesLoaded(nchome, updated);
        } catch (Exception e) {
            if (e instanceof BusinessException businessException) {
                throw businessException;
            }
            throw new BusinessException("保存数据源配置失败:\n" + e.getMessage());
        }
    }

    public static void ensureDataSourceLoaded(DataSourceViewHost host)
            throws BusinessException {
        if (host.isDataSourceLoading()) {
            throw new BusinessException("数据源配置正在加载，请稍候");
        }
        String homePath = host.resolveHomePath();
        if (StringUtil.isEmptyOrSpaces(homePath)) {
            throw new BusinessException("请先设置 NC Home");
        }
        if (!host.isDataSourceLoadedFor(homePath)) {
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

    private static String defaultIfBlank(String str, String defaultStr) {
        return StringUtil.isEmptyOrSpaces(str) ? defaultStr : str;
    }

    private static String substringBefore(String str, String separator) {
        if (str == null || str.isEmpty()) {
            return str;
        }
        int pos = str.indexOf(separator);
        return pos == -1 ? str : str.substring(0, pos);
    }

}
