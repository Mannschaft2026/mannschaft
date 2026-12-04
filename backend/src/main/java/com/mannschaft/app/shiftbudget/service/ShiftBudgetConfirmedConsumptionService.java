package com.mannschaft.app.shiftbudget.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.shiftbudget.dto.ConfirmedConsumptionListResponse;
import com.mannschaft.app.shiftbudget.dto.ConfirmedConsumptionReleaseResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * CMP-260910-1558: 確定済み消化の一覧・解除（API #1558-a / #1558-b）の入口。
 *
 * <p>月次締めの部分適用（CMP-260910-1556）で「消化だけ確定して会計へ何も届いていない」割当は、
 * 確定済み消化が残るため削除できず（409 {@code SHIFT_BUDGET_013}）、それを一覧・解除する手段も無かった。
 * 本サービスは管理者（{@code BUDGET_ADMIN}）がそれを確かめ、会計未計上に限って解除できるようにする。</p>
 *
 * <p>トランザクションは開かない。機能フラグ・権限の判定（budget / role ドメインを読む）と監査ログ（auth ドメイン）を
 * ここで行い、帳簿の読み書きは自ドメインに閉じた {@link ShiftBudgetConfirmedConsumptionLedger} に任せる
 * （作成候補 {@link ShiftBudgetAllocationOptionsService} と同じ構成）。監査ログは解除のコミット後に<b>同期で</b>記録する
 * （{@link AuditLogService#recordSync}。管理者が手で確定を外す回復操作なので、応答を返した時点で監査行が残っていることを要件とし、
 * 非同期の {@code record} が開く「解除は成功したのに監査行がまだ無い」時間窓を作らない）。</p>
 *
 * <p>権限: 一覧・解除とも {@code BUDGET_ADMIN}（個人別の時給・金額を含み、会計判断を伴う管理操作のため）。</p>
 */
@Service
@RequiredArgsConstructor
public class ShiftBudgetConfirmedConsumptionService {

    /** 監査ログのイベント種別。 */
    public static final String AUDIT_EVENT_RELEASED = "SHIFT_BUDGET_CONFIRMED_CONSUMPTIONS_RELEASED";

    private final ShiftBudgetAllocationService allocationService;
    private final ShiftBudgetConfirmedConsumptionLedger ledger;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;

    /** 割当の確定済み消化の一覧と解除可否を返す。 */
    public ConfirmedConsumptionListResponse list(Long organizationId, Long allocationId) {
        allocationService.requireAllocationCreationAccess(organizationId);
        return ledger.list(organizationId, allocationId);
    }

    /**
     * 会計未計上の確定済み消化を解除し、監査ログ {@value #AUDIT_EVENT_RELEASED} を記録する。
     *
     * @param reason 解除の理由（必須。監査ログへ残す）
     */
    public ConfirmedConsumptionReleaseResponse release(Long organizationId, Long allocationId, String reason) {
        allocationService.requireAllocationCreationAccess(organizationId);
        ShiftBudgetConfirmedConsumptionLedger.ReleaseResult result = ledger.release(organizationId, allocationId);

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("allocation_id", result.allocationId());
        metadata.put("released_count", result.consumptionIds().size());
        metadata.put("released_amount", result.releasedAmount());
        metadata.put("consumption_ids", result.consumptionIds());
        metadata.put("reason", reason.strip());
        auditLogService.recordSync(
                AUDIT_EVENT_RELEASED,
                SecurityUtils.getCurrentUserId(), null,
                result.teamId(), organizationId,
                null, null, null,
                toJson(metadata));

        return new ConfirmedConsumptionReleaseResponse(
                result.allocationId(), result.consumptionIds().size(), result.releasedAmount());
    }

    private String toJson(Map<String, Object> metadata) {
        try {
            return objectMapper.writeValueAsString(metadata);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("監査ログのメタデータを JSON にできません", e);
        }
    }
}
