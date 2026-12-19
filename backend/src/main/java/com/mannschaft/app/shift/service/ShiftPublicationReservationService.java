package com.mannschaft.app.shift.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.shift.ShiftAssignedUserIds;
import com.mannschaft.app.shift.ShiftErrorCode;
import com.mannschaft.app.shift.ShiftScheduleStatus;
import com.mannschaft.app.shift.api.ShiftPublicationReservationApi.Outcome;
import com.mannschaft.app.shift.api.ShiftPublicationReservationApi.ReservationState;
import com.mannschaft.app.shift.api.ShiftPublicationReservationApi.ReservedSlotInput;
import com.mannschaft.app.shift.entity.ShiftPublicationReservationEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import static com.mannschaft.app.shift.api.ShiftPublicationReservationApi.ReservationState.ABORTED;
import static com.mannschaft.app.shift.api.ShiftPublicationReservationApi.ReservationState.ACTIVE;
import static com.mannschaft.app.shift.api.ShiftPublicationReservationApi.ReservationState.BUSY;
import static com.mannschaft.app.shift.api.ShiftPublicationReservationApi.ReservationState.COMMITTED;
import static com.mannschaft.app.shift.api.ShiftPublicationReservationApi.ReservationState.UNAVAILABLE;

/** 予算トランザクションから独立し、シフトの親行で公開変更と予約を直列化する。 */
@Service
@RequiredArgsConstructor
public class ShiftPublicationReservationService {

    private final ShiftScheduleRepository schedules;
    private final ShiftSlotRepository slots;
    private final JdbcTemplate jdbc;
    private final EntityManager entityManager;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ReservationState reserve(Long scheduleId, long generation, UUID attemptId) {
        validateTarget(scheduleId, generation, attemptId);
        var schedule = schedules.findByIdForUpdate(scheduleId);
        var existing = findAttempt(attemptId, false);
        if (existing != null) {
            existing.requireTarget(scheduleId, generation);
            if (existing.state() != ACTIVE) {
                return existing.state();
            }
        }
        if (schedule.isEmpty() || schedule.get().getStatus() != ShiftScheduleStatus.PUBLISHED
                || schedule.get().getPublicationGeneration() != generation) {
            return UNAVAILABLE;
        }
        if (existing != null) {
            return ACTIVE;
        }

        insertIfAbsent(scheduleId, generation, attemptId, ACTIVE);
        var stored = findAttempt(attemptId, true);
        // 挿入が試行IDではなく有効予約の一意制約に当たった場合、入力の試行IDは存在しない。
        if (stored == null) {
            return BUSY;
        }
        stored.requireTarget(scheduleId, generation);
        return stored.state();
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<ReservedSlotInput> readReservedSlot(Long scheduleId, long generation, UUID attemptId, long slotId) {
        validateTarget(scheduleId, generation, attemptId);
        if (slotId <= 0) {
            throw new IllegalArgumentException("勤務枠IDが不正です");
        }
        requireActiveReservation(scheduleId, generation, attemptId);

        // 親を限定した現在読み取り。論理削除済みの枠は ShiftSlotEntity の @SQLRestriction が除く。
        return entityManager.createQuery("""
                        SELECT s FROM ShiftSlotEntity s WHERE s.scheduleId = :scheduleId AND s.id = :slotId
                        """, ShiftSlotEntity.class)
                .setParameter("scheduleId", scheduleId)
                .setParameter("slotId", slotId)
                .setLockMode(LockModeType.PESSIMISTIC_READ)
                .getResultList().stream().findFirst()
                .map(ShiftPublicationReservationService::toReservedSlotInput);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<ReservedSlotInput> readReservedSlots(Long scheduleId, long generation, UUID attemptId) {
        validateTarget(scheduleId, generation, attemptId);
        requireActiveReservation(scheduleId, generation, attemptId);

        // 枠を一度に現在読み取りし、DB上のTIMEの並びではなく、変換後の業務ローカル時刻で並べる。
        return slots.findByScheduleIdForShare(scheduleId).stream()
                .map(ShiftPublicationReservationService::toReservedSlotInput)
                .sorted(Comparator.comparing(ReservedSlotInput::slotDate)
                        .thenComparing(ReservedSlotInput::startTime)
                        .thenComparingLong(ReservedSlotInput::slotId))
                .toList();
    }

    private void requireActiveReservation(Long scheduleId, long generation, UUID attemptId) {
        var schedule = schedules.findByIdForUpdate(scheduleId);
        // 新しい自領TXの最初の通常読み取り。対象親の予約取得・終端処理は親ロックと同じ順で直列化される。
        var existing = findAttempt(attemptId, false);
        if (existing == null) {
            throw new IllegalStateException("勤務枠の取得に対応する公開予約がありません");
        }
        existing.requireTarget(scheduleId, generation);
        if (existing.state() != ACTIVE || schedule.isEmpty()
                || schedule.get().getStatus() != ShiftScheduleStatus.PUBLISHED
                || schedule.get().getPublicationGeneration() != generation) {
            throw new IllegalStateException("勤務枠の取得に対応する公開予約が有効ではありません");
        }
    }

    private static ReservedSlotInput toReservedSlotInput(ShiftSlotEntity slot) {
        return new ReservedSlotInput(slot.getId(), slot.getSlotDate(), slot.getStartTime(), slot.getEndTime(),
                slot.isEndsNextDay(), ShiftAssignedUserIds.parseStrict(slot.getAssignedUserIds()));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ReservationState close(Long scheduleId, long generation, UUID attemptId, Outcome outcome) {
        validateTarget(scheduleId, generation, attemptId);
        Objects.requireNonNull(outcome, "outcome");
        schedules.findByIdForUpdate(scheduleId);
        ReservationState end = outcome == Outcome.COMMITTED ? COMMITTED : ABORTED;
        if (end == ABORTED) {
            // 予算側の中止が予約より先に届いても、同じ試行の再開を防ぐ。
            insertIfAbsent(scheduleId, generation, attemptId, end);
        }
        var stored = findAttempt(attemptId, true);
        if (stored == null) {
            throw new IllegalStateException("未予約の公開処理は確定できません");
        }
        stored.requireTarget(scheduleId, generation);
        if (stored.state() == ACTIVE) {
            jdbc.update("""
                    UPDATE shift_publication_reservations SET state = ?, updated_at = UTC_TIMESTAMP(6)
                    WHERE id = UUID_TO_BIN(?)
                    """, end.name(), attemptId.toString());
        } else if (stored.state() != end) {
            throw new IllegalStateException("公開予約の終端が既に異なる状態で記録されています");
        }
        return end;
    }

    /** 呼び出し元がシフト親行をロックした後に、同じTXで最新の予約を判定する。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean hasActiveReservation(Long scheduleId) {
        return !entityManager.createQuery("""
                        SELECT r FROM ShiftPublicationReservationEntity r WHERE r.activeScheduleId = :scheduleId
                        """, ShiftPublicationReservationEntity.class)
                .setParameter("scheduleId", scheduleId)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                .setHint("jakarta.persistence.lock.timeout", 0)
                .getResultList().isEmpty();
    }

    /** 親行をロックした同じTXで、予算公開が使用する勤務枠の入力を保護する。 */
    @Transactional(propagation = Propagation.MANDATORY)
    void requireNoActiveReservationForSlotMutation(Long scheduleId) {
        boolean active;
        try {
            active = hasActiveReservation(scheduleId);
        } catch (RuntimeException failure) {
            if (ShiftPublicationReservationBusyException.causedByNoWait(failure)) {
                throw new BusinessException(ShiftErrorCode.OPTIMISTIC_LOCK_CONFLICT, failure);
            }
            throw failure;
        }
        if (active) {
            throw new BusinessException(ShiftErrorCode.OPTIMISTIC_LOCK_CONFLICT);
        }
    }

    private void insertIfAbsent(Long scheduleId, long generation, UUID attemptId, ReservationState state) {
        // 既存の試行・別試行の有効予約のいずれに衝突しても、既存行は書き換えない。
        jdbc.update("""
                INSERT INTO shift_publication_reservations
                    (id, shift_schedule_id, publication_generation, state, created_at, updated_at)
                VALUES (UUID_TO_BIN(?), ?, ?, ?, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                ON DUPLICATE KEY UPDATE id = id
                """, attemptId.toString(), scheduleId, generation, state.name());
    }

    private ExistingAttempt findAttempt(UUID attemptId, boolean lockingRead) {
        String sql = """
                SELECT shift_schedule_id, publication_generation, state
                FROM shift_publication_reservations WHERE id = UUID_TO_BIN(?)
                """;
        // 挿入を試みた後の照合は、初回の検索で成立したスナップショットを使わない。
        return jdbc.query(lockingRead ? sql + " FOR UPDATE" : sql, (rs, row) -> new ExistingAttempt(
                rs.getLong("shift_schedule_id"), rs.getLong("publication_generation"),
                ReservationState.valueOf(rs.getString("state"))), attemptId.toString())
                .stream().findFirst().orElse(null);
    }

    private static void validateTarget(Long scheduleId, long generation, UUID attemptId) {
        Objects.requireNonNull(scheduleId, "scheduleId");
        Objects.requireNonNull(attemptId, "attemptId");
        if (scheduleId <= 0 || generation < 0) {
            throw new IllegalArgumentException("シフトIDと公開世代の組み合わせが不正です");
        }
    }

    private record ExistingAttempt(long scheduleId, long generation, ReservationState state) {
        void requireTarget(long requestedScheduleId, long requestedGeneration) {
            if (scheduleId != requestedScheduleId || generation != requestedGeneration) {
                throw new IllegalStateException("公開予約の試行IDは別のシフトまたは世代に属しています");
            }
        }
    }
}
