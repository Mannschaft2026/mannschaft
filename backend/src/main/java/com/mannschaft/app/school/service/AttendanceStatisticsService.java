package com.mannschaft.app.school.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.schedule.AttendanceStatus;
import com.mannschaft.app.school.dto.AttendanceStatisticsSummary;
import com.mannschaft.app.school.dto.MonthlyStatisticsResponse;
import com.mannschaft.app.school.dto.StudentTermStatisticsResponse;
import com.mannschaft.app.school.dto.SubjectAttendanceBreakdown;
import com.mannschaft.app.school.entity.DailyAttendanceRecordEntity;
import com.mannschaft.app.school.entity.PeriodAttendanceRecordEntity;
import com.mannschaft.app.school.error.SchoolErrorCode;
import com.mannschaft.app.school.repository.DailyAttendanceRecordRepository;
import com.mannschaft.app.school.repository.PeriodAttendanceRecordRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** F03.13 学校出欠: 出欠統計・CSV エクスポートサービス。 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
@Slf4j
public class AttendanceStatisticsService {

    /** 出欠 CSV の出力期間の上限（両端含む日数。閏年を含む 1 年度分）。 */
    static final int MAX_EXPORT_DAYS = 366;

    /** 表計算ソフトで式として解釈され得るセル先頭文字（OWASP CSV Injection）。 */
    private static final String CSV_FORMULA_PREFIXES = "=+-@\t\r";

    /** RFC 4180 の行区切り。 */
    private static final String CRLF = "\r\n";

    private final DailyAttendanceRecordRepository dailyRepo;
    private final PeriodAttendanceRecordRepository periodRepo;

    /**
     * 担任向け月次出欠集計を取得する。
     *
     * <p>認可: クラス全員分を返すため閲覧権（V）が必要。トランザクションの外の
     * {@code AttendanceStatisticsFacade} が済ませてから呼ばれる。</p>
     *
     * @param teamId クラスチームID
     * @param year   対象年
     * @param month  対象月（1〜12）
     * @return 月次集計レスポンス
     */
    public MonthlyStatisticsResponse getMonthlyStatistics(Long teamId, int year, int month) {
        LocalDate from = LocalDate.of(year, month, 1);
        LocalDate to = from.withDayOfMonth(from.lengthOfMonth());

        List<DailyAttendanceRecordEntity> records =
                dailyRepo.findByTeamIdAndAttendanceDateBetweenOrderByAttendanceDateAsc(teamId, from, to);

        if (records.isEmpty()) {
            return MonthlyStatisticsResponse.builder()
                    .year(year).month(month).teamId(teamId)
                    .totalSchoolDays(0).totalStudents(0)
                    .presentCount(0).absentCount(0).undecidedCount(0)
                    .attendanceRate(BigDecimal.ZERO)
                    .studentBreakdown(List.of())
                    .build();
        }

        int totalSchoolDays = (int) records.stream()
                .map(DailyAttendanceRecordEntity::getAttendanceDate)
                .distinct().count();

        int presentCount = (int) records.stream()
                .filter(r -> r.getStatus() == AttendanceStatus.ATTENDING
                          || r.getStatus() == AttendanceStatus.PARTIAL)
                .count();
        int absentCount = (int) records.stream()
                .filter(r -> r.getStatus() == AttendanceStatus.ABSENT).count();
        int undecidedCount = (int) records.stream()
                .filter(r -> r.getStatus() == AttendanceStatus.UNDECIDED).count();

        Map<Long, List<DailyAttendanceRecordEntity>> byStudent =
                records.stream().collect(Collectors.groupingBy(DailyAttendanceRecordEntity::getStudentUserId));

        List<AttendanceStatisticsSummary> breakdown = byStudent.entrySet().stream()
                .map(e -> buildStudentSummary(e.getKey(), e.getValue(), totalSchoolDays))
                .sorted(Comparator.comparing(AttendanceStatisticsSummary::getStudentUserId))
                .toList();

        int totalStudents = byStudent.size();
        BigDecimal rate = (totalStudents == 0 || totalSchoolDays == 0) ? BigDecimal.ZERO
                : BigDecimal.valueOf(presentCount * 100.0 / ((long) totalStudents * totalSchoolDays))
                        .setScale(2, RoundingMode.HALF_UP);

        return MonthlyStatisticsResponse.builder()
                .year(year).month(month).teamId(teamId)
                .totalSchoolDays(totalSchoolDays).totalStudents(totalStudents)
                .presentCount(presentCount).absentCount(absentCount).undecidedCount(undecidedCount)
                .attendanceRate(rate)
                .studentBreakdown(breakdown)
                .build();
    }

    /**
     * 生徒・保護者向け期間別出欠集計を取得する。
     *
     * <p>認可: 呼び出し元は自分自身の {@code studentUserId} のみを渡す（{@code /me} 系 EP）。
     * 日次・時限別ともリポジトリ引きが {@code (studentUserId, teamId)} の複合キーで、閲覧者本人の
     * 指定クラスの記録しか返らないため自己スコープで閉じている。時限別内訳も teamId で絞り、
     * 兼籍生徒の別クラスの時限記録を混ぜない（CMP-261004-1823）。</p>
     *
     * @param studentUserId 生徒のユーザーID
     * @param teamId        クラスチームID
     * @param from          集計開始日
     * @param to            集計終了日
     * @return 期間別集計レスポンス
     */
    public StudentTermStatisticsResponse getStudentTermStatistics(
            Long studentUserId, Long teamId, LocalDate from, LocalDate to) {

        List<DailyAttendanceRecordEntity> dailyRecords =
                dailyRepo.findByStudentUserIdAndTeamIdAndAttendanceDateBetweenOrderByAttendanceDateAsc(
                        studentUserId, teamId, from, to);

        int totalSchoolDays = (int) dailyRecords.stream()
                .map(DailyAttendanceRecordEntity::getAttendanceDate).distinct().count();
        int presentDays = (int) dailyRecords.stream()
                .filter(r -> r.getStatus() == AttendanceStatus.ATTENDING
                          || r.getStatus() == AttendanceStatus.PARTIAL).count();
        int absentDays = (int) dailyRecords.stream()
                .filter(r -> r.getStatus() == AttendanceStatus.ABSENT).count();
        int lateCount = (int) dailyRecords.stream()
                .filter(r -> r.getStatus() == AttendanceStatus.PARTIAL && r.getArrivalTime() != null).count();
        int earlyLeaveCount = (int) dailyRecords.stream()
                .filter(r -> r.getStatus() == AttendanceStatus.PARTIAL && r.getLeaveTime() != null).count();

        BigDecimal rate = totalSchoolDays == 0 ? BigDecimal.ZERO
                : BigDecimal.valueOf(presentDays * 100.0 / totalSchoolDays)
                        .setScale(2, RoundingMode.HALF_UP);

        List<SubjectAttendanceBreakdown> subjectBreakdown = buildSubjectBreakdown(studentUserId, teamId, from, to);

        return StudentTermStatisticsResponse.builder()
                .studentUserId(studentUserId)
                .from(from).to(to)
                .totalSchoolDays(totalSchoolDays)
                .presentDays(presentDays).absentDays(absentDays)
                .lateCount(lateCount).earlyLeaveCount(earlyLeaveCount)
                .attendanceRate(rate)
                .subjectBreakdown(subjectBreakdown)
                .build();
    }

    /**
     * 担任向け出欠 CSV データを生成する。
     *
     * <p>認可: クラス全員分を書き出すため閲覧権（V）が必要。トランザクションの外の
     * {@code AttendanceStatisticsFacade} が済ませてから呼ばれる（期間の検証は認可の後なので、
     * 閲覧権の無い者には期間が不正でも 403 が返る）。</p>
     *
     * <p>形式（CMP-261002-0802）: RFC 4180（行区切り CRLF、カンマ・二重引用符・改行を含むセルは
     * 二重引用符で囲み、内部の二重引用符は二重化）。表計算ソフトで式として解釈され得る先頭文字
     * （{@code = + - @ タブ CR}）のセルは {@code '} を前置して無害化する。</p>
     *
     * @param teamId クラスチームID
     * @param from   開始日（両端含む）
     * @param to     終了日（両端含む）
     * @return UTF-8 エンコードされた CSV バイト配列
     * @throws BusinessException from が to より後（{@link SchoolErrorCode#EXPORT_DATE_RANGE_INVALID}）、
     *         または期間が {@value #MAX_EXPORT_DAYS} 日を超える（{@link SchoolErrorCode#EXPORT_DATE_RANGE_TOO_LONG}）
     */
    public byte[] exportAttendanceCsv(Long teamId, LocalDate from, LocalDate to) {
        validateExportRange(from, to);

        List<DailyAttendanceRecordEntity> records =
                dailyRepo.findByTeamIdAndAttendanceDateBetweenOrderByAttendanceDateAsc(teamId, from, to);

        StringBuilder sb = new StringBuilder();
        sb.append("studentUserId,attendanceDate,status,absenceReason,arrivalTime,leaveTime,comment").append(CRLF);
        for (DailyAttendanceRecordEntity r : records) {
            sb.append(csvCell(r.getStudentUserId())).append(',')
              .append(csvCell(r.getAttendanceDate())).append(',')
              .append(csvCell(r.getStatus())).append(',')
              .append(csvCell(r.getAbsenceReason())).append(',')
              .append(csvCell(r.getArrivalTime())).append(',')
              .append(csvCell(r.getLeaveTime())).append(',')
              .append(csvCell(r.getComment()))
              .append(CRLF);
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    // ────────────────────────────────────────────────
    // private helpers
    // ────────────────────────────────────────────────

    /** 出欠 CSV の期間を検証する。逆転・上限超過は 400（WARN の既定）。 */
    private void validateExportRange(LocalDate from, LocalDate to) {
        if (from.isAfter(to)) {
            throw new BusinessException(SchoolErrorCode.EXPORT_DATE_RANGE_INVALID);
        }
        if (ChronoUnit.DAYS.between(from, to) + 1 > MAX_EXPORT_DAYS) {
            throw new BusinessException(SchoolErrorCode.EXPORT_DATE_RANGE_TOO_LONG);
        }
    }

    /** RFC 4180 の引用と式インジェクションの無害化を施したセル値を返す。null は空セル。 */
    private static String csvCell(Object value) {
        if (value == null) {
            return "";
        }
        String cell = value.toString();
        if (!cell.isEmpty() && CSV_FORMULA_PREFIXES.indexOf(cell.charAt(0)) >= 0) {
            cell = "'" + cell;
        }
        boolean needsQuote = cell.indexOf(',') >= 0 || cell.indexOf('"') >= 0
                || cell.indexOf('\n') >= 0 || cell.indexOf('\r') >= 0;
        return needsQuote ? '"' + cell.replace("\"", "\"\"") + '"' : cell;
    }

    private AttendanceStatisticsSummary buildStudentSummary(
            Long studentUserId,
            List<DailyAttendanceRecordEntity> records,
            int totalSchoolDays) {

        int presentDays = (int) records.stream()
                .filter(r -> r.getStatus() == AttendanceStatus.ATTENDING
                          || r.getStatus() == AttendanceStatus.PARTIAL).count();
        int absentDays = (int) records.stream()
                .filter(r -> r.getStatus() == AttendanceStatus.ABSENT).count();
        int lateCount = (int) records.stream()
                .filter(r -> r.getStatus() == AttendanceStatus.PARTIAL && r.getArrivalTime() != null).count();
        int earlyLeaveCount = (int) records.stream()
                .filter(r -> r.getStatus() == AttendanceStatus.PARTIAL && r.getLeaveTime() != null).count();
        BigDecimal rate = totalSchoolDays == 0 ? BigDecimal.ZERO
                : BigDecimal.valueOf(presentDays * 100.0 / totalSchoolDays)
                        .setScale(2, RoundingMode.HALF_UP);

        return AttendanceStatisticsSummary.builder()
                .studentUserId(studentUserId)
                .presentDays(presentDays).absentDays(absentDays)
                .lateCount(lateCount).earlyLeaveCount(earlyLeaveCount)
                .attendanceRate(rate)
                .build();
    }

    private List<SubjectAttendanceBreakdown> buildSubjectBreakdown(
            Long studentUserId, Long teamId, LocalDate from, LocalDate to) {

        List<PeriodAttendanceRecordEntity> periodRecords =
                periodRepo.findByTeamIdAndStudentUserIdAndAttendanceDateBetweenOrderByAttendanceDateAscPeriodNumberAsc(
                        teamId, studentUserId, from, to);

        if (periodRecords.isEmpty()) {
            return List.of();
        }

        Map<String, List<PeriodAttendanceRecordEntity>> bySubject = periodRecords.stream()
                .filter(r -> r.getSubjectName() != null)
                .collect(Collectors.groupingBy(PeriodAttendanceRecordEntity::getSubjectName));

        return bySubject.entrySet().stream()
                .map(e -> {
                    int total = e.getValue().size();
                    int present = (int) e.getValue().stream()
                            .filter(r -> r.getStatus() == AttendanceStatus.ATTENDING
                                      || r.getStatus() == AttendanceStatus.PARTIAL).count();
                    BigDecimal rate = total == 0 ? BigDecimal.ZERO
                            : BigDecimal.valueOf(present * 100.0 / total)
                                    .setScale(2, RoundingMode.HALF_UP);
                    return SubjectAttendanceBreakdown.builder()
                            .subjectName(e.getKey())
                            .totalPeriods(total)
                            .presentPeriods(present)
                            .attendanceRate(rate)
                            .build();
                })
                .sorted(Comparator.comparing(SubjectAttendanceBreakdown::getSubjectName))
                .toList();
    }
}
