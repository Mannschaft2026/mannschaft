package com.mannschaft.app.shiftbudget.service;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.budget.dto.ShiftBudgetSlotCorrectionState;
import com.mannschaft.app.budget.service.ShiftBudgetCorrectionQueryService;
import com.mannschaft.app.shift.api.ShiftPublicationReservationApi.ReservedSlotInput;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService.CancelOutcome;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService.PublicationCleanup;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService.ReservedAssignee;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.ExecutionKey;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.OperationKey;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** 公開清掃を、シフトの予約・予算の自領確定・永続結果の再読につなぐ非TX窓口。 */
@Service
@RequiredArgsConstructor
public class ShiftBudgetReservedPublicationCleanup {
    private static final int RESULT_VERSION = 1;
    private static final int MAX_LOCK_ATTEMPTS = 3;

    private final ShiftBudgetPublicationCoordinator coordinator;
    private final ShiftBudgetConsumptionService consumption;
    private final ObjectMapper mapper;
    private final ShiftBudgetAllocationRepository allocations;
    private final ShiftBudgetCorrectionQueryService correctionQueryService;
    private final ShiftBudgetCorrectionDeltaReader correctionDeltaReader;
    private final ShiftBudgetCorrectionConsistentRead consistentRead;

    /** 旧世代の不受理と、受理したが取消0件の場合を区別する。競合は購読の再試行に戻す。 */
    public PublicationCleanup execute(UUID executionId, long scheduleId, long generation, Set<Long> enabledOrganizations) {
        OperationKey key = OperationKey.cleanup(executionId, scheduleId, generation);
        Set<Long> organizations = Set.copyOf(enabledOrganizations);
        return cleanupOf(executeWithRetries(() -> coordinator.execute(key, () ->
                storeCleanup(scheduleId, generation, organizations, false, false, null, Map.of()))));
    }

    /** 清掃を受理した場合は、同じ実行で後続の計上を行う対象勤務枠を返す。 */
    public record PlannedCleanup(PublicationCleanup cleanup, List<Long> slotIds, boolean allKnownOrganizationsDisabled) {
        public PlannedCleanup {
            slotIds = List.copyOf(slotIds);
        }
    }

    /** 組織が見つからない場合と、見つかった組織がすべて機能無効の場合を区別する。 */
    public record OrganizationSelection(Set<Long> enabledOrganizations, boolean allKnownOrganizationsDisabled) {
        public OrganizationSelection {
            enabledOrganizations = Set.copyOf(enabledOrganizations);
            if (allKnownOrganizationsDisabled && !enabledOrganizations.isEmpty()) {
                throw new IllegalArgumentException("公開清掃の機能有効組織と全無効判定が一致しません");
            }
        }
    }

    /**
     * 清掃予約を保持している間に対象を凍結する。計上先の解決は予算の書込みTX外で行い、
     * 凍結対象の現在の勤務枠と旧世代に残る消化の組織から、呼び出し元が機能有効組織を解決する。
     */
    public PlannedCleanup executePlanned(ExecutionKey key,
                                         Function<List<ReservedSlotInput>, OrganizationSelection> resolveOrganizations) {
        Objects.requireNonNull(resolveOrganizations, "resolveOrganizations");
        var stored = executeWithRetries(() -> coordinator.executePlannedCleanup(key, slots -> {
            OrganizationSelection selection = resolveOrganizations.apply(slots);
            Map<Long, BigDecimal> deltas = correctionDeltasBeforeTransaction(key.scheduleId());
            return () -> storeCleanup(key.scheduleId(), key.generation(), selection.enabledOrganizations(), true,
                    selection.allKnownOrganizationsDisabled(), null, deltas);
        }));
        return plannedCleanup(key, stored);
    }

    /** 記録予定枠の組織と、予定枠または生存消化の組織のうち機能有効なもの。 */
    public record DeferralOrganizationSelection(Set<Long> plannedSlotOrganizationIds, Set<Long> enabledOrganizations) {
        public DeferralOrganizationSelection {
            plannedSlotOrganizationIds = Set.copyOf(plannedSlotOrganizationIds);
            enabledOrganizations = Set.copyOf(enabledOrganizations);
        }
    }

    /** 整合取消の結果。通常の再公開清掃の結果と分けて引き継ぐ。 */
    public record DeferralReconciliation(CancelOutcome cancellation,
                                         Map<Long, Map<Integer, BigDecimal>> firstThresholdAmounts) {}

    public record PlannedDeferralCleanup(PlannedCleanup planned, Optional<DeferralReconciliation> reconciliation) {}

    /** 締め待ち回収の整合取消と通常清掃を同じ確定結果へ保存する。 */
    public PlannedDeferralCleanup executePlannedDeferral(
            ExecutionKey key, Function<List<ReservedSlotInput>, DeferralOrganizationSelection> resolveOrganizations) {
        Objects.requireNonNull(resolveOrganizations, "resolveOrganizations");
        var stored = executeWithRetries(() -> coordinator.executePlannedCleanup(key, (planned, current) -> {
            DeferralOrganizationSelection selection = resolveOrganizations.apply(planned);
            Set<ReservedAssignee> allAssigned = current.stream().flatMap(slot -> slot.assignedUserIds().stream()
                    .map(userId -> new ReservedAssignee(slot.slotId(), userId))).collect(Collectors.toUnmodifiableSet());
            Set<Long> currentSlots = current.stream().map(ReservedSlotInput::slotId)
                    .collect(Collectors.toUnmodifiableSet());
            Map<Long, BigDecimal> deltas = correctionDeltasBeforeTransaction(key.scheduleId());
            return () -> storeDeferralCleanup(key, selection, allAssigned, currentSlots, deltas);
        }));
        var reconciliation = stored.map(StoredResult::deferralReconciliation);
        if (stored.isPresent() && reconciliation.isEmpty()) {
            throw new IllegalStateException("締め待ち回収の清掃に整合取消の確定結果がありません");
        }
        return new PlannedDeferralCleanup(plannedCleanup(key, stored), reconciliation);
    }

    /**
     * 清掃の閾値判定に使う訂正差額（丸め前）を、TX に入る前に読む（CMP-260909-2152。閾値判定の全入口と同じく、
     * 読む前後の訂正番号を照合する共通の部品で読み、値だけを予算 TX へ持ち込む）。対象はスケジュールの生存する消化の割当。
     */
    private Map<Long, BigDecimal> correctionDeltasBeforeTransaction(long scheduleId) {
        List<Long> allocationIds = consumption.findLiveAllocationIdsOfShift(scheduleId);
        if (allocationIds.isEmpty()) {
            return Map.of();
        }
        return Map.copyOf(consistentRead.read(allocationIds, () -> correctionDeltaReader.totalsOf(allocationIds)));
    }

    private JsonNode storeDeferralCleanup(ExecutionKey key, DeferralOrganizationSelection selection,
                                          Set<ReservedAssignee> allAssigned, Set<Long> currentSlots,
                                          Map<Long, BigDecimal> deltas) {
        // 締め後訂正の状態（CMP-260909-2152）を、割当・消化行のロックより前に共有ロック付きで読む（listener 経路の整合取消
        // cancelOnce と同じ判定関数）。範囲は予約で保護した現在の勤務枠と、スケジュールに生存する消化の勤務枠
        // （予約経路はシフトの表に触れないため、勤務枠の一覧はこの2つから作る）
        Set<Long> slotIds = new HashSet<>(currentSlots);
        slotIds.addAll(consumption.findLiveSlotIdsOfShift(key.scheduleId()));
        ShiftBudgetSlotCorrectionState corrections = slotIds.isEmpty() ? ShiftBudgetSlotCorrectionState.EMPTY
                : correctionQueryService.correctionStateOfSlotsLocked(List.copyOf(slotIds));
        CancelOutcome cancelled = consumption.cancelReservedDeferralInCurrentTransaction(key.scheduleId(),
                key.generation(), selection.enabledOrganizations(), allAssigned, corrections);
        var reconciliation = new DeferralReconciliation(cancelled, captureThresholdAmounts(cancelled, deltas));

        // 従来の回収と同じく、先行する整合取消の後に残る旧世代の消化から通常清掃の対象を決める。
        Set<Long> enabled = new HashSet<>(selection.plannedSlotOrganizationIds());
        enabled.addAll(consumption.findOlderPlannedOrganizationIds(key.scheduleId(), key.generation()));
        boolean hasKnownOrganizations = !enabled.isEmpty();
        enabled.retainAll(selection.enabledOrganizations());
        return storeCleanup(key.scheduleId(), key.generation(), enabled, true,
                hasKnownOrganizations && enabled.isEmpty(), reconciliation, deltas);
    }

    private PlannedCleanup plannedCleanup(ExecutionKey key, Optional<StoredResult> stored) {
        var cleanup = cleanupOf(stored);
        List<Long> slots = cleanup.accepted() ? coordinator.readPlannedSlots(key)
                .orElseThrow(() -> new IllegalStateException("確定済み清掃に公開対象の計画がありません")) : List.of();
        return new PlannedCleanup(cleanup, slots, stored.map(StoredResult::allKnownOrganizationsDisabled).orElse(false));
    }

    private JsonNode storeCleanup(long scheduleId, long generation, Set<Long> organizations,
                                  boolean captureThresholds, boolean allKnownOrganizationsDisabled,
                                  DeferralReconciliation reconciliation, Map<Long, BigDecimal> deltas) {
        var cancellation = consumption.cancelReservedOldPlannedInCurrentTransaction(
                scheduleId, generation, organizations);
        Map<Long, Map<Integer, BigDecimal>> amounts = captureThresholds
                ? captureThresholdAmounts(cancellation, deltas) : Map.of();
        return mapper.valueToTree(new StoredResult(RESULT_VERSION, cancellation, amounts,
                allKnownOrganizationsDisabled, reconciliation));
    }

    private Map<Long, Map<Integer, BigDecimal>> captureThresholdAmounts(CancelOutcome cancellation,
                                                                        Map<Long, BigDecimal> deltas) {
        Map<Long, Map<Integer, BigDecimal>> observations = new TreeMap<>();
        for (Long allocationId : cancellation.cancelledAllocationOrganizations().keySet()) {
            // 取消処理で取得済みの割当ロックを保持している。直接減算後の額はSQLで再読し、訂正後の値で判定する
            // （CMP-260909-2152。差額は TX の前に読んだ値。取消の対象の割当はスケジュールの生存する消化の割当に含まれる）
            var allocation = allocations.findById(allocationId).orElseThrow();
            var consumed = consumption.correctedLockedConsumedAmount(allocationId,
                    deltas.getOrDefault(allocationId, BigDecimal.ZERO));
            Map<Integer, BigDecimal> reached = new TreeMap<>();
            for (int threshold : ThresholdAlertEvaluationService.reachedThresholds(
                    allocation.getAllocatedAmount(), consumed)) {
                reached.put(threshold, consumed.stripTrailingZeros());
            }
            if (!reached.isEmpty()) {
                observations.put(allocationId, reached);
            }
        }
        return observations;
    }

    private static PublicationCleanup cleanupOf(Optional<StoredResult> stored) {
        return new PublicationCleanup(stored.isPresent(), stored.map(StoredResult::cancellation).orElseGet(CancelOutcome::none));
    }

    private Optional<StoredResult> executeWithRetries(Supplier<ShiftBudgetPublicationCoordinator.Result> execute) {
        for (int attempt = 1; ; attempt++) {
            try {
                var result = execute.get();
                return switch (result.status()) {
                    case COMMITTED -> Optional.of(readStoredResult(result.result()));
                    case UNAVAILABLE -> Optional.empty();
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
        return readStoredResult(result).cancellation();
    }

    StoredResult readStoredResult(JsonNode result) {
        try {
            StoredResult saved = mapper.treeToValue(Objects.requireNonNull(result), StoredResult.class);
            if (saved == null || saved.version() != RESULT_VERSION || saved.cancellation() == null) {
                throw new IllegalStateException("公開清掃の確定結果が解釈できません");
            }
            return saved;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("公開清掃の確定結果を読み込めません", e);
        }
    }

    record StoredResult(int version, CancelOutcome cancellation,
                        @JsonInclude(JsonInclude.Include.NON_EMPTY)
                        Map<Long, Map<Integer, BigDecimal>> firstThresholdAmounts,
                        @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean allKnownOrganizationsDisabled,
                        @JsonInclude(JsonInclude.Include.NON_NULL) DeferralReconciliation deferralReconciliation) {
        StoredResult {
            if (firstThresholdAmounts == null) {
                firstThresholdAmounts = Map.of();
            }
        }
    }

    /** 恒久的な世代不一致として処理せず、確実配信元で再試行する競合。 */
    public static final class RetryRequiredException extends RuntimeException {
        RetryRequiredException() {
            super("公開清掃の予約が競合しています");
        }
    }
}
