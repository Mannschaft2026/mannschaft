package com.mannschaft.app.auth.api;

import com.mannschaft.app.auth.service.ShiftBudgetPublicationAuditService;
import org.springframework.stereotype.Component;

/** シフト公開監査を業務キーごとに一度だけ記録する窓口。 */
@Component
public class ShiftBudgetPublicationAuditApi {
    private final ShiftBudgetPublicationAuditService service;

    public ShiftBudgetPublicationAuditApi(ShiftBudgetPublicationAuditService service) {
        this.service = service;
    }

    /** 新規記録なら true、既に記録済みなら false。失敗は呼び出し元へ伝播する。 */
    public boolean recordOnce(Long scheduleId, long generation, String eventType, Long actorUserId,
                              Long teamId, Long organizationId, String metadata) {
        return service.recordOnce(scheduleId, generation, eventType, actorUserId, teamId, organizationId, metadata);
    }
}
