package com.mannschaft.app.school.service;

import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.membership.query.ActiveMembershipPageQueryService;
import com.mannschaft.app.school.dto.DailyAttendanceStartCandidatesResponse;
import com.mannschaft.app.school.dto.DailyAttendanceListResponse;
import com.mannschaft.app.school.dto.DailyAttendanceResponse;
import com.mannschaft.app.school.dto.DailyAttendanceUpdateRequest;
import com.mannschaft.app.school.dto.DailyRollCallRequest;
import com.mannschaft.app.school.dto.DailyRollCallSummary;
import com.mannschaft.app.school.error.SchoolErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.data.domain.Page;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 日次出欠の認可ファサード（トランザクションの外）。
 *
 * <p>認可と入力の在籍確認を業務トランザクションの外で済ませてから {@link DailyAttendanceService}（TX）を呼ぶ
 * （D-3T。先例: shift の ShiftRequestFacade）。認可を通る前には行も通知イベントも作らない。
 * 本クラスは {@code @Transactional} を付けない。</p>
 */
@Component
@RequiredArgsConstructor
public class DailyAttendanceFacade {

    private final DailyAttendanceService dailyAttendanceService;
    private final SchoolAttendanceAccessPolicy policy;
    private final ScopeLifecycleLockService scopeLifecycleLockService;
    private final TeamWaiverScopeLifecycleQuery teamLifecycleQuery;
    private final NameResolverService nameResolverService;
    private final ActiveMembershipPageQueryService activeMembershipPageQueryService;

    /**
     * 朝の点呼を一括登録する。認可（AC-13）: 日次登録権（R）。登録 entries の生徒は全員このクラスの在籍メンバーであること
     * （1 人でも不正なら 400 で全件登録しない）。
     */
    public DailyRollCallSummary submitDailyRollCall(Long teamId, DailyRollCallRequest request, Long operatorUserId) {
        long generation = scopeLifecycleLockService.readGeneration(ScopeLifecycleKind.TEAM, teamId);
        policy.checkCanRecordDaily(operatorUserId, teamId);
        policy.requireNoDuplicateStudents(
                request.getEntries().stream().map(e -> e.getStudentUserId()).toList());
        policy.requireEnrolledStudents(teamId,
                request.getEntries().stream().map(e -> e.getStudentUserId()).collect(Collectors.toSet()));
        requireLiveTeam(teamId);
        try {
            return dailyAttendanceService.submitDailyRollCall(teamId, request, operatorUserId, generation);
        } catch (RuntimeException exception) {
            // Service TX はここへ到達する前に rollback 済み。uq_dar/uq_par 以外は隠さない。
            if (SchoolAttendanceSaveConflictMapper.isUniqueConstraintViolation(exception, "uq_dar")) {
                throw new BusinessException(SchoolErrorCode.INITIAL_ATTENDANCE_SAVE_CONFLICT);
            }
            throw exception;
        }
    }

    /**
     * クラスの日次出欠一覧を取得する。認可: 閲覧権（V）。
     *
     * <p>生徒氏名は他ドメイン(auth)の参照なので、業務 TX の外（本ファサード）で 1 回のバッチ解決で付与する
     * （D-3T、N+1 回避）。退会済み等で解決できない生徒は null（FE が代替表示）。</p>
     */
    public DailyAttendanceListResponse getDailyAttendance(Long teamId, LocalDate date, Long currentUserId) {
        policy.checkCanView(currentUserId, teamId);
        DailyAttendanceListResponse list = dailyAttendanceService.getDailyAttendance(teamId, date);
        Map<Long, String> names = nameResolverService.resolveUserFullNames(
                list.getRecords().stream().map(DailyAttendanceResponse::getStudentUserId)
                        .collect(Collectors.toSet()));
        List<DailyAttendanceResponse> named = list.getRecords().stream()
                .map(r -> r.toBuilder().studentDisplayName(names.get(r.getStudentUserId())).build())
                .toList();
        return list.toBuilder().records(named).build();
    }

    /** 記録権限を持つ利用者へ、通常名簿起点の朝点呼開始候補を返す。 */
    public DailyAttendanceStartCandidatesResponse getStartCandidates(
            Long teamId, LocalDate date, int page, int size, Long currentUserId) {
        policy.checkCanRecordDaily(currentUserId, teamId);
        Page<Long> memberPage = activeMembershipPageQueryService.findActiveTeamUserIds(teamId, page, size);
        List<Long> studentUserIds = memberPage.getContent();
        Map<Long, DailyAttendanceResponse> records = dailyAttendanceService
                .getStartCandidateRecords(teamId, date, studentUserIds);
        Map<Long, String> names = nameResolverService.resolveUserFullNames(studentUserIds);
        List<DailyAttendanceStartCandidatesResponse.DailyStartCandidate> items = studentUserIds.stream()
                .map(studentUserId -> DailyAttendanceStartCandidatesResponse.DailyStartCandidate.builder()
                        .studentUserId(studentUserId)
                        .displayName(names.get(studentUserId))
                        .record(records.get(studentUserId))
                        .build())
                .toList();
        return DailyAttendanceStartCandidatesResponse.builder()
                .items(items)
                .total(memberPage.getTotalElements())
                .page(page)
                .size(size)
                .build();
    }

    /** 日次出欠を個別修正する。認可（AC-13）: 日次登録権（R）。 */
    public DailyAttendanceResponse updateDailyRecord(
            Long teamId, Long recordId, DailyAttendanceUpdateRequest request, Long operatorUserId) {
        policy.checkCanRecordDaily(operatorUserId, teamId);
        return dailyAttendanceService.updateDailyRecord(teamId, recordId, request, operatorUserId);
    }

    /** 認可後・業務TX前に、レプリカへ逃がさず所有ドメインの現在の削除状態を確かめる。 */
    private void requireLiveTeam(Long teamId) {
        if (teamLifecycleQuery.readCommittedState(teamId).filter(state -> !state.deleted()).isEmpty()) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }
}
