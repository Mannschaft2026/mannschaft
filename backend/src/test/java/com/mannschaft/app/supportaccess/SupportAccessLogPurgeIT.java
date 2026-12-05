package com.mannschaft.app.supportaccess;

import com.mannschaft.app.support.test.AbstractFlywaySchemaIntegrationTest;
import com.mannschaft.app.supportaccess.entity.SupportAccessGrantEntity;
import com.mannschaft.app.supportaccess.entity.SupportAccessLogEntity;
import com.mannschaft.app.supportaccess.repository.SupportAccessGrantRepository;
import com.mannschaft.app.supportaccess.repository.SupportAccessLogRepository;
import com.mannschaft.app.supportaccess.service.SupportAccessRetentionService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 退会30日後の閲覧記録の匿名化（実 DB。列の NULL 許容・FK・CHECK・scope_id・パスの許可リスト方式を確かめる）。
 *
 * <p>退会パージ後も logs の行は残り、target_user_id・grant_id・scope_id が外れ、パスは route_pattern（無い行は許可リスト方式）で
 * 伏せられ、運営者・時刻・scope_type・拒否コードは残る。許可（grants）は物理削除される。</p>
 *
 * <p>実スキーマ（Flyway 適用済み）で動かす: 依頼の排他表 {@code support_access_request_locks}・開いている依頼の一意制約
 * （生成列 {@code open_flag}）・logs の CHECK は migration にしか無く、{@code ddl-auto=create} のスキーマでは再現できない。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractFlywaySchemaIntegrationTest#isDockerAvailable")
@DisplayName("戦役Z-B 退会パージ後も閲覧記録は紐付けを断って残る IT")
class SupportAccessLogPurgeIT extends AbstractFlywaySchemaIntegrationTest {

    private static final AtomicLong IDS = new AtomicLong(980_000_000L + (System.nanoTime() % 1_000_000L) * 10);

    @Autowired private SupportAccessGrantRepository grantRepository;
    @Autowired private SupportAccessLogRepository logRepository;
    @Autowired private SupportAccessRetentionService retention;
    @Autowired private JdbcTemplate jdbcTemplate;

    private UUID newGrant(long operatorId, long targetId) {
        Instant now = Instant.now();
        return grantRepository.saveAndFlush(SupportAccessGrantEntity.builder()
                .operatorUserId(operatorId).targetUserId(targetId).status(SupportAccessStatus.APPROVED)
                .requestReason("匿名化の結合テストのため").requestedAt(now.minus(Duration.ofMinutes(10)))
                .requestExpiresAt(now.plus(Duration.ofHours(71))).decidedAt(now.minus(Duration.ofMinutes(5)))
                .expiresAt(now.plus(Duration.ofHours(23))).guardianApprovalRequired(false).build()).getId();
    }

    private UUID newLog(UUID grantId, long operatorId, long targetId, SupportAccessEventKind kind, String path,
                        String routePattern, String scopeType, Long scopeId, String denyCode, Instant occurredAt) {
        return logRepository.saveAndFlush(SupportAccessLogEntity.builder()
                .grantId(grantId).operatorUserId(operatorId).targetUserId(targetId)
                .eventKind(kind).httpMethod("GET").requestPath(path).routePattern(routePattern)
                .scopeType(scopeType).scopeId(scopeId).denyCode(denyCode)
                .httpStatus((short) (kind == SupportAccessEventKind.DENIED ? 403 : 200)).occurredAt(occurredAt).build()).getId();
    }

    @Test
    @DisplayName("パージ後: 複数行・500件超でも logs は残り grant_id・target_user_id・scope_id が NULL、パスは伏せ、運営者・時刻・scope_type・拒否コードは残る。grants は消える")
    void logsSurvivePurgeWithoutLinkToTarget() {
        long operatorId = IDS.incrementAndGet();
        long targetId = IDS.incrementAndGet();
        long otherTargetId = IDS.incrementAndGet();
        UUID grantId = newGrant(operatorId, targetId);
        UUID otherGrantId = newGrant(operatorId, otherTargetId);
        Instant at = Instant.now().truncatedTo(ChronoUnit.MILLIS);

        // route_pattern がある行（scope は TEAM/3 から推定されたもの）
        UUID routed = newLog(grantId, operatorId, targetId, SupportAccessEventKind.VIEW,
                "/api/v1/teams/3/schedules/55", "/api/v1/teams/{teamId}/schedules/{id}", "TEAM", 3L, null, at);
        // route_pattern が無い DENIED 行（slug・氏名・トークンを含み得る）
        UUID denied = newLog(grantId, operatorId, targetId, SupportAccessEventKind.DENIED,
                "/api/v1/teams/3/tanaka-fc/%E7%94%B0%E4%B8%AD;jsessionid=ABC", null, "TEAM", 3L, "SUPPORT_ACCESS_004", at.minusSeconds(60));
        // 500 件を超える分（route_pattern 無しの行で、分割して更新される）
        for (int i = 0; i < 520; i++) {
            newLog(grantId, operatorId, targetId, SupportAccessEventKind.DENIED,
                    "/api/v1/users/" + (1000 + i) + "/profile", null, "PERSONAL", null, "SUPPORT_ACCESS_004", at.minusSeconds(120 + i));
        }
        // 他人（別の本人）の行は触らない
        UUID other = newLog(otherGrantId, operatorId, otherTargetId, SupportAccessEventKind.VIEW,
                "/api/v1/teams/9/schedules/1", "/api/v1/teams/{teamId}/schedules/{id}", "TEAM", 9L, null, at);

        retention.purgeUser(targetId);
        logRepository.flush();

        Map<String, Object> routedRow = row(routed);
        assertThat(routedRow.get("grant_id")).isNull();
        assertThat(routedRow.get("target_user_id")).isNull();
        assertThat(routedRow.get("scope_id")).isNull();
        assertThat(routedRow.get("scope_type")).isEqualTo("TEAM");
        assertThat(((Number) routedRow.get("operator_user_id")).longValue()).isEqualTo(operatorId);
        assertThat(routedRow.get("request_path")).isEqualTo("/api/v1/teams/{teamId}/schedules/{id}");
        assertThat(routedRow.get("route_pattern")).isEqualTo("/api/v1/teams/{teamId}/schedules/{id}");
        assertThat(routedRow.get("event_kind")).isEqualTo("VIEW");
        // SMALLINT は MySQL Connector/J の getObject で Integer になる（Short ではない）。値で比べる
        assertThat(((Number) routedRow.get("http_status")).intValue()).isEqualTo(200);
        assertThat(routedRow.get("occurred_at")).isNotNull();

        Map<String, Object> deniedRow = row(denied);
        assertThat(deniedRow.get("grant_id")).isNull();
        assertThat(deniedRow.get("target_user_id")).isNull();
        assertThat(deniedRow.get("scope_id")).isNull();
        assertThat(deniedRow.get("scope_type")).isEqualTo("TEAM");
        assertThat(deniedRow.get("deny_code")).isEqualTo("SUPPORT_ACCESS_004");
        // slug・パーセントエンコードした氏名・;jsessionid は許可リストに無いので伏せる（teams・api・v1 はルート表の語として残る）
        assertThat(deniedRow.get("request_path")).isEqualTo("/api/v1/teams/{x}/{x}/{x}");

        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from support_access_logs where operator_user_id = ? and target_user_id is null and grant_id is null and scope_id is null",
                Long.class, operatorId)).isEqualTo(522L);
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from support_access_logs where request_path like '%/1%' and operator_user_id = ? and target_user_id is null",
                Long.class, operatorId)).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "select count(distinct request_path) from support_access_logs where operator_user_id = ? and event_kind = 'DENIED' and deny_code = 'SUPPORT_ACCESS_004' and scope_type = 'PERSONAL'",
                Long.class, operatorId)).isEqualTo(1L);
        assertThat(grantRepository.findById(grantId)).isEmpty();

        Map<String, Object> otherRow = row(other);
        assertThat(otherRow.get("target_user_id")).isNotNull();
        assertThat(((Number) otherRow.get("scope_id")).longValue()).isEqualTo(9L);
        assertThat(grantRepository.findById(otherGrantId)).isPresent();
        // 2 回目のパージも成功する（匿名化済みの行は対象外）
        retention.purgeUser(targetId);
    }

    @Test
    @DisplayName("CHECK: 片方だけ NULL の行は DB が拒否する。新規作成の両方 NULL は Entity が拒否する")
    void checkConstraintRejectsHalfNullRows() {
        long operatorId = IDS.incrementAndGet();
        long targetId = IDS.incrementAndGet();
        UUID grantId = newGrant(operatorId, targetId);
        UUID logId = newLog(grantId, operatorId, targetId, SupportAccessEventKind.VIEW, "/api/v1/me", null, "PERSONAL", null, null, Instant.now());

        assertThatThrownBy(() -> jdbcTemplate.update("update support_access_logs set target_user_id = null where id = ?", (Object) uuidBytes(logId)))
                // MySQL 8 の CHECK 違反（エラー 3819）は Spring の SQL エラーコード表で DataIntegrityViolationException に
                // 写像されず UncategorizedSQLException になる。型ではなく、違反した制約の名前で DB が拒否したことを確かめる
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("chk_support_access_logs_grant_target_pair");
        assertThatThrownBy(() -> newLog(null, operatorId, targetId, SupportAccessEventKind.VIEW, "/api/v1/me", null, null, null, null, Instant.now()))
                .isInstanceOf(RuntimeException.class);
        List<Map<String, Object>> indexes = jdbcTemplate.queryForList(
                "select index_name from information_schema.statistics where table_schema = database() "
                        + "and table_name = 'support_access_logs' and index_name = 'idx_support_access_logs_operator_occurred'");
        assertThat(indexes).isNotEmpty();
    }

    private Map<String, Object> row(UUID logId) {
        return jdbcTemplate.queryForMap(
                "select grant_id, target_user_id, operator_user_id, request_path, route_pattern, scope_type, scope_id, "
                        + "event_kind, http_status, deny_code, occurred_at from support_access_logs where id = ?", (Object) uuidBytes(logId));
    }

    private static byte[] uuidBytes(UUID id) {
        java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate(16);
        buffer.putLong(id.getMostSignificantBits());
        buffer.putLong(id.getLeastSignificantBits());
        return buffer.array();
    }
}
