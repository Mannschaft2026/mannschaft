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
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * F08.7 シフト予算消化サマリ サービス（API #5 / Phase 9-δ 第3段で正規化完了）。
 *
 * <p>設計書 F08.7 (v1.2) §6.2.3 / §9.3 に準拠。</p>
 *
 * <p><strong>権限による表示切替（Phase 9-δ 第3段で正規化）</strong>:</p>
 * <ul>
 *   <li>{@code BUDGET_ADMIN} 保有時: {@code by_user} に user_id 別の実集計を返却 +
 *       {@code flags} は空配列 + {@code alerts} は実集計</li>
 *   <li>{@code BUDGET_VIEW} のみ: {@code by_user} は空配列 +
 *       {@code flags=["BY_USER_HIDDEN"]} + {@code alerts} は実集計</li>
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

    /** {@code BUDGET_VIEW} のみで {@code by_user} を伏せる際の flags 識別子 */
    public static final String FLAG_BY_USER_HIDDEN = "BY_USER_HIDDEN";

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

        // by_user は BUDGET_ADMIN 保有時のみ実集計、それ以外は空配列 + flags=["BY_USER_HIDDEN"]
        List<UserConsumptionDto> byUser;
        List<String> flags;
        if (budgetAdmin) {
            byUser = aggregateByUser(resolvedId, overlay);
            flags = Collections.emptyList();
        } else {
            byUser = Collections.emptyList();
            flags = List.of(FLAG_BY_USER_HIDDEN);
        }

        return ConsumptionSummaryResponse.builder()
                .allocationId(resolvedId)
                .allocatedAmount(allocated)
                .consumedAmount(consumed)
                .confirmedAmount(confirmed)
                .correctionDeltaTotal(correctionDelta)
                .plannedAmount(planned)
                .remainingAmount(remaining)
                .consumptionRate(rate)
                .status(status)
                .flags(flags)
                .alerts(alerts)
                .byUser(byUser)
                .build();
    }

    /**
     * user_id 別の消化額・勤務時間集計を返す（{@code BUDGET_ADMIN} 保有時のみ呼ばれる）。
     *
     * <p>集計対象: {@code allocation_id} 配下の status PLANNED/CONFIRMED かつ生存レコード。
     * user_id・消化記録の通貨・保存済み時給ごとに SUM(amount) と SUM(hours) を採る。
     * 現在の時給の検索や金額の再計算は行わない。通貨は割当ではなく消化記録に保存された値を使う
     * （割当の通貨と消化記録の通貨は別の列で、消化記録は記録時の通貨で保存される）。</p>
     *
     * <p>並び順は user_id 昇順、各人の内訳は通貨の昇順・記録時給の昇順。
     * 人の通貨は内訳の通貨が1種類のときだけ入れ、複数混在するときは null にする（異なる通貨の和に通貨を付けない）。</p>
     */
    private List<UserConsumptionDto> aggregateByUser(Long allocationId, ShiftBudgetCorrectionOverlay overlay) {
        List<ShiftBudgetConsumptionEntity> consumptions = consumptionRepository
                .findByAllocationIdAndStatusInAndDeletedAtIsNull(
                        allocationId,
                        List.of(ShiftBudgetConsumptionStatus.PLANNED,
                                ShiftBudgetConsumptionStatus.CONFIRMED));

        // TreeMapはBigDecimalを数値で比較するため、1200.0と1200.00も同じ内訳にまとまる。
        // 取得は従来どおり1回。配列は [金額の和, 時間の和, 締め後追加の金額の和, 締め後追加の件数]。
        Map<Long, Map<String, Map<BigDecimal, BigDecimal[]>>> grouped = new TreeMap<>();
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
            accumulate(grouped, consumption.getUserId(), consumption.getCurrency(), rate, amount, hours, false);
        }
        for (ShiftBudgetCorrectionOverlay.AddedLine added : overlay.addedLines()) {
            if (added.live()) {
                // 締め後追加は予算仕訳（円建て）から作るため通貨は JPY（消化記録も Phase 9 は JPY 固定）
                accumulate(grouped, added.userId(), ADDED_LINE_CURRENCY, added.hourlyRate(), added.amount(),
                        added.hours(), true);
            }
        }

        return grouped.entrySet().stream()
                .map(user -> {
                    List<HourlyRateConsumptionDto> breakdown = user.getValue().entrySet().stream()
                            .flatMap(currency -> currency.getValue().entrySet().stream()
                                    .map(rate -> HourlyRateConsumptionDto.builder()
                                            .currency(currency.getKey())
                                            .hourlyRateSnapshot(rate.getKey())
                                            .amount(rate.getValue()[0])
                                            .hours(rate.getValue()[1])
                                            .addedAmount(rate.getValue()[2])
                                            .addedCount(rate.getValue()[3].intValue())
                                            .build()))
                            .toList();
                    return UserConsumptionDto.builder()
                            .userId(user.getKey())
                            .currency(user.getValue().size() == 1 ? user.getValue().keySet().iterator().next() : null)
                            .amount(breakdown.stream().map(HourlyRateConsumptionDto::amount)
                                    .reduce(BigDecimal.ZERO, BigDecimal::add))
                            .hours(breakdown.stream().map(HourlyRateConsumptionDto::hours)
                                    .reduce(BigDecimal.ZERO, BigDecimal::add))
                            .rateBreakdown(breakdown)
                            .addedAmount(breakdown.stream().map(HourlyRateConsumptionDto::addedAmount)
                                    .reduce(BigDecimal.ZERO, BigDecimal::add))
                            .addedCount(breakdown.stream().mapToInt(HourlyRateConsumptionDto::addedCount).sum())
                            .build();
                })
                .toList();
    }

    private static void accumulate(Map<Long, Map<String, Map<BigDecimal, BigDecimal[]>>> grouped, Long userId,
                                   String currency, BigDecimal rate, BigDecimal amount, BigDecimal hours, boolean added) {
        Map<BigDecimal, BigDecimal[]> rates = grouped.computeIfAbsent(userId, key -> new TreeMap<>())
                .computeIfAbsent(currency, key -> new TreeMap<>());
        BigDecimal[] sums = rates.computeIfAbsent(rate,
                key -> new BigDecimal[]{BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO});
        sums[0] = sums[0].add(amount);
        sums[1] = sums[1].add(hours);
        if (added) {
            sums[2] = sums[2].add(amount);
            sums[3] = sums[3].add(BigDecimal.ONE);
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
