package com.mannschaft.app.common.authzpatrol;

import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;

/**
 * 巡回 1 組（shard）が作った行の台帳と後始末（戦役 CMP-261216-0851 第2段、AC-4・AC-5）。
 *
 * <p><b>記録</b>: 巡回が作ったチーム・組織・利用者の ID（{@link #recordTeam} など）と、資源隊が足す実在資源の行
 * （{@link #recordRow}・{@link #registerOwned}）を、作った時点で記録する。後始末と状態比較（{@link PatrolStateGuard}）は
 * <b>記録した識別子の集合だけ</b>を対象にする。記録のない既存行は、消さず・変えない。</p>
 *
 * <p><b>後始末</b>（{@link #cleanup}）: ①登録した資源の行 ②記録した識別子を持つ全テーブルの行（利用者・チーム・組織・スコープ列）
 * ③巡回の最中に増えた一時的な行（{@link #registerEphemeral}。既定は {@code error_reports} と子表）④利用者・チーム・組織の本体、の順に消し、
 * 最後に何も残っていないことを確かめる（残れば例外）。何度呼んでも安全で、途中で例外になる準備・巡回でも {@link #guarded} が必ず呼ぶ。</p>
 *
 * <h2>拡張点（後続の資源隊）</h2>
 * <ul>
 *   <li>{@link #registerOwned(String, String)}: テーブルと「巡回が作った行」を選ぶ条件（{@code {users}} {@code {teams}} {@code {orgs}}
 *       を ID 列に置換）を登録する。後始末の対象と、状態比較（UPDATE・論理削除・物理削除・INSERT の検出）の対象になる。</li>
 *   <li>{@link #recordRow(String, String, Object)}: 条件で選べない行を主キーで記録する（後始末と状態比較の対象）。</li>
 *   <li>{@link #registerEphemeral(String, String, String)}: 巡回の最中に勝手に増える行（要求の記録など）のテーブル。作成時の最大 ID より後の行を消す。</li>
 * </ul>
 */
final class PatrolSandbox {

    private final JdbcTemplate jdbc;
    private final Set<Long> users = new LinkedHashSet<>();
    private final Set<Long> teams = new LinkedHashSet<>();
    private final Set<Long> orgs = new LinkedHashSet<>();
    /** table → 「巡回が作った行」を選ぶ条件（プレースホルダつき）。 */
    private final Map<String, String> owned = new LinkedHashMap<>();
    /** table → 主キー列 → 記録した主キー。 */
    private final Map<String, Map<String, Set<Object>>> recorded = new LinkedHashMap<>();
    /** table → [主キー列, 作成時の最大 ID, 子表の外部キー列（null 可）]。 */
    private final Map<String, Object[]> ephemeral = new LinkedHashMap<>();
    private final PatrolStateGuard guard;
    private boolean cleaned;

    PatrolSandbox(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.guard = new PatrolStateGuard(jdbc, this);
        registerEphemeral("error_reports", "id", "error_report_id");
    }

    // ---- 記録 ------------------------------------------------------------

    void recordUser(long id) {
        users.add(id);
    }

    void recordTeam(long id) {
        teams.add(id);
    }

    void recordOrg(long id) {
        orgs.add(id);
    }

    /** 「巡回が作った行」を条件で登録する。{@code where} は {@code {users}}・{@code {teams}}・{@code {orgs}} を ID の列挙に置換する。 */
    void registerOwned(String table, String where) {
        owned.put(table, where);
    }

    /** 条件で選べない行を主キー（単一列）で記録する。 */
    void recordRow(String table, String idColumn, Object id) {
        recorded.computeIfAbsent(table, k -> new LinkedHashMap<>()).computeIfAbsent(idColumn, k -> new LinkedHashSet<>()).add(id);
    }

    /** 巡回の最中に勝手に増える行のテーブル（作成時点の最大 ID より後を後始末で消す）。子表があれば外部キー列を指定。 */
    void registerEphemeral(String table, String idColumn, String childColumn) {
        Long max = jdbc.queryForObject("SELECT COALESCE(MAX(`" + idColumn + "`), 0) FROM `" + table + "`", Long.class);
        ephemeral.put(table, new Object[]{idColumn, max == null ? 0L : max, childColumn});
    }

    PatrolScope scope() {
        return new PatrolScope(List.copyOf(users), List.copyOf(teams), List.copyOf(orgs));
    }

    PatrolStateGuard guard() {
        return guard;
    }

    Map<String, String> ownedTables() {
        return owned;
    }

    Map<String, Map<String, Set<Object>>> recordedRows() {
        return recorded;
    }

    // ---- 後始末 ----------------------------------------------------------

    /** 本体を実行し、例外になれば後始末してから投げ直す（準備途中・読み取り途中・書き込み途中のどこで落ちても残さない）。 */
    <T> T guarded(Callable<T> body) throws Exception {
        try {
            return body.call();
        } catch (Throwable t) {
            try {
                cleanup();
            } catch (RuntimeException cleanupFailure) {
                t.addSuppressed(cleanupFailure);
            }
            if (t instanceof Exception e) {
                throw e;
            }
            throw (Error) t;
        }
    }

    /** 巡回が作った行をすべて消し、残りが無いことを確かめる。何度呼んでもよい。 */
    synchronized void cleanup() {
        if (cleaned) {
            return;
        }
        PatrolScope scope = scope();
        jdbc.execute((ConnectionCallback<Void>) con -> {
            try (Statement st = con.createStatement()) {
                st.execute("SET FOREIGN_KEY_CHECKS = 0");
                try {
                    deleteAll(con, st, scope);
                } finally {
                    st.execute("SET FOREIGN_KEY_CHECKS = 1");
                }
            }
            return null;
        });
        List<String> residue = residue();
        if (!residue.isEmpty()) {
            throw new IllegalStateException("巡回の後始末の後に、巡回が作った行が残っている: " + residue);
        }
        cleaned = true;
    }

    private void deleteAll(Connection con, Statement st, PatrolScope scope) throws SQLException {
        for (Map.Entry<String, String> e : owned.entrySet()) {
            st.executeUpdate("DELETE FROM `" + e.getKey() + "` WHERE " + scope.expand(e.getValue()));
        }
        for (Map.Entry<String, Map<String, Set<Object>>> t : recorded.entrySet()) {
            for (Map.Entry<String, Set<Object>> c : t.getValue().entrySet()) {
                st.executeUpdate("DELETE FROM `" + t.getKey() + "` WHERE `" + c.getKey() + "` IN (" + literals(c.getValue()) + ")");
            }
        }
        for (Map.Entry<String, Object[]> e : ephemeral.entrySet()) {
            String idCol = (String) e.getValue()[0];
            long baseline = (Long) e.getValue()[1];
            String child = (String) e.getValue()[2];
            if (child != null) {
                for (String childTable : tablesWithColumn(con, child)) {
                    st.executeUpdate("DELETE FROM `" + childTable + "` WHERE `" + child + "` IN (SELECT `" + idCol + "` FROM `"
                            + e.getKey() + "` WHERE `" + idCol + "` > " + baseline + ")");
                }
            }
            st.executeUpdate("DELETE FROM `" + e.getKey() + "` WHERE `" + idCol + "` > " + baseline);
        }
        for (Map.Entry<String, Set<String>> t : tablesWithScopeColumns(con).entrySet()) {
            String where = scope.ownerWhere(t.getValue());
            if (where != null) {
                st.executeUpdate("DELETE FROM `" + t.getKey() + "` WHERE " + where);
            }
        }
        st.executeUpdate("DELETE FROM users WHERE id IN (" + scope.usersCsv() + ")");
        st.executeUpdate("DELETE FROM teams WHERE id IN (" + scope.teamsCsv() + ")");
        st.executeUpdate("DELETE FROM organizations WHERE id IN (" + scope.orgsCsv() + ")");
    }

    /** 巡回が作った行が残っているテーブルと件数（後始末の検算。試験からも呼ぶ）。 */
    List<String> residue() {
        PatrolScope scope = scope();
        List<String> out = new ArrayList<>();
        jdbc.execute((ConnectionCallback<Void>) con -> {
            try (Statement st = con.createStatement()) {
                for (Map.Entry<String, Set<String>> t : tablesWithScopeColumns(con).entrySet()) {
                    String where = scope.ownerWhere(t.getValue());
                    if (where != null) {
                        count(st, t.getKey(), where, out);
                    }
                }
                count(st, "users", "id IN (" + scope.usersCsv() + ")", out);
                count(st, "teams", "id IN (" + scope.teamsCsv() + ")", out);
                count(st, "organizations", "id IN (" + scope.orgsCsv() + ")", out);
                for (Map.Entry<String, String> e : owned.entrySet()) {
                    count(st, e.getKey(), scope.expand(e.getValue()), out);
                }
                for (Map.Entry<String, Map<String, Set<Object>>> t : recorded.entrySet()) {
                    for (Map.Entry<String, Set<Object>> c : t.getValue().entrySet()) {
                        count(st, t.getKey(), "`" + c.getKey() + "` IN (" + literals(c.getValue()) + ")", out);
                    }
                }
                for (Map.Entry<String, Object[]> e : ephemeral.entrySet()) {
                    count(st, e.getKey(), "`" + e.getValue()[0] + "` > " + e.getValue()[1], out);
                }
            }
            return null;
        });
        return out;
    }

    private static void count(Statement st, String table, String where, List<String> out) throws SQLException {
        try (var rs = st.executeQuery("SELECT COUNT(*) FROM `" + table + "` WHERE " + where)) {
            rs.next();
            if (rs.getLong(1) > 0) {
                out.add(table + "=" + rs.getLong(1));
            }
        }
    }

    // ---- スキーマ調べ ----------------------------------------------------

    static String literals(Collection<?> values) {
        if (values.isEmpty()) {
            return "NULL";
        }
        List<String> parts = new ArrayList<>();
        for (Object v : values) {
            parts.add(v instanceof Number ? v.toString() : "'" + v.toString().replace("'", "''") + "'");
        }
        return String.join(",", parts);
    }

    /** 利用者・チーム・組織・スコープ（種別 + ID）の列を持つ基底表と、その列の集合。 */
    static Map<String, Set<String>> tablesWithScopeColumns(Connection con) throws SQLException {
        Map<String, Set<String>> result = new LinkedHashMap<>();
        try (Statement st = con.createStatement();
             var rs = st.executeQuery("SELECT c.table_name, c.column_name FROM information_schema.columns c "
                     + "JOIN information_schema.tables t ON t.table_schema = c.table_schema AND t.table_name = c.table_name "
                     + "WHERE c.table_schema = DATABASE() AND t.table_type = 'BASE TABLE' "
                     + "AND c.column_name IN ('user_id','team_id','organization_id','scope_type','scope_id') "
                     + "ORDER BY c.table_name")) {
            while (rs.next()) {
                result.computeIfAbsent(rs.getString(1), k -> new LinkedHashSet<>()).add(rs.getString(2));
            }
        }
        result.values().removeIf(cols -> !(cols.contains("user_id") || cols.contains("team_id")
                || cols.contains("organization_id") || (cols.contains("scope_type") && cols.contains("scope_id"))));
        return result;
    }

    private static List<String> tablesWithColumn(Connection con, String column) throws SQLException {
        List<String> tables = new ArrayList<>();
        try (var ps = con.prepareStatement("SELECT c.table_name FROM information_schema.columns c "
                + "JOIN information_schema.tables t ON t.table_schema = c.table_schema AND t.table_name = c.table_name "
                + "WHERE c.table_schema = DATABASE() AND t.table_type = 'BASE TABLE' AND c.column_name = ?")) {
            ps.setString(1, column);
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    tables.add(rs.getString(1));
                }
            }
        }
        return tables;
    }

    /** 全テーブルの行数（巡回の前後比較用。{@code WRITE_ROWS_CHANGED} と後始末の対照試験が使う）。 */
    static Map<String, Long> rowCounts(JdbcTemplate jdbc) {
        List<String> tables = jdbc.queryForList("SELECT table_name FROM information_schema.tables "
                + "WHERE table_schema = DATABASE() AND table_type = 'BASE TABLE'", String.class);
        Map<String, Long> counts = new TreeMap<>();
        for (String t : tables) {
            counts.put(t, jdbc.queryForObject("SELECT COUNT(*) FROM `" + t + "`", Long.class));
        }
        return counts;
    }
}
