package com.mannschaft.app.recruitment;

import com.mannschaft.app.common.UuidV7;
import com.mannschaft.app.recruitment.repository.RecruitmentNoShowRecordRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.nio.ByteBuffer;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 共用の Flyway 適用済み MySQL を使い、自分が作成した試験用の行をすべてロールバックする。 */
public final class RecruitmentNoShowWaiverFlywayAssertions {

    private static final long ACTOR = 9_003_503_001L;
    private static final long TARGET = 9_003_503_002L;
    private static final long SCOPE = 9_003_503_003L;
    private static final String HEADER = "recruitment_no_show_waivers";
    private static final String LINKS = "recruitment_no_show_waiver_records";
    private static final String PENALTIES = "recruitment_user_penalties";
    private static final String NO_SHOWS = "recruitment_no_show_records";

    private RecruitmentNoShowWaiverFlywayAssertions() { }

    public static void verify(Connection connection) throws SQLException {
        assertThat(connection.getAutoCommit()).isTrue();
        connection.setAutoCommit(false);
        try {
            var jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            assertSchema(jdbc);
            seedHistory(jdbc);
            assertHistoryPlans(jdbc);
            assertLinkConstraints(jdbc);
            assertLegacyMaxInNonUtcSession(jdbc);
            assertNoShowCountPlans(jdbc);
            assertApplicablePenaltyPlan(jdbc);
        } finally {
            connection.rollback();
            connection.setAutoCommit(true);
        }
    }

    private static void assertSchema(JdbcTemplate jdbc) {
        assertThat(columnType(jdbc, HEADER, "id")).isEqualTo("binary(16)");
        assertThat(columnType(jdbc, LINKS, "id")).isEqualTo("binary(16)");
        assertThat(columnType(jdbc, LINKS, "waiver_id")).isEqualTo("binary(16)");
        assertThat(columnType(jdbc, HEADER, "scope_closure_generation")).isEqualTo("bigint");
        assertThat(columnType(jdbc, PENALTIES, "lift_reason"))
                .isEqualTo("enum('AUTO_EXPIRED','ADMIN_MANUAL','DISPUTE_REVOKED','NO_SHOW_WAIVER')");
        var reasonColumn = jdbc.queryForMap("""
                SELECT is_nullable, column_default FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = ? AND column_name = 'lift_reason'
                """, PENALTIES);
        assertThat(reasonColumn.get("is_nullable")).isEqualTo("YES");
        assertThat(reasonColumn.get("column_default")).isNull();
        assertIndex(jdbc, HEADER, "idx_rnsw_pair_actual_lift", false,
                "actor_user_id", "target_user_id", "actual_lift", "created_at", "id");
        assertIndex(jdbc, HEADER, "idx_rnsw_pair_qualifying", false,
                "actor_user_id", "target_user_id", "qualifying_release", "created_at", "id");
        assertIndex(jdbc, HEADER, "idx_rnsw_scope_generation", false,
                "scope_type", "scope_id", "scope_closure_generation", "id");
        assertIndex(jdbc, HEADER, "idx_rnsw_target_history", false, "target_user_id", "created_at", "id");
        assertIndex(jdbc, LINKS, "uk_rnswr_record", true, "no_show_record_id");
        assertIndex(jdbc, LINKS, "idx_rnswr_waiver", false, "waiver_id");
        assertIndex(jdbc, PENALTIES, "idx_rup_legacy_manual_latest", false,
                "user_id", "lifted_by", "lift_reason", "lifted_at");
        assertIndex(jdbc, NO_SHOWS, "idx_rns_user_id", false, "user_id");
        assertIndex(jdbc, NO_SHOWS, "idx_rns_confirmed", false, "confirmed", "recorded_at");
        assertIndex(jdbc, NO_SHOWS, "idx_rns_listing", false, "listing_id");
        assertIndex(jdbc, PENALTIES, "idx_rup_user_scope", false, "user_id", "scope_type", "scope_id");
        assertIndex(jdbc, PENALTIES, "idx_rup_user_active", false, "user_id", "lifted_at", "expires_at");
        assertIndex(jdbc, PENALTIES, "uk_rup_active_one", true,
                "user_id", "scope_type", "active_scope_key", "active_marker");
        var physicalIndexes = jdbc.queryForList("""
                SELECT table_name, index_name, non_unique, seq_in_index, column_name
                FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name IN (?, ?)
                ORDER BY table_name, index_name, seq_in_index
                """, NO_SHOWS, PENALTIES);
        System.out.printf(
                "C09 欠席記録と処分の実索引。欠席記録のユーザーと時刻を同時に絞る複合索引による保証はない: %s%n",
                physicalIndexes);
        assertThat(jdbc.queryForList("""
                SELECT referenced_table_name FROM information_schema.key_column_usage
                WHERE table_schema = DATABASE() AND table_name = ? AND referenced_table_name IS NOT NULL
                """, String.class, LINKS)).containsExactly(HEADER);
        assertThat(jdbc.queryForObject("""
                SELECT scope FROM permissions WHERE name = 'MANAGE_RECRUITMENT_PENALTIES'
                """, String.class)).isEqualTo("TEAM");
    }

    private static String columnType(JdbcTemplate jdbc, String table, String column) {
        return jdbc.queryForObject("""
                SELECT column_type FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = ? AND column_name = ?
                """, String.class, table, column);
    }

    private static void assertIndex(
            JdbcTemplate jdbc, String table, String index, boolean unique, String... expectedColumns) {
        var rows = jdbc.queryForList("""
                SELECT column_name, non_unique FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = ? AND index_name = ? ORDER BY seq_in_index
                """, table, index);
        assertThat(rows).allSatisfy(row -> assertThat(((Number) row.get("non_unique")).intValue())
                .isEqualTo(unique ? 0 : 1));
        assertThat(rows).extracting(row -> (String) row.get("column_name")).containsExactly(expectedColumns);
    }

    private static void seedHistory(JdbcTemplate jdbc) {
        var headers = new ArrayList<Object[]>();
        var links = new ArrayList<Object[]>();
        for (int i = 0; i < 96; i++) {
            UUID operation = UuidV7.generate();
            UUID link = UuidV7.generate();
            assertThat(operation.version()).isEqualTo(7);
            assertThat(link.version()).isEqualTo(7);
            boolean samePair = i < 5;
            byte[] operationBytes = uuidBytes(operation);
            headers.add(new Object[] {operationBytes, samePair ? SCOPE : SCOPE + i, samePair ? i : 0,
                    samePair ? ACTOR : ACTOR + i, TARGET, i + 1});
            links.add(new Object[] {uuidBytes(link), operationBytes, SCOPE + 1000 + i});
        }
        jdbc.batchUpdate("""
                INSERT INTO recruitment_no_show_waivers
                  (id, scope_type, scope_id, scope_closure_generation, actor_user_id, target_user_id,
                   created_at, reason, selected_count, outcome, actual_lift, qualifying_release,
                   repeat_alert_requested, prior_qualifying_count, penalty_evidence)
                VALUES (?, 'TEAM', ?, ?, ?, ?, TIMESTAMPADD(DAY, ?, '2026-01-01 00:00:00'),
                        'fixture', 1, 'LIFTED', TRUE, TRUE, FALSE, 0, JSON_ARRAY())
                """, headers);
        jdbc.batchUpdate("""
                INSERT INTO recruitment_no_show_waiver_records (id, waiver_id, no_show_record_id) VALUES (?, ?, ?)
                """, links);
    }

    private static void assertHistoryPlans(JdbcTemplate jdbc) {
        String latest = """
                SELECT created_at FROM recruitment_no_show_waivers
                WHERE actor_user_id = ? AND target_user_id = ? AND actual_lift = TRUE
                ORDER BY created_at DESC, id DESC LIMIT 1
                """;
        assertKey(jdbc, "latest actual lift", "idx_rnsw_pair_actual_lift", latest, ACTOR, TARGET);
        assertThat(jdbc.queryForList(latest, ACTOR, TARGET)).hasSize(1);
        String qualifying = """
                SELECT id FROM recruitment_no_show_waivers
                WHERE actor_user_id = ? AND target_user_id = ? AND qualifying_release = TRUE
                ORDER BY created_at DESC, id DESC LIMIT 3
                """;
        assertKey(jdbc, "latest qualifying releases", "idx_rnsw_pair_qualifying", qualifying, ACTOR, TARGET);
        assertThat(jdbc.queryForList(qualifying, ACTOR, TARGET)).hasSize(3);
        String cleanup = """
                UPDATE recruitment_no_show_waivers SET reason = NULL
                WHERE scope_type = 'TEAM' AND scope_id = ? AND scope_closure_generation < ? AND reason IS NOT NULL
                """;
        assertKey(jdbc, "generation-specific cleanup", "idx_rnsw_scope_generation", cleanup, SCOPE, 3);
        assertThat(jdbc.update(cleanup, SCOPE, 3)).isEqualTo(3);
        String scopes = """
                SELECT DISTINCT scope_id FROM recruitment_no_show_waivers
                WHERE scope_type = 'TEAM' AND scope_id > ? ORDER BY scope_id LIMIT 3
                """;
        assertKey(jdbc, "scope recovery keyset", "idx_rnsw_scope_generation", scopes, SCOPE);
        assertThat(jdbc.queryForList(scopes, Long.class, SCOPE)).containsExactly(SCOPE + 5, SCOPE + 6, SCOPE + 7);
        assertKey(jdbc, "unique selected record", "uk_rnswr_record",
                "SELECT waiver_id FROM recruitment_no_show_waiver_records WHERE no_show_record_id = ?", SCOPE + 1000);
    }

    private static void assertLinkConstraints(JdbcTemplate jdbc) {
        String insert = "INSERT INTO recruitment_no_show_waiver_records (id, waiver_id, no_show_record_id) VALUES (?, ?, ?)";
        byte[] parent = jdbc.queryForObject("""
                SELECT waiver_id FROM recruitment_no_show_waiver_records WHERE no_show_record_id = ?
                """, byte[].class, SCOPE + 1000);
        assertThatThrownBy(() -> jdbc.update(insert, uuidBytes(UuidV7.generate()), parent, SCOPE + 1000))
                .isInstanceOf(DuplicateKeyException.class);
        assertThatThrownBy(() -> jdbc.update(insert, uuidBytes(UuidV7.generate()),
                uuidBytes(UuidV7.generate()), SCOPE + 2000))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private static void assertLegacyMaxInNonUtcSession(JdbcTemplate jdbc) {
        String previous = jdbc.queryForObject("SELECT @@session.time_zone", String.class);
        jdbc.update("SET SESSION time_zone = ?", "-07:00");
        try {
            assertThat(jdbc.queryForObject("SELECT @@session.time_zone", String.class)).isEqualTo("-07:00");
            assertLegacyMax(jdbc);
        } finally {
            jdbc.update("SET SESSION time_zone = ?", previous);
        }
    }

    private static void assertLegacyMax(JdbcTemplate jdbc) {
        jdbc.update("""
                INSERT INTO recruitment_penalty_settings
                  (scope_type, scope_id, is_enabled, threshold_count, threshold_period_days,
                   penalty_duration_days, apply_scope, auto_no_show_detection, dispute_allowed_days)
                VALUES ('TEAM', ?, TRUE, 3, 180, 30, 'THIS_SCOPE_ONLY', FALSE, 30)
                """, SCOPE);
        long setting = jdbc.queryForObject("""
                SELECT id FROM recruitment_penalty_settings WHERE scope_type = 'TEAM' AND scope_id = ?
                """, Long.class, SCOPE);
        var fixture = new ArrayList<Object[]>();
        for (int i = 0; i < 96; i++) {
            fixture.add(new Object[] {TARGET, SCOPE, setting, i + 1, i < 2 ? ACTOR : ACTOR + i, "ADMIN_MANUAL"});
        }
        fixture.add(new Object[] {TARGET, SCOPE, setting, 99, null, "AUTO_EXPIRED"});
        fixture.add(new Object[] {TARGET, SCOPE, setting, 99, ACTOR, "DISPUTE_REVOKED"});
        fixture.add(new Object[] {TARGET, SCOPE, setting, 99, ACTOR, "NO_SHOW_WAIVER"});
        fixture.add(new Object[] {TARGET, SCOPE, setting, 99, ACTOR, null});
        jdbc.batchUpdate("""
                INSERT INTO recruitment_user_penalties
                  (user_id, scope_type, scope_id, penalty_type, triggered_by_setting_id, triggered_no_show_count,
                   started_at, expires_at, lifted_at, lifted_by, lift_reason)
                VALUES (?, 'TEAM', ?, 'NO_SHOW', ?, 3, '2026-01-01 00:00:00', '2026-12-31 00:00:00',
                    TIMESTAMPADD(MICROSECOND, ?, '2026-01-01 00:00:00'), ?, ?)
                """, fixture);
        assertThat(jdbc.queryForList("""
                SELECT DISTINCT lift_reason FROM recruitment_user_penalties WHERE user_id = ?
                """, String.class, TARGET)).containsExactlyInAnyOrder(
                "AUTO_EXPIRED", "ADMIN_MANUAL", "DISPUTE_REVOKED", "NO_SHOW_WAIVER", null);
        String from = """
                FROM recruitment_user_penalties
                WHERE user_id = ? AND lifted_by = ? AND lift_reason = 'ADMIN_MANUAL'
                """;
        String max = "SELECT TIMESTAMPDIFF(MICROSECOND, '1970-01-01 00:00:00', MAX(lifted_at)) " + from;
        Map<String, Object> maxPlan = jdbc.queryForMap("EXPLAIN " + max, TARGET, ACTOR);
        assertThat("Select tables optimized away".equalsIgnoreCase(String.valueOf(maxPlan.get("Extra")))
                || "idx_rup_legacy_manual_latest".equals(maxPlan.get("key"))).as("legacy MAX: %s", maxPlan).isTrue();
        System.out.printf("C09 旧手動解除 MAX の実行計画（rows は見積もり）: %s%n", maxPlan);
        assertKey(jdbc, "legacy latest", "idx_rup_legacy_manual_latest",
                "SELECT lifted_at " + from + "ORDER BY lifted_at DESC LIMIT 1", TARGET, ACTOR);
        long expected = ChronoUnit.MICROS.between(Instant.EPOCH, Instant.parse("2026-01-01T00:00:00.000002Z"));
        assertThat(jdbc.queryForObject(max, Long.class, TARGET, ACTOR)).isEqualTo(expected);
        Map<String, Object> absentPlan = jdbc.queryForMap("EXPLAIN " + max, TARGET, ACTOR + 1000);
        System.out.printf("C09 旧手動解除 MAX の履歴なし実行計画（rows は見積もり）: %s%n", absentPlan);
        assertThat(jdbc.queryForObject(max, Long.class, TARGET, ACTOR + 1000)).isNull();
    }

    private static void assertNoShowCountPlans(JdbcTemplate jdbc) {
        long category = jdbc.queryForObject("SELECT MIN(id) FROM recruitment_categories", Long.class);
        Instant cutoff = Instant.parse("2026-06-01T00:00:00.000001Z");
        long own = seedNoShow(jdbc, category, SCOPE, TARGET, cutoff.minus(1, ChronoUnit.DAYS), true, null, true);
        long otherScope = seedNoShow(jdbc, category, SCOPE + 1, TARGET, cutoff, true, null, false);
        seedNoShow(jdbc, category, SCOPE, TARGET + 1, cutoff, true, null, false);
        seedNoShow(jdbc, category, SCOPE, TARGET, cutoff, false, null, false);
        seedNoShow(jdbc, category, SCOPE, TARGET, cutoff, true, "REVOKED", false);
        seedNoShow(jdbc, category, SCOPE, TARGET, cutoff.minus(181, ChronoUnit.DAYS), true, null, false);
        seedNoShow(jdbc, category, SCOPE, TARGET, cutoff.plus(1, ChronoUnit.MICROS), true, null, false);
        long excluded = seedNoShow(jdbc, category, SCOPE, TARGET, cutoff.minus(2, ChronoUnit.DAYS), true, null, false);
        byte[] waiver = uuidBytes(UuidV7.generate());
        jdbc.update("""
                INSERT INTO recruitment_no_show_waivers
                  (id, scope_type, scope_id, scope_closure_generation, actor_user_id, target_user_id,
                   created_at, reason, selected_count, outcome, actual_lift, qualifying_release,
                   repeat_alert_requested, prior_qualifying_count, penalty_evidence)
                VALUES (?, 'TEAM', ?, 0, ?, ?, '2026-05-31 00:00:00', '集計除外の試験', 1, 'CONTINUES',
                        FALSE, FALSE, FALSE, 0, JSON_ARRAY())
                """, waiver, SCOPE, ACTOR, TARGET);
        jdbc.update("""
                INSERT INTO recruitment_no_show_waiver_records (id, waiver_id, no_show_record_id) VALUES (?, ?, ?)
                """, uuidBytes(UuidV7.generate()), waiver, excluded);

        seedOtherUsersForCountPlan(jdbc, category, cutoff.minus(1, ChronoUnit.DAYS));

        var named = new NamedParameterJdbcTemplate(jdbc);
        String from = RecruitmentNoShowRecordRepository.PENALTY_COUNT_FROM;
        String count = "SELECT COUNT(*) " + from;
        for (boolean allScopes : List.of(false, true)) {
            var parameters = Map.of("userId", TARGET, "periodDays", 180, "allScopes", allScopes,
                    "scopeType", "TEAM", "scopeId", SCOPE,
                    "cutoffMicros", ChronoUnit.MICROS.between(Instant.EPOCH, cutoff));
            String label = allScopes ? "GLOBALの欠席COUNT" : "TEAMの欠席COUNT";
            var plan = named.queryForList("EXPLAIN " + count, parameters);
            recordPlan(label, plan);
            assertThat(plan).anySatisfy(row -> assertThat(row.get("table")).isEqualTo("r"));
            var expected = allScopes ? List.of(own, otherScope) : List.of(own);
            long actualCount = named.queryForObject(count, parameters, Long.class);
            var actualIds = named.queryForList("SELECT r.id " + from + " ORDER BY r.id", parameters, Long.class);
            assertThat(actualCount).isEqualTo((long) expected.size());
            assertThat(actualIds).containsExactlyElementsOf(expected);
            System.out.printf("C09 %s 実取得件数=%d 対象ID=%s%n", label, actualCount, actualIds);
        }
    }

    private static void seedOtherUsersForCountPlan(JdbcTemplate jdbc, long category, Instant recordedAt) {
        int otherUsers = 96;
        long listing = seedCountListing(jdbc, category, SCOPE + 3, otherUsers, false);
        var participants = new ArrayList<Object[]>(otherUsers);
        for (int i = 0; i < otherUsers; i++) {
            participants.add(new Object[] {listing, TARGET + 1000 + i, ACTOR});
        }
        jdbc.batchUpdate("""
                INSERT INTO recruitment_participants (listing_id, participant_type, user_id, applied_by, status)
                VALUES (?, 'USER', ?, ?, 'NO_SHOW')
                """, participants);
        assertThat(jdbc.update("""
                INSERT INTO recruitment_no_show_records
                  (participant_id, listing_id, user_id, reason, confirmed, recorded_at, recorded_by)
                SELECT p.id, p.listing_id, p.user_id, 'ADMIN_MARKED', TRUE,
                       TIMESTAMPADD(MICROSECOND, ?, '1970-01-01 00:00:00'), ?
                FROM recruitment_participants p WHERE p.listing_id = ?
                """, ChronoUnit.MICROS.between(Instant.EPOCH, recordedAt), ACTOR, listing))
                .isEqualTo(otherUsers);
    }

    private static long seedCountListing(JdbcTemplate jdbc, long category, long scopeId,
                                         int capacity, boolean archived) {
        jdbc.update("""
                INSERT INTO recruitment_listings
                  (scope_type, scope_id, category_id, title, participation_type, start_at, end_at, application_deadline,
                   auto_cancel_at, capacity, min_capacity, status, created_by, deleted_at)
                VALUES ('TEAM', ?, ?, '欠席集計の試験', 'INDIVIDUAL', '2025-11-03 12:00:00', '2025-11-03 14:00:00',
                        '2025-11-02 12:00:00', '2025-11-01 12:00:00', ?, 1, 'OPEN', ?,
                        CASE WHEN ? THEN '2026-05-31 12:00:00' ELSE NULL END)
                """, scopeId, category, capacity, ACTOR, archived);
        return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    }

    private static long seedNoShow(JdbcTemplate jdbc, long category, long scopeId, long target, Instant recordedAt,
                                   boolean confirmed, String disputeResolution, boolean archived) {
        long listing = seedCountListing(jdbc, category, scopeId, 10, archived);
        jdbc.update("""
                INSERT INTO recruitment_participants (listing_id, participant_type, user_id, applied_by, status)
                VALUES (?, 'USER', ?, ?, 'NO_SHOW')
                """, listing, target, ACTOR);
        long participant = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        jdbc.update("""
                INSERT INTO recruitment_no_show_records
                  (participant_id, listing_id, user_id, reason, confirmed, recorded_at, recorded_by, disputed,
                   dispute_resolution)
                VALUES (?, ?, ?, 'ADMIN_MARKED', ?, TIMESTAMPADD(MICROSECOND, ?, '1970-01-01 00:00:00'), ?, ?, ?)
                """, participant, listing, target, confirmed, ChronoUnit.MICROS.between(Instant.EPOCH, recordedAt),
                ACTOR, disputeResolution != null, disputeResolution);
        return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    }

    private static void assertApplicablePenaltyPlan(JdbcTemplate jdbc) {
        long localSetting = jdbc.queryForObject("""
                SELECT id FROM recruitment_penalty_settings WHERE scope_type = 'TEAM' AND scope_id = ?
                """, Long.class, SCOPE);
        long otherSetting = seedPlanSetting(jdbc, "TEAM", SCOPE + 1, "THIS_SCOPE_ONLY");
        long sameIdOrgSetting = seedPlanSetting(jdbc, "ORGANIZATION", SCOPE, "THIS_SCOPE_ONLY");
        long globalSetting = seedPlanSetting(jdbc, "TEAM", SCOPE + 2, "ALL_SCOPES");
        long own = seedUnliftedPenalty(jdbc, TARGET, "TEAM", SCOPE, localSetting);
        long global = seedUnliftedPenalty(jdbc, TARGET, "GLOBAL", null, globalSetting);
        seedUnliftedPenalty(jdbc, TARGET, "TEAM", SCOPE + 1, otherSetting);
        seedUnliftedPenalty(jdbc, TARGET, "ORGANIZATION", SCOPE, sameIdOrgSetting);
        seedUnliftedPenalty(jdbc, TARGET + 1, "TEAM", SCOPE, localSetting);
        // 旧手動解除の試験で作成した同じ利用者・TEAMの解除済み行もここでは候補に含めない。
        // RecruitmentUserPenaltyRepository.findActiveWaiverPenalties の JPQL と同じ述語を物理列で表す。
        // cutoff は JPA 側の基準壁時計に対応する MySQL の UTC 格納値を渡す。
        String active = """
                SELECT p.id, p.user_id, p.scope_type, p.scope_id, p.penalty_type, p.triggered_by_setting_id,
                       p.triggered_no_show_count, p.started_at, p.expires_at, p.lifted_at, p.lifted_by,
                       p.lift_reason, p.created_at
                FROM recruitment_user_penalties p
                WHERE p.user_id = ? AND p.penalty_type = 'NO_SHOW' AND p.lifted_at IS NULL
                  AND (p.scope_type = 'GLOBAL' OR (p.scope_type = ? AND p.scope_id = ?))
                  AND p.expires_at > ?
                ORDER BY p.id
                """;
        Object[] parameters = {TARGET, "TEAM", SCOPE, "2026-06-01 00:00:00.000001"};
        recordPlan("適用中の局所・GLOBAL処分", jdbc.queryForList("EXPLAIN " + active, parameters));
        var actualIds = jdbc.queryForList(active, parameters).stream()
                .map(row -> ((Number) row.get("id")).longValue()).toList();
        assertThat(actualIds).containsExactly(own, global);
        System.out.printf("C09 局所・GLOBAL処分 実取得件数=%d 対象ID=%s%n", actualIds.size(), actualIds);
        assertThat(jdbc.queryForList(active, TARGET, "TEAM", SCOPE, "2026-12-31 00:00:00")).isEmpty();
    }

    private static long seedPlanSetting(JdbcTemplate jdbc, String scopeType, long scopeId, String applyScope) {
        jdbc.update("""
                INSERT INTO recruitment_penalty_settings
                  (scope_type, scope_id, is_enabled, threshold_count, threshold_period_days,
                   penalty_duration_days, apply_scope, auto_no_show_detection, dispute_allowed_days)
                VALUES (?, ?, TRUE, 3, 180, 30, ?, FALSE, 30)
                """, scopeType, scopeId, applyScope);
        return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    }

    private static long seedUnliftedPenalty(JdbcTemplate jdbc, long user, String scopeType, Long scopeId, long setting) {
        jdbc.update("""
                INSERT INTO recruitment_user_penalties
                  (user_id, scope_type, scope_id, penalty_type, triggered_by_setting_id, triggered_no_show_count,
                   started_at, expires_at)
                VALUES (?, ?, ?, 'NO_SHOW', ?, 3, '2026-01-01 00:00:00', '2026-12-31 00:00:00')
                """, user, scopeType, scopeId, setting);
        return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    }

    private static void recordPlan(String label, List<Map<String, Object>> plan) {
        assertThat(plan).isNotEmpty().allSatisfy(row -> assertThat(row).containsKeys("key", "type", "rows"));
        System.out.printf("C09 %sの実行計画（rows は見積もり）: %s%n", label, plan);
    }

    private static void assertKey(JdbcTemplate jdbc, String label, String key, String sql, Object... args) {
        Map<String, Object> plan = jdbc.queryForMap("EXPLAIN " + sql, args);
        System.out.printf("C09 %sの実行計画（rows は見積もり）: %s%n", label, plan);
        assertThat(plan.get("key")).as("%s index: %s", label, plan).isEqualTo(key);
    }

    private static byte[] uuidBytes(UUID uuid) {
        return ByteBuffer.allocate(16).putLong(uuid.getMostSignificantBits()).putLong(uuid.getLeastSignificantBits()).array();
    }
}
