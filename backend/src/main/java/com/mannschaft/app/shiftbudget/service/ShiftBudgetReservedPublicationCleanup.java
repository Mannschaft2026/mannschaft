package com.mannschaft.app.shiftbudget.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.shift.api.ShiftPublicationReservationApi.ReservedSlotInput;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService.CancelOutcome;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService.PublicationCleanup;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.ExecutionKey;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.OperationKey;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

/** 公開清掃を、シフトの予約・予算の自領確定・永続結果の再読につなぐ非TX窓口。 */
@Service
@RequiredArgsConstructor
public class ShiftBudgetReservedPublicationCleanup {
    private static final int RESULT_VERSION = 1;
    private static final int MAX_LOCK_ATTEMPTS = 3;

    private final ShiftBudgetPublicationCoordinator coordinator;
    private final ShiftBudgetConsumptionService consumption;
    private final ObjectMapper mapper;

    /** 旧世代の不受理と、受理したが取消0件の場合を区別する。競合は購読の再試行に戻す。 */
    public PublicationCleanup execute(UUID executionId, long scheduleId, long generation, Set<Long> enabledOrganizations) {
        OperationKey key = OperationKey.cleanup(executionId, scheduleId, generation);
        Set<Long> organizations = Set.copyOf(enabledOrganizations);
        return executeWithRetries(() -> coordinator.execute(key, () ->
                storeCleanup(scheduleId, generation, organizations)));
    }

    /** 清掃を受理した場合は、同じ実行で後続の計上を行う対象勤務枠を返す。 */
    public record PlannedCleanup(PublicationCleanup cleanup, List<Long> slotIds) {
        public PlannedCleanup {
            slotIds = List.copyOf(slotIds);
        }
    }

    /**
     * 清掃予約を保持している間に対象を凍結する。計上先の解決は予算の書込みTX外で行い、
     * 凍結対象の現在の勤務枠と旧世代に残る消化の組織から、呼び出し元が機能有効組織を解決する。
     */
    public PlannedCleanup executePlanned(ExecutionKey key,
                                         Function<List<ReservedSlotInput>, Set<Long>> resolveEnabledOrganizations) {
        Objects.requireNonNull(resolveEnabledOrganizations, "resolveEnabledOrganizations");
        var cleanup = executeWithRetries(() -> coordinator.executePlannedCleanup(key, slots -> {
            Set<Long> organizations = Set.copyOf(resolveEnabledOrganizations.apply(slots));
            return () -> storeCleanup(key.scheduleId(), key.generation(), organizations);
        }));
        List<Long> slots = cleanup.accepted() ? coordinator.readPlannedSlots(key)
                .orElseThrow(() -> new IllegalStateException("確定済み清掃に公開対象の計画がありません")) : List.of();
        return new PlannedCleanup(cleanup, slots);
    }

    private JsonNode storeCleanup(long scheduleId, long generation, Set<Long> organizations) {
        return mapper.valueToTree(new StoredResult(RESULT_VERSION,
                consumption.cancelReservedOldPlannedInCurrentTransaction(scheduleId, generation, organizations)));
    }

    private PublicationCleanup executeWithRetries(Supplier<ShiftBudgetPublicationCoordinator.Result> execute) {
        for (int attempt = 1; ; attempt++) {
            try {
                var result = execute.get();
                return switch (result.status()) {
                    case COMMITTED -> new PublicationCleanup(true, readResult(result.result()));
                    case UNAVAILABLE -> new PublicationCleanup(false, CancelOutcome.none());
                    case BUSY -> throw new RetryRequiredException();
                };
            } catch (ShiftBudgetLockSetChangedException e) {
                // 所有TXはロールバック済み。同じ業務キー・試行で割当集合を取り直す。
                if (attempt == MAX_LOCK_ATTEMPTS) {
                    throw e;
                }
            }
        }
    }

    CancelOutcome readResult(JsonNode result) {
        try {
            StoredResult saved = mapper.treeToValue(Objects.requireNonNull(result), StoredResult.class);
            if (saved == null || saved.version() != RESULT_VERSION || saved.cancellation() == null) {
                throw new IllegalStateException("公開清掃の確定結果が解釈できません");
            }
            return saved.cancellation();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("公開清掃の確定結果を読み込めません", e);
        }
    }

    private record StoredResult(int version, CancelOutcome cancellation) {}

    /** 恒久的な世代不一致として処理せず、確実配信元で再試行する競合。 */
    public static final class RetryRequiredException extends RuntimeException {
        RetryRequiredException() {
            super("公開清掃の予約が競合しています");
        }
    }
}
