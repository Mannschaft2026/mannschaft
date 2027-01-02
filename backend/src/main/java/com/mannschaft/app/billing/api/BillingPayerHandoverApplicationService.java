package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.BillingHandoverRevertApproval;
import com.mannschaft.app.billing.BillingPayerHandoverService;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.billing.api.dto.PayerHandoverRequestResponse;
import com.mannschaft.app.billing.api.dto.PayerHandoverResumeRequest;
import com.mannschaft.app.billing.api.dto.PayerHandoverResumeResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * 柱③-B: 請求担当（payer）引継 API のアプリケーションサービス（設計書 billing_payer_handover_design.md）。
 *
 * <p>ドメインサービス {@link BillingPayerHandoverService} の結果 record を API レスポンス DTO へ写す薄い層。
 * 業務判断・状態遷移・認可はすべてドメイン層が持ち、本クラスは<b>写像のみ</b>を行う（既存
 * {@code BillingContractApplicationService} と同じ役割分担）。</p>
 */
@Service
@RequiredArgsConstructor
public class BillingPayerHandoverApplicationService {

    private final BillingPayerHandoverService payerHandoverService;

    /**
     * 引継要求を作成する（旧 payer による申請・承諾型2段の1段目）。
     *
     * @param scopeKind     TEAM または ORG
     * @param scopeId       スコープ ID
     * @param oldContractId 引継元契約 ID
     * @param operatorUserId 操作者
     * @return 作成された引継要求
     */
    public PayerHandoverRequestResponse request(
            EntitlementScopeKind scopeKind, Long scopeId, UUID oldContractId, Long operatorUserId) {

        BillingPayerHandoverService.HandoverRequestResult result =
                payerHandoverService.requestHandover(scopeKind, scopeId, oldContractId, operatorUserId);

        return PayerHandoverRequestResponse.builder()
                .handoverRequestId(result.handoverRequestId().toString())
                .oldContractId(result.oldContractId().toString())
                .scopeKind(result.scopeKind().name())
                .scopeId(result.scopeId())
                .status(result.status().name())
                .requestedAt(result.requestedAt())
                .expiresAt(result.expiresAt())
                .build();
    }

    /**
     * 手動介入中（{@code MANUAL_INTERVENTION}）の引継を再開・終端化する
     * （設計書 §3.6.2・AC-37・PR-4）。
     *
     * <p>{@code MANUAL_INTERVENTION} 以外からの呼び出しはドメイン層が
     * {@code HANDOVER_NOT_RESUMABLE}（409）で拒否する。スコープ越境は 404 で畳む。</p>
     */
    public PayerHandoverResumeResponse resume(
            EntitlementScopeKind scopeKind, Long scopeId, UUID handoverRequestId,
            Long operatorUserId, PayerHandoverResumeRequest request, BillingHandoverRevertApproval approval) {

        BillingPayerHandoverService.ResumeTarget target =
                request.target() == PayerHandoverResumeRequest.ResumeTargetValue.FAILED
                        ? BillingPayerHandoverService.ResumeTarget.FAILED
                        : BillingPayerHandoverService.ResumeTarget.SWITCHING;
        // 差し戻しは FAILED 確定時のみ意味を持つ（SWITCHING では旧の予約を維持したまま再試行する）。
        boolean revert = target == BillingPayerHandoverService.ResumeTarget.FAILED
                && request.revertOldCancelSchedule();

        if (revert && approval != null) {
            payerHandoverService.resumeWithApprovedReversion(scopeKind, scopeId, handoverRequestId, approval);
        } else {
            payerHandoverService.resumeManualIntervention(
                    scopeKind, scopeId, handoverRequestId, operatorUserId, target, revert);
        }

        return PayerHandoverResumeResponse.builder()
                .handoverRequestId(handoverRequestId.toString())
                .status(target.name())
                .oldCancelScheduleReverted(revert)
                .build();
    }
}
