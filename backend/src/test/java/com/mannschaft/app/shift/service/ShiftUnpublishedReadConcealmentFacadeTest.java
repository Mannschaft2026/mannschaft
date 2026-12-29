package com.mannschaft.app.shift.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.shift.ChangeRequestType;
import com.mannschaft.app.shift.ShiftErrorCode;
import com.mannschaft.app.shift.ShiftScheduleStatus;
import com.mannschaft.app.shift.dto.CreateChangeRequestRequest;
import com.mannschaft.app.team.dto.DeputyShiftViewToggles;
import com.mannschaft.app.team.service.TeamShiftSettingsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

/**
 * CMP-260905-1630: 未公開シフト表の参照系の存在秘匿（{@link ShiftManageAccessGate#concealHiddenFromNonViewer}）と、
 * それを使う Facade の単体テスト。
 *
 * <p>DB の NOT NULL 制約の外にある status=null の fail-closed、scope の解決が 1 回であること（M2）、
 * 拒否時に tx 本体へ入らないことを固定する。HTTP 境界の応答（本文・Content-Type の一致）は
 * {@code ShiftUnpublishedReadConcealmentContractIT} が実 DB で固定する。Gate は実物を {@link AccessControlService} の
 * モックの上に組む。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("CMP-260905-1630: 未公開シフト表の参照系の存在秘匿 単体テスト")
class ShiftUnpublishedReadConcealmentFacadeTest {

    private static final Long TEAM_ID = 1L;
    private static final Long SCHEDULE_ID = 100L;
    private static final Long USER_ID = 10L;
    private static final String TEAM = "TEAM";

    @Mock private AccessControlService accessControlService;
    @Mock private TeamShiftSettingsService teamShiftSettingsService;

    private ShiftManageAccessGate gate;

    @BeforeEach
    void setUpGate() {
        gate = new ShiftManageAccessGate(accessControlService, teamShiftSettingsService,
                new ScopeContentAccessGate(accessControlService, teamIds -> Set.of()));
        given(teamShiftSettingsService.findDeputyViewToggles(TEAM_ID)).willReturn(DeputyShiftViewToggles.OFF);
        // CMP-261224-1608: 1 回の読み取りでまとめて返す API（交代の承諾・承認/却下・取消の判定が使う）は、各テストが与える
        // 個別の判定（isMember・isSupporter・isAdminOrAbove・isAdmin・hasAdminOrPermissionInScope）から、本番の実装
        // （DefaultAccessControlService）と同じ対応で導く。テストごとの事実の与え方は変えない。
        given(accessControlService.resolveScopeManagerRole(any(), any(), any(), any())).willAnswer(inv -> {
            Long userId = inv.getArgument(0);
            Long scopeId = inv.getArgument(1);
            String scopeType = inv.getArgument(2);
            if (!accessControlService.isAdminOrAbove(userId, scopeId, scopeType)) {
                return AccessControlService.ScopeManagerRole.NONE;
            }
            if (accessControlService.isAdmin(userId, scopeId, scopeType)) {
                return AccessControlService.ScopeManagerRole.ADMIN;
            }
            return accessControlService.hasAdminOrPermissionInScope(userId, scopeId, scopeType, inv.getArgument(3))
                    ? AccessControlService.ScopeManagerRole.PERMITTED_DEPUTY
                    : AccessControlService.ScopeManagerRole.UNPERMITTED_DEPUTY;
        });
        given(accessControlService.findActiveMembershipRoleKinds(any(), any(), any())).willAnswer(inv -> {
            Long userId = inv.getArgument(0);
            Long scopeId = inv.getArgument(1);
            String scopeType = inv.getArgument(2);
            if (!accessControlService.isMember(userId, scopeId, scopeType)) {
                return Set.of();
            }
            return accessControlService.isSupporter(userId, scopeId, scopeType) ? Set.of("SUPPORTER") : Set.of("MEMBER");
        });
    }

    static Stream<ShiftScheduleScope> hiddenScopes() {
        return Stream.of(
                scope(ShiftScheduleStatus.DRAFT, false),
                scope(ShiftScheduleStatus.ARCHIVED, false),
                scope(null, false),
                scope(null, true));
    }

    static Stream<ShiftScheduleScope> visibleScopes() {
        return Stream.of(
                scope(ShiftScheduleStatus.COLLECTING, false),
                scope(ShiftScheduleStatus.ADJUSTING, false),
                scope(ShiftScheduleStatus.PUBLISHED, true),
                scope(ShiftScheduleStatus.ARCHIVED, true));
    }

    static Stream<ShiftScheduleScope> allScopes() {
        return Stream.concat(hiddenScopes(), visibleScopes());
    }

    /** CMP-261224-1608: 閲覧できない申請者以外の主体 × 全公開状態。 */
    static Stream<org.junit.jupiter.params.provider.Arguments> nonViewerCases() {
        return Stream.of("MEMBER", "SUPPORTER", "USER_ROLES_ONLY_ADMIN", "DEPUTY_WITHOUT_TOGGLE_OFF")
                .flatMap(subject -> allScopes().map(scope -> org.junit.jupiter.params.provider.Arguments.of(subject, scope)));
    }

    private static ShiftScheduleScope scope(ShiftScheduleStatus status, boolean hasPublishedAt) {
        return new ShiftScheduleScope(SCHEDULE_ID, TEAM_ID, status, hasPublishedAt);
    }

    private void givenMember() {
        given(accessControlService.isMember(USER_ID, TEAM_ID, TEAM)).willReturn(true);
    }

    private void givenSupporter() {
        givenMember();
        given(accessControlService.isSupporter(USER_ID, TEAM_ID, TEAM)).willReturn(true);
    }

    private static void assertCode(Throwable thrown, ErrorCode expected) {
        assertThat(thrown).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) thrown).getErrorCode()).isEqualTo(expected);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 共通の入口（Gate）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("ShiftManageAccessGate#concealHiddenFromNonViewer")
    class Helper {

        @ParameterizedTest
        @MethodSource("com.mannschaft.app.shift.service.ShiftUnpublishedReadConcealmentFacadeTest#visibleScopes")
        @DisplayName("公開側（COLLECTING・ADJUSTING・PUBLISHED・公開済み ARCHIVED）は何もせず、認可の読み取りもしない")
        void 公開側は何もしない(ShiftScheduleScope scope) {
            assertThatCode(() -> gate.concealHiddenFromNonViewer(USER_ID, scope, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND))
                    .doesNotThrowAnyException();
            verifyNoInteractions(accessControlService, teamShiftSettingsService);
        }

        @ParameterizedTest
        @MethodSource("com.mannschaft.app.shift.service.ShiftUnpublishedReadConcealmentFacadeTest#hiddenScopes")
        @DisplayName("未公開（status=null を含む）は在籍する一般メンバーに指定の不在コード")
        void 未公開は一般メンバーに不在コード(ShiftScheduleScope scope) {
            givenMember();
            assertCode(catchThrowable(() -> gate.concealHiddenFromNonViewer(USER_ID, scope,
                    ShiftErrorCode.CHANGE_REQUEST_NOT_FOUND)), ShiftErrorCode.CHANGE_REQUEST_NOT_FOUND);
        }

        @Test
        @DisplayName("越境（在籍もロールも無い）は不在コード、在籍の無い user_roles のみの管理者は所属者向けの 403")
        void 越境と在籍の無い管理者() {
            assertCode(catchThrowable(() -> gate.concealHiddenFromNonViewer(USER_ID,
                    scope(ShiftScheduleStatus.DRAFT, false), ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND)),
                    ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);

            given(accessControlService.isAdminOrAbove(USER_ID, TEAM_ID, TEAM)).willReturn(true);
            assertCode(catchThrowable(() -> gate.concealHiddenFromNonViewer(USER_ID,
                    scope(ShiftScheduleStatus.DRAFT, false), ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND)),
                    CommonErrorCode.COMMON_002);
        }

        @Test
        @DisplayName("SUPPORTER は既定では通す（呼び出し側の状態に依らない 403 に任せる）。false を渡すと不在コード")
        void SUPPORTERの扱い() {
            givenSupporter();
            ShiftScheduleScope draft = scope(ShiftScheduleStatus.DRAFT, false);
            assertThatCode(() -> gate.concealHiddenFromNonViewer(USER_ID, draft, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND))
                    .doesNotThrowAnyException();
            assertCode(catchThrowable(() -> gate.concealHiddenFromNonViewer(USER_ID, draft,
                    ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND, false)), ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
        }

        @Test
        @DisplayName("伏せる条件は canManage ではなく canView: MANAGE_SHIFTS 無しの DEPUTY は切替 OFF で不在コード、ON なら通す")
        void 伏せる条件はcanView() {
            givenMember();
            given(accessControlService.isAdminOrAbove(USER_ID, TEAM_ID, TEAM)).willReturn(true);
            ShiftScheduleScope draft = scope(ShiftScheduleStatus.DRAFT, false);
            assertCode(catchThrowable(() -> gate.concealHiddenFromNonViewer(USER_ID, draft,
                    ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND)), ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);

            given(teamShiftSettingsService.findDeputyViewToggles(TEAM_ID))
                    .willReturn(new DeputyShiftViewToggles(true, false));
            assertThatCode(() -> gate.concealHiddenFromNonViewer(USER_ID, draft, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND))
                    .doesNotThrowAnyException();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 評価済みの閲覧権限を後段で再評価しない（canView の二重評価の解消）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("秘匿ゲートの評価結果（ViewAccess）を後段へ渡すと、canView・canManage を再評価しない")
    class PriorViewAccess {

        private final ShiftScheduleScope draft = scope(ShiftScheduleStatus.DRAFT, false);

        private void givenDeputy() {
            givenMember();
            given(accessControlService.isAdminOrAbove(USER_ID, TEAM_ID, TEAM)).willReturn(true);
        }

        @Test
        @DisplayName("管理者: 秘匿ゲートは MANAGER を返し、後段の閲覧・管理の認可は認可の読み取りを 1 本も足さない")
        void 管理者は再評価しない() {
            givenDeputy();
            given(accessControlService.hasAdminOrPermissionInScope(USER_ID, TEAM_ID, TEAM,
                    ShiftManageAccessGate.MANAGE_SHIFTS)).willReturn(true);

            ShiftManageAccessGate.ViewAccess access =
                    gate.concealHiddenFromNonViewer(USER_ID, draft, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
            assertThat(access).isEqualTo(ShiftManageAccessGate.ViewAccess.MANAGER);
            clearInvocations(accessControlService, teamShiftSettingsService);

            gate.requireViewOrConceal(USER_ID, TEAM_ID, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND, access);
            gate.requireManageOrConceal(USER_ID, TEAM_ID, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND, access);
            assertThat(gate.canView(USER_ID, TEAM_ID, access)).isTrue();
            verifyNoInteractions(accessControlService, teamShiftSettingsService);
        }

        @Test
        @DisplayName("閲覧切替 ON の DEPUTY: VIEWER。閲覧は再評価なしで通し、管理は所属者向けの 403")
        void 閲覧だけのDEPUTY() {
            givenDeputy();
            given(teamShiftSettingsService.findDeputyViewToggles(TEAM_ID))
                    .willReturn(new DeputyShiftViewToggles(true, false));

            ShiftManageAccessGate.ViewAccess access =
                    gate.concealHiddenFromNonViewer(USER_ID, draft, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
            assertThat(access).isEqualTo(ShiftManageAccessGate.ViewAccess.VIEWER);
            clearInvocations(accessControlService, teamShiftSettingsService);

            gate.requireViewOrConceal(USER_ID, TEAM_ID, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND, access);
            assertCode(catchThrowable(() -> gate.requireManageOrConceal(USER_ID, TEAM_ID,
                    ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND, access)), CommonErrorCode.COMMON_002);
            // 拒否の作り分け（所属判定）以外の認可判定は撃たない。
            verify(accessControlService, never()).isAdminOrAbove(any(), any(), any());
            verify(accessControlService, never()).hasAdminOrPermissionInScope(any(), any(), any(), any());
            verifyNoInteractions(teamShiftSettingsService);
        }

        @Test
        @DisplayName("SUPPORTER（既定で通す）: NON_VIEWER。後段の閲覧認可は再評価せず所属者向けの 403")
        void SUPPORTERは再評価せず403() {
            givenSupporter();

            ShiftManageAccessGate.ViewAccess access =
                    gate.concealHiddenFromNonViewer(USER_ID, draft, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
            assertThat(access).isEqualTo(ShiftManageAccessGate.ViewAccess.NON_VIEWER);
            clearInvocations(accessControlService, teamShiftSettingsService);

            assertCode(catchThrowable(() -> gate.requireViewOrConceal(USER_ID, TEAM_ID,
                    ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND, access)), CommonErrorCode.COMMON_002);
            assertThat(gate.canView(USER_ID, TEAM_ID, access)).isFalse();
            verify(accessControlService, never()).isAdminOrAbove(any(), any(), any());
        }

        @Test
        @DisplayName("SUPPORTER（NON_VIEWER）の後に MEMBER へ昇格しても、後段の在籍の判定は所属を読み直さず判定時点の 403 で確定する（Codex P2）")
        void NON_VIEWERは昇格後も在籍の判定で再判定しない() {
            givenSupporter();

            ShiftManageAccessGate.ViewAccess access =
                    gate.concealHiddenFromNonViewer(USER_ID, draft, ShiftErrorCode.SHIFT_SLOT_NOT_FOUND);
            assertThat(access).isEqualTo(ShiftManageAccessGate.ViewAccess.NON_VIEWER);
            // 判定の後に SUPPORTER → MEMBER の昇格が commit された状態（読み直せば在籍・非 SUPPORTER として通ってしまう）。
            given(accessControlService.isSupporter(USER_ID, TEAM_ID, TEAM)).willReturn(false);
            clearInvocations(accessControlService, teamShiftSettingsService);

            for (boolean excludeSupporter : List.of(true, false)) {
                assertCode(catchThrowable(() -> gate.requireMemberOrConceal(USER_ID, TEAM_ID,
                        ShiftErrorCode.SHIFT_SLOT_NOT_FOUND, excludeSupporter, access)), CommonErrorCode.COMMON_002);
            }
            verifyNoInteractions(accessControlService, teamShiftSettingsService);
        }

        @ParameterizedTest
        @MethodSource("com.mannschaft.app.shift.service.ShiftUnpublishedReadConcealmentFacadeTest#visibleScopes")
        @DisplayName("公開側は UNCHECKED を返し、後段は従来どおり評価する（一般メンバーは 403）")
        void 公開側は後段で評価する(ShiftScheduleScope visible) {
            givenMember();
            ShiftManageAccessGate.ViewAccess access =
                    gate.concealHiddenFromNonViewer(USER_ID, visible, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
            assertThat(access).isEqualTo(ShiftManageAccessGate.ViewAccess.UNCHECKED);

            assertCode(catchThrowable(() -> gate.requireViewOrConceal(USER_ID, TEAM_ID,
                    ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND, access)), CommonErrorCode.COMMON_002);
            verify(accessControlService).isAdminOrAbove(USER_ID, TEAM_ID, TEAM);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 自動割当の履歴一覧
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("ShiftAutoAssignFacade#getAssignmentRuns")
    class AssignmentRuns {

        @Mock private ShiftAutoAssignService autoAssignService;

        @ParameterizedTest
        @MethodSource("com.mannschaft.app.shift.service.ShiftUnpublishedReadConcealmentFacadeTest#hiddenScopes")
        @DisplayName("未公開（null を含む）は一般メンバーに 404 SHIFT_001。scope の解決は 1 回で、履歴を読まない")
        void 未公開は404(ShiftScheduleScope scope) {
            givenMember();
            given(autoAssignService.resolveScheduleScope(SCHEDULE_ID)).willReturn(scope);
            ShiftAutoAssignFacade facade = new ShiftAutoAssignFacade(autoAssignService, gate);

            assertCode(catchThrowable(() -> facade.getAssignmentRuns(SCHEDULE_ID, USER_ID)),
                    ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
            verify(autoAssignService, times(1)).resolveScheduleScope(SCHEDULE_ID);
            verifyNoMoreInteractions(autoAssignService);
        }

        @Test
        @DisplayName("公開側の一般メンバーは従来どおり 403 COMMON_002（scope の解決は 1 回）")
        void 公開側は403() {
            givenMember();
            given(autoAssignService.resolveScheduleScope(SCHEDULE_ID))
                    .willReturn(scope(ShiftScheduleStatus.PUBLISHED, true));
            ShiftAutoAssignFacade facade = new ShiftAutoAssignFacade(autoAssignService, gate);

            assertCode(catchThrowable(() -> facade.getAssignmentRuns(SCHEDULE_ID, USER_ID)), CommonErrorCode.COMMON_002);
            verify(autoAssignService, times(1)).resolveScheduleScope(SCHEDULE_ID);
            verifyNoMoreInteractions(autoAssignService);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 変更依頼の一覧・作成
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("ShiftChangeRequestFacade#list / #create")
    class ChangeRequests {

        @Mock private ShiftChangeRequestService changeRequestService;
        @Mock private NameResolverService nameResolverService;

        private ShiftChangeRequestFacade facade() {
            return new ShiftChangeRequestFacade(changeRequestService, gate, nameResolverService);
        }

        @ParameterizedTest
        @MethodSource("com.mannschaft.app.shift.service.ShiftUnpublishedReadConcealmentFacadeTest#hiddenScopes")
        @DisplayName("未公開（null を含む）は一般メンバー・SUPPORTER とも一覧 404 SHIFT_001。scope の解決は 1 回で、依頼を読まない")
        void 未公開の一覧は404(ShiftScheduleScope scope) {
            given(changeRequestService.resolveScheduleScope(SCHEDULE_ID)).willReturn(scope);
            givenMember();
            assertCode(catchThrowable(() -> facade().list(SCHEDULE_ID, USER_ID)), ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
            givenSupporter();
            assertCode(catchThrowable(() -> facade().list(SCHEDULE_ID, USER_ID)), ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
            verify(changeRequestService, times(2)).resolveScheduleScope(SCHEDULE_ID);
            verifyNoMoreInteractions(changeRequestService);
            verifyNoInteractions(nameResolverService);
        }

        @ParameterizedTest
        @MethodSource("com.mannschaft.app.shift.service.ShiftUnpublishedReadConcealmentFacadeTest#hiddenScopes")
        @DisplayName("未公開（null を含む）への作成は、一般メンバーに 404 SHIFT_001、SUPPORTER に従来の 403。tx 本体に入らない")
        void 未公開への作成(ShiftScheduleScope scope) {
            given(changeRequestService.resolveScheduleScope(SCHEDULE_ID)).willReturn(scope);
            CreateChangeRequestRequest request =
                    new CreateChangeRequestRequest(SCHEDULE_ID, null, ChangeRequestType.PRE_CONFIRM_EDIT, "理由");
            givenMember();
            assertCode(catchThrowable(() -> facade().create(request, USER_ID)), ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
            givenSupporter();
            assertCode(catchThrowable(() -> facade().create(request, USER_ID)), CommonErrorCode.COMMON_002);
            verify(changeRequestService, never()).create(any(), anyLong());
            verify(changeRequestService, times(2)).resolveScheduleScope(SCHEDULE_ID);
        }

        @Test
        @DisplayName("公開側の一般メンバーは従来どおり自分の依頼だけを読む（scope の解決は 1 回）")
        void 公開側の一覧() {
            given(changeRequestService.resolveScheduleScope(SCHEDULE_ID))
                    .willReturn(scope(ShiftScheduleStatus.COLLECTING, false));
            givenMember();
            given(changeRequestService.list(SCHEDULE_ID, USER_ID, false)).willReturn(java.util.List.of());
            assertThat(facade().list(SCHEDULE_ID, USER_ID)).isEmpty();
            verify(changeRequestService, times(1)).resolveScheduleScope(SCHEDULE_ID);
            verify(changeRequestService).list(SCHEDULE_ID, USER_ID, false);
            verifyNoMoreInteractions(changeRequestService);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 交代申請の作成・承諾・承認/却下・取消（CMP-260903-0701）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("ShiftSwapFacade（CMP-260903-0701）")
    class Swaps {

        private static final Long SLOT_ID = 200L;
        private static final Long SWAP_ID = 400L;
        private static final Long REQUESTER_ID = 99L;

        @Mock private ShiftSwapService swapService;
        @Mock private com.mannschaft.app.auth.service.UserStatusLookupService userStatusLookupService;
        @Mock private NameResolverService nameResolverService;

        @Mock private com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService scopeLifecycleLockService;
        @Mock private com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery teamLifecycleQuery;

        private ShiftSwapFacade facade() {
            return new ShiftSwapFacade(swapService, gate, accessControlService, userStatusLookupService,
                    nameResolverService, scopeLifecycleLockService, teamLifecycleQuery);
        }

        private com.mannschaft.app.shift.dto.CreateSwapRequestRequest createRequest() {
            return new com.mannschaft.app.shift.dto.CreateSwapRequestRequest(SLOT_ID, "理由", true, null);
        }

        private ShiftSwapService.SwapScope swapScope(ShiftScheduleScope schedule) {
            // 全体募集（承諾資格は誰にでもある）。未公開の秘匿・SUPPORTER の判定を、指名の有無と切り離して見る。
            return new ShiftSwapService.SwapScope(TEAM_ID, REQUESTER_ID, schedule, true, java.util.List.of());
        }

        @ParameterizedTest
        @MethodSource("com.mannschaft.app.shift.service.ShiftUnpublishedReadConcealmentFacadeTest#hiddenScopes")
        @DisplayName("未公開（status=null を含む）の枠への作成は、一般メンバーに不在の枠と同じ 404 SHIFT_002、SUPPORTER に従来の 403。scope の解決は 1 回で tx 本体に入らない")
        void 未公開の枠への作成(ShiftScheduleScope scope) {
            given(swapService.resolveSlotScope(SLOT_ID)).willReturn(scope);
            givenMember();
            assertCode(catchThrowable(() -> facade().createSwapRequest(createRequest(), USER_ID)),
                    ShiftErrorCode.SHIFT_SLOT_NOT_FOUND);
            verify(swapService, times(1)).resolveSlotScope(SLOT_ID);
            verifyNoMoreInteractions(swapService);
            givenSupporter();
            assertCode(catchThrowable(() -> facade().createSwapRequest(createRequest(), USER_ID)),
                    CommonErrorCode.COMMON_002);
            verify(swapService, never()).createSwapRequest(any(), anyLong());
        }

        @ParameterizedTest
        @MethodSource("com.mannschaft.app.shift.service.ShiftUnpublishedReadConcealmentFacadeTest#visibleScopes")
        @DisplayName("公開側の枠への作成は秘匿せず、scope の解決 1 回のまま tx 本体の作成資格へ委ねる")
        void 公開側の枠への作成(ShiftScheduleScope scope) {
            given(swapService.resolveSlotScope(SLOT_ID)).willReturn(scope);
            givenMember();
            facade().createSwapRequest(createRequest(), USER_ID);
            verify(swapService, times(1)).resolveSlotScope(SLOT_ID);
            verify(swapService).createSwapRequest(any(), org.mockito.ArgumentMatchers.eq(USER_ID));
            verifyNoMoreInteractions(swapService);
        }

        @ParameterizedTest
        @MethodSource("com.mannschaft.app.shift.service.ShiftUnpublishedReadConcealmentFacadeTest#hiddenScopes")
        @DisplayName("未公開（status=null を含む）の枠の依頼は、申請者以外の一般メンバーに承諾・承認/却下・取消とも不在と同じ 404 SHIFT_005。tx 本体に入らない")
        void 未公開の枠の依頼は申請者以外に404(ShiftScheduleScope scope) {
            given(swapService.resolveSwapScope(SWAP_ID)).willReturn(swapScope(scope));
            given(swapService.resolveCancelScope(SWAP_ID, USER_ID)).willReturn(swapScope(scope));
            givenMember();
            assertCode(catchThrowable(() -> facade().acceptSwapRequest(SWAP_ID, USER_ID)),
                    ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
            assertCode(catchThrowable(() -> facade().resolveSwapRequest(SWAP_ID,
                    new com.mannschaft.app.shift.dto.ResolveSwapRequestRequest("REJECT", null), USER_ID)),
                    ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
            assertCode(catchThrowable(() -> facade().cancelSwapRequest(SWAP_ID, USER_ID)),
                    ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
            verify(swapService, times(2)).resolveSwapScope(SWAP_ID);
            verify(swapService).resolveCancelScope(SWAP_ID, USER_ID);
            verifyNoMoreInteractions(swapService);
        }

        /** CMP-261223-1753: 指名されていない SPECIFIC の依頼の scope（宛先に USER_ID を含まない）。 */
        private ShiftSwapService.SwapScope notDesignatedSwapScope(ShiftScheduleScope schedule) {
            return new ShiftSwapService.SwapScope(TEAM_ID, REQUESTER_ID, schedule, false,
                    java.util.List.of(REQUESTER_ID + 1));
        }

        @ParameterizedTest
        @MethodSource("com.mannschaft.app.shift.service.ShiftUnpublishedReadConcealmentFacadeTest#allScopes")
        @DisplayName("CMP-261224-1608（Q3 是）: SUPPORTER の承諾は、指名・全体募集の有無と公開状態に依らず不在の依頼と同じ SHIFT_005（閲覧できない人の拒否。承諾の成功条件は変えない）。tx 本体に入らない")
        void SUPPORTERの承諾は不在と同じ(ShiftScheduleScope scope) {
            for (ShiftSwapService.SwapScope swapScope : List.of(notDesignatedSwapScope(scope), swapScope(scope))) {
                given(swapService.resolveSwapScope(SWAP_ID)).willReturn(swapScope);
                givenSupporter();
                assertCode(catchThrowable(() -> facade().acceptSwapRequest(SWAP_ID, USER_ID)),
                        ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
            }
            verify(swapService, never()).acceptSwapRequest(anyLong(), anyLong());
        }

        @ParameterizedTest
        @MethodSource("com.mannschaft.app.shift.service.ShiftUnpublishedReadConcealmentFacadeTest#allScopes")
        @DisplayName("CMP-261224-1608（Q3 是）: user_roles だけの元管理者（在籍なし）の承諾は、公開状態に依らず不在の依頼と同じ SHIFT_005。tx 本体に入らない")
        void 元管理者の承諾は不在と同じ(ShiftScheduleScope scope) {
            given(swapService.resolveSwapScope(SWAP_ID)).willReturn(swapScope(scope));
            given(accessControlService.isAdminOrAbove(USER_ID, TEAM_ID, TEAM)).willReturn(true);
            assertCode(catchThrowable(() -> facade().acceptSwapRequest(SWAP_ID, USER_ID)),
                    ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
            verify(swapService, never()).acceptSwapRequest(anyLong(), anyLong());
        }

        @ParameterizedTest
        @MethodSource("com.mannschaft.app.shift.service.ShiftUnpublishedReadConcealmentFacadeTest#allScopes")
        @DisplayName("CMP-261224-1608（AC-9）: memberships は SUPPORTER・user_roles は DEPUTY_ADMIN の食い違う人で、閲覧切替 ON（管理者の形で閲覧できる）なら、承諾は従来どおり 403 COMMON_002（承諾の成功条件は変えない）")
        void 管理者の形で閲覧できるSUPPORTERの承諾は403(ShiftScheduleScope scope) {
            given(swapService.resolveSwapScope(SWAP_ID)).willReturn(swapScope(scope));
            givenSupporter();
            given(accessControlService.isAdminOrAbove(USER_ID, TEAM_ID, TEAM)).willReturn(true);
            given(teamShiftSettingsService.findDeputyViewToggles(TEAM_ID))
                    .willReturn(new DeputyShiftViewToggles(true, false));
            assertCode(catchThrowable(() -> facade().acceptSwapRequest(SWAP_ID, USER_ID)), CommonErrorCode.COMMON_002);
            verify(swapService, never()).acceptSwapRequest(anyLong(), anyLong());
        }

        @Test
        @DisplayName("未公開の枠の依頼でも、申請者本人の承諾は秘匿せず従来の判定へ進む（本人の経路は親の状態を読まない）")
        void 申請者本人の承諾は秘匿しない() {
            given(swapService.resolveSwapScope(SWAP_ID)).willReturn(new ShiftSwapService.SwapScope(TEAM_ID, USER_ID,
                    scope(ShiftScheduleStatus.DRAFT, false), false, java.util.List.of()));
            givenMember();
            facade().acceptSwapRequest(SWAP_ID, USER_ID);
            verify(swapService).acceptSwapRequest(SWAP_ID, USER_ID);
            verify(accessControlService, never()).isAdminOrAbove(any(), any(), any());
        }

        // ─────────────────────────────────────────────────────────────────
        // CMP-261224-1608 AC-4: 取消・承認/却下で閲覧できない人は、状態・action に届かず不在と同じ
        // ─────────────────────────────────────────────────────────────────

        /** 閲覧できない申請者以外の主体（Gate の判定材料をモックで与える）。 */
        private void givenNonViewer(String subject) {
            switch (subject) {
                case "MEMBER" -> givenMember();
                case "SUPPORTER" -> givenSupporter();
                case "USER_ROLES_ONLY_ADMIN" ->
                        given(accessControlService.isAdminOrAbove(USER_ID, TEAM_ID, TEAM)).willReturn(true);
                case "DEPUTY_WITHOUT_TOGGLE_OFF" -> {
                    givenMember();
                    given(accessControlService.isAdminOrAbove(USER_ID, TEAM_ID, TEAM)).willReturn(true);
                }
                default -> throw new IllegalArgumentException(subject);
            }
        }

        @ParameterizedTest(name = "{0} × {1}")
        @MethodSource("com.mannschaft.app.shift.service.ShiftUnpublishedReadConcealmentFacadeTest#nonViewerCases")
        @DisplayName("CMP-261224-1608 AC-4: 閲覧できない申請者以外は、承認/却下（APPROVE・REJECT・不正な action）・取消とも公開状態に依らず SHIFT_005。scope の解決は各 1 回で、tx 本体（resolveSwapRequest・cancelSwapRequest）と状態の確認（resolveApprovalAccepterId）へ入らない")
        void 閲覧できない人は状態とactionに届かず不在と同じ(String subject, ShiftScheduleScope scope) {
            given(swapService.resolveSwapScope(SWAP_ID)).willReturn(swapScope(scope));
            given(swapService.resolveCancelScope(SWAP_ID, USER_ID)).willReturn(swapScope(scope));
            givenNonViewer(subject);
            List<String> actions = List.of("APPROVE", "REJECT", "approve", "HOLD");
            for (String action : actions) {
                assertCode(catchThrowable(() -> facade().resolveSwapRequest(SWAP_ID,
                        new com.mannschaft.app.shift.dto.ResolveSwapRequestRequest(action, null), USER_ID)),
                        ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
            }
            assertCode(catchThrowable(() -> facade().cancelSwapRequest(SWAP_ID, USER_ID)),
                    ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
            verify(swapService, times(actions.size())).resolveSwapScope(SWAP_ID);
            verify(swapService, times(1)).resolveCancelScope(SWAP_ID, USER_ID);
            verify(swapService, never()).resolveApprovalAccepterId(anyLong());
            verify(swapService, never()).resolveSwapRequest(anyLong(), any(), anyLong(), any(), any(), anyLong());
            verify(swapService, never()).cancelSwapRequest(anyLong(), anyLong());
            verifyNoMoreInteractions(swapService);
        }

        @ParameterizedTest
        @MethodSource("com.mannschaft.app.shift.service.ShiftUnpublishedReadConcealmentFacadeTest#allScopes")
        @DisplayName("CMP-261224-1608 AC-6（Q4）: 閲覧切替 ON の権限なし DEPUTY は、公開状態に依らず承認/却下・取消とも 403 COMMON_002。tx 本体へ入らない")
        void 閲覧だけできるDEPUTYは403(ShiftScheduleScope scope) {
            given(swapService.resolveSwapScope(SWAP_ID)).willReturn(swapScope(scope));
            given(swapService.resolveCancelScope(SWAP_ID, USER_ID)).willReturn(swapScope(scope));
            givenNonViewer("DEPUTY_WITHOUT_TOGGLE_OFF");
            given(teamShiftSettingsService.findDeputyViewToggles(TEAM_ID))
                    .willReturn(new DeputyShiftViewToggles(true, false));
            assertCode(catchThrowable(() -> facade().resolveSwapRequest(SWAP_ID,
                    new com.mannschaft.app.shift.dto.ResolveSwapRequestRequest("REJECT", null), USER_ID)),
                    CommonErrorCode.COMMON_002);
            assertCode(catchThrowable(() -> facade().cancelSwapRequest(SWAP_ID, USER_ID)), CommonErrorCode.COMMON_002);
            verify(swapService, times(1)).resolveSwapScope(SWAP_ID);
            verify(swapService, times(1)).resolveCancelScope(SWAP_ID, USER_ID);
            verify(swapService, never()).resolveSwapRequest(anyLong(), any(), anyLong(), any(), any(), anyLong());
            verify(swapService, never()).cancelSwapRequest(anyLong(), anyLong());
        }

        @Test
        @DisplayName("CMP-261224-1608 AC-8（Q1 A′）: 依頼者本人の承認/却下は、管理者でなければ従来どおり 403 COMMON_002（本人は実在を知っている）")
        void 本人の承認と却下は403() {
            given(swapService.resolveSwapScope(SWAP_ID)).willReturn(new ShiftSwapService.SwapScope(TEAM_ID, USER_ID,
                    scope(ShiftScheduleStatus.PUBLISHED, true), true, java.util.List.of()));
            givenMember();
            for (String action : List.of("APPROVE", "REJECT")) {
                assertCode(catchThrowable(() -> facade().resolveSwapRequest(SWAP_ID,
                        new com.mannschaft.app.shift.dto.ResolveSwapRequestRequest(action, null), USER_ID)),
                        CommonErrorCode.COMMON_002);
            }
            verify(swapService, never()).resolveSwapRequest(anyLong(), any(), anyLong(), any(), any(), anyLong());
        }
    }
}
