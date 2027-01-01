package com.mannschaft.app.shift.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.MembersOnlyTeamQuery;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.shift.ShiftErrorCode;
import com.mannschaft.app.shift.entity.MemberWorkConstraintEntity;
import com.mannschaft.app.shift.ShiftMapper;
import com.mannschaft.app.shift.repository.MemberAvailabilityDefaultRepository;
import com.mannschaft.app.shift.repository.MemberWorkConstraintRepository;
import com.mannschaft.app.team.service.TeamShiftSettingsService;
import com.mannschaft.app.auth.service.UserStatusLookupService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CMP-261124-0159 PR-W5: シフト（shift パッケージ）の親チーム上限（AC-0159-25 への寄与・AC-0159-94）の単体試験。
 *
 * <p>各クラスを実物の {@link ShiftManageAccessGate} ＋ {@link ScopeContentAccessGate} で組み、下の {@link AccessControlService}
 * だけモックにする。「非公開チーム（上限あり）で、在籍はあるが MEMBER 未満の人（是正前データのサポーター）」は
 * 既存の認可判定（在籍・本人・管理者）を満たしても通らず、部外者と同一の応答になる。公開チーム（上限なし）では従来と同一。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("CMP-261124-0159 PR-W5 shift の親チーム上限（単体）")
class ShiftW5ScopeContentCapTest {

    private static final Long TEAM_ID = 1L;
    private static final Long USER_ID = 10L;
    private static final Long TARGET_ID = 20L;

    @Mock private AccessControlService accessControlService;
    @Mock private TeamShiftSettingsService teamShiftSettingsService;

    /** 非公開チーム（上限あり）。 */
    private ShiftManageAccessGate cappedGate;
    /** 公開側のチーム（上限なし）。 */
    private ShiftManageAccessGate publicGate;

    @BeforeEach
    void setUp() {
        MembersOnlyTeamQuery membersOnly = Set::copyOf;
        MembersOnlyTeamQuery none = teamIds -> Set.of();
        cappedGate = new ShiftManageAccessGate(accessControlService, teamShiftSettingsService,
                new ScopeContentAccessGate(accessControlService, membersOnly));
        publicGate = new ShiftManageAccessGate(accessControlService, teamShiftSettingsService,
                new ScopeContentAccessGate(accessControlService, none));
    }

    /** 在籍はあるが正式メンバー未満（是正前データの在籍サポーター）にする。 */
    private void givenEnrolledSupporter(Long userId) {
        when(accessControlService.isMember(userId, TEAM_ID, "TEAM")).thenReturn(true);
        when(accessControlService.isSupporter(userId, TEAM_ID, "TEAM")).thenReturn(true);
        when(accessControlService.isRegularMemberOrAbove(userId, TEAM_ID, "TEAM")).thenReturn(false);
    }

    /** 正式メンバー（SUPPORTER でない一般メンバー）にする。 */
    private void givenRegularMember(Long userId) {
        when(accessControlService.isMember(userId, TEAM_ID, "TEAM")).thenReturn(true);
        when(accessControlService.isSupporter(userId, TEAM_ID, "TEAM")).thenReturn(false);
        when(accessControlService.isRegularMemberOrAbove(userId, TEAM_ID, "TEAM")).thenReturn(true);
    }

    /** 在籍を失って user_roles に ADMIN だけ残った人にする。 */
    private void givenRoleOnlyAdmin(Long userId) {
        when(accessControlService.isMember(userId, TEAM_ID, "TEAM")).thenReturn(false);
        when(accessControlService.isAdminOrAbove(userId, TEAM_ID, "TEAM")).thenReturn(true);
        when(accessControlService.hasAdminOrPermissionInScope(userId, TEAM_ID, "TEAM", "MANAGE_SHIFTS"))
                .thenReturn(true);
    }

    private static void assertForbidden(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getErrorCode())
                        .isEqualTo(CommonErrorCode.COMMON_002));
    }

    @Nested
    @DisplayName("MemberWorkConstraintService（R-shift-1・R-shift-2）")
    class WorkConstraint {

        @Mock private MemberWorkConstraintRepository constraintRepository;
        @Mock private ShiftMapper shiftMapper;

        private MemberWorkConstraintService service(ShiftManageAccessGate gate) {
            return new MemberWorkConstraintService(constraintRepository, null, shiftMapper, gate);
        }

        @Test
        @DisplayName("チームデフォルト: 非公開チームの在籍サポーターは部外者と同一の 403、公開チームでは従来どおり読める")
        void チームデフォルト() {
            givenEnrolledSupporter(USER_ID);
            MemberWorkConstraintEntity entity = MemberWorkConstraintEntity.builder().teamId(TEAM_ID).build();
            when(constraintRepository.findTeamDefault(TEAM_ID)).thenReturn(Optional.of(entity));

            assertForbidden(() -> service(cappedGate).getTeamDefault(TEAM_ID, USER_ID));
            verify(constraintRepository, never()).findTeamDefault(anyLong());

            assertThatCode(() -> service(publicGate).getTeamDefault(TEAM_ID, USER_ID)).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("個別制約: 本人でも非公開チームの在籍サポーターは 403、正式メンバーの本人は読める")
        void 個別制約の本人経路() {
            givenEnrolledSupporter(USER_ID);
            assertForbidden(() -> service(cappedGate).getConstraint(TEAM_ID, USER_ID, USER_ID));
            verify(constraintRepository, never()).findByUserIdAndTeamId(anyLong(), anyLong());

            givenRegularMember(USER_ID);
            MemberWorkConstraintEntity entity = MemberWorkConstraintEntity.builder().teamId(TEAM_ID).build();
            when(constraintRepository.findByUserIdAndTeamId(USER_ID, TEAM_ID)).thenReturn(Optional.of(entity));
            assertThatCode(() -> service(cappedGate).getConstraint(TEAM_ID, USER_ID, USER_ID))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("在籍を失って ADMIN ロールだけ残った人は、非公開でも公開でも他人の制約を読めない（従来から拒否・変わらない）")
        void ロールだけ残った管理者() {
            givenRoleOnlyAdmin(USER_ID);
            assertThatThrownBy(() -> service(cappedGate).getConstraint(TEAM_ID, TARGET_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(e -> assertThat(((BusinessException) e).getErrorCode())
                            .isEqualTo(ShiftErrorCode.WORK_CONSTRAINT_FORBIDDEN));
            assertThatThrownBy(() -> service(publicGate).getConstraint(TEAM_ID, TARGET_ID, USER_ID))
                    .isInstanceOf(BusinessException.class);
        }
    }

    @Nested
    @DisplayName("ShiftPositionFacade（ポジション一覧）")
    class Position {

        @Mock private ShiftPositionService positionService;

        @Test
        @DisplayName("非公開チームの在籍サポーターは 403・一覧を読まない。正式メンバーは読める。公開チームのサポーターは従来どおり 403（SUPPORTER 不可）")
        void 一覧() {
            givenEnrolledSupporter(USER_ID);
            assertForbidden(() -> new ShiftPositionFacade(null, null, positionService, cappedGate, accessControlService)
                    .listPositions(TEAM_ID, USER_ID));
            verify(positionService, never()).listPositions(anyLong());

            givenRegularMember(TARGET_ID);
            when(positionService.listPositions(TEAM_ID)).thenReturn(List.of());
            assertThat(new ShiftPositionFacade(null, null, positionService, cappedGate, accessControlService)
                    .listPositions(TEAM_ID, TARGET_ID)).isEmpty();
        }
    }

    @Nested
    @DisplayName("ShiftScheduleFacade（スケジュール一覧）")
    class Schedule {

        @Mock private ShiftScheduleService scheduleService;
        @Mock private ShiftPreferenceReminderBatchService reminderService;
        @Mock private com.mannschaft.app.team.service.TeamService teamService;
        @Mock private ShiftPublicationBudgetContextPort budgetPort;
        @Mock private com.mannschaft.app.todo.service.ShiftScheduleTodoArchiveService todoArchiveService;

        private ShiftScheduleFacade facade(ShiftManageAccessGate gate) {
            return new ShiftScheduleFacade(scheduleService, reminderService, gate, accessControlService,
                    null, null, budgetPort, todoArchiveService);
        }

        @Test
        @DisplayName("非公開チームの在籍サポーターは 403・一覧を読まない。正式メンバーは公開済みのみ読める")
        void 一覧() {
            givenEnrolledSupporter(USER_ID);
            assertForbidden(() -> facade(cappedGate).listSchedules(TEAM_ID, null, null, USER_ID));
            verify(scheduleService, never()).listSchedules(anyLong(), org.mockito.ArgumentMatchers.anyBoolean());

            givenRegularMember(TARGET_ID);
            when(scheduleService.listSchedules(TEAM_ID, false)).thenReturn(List.of());
            assertThat(facade(cappedGate).listSchedules(TEAM_ID, null, null, TARGET_ID)).isEmpty();
        }
    }

    @Nested
    @DisplayName("ShiftHourlyRateAuthorizer（時給。既存判定と AND）")
    class HourlyRate {

        @Test
        @DisplayName("本人の時給: 非公開チームの在籍サポーターは 403。正式メンバーの本人は通る")
        void 本人() {
            ShiftHourlyRateAuthorizer authorizer = new ShiftHourlyRateAuthorizer(cappedGate,
                    new ScopeContentAccessGate(accessControlService, Set::copyOf));
            givenEnrolledSupporter(USER_ID);
            assertForbidden(() -> authorizer.checkHourlyRateAccess(USER_ID, USER_ID, TEAM_ID));

            givenRegularMember(TARGET_ID);
            assertThatCode(() -> authorizer.checkHourlyRateAccess(TARGET_ID, TARGET_ID, TEAM_ID))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("他人の時給: 管理者でも、対象が非公開チームの MEMBER 未満なら 403（既存の管理者判定に対象側の上限を AND）")
        void 他人_対象側の上限() {
            ShiftHourlyRateAuthorizer authorizer = new ShiftHourlyRateAuthorizer(cappedGate,
                    new ScopeContentAccessGate(accessControlService, Set::copyOf));
            givenRegularMember(USER_ID);
            when(accessControlService.isAdminOrAbove(USER_ID, TEAM_ID, "TEAM")).thenReturn(true);
            when(accessControlService.hasAdminOrPermissionInScope(USER_ID, TEAM_ID, "TEAM", "MANAGE_SHIFTS"))
                    .thenReturn(true);
            givenEnrolledSupporter(TARGET_ID);
            assertForbidden(() -> authorizer.checkHourlyRateAccess(USER_ID, TARGET_ID, TEAM_ID));

            givenRegularMember(TARGET_ID);
            assertThatCode(() -> authorizer.checkHourlyRateAccess(USER_ID, TARGET_ID, TEAM_ID))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("在籍を失って ADMIN ロールだけ残った人は、他人の時給を読めない")
        void ロールだけ残った管理者() {
            ShiftHourlyRateAuthorizer authorizer = new ShiftHourlyRateAuthorizer(cappedGate,
                    new ScopeContentAccessGate(accessControlService, Set::copyOf));
            givenRoleOnlyAdmin(USER_ID);
            givenRegularMember(TARGET_ID);
            assertForbidden(() -> authorizer.checkHourlyRateAccess(USER_ID, TARGET_ID, TEAM_ID));
        }
    }

    @Nested
    @DisplayName("ShiftChangeRequestFacade（依頼者本人経路。AC-0159-94）")
    class ChangeRequest {

        private static final Long REQUEST_ID = 500L;
        private static final Long SCHEDULE_ID = 70L;

        @Mock private ShiftChangeRequestService changeRequestService;
        @Mock private NameResolverService nameResolverService;

        private ShiftChangeRequestFacade facade(ShiftManageAccessGate gate) {
            when(changeRequestService.resolveHead(REQUEST_ID))
                    .thenReturn(new ShiftChangeRequestService.ChangeRequestHead(USER_ID, SCHEDULE_ID));
            when(changeRequestService.resolveScheduleScope(SCHEDULE_ID)).thenReturn(new ShiftScheduleScope(
                    SCHEDULE_ID, TEAM_ID, com.mannschaft.app.shift.ShiftScheduleStatus.COLLECTING, false));
            when(changeRequestService.resolveAuthzTeamId(SCHEDULE_ID)).thenReturn(Optional.of(TEAM_ID));
            return new ShiftChangeRequestFacade(changeRequestService, gate, nameResolverService);
        }

        @Test
        @DisplayName("詳細: 上限を越える依頼者本人（非公開チームの在籍サポーター）は本人として通らず、不在と同一の 404")
        void 詳細は不在と同一応答() {
            givenEnrolledSupporter(USER_ID);
            ShiftChangeRequestFacade facade = facade(cappedGate);
            assertThatThrownBy(() -> facade.get(REQUEST_ID, USER_ID)).isInstanceOf(BusinessException.class)
                    .satisfies(e -> assertThat(((BusinessException) e).getErrorCode())
                            .isEqualTo(ShiftErrorCode.CHANGE_REQUEST_NOT_FOUND));
            verify(changeRequestService, never()).get(anyLong(), anyLong());
        }

        @Test
        @DisplayName("取下げ: 上限を越える依頼者本人は取り下げられず不在と同一応答。正式メンバーの本人・公開チームの本人は従来どおり取り下げられる")
        void 取下げ() {
            givenEnrolledSupporter(USER_ID);
            ShiftChangeRequestFacade capped = facade(cappedGate);
            assertThatThrownBy(() -> capped.withdraw(REQUEST_ID, USER_ID)).isInstanceOf(BusinessException.class)
                    .satisfies(e -> assertThat(((BusinessException) e).getErrorCode())
                            .isEqualTo(ShiftErrorCode.CHANGE_REQUEST_NOT_FOUND));
            verify(changeRequestService, never()).withdraw(anyLong(), anyLong());

            // 公開チーム（上限なし）では在籍サポーターの本人も従来どおり
            facade(publicGate).withdraw(REQUEST_ID, USER_ID);
            verify(changeRequestService).withdraw(REQUEST_ID, USER_ID);
        }

        @Test
        @DisplayName("取下げ: 在籍を失って ADMIN ロールだけ残った依頼者本人は、非公開チームでは本人として通らない")
        void 取下げ_ロールだけ残った本人() {
            givenRoleOnlyAdmin(USER_ID);
            ShiftChangeRequestFacade capped = facade(cappedGate);
            // 残存ロールで所属者扱いにならず、実在する依頼でも 403 ACCESS_DENIED ではなく不在と同一の 404
            assertThatThrownBy(() -> capped.withdraw(REQUEST_ID, USER_ID)).isInstanceOf(BusinessException.class)
                    .satisfies(e -> assertThat(((BusinessException) e).getErrorCode())
                            .isEqualTo(ShiftErrorCode.CHANGE_REQUEST_NOT_FOUND));
            verify(changeRequestService, never()).withdraw(anyLong(), anyLong());
        }

        @Test
        @DisplayName("親スケジュールが論理削除済みでも、上限を越える本人は本人として通らない（認可用のチームは削除済みの親から解決）")
        void 親が論理削除済み() {
            givenEnrolledSupporter(USER_ID);
            ShiftChangeRequestFacade capped = facade(cappedGate);
            when(changeRequestService.resolveScheduleScope(SCHEDULE_ID))
                    .thenThrow(new BusinessException(ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND));
            assertThatThrownBy(() -> capped.get(REQUEST_ID, USER_ID)).isInstanceOf(BusinessException.class)
                    .satisfies(e -> assertThat(((BusinessException) e).getErrorCode())
                            .isEqualTo(ShiftErrorCode.CHANGE_REQUEST_NOT_FOUND));
            assertThatThrownBy(() -> capped.withdraw(REQUEST_ID, USER_ID)).isInstanceOf(BusinessException.class)
                    .satisfies(e -> assertThat(((BusinessException) e).getErrorCode())
                            .isEqualTo(ShiftErrorCode.CHANGE_REQUEST_NOT_FOUND));
            verify(changeRequestService, never()).withdraw(anyLong(), anyLong());
        }
    }

    @Nested
    @DisplayName("ShiftSwapFacade（交代リクエスト。本人キャンセル。実サービスを通す）")
    class Swap {

        private static final Long SWAP_ID = 400L;
        private static final Long SLOT_ID = 200L;

        @Mock private com.mannschaft.app.shift.repository.ShiftSwapRequestRepository swapRepository;
        @Mock private com.mannschaft.app.shift.repository.ShiftSlotRepository slotRepository;
        @Mock private com.mannschaft.app.shift.repository.ShiftScheduleRepository scheduleRepository;
        @Mock private ShiftMapper shiftMapper;
        @Mock private jakarta.persistence.EntityManager entityManager;
        @Mock private ShiftSlotService slotService;
        @Mock private UserStatusLookupService userStatusLookupService;

        private ShiftSwapFacade facade(ShiftManageAccessGate gate) {
            var lifecycleLock = org.mockito.Mockito.mock(
                    com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.class);
            ShiftSwapService service = new ShiftSwapService(swapRepository, slotRepository, scheduleRepository,
                    shiftMapper, new com.fasterxml.jackson.databind.ObjectMapper(), entityManager, slotService, lifecycleLock);
            return new ShiftSwapFacade(service, gate, accessControlService, userStatusLookupService,
                    org.mockito.Mockito.mock(com.mannschaft.app.common.NameResolverService.class), lifecycleLock,
                    org.mockito.Mockito.mock(com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery.class));
        }

        private void givenOwnSwap() {
            com.mannschaft.app.shift.entity.ShiftSwapRequestEntity swap =
                    com.mannschaft.app.shift.entity.ShiftSwapRequestEntity.builder()
                            .slotId(SLOT_ID).requesterId(USER_ID).build();
            when(swapRepository.findById(SWAP_ID)).thenReturn(Optional.of(swap));
            when(scheduleRepository.findTeamIdBySlotIdIncludingDeleted(SLOT_ID)).thenReturn(Optional.of(TEAM_ID));
        }

        @Test
        @DisplayName("申請者本人のキャンセル: 上限を越える本人は不在と同一の 404（実サービスが本人にもチームを解決する）。取消の書き込みは走らない")
        void 上限を越える本人() {
            givenOwnSwap();
            givenEnrolledSupporter(USER_ID);
            ShiftSwapFacade capped = facade(cappedGate);
            assertThatThrownBy(() -> capped.cancelSwapRequest(SWAP_ID, USER_ID)).isInstanceOf(BusinessException.class)
                    .satisfies(e -> assertThat(((BusinessException) e).getErrorCode())
                            .isEqualTo(ShiftErrorCode.SWAP_REQUEST_NOT_FOUND));
            verify(swapRepository, never()).save(any());
        }

        @Test
        @DisplayName("申請者本人のキャンセル: 在籍を失って ADMIN ロールだけ残った本人も、非公開チームでは不在と同一の 404")
        void ロールだけ残った本人() {
            givenOwnSwap();
            givenRoleOnlyAdmin(USER_ID);
            ShiftSwapFacade capped = facade(cappedGate);
            assertThatThrownBy(() -> capped.cancelSwapRequest(SWAP_ID, USER_ID)).isInstanceOf(BusinessException.class)
                    .satisfies(e -> assertThat(((BusinessException) e).getErrorCode())
                            .isEqualTo(ShiftErrorCode.SWAP_REQUEST_NOT_FOUND));
        }
    }

    @Nested
    @DisplayName("ShiftAvailabilityService（デフォルト勤務可能時間）")
    class Availability {

        @Mock private MemberAvailabilityDefaultRepository availabilityRepository;
        @Mock private ShiftMapper shiftMapper;
        @Mock private NameResolverService nameResolverService;

        @Test
        @DisplayName("非公開チームの在籍サポーターは 403・読まない。正式メンバーは読める")
        void 読み取り() {
            when(nameResolverService.resolveTeamNames(Set.of(TEAM_ID))).thenReturn(Map.of(TEAM_ID, "チーム"));
            ShiftAvailabilityService service = new ShiftAvailabilityService(availabilityRepository, shiftMapper,
                    accessControlService, cappedGate, nameResolverService);
            givenEnrolledSupporter(USER_ID);
            assertForbidden(() -> service.getAvailabilityDefaults(USER_ID, TEAM_ID));
            verify(availabilityRepository, never())
                    .findByUserIdAndTeamIdOrderByDayOfWeekAscStartTimeAsc(anyLong(), anyLong());

            givenRegularMember(TARGET_ID);
            assertThatCode(() -> service.getAvailabilityDefaults(TARGET_ID, TEAM_ID)).doesNotThrowAnyException();
        }
    }
}
