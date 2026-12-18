package com.mannschaft.app.common.authzpatrol;

import com.mannschaft.app.common.authzpatrol.PatrolEngine.PatrolStateRestoreException;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.WriteGuard;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 書き込み要求の前後で、巡回が作った資源の内容（行の集合と行ごとのハッシュ）を比べ、変わっていたら要求前へ復元する
 * （戦役 CMP-261216-0851 第2段、AC-5）。実体は {@link PatrolSandbox} が記録した識別子の集合だけ。
 *
 * <h2>見るもの</h2>
 * <ul>
 *   <li>既定: 利用者・チーム・組織の本体と、{@code memberships}・{@code user_roles} のうち巡回の持ち物（{@link PatrolScope}）。</li>
 *   <li>資源隊が {@link PatrolSandbox#registerOwned}・{@link PatrolSandbox#recordRow} で足した実在資源の行。</li>
 * </ul>
 * <p>要求ごとに {@code begin()} で全行（全列の値）を取り、{@code end()} で取り直して比べる。差は次のとおり説明する:
 * INSERT（行が増えた）、物理削除（行が減った）、論理削除（{@code deleted_at} が NULL から値になった）、UPDATE（そのほかの列が変わった）。
 * 差があれば、要求前の行の値へ戻す（増えた行は削除、減った行は INSERT、変わった行は UPDATE）。戻したあと取り直して要求前と一致しなければ
 * {@link PatrolStateRestoreException}（当該の組を失敗として中断する）。</p>
 *
 * <p>記録のない既存行・未登録のテーブルは見ない（消えも変わりもしない代わりに、検出もしない）。未登録テーブルの増減は、
 * 組の終了時の全テーブル行数比較（{@code WRITE_ROWS_CHANGED}）だけが拾う。</p>
 */
final class PatrolStateGuard implements WriteGuard {

    /** 取得した 1 行。 */
    record Row(Map<String, Object> columns, String hash) {
    }

    /** 全監視テーブルの行（table → 主キー文字列 → 行）。 */
    record Snapshot(Map<String, Map<String, Row>> tables) {
    }

    /**
     * 要求前の状態。{@code digest} は全監視テーブルの要約（{@link #digest()}）、{@code full} はその時点の全行（復元の元）。
     * {@code watches} は要約を取ったときの監視条件（条件が変われば要約は比べられない）。
     */
    record Token(Map<String, String> watches, Map<String, String> digest, Snapshot full) {
    }

    private final JdbcTemplate jdbc;
    private final PatrolSandbox sandbox;
    private final Map<String, List<String>> pkCache = new HashMap<>();
    private final Map<String, Set<String>> columnCache = new HashMap<>();
    /** 直近に取った全行と、そのときの監視条件・要約。要約が一致する間は全行を取り直さずに要求前の状態として使う。 */
    private Token cached;
    /** 監視条件 → 要約の SQL（条件が変わらない間は組み立て直さない）。 */
    private Map<String, String> digestSqlFor;
    private String digestSql;

    PatrolStateGuard(JdbcTemplate jdbc, PatrolSandbox sandbox) {
        this.jdbc = jdbc;
        this.sandbox = sandbox;
    }

    /**
     * 要求前の状態を取る（短縮隊）。全監視テーブルの要約を 1 往復で取り、直近に取った全行の要約と一致すればその全行を要求前の状態として
     * 使う（一致しなければ全行を取り直す）。要約は監視する全テーブル・全行・全列から作る（{@link #digest()}）ので、比べる対象は減らない。
     */
    @Override
    public Object begin() {
        Map<String, String> w = watches();
        Map<String, String> d = digest(w);
        Token c = cached;
        if (c != null && c.watches().equals(w) && c.digest().equals(d)) {
            return c;
        }
        Token t = new Token(w, d, capture());
        cached = t;
        return t;
    }

    /**
     * 要求後の要約を 1 往復で取り、要求前と同じなら変化なし（全行は取らない）。違えば全行を取り、差を説明して要求前へ復元する
     * （復元のあとは全行を取り直して要求前と一致することを確かめる。従来どおり）。
     */
    @Override
    public String end(Object token) {
        Token before = (Token) token;
        if (unchanged(before)) {
            return null;
        }
        cached = null;
        Snapshot after = capture();
        String diff = describe(before.full(), after);
        if (diff == null) {
            return null;
        }
        restoreAndVerify(before.full(), after);
        return diff;
    }

    @Override
    public void abort(Object token, Throwable cause) {
        Token before = (Token) token;
        if (unchanged(before)) {
            return;
        }
        cached = null;
        Snapshot after = capture();
        if (describe(before.full(), after) != null) {
            try {
                restoreAndVerify(before.full(), after);
            } catch (PatrolStateRestoreException e) {
                e.addSuppressed(cause);
                throw e;
            }
        }
    }

    /** 監視条件も全テーブルの要約も要求前と同じか。 */
    private boolean unchanged(Token before) {
        Map<String, String> w = watches();
        return w.equals(before.watches()) && digest(w).equals(before.digest());
    }

    // ---- 取得 ------------------------------------------------------------

    /** 監視する（テーブル → 行を選ぶ条件）。巡回の持ち物と、資源隊が登録・記録した行。 */
    Map<String, String> watches() {
        PatrolScope scope = sandbox.scope();
        Map<String, String> w = new LinkedHashMap<>();
        w.put("users", "id IN (" + scope.usersCsv() + ")");
        w.put("teams", "id IN (" + scope.teamsCsv() + ")");
        w.put("organizations", "id IN (" + scope.orgsCsv() + ")");
        for (String table : List.of("memberships", "user_roles")) {
            String where = scope.ownerWhere(columnsOf(table));
            if (where != null) {
                w.put(table, where);
            }
        }
        for (Map.Entry<String, String> e : sandbox.ownedTables().entrySet()) {
            w.merge(e.getKey(), "(" + scope.expand(e.getValue()) + ")", (a, b) -> "(" + a + ") OR (" + b + ")");
        }
        for (Map.Entry<String, Map<String, Set<Object>>> t : sandbox.recordedRows().entrySet()) {
            for (Map.Entry<String, Set<Object>> c : t.getValue().entrySet()) {
                w.merge(t.getKey(), "`" + c.getKey() + "` IN (" + PatrolSandbox.literals(c.getValue()) + ")",
                        (a, b) -> "(" + a + ") OR (" + b + ")");
            }
        }
        return w;
    }

    Snapshot capture() {
        PatrolTimings t = PatrolTimings.current();
        long t0 = System.nanoTime();
        Map<String, Map<String, Row>> tables = new TreeMap<>();
        for (Map.Entry<String, String> w : watches().entrySet()) {
            List<String> pk = pkOf(w.getKey());
            Map<String, Row> rows = new LinkedHashMap<>();
            long q0 = System.nanoTime();
            List<Map<String, Object>> fetched = jdbc.queryForList("SELECT * FROM `" + w.getKey() + "` WHERE " + w.getValue());
            t.add("guard.captureQuery", System.nanoTime() - q0);
            for (Map<String, Object> cols : fetched) {
                rows.put(keyOf(cols, pk), new Row(cols, hash(cols)));
            }
            tables.put(w.getKey(), rows);
        }
        t.add("guard.capture", System.nanoTime() - t0);
        return new Snapshot(tables);
    }

    /** 試験用: いまの全監視テーブルの要約（テーブル → 行数と全行の内容のハッシュ）。 */
    Map<String, String> digest() {
        return digest(watches());
    }

    /**
     * 全監視テーブルの要約を 1 往復で取る（テーブル → 「行数:ハッシュ上半:ハッシュ下半」）。各行は主キーを含む全列の値を
     * バイト列の 16 進（NULL は 'N'。NULL と文字列 'NULL' を区別する）で並べた MD5 にし、テーブルごとに行のハッシュの排他的論理和をとる。
     * 行の増減は行数とハッシュの両方、値の変化（論理削除を含む）はハッシュで変わる。全行を取る {@link #capture()} と同じ
     * テーブル・同じ条件・同じ列を見る（対象を減らさない）。
     */
    private Map<String, String> digest(Map<String, String> w) {
        if (!w.equals(digestSqlFor)) {
            List<String> parts = new ArrayList<>();
            for (Map.Entry<String, String> e : w.entrySet()) {
                parts.add(digestSelect(e.getKey(), columnsOf(e.getKey()), e.getKey(), e.getValue()));
            }
            digestSql = String.join(" UNION ALL ", parts);
            digestSqlFor = new LinkedHashMap<>(w);
            profileParts(parts);
        }
        PatrolTimings t = PatrolTimings.current();
        long t0 = System.nanoTime();
        Map<String, String> out = new TreeMap<>();
        if (!w.isEmpty()) {
            jdbc.query(digestSql, (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
                out.put(rs.getString("t"), rs.getLong("n") + ":" + rs.getString("x1") + ":" + rs.getString("x2"));
            });
        }
        t.add("guard.digest", System.nanoTime() - t0);
        return out;
    }

    /** 所要の計測（AC-23）: 監視条件が変わったときだけ、表ごとの要約の所要を 1 回ずつ測って {@code guard.digestPart.<表>} に足す。 */
    private void profileParts(List<String> parts) {
        PatrolTimings t = PatrolTimings.current();
        for (String part : parts) {
            String table = part.substring(part.indexOf('\'') + 1, part.indexOf('\'', part.indexOf('\'') + 1));
            long t0 = System.nanoTime();
            jdbc.queryForList(part);
            t.add("guard.digestPart." + table, System.nanoTime() - t0);
        }
    }

    /**
     * 1 テーブルの要約（「行数:ハッシュ上半:ハッシュ下半」）を取る SQL の選択部。{@link #digest(Map)} と同じ作り方で、
     * 組の終わりの監査ログの検査（{@code AuthzMatrixPatrolBase}）も使う。
     */
    static String digestSelect(String label, Collection<String> columns, String table, String where) {
        // 列の値は文字集合の変換をせずにバイト列として 16 進にする（BINARY の列を文字列に混ぜると 3854 で落ちる。数値・日時・JSON は
        // 文字列表現のバイト列）。NULL は 16 進に現れない 'N' にして値と区別する
        String cols = String.join(", ", columns.stream().map(c -> "IFNULL(HEX(CAST(`" + c + "` AS BINARY)), 'N')").toList());
        // 派生表を使わない（派生表は部分ごとに一時表へ実体化され、40 表の UNION ALL で遅くなる）。MD5 は上半・下半で 2 回計算する
        String md5 = "MD5(CONCAT_WS(0x02, " + cols + "))";
        return "SELECT '" + label + "' AS t, COUNT(*) AS n, "
                + "BIT_XOR(CAST(CONV(SUBSTRING(" + md5 + ", 1, 16), 16, 10) AS UNSIGNED)) AS x1, "
                + "BIT_XOR(CAST(CONV(SUBSTRING(" + md5 + ", 17, 16), 16, 10) AS UNSIGNED)) AS x2 "
                + "FROM `" + table + "` WHERE " + where;
    }

    /** 1 テーブルの条件に合う行の要約（{@link #digestSelect}）。 */
    static String digestOf(JdbcTemplate jdbc, String table, String where) {
        List<String> cols = jdbc.queryForList("SELECT column_name FROM information_schema.columns WHERE table_schema = DATABASE() "
                + "AND table_name = ? ORDER BY column_name", String.class, table);
        return jdbc.queryForObject(digestSelect(table, cols, table, where),
                (rs, i) -> rs.getLong("n") + ":" + rs.getString("x1") + ":" + rs.getString("x2"));
    }

    private Set<String> columnsOf(String table) {
        return columnCache.computeIfAbsent(table, t -> new TreeSet<>(jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = ?",
                String.class, t)));
    }

    /** 生成列（値を書き込めない列。復元では書かない）。 */
    private Set<String> generatedColumnsOf(String table) {
        return new TreeSet<>(jdbc.queryForList("SELECT column_name FROM information_schema.columns WHERE table_schema = DATABASE() "
                + "AND table_name = ? AND generation_expression IS NOT NULL AND generation_expression <> ''", String.class, table));
    }

    /** 主キー列（無ければ全列）。 */
    private List<String> pkOf(String table) {
        return pkCache.computeIfAbsent(table, t -> {
            List<String> pk = jdbc.queryForList("SELECT column_name FROM information_schema.key_column_usage "
                    + "WHERE table_schema = DATABASE() AND table_name = ? AND constraint_name = 'PRIMARY' "
                    + "ORDER BY ordinal_position", String.class, t);
            if (pk.isEmpty()) {
                jdbc.queryForList("SELECT column_name FROM information_schema.columns WHERE table_schema = DATABASE() "
                        + "AND table_name = ? ORDER BY ordinal_position", String.class, t).forEach(pk::add);
            }
            return pk;
        });
    }

    private static String keyOf(Map<String, Object> cols, List<String> pk) {
        List<String> parts = new ArrayList<>();
        for (String c : pk) {
            parts.add(text(cols.get(c)));
        }
        return String.join("\u0001", parts);
    }

    private static String text(Object v) {
        if (v == null) {
            return "\u0000NULL";
        }
        if (v instanceof byte[] b) {
            return "0x" + HexFormat.of().formatHex(b);
        }
        return v.toString();
    }

    static String hash(Map<String, Object> cols) {
        StringBuilder sb = new StringBuilder();
        new TreeMap<>(cols).forEach((k, v) -> sb.append(k).append('=').append(text(v)).append('\u0002'));
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(sb.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- 比較 ------------------------------------------------------------

    /** 変化の説明（変化なしは null）。 */
    static String describe(Snapshot before, Snapshot after) {
        List<String> parts = new ArrayList<>();
        Set<String> tables = new TreeSet<>(before.tables().keySet());
        tables.addAll(after.tables().keySet());
        for (String t : tables) {
            Map<String, Row> b = before.tables().getOrDefault(t, Map.of());
            Map<String, Row> a = after.tables().getOrDefault(t, Map.of());
            int inserted = 0;
            int deleted = 0;
            int updated = 0;
            int softDeleted = 0;
            for (Map.Entry<String, Row> e : a.entrySet()) {
                Row old = b.get(e.getKey());
                if (old == null) {
                    inserted++;
                } else if (!old.hash().equals(e.getValue().hash())) {
                    if (old.columns().get("deleted_at") == null && e.getValue().columns().get("deleted_at") != null) {
                        softDeleted++;
                    } else {
                        updated++;
                    }
                }
            }
            for (String k : b.keySet()) {
                if (!a.containsKey(k)) {
                    deleted++;
                }
            }
            if (inserted + deleted + updated + softDeleted > 0) {
                List<String> kinds = new ArrayList<>();
                if (inserted > 0) {
                    kinds.add("INSERT " + inserted);
                }
                if (updated > 0) {
                    kinds.add("UPDATE " + updated);
                }
                if (softDeleted > 0) {
                    kinds.add("論理削除 " + softDeleted);
                }
                if (deleted > 0) {
                    kinds.add("物理削除 " + deleted);
                }
                parts.add(t + ": " + String.join(", ", kinds));
            }
        }
        return parts.isEmpty() ? null : String.join(" / ", parts);
    }

    // ---- 復元 ------------------------------------------------------------

    private void restoreAndVerify(Snapshot before, Snapshot after) {
        long t0 = System.nanoTime();
        try {
            restore(before, after);
            Snapshot again = capture();
            String remaining = describe(before, again);
            if (remaining != null) {
                throw new PatrolStateRestoreException("巡回が作った資源の状態を要求前へ復元できなかった: " + remaining, null);
            }
        } catch (PatrolStateRestoreException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new PatrolStateRestoreException("巡回が作った資源の状態の復元に失敗した: " + e.getMessage(), e);
        } finally {
            PatrolTimings.current().add("guard.restore", System.nanoTime() - t0);
        }
    }

    private void restore(Snapshot before, Snapshot after) {
        jdbc.execute((ConnectionCallback<Void>) con -> {
            try (Statement st = con.createStatement()) {
                st.execute("SET FOREIGN_KEY_CHECKS = 0");
                try {
                    for (String table : before.tables().keySet()) {
                        restoreTable(con, table, before.tables().get(table), after.tables().getOrDefault(table, Map.of()));
                    }
                } finally {
                    st.execute("SET FOREIGN_KEY_CHECKS = 1");
                }
            }
            return null;
        });
    }

    private void restoreTable(Connection con, String table, Map<String, Row> before, Map<String, Row> after) throws SQLException {
        List<String> pk = pkOf(table);
        // 増えた行は消す
        for (Map.Entry<String, Row> e : after.entrySet()) {
            if (!before.containsKey(e.getKey())) {
                execute(con, "DELETE FROM `" + table + "` WHERE " + pkWhere(pk, e.getValue().columns()),
                        pkValues(pk, e.getValue().columns()));
            }
        }
        for (Map.Entry<String, Row> e : before.entrySet()) {
            Row now = after.get(e.getKey());
            Map<String, Object> cols = e.getValue().columns();
            if (now != null && now.hash().equals(e.getValue().hash())) {
                continue;
            }
            // 変わった行・減った行は、まず主キーで UPDATE して戻す。0 件（本当に消えている）なら INSERT で戻す。
            // （UPDATE で監視の条件から外れた行は「減った」ように見えるが、実際は残っているため）
            Set<String> generated = generatedColumnsOf(table);
            List<String> names = cols.keySet().stream().filter(n -> !pk.contains(n) && !generated.contains(n)).toList();
            int updated = 0;
            if (!names.isEmpty()) {
                List<Object> args = new ArrayList<>(names.stream().map(cols::get).toList());
                args.addAll(pkValues(pk, cols));
                updated = execute(con, "UPDATE `" + table + "` SET "
                        + String.join(",", names.stream().map(n -> "`" + n + "` = ?").toList())
                        + " WHERE " + pkWhere(pk, cols), args);
            }
            if (updated == 0 && now == null) {
                List<String> all = cols.keySet().stream().filter(n -> !generated.contains(n)).toList();
                execute(con, "INSERT INTO `" + table + "` (" + String.join(",", all.stream().map(n -> "`" + n + "`").toList())
                        + ") VALUES (" + String.join(",", all.stream().map(n -> "?").toList()) + ")",
                        all.stream().map(cols::get).toList());
            }
        }
    }

    private static String pkWhere(List<String> pk, Map<String, Object> cols) {
        return String.join(" AND ", pk.stream().map(c -> "`" + c + "` <=> ?").toList());
    }

    private static List<Object> pkValues(List<String> pk, Map<String, Object> cols) {
        return new ArrayList<>(pk.stream().map(cols::get).toList());
    }

    private static int execute(Connection con, String sql, List<Object> args) throws SQLException {
        try (PreparedStatement ps = con.prepareStatement(sql)) {
            for (int i = 0; i < args.size(); i++) {
                ps.setObject(i + 1, args.get(i));
            }
            return ps.executeUpdate();
        }
    }

    /** 試験用: 監視テーブルの一覧。 */
    Set<String> watchedTables() {
        return new LinkedHashSet<>(watches().keySet());
    }
}
