package com.mannschaft.app.role.migration;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.testcontainers.containers.MySQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261212-1852: ロール変更（{@code RoleService#changeRole}）が #5696 より前に作った不整合を是正する migration
 * （{@value #MIGRATION}）を、実 MySQL・Flyway（本番と同じ CHECK・一意制約）で固定する。
 *
 * <p>不整合の形（軍議の検出 SQL）:</p>
 * <ul>
 *   <li>A: {@code user_roles} に廃止済みの SUPPORTER 行がある（V60.010 で廃止。changeRole 由来は V267 の是正対象外）。
 *       在籍は MEMBER のまま残り、実効ロールは MEMBER だった</li>
 *   <li>B: {@code user_roles} の GUEST 行と、在籍中の {@code memberships} が並んでいる（GUEST は在籍を持たない）</li>
 * </ul>
 * <p>是正後の形は #5696 後の changeRole が作る形にそろえる: A は旧 MEMBER 在籍を TRANSFER で終えて SUPPORTER の在籍を
 * 作り、SUPPORTER 行を消す（非公開チームでは SUPPORTER にせず在籍を REMOVED で終える。V294 と同じ）。B は在籍を TRANSFER
 * で終え、GUEST 行は残す。正常な行は変えない。2 回流しても同じ（冪等）。</p>
 */
@EnabledIf("com.mannschaft.app.shift.migration.FlywayExistingDataShiftScheduleSetNullFkMigrationTest#isDockerAvailable")
@DisplayName("ロール変更の不整合（SUPPORTER 行・GUEST＋在籍）の是正 migration（CMP-261212-1852）")
class FlywayExistingDataRoleChangeMembershipRepairMigrationTest {

    static final String MIGRATION =
            "db/migration/V298.20261215154449__fix_role_change_supporter_guest_memberships.sql";

    /** 是正 migration の直前（main の最新）。PR #5730 の V295 が先に入っても、ここから {@link #TARGET} まで流す。 */
    private static final String BEFORE = "294.20261211120425";

    /**
     * 検証対象（{@value #MIGRATION}）の版。BEFORE より後で V298 以前に挟まる版（V295 等）は流すが、V298 より後の
     * migration は流さない。後続の V308（CMP-261211-1354。開発用 DB の、今の ADMIN が作成・割当していない権限グループと
     * 割当を消す）まで流すと、assigned_by・created_by の無いシードの権限グループ・割当が消え、V298 の効果
     * （SUPPORTER 向けの割当が残る・正常な割当は不変）を観測できなくなるため。
     */
    private static final String TARGET = "298.20261215154449";

    private static final String OLD_JOINED = "2026-01-01 00:00:00";

    @SuppressWarnings("resource")
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("role_change_repair").withUsername("test").withPassword("test")
            .withTmpFs(Map.of("/var/lib/mysql", "rw"))
            .withCommand("--log_bin_trust_function_creators=1");

    @BeforeAll
    static void start() {
        MYSQL.start();
    }

    @AfterAll
    static void stop() {
        MYSQL.stop();
    }

    @Test
    @DisplayName("A・B の不整合だけを是正し（在籍の付け替え・役職の離任・権限グループ・チャット・時間割リンク・世代・人数）、正常な行は変えない。再実行しても同じ")
    void repairsRoleChangeLeftovers() throws Exception {
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion(BEFORE)).load().migrate();
        long a4;

        try (Connection c = connection(); Statement st = c.createStatement()) {
            // スコープ: 公開チーム 1・非公開チーム 2・公開組織 3
            st.execute("INSERT INTO teams (id, name, slug, visibility, member_count, created_at, updated_at) VALUES "
                    + "(1, '公開', 't-public', 'PUBLIC', 99, UTC_TIMESTAMP(), UTC_TIMESTAMP()), "
                    + "(2, '非公開', 't-private', 'MEMBERS_AND_ABOVE', 99, UTC_TIMESTAMP(), UTC_TIMESTAMP())");
            st.execute("INSERT INTO organizations (id, name, slug, visibility, created_at, updated_at) VALUES "
                    + "(3, '組織', 'o-public', 'PUBLIC', UTC_TIMESTAMP(), UTC_TIMESTAMP())");
            for (long u = 101; u <= 116; u++) {
                st.execute("INSERT INTO users (id, email, last_name, first_name, display_name, status, created_at, "
                        + "updated_at) VALUES (" + u + ", 'u" + u + "@example.com', 'x', 'y', 'u" + u + "', 'ACTIVE', "
                        + "UTC_TIMESTAMP(), UTC_TIMESTAMP())");
            }

            // A1: 公開チーム。SUPPORTER 行＋MEMBER 在籍（役職・MEMBER 向け権限グループ・チャット・時間割リンクつき）
            role(st, 101, "SUPPORTER", "team_id", 1);
            long a1 = membership(st, 101, "TEAM", 1, "MEMBER");
            st.execute("INSERT INTO positions (id, scope_type, scope_id, name, display_name) VALUES "
                    + "(1, 'TEAM', 1, 'captain', '主将')");
            st.execute("INSERT INTO member_positions (id, membership_id, position_id, started_at) VALUES "
                    + "(1, " + a1 + ", 1, '" + OLD_JOINED + "')");
            st.execute("INSERT INTO permission_groups (id, team_id, target_role, name, created_at, updated_at) VALUES "
                    + "(1, 1, 'MEMBER', 'メンバー向け', UTC_TIMESTAMP(), UTC_TIMESTAMP()), "
                    + "(2, 1, 'SUPPORTER', 'サポーター向け', UTC_TIMESTAMP(), UTC_TIMESTAMP()), "
                    + "(3, 1, 'MEMBER', '正常な MEMBER 向け', UTC_TIMESTAMP(), UTC_TIMESTAMP())");
            st.execute("INSERT INTO user_permission_groups (id, user_id, group_id, created_at) VALUES "
                    + "(1, 101, 1, UTC_TIMESTAMP()), (2, 101, 2, UTC_TIMESTAMP()), (3, 108, 3, UTC_TIMESTAMP())");
            st.execute("INSERT INTO chat_channels (id, channel_type, team_id) VALUES (1, 'TEAM_PUBLIC', 1)");
            st.execute("INSERT INTO chat_channels (id, channel_type, organization_id) VALUES (2, 'ORG_PUBLIC', 3)");
            st.execute("INSERT INTO chat_channel_members (id, channel_id, user_id) VALUES (1, 1, 101), (2, 1, 108), "
                    + "(3, 2, 102), (4, 2, 110)");
            st.execute("INSERT INTO personal_timetables (id, user_id, name, effective_from, status) VALUES "
                    + "(1, 101, '時間割', UTC_DATE(), 'ACTIVE'), (2, 108, '時間割', UTC_DATE(), 'ACTIVE')");
            st.execute("INSERT INTO personal_timetable_slots (id, personal_timetable_id, day_of_week, period_number, "
                    + "subject_name, linked_team_id) VALUES (1, 1, 'MON', 1, '練習', 1), (2, 2, 'MON', 1, '練習', 1)");

            // A2: 公開組織。SUPPORTER 行＋MEMBER 在籍
            role(st, 102, "SUPPORTER", "organization_id", 3);
            membership(st, 102, "ORGANIZATION", 3, "MEMBER");
            // A3: 非公開チーム。SUPPORTER 行＋MEMBER 在籍 → SUPPORTER にせず在籍を終える
            role(st, 103, "SUPPORTER", "team_id", 2);
            membership(st, 103, "TEAM", 2, "MEMBER");
            // A4: 公開チーム。SUPPORTER 行＋SUPPORTER 在籍 → 行だけ消す（在籍は同じ行のまま）
            role(st, 104, "SUPPORTER", "team_id", 1);
            a4 = membership(st, 104, "TEAM", 1, "SUPPORTER");
            // A5: 公開チーム。在籍の無い SUPPORTER 行 → 行だけ消す（在籍は作らない）
            role(st, 105, "SUPPORTER", "team_id", 1);
            // A6: joined_at が今と同じ秒の MEMBER 在籍（uq_memberships_history に当たらないこと）
            role(st, 106, "SUPPORTER", "team_id", 1);
            st.execute("INSERT INTO memberships (user_id, scope_type, scope_id, role_kind, joined_at, created_at, "
                    + "updated_at) VALUES (106, 'TEAM', 1, 'MEMBER', UTC_TIMESTAMP(), UTC_TIMESTAMP(), UTC_TIMESTAMP())");

            // B1: 公開チーム。GUEST 行＋MEMBER 在籍
            role(st, 107, "GUEST", "team_id", 1);
            membership(st, 107, "TEAM", 1, "MEMBER");
            // B2: 公開組織。GUEST 行＋MEMBER 在籍
            role(st, 109, "GUEST", "organization_id", 3);
            membership(st, 109, "ORGANIZATION", 3, "MEMBER");

            // 正常: MEMBER（行＋在籍）・招待由来のサポーター（在籍だけ）・GUEST（行だけ）・ADMIN・退会済み
            role(st, 108, "MEMBER", "team_id", 1);
            membership(st, 108, "TEAM", 1, "MEMBER");
            role(st, 110, "ADMIN", "organization_id", 3);
            membership(st, 110, "ORGANIZATION", 3, "MEMBER");
            membership(st, 111, "TEAM", 1, "SUPPORTER");
            role(st, 112, "GUEST", "team_id", 1);
            role(st, 113, "MEMBER", "team_id", 2);
            membership(st, 113, "TEAM", 2, "MEMBER");
            long leftId = membership(st, 114, "TEAM", 1, "MEMBER");
            st.execute("UPDATE memberships SET left_at = '2026-02-01 00:00:00', leave_reason = 'SELF' WHERE id = "
                    + leftId);
            // 退会済みの在籍しか無い SUPPORTER 行（A5 と同じく行だけ消す。退会済みの在籍は触らない）
            role(st, 114, "SUPPORTER", "team_id", 1);
            st.execute("INSERT INTO role_permission_cache_generations (id, scope_type, scope_id, generation, updated_at) "
                    + "VALUES (UUID_TO_BIN(UUID()), 'TEAM', 1, 5, UTC_TIMESTAMP(3))");

            assertThat(detectA(st)).as("前提: 検出 SQL A").isEqualTo(7);
            assertThat(detectB(st)).as("前提: 検出 SQL B").isEqualTo(2);

            long otherBefore = count(st, "SELECT COUNT(*) FROM memberships WHERE user_id IN (108,110,111,113,114)");
            assertThat(otherBefore).isEqualTo(5);
        }

        Flyway upToTarget = Flyway.configure()
                .dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion(TARGET)).load();
        assertThat(upToTarget.migrate().success).isTrue();
        assertThat(upToTarget.info().current().getVersion()).as("検証対象の V298 まで適用済み")
                .isEqualTo(MigrationVersion.fromVersion(TARGET));

        List<String> afterFirst;
        try (Connection c = connection(); Statement st = c.createStatement()) {
            assertThat(detectA(st)).as("検出 SQL A は 0 件").isZero();
            assertThat(detectB(st)).as("検出 SQL B は 0 件").isZero();

            // A1: 旧 MEMBER は TRANSFER（チームは REVOKED）、SUPPORTER の在籍が 1 行
            assertThat(rows(st, "SELECT CONCAT(role_kind, ':', IFNULL(leave_reason, '-'), ':', "
                    + "IFNULL(effort_share_disposition, '-')) FROM memberships WHERE user_id = 101 ORDER BY id"))
                    .containsExactly("MEMBER:TRANSFER:REVOKED", "SUPPORTER:-:-");
            assertThat(count(st, "SELECT COUNT(*) FROM memberships o JOIN memberships n ON n.user_id = o.user_id "
                    + "AND n.left_at IS NULL WHERE o.user_id = 101 AND o.left_at IS NOT NULL "
                    + "AND o.left_at <= n.joined_at AND o.joined_at < n.joined_at")).as("期間は重ならない").isEqualTo(1);
            assertThat(userRoles(st, 101)).isEmpty();
            assertThat(count(st, "SELECT COUNT(*) FROM member_positions WHERE id = 1 AND ended_at IS NOT NULL"))
                    .as("旧在籍の役職は離任").isEqualTo(1);
            assertThat(rows(st, "SELECT group_id FROM user_permission_groups WHERE user_id = 101 ORDER BY group_id"))
                    .as("SUPPORTER に合わない権限グループの割当は外れる（SUPPORTER 向けは残る）").containsExactly("2");
            assertThat(rows(st, "SELECT channel_id FROM chat_channel_members WHERE user_id = 101")).isEmpty();
            assertThat(rows(st, "SELECT IFNULL(linked_team_id, '-') FROM personal_timetable_slots ORDER BY id"))
                    .as("降格した人の時間割リンクだけ外れる").containsExactly("-", "1");

            // A2: 組織は disposition なし
            assertThat(rows(st, "SELECT CONCAT(role_kind, ':', IFNULL(leave_reason, '-'), ':', "
                    + "IFNULL(effort_share_disposition, '-')) FROM memberships WHERE user_id = 102 ORDER BY id"))
                    .containsExactly("MEMBER:TRANSFER:-", "SUPPORTER:-:-");
            assertThat(userRoles(st, 102)).isEmpty();
            assertThat(rows(st, "SELECT channel_id FROM chat_channel_members WHERE user_id = 102")).isEmpty();

            // A3: 非公開チームは SUPPORTER にせず在籍を終える
            assertThat(rows(st, "SELECT CONCAT(role_kind, ':', IFNULL(leave_reason, '-'), ':', "
                    + "IFNULL(effort_share_disposition, '-')) FROM memberships WHERE user_id = 103 ORDER BY id"))
                    .containsExactly("MEMBER:REMOVED:REVOKED");
            assertThat(userRoles(st, 103)).isEmpty();

            // A4: 行だけ消える。在籍は同じ行
            assertThat(rows(st, "SELECT CONCAT(id, ':', role_kind, ':', IFNULL(left_at, '-')) FROM memberships "
                    + "WHERE user_id = 104")).containsExactly(a4 + ":SUPPORTER:-");
            assertThat(userRoles(st, 104)).isEmpty();
            // A5: 行だけ消える。在籍は作らない
            assertThat(count(st, "SELECT COUNT(*) FROM memberships WHERE user_id = 105")).isZero();
            assertThat(userRoles(st, 105)).isEmpty();
            // A6: 同じ秒に入った在籍でも一意制約に当たらず付け替わる
            assertThat(rows(st, "SELECT CONCAT(role_kind, ':', IFNULL(leave_reason, '-')) FROM memberships "
                    + "WHERE user_id = 106 ORDER BY id")).containsExactly("MEMBER:TRANSFER", "SUPPORTER:-");

            // B1・B2: 在籍は TRANSFER で終わり、GUEST 行は残る
            assertThat(rows(st, "SELECT CONCAT(role_kind, ':', IFNULL(leave_reason, '-'), ':', "
                    + "IFNULL(effort_share_disposition, '-')) FROM memberships WHERE user_id = 107"))
                    .containsExactly("MEMBER:TRANSFER:REVOKED");
            assertThat(userRoles(st, 107)).containsExactly("GUEST");
            assertThat(rows(st, "SELECT CONCAT(role_kind, ':', IFNULL(leave_reason, '-'), ':', "
                    + "IFNULL(effort_share_disposition, '-')) FROM memberships WHERE user_id = 109"))
                    .containsExactly("MEMBER:TRANSFER:-");
            assertThat(userRoles(st, 109)).containsExactly("GUEST");

            // 正常な行は不変
            assertThat(rows(st, "SELECT CONCAT(user_id, ':', role_kind, ':', IFNULL(leave_reason, '-')) "
                    + "FROM memberships WHERE user_id IN (108,110,111,113,114) ORDER BY user_id"))
                    .containsExactly("108:MEMBER:-", "110:MEMBER:-", "111:SUPPORTER:-", "113:MEMBER:-",
                            "114:MEMBER:SELF");
            assertThat(userRoles(st, 108)).containsExactly("MEMBER");
            assertThat(userRoles(st, 110)).containsExactly("ADMIN");
            assertThat(userRoles(st, 112)).containsExactly("GUEST");
            assertThat(userRoles(st, 113)).containsExactly("MEMBER");
            assertThat(userRoles(st, 114)).as("退会済みの在籍しか無い SUPPORTER 行も消える").isEmpty();
            assertThat(rows(st, "SELECT CONCAT(user_id, ':', group_id) FROM user_permission_groups "
                    + "WHERE user_id = 108")).containsExactly("108:3");
            assertThat(rows(st, "SELECT user_id FROM chat_channel_members ORDER BY id")).containsExactly("108", "110");

            // 認可キャッシュの世代: 是正したスコープだけ進む（既存行は +1、無い行は 1 で作る）
            assertThat(count(st, "SELECT generation FROM role_permission_cache_generations "
                    + "WHERE scope_type = 'TEAM' AND scope_id = 1")).isEqualTo(6);
            assertThat(count(st, "SELECT generation FROM role_permission_cache_generations "
                    + "WHERE scope_type = 'TEAM' AND scope_id = 2")).isEqualTo(1);
            assertThat(count(st, "SELECT generation FROM role_permission_cache_generations "
                    + "WHERE scope_type = 'ORGANIZATION' AND scope_id = 3")).isEqualTo(1);

            // teams.member_count: 是正したチームを実勢（user_roles ∪ 在籍中の memberships の生存 ACTIVE 利用者）で再集計
            // チーム 1: 101,104,105?(行消え・在籍なし→外),106,107,108,111,112 → 101,104,106,107,108,111,112 = 7
            assertThat(count(st, "SELECT member_count FROM teams WHERE id = 1")).isEqualTo(7);
            // チーム 2: 103 は外れ、113 だけ
            assertThat(count(st, "SELECT member_count FROM teams WHERE id = 2")).isEqualTo(1);

            afterFirst = state(st);
        }

        // 冪等: もう一度流しても何も変わらない（世代も進まない）
        try (Connection c = connection()) {
            ScriptUtils.executeSqlScript(c, new ClassPathResource(MIGRATION));
        }
        try (Connection c = connection(); Statement st = c.createStatement()) {
            assertThat(state(st)).isEqualTo(afterFirst);
        }
    }

    // ------------------------------------------------------------------

    private static void role(Statement st, long userId, String roleName, String column, long scopeId)
            throws SQLException {
        st.execute("INSERT INTO user_roles (user_id, role_id, " + column + ", created_at, updated_at) "
                + "SELECT " + userId + ", id, " + scopeId + ", UTC_TIMESTAMP(), UTC_TIMESTAMP() FROM roles "
                + "WHERE name = '" + roleName + "'");
    }

    private static long membership(Statement st, long userId, String scopeType, long scopeId, String kind)
            throws SQLException {
        st.execute("INSERT INTO memberships (user_id, scope_type, scope_id, role_kind, joined_at, created_at, updated_at) "
                + "VALUES (" + userId + ", '" + scopeType + "', " + scopeId + ", '" + kind + "', '" + OLD_JOINED
                + "', UTC_TIMESTAMP(), UTC_TIMESTAMP())");
        return count(st, "SELECT LAST_INSERT_ID()");
    }

    /** 軍議の検出 SQL A: 廃止済みの SUPPORTER 行。 */
    private static long detectA(Statement st) throws SQLException {
        return count(st, "SELECT COUNT(*) FROM user_roles ur JOIN roles r ON r.id = ur.role_id WHERE r.name = 'SUPPORTER'");
    }

    /** 軍議の検出 SQL B: GUEST 行と在籍中の在籍が並ぶ。 */
    private static long detectB(Statement st) throws SQLException {
        return count(st, "SELECT COUNT(*) FROM user_roles ur JOIN roles r ON r.id = ur.role_id AND r.name = 'GUEST' "
                + "JOIN memberships m ON m.user_id = ur.user_id AND m.left_at IS NULL "
                + "AND ((m.scope_type = 'TEAM' AND m.scope_id = ur.team_id) "
                + "OR (m.scope_type = 'ORGANIZATION' AND m.scope_id = ur.organization_id))");
    }

    private static List<String> userRoles(Statement st, long userId) throws SQLException {
        return rows(st, "SELECT r.name FROM user_roles ur JOIN roles r ON r.id = ur.role_id WHERE ur.user_id = "
                + userId + " ORDER BY ur.id");
    }

    /** 是正が触る表の全行（冪等の比較用。updated_at 等の時刻は含めない）。 */
    private static List<String> state(Statement st) throws SQLException {
        List<String> out = new ArrayList<>();
        out.addAll(rows(st, "SELECT CONCAT_WS('|', 'm', id, user_id, scope_type, scope_id, role_kind, joined_at, "
                + "IFNULL(left_at, '-'), IFNULL(leave_reason, '-'), IFNULL(effort_share_disposition, '-')) "
                + "FROM memberships ORDER BY id"));
        out.addAll(rows(st, "SELECT CONCAT_WS('|', 'ur', id, user_id, role_id, IFNULL(team_id, '-'), "
                + "IFNULL(organization_id, '-')) FROM user_roles ORDER BY id"));
        out.addAll(rows(st, "SELECT CONCAT_WS('|', 'mp', id, IFNULL(ended_at, '-')) FROM member_positions ORDER BY id"));
        out.addAll(rows(st, "SELECT CONCAT_WS('|', 'upg', id) FROM user_permission_groups ORDER BY id"));
        out.addAll(rows(st, "SELECT CONCAT_WS('|', 'ccm', id) FROM chat_channel_members ORDER BY id"));
        out.addAll(rows(st, "SELECT CONCAT_WS('|', 'pts', id, IFNULL(linked_team_id, '-')) FROM personal_timetable_slots "
                + "ORDER BY id"));
        out.addAll(rows(st, "SELECT CONCAT_WS('|', 'gen', scope_type, scope_id, generation) "
                + "FROM role_permission_cache_generations ORDER BY scope_type, scope_id"));
        out.addAll(rows(st, "SELECT CONCAT_WS('|', 'team', id, member_count) FROM teams ORDER BY id"));
        return out;
    }

    private static List<String> rows(Statement st, String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }

    private static long count(Statement st, String sql) throws SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static Connection connection() throws SQLException {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }
}
