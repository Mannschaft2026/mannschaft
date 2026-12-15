package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.budget.service.ShiftBudgetCorrectionQueryService;
import com.mannschaft.app.shiftbudget.dto.AllocationListResponse;
import com.mannschaft.app.shiftbudget.dto.AllocationResponse;
import com.mannschaft.app.shiftbudget.dto.AllocationUpdateRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * CMP-260909-2152 割当の reader（一覧・詳細・更新結果）に訂正後の値を重ねる段取り役。
 * <b>{@code @Transactional} を付けない</b>。
 *
 * <p>shiftbudget の読取・更新 TX（{@link ShiftBudgetAllocationService}）の結果を値で受け取り、
 * budget の読取 TX から訂正差額合計を取得して合成する。割当数に依らず budget へのクエリは1本。
 * 金額欄（consumed_amount / confirmed_amount）は訂正後の値になり、{@code correction_delta_total} を添える。
 * 機能・権限の確認と締め済み割当の削除拒否は、委譲先の割当サービス（業務 TX・α）が行う。</p>
 */
@Component
@RequiredArgsConstructor
public class ShiftBudgetAllocationReadFacade {

    private final ShiftBudgetAllocationService allocationService;
    private final ShiftBudgetCorrectionQueryService correctionQueryService;

    // 機能・権限の確認は割当サービスの既存の判定（SYSTEM_ADMIN の扱いも既存どおり）をそのまま先に呼ぶ。
    // 判定を複製しない（SYSTEM_ADMIN 短絡の直書きを増やさない。docs/security/03 §3.6）。業務 TX 側の同じ確認も残る。
    public AllocationListResponse list(Long organizationId, int page, int size) {
        allocationService.requireBudgetView(organizationId);
        AllocationListResponse base = allocationService.listAllocations(organizationId, page, size);
        List<Long> ids = base.items().stream().map(AllocationResponse::id).toList();
        Map<Long, BigDecimal> deltas = correctionQueryService.correctionDeltaTotals(ids);
        return AllocationListResponse.builder()
                .items(base.items().stream()
                        .map(a -> corrected(a, deltas.getOrDefault(a.id(), BigDecimal.ZERO)))
                        .toList())
                .page(base.page())
                .size(base.size())
                .total(base.total())
                .build();
    }

    public AllocationResponse get(Long organizationId, Long allocationId) {
        allocationService.requireBudgetView(organizationId);
        return withCorrection(allocationService.getAllocation(organizationId, allocationId));
    }

    public AllocationResponse update(Long organizationId, Long allocationId, AllocationUpdateRequest request) {
        allocationService.requireAllocationCreationAccess(organizationId);
        return withCorrection(allocationService.updateAllocation(organizationId, allocationId, request));
    }

    /**
     * 割当を削除する。締め済み（PREPARED／CLOSED の締めイベントあり）の割当の拒否は削除 TX 側（α）が判定する。
     * 旧締めは α の移行で締めイベントとして取り込み済みのため、ここで補完しない。
     */
    public void delete(Long organizationId, Long allocationId) {
        allocationService.requireAllocationCreationAccess(organizationId);
        allocationService.deleteAllocation(organizationId, allocationId);
    }

    private AllocationResponse withCorrection(AllocationResponse base) {
        return corrected(base, correctionQueryService.overlay(base.id()).correctionDeltaTotal());
    }

    /** 金額欄を訂正後の値にし、差額合計を添える（訂正が無くても確定額が消化額を超えない式を適用する）。 */
    static AllocationResponse corrected(AllocationResponse base, BigDecimal delta) {
        return base.toBuilder()
                .confirmedAmount(CorrectedAmounts.confirmed(base.confirmedAmount(), delta))
                .consumedAmount(CorrectedAmounts.consumed(base.consumedAmount(), base.confirmedAmount(), delta))
                .correctionDeltaTotal(delta)
                .build();
    }
}
