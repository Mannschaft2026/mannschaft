package com.mannschaft.app.reservation;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.reservation.controller.ReservationBusinessHourController;
import com.mannschaft.app.reservation.controller.ReservationCommonController;
import com.mannschaft.app.reservation.controller.TeamReservationController;
import com.mannschaft.app.reservation.controller.TeamReservationLineController;
import com.mannschaft.app.reservation.controller.TeamReservationSlotController;
import com.mannschaft.app.reservation.dto.AdminNoteRequest;
import com.mannschaft.app.reservation.dto.BlockedTimeRequest;
import com.mannschaft.app.reservation.dto.BlockedTimeResponse;
import com.mannschaft.app.reservation.dto.BusinessHourResponse;
import com.mannschaft.app.reservation.dto.BusinessHoursUpdateRequest;
import com.mannschaft.app.reservation.dto.CancelReservationRequest;
import com.mannschaft.app.reservation.dto.CloseSlotRequest;
import com.mannschaft.app.reservation.dto.CreateReminderRequest;
import com.mannschaft.app.reservation.dto.CreateReservationLineRequest;
import com.mannschaft.app.reservation.dto.CreateReservationRequest;
import com.mannschaft.app.reservation.dto.CreateSlotRequest;
import com.mannschaft.app.reservation.dto.ReminderResponse;
import com.mannschaft.app.reservation.dto.RescheduleRequest;
import com.mannschaft.app.reservation.dto.ReservationLineResponse;
import com.mannschaft.app.reservation.dto.ReservationResponse;
import com.mannschaft.app.reservation.dto.ReservationSlotResponse;
import com.mannschaft.app.reservation.dto.ReservationStatsResponse;
import com.mannschaft.app.reservation.dto.UpdateReservationLineRequest;
import com.mannschaft.app.reservation.dto.UpdateSlotRequest;
import com.mannschaft.app.reservation.service.ReservationBusinessHourService;
import com.mannschaft.app.reservation.service.ReservationLineService;
import com.mannschaft.app.reservation.service.ReservationReminderService;
import com.mannschaft.app.reservation.service.ReservationService;
import com.mannschaft.app.reservation.service.ReservationSlotService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;

/**
 * 予約モジュール コントローラーの単体テスト。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("予約コントローラー 単体テスト")
class ReservationControllerTest {

    private static final Long TEAM_ID = 10L;
    private static final Long USER_ID = 1L;
    private static final Long RESERVATION_ID = 100L;
    private static final Long SLOT_ID = 200L;
    private static final Long LINE_ID = 300L;
    private static final Long REMINDER_ID = 400L;

    private ReservationResponse createReservationResponse() {
        return ReservationResponse.builder()
                .id(RESERVATION_ID)
                .identifier(new ReservationResponse.ReservationIdentifierDto(SLOT_ID, LINE_ID, TEAM_ID, USER_ID, "山田 太郎"))
                .status(new ReservationResponse.ReservationStatusDto("CONFIRMED", LocalDateTime.now(), LocalDateTime.now(), null))
                .cancellation(new ReservationResponse.CancellationDto(null, null, null))
                .notes(new ReservationResponse.NotesDto(null, null))
                .audit(new ReservationResponse.ReservationAuditDto(LocalDateTime.now(), LocalDateTime.now()))
                .build();
    }

    private ReservationSlotResponse createSlotResponse() {
        return ReservationSlotResponse.builder()
                .id(SLOT_ID)
                .teamId(TEAM_ID)
                .staffUserId(USER_ID)
                .basic(new ReservationSlotResponse.SlotBasicDto("相談枠", LocalDate.now(), LocalTime.of(10, 0), LocalTime.of(11, 0)))
                .status(new ReservationSlotResponse.SlotStatusDto("OPEN", 0, 1, null, null))
                .pricing(new ReservationSlotResponse.SlotPricingDto(BigDecimal.ZERO))
                .audit(new ReservationSlotResponse.SlotAuditDto(USER_ID, LocalDateTime.now(), LocalDateTime.now()))
                .build();
    }

    private ReservationLineResponse createLineResponse() {
        return ReservationLineResponse.builder()
                .id(LINE_ID)
                .teamId(TEAM_ID)
                .meta(new ReservationLineResponse.LineMetaDto("一般予約", null, 1, true, null))
                .audit(new ReservationLineResponse.ReservationLineAuditDto(LocalDateTime.now(), LocalDateTime.now()))
                .build();
    }

    private ReminderResponse createReminderResponse() {
        return new ReminderResponse(
                REMINDER_ID, RESERVATION_ID, LocalDateTime.now().plusHours(1),
                "PENDING", null, LocalDateTime.now()
        );
    }

    private BusinessHourResponse createBusinessHourResponse() {
        return BusinessHourResponse.builder()
                .id(1L)
                .teamId(TEAM_ID)
                .businessStatus(new BusinessHourResponse.BusinessStatusDto("MONDAY", true, LocalTime.of(9, 0), LocalTime.of(18, 0)))
                .build();
    }

    private BlockedTimeResponse createBlockedTimeResponse() {
        return BlockedTimeResponse.builder()
                .id(1L)
                .teamId(TEAM_ID)
                .timeSlot(new BlockedTimeResponse.TimeSlotDto(LocalDate.now(), LocalTime.of(12, 0), LocalTime.of(13, 0)))
                .audit(new BlockedTimeResponse.BlockedAuditDto("昼休憩", USER_ID, LocalDateTime.now(), LocalDateTime.now()))
                .build();
    }

    // ========================================
    // TeamReservationController
    // ========================================

    @Nested
    @DisplayName("TeamReservationController")
    class TeamReservationControllerTests {

        @Mock
        private ReservationService reservationService;

        /** 予約詳細の閲覧認可ファサード（トランザクション外）。 */
        @Mock
        private com.mannschaft.app.reservation.service.ReservationDetailFacade detailFacade;

        @Mock
        private ReservationReminderService reminderService;

        /**
         * F03.4.5 §6.2 W2-5: 定期予約のオーケストレーター（@InjectMocks の供給漏れ防止）。
         * 本クラスの既存テストは {@code repeatWeeks} 省略の従来経路のみを踏むため呼ばれない。
         */
        @Mock
        private com.mannschaft.app.reservation.service.ReservationRecurringService recurringService;

        @InjectMocks
        private TeamReservationController controller;

        @Test
        @DisplayName("チーム予約一覧取得_正常_200返却")
        void チーム予約一覧取得_正常_200返却() {
            // Given
            Page<ReservationResponse> page = new PageImpl<>(
                    List.of(createReservationResponse()), PageRequest.of(0, 20), 1);
            given(reservationService.listTeamReservations(eq(TEAM_ID), eq(null), any()))
                    .willReturn(page);

            // When
            ResponseEntity<PagedResponse<ReservationResponse>> result =
                    controller.listReservations(TEAM_ID, null, 0, 20);

            // Then
            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(result.getBody().getData()).hasSize(1);
        }

        @Test
        @DisplayName("チーム予約一覧取得_ステータスフィルタ_200返却")
        void チーム予約一覧取得_ステータスフィルタ_200返却() {
            Page<ReservationResponse> page = new PageImpl<>(
                    List.of(createReservationResponse()), PageRequest.of(0, 20), 1);
            given(reservationService.listTeamReservations(eq(TEAM_ID), eq("CONFIRMED"), any()))
                    .willReturn(page);

            ResponseEntity<PagedResponse<ReservationResponse>> result =
                    controller.listReservations(TEAM_ID, "CONFIRMED", 0, 20);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        @Test
        @DisplayName("予約詳細取得_正常_200返却")
        void 予約詳細取得_正常_200返却() {
            given(detailFacade.getReservation(TEAM_ID, RESERVATION_ID))
                    .willReturn(createReservationResponse());

            ResponseEntity<ApiResponse<ReservationResponse>> result =
                    controller.getReservation(TEAM_ID, RESERVATION_ID);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(result.getBody().getData().getId()).isEqualTo(RESERVATION_ID);
        }

        @Test
        @DisplayName("予約作成_正常_201返却")
        void 予約作成_正常_201返却() {
            try (MockedStatic<SecurityUtils> mocked = mockStatic(SecurityUtils.class)) {
                mocked.when(SecurityUtils::getCurrentUserId).thenReturn(USER_ID);
                CreateReservationRequest request = new CreateReservationRequest(SLOT_ID, LINE_ID, null, null);
                given(reservationService.createReservation(TEAM_ID, USER_ID, request))
                        .willReturn(createReservationResponse());

                ResponseEntity<ApiResponse<ReservationResponse>> result =
                        controller.createReservation(TEAM_ID, request);

                assertThat(result.getStatusCode()).isEqualTo(HttpStatus.CREATED);
            }
        }

        @Test
        @DisplayName("予約確定_正常_200返却")
        void 予約確定_正常_200返却() {
            // F03.4.5 §6.2 W2-5: scope（SERIES 一括承認）を additive 追加。省略（null）は従来の単票承認。
            given(reservationService.confirmReservation(TEAM_ID, RESERVATION_ID, null))
                    .willReturn(createReservationResponse());

            ResponseEntity<ApiResponse<ReservationResponse>> result =
                    controller.confirmReservation(TEAM_ID, RESERVATION_ID, null);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        @Test
        @DisplayName("予約キャンセル_管理者_正常_200返却")
        void 予約キャンセル_管理者_正常_200返却() {
            CancelReservationRequest request = new CancelReservationRequest("都合により", null);
            given(reservationService.cancelByAdmin(TEAM_ID, RESERVATION_ID, request))
                    .willReturn(createReservationResponse());

            ResponseEntity<ApiResponse<ReservationResponse>> result =
                    controller.cancelReservation(TEAM_ID, RESERVATION_ID, request);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        @Test
        @DisplayName("予約完了_正常_200返却")
        void 予約完了_正常_200返却() {
            given(reservationService.completeReservation(TEAM_ID, RESERVATION_ID))
                    .willReturn(createReservationResponse());

            ResponseEntity<ApiResponse<ReservationResponse>> result =
                    controller.completeReservation(TEAM_ID, RESERVATION_ID);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        @Test
        @DisplayName("ノーショー_正常_200返却")
        void ノーショー_正常_200返却() {
            given(reservationService.markNoShow(TEAM_ID, RESERVATION_ID))
                    .willReturn(createReservationResponse());

            ResponseEntity<ApiResponse<ReservationResponse>> result =
                    controller.markNoShow(TEAM_ID, RESERVATION_ID);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        @Test
        @DisplayName("予約リスケジュール_正常_200返却")
        void 予約リスケジュール_正常_200返却() {
            RescheduleRequest request = new RescheduleRequest(SLOT_ID + 1);
            given(reservationService.rescheduleReservation(TEAM_ID, RESERVATION_ID, request))
                    .willReturn(createReservationResponse());

            ResponseEntity<ApiResponse<ReservationResponse>> result =
                    controller.rescheduleReservation(TEAM_ID, RESERVATION_ID, request);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        @Test
        @DisplayName("管理者メモ更新_正常_200返却")
        void 管理者メモ更新_正常_200返却() {
            AdminNoteRequest request = new AdminNoteRequest("確認済み");
            given(reservationService.updateAdminNote(TEAM_ID, RESERVATION_ID, request))
                    .willReturn(createReservationResponse());

            ResponseEntity<ApiResponse<ReservationResponse>> result =
                    controller.updateAdminNote(TEAM_ID, RESERVATION_ID, request);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        @Test
        @DisplayName("予約統計取得_正常_200返却")
        void 予約統計取得_正常_200返却() {
            ReservationStatsResponse stats = new ReservationStatsResponse(10L, 2L, 5L, 1L, 2L, 0L);
            given(reservationService.getStats(TEAM_ID)).willReturn(stats);

            ResponseEntity<ApiResponse<ReservationStatsResponse>> result =
                    controller.getStats(TEAM_ID);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(result.getBody().getData().getTotalReservations()).isEqualTo(10L);
        }

        @Test
        @DisplayName("リマインダー一覧取得_正常_200返却")
        void リマインダー一覧取得_正常_200返却() {
            given(reminderService.listReminders(RESERVATION_ID))
                    .willReturn(List.of(createReminderResponse()));

            ResponseEntity<ApiResponse<List<ReminderResponse>>> result =
                    controller.listReminders(TEAM_ID, RESERVATION_ID);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(result.getBody().getData()).hasSize(1);
        }

        @Test
        @DisplayName("リマインダー作成_正常_201返却")
        void リマインダー作成_正常_201返却() {
            CreateReminderRequest request = new CreateReminderRequest(LocalDateTime.now().plusHours(2));
            given(reminderService.createReminder(RESERVATION_ID, request))
                    .willReturn(createReminderResponse());

            ResponseEntity<ApiResponse<ReminderResponse>> result =
                    controller.createReminder(TEAM_ID, RESERVATION_ID, request);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        }
    }

    // ========================================
    // TeamReservationSlotController
    // ========================================

    @Nested
    @DisplayName("TeamReservationSlotController")
    class TeamReservationSlotControllerTests {

        @Mock
        private ReservationSlotService slotService;

        @Mock
        private com.mannschaft.app.reservation.service.ReservationGridService gridService;

        @InjectMocks
        private TeamReservationSlotController controller;

        private LocalDate from = LocalDate.now();
        private LocalDate to = LocalDate.now().plusDays(7);

        @Test
        @DisplayName("スロット一覧取得_正常_200返却")
        void スロット一覧取得_正常_200返却() {
            try (MockedStatic<SecurityUtils> mocked = mockStatic(SecurityUtils.class)) {
                mocked.when(SecurityUtils::getCurrentUserId).thenReturn(USER_ID);
                given(slotService.listSlots(TEAM_ID, USER_ID, from, to))
                        .willReturn(List.of(createSlotResponse()));

                ResponseEntity<ApiResponse<List<ReservationSlotResponse>>> result =
                        controller.listSlots(TEAM_ID, from, to);

                assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
                assertThat(result.getBody().getData()).hasSize(1);
            }
        }

        @Test
        @DisplayName("利用可能スロット一覧取得_正常_200返却")
        void 利用可能スロット一覧取得_正常_200返却() {
            try (MockedStatic<SecurityUtils> mocked = mockStatic(SecurityUtils.class)) {
                mocked.when(SecurityUtils::getCurrentUserId).thenReturn(USER_ID);
                given(slotService.listAvailableSlots(TEAM_ID, USER_ID, from, to))
                        .willReturn(List.of(createSlotResponse()));

                ResponseEntity<ApiResponse<List<ReservationSlotResponse>>> result =
                        controller.listAvailableSlots(TEAM_ID, from, to);

                assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
            }
        }

        @Test
        @DisplayName("機能C: 空きグリッド取得_正常_200返却（会員が到達＝ADMIN限定でない・C-7）かつ userId を service へ委譲")
        void 空きグリッド取得_正常_200返却() {
            try (MockedStatic<SecurityUtils> mocked = mockStatic(SecurityUtils.class)) {
                mocked.when(SecurityUtils::getCurrentUserId).thenReturn(USER_ID);
                LocalDate date = LocalDate.of(2026, 4, 1);
                com.mannschaft.app.reservation.dto.ReservationGridResponse grid =
                        com.mannschaft.app.reservation.dto.ReservationGridResponse.builder()
                                .date(date)
                                .columns(List.of())
                                .build();
                // #2575 で axis/staffUserIds を撤去。Controller は date/from/to/menuId のみ委譲する。
                given(gridService.getGrid(TEAM_ID, USER_ID, date, null, null, null)).willReturn(grid);

                ResponseEntity<ApiResponse<com.mannschaft.app.reservation.dto.ReservationGridResponse>> result =
                        controller.getGrid(TEAM_ID, date, null, null, null);

                assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
                assertThat(result.getBody().getData().getDate()).isEqualTo(date);
                // コントローラは SecurityUtils の userId を Service へ委譲する（view ゲートの主体）。
                verify(gridService).getGrid(TEAM_ID, USER_ID, date, null, null, null);
            }
        }

        @Test
        @DisplayName("スロット詳細取得_正常_200返却")
        void スロット詳細取得_正常_200返却() {
            try (MockedStatic<SecurityUtils> mocked = mockStatic(SecurityUtils.class)) {
                mocked.when(SecurityUtils::getCurrentUserId).thenReturn(USER_ID);
                given(slotService.getSlot(TEAM_ID, USER_ID, SLOT_ID)).willReturn(createSlotResponse());

                ResponseEntity<ApiResponse<ReservationSlotResponse>> result =
                        controller.getSlot(TEAM_ID, SLOT_ID);

                assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
                assertThat(result.getBody().getData().getId()).isEqualTo(SLOT_ID);
            }
        }

        @Test
        @DisplayName("スロット作成_正常_201返却")
        void スロット作成_正常_201返却() {
            try (MockedStatic<SecurityUtils> mocked = mockStatic(SecurityUtils.class)) {
                mocked.when(SecurityUtils::getCurrentUserId).thenReturn(USER_ID);
                CreateSlotRequest request = new CreateSlotRequest(
                        USER_ID, "相談枠", LocalDate.now(),
                        LocalTime.of(10, 0), LocalTime.of(11, 0),
                        null, BigDecimal.ZERO, null, null, null
                );
                given(slotService.createSlot(TEAM_ID, request, USER_ID))
                        .willReturn(createSlotResponse());

                ResponseEntity<ApiResponse<ReservationSlotResponse>> result =
                        controller.createSlot(TEAM_ID, request);

                assertThat(result.getStatusCode()).isEqualTo(HttpStatus.CREATED);
            }
        }

        @Test
        @DisplayName("スロット更新_正常_200返却")
        void スロット更新_正常_200返却() {
            UpdateSlotRequest request = new UpdateSlotRequest(null, "更新枠", null, null, null, null, null, null, null, null, null);
            given(slotService.updateSlot(TEAM_ID, SLOT_ID, request))
                    .willReturn(createSlotResponse());

            ResponseEntity<ApiResponse<ReservationSlotResponse>> result =
                    controller.updateSlot(TEAM_ID, SLOT_ID, request);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        @Test
        @DisplayName("スロット削除_正常_204返却")
        void スロット削除_正常_204返却() {
            ResponseEntity<Void> result = controller.deleteSlot(TEAM_ID, SLOT_ID);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
            verify(slotService).deleteSlot(TEAM_ID, SLOT_ID);
        }

        @Test
        @DisplayName("スロットクローズ_正常_200返却")
        void スロットクローズ_正常_200返却() {
            CloseSlotRequest request = new CloseSlotRequest("MANUAL_CLOSE");
            given(slotService.closeSlot(TEAM_ID, SLOT_ID, request))
                    .willReturn(createSlotResponse());

            ResponseEntity<ApiResponse<ReservationSlotResponse>> result =
                    controller.closeSlot(TEAM_ID, SLOT_ID, request);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        @Test
        @DisplayName("スロット再開_正常_200返却")
        void スロット再開_正常_200返却() {
            given(slotService.reopenSlot(TEAM_ID, SLOT_ID))
                    .willReturn(createSlotResponse());

            ResponseEntity<ApiResponse<ReservationSlotResponse>> result =
                    controller.reopenSlot(TEAM_ID, SLOT_ID);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        }
    }

    // ========================================
    // TeamReservationLineController
    // ========================================

    @Nested
    @DisplayName("TeamReservationLineController")
    class TeamReservationLineControllerTests {

        @Mock
        private ReservationLineService lineService;

        @InjectMocks
        private TeamReservationLineController controller;

        @Test
        @DisplayName("予約ライン一覧取得_正常_200返却")
        void 予約ライン一覧取得_正常_200返却() {
            try (MockedStatic<SecurityUtils> mocked = mockStatic(SecurityUtils.class)) {
                mocked.when(SecurityUtils::getCurrentUserId).thenReturn(USER_ID);
                given(lineService.listLines(TEAM_ID, USER_ID))
                        .willReturn(List.of(createLineResponse()));

                ResponseEntity<ApiResponse<List<ReservationLineResponse>>> result =
                        controller.listLines(TEAM_ID);

                assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
                assertThat(result.getBody().getData()).hasSize(1);
            }
        }

        @Test
        @DisplayName("予約ライン作成_正常_201返却")
        void 予約ライン作成_正常_201返却() {
            CreateReservationLineRequest request = new CreateReservationLineRequest(
                    "一般予約", null, 1, null);
            given(lineService.createLine(TEAM_ID, request)).willReturn(createLineResponse());

            ResponseEntity<ApiResponse<ReservationLineResponse>> result =
                    controller.createLine(TEAM_ID, request);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        }

        @Test
        @DisplayName("予約ライン更新_正常_200返却")
        void 予約ライン更新_正常_200返却() {
            UpdateReservationLineRequest request = new UpdateReservationLineRequest(
                    "更新予約", null, null, true, null);
            given(lineService.updateLine(TEAM_ID, LINE_ID, request))
                    .willReturn(createLineResponse());

            ResponseEntity<ApiResponse<ReservationLineResponse>> result =
                    controller.updateLine(TEAM_ID, LINE_ID, request);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        @Test
        @DisplayName("予約ライン削除_正常_204返却")
        void 予約ライン削除_正常_204返却() {
            ResponseEntity<Void> result = controller.deleteLine(TEAM_ID, LINE_ID);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
            verify(lineService).deleteLine(TEAM_ID, LINE_ID);
        }
    }

    // ========================================
    // ReservationBusinessHourController
    // ========================================

    @Nested
    @DisplayName("ReservationBusinessHourController")
    class ReservationBusinessHourControllerTests {

        @Mock
        private ReservationBusinessHourService businessHourService;

        @Mock
        private com.mannschaft.app.reservation.service.ReservationTeamSettingService teamSettingService;

        @Mock
        private com.mannschaft.app.reservation.service.ReservationPolicyService policyService;

        @Mock
        private com.mannschaft.app.reservation.service.ReservationSlotTemplateService templateService;

        @Mock
        private com.mannschaft.app.reservation.service.ReservationViewAccessGuard viewAccessGuard;

        /** F03.4.5 §6.3: pending_expire 設定変更の監査ログ記録用（@InjectMocks の供給漏れ防止）。 */
        @Mock
        private com.mannschaft.app.auth.service.AuditLogService auditLogService;

        /** CMP-261225-0240 Q1: 呼び方以外の項目の予約管理の門（@InjectMocks の供給漏れ防止）。 */
        @Mock
        private com.mannschaft.app.reservation.service.ReservationManageAccessGate reservationManageAccessGate;

        @Mock private com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService scopeLifecycleLockService;
        @Mock private com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery teamLifecycleQuery;

        @InjectMocks
        private ReservationBusinessHourController controller;

        private com.mannschaft.app.reservation.entity.ReservationPolicyEntity defaultPolicy() {
            return com.mannschaft.app.reservation.entity.ReservationPolicyEntity.builder()
                    .teamId(TEAM_ID)
                    .build();
        }

        @Test
        @DisplayName("営業時間取得_正常_200返却")
        void 営業時間取得_正常_200返却() {
            try (MockedStatic<SecurityUtils> mocked = mockStatic(SecurityUtils.class)) {
                mocked.when(SecurityUtils::getCurrentUserId).thenReturn(USER_ID);
                given(businessHourService.getBusinessHours(TEAM_ID, USER_ID))
                        .willReturn(List.of(createBusinessHourResponse()));

                ResponseEntity<ApiResponse<List<BusinessHourResponse>>> result =
                        controller.getBusinessHours(TEAM_ID);

                assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
                assertThat(result.getBody().getData()).hasSize(1);
            }
        }

        @Test
        @DisplayName("営業時間一括更新_正常_200返却（BusinessHoursSaveResponse・生成カウント同梱）")
        void 営業時間一括更新_正常_200返却() {
            try (MockedStatic<SecurityUtils> mocked = mockStatic(SecurityUtils.class)) {
                mocked.when(SecurityUtils::getCurrentUserId).thenReturn(USER_ID);
                BusinessHoursUpdateRequest request = new BusinessHoursUpdateRequest(List.of());
                given(businessHourService.updateBusinessHours(TEAM_ID, request))
                        .willReturn(new com.mannschaft.app.reservation.dto.BusinessHoursUpdateOutcome(
                                List.of(createBusinessHourResponse()),
                                java.util.Set.of(com.mannschaft.app.reservation.ReservationDayOfWeek.MON)));
                given(templateService.generateForDaysOfWeek(
                        org.mockito.ArgumentMatchers.eq(TEAM_ID), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any()))
                        .willReturn(com.mannschaft.app.reservation.dto.GenerateSlotsResponse.builder()
                                .generatedCount(12).build());

                ResponseEntity<ApiResponse<com.mannschaft.app.reservation.dto.BusinessHoursSaveResponse>> result =
                        controller.updateBusinessHours(TEAM_ID, request);

                assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
                assertThat(result.getBody().getData().hours()).hasSize(1);
                assertThat(result.getBody().getData().generation().generatedCount()).isEqualTo(12);
                assertThat(result.getBody().getData().generation().failed()).isFalse();
            }
        }

        @Test
        @DisplayName("S-6③(部分失敗): 営業時間PUTで生成が先行チャンクcommit後に失敗しても 200＋generation.failed=true＋コミット済み件数(>0)")
        void 営業時間一括更新_部分失敗はコミット済み件数を報告() {
            try (MockedStatic<SecurityUtils> mocked = mockStatic(SecurityUtils.class)) {
                mocked.when(SecurityUtils::getCurrentUserId).thenReturn(USER_ID);
                BusinessHoursUpdateRequest request = new BusinessHoursUpdateRequest(List.of());
                given(businessHourService.updateBusinessHours(TEAM_ID, request))
                        .willReturn(new com.mannschaft.app.reservation.dto.BusinessHoursUpdateOutcome(
                                List.of(createBusinessHourResponse()),
                                java.util.Set.of(com.mannschaft.app.reservation.ReservationDayOfWeek.MON)));
                // 生成が 8 件コミット後に失敗（真の 0 ではない）
                given(templateService.generateForDaysOfWeek(
                        org.mockito.ArgumentMatchers.eq(TEAM_ID), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any()))
                        .willThrow(new com.mannschaft.app.reservation.service.SlotGenerationPartialException(
                                com.mannschaft.app.reservation.dto.GenerateSlotsResponse.builder()
                                        .generatedCount(8).build(),
                                new RuntimeException("チャンク途中でDB断")));

                ResponseEntity<ApiResponse<com.mannschaft.app.reservation.dto.BusinessHoursSaveResponse>> result =
                        controller.updateBusinessHours(TEAM_ID, request);

                assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
                assertThat(result.getBody().getData().generation().failed()).isTrue();
                // コミット済み分の実件数を報告する（0 で握り潰さない・§3.1 契約）
                assertThat(result.getBody().getData().generation().generatedCount()).isEqualTo(8);
            }
        }

        @Test
        @DisplayName("ブロック時間一覧取得_正常_200返却")
        void ブロック時間一覧取得_正常_200返却() {
            try (MockedStatic<SecurityUtils> mocked = mockStatic(SecurityUtils.class)) {
                mocked.when(SecurityUtils::getCurrentUserId).thenReturn(USER_ID);
                LocalDate from = LocalDate.now();
                LocalDate to = LocalDate.now().plusDays(30);
                given(businessHourService.listBlockedTimes(TEAM_ID, USER_ID, from, to))
                        .willReturn(List.of(createBlockedTimeResponse()));

                ResponseEntity<ApiResponse<List<BlockedTimeResponse>>> result =
                        controller.listBlockedTimes(TEAM_ID, from, to);

                assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
                assertThat(result.getBody().getData()).hasSize(1);
            }
        }

        @Test
        @DisplayName("ブロック時間作成_正常_201返却")
        void ブロック時間作成_正常_201返却() {
            try (MockedStatic<SecurityUtils> mocked = mockStatic(SecurityUtils.class)) {
                mocked.when(SecurityUtils::getCurrentUserId).thenReturn(USER_ID);
                BlockedTimeRequest request = new BlockedTimeRequest(
                        LocalDate.now(), LocalTime.of(12, 0), LocalTime.of(13, 0), "昼休憩", null, null);
                givenLiveTeam();
                given(businessHourService.createBlockedTime(eq(TEAM_ID),
                        org.mockito.ArgumentMatchers.argThat(value -> value.getAuthorizedTeam().teamId().equals(TEAM_ID)),
                        eq(USER_ID)))
                        .willReturn(createBlockedTimeResponse());

                ResponseEntity<ApiResponse<BlockedTimeResponse>> result =
                        controller.createBlockedTime(TEAM_ID, request);

                assertThat(result.getStatusCode()).isEqualTo(HttpStatus.CREATED);
            }
        }

        @Test
        @DisplayName("ブロック時間更新_正常_200返却")
        void ブロック時間更新_正常_200返却() {
            Long blockedId = 1L;
            BlockedTimeRequest request = new BlockedTimeRequest(
                    LocalDate.now(), LocalTime.of(12, 0), LocalTime.of(13, 0), "変更理由", null, null);
            try (MockedStatic<SecurityUtils> mocked = mockStatic(SecurityUtils.class)) {
                mocked.when(SecurityUtils::getCurrentUserId).thenReturn(USER_ID);
                givenLiveTeam();
                given(businessHourService.updateBlockedTime(eq(TEAM_ID), eq(blockedId),
                        org.mockito.ArgumentMatchers.argThat(value -> value.getAuthorizedTeam().teamId().equals(TEAM_ID))))
                        .willReturn(createBlockedTimeResponse());

                ResponseEntity<ApiResponse<BlockedTimeResponse>> result =
                        controller.updateBlockedTime(TEAM_ID, blockedId, request);

                assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
            }
        }

        @Test
        @DisplayName("ブロック時間削除_正常_204返却")
        void ブロック時間削除_正常_204返却() {
            Long blockedId = 1L;

            try (MockedStatic<SecurityUtils> mocked = mockStatic(SecurityUtils.class)) {
                mocked.when(SecurityUtils::getCurrentUserId).thenReturn(USER_ID);
                givenLiveTeam();
                ResponseEntity<Void> result = controller.deleteBlockedTime(TEAM_ID, blockedId);

                assertThat(result.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
                verify(businessHourService).deleteBlockedTime(TEAM_ID, blockedId, 0);
            }
        }

        @Test
        @DisplayName("ブロック時間の認可済みチームと削除世代はJSONで受け渡さない")
        void ブロック時間の削除世代はサーバー内だけで伝える() throws Exception {
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
            BlockedTimeRequest request = mapper.readValue("""
                    {"blockedDate":"2026-12-28","reason":"休業","authorizedTeam":{"teamId":1,"generation":99}}
                    """, BlockedTimeRequest.class);

            assertThat(request.getAuthorizedTeam()).isNull();
            assertThat(mapper.valueToTree(request.authorizedFor(TEAM_ID, 2)).has("authorizedTeam")).isFalse();
        }

        private void givenLiveTeam() {
            given(teamLifecycleQuery.readCommittedState(TEAM_ID))
                    .willReturn(java.util.Optional.of(new com.mannschaft.app.common.ScopeClosureState(false, 0)));
        }

        /** テスト用の team_setting 既定値エンティティ（allowPublicReservation=false / resourceNameType=DEFAULT）。 */
        private com.mannschaft.app.reservation.entity.ReservationTeamSettingEntity defaultTeamSetting() {
            return com.mannschaft.app.reservation.entity.ReservationTeamSettingEntity.builder()
                    .teamId(TEAM_ID)
                    .build();
        }

        @Test
        @DisplayName("予約設定取得_正常_200返却_公開フラグ含む")
        void 予約設定概要取得_正常_200返却() {
            try (MockedStatic<SecurityUtils> mocked = mockStatic(SecurityUtils.class)) {
                mocked.when(SecurityUtils::getCurrentUserId).thenReturn(USER_ID);
                given(businessHourService.hasBusinessHours(TEAM_ID)).willReturn(true);
                given(teamSettingService.getOrDefault(TEAM_ID)).willReturn(
                        com.mannschaft.app.reservation.entity.ReservationTeamSettingEntity.builder()
                                .teamId(TEAM_ID)
                                .allowPublicReservation(true)
                                .build());
                given(policyService.getOrDefault(TEAM_ID)).willReturn(defaultPolicy());

                ResponseEntity<ApiResponse<com.mannschaft.app.reservation.dto.ReservationSettingsResponse>> result =
                        controller.getSettings(TEAM_ID);

                assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
                com.mannschaft.app.reservation.dto.ReservationSettingsResponse data = result.getBody().getData();
                assertThat(data.getTeamId()).isEqualTo(TEAM_ID);
                assertThat(data.isHasBusinessHours()).isTrue();
                assertThat(data.isAllowPublicReservation()).isTrue();
            }
        }

        @Test
        @DisplayName("予約設定取得_policy無し_既定値AUTO/24/24,1を返す")
        void 予約設定取得_policy無し_既定値() {
            try (MockedStatic<SecurityUtils> mocked = mockStatic(SecurityUtils.class)) {
                mocked.when(SecurityUtils::getCurrentUserId).thenReturn(USER_ID);
                given(businessHourService.hasBusinessHours(TEAM_ID)).willReturn(false);
                given(teamSettingService.getOrDefault(TEAM_ID)).willReturn(defaultTeamSetting());
                // getOrDefault は policy 無しでも既定値の未永続エンティティを返す。
                given(policyService.getOrDefault(TEAM_ID)).willReturn(defaultPolicy());

                ResponseEntity<ApiResponse<com.mannschaft.app.reservation.dto.ReservationSettingsResponse>> result =
                        controller.getSettings(TEAM_ID);

                com.mannschaft.app.reservation.dto.ReservationSettingsResponse data = result.getBody().getData();
                assertThat(data.getApprovalMode()).isEqualTo(com.mannschaft.app.reservation.ApprovalMode.AUTO);
                assertThat(data.getCancelDeadlineHours()).isEqualTo(24);
                assertThat(data.getRemindBeforeHours()).isEqualTo("24,1");
            }
        }

        @Test
        @DisplayName("予約設定取得_team_setting無し_既定値resourceNameType=DEFAULT_customはnullを返す")
        void 予約設定取得_呼称既定値() {
            try (MockedStatic<SecurityUtils> mocked = mockStatic(SecurityUtils.class)) {
                mocked.when(SecurityUtils::getCurrentUserId).thenReturn(USER_ID);
                given(businessHourService.hasBusinessHours(TEAM_ID)).willReturn(false);
                given(teamSettingService.getOrDefault(TEAM_ID)).willReturn(defaultTeamSetting());
                given(policyService.getOrDefault(TEAM_ID)).willReturn(defaultPolicy());

                ResponseEntity<ApiResponse<com.mannschaft.app.reservation.dto.ReservationSettingsResponse>> result =
                        controller.getSettings(TEAM_ID);

                com.mannschaft.app.reservation.dto.ReservationSettingsResponse data = result.getBody().getData();
                assertThat(data.getResourceNameType())
                        .isEqualTo(com.mannschaft.app.reservation.ReservationResourceNameType.DEFAULT);
                assertThat(data.getResourceNameCustom()).isNull();
            }
        }

        @Test
        @DisplayName("予約設定更新_公開フラグのみ_upsert委譲_policyと呼称は触らない")
        void 予約公開設定更新_正常_200返却() {
            try (MockedStatic<SecurityUtils> mocked = mockStatic(SecurityUtils.class)) {
                mocked.when(SecurityUtils::getCurrentUserId).thenReturn(USER_ID);
                com.mannschaft.app.reservation.dto.UpdateReservationSettingRequest request =
                        new com.mannschaft.app.reservation.dto.UpdateReservationSettingRequest(
                                true, null, null, null, null, null, null, null);
                given(businessHourService.hasBusinessHours(TEAM_ID)).willReturn(false);
                given(teamSettingService.getOrDefault(TEAM_ID)).willReturn(
                        com.mannschaft.app.reservation.entity.ReservationTeamSettingEntity.builder()
                                .teamId(TEAM_ID)
                                .allowPublicReservation(true)
                                .build());
                given(policyService.getOrDefault(TEAM_ID)).willReturn(defaultPolicy());

                ResponseEntity<ApiResponse<com.mannschaft.app.reservation.dto.ReservationSettingsResponse>> result =
                        controller.updateReservationSetting(TEAM_ID, request);

                assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
                assertThat(result.getBody().getData().isAllowPublicReservation()).isTrue();
                // 公開フラグは呼び方以外の項目なので、書き込みの前に予約管理の門を通す（CMP-261225-0240 Q1）
                verify(reservationManageAccessGate).requireManage(USER_ID, TEAM_ID);
                verify(teamSettingService).updateAllowPublic(TEAM_ID, true);
                // policy フィールドが全て null なので updatePolicy は呼ばれない（据え置き）。
                org.mockito.Mockito.verify(policyService, org.mockito.Mockito.never())
                        .updatePolicy(any(), any(), any(), any(), any(), any());
                // 呼称フィールドが全て null なので updateResourceName は呼ばれない（据え置き）。
                org.mockito.Mockito.verify(teamSettingService, org.mockito.Mockito.never())
                        .updateResourceName(any(), any(), any());
            }
        }

        @Test
        @DisplayName("予約設定更新_承認モード等_policyへupsert委譲しGETに反映")
        void 予約設定更新_ポリシー更新_委譲() {
            try (MockedStatic<SecurityUtils> mocked = mockStatic(SecurityUtils.class)) {
                mocked.when(SecurityUtils::getCurrentUserId).thenReturn(USER_ID);
                com.mannschaft.app.reservation.dto.UpdateReservationSettingRequest request =
                        new com.mannschaft.app.reservation.dto.UpdateReservationSettingRequest(
                                null, com.mannschaft.app.reservation.ApprovalMode.MANUAL, 48, "72,24,1",
                                null, null, null, null);
                given(businessHourService.hasBusinessHours(TEAM_ID)).willReturn(false);
                given(teamSettingService.getOrDefault(TEAM_ID)).willReturn(defaultTeamSetting());
                given(policyService.getOrDefault(TEAM_ID)).willReturn(
                        com.mannschaft.app.reservation.entity.ReservationPolicyEntity.builder()
                                .teamId(TEAM_ID)
                                .approvalMode(com.mannschaft.app.reservation.ApprovalMode.MANUAL)
                                .cancelDeadlineHours(48)
                                .remindBeforeHours("72,24,1")
                                .build());

                ResponseEntity<ApiResponse<com.mannschaft.app.reservation.dto.ReservationSettingsResponse>> result =
                        controller.updateReservationSetting(TEAM_ID, request);

                assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
                com.mannschaft.app.reservation.dto.ReservationSettingsResponse data = result.getBody().getData();
                assertThat(data.getApprovalMode()).isEqualTo(com.mannschaft.app.reservation.ApprovalMode.MANUAL);
                assertThat(data.getCancelDeadlineHours()).isEqualTo(48);
                assertThat(data.getRemindBeforeHours()).isEqualTo("72,24,1");
                verify(policyService).updatePolicy(
                        TEAM_ID, com.mannschaft.app.reservation.ApprovalMode.MANUAL, 48, "72,24,1", null, null);
                // 公開フラグ null なので allow_public は触らない。
                org.mockito.Mockito.verify(teamSettingService, org.mockito.Mockito.never())
                        .updateAllowPublic(org.mockito.ArgumentMatchers.anyLong(),
                                org.mockito.ArgumentMatchers.anyBoolean());
                // 呼称フィールドも null なので updateResourceName は呼ばれない。
                org.mockito.Mockito.verify(teamSettingService, org.mockito.Mockito.never())
                        .updateResourceName(any(), any(), any());
            }
        }

        @Test
        @DisplayName("予約設定更新_呼称指定_updateResourceNameへ委譲しGETに反映")
        void 予約設定更新_呼称更新_委譲() {
            try (MockedStatic<SecurityUtils> mocked = mockStatic(SecurityUtils.class)) {
                mocked.when(SecurityUtils::getCurrentUserId).thenReturn(USER_ID);
                com.mannschaft.app.reservation.dto.UpdateReservationSettingRequest request =
                        new com.mannschaft.app.reservation.dto.UpdateReservationSettingRequest(
                                null, null, null, null,
                                com.mannschaft.app.reservation.ReservationResourceNameType.SEAT, null, null, null);
                given(businessHourService.hasBusinessHours(TEAM_ID)).willReturn(false);
                given(policyService.getOrDefault(TEAM_ID)).willReturn(defaultPolicy());
                given(teamSettingService.getOrDefault(TEAM_ID)).willReturn(
                        com.mannschaft.app.reservation.entity.ReservationTeamSettingEntity.builder()
                                .teamId(TEAM_ID)
                                .resourceNameType(com.mannschaft.app.reservation.ReservationResourceNameType.SEAT)
                                .build());

                ResponseEntity<ApiResponse<com.mannschaft.app.reservation.dto.ReservationSettingsResponse>> result =
                        controller.updateReservationSetting(TEAM_ID, request);

                assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
                com.mannschaft.app.reservation.dto.ReservationSettingsResponse data = result.getBody().getData();
                assertThat(data.getResourceNameType())
                        .isEqualTo(com.mannschaft.app.reservation.ReservationResourceNameType.SEAT);
                verify(teamSettingService).updateResourceName(
                        TEAM_ID, com.mannschaft.app.reservation.ReservationResourceNameType.SEAT, null);
                // allow_public/policy は触らない。
                org.mockito.Mockito.verify(teamSettingService, org.mockito.Mockito.never())
                        .updateAllowPublic(org.mockito.ArgumentMatchers.anyLong(),
                                org.mockito.ArgumentMatchers.anyBoolean());
                org.mockito.Mockito.verify(policyService, org.mockito.Mockito.never())
                        .updatePolicy(any(), any(), any(), any(), any(), any());
            }
        }

        @Test
        @DisplayName("予約設定更新_管理者限定_PreAuthorize宣言を検証")
        void 予約公開設定更新_管理者限定宣言() throws NoSuchMethodException {
            // @PreAuthorize の SpEL が 管理者＋副管理者（isScopeAdmin）であることを宣言レベルで保証する。
            // F03.4 認可漏れ根治で isScopeStrictAdmin（ADMIN のみ）→ isScopeAdmin（ADMIN+DEPUTY_ADMIN）へ揃えた。
            // CMP-261225-0240 Q1: これは呼び方の腕（在籍中の ADMIN / DEPUTY_ADMIN。検分指摘 2 で在籍を要求）。
            // 呼び方以外の項目は本体で予約管理の門（requireManage）を通す。
            // 実際の認可強制は @EnableMethodSecurity + AccessGuard（AccessGuardTest で検証済み）が担う。
            java.lang.reflect.Method method = ReservationBusinessHourController.class.getMethod(
                    "updateReservationSetting", Long.class,
                    com.mannschaft.app.reservation.dto.UpdateReservationSettingRequest.class);
            org.springframework.security.access.prepost.PreAuthorize preAuthorize =
                    method.getAnnotation(org.springframework.security.access.prepost.PreAuthorize.class);
            assertThat(preAuthorize).isNotNull();
            assertThat(preAuthorize.value())
                    .isEqualTo("@reservationManageAccessGate.canEditResourceName(authentication, #teamId)");
        }
    }

    // ========================================
    // ReservationCommonController
    // ========================================

    @Nested
    @DisplayName("ReservationCommonController")
    class ReservationCommonControllerTests {

        @Mock
        private ReservationService reservationService;

        @InjectMocks
        private ReservationCommonController controller;

        @Test
        @DisplayName("マイ予約一覧取得_正常_200返却")
        void マイ予約一覧取得_正常_200返却() {
            try (MockedStatic<SecurityUtils> mocked = mockStatic(SecurityUtils.class)) {
                mocked.when(SecurityUtils::getCurrentUserId).thenReturn(USER_ID);
                given(reservationService.listMyReservations(USER_ID))
                        .willReturn(List.of(createReservationResponse()));

                ResponseEntity<ApiResponse<List<ReservationResponse>>> result =
                        controller.listMyReservations();

                assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
                assertThat(result.getBody().getData()).hasSize(1);
            }
        }

        @Test
        @DisplayName("直近の予約一覧取得_正常_200返却")
        void 直近の予約一覧取得_正常_200返却() {
            try (MockedStatic<SecurityUtils> mocked = mockStatic(SecurityUtils.class)) {
                mocked.when(SecurityUtils::getCurrentUserId).thenReturn(USER_ID);
                given(reservationService.listUpcomingReservations(USER_ID))
                        .willReturn(List.of(createReservationResponse()));

                ResponseEntity<ApiResponse<List<ReservationResponse>>> result =
                        controller.listUpcomingReservations();

                assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
                assertThat(result.getBody().getData()).hasSize(1);
            }
        }

        @Test
        @DisplayName("マイ予約キャンセル_正常_200返却")
        void マイ予約キャンセル_正常_200返却() {
            try (MockedStatic<SecurityUtils> mocked = mockStatic(SecurityUtils.class)) {
                mocked.when(SecurityUtils::getCurrentUserId).thenReturn(USER_ID);
                CancelReservationRequest request = new CancelReservationRequest("都合により", null);
                given(reservationService.cancelByUser(USER_ID, RESERVATION_ID, request))
                        .willReturn(createReservationResponse());

                ResponseEntity<ApiResponse<ReservationResponse>> result =
                        controller.cancelMyReservation(RESERVATION_ID, request);

                assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
            }
        }
    }
}
