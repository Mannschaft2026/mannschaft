package com.mannschaft.app.shiftbudget.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService.CancelOutcome;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService.PublicationCleanup;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.OperationKey;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;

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
        for (int attempt = 1; ; attempt++) {
            try {
                var result = coordinator.execute(key, () -> mapper.valueToTree(new StoredResult(RESULT_VERSION,
                        consumption.cancelReservedOldPlannedInCurrentTransaction(scheduleId, generation, organizations))));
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

    private CancelOutcome readResult(JsonNode result) {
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
