package com.mannschaft.app.supportaccess;

import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.supportaccess.entity.SupportAccessGrantEntity;
import com.mannschaft.app.supportaccess.entity.SupportAccessLogEntity;
import com.mannschaft.app.supportaccess.repository.SupportAccessGrantRepository;
import com.mannschaft.app.supportaccess.repository.SupportAccessLogRepository;
import com.mannschaft.app.supportaccess.service.SupportAccessRetentionService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 退会30日後の閲覧記録の匿名化（実 DB。列の NULL 許容・FK・パスの伏せ字を確かめる）。
 *
 * <p>退会パージ後も logs の行は残り、target_user_id・grant_id が外れ、本人リソース ID を含むパスが伏せられ、
 * 運営者・時刻は残る。許可（grants）は物理削除される。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("戦役Z-B 退会パージ後も閲覧記録は紐付けを断って残る IT")
class SupportAccessLogPurgeIT extends AbstractMySqlIntegrationTest {

    private static final AtomicLong IDS = new AtomicLong(980_000_000L + (System.nanoTime() % 1_000_000L) * 10);

    @Autowired private SupportAccessGrantRepository grantRepository;
    @Autowired private SupportAccessLogRepository logRepository;
    @Autowired private SupportAccessRetentionService retention;
    @Autowired private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("パージ後: logs の行は残り target_user_id・grant_id が NULL、パスの ID は伏せ、運営者・時刻・route は残る。grants は消える")
    void logsSurvivePurgeWithoutLinkToTarget() {
        long operatorId = IDS.incrementAndGet();
        long targetId = IDS.incrementAndGet();
        Instant now = Instant.now();
        UUID grantId = grantRepository.saveAndFlush(SupportAccessGrantEntity.builder()
                .operatorUserId(operatorId).targetUserId(targetId).status(SupportAccessStatus.APPROVED)
                .requestReason("匿名化の結合テストのため").requestedAt(now.minus(Duration.ofMinutes(10)))
                .requestExpiresAt(now.plus(Duration.ofHours(71))).decidedAt(now.minus(Duration.ofMinutes(5)))
                .expiresAt(now.plus(Duration.ofHours(23))).guardianApprovalRequired(false).build()).getId();
        UUID logId = logRepository.saveAndFlush(SupportAccessLogEntity.builder()
                .grantId(grantId).operatorUserId(operatorId).targetUserId(targetId)
                .eventKind(SupportAccessEventKind.VIEW).httpMethod("GET")
                .requestPath("/api/v1/users/" + targetId + "/profile").routePattern("/api/v1/users/{id}/profile")
                .httpStatus((short) 200).occurredAt(now).build()).getId();

        retention.purgeUser(targetId);
        logRepository.flush();

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "select grant_id, target_user_id, operator_user_id, request_path, route_pattern, http_status "
                        + "from support_access_logs where id = ?", (Object) uuidBytes(logId));
        assertThat(row.get("grant_id")).isNull();
        assertThat(row.get("target_user_id")).isNull();
        assertThat(((Number) row.get("operator_user_id")).longValue()).isEqualTo(operatorId);
        assertThat(row.get("request_path")).isEqualTo("/api/v1/users/{id}/profile");
        assertThat(row.get("route_pattern")).isEqualTo("/api/v1/users/{id}/profile");
        assertThat(grantRepository.findById(grantId)).isEmpty();
    }

    private static byte[] uuidBytes(UUID id) {
        java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate(16);
        buffer.putLong(id.getMostSignificantBits());
        buffer.putLong(id.getLeastSignificantBits());
        return buffer.array();
    }
}
