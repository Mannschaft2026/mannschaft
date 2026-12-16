package com.mannschaft.app.effortrecord.migration;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/** 全量適用で追加される列とは独立して、既存 users 行の全列を比較する。 */
record ExistingUsersSnapshot(List<String> columns, List<List<String>> rows) {
    static ExistingUsersSnapshot capture(Connection connection) throws SQLException {
        var columns = new ArrayList<String>();
        try (var statement = connection.createStatement();
             var result = statement.executeQuery("SELECT * FROM users WHERE 1 = 0")) {
            var metadata = result.getMetaData();
            for (int column = 1; column <= metadata.getColumnCount(); column++) {
                columns.add("`" + metadata.getColumnName(column).replace("`", "``") + "`");
            }
        }
        return new ExistingUsersSnapshot(columns, read(connection, columns));
    }

    List<List<String>> readCurrentRows(Connection connection) throws SQLException {
        return read(connection, columns);
    }

    private static List<List<String>> read(Connection connection, List<String> columns) throws SQLException {
        var rows = new ArrayList<List<String>>();
        var hex = HexFormat.of();
        try (var statement = connection.createStatement();
             var result = statement.executeQuery("SELECT " + String.join(", ", columns) + " FROM users ORDER BY id")) {
            while (result.next()) {
                var row = new ArrayList<String>(columns.size());
                for (int column = 1; column <= columns.size(); column++) {
                    var value = result.getBytes(column);
                    row.add(value == null ? null : hex.formatHex(value));
                }
                rows.add(row);
            }
        }
        return rows;
    }
}
