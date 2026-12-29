package com.mannschaft.app.school.service;

import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.membership.query.ActiveMembershipPageQueryService;
import com.mannschaft.app.school.dto.PeriodAttendanceEntry;
import com.mannschaft.app.school.dto.PeriodAttendanceListResponse;
import com.mannschaft.app.school.dto.PeriodAttendanceRequest;
import com.mannschaft.app.school.dto.PeriodAttendanceResponse;
import com.mannschaft.app.school.dto.PeriodAttendanceSummary;
import com.mannschaft.app.school.dto.PeriodAttendanceUpdateRequest;
import com.mannschaft.app.school.dto.PeriodCandidatesResponse;
import com.mannschaft.app.school.dto.PeriodAttendanceStartCandidatesResponse;
import com.mannschaft.app.school.error.SchoolErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.data.domain.Page;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 時限別出欠の認可ファサード（トランザクションの外）。
 *
 * <p>認可と入力の在籍確認を業務トランザクションの外で済ませてから {@link PeriodAttendanceService}（TX）を呼ぶ
 * （D-3T。先例: shift の ShiftRequestFacade）。認可を通る前には行も移動検知も走らせない。
 * 本クラスは {@code @Transactional} を付けない。</p>
 */
@Component
@RequiredArgsConstructor
public class PeriodAttendanceFacade {

    private final PeriodAttendanceService periodAttendanceService;
    private final SchoolAttendanceAccessPolicy policy;
    private final ScopeLifecycleLockService scopeLifecycleLockService;
    private final TeamWaiverScopeLifecycleQuery teamLifecycleQuery;
    private final NameResolverService nameResolverService;
    private final ActiveMembershipPageQueryService activeMembershipPageQueryService;

    /**
     * 時限出欠を一括登録する。認可: 時限の登録権（P）。時限 POST は upsert なので PATCH と同じ条件で既存レコードの書換も拒否される。
     * 登録 entries の生徒は全員このクラスの在籍メンバーであること（1 人でも不正なら 400 で全件登録しない）。
     */
    public PeriodAttendanceSummary submitPeriodAttendance(
            Long teamId, Integer periodNumber, PeriodAttendanceRequest request, Long operatorUserId) {
        long generation = scopeLifecycleLockService.readGeneration(ScopeLifecycleKind.TEAM, teamId);
        policy.checkCanRecordPeriod(operatorUserId, teamId);
        policy.requireNoDuplicateStudents(
                request.getEntries().stream().map(PeriodAttendanceEntry::getStudentUserId).toList());
        policy.requireEnrolledStudents(teamId,
                request.getEntries().stream().map(PeriodAttendanceEntry::getStudentUserId)
                        .collect(Collectors.toSet()));
        requireLiveTeam(teamId);
        try {
            return periodAttendanceService.submitPeriodAttendance(teamId, periodNumber, request, operatorUserId, generation);
        } catch (RuntimeException exception) {
            // Service TX はここへ到達する前に rollback 済み。uq_dar/uq_par 以外は隠さない。
            if (SchoolAttendanceSaveConflictMapper.isUniqueConstraintViolation(exception, "uq_par")) {
                throw new BusinessException(SchoolErrorCode.INITIAL_ATTENDANCE_SAVE_CONFLICT);
            }
            throw exception;
        }
    }

    /** 特定日・時限の出欠一覧を取得する。認可: 閲覧権（V）。 */
    public PeriodAttendanceListResponse getPeriodAttendance(
            Long teamId, LocalDate date, Integer periodNumber, Long currentUserId) {
        policy.checkCanView(currentUserId, teamId);
        return periodAttendanceService.getPeriodAttendance(teamId, date, periodNumber);
    }

    /** 時限の対象生徒候補を取得する。認可: 閲覧権（V）。 */
    public PeriodCandidatesResponse getPeriodCandidates(
            Long teamId, LocalDate date, Integer periodNumber, Long currentUserId) {
        policy.checkCanView(currentUserId, teamId);
        return periodAttendanceService.getPeriodCandidates(teamId, date, periodNumber);
    }

    /** 記録権限を持つ利用者へ、通常名簿起点の時限点呼開始候補を返す。 */
    public PeriodAttendanceStartCandidatesResponse getStartCandidates(
            Long teamId, LocalDate date, Integer periodNumber, int page, int size, Long currentUserId) {
        policy.checkCanRecordPeriod(currentUserId, teamId);
        Page<Long> memberPage = activeMembershipPageQueryService.findActiveTeamUserIds(teamId, page, size);
        List<Long> studentUserIds = memberPage.getContent();
        PeriodAttendanceService.StartCandidateRecords states = periodAttendanceService
                .getStartCandidateRecords(teamId, date, periodNumber, studentUserIds);
        Map<Long, String> names = nameResolverService.resolveUserFullNames(studentUserIds);
        List<PeriodAttendanceStartCandidatesResponse.PeriodStartCandidate> items = studentUserIds.stream()
                .map(studentUserId -> PeriodAttendanceStartCandidatesResponse.PeriodStartCandidate.builder()
                        .studentUserId(studentUserId)
                        .displayName(names.get(studentUserId))
                        .record(states.records().get(studentUserId))
                        .dailyStatus(states.dailyStatuses().get(studentUserId))
                        .previousPeriodStatus(states.previousStatuses().get(studentUserId))
                        .build())
                .toList();
        return PeriodAttendanceStartCandidatesResponse.builder()
                .items(items)
                .total(memberPage.getTotalElements())
                .page(page)
                .size(size)
                .build();
    }

    /** 時限出欠を個別修正する。認可: 時限の登録権（P）。 */
    public PeriodAttendanceResponse updatePeriodRecord(
            Long teamId, Long recordId, PeriodAttendanceUpdateRequest request, Long operatorUserId) {
        policy.checkCanRecordPeriod(operatorUserId, teamId);
        return periodAttendanceService.updatePeriodRecord(teamId, recordId, request, operatorUserId);
    }

    /** 認可後・業務TX前に、レプリカへ逃がさず所有ドメインの現在の削除状態を確かめる。 */
    private void requireLiveTeam(Long teamId) {
        if (teamLifecycleQuery.readCommittedState(teamId).filter(state -> !state.deleted()).isEmpty()) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }
}
