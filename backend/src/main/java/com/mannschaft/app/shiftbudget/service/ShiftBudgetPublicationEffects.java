package com.mannschaft.app.shiftbudget.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.api.ShiftBudgetPublicationAuditApi;
import com.mannschaft.app.shift.api.ShiftBudgetPublicationRequestedEvent;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService.CancelOutcome;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.Completion;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.ExecutionKey;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.Kind;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationCleanup.DeferralReconciliation;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationRecord.Result;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationRecord.SlotResult;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;

/** 予算台帳の確定結果から、公開に伴う取消監査と閾値の発火を引き継ぐ。 */
@Service
@RequiredArgsConstructor
public class ShiftBudgetPublicationEffects {
    private static final String CANCELLATION_AUDIT = "SHIFT_BUDGET_CONSUMPTION_CANCELLED";

    private final ShiftBudgetPublicationCoordinator coordinator;
    private final ShiftBudgetReservedPublicationCleanup cleanup;
    private final ShiftBudgetReservedPublicationRecord record;
    private final ShiftBudgetPublicationAuditApi audit;
    private final ObjectMapper mapper;
    private final ShiftBudgetPublicationThresholdService thresholdAlerts;

    /** 通知等の対象を現在の割当から引き直さないよう、確定時の業務キーと結果を対にして扱う。 */
    public record CommittedRecord(long slotId, long userId, Result result) {}

    /** 勤務枠単位の確定結果。ここでは下流への引き継ぎが完了したことを表さない。 */
    public record CommittedSlot(long slotId, SlotResult result) {}

    /** 清掃未確定（空）と取消0件（結果あり）を区別する。実行の終端判定には用いない。 */
    public record CommittedResults(Optional<Completion> completion, Optional<CancelOutcome> cleanup,
                                   List<CommittedRecord> records, List<CommittedSlot> slots,
                                   Map<Long, Map<Integer, BigDecimal>> cleanupThresholdAmounts,
                                   Optional<DeferralReconciliation> deferralReconciliation) {
        public CommittedResults {
            records = List.copyOf(records);
            slots = List.copyOf(slots);
            cleanupThresholdAmounts = cleanupThresholdAmounts.entrySet().stream()
                    .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, entry -> Map.copyOf(entry.getValue())));
        }
    }

    public CommittedResults readCommitted(ExecutionKey key) {
        var snapshot = coordinator.readCommitted(key);
        Optional<CancelOutcome> cancellation = Optional.empty();
        Map<Long, Map<Integer, BigDecimal>> cleanupAmounts = Map.of();
        Optional<DeferralReconciliation> reconciliation = Optional.empty();
        List<CommittedRecord> records = new ArrayList<>();
        List<CommittedSlot> slots = new ArrayList<>();
        for (var attempt : snapshot.attempts()) {
            switch (attempt.key().kind()) {
                case CLEANUP -> {
                    var result = cleanup.readStoredResult(attempt.result());
                    cancellation = Optional.of(result.cancellation());
                    cleanupAmounts = result.firstThresholdAmounts();
                    reconciliation = Optional.ofNullable(result.deferralReconciliation());
                }
                case RECORD -> records.add(new CommittedRecord(attempt.key().slotId(), attempt.key().userId(),
                        record.readResult(attempt.result())));
                case SLOT -> slots.add(new CommittedSlot(attempt.key().slotId(), record.readSlotResult(attempt.result())));
            }
        }
        return new CommittedResults(snapshot.completion(), cancellation, records, slots, cleanupAmounts, reconciliation);
    }

    /**
     * 台帳の清掃結果、凍結した勤務枠の計上順で、各割当・閾値の最初の確定額を引き継ぐ。
     * 発火に失敗した場合は呼び出し元へ返し、確定済みの警告は再試行時に既存行で判定する。
     */
    public void triggerThresholdAlerts(ExecutionKey key) {
        var committed = readCommitted(key);
        Map<ThresholdKey, BigDecimal> firstAmounts = new LinkedHashMap<>();
        committed.deferralReconciliation().ifPresent(reconciliation ->
                new TreeMap<>(reconciliation.firstThresholdAmounts()).forEach(
                        (allocationId, amounts) -> collectFirstThresholdAmounts(firstAmounts, allocationId, amounts)));
        new TreeMap<>(committed.cleanupThresholdAmounts()).forEach(
                (allocationId, amounts) -> collectFirstThresholdAmounts(firstAmounts, allocationId, amounts));

        Map<Long, SlotResult> observedSlots = committed.slots().stream()
                .filter(slot -> !slot.result().firstThresholdAmounts().isEmpty())
                .collect(Collectors.toMap(CommittedSlot::slotId, CommittedSlot::result));
        if (!observedSlots.isEmpty()) {
            var orderedSlots = coordinator.readPlannedSlots(key)
                    .orElseThrow(() -> new IllegalStateException("閾値の確定済み勤務枠に公開対象の計画がありません"));
            for (Long slotId : orderedSlots) {
                var slot = observedSlots.remove(slotId);
                if (slot != null) {
                    collectFirstThresholdAmounts(firstAmounts, slot.allocationId(), slot.firstThresholdAmounts());
                }
            }
            if (!observedSlots.isEmpty()) {
                throw new IllegalStateException("凍結対象に含まれない勤務枠の閾値が確定しています");
            }
        }

        firstAmounts.forEach((threshold, amount) -> thresholdAlerts.triggerFromPublicationSnapshot(
                threshold.allocationId(), threshold.percent(), amount, key));
    }

    private static void collectFirstThresholdAmounts(Map<ThresholdKey, BigDecimal> firstAmounts, long allocationId,
                                              Map<Integer, BigDecimal> observed) {
        new TreeMap<>(observed).forEach(
                (percent, amount) -> firstAmounts.putIfAbsent(new ThresholdKey(allocationId, percent), amount));
    }

    private record ThresholdKey(long allocationId, int percent) {}

    /** 予算の再読TXが閉じた後、取り消した組織ごとの監査を記録する。戻り値は今回記録した組織数。 */
    public int recordCancellationAudits(ShiftBudgetPublicationRequestedEvent event) {
        if (event.executionId().version() == 8) {
            throw new IllegalArgumentException("公開実行IDが整合取消監査専用の識別子です");
        }
        var key = new ExecutionKey(event.executionId(), event.scheduleId(), event.publicationGenerationId());
        var snapshot = coordinator.readCommitted(key);
        var stored = snapshot.attempts().stream()
                .filter(attempt -> attempt.key().kind() == Kind.CLEANUP)
                .findFirst()
                .map(attempt -> cleanup.readStoredResult(attempt.result()));
        if (stored.isEmpty()) {
            return 0;
        }

        var result = stored.orElseThrow();
        var reconciliation = result.deferralReconciliation();
        int recorded = reconciliation == null ? 0
                : recordCancellationAudits(event, reconciliationAuditKey(event.executionId()), null,
                        reconciliation.cancellation(), ShiftBudgetCancellationAuditService.SOURCE_DEFERRAL_REPLAY);
        return recorded + recordCancellationAudits(event, event.executionId(), event.triggeredByUserId(),
                result.cancellation(), "RE_PUBLISHED");
    }

    private int recordCancellationAudits(ShiftBudgetPublicationRequestedEvent event, UUID auditKey, Long actor,
                                         CancelOutcome cancellation, String source) {
        int recorded = 0;
        for (var entry : cancellation.cancelledByOrganization().entrySet()) {
            var metadata = mapper.createObjectNode()
                    .put("shift_schedule_id", event.scheduleId())
                    .put("cancelled_count", entry.getValue())
                    .put("source", source);
            // 整合取消（締め待ち回収）は source から理由が決まらないので内訳を付ける。再公開の掃除は source が理由を表す
            var reasons = cancellation.cancelReasonsByOrganization().get(entry.getKey());
            if (ShiftBudgetCancellationAuditService.SOURCE_DEFERRAL_REPLAY.equals(source) && reasons != null) {
                metadata.set("cancel_reasons", mapper.valueToTree(reasons));
            }
            if (audit.recordOnce(event.scheduleId(), event.publicationGenerationId(), auditKey,
                    CANCELLATION_AUDIT, actor, event.teamId(), entry.getKey(), metadata.toString())) {
                recorded++;
            }
        }
        return recorded;
    }

    private static UUID reconciliationAuditKey(UUID executionId) {
        if (executionId.version() != 3) {
            throw new IllegalArgumentException("締め待ち回収の整合取消監査には束縛済み実行IDが必要です");
        }
        // 束縛済みv3の版ビットだけをv8へ写し、同じ実行の通常清掃用受領IDと衝突させない。
        return new UUID((executionId.getMostSignificantBits() & ~0xF000L) | 0x8000L,
                executionId.getLeastSignificantBits());
    }
}
