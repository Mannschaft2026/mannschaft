package com.mannschaft.app.school.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.schedule.AttendanceStatus;
import com.mannschaft.app.school.dto.AttendanceHistoryItem;
import com.mannschaft.app.school.dto.DailyAttendanceListResponse;
import com.mannschaft.app.school.dto.DailyAttendanceResponse;
import com.mannschaft.app.school.dto.DailyAttendanceUpdateRequest;
import com.mannschaft.app.school.dto.DailyRollCallRequest;
import com.mannschaft.app.school.dto.DailyRollCallSummary;
import com.mannschaft.app.school.entity.DailyAttendanceRecordEntity;
import com.mannschaft.app.school.error.SchoolErrorCode;
import com.mannschaft.app.school.event.DailyRollCallRecordedEvent;
import com.mannschaft.app.school.entity.FamilyAttendanceNoticeEntity;
import com.mannschaft.app.school.repository.DailyAttendanceRecordRepository;
import com.mannschaft.app.school.repository.FamilyAttendanceNoticeRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 日次出欠サービス。
 *
 * <p>朝の点呼一括登録・出欠一覧取得・生徒履歴取得・個別修正の4操作を提供する。</p>
 *
 * <p>保護者への通知は業務トランザクションの<b>コミット後</b>に送る（Issue #2990 L6）。
 * 本サービスは登録した行の ID を載せた {@code DailyRollCallRecordedEvent} を publish するだけで、
 * {@code SchoolAttendanceNotificationService} の呼び出しは
 * {@code SchoolAttendanceNotificationListener}（{@code AFTER_COMMIT}）が行う。
 * 是正前は通知呼び出しが生徒ごとのループの内側にあり try も無かったため、生徒 1 人ぶんの
 * 通知失敗でその朝クラス全員ぶんの出欠記録が全件巻き戻っていた。</p>
 */
@Service
@RequiredArgsConstructor
@Transactional
@Slf4j
public class DailyAttendanceService {

    private final DailyAttendanceRecordRepository dailyAttendanceRecordRepository;
    private final FamilyAttendanceNoticeRepository familyAttendanceNoticeRepository;
    private final ApplicationEventPublisher eventPublisher;

    // ========================================
    // 朝の点呼一括登録
    // ========================================

    /**
     * 朝の点呼一括登録。
     *
     * <p>各生徒の DailyAttendanceRecordEntity を upsert する（既存なら更新、なければ新規作成）。
     * 保護者通知は業務コミット後に行うため、ここでは登録した行の ID を載せた
     * {@code DailyRollCallRecordedEvent} を publish するだけに留める（Issue #2990 L6）。</p>
     *
     * @param teamId          クラスチームID
     * @param request         点呼一括登録リクエスト
     * @param operatorUserId  操作者（担任）のユーザーID
     * @return 点呼登録結果サマリ
     */
    public DailyRollCallSummary submitDailyRollCall(Long teamId, DailyRollCallRequest request, Long operatorUserId) {
        // 認可（R）と在籍確認は、トランザクションの外の DailyAttendanceFacade が最初に済ませてから呼ばれる
        // （拒否時は行を作らず・通知イベントも発行せず・何も走らせない）。
        validateEntries(teamId, request);

        int presentCount = 0;
        int absentCount = 0;
        int undecidedCount = 0;
        // 保護者通知の対象（Issue #2990 L6）。業務TX内では登録した行の ID を積むだけに留め、
        // 実配送は commit 後に SchoolAttendanceNotificationListener が行う。
        List<Long> recordedIds = new ArrayList<>();

        for (var entry : request.getEntries()) {
            var existing = dailyAttendanceRecordRepository
                    .findByTeamIdAndStudentUserIdAndAttendanceDate(
                            teamId, entry.getStudentUserId(), request.getAttendanceDate());

            DailyAttendanceRecordEntity record;
            if (existing.isPresent()) {
                // 既存レコードを更新
                // toBuilder().build() で作り直すと BaseEntity.id が引き継がれず INSERT 化する（行重複）。
                // managed entity を直接ミューテートし JPA dirty checking で UPDATE する。
                record = existing.get();
                record.applyRollCallUpdate(entry.getStatus(), entry.getAbsenceReason(),
                        entry.getArrivalTime(), entry.getLeaveTime(),
                        entry.getComment(), entry.getFamilyNoticeId(), operatorUserId);
            } else {
                // 新規レコードを作成
                record = DailyAttendanceRecordEntity.builder()
                        .teamId(teamId)
                        .studentUserId(entry.getStudentUserId())
                        .attendanceDate(request.getAttendanceDate())
                        .status(entry.getStatus())
                        .absenceReason(entry.getAbsenceReason())
                        .arrivalTime(entry.getArrivalTime())
                        .leaveTime(entry.getLeaveTime())
                        .comment(entry.getComment())
                        .familyNoticeId(entry.getFamilyNoticeId())
                        .recordedBy(operatorUserId)
                        .build();
            }

            record = dailyAttendanceRecordRepository.save(record);
            recordedIds.add(record.getId());

            // 集計
            switch (entry.getStatus()) {
                case ATTENDING, PARTIAL -> presentCount++;
                case ABSENT -> absentCount++;
                case UNDECIDED -> undecidedCount++;
            }
        }

        // 保護者通知の配送要求（Issue #2990 L6）。業務TX内では publish だけに留める。
        // 生徒1人ぶんの通知失敗で、その朝クラス全員ぶんの出欠が巻き戻るのを防ぐ。
        if (!recordedIds.isEmpty()) {
            eventPublisher.publishEvent(new DailyRollCallRecordedEvent(teamId, List.copyOf(recordedIds)));
        }

        return DailyRollCallSummary.builder()
                .attendanceDate(request.getAttendanceDate())
                .teamId(teamId)
                .totalCount(request.getEntries().size())
                .presentCount(presentCount)
                .absentCount(absentCount)
                .undecidedCount(undecidedCount)
                .recordedAt(LocalDateTime.now())
                .build();
    }

    /**
     * entries の整合を検証する（いずれも集合取得 1 クエリずつ。件数に比例してクエリを増やさない）。
     * <ul>
     *   <li>生徒は全員このクラスの在籍メンバー</li>
     *   <li>familyNoticeId は同じクラス・同じ生徒・同じ対象日の連絡（存在しない ID も同じ拒否）</li>
     * </ul>
     */
    private void validateEntries(Long teamId, DailyRollCallRequest request) {
        var entries = request.getEntries();

        Set<Long> noticeIds = new HashSet<>();
        for (var entry : entries) {
            if (entry.getFamilyNoticeId() != null) {
                noticeIds.add(entry.getFamilyNoticeId());
            }
        }
        if (noticeIds.isEmpty()) {
            return;
        }
        Map<Long, FamilyAttendanceNoticeEntity> notices = familyAttendanceNoticeRepository.findAllById(noticeIds)
                .stream().collect(Collectors.toMap(FamilyAttendanceNoticeEntity::getId, Function.identity()));
        for (var entry : entries) {
            if (entry.getFamilyNoticeId() == null) {
                continue;
            }
            FamilyAttendanceNoticeEntity notice = notices.get(entry.getFamilyNoticeId());
            if (notice == null
                    || !teamId.equals(notice.getTeamId())
                    || !entry.getStudentUserId().equals(notice.getStudentUserId())
                    || !request.getAttendanceDate().equals(notice.getAttendanceDate())) {
                throw new BusinessException(SchoolErrorCode.FAMILY_NOTICE_MISMATCH);
            }
        }
    }

    // ========================================
    // 出欠一覧取得
    // ========================================

    /**
     * 特定日のクラス日次出欠一覧取得。
     *
     * @param teamId        クラスチームID
     * @param date          対象日
     * @return 日次出欠一覧レスポンス
     */
    @Transactional(readOnly = true)
    public DailyAttendanceListResponse getDailyAttendance(Long teamId, LocalDate date) {
        // 認可（V）は DailyAttendanceFacade が済ませてから呼ばれる。
        List<DailyAttendanceRecordEntity> records =
                dailyAttendanceRecordRepository.findByTeamIdAndAttendanceDate(teamId, date);

        // 生徒氏名（studentDisplayName）は他ドメイン(auth)参照のため D-3T により本 TX 内では解決しない。
        // DailyAttendanceFacade（TX の外）が付与する。ここでは null のまま返す。
        List<DailyAttendanceResponse> responseList = records.stream()
                .map(r -> DailyAttendanceResponse.from(r))
                .toList();

        int presentCount = (int) records.stream()
                .filter(r -> r.getStatus() == AttendanceStatus.ATTENDING
                        || r.getStatus() == AttendanceStatus.PARTIAL)
                .count();
        int absentCount = (int) records.stream()
                .filter(r -> r.getStatus() == AttendanceStatus.ABSENT)
                .count();
        int undecidedCount = (int) records.stream()
                .filter(r -> r.getStatus() == AttendanceStatus.UNDECIDED)
                .count();

        return DailyAttendanceListResponse.builder()
                .attendanceDate(date)
                .teamId(teamId)
                .records(responseList)
                .totalCount(records.size())
                .presentCount(presentCount)
                .absentCount(absentCount)
                .undecidedCount(undecidedCount)
                .build();
    }

    /** 開始候補ページに含まれる生徒の日次記録を一括で返す。 */
    @Transactional(readOnly = true)
    public Map<Long, DailyAttendanceResponse> getStartCandidateRecords(
            Long teamId, LocalDate date, List<Long> studentUserIds) {
        if (studentUserIds.isEmpty()) {
            return Map.of();
        }
        return dailyAttendanceRecordRepository
                .findByTeamIdAndAttendanceDateAndStudentUserIdIn(teamId, date, studentUserIds)
                .stream()
                .collect(Collectors.toMap(
                        DailyAttendanceRecordEntity::getStudentUserId,
                        DailyAttendanceResponse::from));
    }

    // ========================================
    // 生徒の出欠履歴取得
    // ========================================

    /**
     * 生徒の日次出欠履歴取得（/me/attendance/daily）。
     *
     * <p>本 Phase では currentUserId == studentUserId のみをチェックする。
     * Phase 3 以降で保護者・担任によるアクセスも許可する予定。</p>
     *
     * @param studentUserId  対象生徒のユーザーID
     * @param from           開始日
     * @param to             終了日
     * @param currentUserId  現在のユーザーID
     * @return 出欠履歴アイテム一覧
     */
    @Transactional(readOnly = true)
    public List<AttendanceHistoryItem> getStudentHistory(
            Long studentUserId, LocalDate from, LocalDate to, Long currentUserId) {
        // 本 Phase では本人確認のみ（Phase 3 で保護者・担任アクセスを拡張）
        if (!currentUserId.equals(studentUserId)) {
            throw new BusinessException(com.mannschaft.app.common.CommonErrorCode.COMMON_002);
        }

        return dailyAttendanceRecordRepository
                .findByStudentUserIdAndAttendanceDateBetweenOrderByAttendanceDateAsc(studentUserId, from, to)
                .stream()
                .map(AttendanceHistoryItem::from)
                .toList();
    }

    // ========================================
    // 日次出欠個別修正
    // ========================================

    /**
     * 日次出欠個別修正。
     *
     * <p>null フィールドは変更しない（部分更新）。</p>
     *
     * @param teamId          クラスチームID
     * @param recordId        対象レコードID
     * @param request         修正リクエスト
     * @param operatorUserId  操作者（担任）のユーザーID
     * @return 更新後の日次出欠レスポンス
     */
    public DailyAttendanceResponse updateDailyRecord(
            Long teamId, Long recordId, DailyAttendanceUpdateRequest request, Long operatorUserId) {
        // 認可（R）は DailyAttendanceFacade が済ませてから呼ばれる。
        DailyAttendanceRecordEntity entity = dailyAttendanceRecordRepository.findById(recordId)
                .filter(r -> r.getTeamId().equals(teamId))
                .orElseThrow(() -> new BusinessException(SchoolErrorCode.DAILY_RECORD_NOT_FOUND));

        // toBuilder().build() で作り直すと BaseEntity.id が引き継がれず INSERT 化する（行重複）。
        // managed entity を直接ミューテートし JPA dirty checking で UPDATE する。
        entity.applyUpdate(
                request.getStatus(), request.getAbsenceReason(),
                request.getArrivalTime(), request.getLeaveTime(),
                request.getComment(), operatorUserId);
        dailyAttendanceRecordRepository.save(entity);
        return DailyAttendanceResponse.from(entity);
    }
}
