package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.shift.api.ShiftBudgetPublicationRequestedEvent;
import com.mannschaft.app.shiftbudget.ShiftBudgetDeferralState;
import com.mannschaft.app.shiftbudget.UuidBytes;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetRateQueryRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetRecordDeferralRepository;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationCompletionService.PreparedCompletion;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.Completion;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.ExecutionKey;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetRecordDeferralService.ReplayOutcome;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 確保済みの公開中の遅延行について、実行を固定し、予算の終端と遅延行の解決をまとめて行う。 */
@Service
@RequiredArgsConstructor
public class ShiftBudgetPublishedDeferralExecutionService {
    private final ShiftBudgetPublicationDeferralTargetStore targets;
    private final ShiftBudgetPublicationCompletionService completion;
    private final ShiftBudgetPublicationCoordinator coordinator;
    private final ShiftBudgetPublicationOperationJournal journal;
    private final ShiftBudgetRecordDeferralRepository deferrals;
    private final ShiftBudgetRateQueryRepository schedules;

    /** 確保した遅延行の識別子と発生時刻。公開世代は再実行入口が現在値を読み、遅延行に束縛する。 */
    public record ClaimedDeferral(UUID id, long scheduleId, Instant createdAt) {
        public ClaimedDeferral {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(createdAt, "createdAt");
            if (scheduleId <= 0) {
                throw new IllegalArgumentException("公開回収のシフト表IDが不正です");
            }
        }
    }

    /**
     * 公開中と確認して確保した遅延行を再実行する。リース喪失は破棄とし、処理失敗は呼び出し元の再試行へ返す。
     * 公開状態が途中で失効した行は解決せず、次の回収で公開状態を取り直せるようにする。
     */
    public ReplayOutcome replayClaimed(ClaimedDeferral deferral, String owner) {
        Runnable requireLease = leaseGuard(deferral, owner);
        try {
            requireLease.run();
            PublishedTarget current = publishedTarget(deferral.scheduleId());
            ExecutionKey bound = bind(deferral, owner, current.generation());
            if (bound.generation() < current.generation()) {
                closeStale(bound, prepare(deferral, bound, current.teamId(), requireLease), requireLease);
                bound = bind(deferral, owner, current.generation());
            }
            if (bound.generation() != current.generation()) {
                throw new IllegalStateException("遅延記録の再実行対象が現在の公開世代と一致しません");
            }

            PreparedCompletion prepared = prepare(deferral, bound, current.teamId(), requireLease);
            if (prepared.completion() == Completion.STALE) {
                closeStale(bound, prepared, requireLease);
                throw new IllegalStateException("公開状態が変わったため遅延記録を再確認する必要があります");
            }
            if (prepared.alreadyFinished()) {
                throw new IllegalStateException("未解決の遅延記録が業務完了済みの実行を参照しています");
            }

            boolean redeferred = prepared.deferredCount() > 0;
            var state = redeferred ? ShiftBudgetDeferralState.REDEFERRED : ShiftBudgetDeferralState.REPLAYED;
            requireLease.run();
            return switch (journal.tryFinishAndAcknowledgeDeferral(bound, prepared.completion(), deferral.id(),
                    owner, state)) {
                case ACKNOWLEDGED -> redeferred ? ReplayOutcome.REDEFERRED : ReplayOutcome.REPLAYED;
                case LEASE_OR_TARGET_LOST -> ReplayOutcome.DISCARDED;
                case NOT_READY -> throw new IllegalStateException("公開回収の対象または予約解放が未確定です");
            };
        } catch (LeaseLostException lost) {
            return ReplayOutcome.DISCARDED;
        }
    }

    /** 非公開の取消に入る前に、現在の遅延行に束縛された公開実行を失効として終端にする。 */
    boolean settleNonPublishedBinding(ClaimedDeferral deferral, String owner, Long teamId) {
        Runnable requireLease = leaseGuard(deferral, owner);
        try {
            var existing = targets.renewExistingBinding(deferral.id(), owner, deferral.scheduleId())
                    .orElseThrow(LeaseLostException::new);
            if (existing.key().isEmpty()) {
                return true;
            }
            var bound = existing.key().orElseThrow();
            if (coordinator.findExecutionCompletion(bound).filter(Completion.STALE::equals).isPresent()) {
                requireLease.run();
                return true;
            }
            if (teamId == null) {
                // 物理削除で監査スコープを失った実行は、先行効果を確認できるまで未解決にする。
                throw new IllegalStateException("物理削除されたシフト表の確定結果を引き継ぐ組織範囲を確認できません");
            }
            closeStale(bound, prepare(deferral, bound, teamId, requireLease), requireLease);
            return true;
        } catch (LeaseLostException lost) {
            return false;
        }
    }

    private Runnable leaseGuard(ClaimedDeferral deferral, String owner) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("遅延記録の公開回収は TX 内から呼べません");
        }
        Objects.requireNonNull(deferral, "deferral");
        if (owner == null || owner.isBlank() || owner.length() > 36) {
            throw new IllegalArgumentException("公開回収のリース所有者が不正です");
        }
        byte[] deferralId = UuidBytes.toBytes(deferral.id());
        return () -> {
            if (deferrals.extend(deferralId, owner) != 1) {
                throw new LeaseLostException();
            }
        };
    }

    private ExecutionKey bind(ClaimedDeferral deferral, String owner, long generation) {
        return targets.bindOrRenew(deferral.id(), owner, deferral.scheduleId(), generation)
                .orElseThrow(LeaseLostException::new);
    }

    private PreparedCompletion prepare(ClaimedDeferral deferral, ExecutionKey bound, long teamId,
                                       Runnable requireLease) {
        var event = new ShiftBudgetPublicationRequestedEvent(bound.executionId(), bound.scheduleId(), teamId,
                bound.generation(), null, deferral.createdAt());
        return completion.prepareDeferralCompletion(event, requireLease);
    }

    private void closeStale(ExecutionKey bound, PreparedCompletion prepared, Runnable requireLease) {
        if (prepared.completion() != Completion.STALE) {
            throw new IllegalStateException("先行する公開実行の失効を確認できません");
        }
        requireLease.run();
        if (!prepared.alreadyFinished() && !coordinator.tryFinishExecution(bound, Completion.STALE)) {
            throw new IllegalStateException("失効した公開回収の予約解放が未確定です");
        }
        requireLease.run();
    }

    private PublishedTarget publishedTarget(long scheduleId) {
        var rows = schedules.findScheduleBasics(scheduleId);
        if (!rows.isEmpty()) {
            Object[] row = rows.getFirst();
            boolean active = Boolean.FALSE.equals(row[2]) || (row[2] instanceof Number value && value.longValue() == 0);
            if (active && "PUBLISHED".equals(String.valueOf(row[1]))) {
                return new PublishedTarget(((Number) row[0]).longValue(), ((Number) row[3]).longValue());
            }
        }
        throw new IllegalStateException("公開中の遅延記録として再実行できません");
    }

    private record PublishedTarget(long teamId, long generation) {}

    private static final class LeaseLostException extends RuntimeException {}
}
