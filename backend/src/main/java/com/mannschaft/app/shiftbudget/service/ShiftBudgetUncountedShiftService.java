package com.mannschaft.app.shiftbudget.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.budget.BudgetErrorCode;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.shiftbudget.ShiftBudgetCloseEventState;
import com.mannschaft.app.shiftbudget.ShiftBudgetConsumptionStatus;
import com.mannschaft.app.shiftbudget.ShiftBudgetErrorCode;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetAllocationEntity;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetMonthlyCloseEventRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetRateQueryRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 割当の締め期間一覧・未計上勤務（締め済み期間で枠×人が計上されていない勤務）の読み取り（CMP-260909-2152 確定設計 r12 §3・§5.4）。
 * 認可は Facade の責務（本クラスは認可を持たない）。
 *
 * <p>未計上候補は、締め済み期間（CLOSED イベントのある期間キー）と重なる公開済みシフトの枠のうち、割当を問わず生存 PLANNED／CONFIRMED の
 * 消化行が無い (slot, user)。再公開で追加された担当者・日付が締め済み期間へ移動して取消された勤務がここに現れる。
 * 未締め（CLOSED イベントなし。PREPARED を含む）の期間キーは 409 BUDGET_024（訂正系の「未締め」と同じ扱い）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ShiftBudgetUncountedShiftService {

    private final ShiftBudgetAllocationRepository allocationRepository;
    private final ShiftBudgetMonthlyCloseEventRepository eventRepository;
    private final ShiftBudgetConsumptionRepository consumptionRepository;
    private final ShiftBudgetRateQueryRepository rateQueryRepository;
    private final ShiftBudgetClosePeriodResolver periodResolver;
    private final ObjectMapper objectMapper;

    /**
     * 未計上の勤務。
     *
     * @param slotId     勤務枠 ID
     * @param userId     担当者
     * @param workDate   勤務日
     * @param scheduleId シフトスケジュール ID
     * @param hours      勤務枠の時間（深夜跨ぎは翌日終了として計算。消化記録と同じ式）
     * @param hourlyRate 勤務日に有効な時給（勤務枠のチームの時給。未設定・0 以下は null）
     * @param confirmedConsumptionIds この勤務枠×人の締め済みの原明細（生存 CONFIRMED の消化行 ID）。空でなければ、
     *                                すべてが最新の訂正で取り消されているときだけ未計上（呼出側が budget の訂正行で判定する）
     */
    public record UncountedShift(Long slotId, Long userId, LocalDate workDate, Long scheduleId, BigDecimal hours,
                                 BigDecimal hourlyRate, List<Long> confirmedConsumptionIds) {

        public UncountedShift {
            confirmedConsumptionIds = confirmedConsumptionIds == null ? List.of() : List.copyOf(confirmedConsumptionIds);
        }

        /** 初期値（時間・時給）を伏せた写し（BUDGET_VIEW のみの閲覧者向け）。 */
        public UncountedShift withoutInitialValues() {
            return new UncountedShift(slotId, userId, workDate, scheduleId, null, null, confirmedConsumptionIds);
        }
    }

    /**
     * 割当と重なる締め期間と、この割当で締め済みの期間キー。
     *
     * @param periods    割当と重なる締め期間
     * @param closedKeys CLOSED の締めイベントがある期間キー
     */
    public record AllocationPeriods(List<ShiftBudgetClosePeriodResolver.ResolvedPeriod> periods,
                                    Set<YearMonth> closedKeys) {
    }

    /** 割当と重なる締め期間の一覧（他組織・不在の割当は 404）。締めイベントは割当単位で1回だけ読む。 */
    @Transactional(readOnly = true)
    public AllocationPeriods periodsOfAllocation(Long organizationId, Long allocationId) {
        ShiftBudgetAllocationEntity allocation = findAllocation(organizationId, allocationId);
        java.util.function.Function<YearMonth, Integer> closingDay = periodResolver.closingDayFunction(organizationId);
        YearMonth first = ShiftBudgetClosePeriodCalculator.periodKeyOf(allocation.getPeriodStart(), closingDay);
        YearMonth last = ShiftBudgetClosePeriodCalculator.periodKeyOf(allocation.getPeriodEnd(), closingDay);
        Set<YearMonth> closedKeys = eventRepository
                .findByAllocationIdAndState(allocationId, ShiftBudgetCloseEventState.CLOSED).stream()
                .map(e -> YearMonth.parse(e.getTargetMonth()))
                .collect(java.util.stream.Collectors.toSet());
        return new AllocationPeriods(periodResolver.list(organizationId, first, last), closedKeys);
    }

    /** 締め済み期間の未計上勤務。 */
    @Transactional(readOnly = true)
    public List<UncountedShift> list(Long organizationId, Long allocationId, YearMonth periodKey) {
        ShiftBudgetAllocationEntity allocation = findAllocation(organizationId, allocationId);
        boolean closed = eventRepository.findActiveKeys(List.of(allocationId)).stream()
                .anyMatch(r -> r.getTargetMonth().equals(periodKey.toString())
                        && r.getState() == ShiftBudgetCloseEventState.CLOSED);
        if (!closed) {
            throw new BusinessException(BudgetErrorCode.BUDGET_024);
        }
        ShiftBudgetClosePeriodResolver.ResolvedPeriod period = periodResolver.resolve(organizationId, periodKey);
        LocalDate from = period.start().isAfter(allocation.getPeriodStart()) ? period.start() : allocation.getPeriodStart();
        LocalDate to = period.end().isBefore(allocation.getPeriodEnd()) ? period.end() : allocation.getPeriodEnd();
        if (from.isAfter(to)) {
            return List.of();
        }

        List<Object[]> slots = allocation.getTeamId() != null
                ? rateQueryRepository.findPublishedSlotsForTeam(allocation.getOrganizationId(), allocation.getTeamId(), from, to)
                : rateQueryRepository.findPublishedSlotsForOrganization(allocation.getOrganizationId(), from, to);
        List<Long> slotIds = slots.stream().map(r -> ((Number) r[0]).longValue()).toList();
        // 予定（PLANNED）のある勤務枠×人は計上済み。締め済みの原明細（CONFIRMED）だけの勤務枠×人は、原明細の消化行 ID を
        // 添えて候補に残し、最新の訂正で全部取り消されているかは budget の訂正行で呼出側が判定する（ADD の重複検査と同じ規則。
        // 取消した勤務枠×人が一覧から永久に消えないように。Codex r6 P1）
        Set<String> counted = new HashSet<>();
        Map<String, List<Long>> confirmedBySlotUser = new HashMap<>();
        if (!slotIds.isEmpty()) {
            for (ShiftBudgetConsumptionRepository.SlotUserRow row : consumptionRepository.findLiveSlotUsers(slotIds)) {
                String key = row.getSlotId() + ":" + row.getUserId();
                if (row.getStatus() == ShiftBudgetConsumptionStatus.CONFIRMED) {
                    confirmedBySlotUser.computeIfAbsent(key, k -> new ArrayList<>()).add(row.getConsumptionId());
                } else {
                    counted.add(key);
                }
            }
        }
        // 候補の (勤務枠, 人) を先に集め、時給はチーム×人でまとめ引きする（ループ内でクエリを投げない）
        List<Object[]> candidateSlots = new ArrayList<>();
        Set<Long> teamIds = new HashSet<>();
        Set<Long> userIds = new HashSet<>();
        for (Object[] r : slots) {
            Long slotId = ((Number) r[0]).longValue();
            for (Long userId : parseUsers(r[2])) {
                if (!counted.contains(slotId + ":" + userId)) {
                    candidateSlots.add(new Object[] {r, userId});
                    userIds.add(userId);
                    if (r.length > 6 && r[6] != null) {
                        teamIds.add(((Number) r[6]).longValue());
                    }
                }
            }
        }
        Map<String, List<Object[]>> ratesByTeamUser = new HashMap<>();
        if (!teamIds.isEmpty() && !userIds.isEmpty()) {
            for (Object[] rate : rateQueryRepository.findRatesOfTeamsAndUsers(teamIds, userIds)) {
                ratesByTeamUser.computeIfAbsent(((Number) rate[0]).longValue() + ":" + ((Number) rate[1]).longValue(),
                        k -> new ArrayList<>()).add(rate);
            }
        }
        List<UncountedShift> items = new ArrayList<>();
        for (Object[] candidate : candidateSlots) {
            Object[] r = (Object[]) candidate[0];
            Long userId = (Long) candidate[1];
            Long slotId = ((Number) r[0]).longValue();
            LocalDate workDate = ShiftBudgetCloseStageService.toLocalDate(r[1]);
            Long scheduleId = ((Number) r[3]).longValue();
            BigDecimal hours = r.length > 5 && r[4] != null && r[5] != null
                    ? ShiftBudgetConsumptionService.calculateHours(toLocalTime(r[4]), toLocalTime(r[5])) : null;
            BigDecimal rate = r.length > 6 && r[6] != null
                    ? effectiveRate(ratesByTeamUser.get(((Number) r[6]).longValue() + ":" + userId), workDate) : null;
            items.add(new UncountedShift(slotId, userId, workDate, scheduleId, hours, rate,
                    confirmedBySlotUser.getOrDefault(slotId + ":" + userId, List.of())));
        }
        items.sort(Comparator.comparing(UncountedShift::workDate).thenComparing(UncountedShift::slotId)
                .thenComparing(UncountedShift::userId));
        return items;
    }

    /**
     * 勤務日に有効な時給（適用開始日が勤務日以前で最も新しいもの。消化記録の時給解決と同じ規則）。
     * 未設定・0 以下は null（0 円・負額で台帳を汚さない CMP-261115-1821 と同じ扱い）。
     */
    private static BigDecimal effectiveRate(List<Object[]> history, LocalDate workDate) {
        if (history == null) {
            return null;
        }
        BigDecimal adopted = null;
        for (Object[] rate : history) {
            LocalDate from = ShiftBudgetCloseStageService.toLocalDate(rate[3]);
            if (!from.isAfter(workDate)) {
                adopted = rate[2] == null ? null : new BigDecimal(rate[2].toString());
            }
        }
        return adopted == null || adopted.signum() <= 0 ? null : adopted;
    }

    private static LocalTime toLocalTime(Object v) {
        if (v instanceof LocalTime t) {
            return t;
        }
        if (v instanceof java.sql.Time t) {
            return t.toLocalTime();
        }
        return LocalTime.parse(String.valueOf(v));
    }

    private ShiftBudgetAllocationEntity findAllocation(Long organizationId, Long allocationId) {
        return allocationRepository.findByIdAndOrganizationIdAndDeletedAtIsNull(allocationId, organizationId)
                .orElseThrow(() -> new BusinessException(ShiftBudgetErrorCode.ALLOCATION_NOT_FOUND));
    }

    private List<Long> parseUsers(Object json) {
        if (json == null || String.valueOf(json).isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(String.valueOf(json), new TypeReference<List<Long>>() {
            });
        } catch (Exception e) {
            log.warn("F08.7 未計上勤務: assigned_user_ids デシリアライズ失敗: json={}", json, e);
            return List.of();
        }
    }
}
