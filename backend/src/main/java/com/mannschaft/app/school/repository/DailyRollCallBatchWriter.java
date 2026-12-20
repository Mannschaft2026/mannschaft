package com.mannschaft.app.school.repository;

import com.mannschaft.app.school.dto.DailyRollCallEntry;
import com.mannschaft.app.school.repository.DailyAttendanceRecordRepository.RollCallId;
import com.mannschaft.app.school.repository.DailyAttendanceRecordRepository.RollCallRow;
import jakarta.persistence.EntityManager;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import lombok.RequiredArgsConstructor;
import org.hibernate.query.NativeQuery;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Repository;

/** 日次点呼の書込を、件数に依存しない集合 SQL として業務トランザクション内で実行する。 */
@Repository
@RequiredArgsConstructor
public class DailyRollCallBatchWriter {
    private final DailyAttendanceRecordRepository records;
    private final EntityManager entityManager;

    public List<Long> save(Long teamId, LocalDate date, List<DailyRollCallEntry> entries, Long operator) {
        if (entries.isEmpty()) {
            return List.of();
        }
        var studentIds = entries.stream().map(DailyRollCallEntry::getStudentUserId).toList();
        var existing = records.findRollCallRowsByTeamIdAndAttendanceDateAndStudentUserIdIn(teamId, date, studentIds)
                .stream().collect(Collectors.toMap(RollCallRow::getStudentUserId, Function.identity()));
        var ids = existing.values().stream().collect(Collectors.toMap(RollCallRow::getStudentUserId, RollCallRow::getId));
        List<DailyRollCallEntry> fresh = new ArrayList<>();
        List<DailyRollCallEntry> changed = new ArrayList<>();
        for (var entry : entries) {
            RollCallRow row = existing.get(entry.getStudentUserId());
            if (row == null) {
                fresh.add(entry);
            } else if (!hasSameValues(row, entry, operator)) {
                changed.add(entry);
            }
        }

        LocalDateTime now = LocalDateTime.now();
        if (!changed.isEmpty()) {
            var changedIds = changed.stream().map(entry -> ids.get(entry.getStudentUserId())).toList();
            update(teamId, date, changed, changedIds, operator, now);
        }
        if (!fresh.isEmpty()) {
            insert(teamId, date, fresh, operator, now);
            var freshStudents = fresh.stream().map(DailyRollCallEntry::getStudentUserId).toList();
            var inserted = records.findRollCallIds(teamId, date, freshStudents);
            if (inserted.size() != fresh.size()) {
                throw new IllegalStateException("新規点呼の採番済み ID を全件取得できません");
            }
            for (RollCallId row : inserted) {
                ids.put(row.getStudentUserId(), row.getId());
            }
        }
        return studentIds.stream().map(ids::get).toList();
    }

    private static boolean hasSameValues(RollCallRow row, DailyRollCallEntry entry, Long operator) {
        return row.getStatus() == entry.getStatus()
                && row.getAbsenceReason() == entry.getAbsenceReason()
                && Objects.equals(row.getArrivalTime(), entry.getArrivalTime())
                && Objects.equals(row.getLeaveTime(), entry.getLeaveTime())
                && Objects.equals(row.getComment(), entry.getComment())
                && Objects.equals(row.getFamilyNoticeId(), entry.getFamilyNoticeId())
                && Objects.equals(row.getRecordedBy(), operator);
    }

    private void insert(Long teamId, LocalDate date, List<DailyRollCallEntry> entries, Long operator, LocalDateTime now) {
        // IDENTITY の saveAll では新規 INSERT が人数分になる。多値 INSERT の一意制約違反は
        // 通常の例外として残し、初回保存が競合したリクエスト全体をロールバックする。
        String values = IntStream.range(0, entries.size()).mapToObj(index -> """
                (:teamId, :key%1$d, :day, :status%1$d, :reason%1$d, :arrival%1$d, :leave%1$d,
                 :comment%1$d, :notice%1$d, :operator, :now, :now, :now, 'CLASSROOM', FALSE)
                """.formatted(index)).collect(Collectors.joining(", "));
        var query = mutation("""
                INSERT INTO daily_attendance_records
                  (team_id, student_user_id, attendance_date, status, absence_reason, arrival_time,
                   leave_time, comment, family_notice_id, recorded_by, recorded_at, created_at,
                   updated_at, attendance_location, location_changed_during_day)
                VALUES
                """ + values, teamId, date, operator, now);
        for (int index = 0; index < entries.size(); index++) {
            bindRow(query, index, entries.get(index).getStudentUserId(), entries.get(index));
        }
        query.executeUpdate();
    }

    private void update(Long teamId, LocalDate date, List<DailyRollCallEntry> entries, List<Long> recordIds,
                        Long operator, LocalDateTime now) {
        // 点呼が置換する列だけを一括更新し、登校場所と初回記録・作成日時を保つ。
        String rows = IntStream.range(0, entries.size()).mapToObj(index -> """
                SELECT :key%1$d AS id, :status%1$d AS status, :reason%1$d AS absence_reason,
                       :arrival%1$d AS arrival_time, :leave%1$d AS leave_time, :comment%1$d AS comment,
                       :notice%1$d AS family_notice_id
                """.formatted(index)).collect(Collectors.joining(" UNION ALL "));
        var query = mutation("""
                UPDATE daily_attendance_records target
                JOIN (%s) incoming ON incoming.id = target.id
                SET target.status = incoming.status, target.absence_reason = incoming.absence_reason,
                    target.arrival_time = incoming.arrival_time, target.leave_time = incoming.leave_time,
                    target.comment = incoming.comment, target.family_notice_id = incoming.family_notice_id,
                    target.recorded_by = :operator, target.updated_at = :now
                WHERE target.team_id = :teamId AND target.attendance_date = :day
                """.formatted(rows), teamId, date, operator, now);
        for (int index = 0; index < entries.size(); index++) {
            bindRow(query, index, recordIds.get(index), entries.get(index));
        }
        if (query.executeUpdate() != entries.size()) {
            throw new ObjectOptimisticLockingFailureException("daily_attendance_records", recordIds);
        }
    }

    private NativeQuery<?> mutation(String sql, Long teamId, LocalDate date, Long operator, LocalDateTime now) {
        NativeQuery<?> query = entityManager.createNativeQuery(sql).unwrap(NativeQuery.class);
        query.addSynchronizedQuerySpace("daily_attendance_records");
        query.setParameter("teamId", teamId, Long.class);
        query.setParameter("day", date, LocalDate.class);
        query.setParameter("operator", operator, Long.class);
        query.setParameter("now", now, LocalDateTime.class);
        return query;
    }

    private static void bindRow(NativeQuery<?> query, int index, Long key, DailyRollCallEntry entry) {
        query.setParameter("key" + index, key, Long.class);
        query.setParameter("status" + index, entry.getStatus().name(), String.class);
        query.setParameter("reason" + index, entry.getAbsenceReason() == null ? null : entry.getAbsenceReason().name(), String.class);
        query.setParameter("arrival" + index, entry.getArrivalTime(), LocalTime.class);
        query.setParameter("leave" + index, entry.getLeaveTime(), LocalTime.class);
        query.setParameter("comment" + index, entry.getComment(), String.class);
        query.setParameter("notice" + index, entry.getFamilyNoticeId(), Long.class);
    }
}
