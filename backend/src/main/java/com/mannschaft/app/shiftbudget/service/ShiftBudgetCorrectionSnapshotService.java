package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.budget.dto.ShiftBudgetCorrectionCommand.ClosedLine;
import com.mannschaft.app.budget.dto.ShiftBudgetCorrectionCommand.Snapshot;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.shiftbudget.ShiftBudgetCloseEventOrigin;
import com.mannschaft.app.shiftbudget.ShiftBudgetCloseEventState;
import com.mannschaft.app.shiftbudget.ShiftBudgetConsumptionStatus;
import com.mannschaft.app.shiftbudget.ShiftBudgetErrorCode;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetAllocationEntity;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetConsumptionEntity;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetMonthlyCloseEventEntity;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetMonthlyCloseEventRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetRateQueryRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * CMP-260909-2152 月次締め後訂正で shiftbudget が受け持つ TX（自ドメインの Repository だけを使う）。
 *
 * <p>段取り役が budget の訂正 TX へ渡す「締め時点の事実」を値で返す読取、締めイベントの補完（旧締め用）、
 * ADD の勤務枠検証、「締め後に未計上の勤務」候補の算出を担う。budget の表には触れない。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ShiftBudgetCorrectionSnapshotService {

    private final ShiftBudgetAllocationRepository allocationRepository;
    private final ShiftBudgetConsumptionRepository consumptionRepository;
    private final ShiftBudgetMonthlyCloseEventRepository closeEventRepository;
    private final ShiftBudgetRateQueryRepository rateQueryRepository;
    private final ShiftBudgetClosePeriodResolver periodResolver;

    /**
     * 割当と締め時点の事実。
     *
     * @param closeEventPresent 締めイベント (c) があるか（無ければ旧締めまたは未締め）
     */
    /**
     * @param journalDate 締めイベントの原月次仕訳の日付（α: min(締め期間の終了日, 割当の終了日)）。未締めなら null
     */
    public record Facts(Long allocationId, Long organizationId, Long teamId, LocalDate periodStart, LocalDate periodEnd,
                        boolean closeEventPresent, LocalDate journalDate, Snapshot snapshot) {
    }

    /**
     * 割当・締め対象月の事実を値で返す。他組織の割当・組織に加盟していないチームの割当は 404。
     */
    public Facts snapshot(Long organizationId, Long allocationId, YearMonth month) {
        return factsOf(requireAllocation(organizationId, allocationId), month);
    }

    /**
     * 未計上勤務の一覧が、締めが訂正できるか（{@code ShiftBudgetCorrectionQueryService#requireCorrectable}）を判定するための
     * 事実。{@link #snapshot} と同じ値だが、チームの組織への加盟は問わない（他組織・不在の割当は 404）。一覧は割当が見える限り
     * 返し、離脱したチームの勤務枠・担当者は一覧側が現在 ACTIVE 加盟で絞って出さない（CMP-260909-2152 r13 P1 の契約。
     * 加盟で 404 にすると、離脱後の一覧が空でなく 404 になる）。
     */
    public Facts closeFactsForUncounted(Long organizationId, Long allocationId, YearMonth month) {
        return factsOf(allocationRepository.findByIdAndOrganizationIdAndDeletedAtIsNull(allocationId, organizationId)
                .orElseThrow(() -> new BusinessException(ShiftBudgetErrorCode.ALLOCATION_NOT_FOUND)), month);
    }

    private Facts factsOf(ShiftBudgetAllocationEntity allocation, YearMonth month) {
        Long allocationId = allocation.getId();
        ShiftBudgetMonthlyCloseEventEntity event = closedEvent(allocationId, month);
        // 締めた明細は close_event_id で特定する（複数月にまたがる割当で、他の月の締めの明細を混ぜない）。
        List<ShiftBudgetConsumptionEntity> confirmed = consumptionRepository
                .findByAllocationIdAndStatusInAndDeletedAtIsNull(allocationId,
                        List.of(ShiftBudgetConsumptionStatus.CONFIRMED));
        List<ClosedLine> lines = new ArrayList<>();
        for (ShiftBudgetConsumptionEntity c : confirmed) {
            if (belongsToClose(c, event)) {
                lines.add(new ClosedLine(c.getId(), c.getUserId(), c.getSlotId(), c.getShiftId(), c.getWorkDate(), c.getHours(),
                        c.getHourlyRateSnapshot(), c.getAmount()));
            }
        }
        Set<String> planned = new HashSet<>();
        for (ShiftBudgetConsumptionEntity c : consumptionRepository.findByAllocationIdAndStatusInAndDeletedAtIsNull(
                allocationId, List.of(ShiftBudgetConsumptionStatus.PLANNED))) {
            planned.add(c.getSlotId() + ":" + c.getUserId());
        }
        // 印の無い旧締め（LEGACY_IMPORT）が同じ割当に複数あれば、印の無い確定明細の締めを特定できない（AC22・Codex r7 P1）
        boolean ambiguousLegacy = event != null && event.getOrigin() == ShiftBudgetCloseEventOrigin.LEGACY_IMPORT
                && closeEventRepository.countByAllocationIdAndStateAndOrigin(allocationId,
                        ShiftBudgetCloseEventState.CLOSED, ShiftBudgetCloseEventOrigin.LEGACY_IMPORT) > 1;
        Snapshot snapshot = new Snapshot(event == null ? null : event.getActorKind().name(),
                event == null ? null : event.getActorUserId(), event == null ? null : event.getClosedAt(),
                lines, planned, ambiguousLegacy);
        return new Facts(allocation.getId(), allocation.getOrganizationId(), allocation.getTeamId(),
                allocation.getPeriodStart(), allocation.getPeriodEnd(), event != null,
                event == null ? null : event.getJournalDate(), snapshot);
    }

    /**
     * 割当×締め期間キーの CLOSED の締めイベント（α の3段締めの Commit 済み、または旧締めの取り込み）。無ければ null（未締め）。
     */
    private ShiftBudgetMonthlyCloseEventEntity closedEvent(Long allocationId, YearMonth periodKey) {
        return closeEventRepository.findByAllocationIdAndTargetMonthAndState(allocationId, periodKey.toString(),
                ShiftBudgetCloseEventState.CLOSED).orElse(null);
    }

    /**
     * 確定明細が、この締めイベントの明細か。印（close_event_id）がこの締めと一致する行、または
     * 印の無い旧行（導入前に確定。{@code NULL}）で、この締めが旧締めの取り込み（α の LEGACY_IMPORT）の場合。
     * 印の無い旧行を新しい印付きの締め（3段締め）へは混ぜない。旧締めが複数ある割当では、旧行がどの旧締めのものか
     * 特定できないため、合計の一致に依らず budget の締め記録の作成・履歴が BUDGET_033 で拒否する
     * （{@code Snapshot#ambiguousLegacyClose}。誤った月へ訂正を作らない）。
     */
    private static boolean belongsToClose(ShiftBudgetConsumptionEntity c, ShiftBudgetMonthlyCloseEventEntity event) {
        if (c.getCloseEventId() != null) {
            return event != null && c.getCloseEventId().equals(event.getId());
        }
        return event == null || event.getOrigin() == ShiftBudgetCloseEventOrigin.LEGACY_IMPORT;
    }

    /**
     * ADD の勤務日が、締め期間キーの締め期間（{@link ShiftBudgetClosePeriodResolver} で解決。締め日が末日でない組織では
     * 暦月と一致しない）と割当期間の共通範囲に入っているか。範囲外は 400（別の締め期間へ計上する入口になるため）。
     * 未計上勤務の一覧（{@link ShiftBudgetUncountedShiftService#list}）と同じ範囲で判定する。
     */
    public void requireWorkDateInClosePeriod(Long organizationId, Long allocationId, YearMonth periodKey,
                                             LocalDate workDate) {
        ShiftBudgetAllocationEntity allocation = requireAllocation(organizationId, allocationId);
        ShiftBudgetClosePeriodResolver.ResolvedPeriod period = periodResolver.resolve(organizationId, periodKey);
        LocalDate from = period.start().isAfter(allocation.getPeriodStart()) ? period.start() : allocation.getPeriodStart();
        LocalDate to = period.end().isBefore(allocation.getPeriodEnd()) ? period.end() : allocation.getPeriodEnd();
        if (workDate == null || workDate.isBefore(from) || workDate.isAfter(to)) {
            throw new BusinessException(ShiftBudgetErrorCode.CORRECTION_INVALID_REQUEST);
        }
    }

    /**
     * ADD の勤務枠が、この割当の勤務か。他チーム・他割当の枠・シフト不一致・割当期間外の枠は 404、
     * 枠の実日付が要求の勤務日と違うときは 400（別の月の締めへ二重計上する入口になるため）。
     */
    public void requireSlotOfAllocation(Long organizationId, Long allocationId, Long slotId, Long shiftId,
                                        LocalDate workDate) {
        ShiftBudgetAllocationEntity allocation = requireAllocation(organizationId, allocationId);
        List<Object[]> owner = rateQueryRepository.findSlotOwner(slotId);
        if (owner.isEmpty()) {
            throw new BusinessException(ShiftBudgetErrorCode.CORRECTION_SLOT_NOT_FOUND);
        }
        Long slotTeam = ((Number) owner.get(0)[0]).longValue();
        Long slotShift = ((Number) owner.get(0)[1]).longValue();
        if (shiftId != null && !shiftId.equals(slotShift)) {
            throw new BusinessException(ShiftBudgetErrorCode.CORRECTION_SLOT_NOT_FOUND);
        }
        // 組織全体の割当は、勤務日ごとの計上先の規則で判定する（未計上一覧と同じ条件。Codex r3 P2-D）
        boolean mine = allocation.getTeamId() != null
                ? allocation.getTeamId().equals(slotTeam)
                : rateQueryRepository.countOrgWideSlot(organizationId, slotId) > 0;
        if (!mine) {
            throw new BusinessException(ShiftBudgetErrorCode.CORRECTION_SLOT_NOT_FOUND);
        }
        LocalDate slotDate = LocalDate.parse((String) owner.get(0)[2]);
        if (slotDate.isBefore(allocation.getPeriodStart()) || slotDate.isAfter(allocation.getPeriodEnd())) {
            throw new BusinessException(ShiftBudgetErrorCode.CORRECTION_SLOT_NOT_FOUND);
        }
        if (!slotDate.equals(workDate)) {
            throw new BusinessException(ShiftBudgetErrorCode.CORRECTION_INVALID_REQUEST);
        }
    }

    private ShiftBudgetAllocationEntity requireAllocation(Long organizationId, Long allocationId) {
        ShiftBudgetAllocationEntity allocation = allocationRepository
                .findByIdAndOrganizationIdAndDeletedAtIsNull(allocationId, organizationId)
                .orElseThrow(() -> new BusinessException(ShiftBudgetErrorCode.ALLOCATION_NOT_FOUND));
        // 組織に加盟していないチームの割当は存在を伏せる（既存の割当 API と同じ 404）
        if (allocation.getTeamId() != null
                && rateQueryRepository.countTeamInOrganization(allocation.getTeamId(), organizationId) == 0) {
            throw new BusinessException(ShiftBudgetErrorCode.ALLOCATION_NOT_FOUND);
        }
        return allocation;
    }
}
