package com.mannschaft.app.shiftbudget.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.budget.dto.ShiftBudgetSlotCorrectionState;
import com.mannschaft.app.budget.service.ShiftBudgetCorrectionQueryService;
import com.mannschaft.app.shift.api.ShiftPublicationReservationApi.ReservedSlotInput;
import com.mannschaft.app.shiftbudget.ShiftBudgetFailedEventType;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService.RecordResult;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService.ReservedConsumptionInput;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService.ReservedSlotConsumption;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.OperationKey;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

/** 予約済みの勤務枠から、消化または時給不備の引き継ぎを予算の所有TXで確定する。 */
@Service
@RequiredArgsConstructor
public class ShiftBudgetReservedPublicationRecord {
    private static final int RESULT_VERSION = 1;
    private static final int SLOT_RESULT_VERSION = 2;
    private static final int FAILURE_PAYLOAD_VERSION = 1;

    private final ShiftBudgetPublicationCoordinator coordinator;
    private final ShiftBudgetConsumptionService consumption;
    private final ShiftBudgetFailedEventService failedEvents;
    private final ObjectMapper mapper;
    private final ShiftBudgetCorrectionQueryService correctionQueryService;
    private final ShiftBudgetCorrectionDeltaReader correctionDeltaReader;
    private final ShiftBudgetCorrectionConsistentRead consistentRead;

    public enum Outcome {
        PROCESSED,
        HANDED_OFF,
        SLOT_UNAVAILABLE,
        USER_UNASSIGNED,
        NO_BUDGET_INPUT,
        UNRESOLVED_ALLOCATION,
        FEATURE_DISABLED,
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

    /** 予約済み担当者の時給。未登録の場合は null を渡す。 */
    public record SlotRate(long userId, BigDecimal hourlyRate) {
        public SlotRate {
            if (userId <= 0) {
                throw new IllegalArgumentException("公開消化の担当者が不正です");
            }
        }
    }

    /** 予約済み勤務枠の日付に対する計上先と、割当全員の時給入力。 */
    public record SlotInput(long allocationId, long organizationId, List<SlotRate> rates) {
        public SlotInput {
            if (allocationId <= 0 || organizationId <= 0) {
                throw new IllegalArgumentException("公開消化の計上先が不正です");
            }
            rates = List.copyOf(rates);
        }
    }

    /** 計上先の解決結果。計上しない理由も予約中に確定し、後で割当を参照し直さない。 */
    record SlotSelection(Outcome outcome, SlotInput input) {
        SlotSelection {
            boolean valid = switch (outcome) {
                case PROCESSED -> input != null;
                case USER_UNASSIGNED, NO_BUDGET_INPUT, UNRESOLVED_ALLOCATION, FEATURE_DISABLED -> input == null;
                default -> false;
            };
            if (!valid) {
                throw new IllegalArgumentException("勤務枠の計上選択結果が不正です");
            }
        }
    }

    /**
     * 担当者のIDを含めず、勤務枠の計上件数と業務上の時給不備を集計する。
     * HANDED_OFF でも正常に計上した担当者がいれば recordCounts にその件数を含む。
     */
    public record SlotResult(Outcome outcome, Long allocationId, Long organizationId,
                             Map<RecordResult, Integer> recordCounts, Map<RateProblem, Integer> rateProblems,
                             Map<Integer, BigDecimal> firstThresholdAmounts) {
        public SlotResult {
            recordCounts = Map.copyOf(recordCounts);
            rateProblems = Map.copyOf(rateProblems);
            Map<Integer, BigDecimal> exactAmounts = new HashMap<>();
            firstThresholdAmounts.forEach((threshold, amount) -> exactAmounts.put(threshold, amount.stripTrailingZeros()));
            firstThresholdAmounts = Map.copyOf(exactAmounts);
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

    /**
     * 日付と担当者を予約下で確定してから同じ勤務枠の計上を一括で行う。
     * 空の入力は計上対象外を示す。取得失敗や割当と異なる時給入力は例外として再試行へ返す。
     */
    public SlotResult executeSlot(OperationKey key, long teamId,
                                  BiFunction<LocalDate, List<Long>, Optional<SlotInput>> resolveInput) {
        Objects.requireNonNull(resolveInput, "resolveInput");
        return executeClassifiedSlot(key, teamId, (date, assigned) -> assigned.isEmpty()
                ? new SlotSelection(Outcome.USER_UNASSIGNED, null)
                : resolveInput.apply(date, assigned).map(input -> new SlotSelection(Outcome.PROCESSED, input))
                        .orElseGet(() -> new SlotSelection(Outcome.NO_BUDGET_INPUT, null)));
    }

    SlotResult executeClassifiedSlot(OperationKey key, long teamId,
                                     BiFunction<LocalDate, List<Long>, SlotSelection> select) {
        if (teamId <= 0) {
            throw new IllegalArgumentException("公開消化のチームIDが不正です");
        }
        Objects.requireNonNull(select, "select");
        var result = coordinator.executeSlot(key, slot -> prepareSlot(key, teamId, slot, select));
        return switch (result.status()) {
            case COMMITTED -> readSlotResult(result.result());
            case UNAVAILABLE -> noSlotWrite(Outcome.PUBLICATION_UNAVAILABLE);
            case BUSY -> throw new RetryRequiredException();
        };
    }

    private Supplier<JsonNode> prepareSlot(OperationKey key, long teamId, Optional<ReservedSlotInput> reserved,
                                           BiFunction<LocalDate, List<Long>, SlotSelection> select) {
        if (reserved.isEmpty()) {
            return () -> storeSlot(noSlotWrite(Outcome.SLOT_UNAVAILABLE));
        }
        ReservedSlotInput slot = reserved.get();
        List<Long> assigned = List.copyOf(new LinkedHashSet<>(slot.assignedUserIds()));
        if (assigned.stream().anyMatch(userId -> userId <= 0)) {
            throw new IllegalStateException("勤務枠の割当担当者が不正です");
        }
        SlotSelection selection = select.apply(slot.slotDate(), assigned);
        if (selection.input() == null) {
            return () -> storeSlot(noSlotWrite(selection.outcome()));
        }
        SlotInput input = selection.input();
        Map<Long, SlotRate> ratesByUser = new HashMap<>();
        for (SlotRate rate : input.rates()) {
            if (ratesByUser.putIfAbsent(rate.userId(), rate) != null) {
                throw new IllegalArgumentException("勤務枠の割当に対する時給入力が重複しています");
            }
        }
        if (!ratesByUser.keySet().equals(Set.copyOf(assigned))) {
            throw new IllegalArgumentException("勤務枠の割当全員に一致する時給入力が必要です");
        }
        List<SlotRate> orderedRates = assigned.stream().map(ratesByUser::get).toList();
        // 閾値は訂正後の消化額で判定する（CMP-260909-2152）。訂正差額（budget）は TX に入る前に、読む前後の訂正番号を
        // 照合する共通の部品で読み、値だけを予算 TX へ持ち込む（閾値判定の全入口と同じ。TX の中で差額を読まない）
        BigDecimal correctionDelta = consistentRead.read(List.of(input.allocationId()),
                () -> correctionDeltaReader.totalOf(input.allocationId()));
        return () -> storeSlot(writeSlot(key, teamId, slot,
                new SlotInput(input.allocationId(), input.organizationId(), orderedRates), correctionDelta));
    }

    /**
     * 予約経路の予算 TX で、勤務枠の締め後訂正の状態を共有ロック付きで読む（CMP-260909-2152）。
     *
     * <p>listener 経路（{@code ShiftBudgetConsumptionService#recordSingleConsumption}）と同じ budget の判定関数
     * （{@link ShiftBudgetCorrectionQueryService#correctionStateOfSlotsLocked}: 生存 ADD・最新の訂正で取り消した原明細）を、
     * 割当・消化行のロックより前に呼ぶ。TX に入る前に読んだ値は、読んでから TX が始まるまでに確定した追加・取消を
     * 取りこぼすので判定に使わず、TX の中の最新のコミット済み行（ロック付き読み取り）を正とする。予約経路の予算 TX は
     * シフトの表に触れないため勤務枠の行ロックは取らない。直列化は訂正行・消化行の索引のロックで行う（訂正の書込み TX は
     * 勤務枠×人の消化行を共有ロックで読み、予定があれば追加を拒む。こちらは訂正行を共有ロックで読んだ後に予定を書くので、
     * 追加の確定を待つか、追加の側が予定を見て拒む。行き違いは MySQL のデッドロック検出で片方が巻き戻り、どちらでも
     * 二重計上にはならない）。</p>
     */
    private ShiftBudgetSlotCorrectionState lockedCorrections(long slotId) {
        return correctionQueryService.correctionStateOfSlotsLocked(List.of(slotId));
    }

    private SlotResult writeSlot(OperationKey key, long teamId, ReservedSlotInput slot, SlotInput input,
                                 BigDecimal correctionDelta) {
        List<ReservedConsumptionInput> eligible = new ArrayList<>();
        var problems = new EnumMap<RateProblem, Integer>(RateProblem.class);
        List<SlotRate> rejected = new ArrayList<>();
        for (SlotRate rate : input.rates()) {
            if (rate.hourlyRate() != null && rate.hourlyRate().signum() > 0) {
                eligible.add(new ReservedConsumptionInput(rate.userId(), rate.hourlyRate()));
            } else {
                rejected.add(rate);
            }
        }

        ReservedSlotConsumption recorded = eligible.isEmpty() ? new ReservedSlotConsumption(Map.of(), Map.of())
                : consumption.recordReservedSlotInCurrentTransaction(input.allocationId(), key.scheduleId(),
                        key.slotId(), ShiftBudgetConsumptionService.calculateHours(slot.startTime(), slot.endTime()),
                        slot.slotDate(), key.generation(), eligible, lockedCorrections(key.slotId()), correctionDelta);
        for (SlotRate rate : rejected) {
            RateProblem problem = rate.hourlyRate() == null ? RateProblem.MISSING : RateProblem.NON_POSITIVE;
            failedEvents.recordPublicationRateFailureInCurrentTransaction(key.execution(), teamId, key.slotId(),
                    rate.userId(), slot.slotDate(), input.allocationId(), input.organizationId(), problem);
            problems.merge(problem, 1, Integer::sum);
        }
        Outcome outcome = problems.isEmpty() ? Outcome.PROCESSED : Outcome.HANDED_OFF;
        return new SlotResult(outcome, input.allocationId(), input.organizationId(), recorded.recordCounts(), problems,
                recorded.firstThresholdAmounts());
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
            recordRateFailure(key, teamId, slot, key.userId(), input.allocationId(), input.organizationId(), problem);
            return new Result(Outcome.HANDED_OFF, null, input.allocationId(), input.organizationId(), problem);
        }
        BigDecimal hours = ShiftBudgetConsumptionService.calculateHours(slot.startTime(), slot.endTime());
        var recorded = consumption.recordReservedConsumptionInCurrentTransaction(input.allocationId(),
                key.scheduleId(), key.slotId(), key.userId(), rate, hours, slot.slotDate(), key.generation(),
                lockedCorrections(key.slotId()));
        return new Result(Outcome.PROCESSED, recorded, input.allocationId(), input.organizationId(), null);
    }

    private void recordRateFailure(OperationKey key, long teamId, ReservedSlotInput slot, long userId,
                                   long allocationId, long organizationId, RateProblem problem) {
        failedEvents.recordFailureInCurrentTransaction(organizationId,
                ShiftBudgetFailedEventType.CONSUMPTION_RECORD, key.scheduleId(),
                Map.of("schema_version", FAILURE_PAYLOAD_VERSION, "shift_schedule_id", key.scheduleId(),
                        "team_id", teamId, "slot_id", key.slotId(), "user_id", userId,
                        "slot_date", slot.slotDate().toString(), "reason", problem.name(),
                        "allocation_id", allocationId, "organization_id", organizationId,
                        "publication_generation", key.generation()),
                "hourly rate " + problem + ": slot=" + key.slotId() + ", user=" + userId);
    }

    private static SlotResult noSlotWrite(Outcome outcome) {
        return new SlotResult(outcome, null, null, Map.of(), Map.of(), Map.of());
    }

    private JsonNode storeSlot(SlotResult result) {
        return mapper.valueToTree(new StoredSlotResult(SLOT_RESULT_VERSION, result));
    }

    SlotResult readSlotResult(JsonNode result) {
        try {
            StoredSlotResult saved = mapper.treeToValue(Objects.requireNonNull(result), StoredSlotResult.class);
            if (saved == null || saved.version() != SLOT_RESULT_VERSION || saved.result() == null
                    || saved.result().outcome() == null) {
                throw new IllegalStateException("勤務枠の消化確定結果が解釈できません");
            }
            return saved.result();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("勤務枠の消化確定結果を読み込めません", e);
        }
    }

    private record StoredSlotResult(int version, SlotResult result) {}

    private static Result noWrite(Outcome outcome) {
        return new Result(outcome, null, null, null, null);
    }

    private JsonNode store(Result result) {
        return mapper.valueToTree(new StoredResult(RESULT_VERSION, result));
    }

    Result readResult(JsonNode result) {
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
