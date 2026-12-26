package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.budget.dto.ShiftBudgetAddedSlotUsers;
import com.mannschaft.app.budget.service.ShiftBudgetCorrectionQueryService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.transaction.NonTransactionalEntryGuard;
import com.mannschaft.app.shiftbudget.ShiftBudgetFeatureService;
import com.mannschaft.app.shiftbudget.dto.UncountedShiftListResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 締め期間一覧・未計上勤務の参照の入口（認可・機能フラグを TX の外で行う Facade。CMP-260909-2152 確定設計 r12 §2・§9）。
 *
 * <p>すべて組織 BUDGET_VIEW。他組織の割当は実在を漏らさず 404。SYSTEM_ADMIN 単独は 403。</p>
 */
@RequiredArgsConstructor
@Service
public class ShiftBudgetClosePeriodFacade {

    /** 期間一覧の範囲の上限（月数）。 */
    static final int MAX_LIST_MONTHS = 36;

    private final ShiftBudgetScopeAccessPolicy policy;
    private final ShiftBudgetFeatureService featureService;
    private final ShiftBudgetClosePeriodResolver periodResolver;
    private final ShiftBudgetUncountedShiftService uncountedShiftService;
    private final ShiftBudgetCorrectionQueryService correctionQueryService;
    private final ShiftBudgetCorrectionSnapshotService snapshotService;

    /** 組織の締め期間一覧（期間キー [from, to]）。from&gt;to または範囲が36か月超は 400。 */
    public List<ShiftBudgetClosePeriodResolver.ResolvedPeriod> listByOrganization(Long organizationId, YearMonth from,
                                                                                   YearMonth to) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        Long userId = SecurityUtils.getCurrentUserId();
        featureService.requireEnabled(organizationId);
        policy.requireBudgetView(userId, organizationId);
        if (from.isAfter(to) || ChronoUnit.MONTHS.between(from, to) + 1 > MAX_LIST_MONTHS) {
            throw new BusinessException(CommonErrorCode.COMMON_001);
        }
        return periodResolver.list(organizationId, from, to);
    }

    /** 割当と重なる締め期間の一覧。 */
    public ShiftBudgetUncountedShiftService.AllocationPeriods listByAllocation(Long organizationId,
                                                                              Long allocationId) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        Long userId = SecurityUtils.getCurrentUserId();
        featureService.requireEnabled(organizationId);
        policy.requireBudgetView(userId, organizationId);
        return uncountedShiftService.periodsOfAllocation(organizationId, allocationId);
    }

    /**
     * 締め済み期間の未計上勤務（枠×人で計上済みでない勤務）。未締めの期間キーは 409。
     *
     * <p>CMP-260909-2152 β（AC21）: shiftbudget の読取 TX の候補から、budget の読取 TX で読んだ
     * 「生存する締め後追加（ADD）の勤務枠×人」を除き、ADD の expected_revision（締め記録の訂正番号）を添える。
     * 両ドメインの値はこの TX の外で合成する（新しい表は作らない）。追加の初期値（時間・時給）は組織 BUDGET_ADMIN の
     * 閲覧者にだけ返す（BUDGET_VIEW のみには伏せる。2026-12-16 マスター御裁可）。</p>
     */
    public UncountedShiftListResponse uncountedShifts(Long organizationId, Long allocationId, YearMonth periodKey) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        Long userId = SecurityUtils.getCurrentUserId();
        featureService.requireEnabled(organizationId);
        policy.requireBudgetView(userId, organizationId);
        boolean budgetAdmin = policy.isBudgetAdmin(userId, organizationId);
        List<ShiftBudgetUncountedShiftService.UncountedShift> shifts =
                uncountedShiftService.list(organizationId, allocationId, periodKey);
        // 訂正の登録・履歴と同じ判定で、訂正できない締め（導入前に汎用取消された月次締め仕訳・明細集合を特定できない旧締め）は
        // 候補を出さず 409 BUDGET_033 にする（追加できない候補を並べない。Codex r9 P1）
        ShiftBudgetCorrectionSnapshotService.Facts facts = snapshotService.closeFactsForUncounted(organizationId, allocationId, periodKey);
        correctionQueryService.requireCorrectable(allocationId, facts.journalDate(), facts.snapshot());
        // 追加済みの判定は割当をまたいで勤務枠×人で見る（別の割当の締めで追加した勤務枠が移ってきても候補に出さない。Codex r3 P1-B）
        ShiftBudgetAddedSlotUsers added = correctionQueryService.addedSlotUsers(allocationId, periodKey.toString(),
                shifts.stream().map(ShiftBudgetUncountedShiftService.UncountedShift::slotId).distinct().toList());
        Set<ShiftBudgetAddedSlotUsers.SlotUser> addedSet = new HashSet<>(added.slotUsers());
        // 締め済みの原明細がある勤務枠×人は、原明細がすべて最新の訂正で取り消されているときだけ候補に残す
        // （ADD の重複検査と同じ規則。budget の訂正行で一括判定する。Codex r6 P1）
        Set<Long> cancelled = correctionQueryService.cancelledOriginals(shifts.stream()
                .flatMap(s -> s.confirmedConsumptionIds().stream()).distinct().toList());
        List<ShiftBudgetUncountedShiftService.UncountedShift> remaining = shifts.stream()
                .filter(s -> !addedSet.contains(new ShiftBudgetAddedSlotUsers.SlotUser(s.slotId(), s.userId())))
                .filter(s -> cancelled.containsAll(s.confirmedConsumptionIds()))
                .toList();
        // 組織を離脱した勤務者は追加できない（登録時の所属検査と同じ条件を一括で見て、追加不可の理由を返す。Codex r4 P2）
        Set<Long> addableWorkers = budgetAdmin
                ? policy.filterAddableWorkers(organizationId,
                        remaining.stream().map(ShiftBudgetUncountedShiftService.UncountedShift::userId).distinct().toList())
                : Set.of();
        return UncountedShiftListResponse.from(remaining, added.revision(), budgetAdmin, addableWorkers);
    }
}
