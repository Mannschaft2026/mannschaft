package com.mannschaft.app.shiftbudget.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.shift.api.ShiftPublicationReservationApi.ReservedSlotInput;
import com.mannschaft.app.shiftbudget.ShiftBudgetFailedEventType;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService.RecordResult;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.OperationKey;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

/** 予約済みの勤務枠から、消化または時給不備の引き継ぎを予算の所有TXで確定する。 */
@Service
@RequiredArgsConstructor
public class ShiftBudgetReservedPublicationRecord {
    private static final int RESULT_VERSION = 1;
    private static final int FAILURE_PAYLOAD_VERSION = 1;

    private final ShiftBudgetPublicationCoordinator coordinator;
    private final ShiftBudgetConsumptionService consumption;
    private final ShiftBudgetFailedEventService failedEvents;
    private final ObjectMapper mapper;

    public enum Outcome {
        PROCESSED,
        HANDED_OFF,
        SLOT_UNAVAILABLE,
        USER_UNASSIGNED,
        NO_BUDGET_INPUT,
        PUBLICATION_UNAVAILABLE
    }

    public enum RateProblem { MISSING, NON_POSITIVE }

    /** 呼び出し元が勤務日から解決した計上先と時給。未登録の時給は null を渡す。 */
    public record Input(long allocationId, long organizationId, BigDecimal hourlyRate) {
        public Input {
            if (allocationId <= 0 || organizationId <= 0) {
                throw new IllegalArgumentException("公開消化の計上先が不正です");
            }
        }
    }

    /** 永続結果は個人を識別する情報を含まない。 */
    public record Result(Outcome outcome, RecordResult recordResult, Long allocationId, Long organizationId,
                         RateProblem rateProblem) {}

    /**
     * 入力解決には同じ試行の予約で保護された現在の勤務日を渡す。計上対象外は空を返し、
     * 一時的な読取失敗は例外を送出する。確定済みの再配送では入力を再解決しない。
     */
    public Result execute(OperationKey key, long teamId, Function<LocalDate, Optional<Input>> resolveInput) {
        if (teamId <= 0) {
            throw new IllegalArgumentException("公開消化のチームIDが不正です");
        }
        Objects.requireNonNull(resolveInput, "resolveInput");
        var result = coordinator.executeRecord(key, slot -> prepare(key, teamId, slot, resolveInput));
        return switch (result.status()) {
            case COMMITTED -> readResult(result.result());
            case UNAVAILABLE -> noWrite(Outcome.PUBLICATION_UNAVAILABLE);
            case BUSY -> throw new RetryRequiredException();
        };
    }

    private Supplier<JsonNode> prepare(OperationKey key, long teamId, Optional<ReservedSlotInput> reserved,
                                       Function<LocalDate, Optional<Input>> resolveInput) {
        if (reserved.isEmpty()) {
            return () -> store(noWrite(Outcome.SLOT_UNAVAILABLE));
        }
        ReservedSlotInput slot = reserved.get();
        if (!slot.assignedUserIds().contains(key.userId())) {
            return () -> store(noWrite(Outcome.USER_UNASSIGNED));
        }
        return resolveInput.apply(slot.slotDate())
                .<Supplier<JsonNode>>map(input -> () -> store(write(key, teamId, slot, input)))
                .orElseGet(() -> () -> store(noWrite(Outcome.NO_BUDGET_INPUT)));
    }

    private Result write(OperationKey key, long teamId, ReservedSlotInput slot, Input input) {
        BigDecimal rate = input.hourlyRate();
        if (rate == null || rate.signum() <= 0) {
            RateProblem problem = rate == null ? RateProblem.MISSING : RateProblem.NON_POSITIVE;
            failedEvents.recordFailureInCurrentTransaction(input.organizationId(),
                    ShiftBudgetFailedEventType.CONSUMPTION_RECORD, key.scheduleId(),
                    Map.of("schema_version", FAILURE_PAYLOAD_VERSION, "shift_schedule_id", key.scheduleId(),
                            "team_id", teamId, "slot_id", key.slotId(), "user_id", key.userId(),
                            "slot_date", slot.slotDate().toString(), "reason", problem.name(),
                            "allocation_id", input.allocationId(), "organization_id", input.organizationId(),
                            "publication_generation", key.generation()),
                    "hourly rate " + problem + ": slot=" + key.slotId() + ", user=" + key.userId());
            return new Result(Outcome.HANDED_OFF, null, input.allocationId(), input.organizationId(), problem);
        }
        var recorded = consumption.recordReservedConsumptionInCurrentTransaction(input.allocationId(),
                key.scheduleId(), key.slotId(), key.userId(), rate, hours(slot), slot.slotDate(), key.generation());
        return new Result(Outcome.PROCESSED, recorded, input.allocationId(), input.organizationId(), null);
    }

    private static BigDecimal hours(ReservedSlotInput slot) {
        if (!slot.endsNextDay()) {
            // 日跨ぎを明示する以前に保存された時間帯も従来の計算規則で扱う。
            return ShiftBudgetConsumptionService.calculateHours(slot.startTime(), slot.endTime());
        }
        long minutes = Duration.between(slot.slotDate().atTime(slot.startTime()),
                slot.slotDate().plusDays(1).atTime(slot.endTime())).toMinutes();
        return BigDecimal.valueOf(minutes).divide(BigDecimal.valueOf(60), 2, RoundingMode.HALF_UP);
    }

    private static Result noWrite(Outcome outcome) {
        return new Result(outcome, null, null, null, null);
    }

    private JsonNode store(Result result) {
        return mapper.valueToTree(new StoredResult(RESULT_VERSION, result));
    }

    private Result readResult(JsonNode result) {
        try {
            StoredResult saved = mapper.treeToValue(Objects.requireNonNull(result), StoredResult.class);
            if (saved == null || saved.version() != RESULT_VERSION || saved.result() == null
                    || saved.result().outcome() == null) {
                throw new IllegalStateException("公開消化の確定結果が解釈できません");
            }
            return saved.result();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("公開消化の確定結果を読み込めません", e);
        }
    }

    private record StoredResult(int version, Result result) {}

    public static final class RetryRequiredException extends RuntimeException {
        RetryRequiredException() {
            super("公開消化の予約が競合しています");
        }
    }
}
