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

        private ShiftSwapFacade facade() {
            return new ShiftSwapFacade(swapService, gate, accessControlService, userStatusLookupService,
                    nameResolverService);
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
        @DisplayName("CMP-261224-1608（M1。CMP-261223-1753 の 403 を改訂）: SUPPORTER は指名・全体募集の有無と公開状態に依らず、承諾・承認/却下・取消とも不在と同じ 404 SHIFT_005（一覧が 403 で見える依頼が無い）。tx 本体に入らない")
        void SUPPORTERは全操作が404(ShiftScheduleScope scope) {
            for (ShiftSwapService.SwapScope swapScope : List.of(notDesignatedSwapScope(scope), swapScope(scope))) {
                given(swapService.resolveSwapScope(SWAP_ID)).willReturn(swapScope);
                given(swapService.resolveCancelScope(SWAP_ID, USER_ID)).willReturn(swapScope);
                givenSupporter();
                assertCode(catchThrowable(() -> facade().acceptSwapRequest(SWAP_ID, USER_ID)),
                        ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
                assertCode(catchThrowable(() -> facade().resolveSwapRequest(SWAP_ID,
                        new com.mannschaft.app.shift.dto.ResolveSwapRequestRequest("REJECT", null), USER_ID)),
                        ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
                assertCode(catchThrowable(() -> facade().cancelSwapRequest(SWAP_ID, USER_ID)),
                        ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
            }
            verify(swapService, never()).acceptSwapRequest(anyLong(), anyLong());
            verify(swapService, never()).resolveSwapRequest(anyLong(), any(), anyLong(), any());
            verify(swapService, never()).cancelSwapRequest(anyLong(), anyLong());
        }

        /** 公開側（PUBLISHED）の scope。 */
        private ShiftScheduleScope published() {
            return scope(ShiftScheduleStatus.PUBLISHED, true);
        }

        @Test
        @DisplayName("CMP-261224-1608 AC-7: 一覧に出る（全体募集の）依頼の承認/却下は、在籍する一般メンバーに 403 COMMON_002。在籍と SUPPORTER の述語は 1 回ずつだけ評価し（読み直さない）、tx 本体に入らない")
        void 関係ありの一般メンバーの承認は403で述語を1回だけ評価する() {
            given(swapService.resolveSwapScope(SWAP_ID)).willReturn(swapScope(published()));
            givenMember();
            assertCode(catchThrowable(() -> facade().resolveSwapRequest(SWAP_ID,
                    new com.mannschaft.app.shift.dto.ResolveSwapRequestRequest("REJECT", null), USER_ID)),
                    CommonErrorCode.COMMON_002);
            verify(accessControlService, times(1)).isSupporter(USER_ID, TEAM_ID, TEAM);
            verify(accessControlService, times(1)).isMember(USER_ID, TEAM_ID, TEAM);
            verify(swapService, never()).resolveSwapRequest(anyLong(), any(), anyLong(), any());
        }

        @Test
        @DisplayName("CMP-261224-1608 AC-7: 一覧に出る（全体募集の）依頼の他人の取消は、在籍する一般メンバーに 403 COMMON_002。在籍と SUPPORTER の述語は 1 回ずつだけ評価し、tx 本体に入らない")
        void 関係ありの一般メンバーの取消は403で述語を1回だけ評価する() {
            given(swapService.resolveCancelScope(SWAP_ID, USER_ID)).willReturn(swapScope(published()));
            givenMember();
            assertCode(catchThrowable(() -> facade().cancelSwapRequest(SWAP_ID, USER_ID)), CommonErrorCode.COMMON_002);
            verify(accessControlService, times(1)).isSupporter(USER_ID, TEAM_ID, TEAM);
            verify(accessControlService, times(1)).isMember(USER_ID, TEAM_ID, TEAM);
            verify(swapService, never()).cancelSwapRequest(anyLong(), anyLong());
        }

        @Test
        @DisplayName("CMP-261224-1608 AC-6/AC-7: 判定時点で SUPPORTER と判定した人は、述語を読み直さないので、判定の後に MEMBER へ昇格しても（2 回目の照会が偽を返しても）承諾・承認/却下・取消とも 404 のまま")
        void 判定時のSUPPORTERは読み直しで通らない() {
            given(swapService.resolveSwapScope(SWAP_ID)).willReturn(swapScope(published()));
            given(swapService.resolveCancelScope(SWAP_ID, USER_ID)).willReturn(swapScope(published()));
            givenMember();
            for (Runnable call : List.<Runnable>of(
                    () -> facade().acceptSwapRequest(SWAP_ID, USER_ID),
                    () -> facade().resolveSwapRequest(SWAP_ID,
                            new com.mannschaft.app.shift.dto.ResolveSwapRequestRequest("REJECT", null), USER_ID),
                    () -> facade().cancelSwapRequest(SWAP_ID, USER_ID))) {
                clearInvocations(accessControlService);
                // 1 回目の照会は SUPPORTER（判定時点の事実）、2 回目以降は昇格後の MEMBER。
                given(accessControlService.isSupporter(USER_ID, TEAM_ID, TEAM)).willReturn(true, false);
                assertCode(catchThrowable(call::run), ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
                verify(accessControlService, times(1)).isSupporter(USER_ID, TEAM_ID, TEAM);
            }
            verify(swapService, never()).acceptSwapRequest(anyLong(), anyLong());
            verify(swapService, never()).resolveSwapRequest(anyLong(), any(), anyLong(), any());
            verify(swapService, never()).cancelSwapRequest(anyLong(), anyLong());
        }

        @Test
        @DisplayName("CMP-261224-1608 AC-6: 一覧に出ない（指名されていない）依頼の承認/却下・取消は、在籍する一般メンバーに不在と同じ 404 SHIFT_005。関係の判定はメモリ上で済み、在籍・SUPPORTER の照会を撃たない")
        void 関係のない依頼は404で在籍とSUPPORTERを照会しない() {
            given(swapService.resolveSwapScope(SWAP_ID)).willReturn(notDesignatedSwapScope(published()));
            given(swapService.resolveCancelScope(SWAP_ID, USER_ID)).willReturn(notDesignatedSwapScope(published()));
            givenMember();
            assertCode(catchThrowable(() -> facade().resolveSwapRequest(SWAP_ID,
                    new com.mannschaft.app.shift.dto.ResolveSwapRequestRequest("REJECT", null), USER_ID)),
                    ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
            assertCode(catchThrowable(() -> facade().cancelSwapRequest(SWAP_ID, USER_ID)),
                    ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
            verify(accessControlService, never()).isSupporter(any(), any(), any());
            verify(accessControlService, never()).isMember(any(), any(), any());
            verify(swapService, never()).resolveSwapRequest(anyLong(), any(), anyLong(), any());
            verify(swapService, never()).cancelSwapRequest(anyLong(), anyLong());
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
    }
}
