package com.mannschaft.app.common.authzpatrol;

import com.mannschaft.app.support.test.RoleSeedSupport;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 巡回の準備で、権限の表（{@code roles}・{@code permissions}・{@code role_permissions}）を本番と同じ内容にする
 * （戦役 CMP-261216-0851 第2段・主体隊。契約隊 §2.5 の seed 案）。
 *
 * <p>試験スキーマは Hibernate が作り、Flyway の seed を流さない（{@code permissions}・{@code role_permissions} が 0 行）。そのため
 * A 型（{@code checkPermission}）の行は ADMIN でも拒否され、B 型の DEPUTY_ADMIN の {@code is_default=1} も効かない。本番は未構築で、
 * 空の DB には baseline（{@code db/migration-baseline/B*.sql}）が当たり、以後の V（例: V288・V293）が続く。そこで:</p>
 * <ol>
 *   <li>baseline の {@code roles}・{@code permissions}・{@code role_permissions} への INSERT 行を正規表現で<b>読み</b>、ID ではなく
 *       名前で引き直して入れる（試験の ID は baseline と一致しない。手で列挙しないので本番の追加に追従する）。</li>
 *   <li>baseline より後の V ファイルのうち、{@code INSERT INTO permissions}・{@code INSERT INTO role_permissions}・
 *       {@code DELETE rp FROM role_permissions rp ...}（既定付与の取り下げ。CMP-261224-1218）の文をそのまま流す
 *       （本番の V は名前で引く冪等の文）。</li>
 * </ol>
 * <p>seed はマスタ（スコープの持ち物ではない）なので、組の後始末（{@link PatrolSandbox}）で消さず、状態比較の対象にもしない。
 * 何度呼んでも同じ結果（冪等）。入れた後に {@code role-permissions} キャッシュを消す（A 型の判定は {@code @Cacheable}。
 * 消さないと前の空の結果が返り続ける）。</p>
 *
 * <p>環境変数 {@value #DISABLE_ENV}{@code =1} のときは {@code role_permissions} を入れない（権限名のカタログ {@code permissions}・
 * {@code roles} だけ）。seed の前後で到達率を比べる実測用（通常は使わない）。</p>
 */
final class PatrolPermissionSeed {

    static final String DISABLE_ENV = "AUTHZ_PATROL_NO_ROLE_PERMISSION_SEED";
    static final String BASELINE_DIR = "backend/src/main/resources/db/migration-baseline";
    static final String MIGRATION_DIR = "backend/src/main/resources/db/migration";

    /*
     * baseline の INSERT 行を「読む」ための正規表現（書き込みには使わない）。表名は引数で渡して組み立てる。roles への書き込みは
     * {@link RoleSeedSupport#ensureCanonical} だけで行う（番人 RolesPriorityLiteralGuardTest。CMP-261126-0906）。
     */
    private static final Pattern ROLE_ROW = baselineRow("roles",
            "\\(`id`, `name`, `display_name`, `priority`, `is_system`.*?VALUES \\((\\d+),'([^']*)','([^']*)',(\\d+),(\\d+),");
    private static final Pattern PERMISSION_ROW = baselineRow("permissions",
            "\\(`id`, `name`, `display_name`, `scope`.*?VALUES \\((\\d+),'([^']*)','([^']*)','([^']*)',");
    private static final Pattern ROLE_PERMISSION_ROW = baselineRow("role_permissions",
            "\\(`id`, `role_id`, `permission_id`, `is_default`.*?VALUES \\((\\d+),(\\d+),(\\d+),(\\d+),");

    /** baseline（mysqldump 形式）の、表 {@code table} への 1 行の INSERT を読む正規表現。{@code columnsAndValues} は列と値の部分。 */
    private static Pattern baselineRow(String table, String columnsAndValues) {
        return Pattern.compile("^INSERT INTO " + Pattern.quote("`" + table + "`") + " " + columnsAndValues);
    }
    private static final Pattern VERSION = Pattern.compile("^[VB](\\d+)\\.(\\d+)__.*\\.sql$");

    record Role(String name, int priority) {
    }

    record Permission(String name, String displayName, String scope) {
    }

    record Grant(String role, String permission, boolean isDefault) {
    }

    /** baseline から読んだ正本と、baseline より後の V の文。 */
    record Source(Path baseline, List<Role> roles, List<Permission> permissions, List<Grant> grants, Map<Path, List<String>> laterStatements) {
        int laterStatementCount() {
            return laterStatements.values().stream().mapToInt(List::size).sum();
        }
    }

    /** seed の前後の件数（報告用）。 */
    record Counts(long permissionsBefore, long permissionsAfter, long rolePermissionsBefore, long rolePermissionsAfter,
                  boolean rolePermissionsSeeded) {
    }

    private PatrolPermissionSeed() {
    }

    static boolean rolePermissionsDisabled() {
        String v = System.getenv(DISABLE_ENV);
        return v != null && !v.isBlank() && !"0".equals(v) && !"false".equalsIgnoreCase(v);
    }

    /** baseline と以後の V を読む。 */
    static Source source() {
        try {
            Path baseDir = PatrolRow.resolveFromRepoRoot(BASELINE_DIR);
            Path baseline;
            try (Stream<Path> s = Files.list(baseDir)) {
                List<Path> files = s.filter(p -> VERSION.matcher(p.getFileName().toString()).matches()).sorted().toList();
                if (files.size() != 1) {
                    throw new IllegalStateException("baseline がちょうど 1 本でない: " + files);
                }
                baseline = files.get(0);
            }
            int baselineMajor = major(baseline);
            Map<Integer, Role> rolesById = new LinkedHashMap<>();
            Map<Integer, Permission> permsById = new LinkedHashMap<>();
            List<int[]> grantRows = new ArrayList<>();
            for (String line : Files.readAllLines(baseline, StandardCharsets.UTF_8)) {
                Matcher m;
                if ((m = ROLE_ROW.matcher(line)).find()) {
                    rolesById.put(Integer.parseInt(m.group(1)), new Role(m.group(2), Integer.parseInt(m.group(4))));
                } else if ((m = PERMISSION_ROW.matcher(line)).find()) {
                    permsById.put(Integer.parseInt(m.group(1)), new Permission(m.group(2), m.group(3), m.group(4)));
                } else if ((m = ROLE_PERMISSION_ROW.matcher(line)).find()) {
                    grantRows.add(new int[]{Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)), Integer.parseInt(m.group(4))});
                }
            }
            List<Grant> grants = new ArrayList<>();
            for (int[] g : grantRows) {
                Role r = rolesById.get(g[0]);
                Permission p = permsById.get(g[1]);
                if (r == null || p == null) {
                    throw new IllegalStateException("baseline の role_permissions が未知の role/permission を指す: " + g[0] + "/" + g[1]);
                }
                grants.add(new Grant(r.name(), p.name(), g[2] == 1));
            }
            Map<Path, List<String>> later = new LinkedHashMap<>();
            Path migDir = PatrolRow.resolveFromRepoRoot(MIGRATION_DIR);
            try (Stream<Path> s = Files.list(migDir)) {
                List<Path> files = s.filter(p -> VERSION.matcher(p.getFileName().toString()).matches())
                        .filter(p -> major(p) > baselineMajor)
                        .sorted(Comparator.comparingInt(PatrolPermissionSeed::major).thenComparingLong(PatrolPermissionSeed::minor))
                        .toList();
                for (Path f : files) {
                    List<String> stmts = permissionStatements(Files.readString(f, StandardCharsets.UTF_8));
                    if (!stmts.isEmpty()) {
                        later.put(f, stmts);
                    }
                }
            }
            return new Source(baseline, List.copyOf(rolesById.values()), List.copyOf(permsById.values()), grants, later);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** V ファイルから権限の表を変える文（クラス Javadoc の 2.）だけを抜く（行コメントを除いて ; で区切る）。 */
    static List<String> permissionStatements(String sql) {
        StringBuilder noComments = new StringBuilder();
        for (String line : sql.split("\n", -1)) {
            String t = line.strip();
            if (t.startsWith("--")) {
                continue;
            }
            noComments.append(line).append('\n');
        }
        List<String> out = new ArrayList<>();
        for (String stmt : noComments.toString().split(";")) {
            String t = stmt.strip();
            String head = t.replaceAll("\\s+", " ").toUpperCase(java.util.Locale.ROOT);
            if (head.startsWith("INSERT INTO PERMISSIONS ") || head.startsWith("INSERT INTO ROLE_PERMISSIONS ")
                    || head.startsWith("INSERT INTO `PERMISSIONS` ") || head.startsWith("INSERT INTO `ROLE_PERMISSIONS` ")
                    || head.startsWith("DELETE RP FROM ROLE_PERMISSIONS ")) {
                out.add(t);
            }
        }
        return out;
    }

    private static int major(Path p) {
        Matcher m = VERSION.matcher(p.getFileName().toString());
        if (!m.matches()) {
            throw new IllegalStateException(p.toString());
        }
        return Integer.parseInt(m.group(1));
    }

    private static long minor(Path p) {
        Matcher m = VERSION.matcher(p.getFileName().toString());
        if (!m.matches()) {
            throw new IllegalStateException(p.toString());
        }
        return Long.parseLong(m.group(2));
    }

    /** 権限の表を本番と同じ内容にする（冪等）。{@code cacheManager} が null でなければ {@code role-permissions} を消す。 */
    static synchronized Counts ensure(JdbcTemplate jdbc, CacheManager cacheManager) {
        Source src = source();
        long permBefore = count(jdbc, "permissions");
        long rpBefore = count(jdbc, "role_permissions");
        for (Role r : src.roles()) {
            RoleSeedSupport.ensureCanonical(jdbc, r.name());
        }
        for (Permission p : src.permissions()) {
            jdbc.update("INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                    + "SELECT ?, ?, ?, NOW(), NOW() FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = ?)",
                    p.name(), p.displayName(), p.scope(), p.name());
        }
        boolean seedGrants = !rolePermissionsDisabled();
        if (seedGrants) {
            for (Grant g : src.grants()) {
                jdbc.update("INSERT INTO role_permissions (role_id, permission_id, is_default, created_at) "
                        + "SELECT r.id, p.id, ?, NOW() FROM roles r JOIN permissions p ON p.name = ? WHERE r.name = ? "
                        + "AND NOT EXISTS (SELECT 1 FROM role_permissions rp WHERE rp.role_id = r.id AND rp.permission_id = p.id)",
                        g.isDefault(), g.permission(), g.role());
                jdbc.update("UPDATE role_permissions rp JOIN roles r ON r.id = rp.role_id JOIN permissions p ON p.id = rp.permission_id "
                        + "SET rp.is_default = ? WHERE r.name = ? AND p.name = ?", g.isDefault(), g.role(), g.permission());
            }
        }
        for (List<String> stmts : src.laterStatements().values()) {
            for (String stmt : stmts) {
                boolean grant = stmt.replaceAll("\\s+", " ").toUpperCase(java.util.Locale.ROOT).replace("`", "")
                        .matches("(INSERT INTO|DELETE RP FROM) ROLE_PERMISSIONS .*");
                if (grant && !seedGrants) {
                    continue;
                }
                jdbc.execute(stmt);
            }
        }
        if (cacheManager != null) {
            Cache cache = cacheManager.getCache("role-permissions");
            if (cache != null) {
                cache.clear();
            }
        }
        return new Counts(permBefore, count(jdbc, "permissions"), rpBefore, count(jdbc, "role_permissions"), seedGrants);
    }

    private static long count(JdbcTemplate jdbc, String table) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
        return n == null ? 0 : n;
    }
}
