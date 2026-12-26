package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.budget.dto.ShiftBudgetCorrectionOverlay;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.shiftbudget.ShiftBudgetConsumptionStatus;
import com.mannschaft.app.shiftbudget.ShiftBudgetErrorCode;
import com.mannschaft.app.shiftbudget.ShiftBudgetFeatureService;
import com.mannschaft.app.shiftbudget.dto.AlertResponse;
import com.mannschaft.app.shiftbudget.dto.ConsumptionSummaryResponse;
import com.mannschaft.app.shiftbudget.dto.HourlyRateConsumptionDto;
import com.mannschaft.app.shiftbudget.dto.UserConsumptionDto;
import com.mannschaft.app.shiftbudget.dto.WorkDateConsumptionDto;
import com.mannschaft.app.shiftbudget.entity.BudgetThresholdAlertEntity;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetAllocationEntity;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetConsumptionEntity;
import com.mannschaft.app.shiftbudget.repository.BudgetThresholdAlertRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository;
import com.mannschaft.app.shiftbudget.repository.TodoBudgetLinkRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * F08.7 シフト予算消化サマリ サービス（API #5 / Phase 9-δ 第3段で正規化完了）。
 *
 * <p>設計書 F08.7-shift_budget_team_owned §6.7 の消化サマリを集計する。</p>
 *
 * <p><strong>権限による表示切替</strong>:</p>
 * <ul>
 *   <li>{@code BUDGET_VIEW} のみ: 合計と警告を返し、{@code by_user=[]}・{@code flags=["BY_USER_HIDDEN"]}
 *       （人別の集計自体を行わない。仕様 AC-D05）</li>
 *   <li>{@code BUDGET_ADMIN} を併せ持つ場合: {@code by_user} に利用者別・勤務日別・記録時給別の実集計を返す</li>
 *   <li>BUDGET_VIEW も無し: {@link ShiftBudgetErrorCode#BUDGET_VIEW_REQUIRED} (403)</li>
 * </ul>
 *
 * <p>{@code by_user} の集計対象は status が {@link ShiftBudgetConsumptionStatus#PLANNED} か
 * {@link ShiftBudgetConsumptionStatus#CONFIRMED} の生存レコードのみ
 * （{@link ShiftBudgetConsumptionStatus#CANCELLED} は除外、設計書 §5.3 物理削除禁止運用）。</p>
 *
 * <p>{@code alerts} は組織配下の警告のうち、当該 allocation に紐付く全件
 * （承認済 / 未承認問わず）を {@code triggered_at DESC} で返却する。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ShiftBudgetSummaryService {

    /** 締め後追加の明細の通貨（予算仕訳は円建て。CMP-260909-2152）。 */
    private static final String ADDED_LINE_CURRENCY = "JPY";

    /** 消化率の小数桁数（0.8167 のように 4 桁） */
    private static final int RATE_SCALE = 4;

    private final ShiftBudgetAllocationRepository allocationRepository;
    private final ShiftBudgetConsumptionRepository consumptionRepository;
    private final TodoBudgetLinkRepository todoBudgetLinkRepository;
    private final BudgetThresholdAlertRepository alertRepository;
    private final ShiftBudgetFeatureService featureService;
    private final AccessControlService accessControlService;
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * 指定 allocation の消化サマリを返す。
     *
     * <p>Facadeでfeature・所属・VIEWを確認済み。budgetAdminはPolicyが導いた値のみを受け取る。
     * package-privateにしてControllerからの未認可の直接呼出を公開しない。</p>
     */
    ConsumptionSummaryResponse getConsumptionSummary(Long organizationId, Long allocationId, boolean budgetAdmin) {
        return getConsumptionSummary(organizationId, allocationId, budgetAdmin, ShiftBudgetCorrectionOverlay.EMPTY);
    }

    /**
     * 月次締め後の訂正（CMP-260909-2152）を重ねた消化サマリ。budget の値は段取り役が先に取得して値で渡す
     * （この TX から budget の Repository へは触れない）。金額欄は訂正後の値で、元の消化行は書き換えない。
     */
    /** 生存 CONFIRMED 消化を明細ごとに円へ丸めた合計（消化額キャッシュと同じ丸め単位。Codex r5 P1）。 */
    private BigDecimal liveConfirmedYen(Long allocationId) {
        return consumptionRepository.aggregateLiveConfirmedYen(List.of(allocationId)).stream()
                .map(ShiftBudgetConsumptionRepository.ConfirmedYenRow::getConfirmedYen)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(BigDecimal.ZERO);
    }

    ConsumptionSummaryResponse getConsumptionSummary(Long organizationId, Long allocationId, boolean budgetAdmin,
                                                     ShiftBudgetCorrectionOverlay overlay) {
        ShiftBudgetAllocationEntity allocation = allocationRepository
                .findByIdAndOrganizationIdAndDeletedAtIsNull(allocationId, organizationId)
                .orElseThrow(() -> new BusinessException(ShiftBudgetErrorCode.ALLOCATION_NOT_FOUND));

        BigDecimal allocated = allocation.getAllocatedAmount();
        // 確定額は割当削除の可否判定と同じ「生存 CONFIRMED 消化の合計」から導く（CMP-260910-1558）。
        // 集計列 confirmed_amount は写しで、月次締めの部分適用（CMP-260910-1556）で 0 のまま
        // ずれた実例がある。写しを出すと「確定額 0 円なのに確定済みだから消せない」矛盾が画面に出る。
        Long allocationKey = allocation.getId() != null ? allocation.getId() : allocationId;
        BigDecimal baseConfirmed = consumptionRepository.aggregateLiveConfirmed(List.of(allocationKey)).stream()
                .map(ShiftBudgetConsumptionRepository.ConfirmedAggregateRow::getConfirmedAmount)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(BigDecimal.ZERO);
        // CMP-260909-2152 β: 月次締め後の訂正の差額を重ねる（元の消化行は書き換えない）
        // 確定額の基準は生存 CONFIRMED 明細の生合計（端数込み）なので丸め前の差額を重ね、予定額部分は消化額キャッシュから
        // 同じ丸め単位の「生存 CONFIRMED 明細を明細ごとに円へ丸めた合計」を引いて出す（Codex r5 P1。集計列 confirmed_amount は使わない。CMP-260910-1558 AC-1。割当一覧・詳細と同じ式。
        // 応答の差額欄は仕訳ベース）
        BigDecimal correctionDelta = overlay.correctionDeltaTotal();
        BigDecimal confirmed = CorrectedAmounts.confirmed(baseConfirmed, overlay.exactDeltaTotal());
        BigDecimal consumed = CorrectedAmounts.consumedOver(allocation.getConsumedAmount(),
                liveConfirmedYen(allocationKey), confirmed);
        // planned = consumed - confirmed（CHECK で負数禁止）。負値防止のため max(0)
        BigDecimal planned = consumed.subtract(confirmed).max(BigDecimal.ZERO);
        BigDecimal remaining = allocated.subtract(consumed);

        BigDecimal rate = calculateConsumptionRate(allocated, consumed);
        String status = determineStatus(rate);

        // 永続化済 entity の id を優先し、未設定なら呼出パラメータの allocationId を使う（テスト容易性）
        Long resolvedId = allocation.getId() != null ? allocation.getId() : allocationId;

        // alerts は権限によらず実集計（個人別時給は含まないため漏洩リスクなし）
        List<AlertResponse> alerts = aggregateAlerts(resolvedId);

        // by_user は BUDGET_ADMIN のみ（AC-D05・CMP-261223-2218）。閲覧者には隠すための集計もしない。
        // 締め後訂正の値を重ねる（CMP-260909-2152）
        List<UserConsumptionDto> byUser = budgetAdmin ? aggregateByUser(resolvedId, overlay) : List.of();

        ConsumptionSummaryResponse response = ConsumptionSummaryResponse.builder()
                .allocationId(resolvedId)
                .allocatedAmount(allocated)
                .consumedAmount(consumed)
                .confirmedAmount(confirmed)
                .correctionDeltaTotal(correctionDelta)
                .plannedAmount(planned)
                .remainingAmount(remaining)
                .consumptionRate(rate)
                .status(status)
                .flags(List.of())
                .alerts(alerts)
                .byUser(byUser)
                .build();
        return budgetAdmin ? response : response.withByUserHidden();
    }

    /**
     * user_id と保存済みの勤務日・通貨ごとに消化額と勤務時間を集計する。
     *
     * <p>集計対象: {@code allocation_id} 配下の status PLANNED/CONFIRMED かつ生存レコード。
     * 合算に使う日時は消化記録の {@code work_date}。記録時給別にも同時に集計する。予算管理者向けの応答でだけ呼ぶ。
     * いずれも消化記録に保存された金額・時間・通貨を使う。</p>
     */
    private List<UserConsumptionDto> aggregateByUser(Long allocationId, ShiftBudgetCorrectionOverlay overlay) {
        List<ShiftBudgetConsumptionEntity> consumptions = consumptionRepository
                .findByAllocationIdAndStatusInAndDeletedAtIsNull(
                        allocationId,
                        List.of(ShiftBudgetConsumptionStatus.PLANNED,
                                ShiftBudgetConsumptionStatus.CONFIRMED));

        Map<Long, UserConsumptionTotals> grouped = new TreeMap<>();
        for (ShiftBudgetConsumptionEntity consumption : consumptions) {
            BigDecimal rate = consumption.getHourlyRateSnapshot();
            BigDecimal hours = consumption.getHours();
            BigDecimal amount = consumption.getAmount();
            // 締め後に訂正された確定明細は、訂正後の値（取消済みは集計に入れない）で数える（CMP-260909-2152）
            ShiftBudgetCorrectionOverlay.Line corrected = consumption.getId() == null ? null
                    : overlay.correctedLines().get(consumption.getId());
            if (corrected != null) {
                if (!corrected.live()) {
                    continue;
                }
                rate = corrected.hourlyRate();
                hours = corrected.hours();
                amount = corrected.amount();
            }
            grouped.computeIfAbsent(consumption.getUserId(), key -> new UserConsumptionTotals())
                    .add(consumption.getWorkDate(), consumption.getCurrency(), rate, hours, amount, false);
        }
        for (ShiftBudgetCorrectionOverlay.AddedLine added : overlay.addedLines()) {
            if (added.live()) {
                // 締め後追加は予算仕訳（円建て）から作るため通貨は JPY（消化記録も Phase 9 は JPY 固定）
                grouped.computeIfAbsent(added.userId(), key -> new UserConsumptionTotals())
                        .add(added.workDate(), ADDED_LINE_CURRENCY, added.hourlyRate(), added.hours(), added.amount(),
                                true);
            }
        }

        return grouped.entrySet().stream()
                .map(user -> user.getValue().toDto(user.getKey()))
                .toList();
    }

    /** 保存済みの勤務時間と金額（と、そのうち締め後に追加した明細の金額・件数）を足し合わせる集計値。 */
    private record ConsumptionTotals(BigDecimal hours, BigDecimal amount, BigDecimal addedAmount, int addedCount) {
        static ConsumptionTotals of(BigDecimal hours, BigDecimal amount, boolean added) {
            return new ConsumptionTotals(hours, amount, added ? amount : BigDecimal.ZERO, added ? 1 : 0);
        }

        ConsumptionTotals plus(ConsumptionTotals other) {
            return new ConsumptionTotals(hours.add(other.hours), amount.add(other.amount),
                    addedAmount.add(other.addedAmount), addedCount + other.addedCount);
        }
    }

    /** 一人分の集計。勤務日は日付・通貨順、記録時給は通貨・時給順にまとめる。 */
    private static final class UserConsumptionTotals {
        private final Map<LocalDate, Map<String, ConsumptionTotals>> byDate = new TreeMap<>();
        private final Map<String, Map<BigDecimal, ConsumptionTotals>> byRate = new TreeMap<>();
        private ConsumptionTotals total = new ConsumptionTotals(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 0);

        void add(LocalDate workDate, String currency, BigDecimal rate, BigDecimal hours, BigDecimal amount,
                 boolean added) {
            var sums = ConsumptionTotals.of(hours, amount, added);
            total = total.plus(sums);
            byDate.computeIfAbsent(workDate, key -> new TreeMap<>())
                    .merge(currency, sums, ConsumptionTotals::plus);
            // TreeMap の数値比較により 1200.0 と 1200.00 は同じ時給にまとまる。
            byRate.computeIfAbsent(currency, key -> new TreeMap<>())
                    .merge(rate, sums, ConsumptionTotals::plus);
        }

        UserConsumptionDto toDto(Long userId) {
            List<WorkDateConsumptionDto> dailyBreakdown = byDate.entrySet().stream()
                    .flatMap(date -> date.getValue().entrySet().stream().map(currency -> new WorkDateConsumptionDto(
                            date.getKey(), currency.getKey(), currency.getValue().hours(), currency.getValue().amount())))
                    .toList();
            List<String> currencies = dailyBreakdown.stream().map(WorkDateConsumptionDto::currency)
                    .distinct().toList();
            List<HourlyRateConsumptionDto> rateBreakdown = byRate.entrySet().stream()
                    .flatMap(currency -> currency.getValue().entrySet().stream()
                            .map(rate -> new HourlyRateConsumptionDto(currency.getKey(), rate.getKey(),
                                    rate.getValue().hours(), rate.getValue().amount(),
                                    rate.getValue().addedCount(), rate.getValue().addedAmount())))
                    .toList();
            return UserConsumptionDto.builder()
                    .userId(userId)
                    .currency(currencies.size() == 1 ? currencies.getFirst() : null)
                    .amount(total.amount())
                    .hours(total.hours())
                    .workDateBreakdown(dailyBreakdown)
                    .rateBreakdown(rateBreakdown)
                    .addedAmount(total.addedAmount())
                    .addedCount(total.addedCount())
                    .build();
        }
    }

    /**
     * 当該 allocation に紐付く警告全件を {@code triggered_at DESC} で返す。
     *
     * <p>承認済 / 未承認の両方を含める（消化サマリ表示では時系列で全履歴を見せる）。</p>
     */
    private List<AlertResponse> aggregateAlerts(Long allocationId) {
        List<BudgetThresholdAlertEntity> alerts = alertRepository.findByAllocationIdOrderByTriggeredAtDesc(allocationId);
        return alerts.stream().map(AlertResponse::from).toList();
    }

    /**
     * 消化率 = consumed_amount / allocated_amount。
     *
     * <p>allocated_amount = 0 の場合は 0 を返す（境界ケース、設計書 §11 「予算ゼロ円」参照）。</p>
     */
    private BigDecimal calculateConsumptionRate(BigDecimal allocated, BigDecimal consumed) {
        if (allocated.signum() == 0) {
            return BigDecimal.ZERO.setScale(RATE_SCALE, RoundingMode.HALF_UP);
        }
        return consumed.divide(allocated, RATE_SCALE, RoundingMode.HALF_UP);
    }

    /**
     * 消化率からステータス文字列を決定する（設計書 §6.2.3 4段階）。
     *
     * <ul>
     *   <li>{@code rate < 0.80} → {@code OK}</li>
     *   <li>{@code 0.80 ≤ rate < 1.00} → {@code WARN}</li>
     *   <li>{@code 1.00 ≤ rate < 1.20} → {@code EXCEEDED}</li>
     *   <li>{@code rate ≥ 1.20} → {@code SEVERE_EXCEEDED}</li>
     * </ul>
     */
    private String determineStatus(BigDecimal rate) {
        BigDecimal r = rate;
        if (r.compareTo(new BigDecimal("0.80")) < 0) {
            return "OK";
        } else if (r.compareTo(BigDecimal.ONE) < 0) {
            return "WARN";
        } else if (r.compareTo(new BigDecimal("1.20")) < 0) {
            return "EXCEEDED";
        }
        return "SEVERE_EXCEEDED";
    }

    /**
     * プロジェクト消化額（直接経路 + TODO 経由）の合計を返す（Phase 9-γ 追加）。
     *
     * <p>設計書 §4.3 に厳密準拠:</p>
     * <ul>
     *   <li>直接経路: {@code shift_schedules.linked_project_id = projectId} のシフトに紐付く全消化を SUM</li>
     *   <li>TODO 経由: {@code todo_budget_links.project_id = projectId} 経由で按分集計
     *       （直接経路と重複する分は除外、{@code s.linked_project_id IS NULL OR != :projectId}）</li>
     *   <li>合計 = 直接経路 + TODO 経由</li>
     * </ul>
     *
     * <p>多テナント分離は Repository の native query 内
     * {@code shift_budget_allocations.organization_id = :organizationId} で保証する。</p>
     *
     * <p>権限: {@code BUDGET_VIEW}</p>
     *
     * @param organizationId 組織ID（多テナント分離キー）
     * @param projectId      プロジェクトID
     * @return 合計消化額（直接 + TODO 経由）
     */
    public BigDecimal getProjectConsumedAmount(Long organizationId, Long projectId) {
        featureService.requireEnabled(organizationId);
        requireBudgetViewAndDetectAdmin(organizationId);

        BigDecimal direct = todoBudgetLinkRepository.sumDirectAmountForProject(projectId, organizationId);
        BigDecimal viaTodo = todoBudgetLinkRepository.sumViaTodoAmountForProject(projectId, organizationId);

        BigDecimal safeDirect = direct != null ? direct : BigDecimal.ZERO;
        BigDecimal safeViaTodo = viaTodo != null ? viaTodo : BigDecimal.ZERO;
        return safeDirect.add(safeViaTodo);
    }

    /**
     * プロジェクト集計向けの既存判定。{@code BUDGET_VIEW} と {@code BUDGET_ADMIN} 保有を判定する。
     *
     * <p>Phase 9-δ 第3段クリーンカット: 権限階層は BUDGET_VIEW ⊂ BUDGET_ADMIN として扱う
     * （V11.034 マイグレーションで BUDGET_ADMIN 保有者には自動付与済の前提）。
     * ただし防衛的に SystemAdmin と BUDGET_ADMIN を独立判定し、いずれかがあれば true を返す。</p>
     *
     * @return {@code true} なら BUDGET_ADMIN 相当（by_user 実データを返してよい）
     */
    private boolean requireBudgetViewAndDetectAdmin(Long organizationId) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        if (accessControlService.isSystemAdmin(currentUserId)) {
            return true;
        }
        boolean hasView = hasOrgPermission(currentUserId, organizationId, "BUDGET_VIEW");
        if (!hasView) {
            throw new BusinessException(ShiftBudgetErrorCode.BUDGET_VIEW_REQUIRED);
        }
        return hasOrgPermission(currentUserId, organizationId, "BUDGET_ADMIN");
    }

    private boolean hasOrgPermission(Long userId, Long organizationId, String permissionName) {
        if (!scopeContentAccessGate.canAccessScopeContent(userId, organizationId, "ORGANIZATION")) {
            return false;
        }
        return accessControlService.hasPermission(userId, organizationId, "ORGANIZATION", permissionName);
    }
}
