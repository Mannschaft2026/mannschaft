package com.mannschaft.app.workflow.service;

import com.mannschaft.app.seal.spi.OwnedSeal;
import com.mannschaft.app.seal.spi.OwnedSealLookup;
import com.mannschaft.app.workflow.dto.ApprovalDecisionRequest;
import com.mannschaft.app.workflow.dto.WorkflowRequestResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Optional;

/**
 * 承認判断の入口（CMP-261226-0021 AC-10）。
 *
 * <p>押印に使う印鑑を、承認者本人の有効な印鑑として印鑑ドメインの SPI（{@link OwnedSealLookup}）で照会し、結果を
 * {@link WorkflowApprovalService#decide} へ渡す。照会は印鑑ドメインの読み取り専用トランザクションで済ませ、ワークフローの
 * 書き込みトランザクションから印鑑ドメインの Repository へ届かせない（番人 D-3T。前例: {@code CirculationStampFacade}）。
 * 拒否するかどうかは、スコープの可視判定と承認者の判定を通した後に Service が決める。</p>
 */
@Service
@RequiredArgsConstructor
public class WorkflowApprovalFacade {

    private final OwnedSealLookup ownedSealLookup;
    private final WorkflowApprovalService approvalService;
    private final WorkflowApproverNameEnricher approverNameEnricher;

    /**
     * 承認判断を行う。
     *
     * @param requestId 申請ID
     * @param userId    判断する人（認証主体）
     * @param request   判断リクエスト
     * @return 更新された申請レスポンス
     */
    public WorkflowRequestResponse decide(Long requestId, Long userId, ApprovalDecisionRequest request) {
        Optional<OwnedSeal> ownedSeal = ownedSealLookup.findOwnedSeal(request.getSealId(), userId);
        return approverNameEnricher.enrich(approvalService.decide(requestId, userId, request, ownedSeal));
    }
}
