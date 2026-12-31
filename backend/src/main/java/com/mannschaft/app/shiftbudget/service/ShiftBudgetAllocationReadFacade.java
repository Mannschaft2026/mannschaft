package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.budget.dto.ShiftBudgetCorrectionDelta;
import com.mannschaft.app.common.SecurityUtils;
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
    private final ShiftBudgetScopeAccessPolicy scopeAccessPolicy;
    private final ShiftBudgetCorrectionQueryService correctionQueryService;
    private final ShiftBudgetCorrectionConsistentRead consistentRead;

    // 機能・権限の確認は割当サービスの既存の判定（SYSTEM_ADMIN の扱いも既存どおり）をそのまま先に呼ぶ。
    // 判定を複製しない（SYSTEM_ADMIN 短絡の直書きを増やさない。docs/security/03 §3.6）。業務 TX 側の同じ確認も残る。
    public AllocationListResponse list(Long organizationId, int page, int size) {
        scopeAccessPolicy.requireBudgetView(SecurityUtils.getCurrentUserId(), organizationId);
        // 割当の基準額と訂正差額を同じ時点で整合した値として読む（間に締めと訂正が確定すると「締め前の基準額＋締め後の差額」に
        // なる。Codex r9 P2）。読む割当は一覧の結果で決まるため、読んだ割当について訂正番号を照合する
        return consistentRead.read(List.of(), null,
                () -> allocationService.listAllocations(organizationId, page, size),
                base -> base.items().stream().map(AllocationResponse::id).toList(),
                base -> {
                    List<Long> ids = base.items().stream().map(AllocationResponse::id).toList();
                    Map<Long, ShiftBudgetCorrectionDelta> deltas = correctionQueryService.correctionDeltas(ids);
                    return AllocationListResponse.builder()
                            .items(base.items().stream()
                                    .map(a -> corrected(a, deltas.getOrDefault(a.id(), ShiftBudgetCorrectionDelta.ZERO)))
                                    .toList())
                            .page(base.page())
                            .size(base.size())
                            .total(base.total())
                            .build();
                });
    }

    public AllocationResponse get(Long organizationId, Long allocationId) {
        scopeAccessPolicy.requireBudgetView(SecurityUtils.getCurrentUserId(), organizationId);
        return consistentRead.read(List.of(allocationId),
                () -> withCorrection(allocationService.getAllocation(organizationId, allocationId)));
    }

    public AllocationResponse update(Long organizationId, Long allocationId, AllocationUpdateRequest request) {
        allocationService.requireAllocationCreationAccess(organizationId);
        // 1回目は更新 TX の結果を基準額にする。訂正番号が揃わなければ（更新の前後で訂正が確定した）、更新済みの割当を
        // 読取 TX で読み直す（更新は繰り返さない。認可は更新 TX で確認済み）
        return consistentRead.read(List.of(allocationId),
                () -> allocationService.updateAllocation(organizationId, allocationId, request),
                () -> allocationService.readAllocationAfterUpdate(organizationId, allocationId),
                base -> List.of(base.id()),
                this::withCorrection);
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
        return corrected(base, correctionQueryService.correctionDeltas(List.of(base.id()))
                .getOrDefault(base.id(), ShiftBudgetCorrectionDelta.ZERO));
    }

    /**
     * 金額欄を訂正後の値にし、差額合計を添える（訂正が無くても確定額が消化額を超えない式を適用する）。
     *
     * <p>確定額の基準は生存 CONFIRMED 明細の生合計（端数込み）なので、重ねるのは丸め前の差額。
     * 予定額部分は消化額キャッシュ（明細ごとに円へ丸めて加減算）から、同じ丸め単位の「生存 CONFIRMED 明細を明細ごとに
     * 円へ丸めた合計」（割当の読取と同じ TX で集計した内部値）を引いて出す（Codex r5 P1。集計列 confirmed_amount は
     * 使わない。CMP-260910-1558 AC-1: 集計列が 0 のままずれた割当で予定額を水増ししない）。
     * 応答の {@code correction_delta_total} は仕訳ベース（丸め済み）の差額。</p>
     */
    static AllocationResponse corrected(AllocationResponse base, ShiftBudgetCorrectionDelta delta) {
        BigDecimal confirmed = CorrectedAmounts.confirmed(base.confirmedAmount(), delta.exact());
        return base.toBuilder()
                .confirmedAmount(confirmed)
                .consumedAmount(CorrectedAmounts.consumedOver(base.consumedAmount(), base.confirmedYenAmount(),
                        confirmed))
                .correctionDeltaTotal(delta.posted())
                .build();
    }
}
