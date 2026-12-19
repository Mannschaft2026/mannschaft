package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.shift.api.ShiftBudgetPublicationRequestedEvent;
import com.mannschaft.app.shift.api.ShiftPublicationBudgetRateApi;
import com.mannschaft.app.shift.api.ShiftPublicationReservationApi.ReservedSlotInput;
import com.mannschaft.app.shiftbudget.ShiftBudgetFeatureService;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetAllocationEntity;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetRateQueryRepository;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationEffects.CommittedResults;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.ExecutionAlreadyFinishedException;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.ExecutionKey;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.OperationKey;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationRecord.Outcome;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationRecord.SlotInput;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationRecord.SlotRate;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/** 公開の清掃と勤務枠計上をそれぞれの所有TXへ渡す。確実配信の購読は別の入口が担当する。 */
@Service
@RequiredArgsConstructor
public class ShiftBudgetPublicationExecutionService {

    private final ShiftBudgetPublicationCoordinator coordinator;
    private final ShiftBudgetReservedPublicationCleanup cleanup;
    private final ShiftBudgetReservedPublicationRecord record;
    private final ShiftBudgetPublicationEffects effects;
    private final ShiftBudgetConsumptionService consumption;
    private final ShiftBudgetAllocationRepository allocations;
    private final ShiftBudgetRateQueryRepository schedules;
    private final ShiftBudgetFeatureService feature;
    private final ShiftPublicationBudgetRateApi hourlyRates;

    public enum Progress { READY, STALE, SEALED }

    /** READY は計上までの確定を表す。残りの引き継ぎと公開実行の終端は呼び出し元が行う。 */
    public record Result(Progress progress, CommittedResults committed) {}

    public Result execute(ShiftBudgetPublicationRequestedEvent event) {
        var key = new ExecutionKey(event.executionId(), event.scheduleId(), event.publicationGenerationId());
        if (coordinator.findExecutionCompletion(key).isPresent()) {
            return result(key, Progress.SEALED);
        }
        try {
            currentPublication(event);
            var planned = cleanup.executePlanned(key, slots -> enabledOrganizations(event, slots));
            // 先に確定した取消は、その後の公開状態や計上の成否にかかわらず引き継ぐ。
            effects.recordCancellationAudits(event);
            if (!planned.cleanup().accepted()) {
                return stale(event, key);
            }
            for (long slotId : planned.slotIds()) {
                var slot = record.executeSlot(
                        OperationKey.slot(key.executionId(), key.scheduleId(), key.generation(), slotId),
                        event.teamId(), (date, users) -> recordInput(event.teamId(), date, users));
                if (slot.outcome() == Outcome.PUBLICATION_UNAVAILABLE) {
                    return stale(event, key);
                }
            }
            return result(key, currentPublication(event) ? Progress.READY : Progress.STALE);
        } catch (ExecutionAlreadyFinishedException concurrentSeal) {
            return result(key, Progress.SEALED);
        }
    }

    private Set<Long> enabledOrganizations(ShiftBudgetPublicationRequestedEvent event, List<ReservedSlotInput> slots) {
        Set<Long> organizations = new TreeSet<>(
                consumption.findOlderPlannedOrganizationIds(event.scheduleId(), event.publicationGenerationId()));
        var byDate = new HashMap<LocalDate, Optional<ShiftBudgetAllocationEntity>>();
        for (ReservedSlotInput slot : slots) {
            byDate.computeIfAbsent(slot.slotDate(), date -> allocation(event.teamId(), date))
                    .ifPresent(allocation -> organizations.add(allocation.getOrganizationId()));
        }
        organizations.removeIf(organizationId -> !feature.isEnabled(organizationId));
        return organizations;
    }

    private Optional<SlotInput> recordInput(long teamId, LocalDate date, List<Long> assigned) {
        return allocation(teamId, date).filter(allocation -> feature.isEnabled(allocation.getOrganizationId()))
                .map(allocation -> {
                    var rates = hourlyRates.findEffectiveRates(teamId, date, assigned);
                    List<SlotRate> inputs = assigned.stream()
                            .map(userId -> new SlotRate(userId, rates.get(userId))).toList();
                    return new SlotInput(allocation.getId(), allocation.getOrganizationId(), inputs);
                });
    }

    private Optional<ShiftBudgetAllocationEntity> allocation(long teamId, LocalDate date) {
        return ShiftBudgetPublicationAllocationResolver.resolve(allocations, teamId, date);
    }

    private Result stale(ShiftBudgetPublicationRequestedEvent event, ExecutionKey key) {
        if (currentPublication(event)) {
            throw new IllegalStateException("公開世代の不受理と現在状態が一致しません");
        }
        return result(key, Progress.STALE);
    }

    private Result result(ExecutionKey key, Progress progress) {
        CommittedResults committed = effects.readCommitted(key);
        return new Result(committed.completion().isPresent() ? Progress.SEALED : progress, committed);
    }

    /**
     * 主キーの消滅・論理削除、および終了した世代は通常の公開経路では復活しない。
     * アーカイブ解除も再公開も世代を進める。未到達の世代は正常な不受理と区別する。
     */
    private boolean currentPublication(ShiftBudgetPublicationRequestedEvent event) {
        var rows = schedules.findScheduleBasics(event.scheduleId());
        if (rows.isEmpty()) {
            return false;
        }
        var row = rows.getFirst();
        if (((Number) row[0]).longValue() != event.teamId()) {
            throw new IllegalArgumentException("公開予算イベントのチームがシフト表と一致しません");
        }
        long currentGeneration = ((Number) row[3]).longValue();
        if (currentGeneration < event.publicationGenerationId()) {
            throw new IllegalStateException("公開予算イベントの世代がシフト表でまだ確認できません");
        }
        boolean deleted = switch (row[2]) {
            case Boolean value -> value;
            case Number value -> value.longValue() != 0;
            case null, default -> throw new IllegalStateException("シフト表の削除状態が不正です");
        };
        return !deleted && "PUBLISHED".equals(String.valueOf(row[1])) && currentGeneration == event.publicationGenerationId();
    }
}
