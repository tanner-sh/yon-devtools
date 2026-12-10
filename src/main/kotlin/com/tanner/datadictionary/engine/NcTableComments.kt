package com.tanner.datadictionary.engine;

import com.intellij.openapi.progress.ProgressIndicator;
import com.tanner.base.BusinessException;
import com.tanner.base.DbUtil;
import com.tanner.datadictionary.entity.TableInfo;
import org.jetbrains.annotations.Nullable;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

final class NcTableComments {

    // Keep IN lists below the Oracle 1000-expression limit for both engines.
    private static final int BATCH_SIZE = 900;

    private NcTableComments() {
    }

    static void apply(Connection connection, List<TableInfo> tables,
                      @Nullable ProgressIndicator indicator) {
        for (int start = 0; start < tables.size(); start += BATCH_SIZE) {
            List<TableInfo> batch = tables.subList(start, Math.min(start + BATCH_SIZE, tables.size()));
            List<Object> parameters = new ArrayList<>(batch.size());
            for (TableInfo table : batch) {
                parameters.add(key(table.getTableName()));
            }
            String placeholders = String.join(",", Collections.nCopies(parameters.size(), "?"));
            String sql = "SELECT UPPER(DEFAULTTABLENAME) AS TABLE_NAME, "
                    + "MAX(DISPLAYNAME) AS DISPLAYNAME FROM MD_CLASS "
                    + "WHERE UPPER(DEFAULTTABLENAME) IN (" + placeholders + ") "
                    + "GROUP BY UPPER(DEFAULTTABLENAME)";
            Map<String, String> comments = new HashMap<>();
            try {
                for (Map<String, Object> row : DbUtil.executeQuery(connection, sql, parameters, indicator)) {
                    String displayName = Objects.toString(row.get("DISPLAYNAME"), "");
                    if (!displayName.isEmpty()) {
                        comments.put(key(row.get("TABLE_NAME")), displayName);
                    }
                }
            } catch (BusinessException ignored) {
                // Plain schemas may lack MD_CLASS. Keep the database's own table comments.
                return;
            }
            for (TableInfo table : batch) {
                String comment = comments.get(key(table.getTableName()));
                if (comment != null) {
                    table.setComment(comment);
                }
            }
        }
    }

    private static String key(Object tableName) {
        return Objects.toString(tableName, "").toUpperCase(Locale.ROOT);
    }
}
