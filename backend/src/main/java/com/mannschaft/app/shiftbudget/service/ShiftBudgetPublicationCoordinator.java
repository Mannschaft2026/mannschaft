package com.mannschaft.app.shiftbudget.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.common.UuidV7;
import com.mannschaft.app.shift.api.ShiftPublicationReservationApi;
import com.mannschaft.app.shift.api.ShiftPublicationReservationApi.Outcome;
import com.mannschaft.app.shift.api.ShiftPublicationReservationApi.ReservationState;
import com.mannschaft.app.shift.api.ShiftPublicationReservationApi.ReservedSlotInput;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.Attempt;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.AttemptNotFoundException;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.CommittedSnapshot;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.Completion;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.ExecutionAlreadyFinishedException;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.ExecutionKey;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.Kind;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.OperationKey;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.StaleCursor;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.State;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** シフト予約と予算確定を別々の所有TXで進める、公開処理の非TX段取り役。 */
@Service
public class ShiftBudgetPublicationCoordinator {
    /** BUSY は副作用のない終了ではなく、新しい配送または試行が必要であることを示す。 */
    public enum Status { COMMITTED, UNAVAILABLE, BUSY }

    /** 確定時だけ、自領TXで永続化された結果を持つ。 */
    public record Result(Status status, JsonNode result) {}

    /** 回復走査の続き。同じ走査でcutoffが変わらないよう、再開位置と一緒に保持する。 */
    public static final class RecoveryCursor {
        private final Instant cutoff;
        private final UUID terminalAfter;
        private final StaleCursor staleAfter;
        private final boolean terminalDone;
        private final boolean staleDone;

        private RecoveryCursor(Instant cutoff, UUID terminalAfter, StaleCursor staleAfter,
                               boolean terminalDone, boolean staleDone) {
            this.cutoff = cutoff;
            this.terminalAfter = terminalAfter;
            this.staleAfter = staleAfter;
            this.terminalDone = terminalDone;
            this.staleDone = staleDone;
        }
    }

    /** 項目の失敗があっても続きは返す。残った失敗項目は次の走査で再試行する。 */
    public record RecoveryPage(Optional<RecoveryCursor> next, List<RuntimeException> failures) {
        public RecoveryPage {
            failures = List.copyOf(failures);
        }
    }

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
        Objects.requireNonNull(budgetWrite, "budgetWrite");
        return executePrepared(key, attemptId -> budgetWrite);
    }

    /** 清掃と同じ有効予約で取得した対象勤務枠を凍結し、その対象だけで清掃入力を準備する。 */
    Result executePlannedCleanup(ExecutionKey execution, Function<List<ReservedSlotInput>, Supplier<JsonNode>> prepareWrite) {
        Objects.requireNonNull(prepareWrite, "prepareWrite");
        return executePlannedCleanup(execution, (planned, current) -> prepareWrite.apply(planned));
    }

    /** 締め待ち回収の整合取消には、凍結した記録対象に加えて予約で保護した現在の全割当を渡す。 */
    Result executePlannedCleanup(ExecutionKey execution,
                                 BiFunction<List<ReservedSlotInput>, List<ReservedSlotInput>, Supplier<JsonNode>> prepareWrite) {
        Objects.requireNonNull(prepareWrite, "prepareWrite");
        OperationKey key = OperationKey.cleanup(execution.executionId(), execution.scheduleId(), execution.generation());
        return executePrepared(key, attemptId -> {
            List<ReservedSlotInput> current = shift.readReservedSlots(key.scheduleId(), key.generation(), attemptId);
            Set<Long> planned = Set.copyOf(journal.freezePlannedSlots(execution, attemptId,
                    current.stream().map(ReservedSlotInput::slotId).toList()));
            return prepareWrite.apply(current.stream().filter(slot -> planned.contains(slot.slotId())).toList(), current);
        });
    }

    /** 同じ試行の予約済み勤務枠を取得し、予算TX外で自領の書き込みを準備する。 */
    Result executeRecord(OperationKey key, Function<Optional<ReservedSlotInput>, Supplier<JsonNode>> prepareWrite) {
        if (key.kind() != Kind.RECORD) {
            throw new IllegalArgumentException("消化記録の業務キーが必要です");
        }
        return executeWithReservedSlot(key, prepareWrite);
    }

    /** 勤務枠単位の計上にも、同じ試行で予約済みの入力だけを渡す。 */
    Result executeSlot(OperationKey key, Function<Optional<ReservedSlotInput>, Supplier<JsonNode>> prepareWrite) {
        if (key.kind() != Kind.SLOT) {
            throw new IllegalArgumentException("勤務枠単位の業務キーが必要です");
        }
        return executeWithReservedSlot(key, prepareWrite);
    }

    private Result executeWithReservedSlot(OperationKey key,
                                           Function<Optional<ReservedSlotInput>, Supplier<JsonNode>> prepareWrite) {
        Objects.requireNonNull(prepareWrite, "prepareWrite");
        return executePrepared(key, attemptId -> prepareWrite.apply(
                shift.readReservedSlot(key.scheduleId(), key.generation(), attemptId, key.slotId())));
    }

    private Result executePrepared(OperationKey key, Function<UUID, Supplier<JsonNode>> prepareWrite) {
        assertNoActiveTransaction();
        Attempt attempt = journal.begin(key, UuidV7.generate());
        try {
            return executeAttempt(key, prepareWrite, attempt);
        } catch (AttemptNotFoundException missing) {
            // 先行する再配送が解放・終端確定まで済ませた場合は、退会消去との競合を通常の終端として返す。
            if (!attempt.id().equals(missing.attemptId())) {
                throw missing;
            }
            throw journal.findExecutionCompletion(key.execution())
                    .<RuntimeException>map(ExecutionAlreadyFinishedException::new)
                    .orElse(missing);
        }
    }

    private Result executeAttempt(OperationKey key, Function<UUID, Supplier<JsonNode>> prepareWrite, Attempt attempt) {
        if (attempt.state().isTerminal()) {
            return finish(attempt, Status.BUSY);
        }

        ReservationState reservation = shift.reserve(key.scheduleId(), key.generation(), attempt.id());
        return switch (reservation) {
            case ACTIVE -> writeGranted(attempt.id(), prepareWrite);
            case BUSY -> new Result(Status.BUSY, null);
            case UNAVAILABLE -> finish(journal.abort(attempt.id()), Status.UNAVAILABLE);
            case ABORTED -> finish(readMatchingTerminal(key, attempt.id(), State.ABORTED), Status.BUSY);
            case COMMITTED -> finish(readMatchingTerminal(key, attempt.id(), State.COMMITTED), Status.BUSY);
        };
    }

    /** 同じ業務実行の再配送を終了させるため、個人IDを含まない永続結果を取得する。 */
    public Optional<Completion> findExecutionCompletion(ExecutionKey key) {
        assertNoActiveTransaction();
        return journal.findExecutionCompletion(key);
    }

    /** 確定済みの対象勤務枠を、シフト側の現在の割当を読み直さずに取得する。 */
    public Optional<List<Long>> readPlannedSlots(ExecutionKey key) {
        assertNoActiveTransaction();
        return journal.readPlannedSlots(key);
    }

    /** 下流へ引き継ぐ前に、予算側で確定済みの操作結果だけを再読する。 */
    CommittedSnapshot readCommitted(ExecutionKey key) {
        assertNoActiveTransaction();
        return journal.readCommitted(key);
    }

    /** 業務処理と引き継ぎを確定した呼び出し元が、すべての予約解放を確認してから公開実行を閉じる。 */
    public boolean tryFinishExecution(ExecutionKey key, Completion completion) {
        assertNoActiveTransaction();
        return journal.tryFinishExecution(key, completion);
    }

    private Result writeGranted(UUID attemptId, Function<UUID, Supplier<JsonNode>> prepareWrite) {
        Attempt granted = journal.markGranted(attemptId);
        if (granted.state().isTerminal()) {
            // 予約応答の喪失や遅延中に予算の終端が先行していても、業務書き込みに進まない。
            return finish(granted, Status.BUSY);
        }
        Supplier<JsonNode> budgetWrite = Objects.requireNonNull(prepareWrite.apply(attemptId), "budgetWrite");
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
     * この互換入口は先頭ページだけ処理し、従来どおり失敗を例外として返す。
     * 繰り返し実行する運用入口では {@link #recoverPage(Instant, int)} と続き位置を使用する。
     */
    public void recover(Instant cutoff, int limit) {
        List<RuntimeException> failures = recoverPage(cutoff, limit).failures();
        if (!failures.isEmpty()) {
            var failure = new IllegalStateException("公開予算の予約回復に失敗しました", failures.getFirst());
            failures.stream().skip(1).forEach(failure::addSuppressed);
            throw failure;
        }
    }

    /**
     * 一回の呼出しでは終端済み・未完了をそれぞれ最大limit件だけ扱う。
     * 続きがなくなった後、新規候補と以前の失敗は新たな走査で拾う。
     */
    public RecoveryPage recoverPage(Instant cutoff, int limit) {
        return recoverPage(new RecoveryCursor(Objects.requireNonNull(cutoff, "cutoff"), null, null, false, false), limit);
    }

    /** 前ページの成功・失敗を問わず、走査した最後のキーから再開する。 */
    public RecoveryPage recoverPage(RecoveryCursor cursor, int limit) {
        assertNoActiveTransaction();
        Objects.requireNonNull(cursor, "cursor");
        Set<UUID> releaseAttempted = new HashSet<>();
        List<RuntimeException> failures = new ArrayList<>();
        List<Attempt> terminal = cursor.terminalDone ? List.of() : journal.findUnreleasedAfter(cursor.terminalAfter, limit);
        for (Attempt candidate : terminal) {
            recoverOne(candidate, () -> journal.readForRecovery(candidate.id()), releaseAttempted, failures);
        }
        List<Attempt> stale = cursor.staleDone ? List.of()
                : journal.findStaleOpenAfter(cursor.cutoff, cursor.staleAfter, limit);
        for (Attempt candidate : stale) {
            recoverOne(candidate, () -> journal.abortIfStale(candidate.id(), cursor.cutoff), releaseAttempted, failures);
        }

        boolean terminalDone = terminal.size() < limit;
        boolean staleDone = stale.size() < limit;
        if (terminalDone && staleDone) {
            return new RecoveryPage(Optional.empty(), failures);
        }
        UUID terminalAfter = terminal.isEmpty() ? cursor.terminalAfter : terminal.getLast().id();
        StaleCursor staleAfter = stale.isEmpty() ? cursor.staleAfter
                : new StaleCursor(stale.getLast().touchedAt(), stale.getLast().id());
        return new RecoveryPage(Optional.of(
                new RecoveryCursor(cursor.cutoff, terminalAfter, staleAfter, terminalDone, staleDone)), failures);
    }

    private static void assertNoActiveTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("段取り役は TX 内から呼べません（越境 TX 禁止）");
        }
    }

    private void recoverOne(Attempt candidate, Supplier<Attempt> readOrAbort, Set<UUID> releaseAttempted,
                            List<RuntimeException> failures) {
        UUID attemptId = candidate.id();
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
            if (failure instanceof AttemptNotFoundException missing && attemptId.equals(missing.attemptId())) {
                try {
                    if (journal.findExecutionCompletion(candidate.key().execution()).isPresent()) {
                        return;
                    }
                } catch (RuntimeException lookupFailure) {
                    failure.addSuppressed(lookupFailure);
                }
            }
            failures.add(new IllegalStateException("公開予算試行の回復に失敗しました: " + attemptId, failure));
        }
    }
}
