package com.mannschaft.app.auth.event;

import com.mannschaft.app.auth.AuditEventType;
import com.mannschaft.app.auth.entity.AuditLogEntity;
import com.mannschaft.app.auth.repository.AuditLogRepository;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.event.ScopeInactivityArchivedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Component
public class ScopeInactivityArchivedAuditListener {
    private final AuditLogRepository audit;

    public ScopeInactivityArchivedAuditListener(AuditLogRepository audit) {
        this.audit = audit;
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "専用の停止フラグはなく、休止が確定する取引と同時にその監査を記録する")
    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(ScopeInactivityArchivedEvent event) {
        boolean team = switch (event.scopeType()) {
            case "TEAM" -> true;
            case "ORGANIZATION" -> false;
            default -> throw new IllegalArgumentException("休止監査の対象が不正です");
        };
        audit.saveAndFlush(AuditLogEntity.builder()
                .eventType((team ? AuditEventType.TEAM_ARCHIVED : AuditEventType.ORGANIZATION_ARCHIVED).name())
                .teamId(team ? event.scopeId() : null)
                .organizationId(team ? null : event.scopeId())
                .metadata("{\"reason\":\"AUTO_INACTIVE\"}")
                .build());
    }
}
