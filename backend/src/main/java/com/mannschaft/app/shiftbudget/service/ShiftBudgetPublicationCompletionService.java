package com.mannschaft.app.shiftbudget.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.api.ShiftBudgetPublicationAuditApi;
import com.mannschaft.app.notification.api.ShiftBudgetHourlyRateMissingNoticeApi;
import com.mannschaft.app.shift.api.ShiftBudgetPublicationRequestedEvent;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetRateQueryRepository;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService.RecordResult;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationEffects.CommittedResults;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationExecutionService.Progress;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.Completion;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.ExecutionKey;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationRecord.Outcome;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationRecord.RateProblem;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** 確定した公開予算の結果を所有領域へ引き渡し、すべての予約が解放された実行を終端にする。 */
@Service
@RequiredArgsConstructor
public class ShiftBudgetPublicationCompletionService {
    private static final String RECORD_AUDIT = "SHIFT_BUDGET_CONSUMPTION_RECORDED";
    private static final String RATE_AUDIT = "SHIFT_BUDGET_HOURLY_RATE_MISSING";

    private final ShiftBudgetPublicationExecutionService execution;
    private final ShiftBudgetPublicationCoordinator coordinator;
    private final ShiftBudgetPublicationEffects effects;
    private final ShiftBudgetFailedEventService failedEvents;
    private final ShiftBudgetPublicationAuditApi audit;
    private final ShiftBudgetHourlyRateMissingNoticeApi notice;
    private final ShiftBudgetRateQueryRepository teams;
    private final ObjectMapper mapper;

    /** 競合・引き継ぎ失敗・未解放は例外で返す。確定した終端への再配送は同じ結果を返す。 */
    public Completion complete(ShiftBudgetPublicationRequestedEvent event) {
        var key = new ExecutionKey(event.executionId(), event.scheduleId(), event.publicationGenerationId());
        var result = execution.execute(event);
        try {
            var prepared = prepareEffects(event, result, () -> {});
            if (!prepared.alreadyFinished() && !coordinator.tryFinishExecution(key, prepared.completion())) {
                throw new IllegalStateException("公開予算の対象または予約解放が未確定です");
            }
            return prepared.completion();
        } catch (IllegalStateException failure) {
            // 同じ実行の再配送が先に全引き継ぎを完了した場合はそちらの終端を返す。
            return coordinator.findExecutionCompletion(key).orElseThrow(() -> failure);
        }
    }

    /** 終端と遅延行を同じTXで確定する呼び出し元へ、引き継ぎ済みの業務結果を返す。 */
    PreparedCompletion prepareDeferralCompletion(ShiftBudgetPublicationRequestedEvent event, Runnable requireLease) {
        requireLease.run();
        var result = execution.executeDeferral(event);
        if ((result.progress() == Progress.READY || result.committed().cleanup().isPresent())
                && result.committed().deferralReconciliation().isEmpty()) {
            throw new IllegalStateException("締め待ち回収の整合取消結果を確認できません");
        }
        return prepareEffects(event, result, requireLease);
    }

    private PreparedCompletion prepareEffects(ShiftBudgetPublicationRequestedEvent event,
                                               ShiftBudgetPublicationExecutionService.Result result, Runnable requireLease) {
        var key = new ExecutionKey(event.executionId(), event.scheduleId(), event.publicationGenerationId());
        requireLease.run();
        if (result.progress() == Progress.SEALED) {
            // 終端後に個々の計上結果を再取得しない。延期数は終端前の呼び出しだけで使用する。
            return new PreparedCompletion(result.committed().completion().orElseThrow(), 0, true);
        }

        var counts = collect(result.committed());
        var missingUsers = readMissingUsers(key, counts.rateGroups());
        requireLease.run();
        recordAudits(event, counts, missingUsers);
        requireLease.run();
        enqueueNotices(event, missingUsers.keySet());
        requireLease.run();
        effects.triggerThresholdAlerts(key);
        requireLease.run();

        Completion completion = switch (result.progress()) {
            case STALE -> Completion.STALE;
            case READY -> counts.rateGroups().isEmpty() ? Completion.SUCCEEDED : Completion.HANDED_OFF;
            case SEALED -> throw new IllegalStateException("公開の終端がすでに確認されています");
        };
        return new PreparedCompletion(completion, deferredCount(result.committed()), false);
    }

    private static int deferredCount(CommittedResults committed) {
        int deferred = Math.addExact(
                committed.cleanup().map(ShiftBudgetConsumptionService.CancelOutcome::deferred).orElse(0),
                committed.deferralReconciliation().map(receipt -> receipt.cancellation().deferred()).orElse(0));
        for (var slot : committed.slots()) {
            deferred = Math.addExact(deferred, slot.result().recordCounts().getOrDefault(RecordResult.DEFERRED, 0));
        }
        return deferred;
    }

    record PreparedCompletion(Completion completion, int deferredCount, boolean alreadyFinished) {}

    private static PublicationCounts collect(CommittedResults committed) {
        if (!committed.records().isEmpty()) {
            throw new IllegalStateException("勤務枠単位の公開実行に利用者別の確定結果が混在しています");
        }
        Map<Long, Counts> byOrganization = new TreeMap<>();
        Map<RateGroup, Integer> rateGroups = new HashMap<>();
        int unresolvedSlots = 0;
        for (var slot : committed.slots()) {
            var saved = slot.result();
            switch (saved.outcome()) {
                case UNRESOLVED_ALLOCATION -> unresolvedSlots++;
                case PROCESSED, HANDED_OFF -> {
                    Long organizationId = saved.organizationId();
                    if (organizationId == null || organizationId <= 0) {
                        throw new IllegalStateException("計上の確定結果に組織がありません");
                    }
                    if ((saved.outcome() == Outcome.HANDED_OFF) != !saved.rateProblems().isEmpty()) {
                        throw new IllegalStateException("勤務枠の時給不備と引き継ぎ結果が一致しません");
                    }
                    int recorded = saved.recordCounts().getOrDefault(RecordResult.RECORDED, 0);
                    int skipped = skippedRecordCount(saved.recordCounts());
                    for (var rates : saved.rateProblems().entrySet()) {
                        if (rates.getValue() <= 0) {
                            throw new IllegalStateException("時給不備の確定件数が不正です");
                        }
                        var group = new RateGroup(slot.slotId(), organizationId, rates.getKey());
                        if (rateGroups.putIfAbsent(group, rates.getValue()) != null) {
                            throw new IllegalStateException("勤務枠の時給不備の確定結果が重複しています");
                        }
                        skipped = Math.addExact(skipped, rates.getValue());
                    }
                    byOrganization.merge(organizationId, new Counts(recorded, skipped), Counts::plus);
                }
                case SLOT_UNAVAILABLE, USER_UNASSIGNED, FEATURE_DISABLED -> {
                    // 確定した計上・時給不備がないため、組織への引き渡しは行わない。
                }
                case NO_BUDGET_INPUT, PUBLICATION_UNAVAILABLE ->
                        throw new IllegalStateException("公開の勤務枠を確定した理由が不明です");
            }
        }
        return new PublicationCounts(unresolvedSlots, byOrganization, rateGroups);
    }

    private static int skippedRecordCount(Map<RecordResult, Integer> counts) {
        int skipped = 0;
        for (var entry : counts.entrySet()) {
            if (entry.getValue() <= 0) {
                throw new IllegalStateException("勤務枠の計上確定件数が不正です");
            }
            switch (entry.getKey()) {
                case RECORDED, UNCHANGED, DEFERRED -> {
                    // 遅延・変更なしは旧経路と同じく監査の記録数・スキップ数に含めない。
                }
                case SKIPPED_CLOSED, SKIPPED_COUNTED, SKIPPED_NOT_PUBLISHED, SKIPPED_SLOT_DELETED ->
                        skipped = Math.addExact(skipped, entry.getValue());
            }
        }
        return skipped;
    }

    private Map<Long, Set<Long>> readMissingUsers(ExecutionKey key, Map<RateGroup, Integer> expected) {
        Set<Long> organizations = new TreeSet<>();
        for (RateGroup group : expected.keySet()) {
            organizations.add(group.organizationId());
        }
        Map<Long, Set<Long>> usersByOrganization = new TreeMap<>();
        Map<RateGroup, Integer> actual = new HashMap<>();
        Set<SlotUser> seenUsers = new HashSet<>();
        var rows = failedEvents.readPublicationRateFailures(key.executionId(), key.scheduleId(), key.generation(),
                organizations);
        for (var row : rows) {
            var group = new RateGroup(row.slotId(), row.organizationId(), row.reason());
            if (!expected.containsKey(group) || !seenUsers.add(new SlotUser(row.slotId(), row.userId()))) {
                throw new IllegalStateException("確定結果と異なる時給不備が見つかりました");
            }
            actual.merge(group, 1, Math::addExact);
            usersByOrganization.computeIfAbsent(row.organizationId(), ignored -> new TreeSet<>()).add(row.userId());
        }
        if (!expected.equals(actual)) {
            throw new IllegalStateException("勤務枠ごとの時給不備の確定件数と保存された記録が一致しません");
        }
        return usersByOrganization;
    }

    private void recordAudits(ShiftBudgetPublicationRequestedEvent event, PublicationCounts counts,
                              Map<Long, Set<Long>> missingUsers) {
        if (counts.unresolvedSlots() > 0) {
            recordConsumptionAudit(event, null, new Counts(0, counts.unresolvedSlots()), 0);
        }
        for (var organization : counts.byOrganization().entrySet()) {
            if (organization.getValue().recorded() == 0 && organization.getValue().skipped() == 0) {
                continue;
            }
            long organizationId = organization.getKey();
            Set<Long> users = missingUsers.getOrDefault(organizationId, Set.of());
            recordConsumptionAudit(event, organizationId, organization.getValue(), users.size());
            if (!users.isEmpty()) {
                var metadata = mapper.createObjectNode()
                        .put("shift_schedule_id", event.scheduleId())
                        .put("missing_count", users.size());
                var ids = metadata.putArray("missing_user_ids");
                users.forEach(ids::add);
                audit.recordOnce(event.scheduleId(), event.publicationGenerationId(), event.executionId(),
                        RATE_AUDIT, null, event.teamId(), organizationId, metadata.toString());
            }
        }
    }

    private void recordConsumptionAudit(ShiftBudgetPublicationRequestedEvent event, Long organizationId,
                                        Counts counts, int missing) {
        var metadata = mapper.createObjectNode()
                .put("shift_schedule_id", event.scheduleId())
                .put("recorded_count", counts.recorded())
                .put("skipped_count", counts.skipped())
                .put("missing_hourly_rate_count", missing);
        audit.recordOnce(event.scheduleId(), event.publicationGenerationId(), event.executionId(),
                RECORD_AUDIT, event.triggeredByUserId(), event.teamId(), organizationId, metadata.toString());
    }

    private void enqueueNotices(ShiftBudgetPublicationRequestedEvent event, Set<Long> organizations) {
        if (organizations.isEmpty()) {
            return;
        }
        String teamSlug = teams.findTeamSlugByTeamId(event.teamId()).orElse(null);
        for (Long organizationId : organizations) {
            notice.enqueue(event.executionId(), organizationId, event.scheduleId(), teamSlug);
        }
    }

    private record PublicationCounts(int unresolvedSlots, Map<Long, Counts> byOrganization,
                                     Map<RateGroup, Integer> rateGroups) {}

    private record Counts(int recorded, int skipped) {
        Counts plus(Counts other) {
            return new Counts(Math.addExact(recorded, other.recorded), Math.addExact(skipped, other.skipped));
        }
    }

    private record RateGroup(long slotId, long organizationId, RateProblem reason) {}

    private record SlotUser(long slotId, long userId) {}
}
