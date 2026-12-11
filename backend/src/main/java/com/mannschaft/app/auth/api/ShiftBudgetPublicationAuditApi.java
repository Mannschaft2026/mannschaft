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

    /**
     * 実行結果の監査を記録する。同じ確定結果を再配信するときは同じ executionId を渡し、
     * 同一世代の新たな処理結果には別の executionId を渡す。
     *
     * @return 新規記録なら true、既に記録済みなら false
     * @throws NullPointerException executionId が null の場合
     */
    public boolean recordOnce(Long scheduleId, long generation, java.util.UUID executionId, String eventType,
                              Long actorUserId, Long teamId, Long organizationId, String metadata) {
        return service.recordOnce(scheduleId, generation, executionId, eventType, actorUserId, teamId, organizationId, metadata);
    }
}
