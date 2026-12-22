package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.entity.AuditLogEntity;
import com.mannschaft.app.auth.repository.AuditLogRepository;
import com.mannschaft.app.common.UuidV7;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** シフト公開の受領と監査をauth所有の同じ独立トランザクションで確定する。 */
@Service
public class ShiftBudgetPublicationAuditService {
    private static final Set<String> EVENT_TYPES = Set.of(
            "SHIFT_BUDGET_CONSUMPTION_RECORDED", "SHIFT_BUDGET_CONSUMPTION_CANCELLED",
            "SHIFT_BUDGET_HOURLY_RATE_MISSING", "BUDGET_THRESHOLD_ALERT_TRIGGERED",
            "WORKFLOW_NOT_CONFIGURED", "WORKFLOW_STARTED_FROM_BUDGET");
    private final JdbcTemplate jdbc;
    private final AuditLogRepository audits;

    public ShiftBudgetPublicationAuditService(JdbcTemplate jdbc, AuditLogRepository audits) {
        this.jdbc = jdbc;
        this.audits = audits;
    }

    /** 受領IDを照合して新規挿入を判定し、監査の失敗は受領と共にロールバックする。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean recordOnce(Long scheduleId, long generation, UUID executionId, String eventType, Long actorUserId,
                              Long teamId, Long organizationId, String metadata) {
        Objects.requireNonNull(scheduleId, "scheduleId");
        Objects.requireNonNull(executionId, "executionId");
        if (!EVENT_TYPES.contains(eventType)) {
            throw new IllegalArgumentException("対象外の監査種別: " + eventType);
        }
        String organizationKey = organizationId == null ? "N" : "O" + organizationId;
        String token = UuidV7.generate().toString();
        // affected rowsは接続のuseAffectedRows設定で変わるため、保存されたIDと比較する。
        jdbc.update("""
                INSERT INTO shift_budget_publication_audit_receipts
                    (id, shift_schedule_id, publication_generation, execution_id, event_type, organization_key)
                VALUES (UUID_TO_BIN(?), ?, ?, UUID_TO_BIN(?), ?, ?)
                ON DUPLICATE KEY UPDATE id = id
                """, token, scheduleId, generation, executionId.toString(), eventType, organizationKey);
        Boolean inserted = jdbc.queryForObject("""
                SELECT id = UUID_TO_BIN(?) FROM shift_budget_publication_audit_receipts
                WHERE shift_schedule_id = ? AND publication_generation = ? AND execution_id = UUID_TO_BIN(?) AND event_type = ? AND organization_key = ?
                """, Boolean.class, token, scheduleId, generation, executionId.toString(), eventType, organizationKey);
        if (!Boolean.TRUE.equals(inserted)) {
            return false;
        }
        audits.saveAndFlush(AuditLogEntity.builder().eventType(eventType).userId(actorUserId)
                .teamId(teamId).organizationId(organizationId).metadata(metadata).build());
        return true;
    }
}
