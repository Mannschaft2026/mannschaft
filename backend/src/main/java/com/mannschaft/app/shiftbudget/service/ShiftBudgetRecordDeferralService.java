package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.common.transaction.NonTransactionalEntryGuard;
import com.mannschaft.app.shift.event.ShiftPublishedEvent;
import com.mannschaft.app.shiftbudget.ShiftBudgetDeferralState;
import com.mannschaft.app.shiftbudget.ShiftBudgetFailedEventType;
import com.mannschaft.app.shiftbudget.ShiftBudgetFeatureService;
import com.mannschaft.app.shiftbudget.UuidBytes;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetRecordDeferralEntity;
import com.mannschaft.app.shiftbudget.listener.ShiftBudgetConsumptionRecordListener;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetMonthlyCloseEventRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetRateQueryRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetRecordDeferralRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 遅延記録（shift_budget_record_deferrals）の確保・延長・確定・再実行（CMP-260909-2152 確定設計 r12 §4.4）。
 *
 * <p>確保・延長・確定は DB の NOW() と所有者（claimed_by）で判定する。確保で attempt_count を +1 し、リースは30分。
 * 確定は所有者のみ（0行なら結果を破棄する）。リース切れ後は別の回収者が再確保でき、旧所有者の延長・確定は0行になる。
 * 重なりは最大で処理中の勤務枠1つ分で、その枠も割当ロックと current read で冪等に収束する。</p>
 *
 * <p>再実行は現在のスケジュール状態で分岐する: 公開中（PUBLISHED かつ未論理削除）なら整合取消のあと公開の記録を同期で実行、
 * それ以外（ARCHIVED・論理削除・公開取消）なら取消を同期で実行。結果は failed 0 かつ deferred 0 で REPLAYED、deferred ≥ 1 で
 * REDEFERRED（新イベント用の遅延行は記録・取消側が作成）、failed ≥ 1 または例外で PENDING のまま last_error を記録して所有解除し、
 * 次に再試行できる時刻（next_attempt_at。試行回数に応じた指数バックオフ）まで回収バッチの対象から外す。</p>
 *
 * <p>CMP-260909-2152 r13: 公開中の整合取消は、再公開の掃除と同じく組織別の機能フラグで絞る（機能 OFF 組織の旧世代 PLANNED と
 * 実額は残す）。回収で実際に取り消した組織と件数は、通常の取消と同じ監査処理（{@link ShiftBudgetCancellationAuditService}）に通す。</p>
 */
@Slf4j
@Service
public class ShiftBudgetRecordDeferralService {

    private final ShiftBudgetRecordDeferralRepository deferralRepository;
    private final ShiftBudgetRateQueryRepository rateQueryRepository;
    private final ShiftBudgetConsumptionService consumptionService;
    private final ShiftBudgetLockStepHooks hooks;
    private final ObjectProvider<ShiftBudgetConsumptionRecordListener> recordListenerProvider;
    private final ShiftBudgetFailedEventService failedEventService;
    private final ShiftBudgetMonthlyCloseEventRepository eventRepository;
    private final ShiftBudgetAllocationRepository allocationRepository;
    private final ShiftBudgetConsumptionRepository consumptionRepository;
    private final ShiftBudgetFeatureService featureService;
    private final ShiftBudgetCancellationAuditService cancellationAuditService;
    private final Clock wallClock;

    public ShiftBudgetRecordDeferralService(ShiftBudgetRecordDeferralRepository deferralRepository,
                                            ShiftBudgetRateQueryRepository rateQueryRepository,
                                            ShiftBudgetConsumptionService consumptionService,
                                            ShiftBudgetLockStepHooks hooks,
                                            ObjectProvider<ShiftBudgetConsumptionRecordListener> recordListenerProvider,
                                            ShiftBudgetFailedEventService failedEventService,
                                            ShiftBudgetMonthlyCloseEventRepository eventRepository,
                                            ShiftBudgetAllocationRepository allocationRepository,
                                            ShiftBudgetConsumptionRepository consumptionRepository,
                                            ShiftBudgetFeatureService featureService,
                                            ShiftBudgetCancellationAuditService cancellationAuditService,
                                            @Qualifier("wallClock") Clock wallClock) {
        this.deferralRepository = deferralRepository;
        this.rateQueryRepository = rateQueryRepository;
        this.consumptionService = consumptionService;
        this.hooks = hooks;
        this.recordListenerProvider = recordListenerProvider;
        this.failedEventService = failedEventService;
        this.eventRepository = eventRepository;
        this.allocationRepository = allocationRepository;
        this.consumptionRepository = consumptionRepository;
        this.featureService = featureService;
        this.cancellationAuditService = cancellationAuditService;
        this.wallClock = wallClock;
    }

    /** 確保 → 再実行 → 確定。確保できなければ {@link ReplayOutcome#NOT_CLAIMED}、確定が0行なら {@link ReplayOutcome#DISCARDED}。 */
    public ReplayOutcome replay(UUID deferralId, String owner) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        byte[] id = UuidBytes.toBytes(deferralId);
        if (deferralRepository.claim(id, owner) != 1) {
            return ReplayOutcome.NOT_CLAIMED;
        }
        try {
            hooks.afterDeferralClaimed(deferralId, owner);
            if (!extendLease(deferralId, owner)) {
                return ReplayOutcome.DISCARDED;
            }
            ShiftBudgetRecordDeferralEntity deferral = deferralRepository.findById(deferralId)
                    .orElseThrow(() -> new IllegalStateException("遅延記録が見つかりません: id=" + deferralId));
            Long shiftId = deferral.getShiftId();

            List<Object[]> basics = rateQueryRepository.findScheduleBasics(shiftId);
            boolean published = !basics.isEmpty() && "PUBLISHED".equals(String.valueOf(basics.get(0)[1]))
                    && !truthy(basics.get(0)[2]);
            // 現在の公開世代（CMP-261021-0718）。取消はこの世代を上限にし、記録はこの世代の公開イベントとして再実行する。
            // 読んだ後に再公開されても、新世代の行には触れず（取消）、古い世代の記録は不受理になる（記録）ので安全側に倒れる
            long generation = basics.isEmpty() || basics.get(0)[3] == null ? 0L : ((Number) basics.get(0)[3]).longValue();
            Long teamId = basics.isEmpty() || basics.get(0)[0] == null ? null : ((Number) basics.get(0)[0]).longValue();
            int deferred = 0;
            boolean failed = false;
            String failureText = null;
            if (published) {
                // 整合取消は再公開の掃除と同じく機能有効組織の行に限る（CMP-260909-2152 r13 P1）。機能 OFF 組織の旧世代 PLANNED を
                // 取り消すと、後続の公開リスナーは OFF 組織に再計上しないため残高だけが減る
                Set<Long> enabledOrganizations = enabledOrganizationsOf(shiftId);
                if (!enabledOrganizations.isEmpty()) {
                    ShiftBudgetConsumptionService.CancelOutcome reconciled =
                            consumptionService.cancelForShiftInOrganizations(shiftId, generation, enabledOrganizations);
                    deferred += reconciled.deferred();
                    auditCancellation(deferralId, shiftId, teamId, reconciled);
                }
                if (!extendLease(deferralId, owner)) {
                    return ReplayOutcome.DISCARDED;
                }
                ShiftRecordOutcome outcome = recordListenerProvider.getObject()
                        .onShiftPublished(new ShiftPublishedEvent(shiftId, teamId, null, LocalDateTime.now(wallClock), generation));
                deferred += outcome.deferred();
                if (outcome.failed() > 0) {
                    failed = true;
                    failureText = "記録の再実行で失敗: " + outcome.failures();
                }
            } else {
                hooks.beforeReplayCancelTx(deferralId, shiftId);
                ShiftBudgetConsumptionService.CancelOutcome cancelled = consumptionService.cancelForShift(shiftId, generation);
                deferred += cancelled.deferred();
                auditCancellation(deferralId, shiftId, teamId, cancelled);
            }

            if (failed) {
                deferralRepository.releaseWithError(id, owner, truncate(failureText));
                recordReplayFailure(deferral, failureText);
                return ReplayOutcome.FAILED;
            }
            ShiftBudgetDeferralState state = deferred > 0 ? ShiftBudgetDeferralState.REDEFERRED : ShiftBudgetDeferralState.REPLAYED;
            if (deferralRepository.resolve(id, owner, state.name()) != 1) {
                log.warn("F08.7 遅延記録: 確定が0行（所有喪失）のため結果を破棄: id={}, owner={}", deferralId, owner);
                return ReplayOutcome.DISCARDED;
            }
            return state == ShiftBudgetDeferralState.REDEFERRED ? ReplayOutcome.REDEFERRED : ReplayOutcome.REPLAYED;
        } catch (Exception e) {
            String text = e.getClass().getSimpleName() + ": " + e.getMessage();
            log.error("F08.7 遅延記録: 再実行に失敗（PENDING のまま残し回収バッチに任せる）: id={}", deferralId, e);
            try {
                deferralRepository.releaseWithError(id, owner, truncate(text));
                deferralRepository.findById(deferralId).ifPresent(d -> recordReplayFailure(d, text));
            } catch (Exception releaseEx) {
                log.error("F08.7 遅延記録: 失敗の記録・所有解除に失敗: id={}", deferralId, releaseEx);
            }
            return ReplayOutcome.FAILED;
        }
    }

    /** シフトの生存消化（PLANNED／CONFIRMED）の計上先組織のうち、機能フラグが有効な組織。 */
    private Set<Long> enabledOrganizationsOf(Long shiftId) {
        Set<Long> enabled = new LinkedHashSet<>();
        Set<Long> seen = new LinkedHashSet<>();
        for (ShiftBudgetConsumptionRepository.PlannedAllocationRow row : consumptionRepository.findLiveAllocationRowsByShiftId(shiftId)) {
            Long organizationId = row.getOrganizationId();
            if (organizationId != null && seen.add(organizationId) && featureService.isEnabled(organizationId)) {
                enabled.add(organizationId);
            }
        }
        return enabled;
    }

    /**
     * 回収で実際に取り消した分を、通常の取消と同じ監査処理に通す（CMP-260909-2152 r13 P2）。取消はコミット済みなので、
     * 監査の投入失敗で回収の結果（REPLAYED 等）は変えない（再実行しても取消対象は残っておらず、監査は回復しない）。
     */
    private void auditCancellation(UUID deferralId, Long shiftId, Long teamId,
                                   ShiftBudgetConsumptionService.CancelOutcome outcome) {
        if (outcome.cancelled() <= 0) {
            return;
        }
        try {
            cancellationAuditService.recordCancelled(shiftId, teamId, null, outcome,
                    ShiftBudgetCancellationAuditService.SOURCE_DEFERRAL_REPLAY);
        } catch (Exception e) {
            log.error("F08.7 遅延記録: 回収で成立した取消の監査投入に失敗（取消は確定済み）: id={}, shiftId={}, cancelled={}",
                    deferralId, shiftId, outcome.cancelledByOrganization(), e);
        }
    }

    /** リース延長。0行（所有喪失）なら false。 */
    public boolean extendLease(UUID deferralId, String owner) {
        return deferralRepository.extend(UuidBytes.toBytes(deferralId), owner) == 1;
    }

    private void recordReplayFailure(ShiftBudgetRecordDeferralEntity deferral, String text) {
        try {
            Long allocationId = eventRepository.findAllocationIdById(deferral.getCloseEventId()).orElse(null);
            if (allocationId == null) {
                return;
            }
            allocationRepository.findById(allocationId).ifPresent(a -> failedEventService.recordFailure(
                    a.getOrganizationId(), ShiftBudgetFailedEventType.MONTHLY_CLOSE, a.getId(),
                    Map.of("operation", "DEFERRAL_REPLAY_FAILED", "shift_schedule_id", deferral.getShiftId(),
                            "close_event_id", deferral.getCloseEventId().toString()),
                    text));
        } catch (Exception e) {
            log.error("F08.7 遅延記録: 失敗イベントの記録に失敗: deferralId={}", deferral.getId(), e);
        }
    }

    private static String truncate(String text) {
        if (text == null) {
            return null;
        }
        return text.length() > 500 ? text.substring(0, 500) : text;
    }

    private static boolean truthy(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        return value instanceof Number n && n.longValue() != 0;
    }

    /** 再実行の結果。 */
    public enum ReplayOutcome {
        NOT_CLAIMED,
        REPLAYED,
        REDEFERRED,
        FAILED,
        DISCARDED
    }
}
