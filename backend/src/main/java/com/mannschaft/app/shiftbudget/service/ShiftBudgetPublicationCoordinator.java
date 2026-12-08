package com.mannschaft.app.shiftbudget.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.common.UuidV7;
import com.mannschaft.app.common.transaction.NonTransactionalEntryGuard;
import com.mannschaft.app.shift.api.ShiftPublicationReservationApi;
import com.mannschaft.app.shift.api.ShiftPublicationReservationApi.Outcome;
import com.mannschaft.app.shift.api.ShiftPublicationReservationApi.ReservationState;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.Attempt;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.OperationKey;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.State;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** シフト予約と予算確定を別々の所有TXで進める、公開処理の非TX段取り役。 */
@Service
public class ShiftBudgetPublicationCoordinator {
    /** BUSY は副作用のない終了ではなく、新しい配送または試行が必要であることを示す。 */
    public enum Status { COMMITTED, UNAVAILABLE, BUSY }

    /** 確定時だけ、自領TXで永続化された結果を持つ。 */
    public record Result(Status status, JsonNode result) {}

    private final ShiftBudgetPublicationOperationJournal journal;
    private final ShiftPublicationReservationApi shift;
    private final TransactionTemplate budgetTransaction;

    public ShiftBudgetPublicationCoordinator(ShiftBudgetPublicationOperationJournal journal,
                                              ShiftPublicationReservationApi shift,
                                              PlatformTransactionManager transactions) {
        this.journal = journal;
        this.shift = shift;
        budgetTransaction = new TransactionTemplate(transactions);
        budgetTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        budgetTransaction.setName(ShiftBudgetPublicationCoordinator.class.getName() + ".budgetWrite");
    }

    /**
     * 同一業務キーには永続結果を返す。予約競合や回復側の中止は BUSY を返し、世代の不受理と区別する。
     * {@code budgetWrite} は予算所有の書き込みだけを行う。同じTXで結果まで保存するため、別TXを
     * 始めたりシフトAPI・監査・通知へ入ったりしてはならない。
     */
    public Result execute(OperationKey key, Supplier<JsonNode> budgetWrite) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        Objects.requireNonNull(budgetWrite, "budgetWrite");
        Attempt attempt = journal.begin(key, UuidV7.generate());
        if (attempt.state().isTerminal()) {
            return finish(attempt, Status.BUSY);
        }

        ReservationState reservation = shift.reserve(key.scheduleId(), key.generation(), attempt.id());
        return switch (reservation) {
            case ACTIVE -> writeGranted(attempt.id(), budgetWrite);
            case BUSY -> new Result(Status.BUSY, null);
            case UNAVAILABLE -> finish(journal.abort(attempt.id()), Status.UNAVAILABLE);
            case ABORTED -> finish(readMatchingTerminal(key, attempt.id(), State.ABORTED), Status.BUSY);
            case COMMITTED -> finish(readMatchingTerminal(key, attempt.id(), State.COMMITTED), Status.BUSY);
        };
    }

    private Result writeGranted(UUID attemptId, Supplier<JsonNode> budgetWrite) {
        Attempt granted = journal.markGranted(attemptId);
        if (granted.state().isTerminal()) {
            // 予約応答の喪失や遅延中に予算の終端が先行していても、業務書き込みに進まない。
            return finish(granted, Status.BUSY);
        }
        Attempt outcome = budgetTransaction.execute(status ->
                journal.completeInCurrentTransaction(attemptId, budgetWrite));
        return finish(Objects.requireNonNull(outcome), Status.BUSY);
    }

    private Attempt readMatchingTerminal(OperationKey key, UUID attemptId, State expected) {
        // REQUIRES_NEWでPRIMARYの同じ試行IDを再読する。readOnlyのレプリカでは先行した確定を見落とす。
        Attempt attempt = journal.begin(key, attemptId);
        if (attempt.state() != expected) {
            throw new IllegalStateException("シフト予約と予算試行の終端が一致しません: " + attemptId);
        }
        return attempt;
    }

    private Result finish(Attempt attempt, Status ifAborted) {
        release(attempt);
        return attempt.state() == State.COMMITTED ? new Result(Status.COMMITTED, attempt.result())
                : new Result(ifAborted, null);
    }

    private void release(Attempt attempt) {
        if (!attempt.state().isTerminal()) {
            throw new IllegalStateException("予算試行は確定または中止の永続化後にのみ解放できます: " + attempt.id());
        }
        if (attempt.releasedAt() != null) {
            return;
        }
        OperationKey key = attempt.key();
        Outcome outcome = attempt.state() == State.COMMITTED ? Outcome.COMMITTED : Outcome.ABORTED;
        ReservationState expected = outcome == Outcome.COMMITTED ? ReservationState.COMMITTED : ReservationState.ABORTED;
        if (shift.close(key.scheduleId(), key.generation(), attempt.id(), outcome) != expected) {
            throw new IllegalStateException("予算試行の終端に対応するシフト予約の解放を確認できません: " + attempt.id());
        }
        journal.markReleased(attempt.id());
    }

    /**
     * 障害から再実行し、終端済みの未解放を閉じる。古さは予算側の中止候補を決める条件でしかなく、
     * 行ロックで最新状態を読み直して終端が永続化されるまでシフトの解放は行わない。
     * 一件の失敗で他の解放を止めず、失敗は運用入口に返す。
     */
    public void recover(Instant cutoff, int limit) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        Objects.requireNonNull(cutoff, "cutoff");
        Set<UUID> releaseAttempted = new HashSet<>();
        List<RuntimeException> failures = new ArrayList<>();
        for (Attempt candidate : journal.findUnreleased(limit)) {
            recoverOne(candidate.id(), () -> candidate, releaseAttempted, failures);
        }
        for (Attempt candidate : journal.findStaleOpen(cutoff, limit)) {
            recoverOne(candidate.id(), () -> journal.abortIfStale(candidate.id(), cutoff), releaseAttempted, failures);
        }
        if (!failures.isEmpty()) {
            var failure = new IllegalStateException("公開予算の予約回復に失敗しました", failures.getFirst());
            failures.stream().skip(1).forEach(failure::addSuppressed);
            throw failure;
        }
    }

    private void recoverOne(UUID attemptId, Supplier<Attempt> readOrAbort, Set<UUID> releaseAttempted,
                            List<RuntimeException> failures) {
        if (releaseAttempted.contains(attemptId)) {
            return;
        }
        try {
            Attempt attempt = readOrAbort.get();
            if (attempt.state().isTerminal()) {
                releaseAttempted.add(attemptId);
                release(attempt);
            }
        } catch (RuntimeException failure) {
            failures.add(new IllegalStateException("公開予算試行の回復に失敗しました: " + attemptId, failure));
        }
    }
}
