package com.mannschaft.app.shiftbudget.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.api.ShiftBudgetPublicationAuditApi;
import com.mannschaft.app.shift.api.ShiftBudgetPublicationRequestedEvent;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService.CancelOutcome;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.Completion;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.ExecutionKey;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.Kind;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationRecord.Result;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationRecord.SlotResult;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 予算台帳の確定結果から、公開に伴う取消監査をauthの所有TXへ引き継ぐ。 */
@Service
@RequiredArgsConstructor
public class ShiftBudgetPublicationEffects {
    private static final String CANCELLATION_AUDIT = "SHIFT_BUDGET_CONSUMPTION_CANCELLED";

    private final ShiftBudgetPublicationCoordinator coordinator;
    private final ShiftBudgetReservedPublicationCleanup cleanup;
    private final ShiftBudgetReservedPublicationRecord record;
    private final ShiftBudgetPublicationAuditApi audit;
    private final ObjectMapper mapper;

    /** 通知等の対象を現在の割当から引き直さないよう、確定時の業務キーと結果を対にして扱う。 */
    public record CommittedRecord(long slotId, long userId, Result result) {}

    /** 勤務枠単位の確定結果。ここでは下流への引き継ぎが完了したことを表さない。 */
    public record CommittedSlot(long slotId, SlotResult result) {}

    /** 清掃未確定（空）と取消0件（結果あり）を区別する。実行の終端判定には用いない。 */
    public record CommittedResults(Optional<Completion> completion, Optional<CancelOutcome> cleanup,
                                   List<CommittedRecord> records, List<CommittedSlot> slots) {
        public CommittedResults {
            records = List.copyOf(records);
            slots = List.copyOf(slots);
        }
    }

    public CommittedResults readCommitted(ExecutionKey key) {
        var snapshot = coordinator.readCommitted(key);
        Optional<CancelOutcome> cancellation = Optional.empty();
        List<CommittedRecord> records = new ArrayList<>();
        List<CommittedSlot> slots = new ArrayList<>();
        for (var attempt : snapshot.attempts()) {
            switch (attempt.key().kind()) {
                case CLEANUP -> cancellation = Optional.of(cleanup.readResult(attempt.result()));
                case RECORD -> records.add(new CommittedRecord(attempt.key().slotId(), attempt.key().userId(),
                        record.readResult(attempt.result())));
                case SLOT -> slots.add(new CommittedSlot(attempt.key().slotId(), record.readSlotResult(attempt.result())));
            }
        }
        return new CommittedResults(snapshot.completion(), cancellation, records, slots);
    }

    /** 予算の再読TXが閉じた後、取り消した組織ごとの監査を記録する。戻り値は今回記録した組織数。 */
    public int recordCancellationAudits(ShiftBudgetPublicationRequestedEvent event) {
        var key = new ExecutionKey(event.executionId(), event.scheduleId(), event.publicationGenerationId());
        var snapshot = coordinator.readCommitted(key);
        Map<Long, Long> byOrganization = snapshot.attempts().stream()
                .filter(attempt -> attempt.key().kind() == Kind.CLEANUP)
                .findFirst()
                .map(attempt -> cleanup.readResult(attempt.result()).cancelledByOrganization())
                .orElseGet(Map::of);
        int recorded = 0;
        for (var entry : byOrganization.entrySet()) {
            var metadata = mapper.createObjectNode()
                    .put("shift_schedule_id", event.scheduleId())
                    .put("cancelled_count", entry.getValue())
                    .put("source", "RE_PUBLISHED");
            if (audit.recordOnce(event.scheduleId(), event.publicationGenerationId(), event.executionId(),
                    CANCELLATION_AUDIT, event.triggeredByUserId(), event.teamId(), entry.getKey(),
                    metadata.toString())) {
                recorded++;
            }
        }
        return recorded;
    }
}
