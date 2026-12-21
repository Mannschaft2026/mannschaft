package com.mannschaft.app.shift.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.common.pdf.PdfGeneratorService;
import com.mannschaft.app.shift.ShiftErrorCode;
import com.mannschaft.app.shift.ShiftScheduleStatus;
import com.mannschaft.app.shift.dto.ShiftScheduleResponse;
import com.mannschaft.app.shift.dto.ShiftSlotResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * PDF の認可（{@link ShiftPdfFacade}）と tx 本体（{@link ShiftPdfService}）の単体テスト。
 *
 * <p>CMP-260923-0954 W6a: 認可を tx の外の Facade へ移したので、旧 {@code ShiftPdfServiceAuthzTest}
 * （認可根治 Phase 4）の認可の検証をここへ移した（消していない）。検証する認可ルール:</p>
 * <ol>
 *   <li>SUPPORTER は 403（COMMON_002）</li>
 *   <li>越境（所属していない）は不在と同じ 404 SHIFT_001（是正前から。tx 本体の認可に頼らず Facade が畳む）</li>
 *   <li>user_roles のみの ADMIN は是正前から 403（許可を広げない）</li>
 *   <li>メンバー（非 SUPPORTER）は通り、tx 本体へ privileged=false を渡す</li>
 *   <li>チームロールを持たない SYSTEM_ADMIN は短絡せず、部外者と同じ 404（CMP-261125-2114）</li>
 *   <li>未公開は SUPPORTER にも 403 でなく 404（認可結果より先に隠す）</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ShiftPdfFacade 認可・ShiftPdfService tx 本体 単体テスト")
class ShiftPdfFacadeAuthzTest {

    private static final Long SCHEDULE_ID = 1L;
    private static final Long TEAM_ID = 10L;
    private static final Long REQUESTER = 99L;

    private static ShiftScheduleScope scope(ShiftScheduleStatus status, LocalDateTime publishedAt) {
        return new ShiftScheduleScope(SCHEDULE_ID, TEAM_ID, status, publishedAt != null);
    }

    private static ShiftScheduleScope publishedScope() {
        return scope(ShiftScheduleStatus.PUBLISHED, LocalDateTime.of(2026, 2, 20, 10, 0));
    }

    private static void assertCode(Throwable thrown, ErrorCode expected) {
        assertThat(thrown).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) thrown).getErrorCode()).isEqualTo(expected);
    }

    // ════════════════════════════════════════════════════════════
    // Facade の認可
    // ════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("ShiftPdfFacade（認可）")
    class FacadeAuthz {

        @Mock
        private ShiftScheduleService scheduleService;
        @Mock
        private ShiftPdfService pdfService;
        @Mock
        private AccessControlService accessControlService;
        /** CMP-261125-2114: 管理者の形（ADMIN・MANAGE_SHIFTS 付き DEPUTY_ADMIN、閲覧切替 ON の DEPUTY_ADMIN）かの判定。 */
        @Mock
        private ShiftManageAccessGate manageGate;
        /** 氏名・チーム名の一括解決は認可の後・tx 本体の外（Facade）で行う。 */
        @Mock
        private com.mannschaft.app.common.NameResolverService nameResolverService;

        @InjectMocks
        private ShiftPdfFacade facade;

        private final ShiftPdfService.TeamPdfSource source =
                new ShiftPdfService.TeamPdfSource(ShiftScheduleResponse.builder().id(SCHEDULE_ID).teamId(TEAM_ID).build(),
                        List.of());

        /**
         * 在籍の判定（ゲートの requireMemberOrConceal）は accessControlService.isMember を見て、在籍していなければ
         * 越境として不在コードを投げる形に委譲する（ゲート自体の所属判定・403 の作り分けは ShiftManageAccessGate の単体テストと IT で検証する）。
         */
        @org.junit.jupiter.api.BeforeEach
        void wireMemberCheck() {
            org.mockito.Mockito.lenient().doAnswer(inv -> {
                if (!accessControlService.isMember(inv.getArgument(0), inv.getArgument(1), "TEAM")) {
                    throw new BusinessException((ErrorCode) inv.getArgument(2));
                }
                return null;
            }).when(manageGate).requireMemberOrConceal(any(), any(), any());
        }

        @Test
        @DisplayName("越境（所属していない）は不在と同じ 404 SHIFT_001 で、tx 本体を呼ばない")
        void 越境は404() {
            given(scheduleService.resolveScope(SCHEDULE_ID)).willReturn(publishedScope());
            given(accessControlService.isMember(REQUESTER, TEAM_ID, "TEAM")).willReturn(false);

            Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(
                    () -> facade.generateTeamPdf(SCHEDULE_ID, REQUESTER));

            assertCode(thrown, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
            verifyNoInteractions(pdfService);
        }

        @Test
        @DisplayName("対象不在（resolveScope が SHIFT_001）は tx 本体を呼ばない")
        void 対象不在() {
            given(scheduleService.resolveScope(SCHEDULE_ID))
                    .willThrow(new BusinessException(ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND));

            assertThatThrownBy(() -> facade.generatePersonalPdf(SCHEDULE_ID, REQUESTER))
                    .isInstanceOf(BusinessException.class);
            verifyNoInteractions(pdfService, accessControlService);
        }

        @Test
        @DisplayName("SUPPORTER は 403 COMMON_002（個人 PDF も同じ）")
        void SUPPORTERは403() {
            given(scheduleService.resolveScope(SCHEDULE_ID)).willReturn(publishedScope());
            given(accessControlService.isMember(REQUESTER, TEAM_ID, "TEAM")).willReturn(true);
            given(accessControlService.isSupporter(REQUESTER, TEAM_ID, "TEAM")).willReturn(true);

            assertCode(org.assertj.core.api.Assertions.catchThrowable(
                    () -> facade.generateTeamPdf(SCHEDULE_ID, REQUESTER)), CommonErrorCode.COMMON_002);
            assertCode(org.assertj.core.api.Assertions.catchThrowable(
                    () -> facade.generatePersonalPdf(SCHEDULE_ID, REQUESTER)), CommonErrorCode.COMMON_002);
            verifyNoInteractions(pdfService);
        }

        @Test
        @DisplayName("SUPPORTER は未公開でも公開済みと同じ 403（D-2127-1: 応答差で公開状態を漏らさない）")
        void 未公開でもSUPPORTERは403() {
            given(scheduleService.resolveScope(SCHEDULE_ID))
                    .willReturn(scope(ShiftScheduleStatus.DRAFT, null));
            given(accessControlService.isMember(REQUESTER, TEAM_ID, "TEAM")).willReturn(true);
            given(accessControlService.isSupporter(REQUESTER, TEAM_ID, "TEAM")).willReturn(true);

            assertCode(org.assertj.core.api.Assertions.catchThrowable(
                    () -> facade.generateTeamPdf(SCHEDULE_ID, REQUESTER)), CommonErrorCode.COMMON_002);
            verifyNoInteractions(pdfService);
        }

        @Test
        @DisplayName("一般メンバーには未公開は 404（認可結果の後に隠す）")
        void 未公開は一般メンバーに404() {
            given(scheduleService.resolveScope(SCHEDULE_ID))
                    .willReturn(scope(ShiftScheduleStatus.DRAFT, null));
            given(accessControlService.isMember(REQUESTER, TEAM_ID, "TEAM")).willReturn(true);

            Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(
                    () -> facade.generateTeamPdf(SCHEDULE_ID, REQUESTER));

            assertCode(thrown, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
            verifyNoInteractions(pdfService);
        }

        @Test
        @DisplayName("user_roles のみの ADMIN（在籍なし）は是正前どおり 403（許可を広げない）")
        void userRolesのみのADMINは403() {
            given(scheduleService.resolveScope(SCHEDULE_ID)).willReturn(publishedScope());
            given(manageGate.canView(REQUESTER, TEAM_ID)).willReturn(true);
            given(manageGate.canAccessContent(REQUESTER, TEAM_ID)).willReturn(false);

            Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(
                    () -> facade.generateTeamPdf(SCHEDULE_ID, REQUESTER));

            assertCode(thrown, CommonErrorCode.COMMON_002);
            verifyNoInteractions(pdfService);
        }

        @Test
        @DisplayName("MEMBER（非 SUPPORTER）は通り、tx 本体へ privileged=false を渡す")
        void MEMBERは通る() {
            byte[] expected = {0x25, 0x50, 0x44, 0x46};
            given(scheduleService.resolveScope(SCHEDULE_ID)).willReturn(publishedScope());
            given(accessControlService.isMember(REQUESTER, TEAM_ID, "TEAM")).willReturn(true);
            given(accessControlService.isSupporter(REQUESTER, TEAM_ID, "TEAM")).willReturn(false);
            given(pdfService.loadTeamPdfSource(SCHEDULE_ID, false)).willReturn(source);
            given(pdfService.generateTeamPdf(eq(source), any(), eq(REQUESTER))).willReturn(expected);

            assertThat(facade.generateTeamPdf(SCHEDULE_ID, REQUESTER)).isEqualTo(expected);
        }

        @Test
        @DisplayName("在籍する ADMIN は未公開でも通り、privileged=true を渡す")
        void 在籍するADMINは未公開でも通る() {
            byte[] expected = {0x25, 0x50, 0x44, 0x46};
            given(scheduleService.resolveScope(SCHEDULE_ID))
                    .willReturn(scope(ShiftScheduleStatus.DRAFT, null));
            given(manageGate.canView(REQUESTER, TEAM_ID)).willReturn(true);
            given(manageGate.canAccessContent(REQUESTER, TEAM_ID)).willReturn(true);
            given(accessControlService.isSupporter(REQUESTER, TEAM_ID, "TEAM")).willReturn(false);
            given(pdfService.generatePersonalPdf(SCHEDULE_ID, REQUESTER, true)).willReturn(expected);

            assertThat(facade.generatePersonalPdf(SCHEDULE_ID, REQUESTER)).isEqualTo(expected);
        }

        @Test
        @DisplayName("CMP-261125-2114: チームロールを持たない SYSTEM_ADMIN は短絡せず、部外者と同じ 404 SHIFT_001（SYSTEM_ADMIN 判定を撃たない）")
        void SYSTEM_ADMINは短絡で通らない() {
            given(scheduleService.resolveScope(SCHEDULE_ID))
                    .willReturn(scope(ShiftScheduleStatus.DRAFT, null));
            given(manageGate.canView(REQUESTER, TEAM_ID)).willReturn(false);
            given(accessControlService.isMember(REQUESTER, TEAM_ID, "TEAM")).willReturn(false);

            Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(
                    () -> facade.generateTeamPdf(SCHEDULE_ID, REQUESTER));

            assertCode(thrown, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
            verify(accessControlService, never()).isSystemAdmin(anyLong());
            verifyNoInteractions(pdfService);
        }

        @Test
        @DisplayName("CMP-261125-2114: 閲覧切替 ON の DEPUTY_ADMIN（canView が真）は管理者の形で通り、privileged=true を渡す")
        void 切替ONの副管理者は管理者の形で通る() {
            byte[] expected = {0x25, 0x50, 0x44, 0x46};
            given(scheduleService.resolveScope(SCHEDULE_ID))
                    .willReturn(scope(ShiftScheduleStatus.DRAFT, null));
            given(manageGate.canView(REQUESTER, TEAM_ID)).willReturn(true);
            given(manageGate.canAccessContent(REQUESTER, TEAM_ID)).willReturn(true);
            given(accessControlService.isSupporter(REQUESTER, TEAM_ID, "TEAM")).willReturn(false);
            given(pdfService.loadTeamPdfSource(SCHEDULE_ID, true)).willReturn(source);
            given(pdfService.generateTeamPdf(eq(source), any(), eq(REQUESTER))).willReturn(expected);

            assertThat(facade.generateTeamPdf(SCHEDULE_ID, REQUESTER)).isEqualTo(expected);
        }
    }

    // ════════════════════════════════════════════════════════════
    // AC-21: 越境応答の回帰固定（CMP-261005-2105 ⑦）。拒否時は氏名解決・PDF 生成に進まない
    // ════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-21: 越境応答の回帰固定（Facade ＋ tx 本体を実配線。拒否時は氏名解決・PDF 生成に進まない）")
    class CrossBoundaryRegression {

        @Mock
        private ShiftScheduleService scheduleService;
        @Mock
        private ShiftSlotService shiftSlotService;
        @Mock
        private PdfGeneratorService pdfGeneratorService;
        @Mock
        private com.mannschaft.app.common.NameResolverService nameResolverService;
        @Mock
        private AccessControlService accessControlService;
        @Mock
        private ShiftManageAccessGate manageGate;

        private ShiftPdfFacade facade;

        @org.junit.jupiter.api.BeforeEach
        void wire() {
            facade = new ShiftPdfFacade(scheduleService,
                    new ShiftPdfService(scheduleService, shiftSlotService, pdfGeneratorService),
                    accessControlService, manageGate, nameResolverService);
            org.mockito.Mockito.lenient().doAnswer(inv -> {
                if (!accessControlService.isMember(inv.getArgument(0), inv.getArgument(1), "TEAM")) {
                    throw new BusinessException((ErrorCode) inv.getArgument(2));
                }
                return null;
            }).when(manageGate).requireMemberOrConceal(any(), any(), any());
        }

        private void assertNothingProduced() {
            verifyNoInteractions(nameResolverService, pdfGeneratorService, shiftSlotService);
        }

        @Test
        @DisplayName("他チーム・非所属 SYSTEM_ADMIN・不存在 ID は同じ 404 SHIFT_001（コードもメッセージも一致）")
        void 越境と不存在は同じ404() {
            // 他チーム（所属していない）／非所属 SYSTEM_ADMIN（チームロール無し＝部外者と同じ経路）
            given(scheduleService.resolveScope(SCHEDULE_ID)).willReturn(publishedScope());
            given(manageGate.canView(REQUESTER, TEAM_ID)).willReturn(false);
            given(accessControlService.isMember(REQUESTER, TEAM_ID, "TEAM")).willReturn(false);
            Throwable crossTeam = org.assertj.core.api.Assertions.catchThrowable(
                    () -> facade.generateTeamPdf(SCHEDULE_ID, REQUESTER));
            // 不存在 ID
            given(scheduleService.resolveScope(404L))
                    .willThrow(new BusinessException(ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND));
            Throwable missing = org.assertj.core.api.Assertions.catchThrowable(
                    () -> facade.generateTeamPdf(404L, REQUESTER));

            assertCode(crossTeam, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
            assertCode(missing, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
            assertThat(crossTeam.getMessage()).isEqualTo(missing.getMessage());
            verify(accessControlService, never()).isSystemAdmin(anyLong());
            assertNothingProduced();
        }

        @Test
        @DisplayName("同チーム SUPPORTER は 403 COMMON_002")
        void SUPPORTERは403() {
            given(scheduleService.resolveScope(SCHEDULE_ID)).willReturn(publishedScope());
            given(accessControlService.isMember(REQUESTER, TEAM_ID, "TEAM")).willReturn(true);
            given(accessControlService.isSupporter(REQUESTER, TEAM_ID, "TEAM")).willReturn(true);

            assertCode(org.assertj.core.api.Assertions.catchThrowable(
                    () -> facade.generateTeamPdf(SCHEDULE_ID, REQUESTER)), CommonErrorCode.COMMON_002);
            assertNothingProduced();
        }

        @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
        @org.junit.jupiter.params.provider.EnumSource(value = ShiftScheduleStatus.class,
                names = {"DRAFT", "COLLECTING", "ADJUSTING"})
        @DisplayName("一般 MEMBER には未公開・COLLECTING・ADJUSTING は 404 SHIFT_001")
        void 一般メンバーには未公開系は404(ShiftScheduleStatus status) {
            given(scheduleService.resolveScope(SCHEDULE_ID)).willReturn(scope(status, null));
            given(accessControlService.isMember(REQUESTER, TEAM_ID, "TEAM")).willReturn(true);
            // COLLECTING・ADJUSTING は Facade の scope 判定では隠れず、tx 本体の公開状態の再判定で 404 になる
            org.mockito.Mockito.lenient().when(scheduleService.getSchedule(SCHEDULE_ID, false))
                    .thenReturn(ShiftScheduleResponse.builder().id(SCHEDULE_ID).teamId(TEAM_ID)
                            .status(new ShiftScheduleResponse.ShiftStatusDto(status.name(), null, null)).build());

            assertCode(org.assertj.core.api.Assertions.catchThrowable(
                    () -> facade.generateTeamPdf(SCHEDULE_ID, REQUESTER)), ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
            assertNothingProduced();
        }
    }

    // ════════════════════════════════════════════════════════════
    // tx 本体
    // ════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("ShiftPdfService（tx 本体。認可なし）")
    class TxBody {

        @Mock
        private ShiftScheduleService scheduleService;
        @Mock
        private ShiftSlotService shiftSlotService;
        @Mock
        private PdfGeneratorService pdfGeneratorService;

        @InjectMocks
        private ShiftPdfService pdfService;

        private ShiftScheduleResponse publishedSchedule() {
            return ShiftScheduleResponse.builder()
                    .id(SCHEDULE_ID)
                    .teamId(TEAM_ID)
                    .status(new ShiftScheduleResponse.ShiftStatusDto(
                            "PUBLISHED", LocalDateTime.of(2026, 2, 20, 10, 0), null))
                    .build();
        }

        private List<ShiftSlotResponse> slots() {
            return List.of(
                    ShiftSlotResponse.builder().id(1L).scheduleId(SCHEDULE_ID)
                            .assignedUserIds(List.of(REQUESTER)).build(),
                    ShiftSlotResponse.builder().id(2L).scheduleId(SCHEDULE_ID)
                            .assignedUserIds(List.of(7L)).build());
        }

        @Test
        @DisplayName("チーム PDF: tx の中でスケジュール・枠を読み直し、テンプレートから PDF を作る")
        void チームPDFを生成する() {
            byte[] expected = {0x25, 0x50, 0x44, 0x46};
            given(scheduleService.getSchedule(SCHEDULE_ID, false)).willReturn(publishedSchedule());
            given(shiftSlotService.listSlots(SCHEDULE_ID, false)).willReturn(slots());
            given(pdfGeneratorService.generateFromTemplate(eq("pdf/shift-team"), any())).willReturn(expected);

            ShiftPdfService.TeamPdfSource source = pdfService.loadTeamPdfSource(SCHEDULE_ID, false);
            assertThat(source.assignedUserIds()).containsExactly(REQUESTER, 7L);
            assertThat(pdfService.generateTeamPdf(source,
                    new ShiftPdfService.TeamPdfNames(java.util.Map.of(), java.util.Map.of()), REQUESTER))
                    .isEqualTo(expected);
        }

        @Test
        @DisplayName("個人 PDF: 自分の割当の枠だけに絞る")
        void 個人PDFは自分の枠だけに絞る() {
            byte[] expected = {0x25, 0x50, 0x44, 0x46};
            given(scheduleService.getSchedule(SCHEDULE_ID, false)).willReturn(publishedSchedule());
            given(shiftSlotService.listSlots(SCHEDULE_ID, false)).willReturn(slots());
            given(pdfGeneratorService.generateFromTemplate(eq("pdf/shift-personal"), any())).willAnswer(inv -> {
                @SuppressWarnings("unchecked")
                java.util.Map<String, Object> variables = inv.getArgument(1);
                @SuppressWarnings("unchecked")
                List<ShiftSlotResponse> mine = (List<ShiftSlotResponse>) variables.get("slots");
                assertThat(mine).extracting(ShiftSlotResponse::getId).containsExactly(1L);
                return expected;
            });

            assertThat(pdfService.generatePersonalPdf(SCHEDULE_ID, REQUESTER, false)).isEqualTo(expected);
        }

        @Test
        @DisplayName("不在・削除済み（getSchedule が SHIFT_001）は PDF を作らない")
        void 不在は生成しない() {
            given(scheduleService.getSchedule(SCHEDULE_ID, true))
                    .willThrow(new BusinessException(ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND));

            assertThatThrownBy(() -> pdfService.loadTeamPdfSource(SCHEDULE_ID, true))
                    .isInstanceOf(BusinessException.class);
            verify(pdfGeneratorService, never()).generateFromTemplate(any(), any());
            verify(shiftSlotService, never()).listSlots(anyLong(), anyBoolean());
        }
    }
}
