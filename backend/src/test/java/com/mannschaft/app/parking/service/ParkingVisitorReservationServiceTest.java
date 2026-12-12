package com.mannschaft.app.parking.service;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.parking.ParkingMapper;
import com.mannschaft.app.parking.SpaceType;
import com.mannschaft.app.parking.VisitorReservationStatus;
import com.mannschaft.app.parking.dto.AvailabilityResponse;
import com.mannschaft.app.parking.dto.CreateVisitorReservationRequest;
import com.mannschaft.app.parking.dto.VisitorReservationResponse;
import com.mannschaft.app.parking.entity.ParkingSettingsEntity;
import com.mannschaft.app.parking.entity.ParkingSpaceEntity;
import com.mannschaft.app.parking.entity.ParkingVisitorReservationEntity;
import com.mannschaft.app.parking.repository.ParkingSettingsRepository;
import com.mannschaft.app.parking.repository.ParkingSpaceRepository;
import com.mannschaft.app.parking.repository.ParkingVisitorReservationRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link ParkingVisitorReservationService} の単体テスト。
 * 来場者予約の作成・承認・拒否・チェックイン・完了・キャンセル・空き確認ロジックを検証する。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ParkingVisitorReservationService 単体テスト")
class ParkingVisitorReservationServiceTest {

    @Mock
    private ParkingVisitorReservationRepository reservationRepository;

    @Mock
    private ParkingSpaceRepository spaceRepository;

    @Mock
    private ParkingSettingsRepository settingsRepository;

    @Mock
    private ParkingMapper parkingMapper;

    @Mock
    private ScopeContentAccessGate scopeContentAccessGate;

    @Mock
    private Clock wallClock;

    @InjectMocks
    private ParkingVisitorReservationService parkingVisitorReservationService;

    // ========================================
    // テスト用定数・ヘルパー
    // ========================================

    private static final Long SPACE_ID = 1L;
    private static final Long USER_ID = 100L;
    private static final Long SCOPE_ID = 10L;
    private static final Long RESERVATION_ID = 20L;
    private static final Long APPROVER_ID = 50L;
    private static final String SCOPE_TYPE = "TEAM";
    private static final LocalDate TODAY = LocalDate.of(2026, 3, 15);
    private static final Instant CURRENT_INSTANT = TODAY
            .atStartOfDay(UserZoneLocalDateTimeParser.SERVER_ZONE)
            .toInstant();
    private static final LocalDate RESERVED_DATE = LocalDate.of(2026, 4, 1);

    @BeforeEach
    void setUpWallClock() {
        lenient().when(wallClock.instant()).thenReturn(CURRENT_INSTANT);
        lenient().when(wallClock.getZone()).thenReturn(UserZoneLocalDateTimeParser.SERVER_ZONE);
    }

    private ParkingSettingsEntity createDefaultSettings() {
        return ParkingSettingsEntity.builder()
                .scopeType(SCOPE_TYPE)
                .scopeId(SCOPE_ID)
                .build();
    }

    private ParkingSettingsEntity createSettingsNoApproval() {
        ParkingSettingsEntity settings = ParkingSettingsEntity.builder()
                .scopeType(SCOPE_TYPE)
                .scopeId(SCOPE_ID)
                .build();
        settings.update(1, 2, 30, false);
        return settings;
    }

    private CreateVisitorReservationRequest createValidRequest() {
        return new CreateVisitorReservationRequest(
                SPACE_ID, "来場者名", "品川300あ1234",
                RESERVED_DATE, LocalTime.of(10, 0), LocalTime.of(12, 0), "訪問目的");
    }

    private ParkingVisitorReservationEntity createPendingReservation() {
        return ParkingVisitorReservationEntity.builder()
                .spaceId(SPACE_ID)
                .reservedBy(USER_ID)
                .visitorName("来場者名")
                .reservedDate(RESERVED_DATE)
                .timeFrom(LocalTime.of(10, 0))
                .timeTo(LocalTime.of(12, 0))
                .status(VisitorReservationStatus.PENDING_APPROVAL)
                .build();
    }

    private ParkingVisitorReservationEntity createConfirmedReservation() {
        ParkingVisitorReservationEntity entity = createPendingReservation();
        entity.approve(APPROVER_ID);
        return entity;
    }

    private ParkingVisitorReservationEntity createCheckedInReservation() {
        ParkingVisitorReservationEntity entity = createConfirmedReservation();
        entity.checkIn();
        return entity;
    }

    private ParkingSpaceEntity createSpaceInScope() {
        return ParkingSpaceEntity.builder()
                .scopeType(SCOPE_TYPE)
                .scopeId(SCOPE_ID)
                .spaceNumber("V-001")
                .spaceType(SpaceType.VISITOR)
                .createdBy(1L)
                .build();
    }

    // ========================================
    // list
    // ========================================

    @Nested
    @DisplayName("list")
    class List_ {

        @Test
        @DisplayName("正常系: spaceIdsが空の場合空ページが返る")
        void list_spaceIds空_空ページが返る() {
            // Given
            Pageable pageable = PageRequest.of(0, 10);

            // When
            Page<VisitorReservationResponse> result = parkingVisitorReservationService.list(List.of(), USER_ID, true, null, pageable);

            // Then
            assertThat(result).isEmpty();
        }

        @Test
        @DisplayName("正常系: 日付指定ありで絞り込みできる")
        void list_日付指定あり_絞り込み取得() {
            // Given
            Pageable pageable = PageRequest.of(0, 10);
            List<Long> spaceIds = List.of(SPACE_ID);
            given(reservationRepository.findBySpaceIdInAndReservedDate(spaceIds, RESERVED_DATE, pageable))
                    .willReturn(new PageImpl<>(List.of(createPendingReservation())));
            given(parkingMapper.toVisitorReservationResponse(any())).willReturn(null);

            // When
            Page<VisitorReservationResponse> result = parkingVisitorReservationService.list(spaceIds, USER_ID, true, RESERVED_DATE, pageable);

            // Then
            assertThat(result.getContent()).hasSize(1);
        }

        @Test
        @DisplayName("正常系: 日付指定なしで全件取得できる")
        void list_日付指定なし_全件取得() {
            // Given
            Pageable pageable = PageRequest.of(0, 10);
            List<Long> spaceIds = List.of(SPACE_ID);
            given(reservationRepository.findBySpaceIdIn(spaceIds, pageable))
                    .willReturn(new PageImpl<>(List.of(createPendingReservation())));
            given(parkingMapper.toVisitorReservationResponse(any())).willReturn(null);

            // When
            Page<VisitorReservationResponse> result = parkingVisitorReservationService.list(spaceIds, USER_ID, true, null, pageable);

            // Then
            assertThat(result.getContent()).hasSize(1);
        }

        @Test
        @DisplayName("正常系: 全件閲覧不可なら日付指定なしでも本人分だけを DB で取得する（CMP-261202-0039）")
        void list_本人限定_日付指定なし() {
            // Given
            Pageable pageable = PageRequest.of(0, 10);
            List<Long> spaceIds = List.of(SPACE_ID);
            given(reservationRepository.findBySpaceIdInAndReservedBy(spaceIds, USER_ID, pageable))
                    .willReturn(new PageImpl<>(List.of(createPendingReservation())));
            given(parkingMapper.toVisitorReservationResponse(any())).willReturn(null);

            // When
            Page<VisitorReservationResponse> result = parkingVisitorReservationService.list(spaceIds, USER_ID, false, null, pageable);

            // Then
            assertThat(result.getContent()).hasSize(1);
            verify(reservationRepository, never()).findBySpaceIdIn(any(), any());
        }

        @Test
        @DisplayName("正常系: 全件閲覧不可なら日付指定ありでも本人分だけを DB で取得する（CMP-261202-0039）")
        void list_本人限定_日付指定あり() {
            // Given
            Pageable pageable = PageRequest.of(0, 10);
            List<Long> spaceIds = List.of(SPACE_ID);
            given(reservationRepository.findBySpaceIdInAndReservedDateAndReservedBy(spaceIds, RESERVED_DATE, USER_ID, pageable))
                    .willReturn(new PageImpl<>(List.of(createPendingReservation())));
            given(parkingMapper.toVisitorReservationResponse(any())).willReturn(null);

            // When
            Page<VisitorReservationResponse> result = parkingVisitorReservationService.list(spaceIds, USER_ID, false, RESERVED_DATE, pageable);

            // Then
            assertThat(result.getContent()).hasSize(1);
            verify(reservationRepository, never()).findBySpaceIdInAndReservedDate(any(), any(), any());
        }
    }

    // ========================================
    // getDetail
    // ========================================

    @Nested
    @DisplayName("getDetail")
    class GetDetail {

        @Test
        @DisplayName("正常系: 予約詳細が取得できる")
        void getDetail_正常_詳細取得() {
            // Given
            given(reservationRepository.findById(RESERVATION_ID))
                    .willReturn(Optional.of(createPendingReservation()));
            given(spaceRepository.findByIdAndScopeTypeAndScopeId(SPACE_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createSpaceInScope()));
            given(parkingMapper.toVisitorReservationResponse(any())).willReturn(null);

            // When
            parkingVisitorReservationService.getDetail(SCOPE_TYPE, SCOPE_ID, RESERVATION_ID, USER_ID, true);

            // Then
            verify(reservationRepository).findById(RESERVATION_ID);
        }

        @Test
        @DisplayName("異常系: 予約が見つからない場合PARKING_006例外")
        void getDetail_不在_PARKING006例外() {
            // Given
            given(reservationRepository.findById(RESERVATION_ID)).willReturn(Optional.empty());

            // When / Then
            assertThatThrownBy(() -> parkingVisitorReservationService.getDetail(SCOPE_TYPE, SCOPE_ID, RESERVATION_ID, USER_ID, true))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("PARKING_006"));
        }

        @Test
        @DisplayName("異常系: 全件閲覧不可の利用者が他人の予約を引くと不在と同じPARKING_006例外（CMP-261202-0039）")
        void getDetail_他人の予約_本人限定_PARKING006例外() {
            // Given
            given(reservationRepository.findById(RESERVATION_ID))
                    .willReturn(Optional.of(createPendingReservation())); // reservedBy=USER_ID
            given(spaceRepository.findByIdAndScopeTypeAndScopeId(SPACE_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createSpaceInScope()));

            // When / Then
            assertThatThrownBy(() -> parkingVisitorReservationService.getDetail(SCOPE_TYPE, SCOPE_ID, RESERVATION_ID, 999L, false))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("PARKING_006"));
        }

        @Test
        @DisplayName("正常系: 全件閲覧不可でも本人の予約は取得できる（CMP-261202-0039）")
        void getDetail_本人の予約_本人限定_取得() {
            // Given
            given(reservationRepository.findById(RESERVATION_ID))
                    .willReturn(Optional.of(createPendingReservation())); // reservedBy=USER_ID
            given(spaceRepository.findByIdAndScopeTypeAndScopeId(SPACE_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createSpaceInScope()));
            given(parkingMapper.toVisitorReservationResponse(any())).willReturn(null);

            // When
            parkingVisitorReservationService.getDetail(SCOPE_TYPE, SCOPE_ID, RESERVATION_ID, USER_ID, false);

            // Then
            verify(parkingMapper).toVisitorReservationResponse(any());
        }

        @Test
        @DisplayName("異常系: 他スコープの予約はPARKING_006例外（BOLA・PII越境防止）")
        void getDetail_他スコープ_PARKING006例外() {
            // Given
            given(reservationRepository.findById(RESERVATION_ID))
                    .willReturn(Optional.of(createPendingReservation()));
            given(spaceRepository.findByIdAndScopeTypeAndScopeId(SPACE_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.empty());

            // When / Then
            assertThatThrownBy(() -> parkingVisitorReservationService.getDetail(SCOPE_TYPE, SCOPE_ID, RESERVATION_ID, USER_ID, true))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("PARKING_006"));
        }
    }

    // ========================================
    // create
    // ========================================

    @Nested
    @DisplayName("create")
    class Create {

        @BeforeEach
        void setUpSpaceInScope() {
            given(spaceRepository.findByIdAndScopeTypeAndScopeId(SPACE_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createSpaceInScope().toBuilder().id(SPACE_ID).build()));
        }

        @Test
        @DisplayName("正常系: 承認必要な設定で予約がPENDING_APPROVALで作成される")
        void create_承認必要_PENDING_APPROVALで作成() {
            // Given
            given(settingsRepository.findByScopeTypeAndScopeId(SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createDefaultSettings()));
            given(reservationRepository.countByReservedByAndReservedDateAndStatusNotIn(eq(USER_ID), eq(RESERVED_DATE), anyList()))
                    .willReturn(0L);
            given(reservationRepository.findBySpaceIdAndReservedDateAndStatusNotIn(eq(SPACE_ID), eq(RESERVED_DATE), anyList()))
                    .willReturn(List.of());
            given(reservationRepository.save(any())).willAnswer(inv -> inv.getArgument(0));
            given(parkingMapper.toVisitorReservationResponse(any())).willReturn(null);

            // When
            parkingVisitorReservationService.create(SCOPE_TYPE, SCOPE_ID, USER_ID, createValidRequest());

            // Then
            verify(reservationRepository).save(any(ParkingVisitorReservationEntity.class));
        }

        @Test
        @DisplayName("正常系: 承認不要な設定で予約がCONFIRMEDで作成される")
        void create_承認不要_CONFIRMEDで作成() {
            // Given
            given(settingsRepository.findByScopeTypeAndScopeId(SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createSettingsNoApproval()));
            given(reservationRepository.countByReservedByAndReservedDateAndStatusNotIn(eq(USER_ID), eq(RESERVED_DATE), anyList()))
                    .willReturn(0L);
            given(reservationRepository.findBySpaceIdAndReservedDateAndStatusNotIn(eq(SPACE_ID), eq(RESERVED_DATE), anyList()))
                    .willReturn(List.of());
            given(reservationRepository.save(any())).willAnswer(inv -> inv.getArgument(0));
            given(parkingMapper.toVisitorReservationResponse(any())).willReturn(null);

            // When
            parkingVisitorReservationService.create(SCOPE_TYPE, SCOPE_ID, USER_ID, createValidRequest());

            // Then
            verify(reservationRepository).save(any(ParkingVisitorReservationEntity.class));
        }

        @Test
        @DisplayName("異常系: 予約日が範囲外でPARKING_017例外")
        void create_日数超過_PARKING017例外() {
            // Given
            ParkingSettingsEntity settings = createDefaultSettings();
            given(settingsRepository.findByScopeTypeAndScopeId(SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(settings));
            CreateVisitorReservationRequest request = new CreateVisitorReservationRequest(
                    SPACE_ID, "来場者名", null,
                    LocalDate.now().plusDays(60), // 30日超過
                    LocalTime.of(10, 0), LocalTime.of(12, 0), null);

            // When / Then
            assertThatThrownBy(() -> parkingVisitorReservationService.create(SCOPE_TYPE, SCOPE_ID, USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("PARKING_017"));
        }

        @Test
        @DisplayName("異常系: 時刻が30分単位でない場合PARKING_034例外")
        void create_時刻非30分単位_PARKING034例外() {
            // Given
            given(settingsRepository.findByScopeTypeAndScopeId(SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createDefaultSettings()));
            CreateVisitorReservationRequest request = new CreateVisitorReservationRequest(
                    SPACE_ID, "来場者名", null,
                    RESERVED_DATE,
                    LocalTime.of(10, 15), // 30分単位でない
                    LocalTime.of(12, 0), null);

            // When / Then
            assertThatThrownBy(() -> parkingVisitorReservationService.create(SCOPE_TYPE, SCOPE_ID, USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("PARKING_034"));
        }

        @Test
        @DisplayName("異常系: 開始時刻が終了時刻以降の場合PARKING_034例外")
        void create_時刻逆転_PARKING034例外() {
            // Given
            given(settingsRepository.findByScopeTypeAndScopeId(SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createDefaultSettings()));
            CreateVisitorReservationRequest request = new CreateVisitorReservationRequest(
                    SPACE_ID, "来場者名", null,
                    RESERVED_DATE,
                    LocalTime.of(14, 0), LocalTime.of(10, 0), null);

            // When / Then
            assertThatThrownBy(() -> parkingVisitorReservationService.create(SCOPE_TYPE, SCOPE_ID, USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("PARKING_034"));
        }

        @Test
        @DisplayName("異常系: 1日あたり上限超過でPARKING_016例外")
        void create_上限超過_PARKING016例外() {
            // Given
            given(settingsRepository.findByScopeTypeAndScopeId(SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createDefaultSettings()));
            given(reservationRepository.countByReservedByAndReservedDateAndStatusNotIn(eq(USER_ID), eq(RESERVED_DATE), anyList()))
                    .willReturn(2L); // デフォルト上限2

            // When / Then
            assertThatThrownBy(() -> parkingVisitorReservationService.create(SCOPE_TYPE, SCOPE_ID, USER_ID, createValidRequest()))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("PARKING_016"));
        }

        @Test
        @DisplayName("異常系: 時間帯重複でPARKING_018例外")
        void create_時間帯重複_PARKING018例外() {
            // Given
            given(settingsRepository.findByScopeTypeAndScopeId(SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createDefaultSettings()));
            given(reservationRepository.countByReservedByAndReservedDateAndStatusNotIn(eq(USER_ID), eq(RESERVED_DATE), anyList()))
                    .willReturn(0L);
            ParkingVisitorReservationEntity existingReservation = ParkingVisitorReservationEntity.builder()
                    .spaceId(SPACE_ID)
                    .reservedBy(99L)
                    .reservedDate(RESERVED_DATE)
                    .timeFrom(LocalTime.of(11, 0))
                    .timeTo(LocalTime.of(13, 0))
                    .build();
            given(reservationRepository.findBySpaceIdAndReservedDateAndStatusNotIn(eq(SPACE_ID), eq(RESERVED_DATE), anyList()))
                    .willReturn(List.of(existingReservation));

            // When / Then
            assertThatThrownBy(() -> parkingVisitorReservationService.create(SCOPE_TYPE, SCOPE_ID, USER_ID, createValidRequest()))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("PARKING_018"));
        }

        @Test
        @DisplayName("境界値: 時間帯が隣接する場合重複しない")
        void create_時間帯隣接_重複しない() {
            // Given
            given(settingsRepository.findByScopeTypeAndScopeId(SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createDefaultSettings()));
            given(reservationRepository.countByReservedByAndReservedDateAndStatusNotIn(eq(USER_ID), eq(RESERVED_DATE), anyList()))
                    .willReturn(0L);
            ParkingVisitorReservationEntity existingReservation = ParkingVisitorReservationEntity.builder()
                    .spaceId(SPACE_ID)
                    .reservedBy(99L)
                    .reservedDate(RESERVED_DATE)
                    .timeFrom(LocalTime.of(12, 0)) // 10:00-12:00 と 12:00-14:00 は隣接
                    .timeTo(LocalTime.of(14, 0))
                    .build();
            given(reservationRepository.findBySpaceIdAndReservedDateAndStatusNotIn(eq(SPACE_ID), eq(RESERVED_DATE), anyList()))
                    .willReturn(List.of(existingReservation));
            given(reservationRepository.save(any())).willAnswer(inv -> inv.getArgument(0));
            given(parkingMapper.toVisitorReservationResponse(any())).willReturn(null);

            // When
            parkingVisitorReservationService.create(SCOPE_TYPE, SCOPE_ID, USER_ID, createValidRequest());

            // Then
            verify(reservationRepository).save(any(ParkingVisitorReservationEntity.class));
        }

        @Test
        @DisplayName("正常系: 設定が存在しない場合デフォルト設定で作成される")
        void create_設定不在_デフォルト設定で作成() {
            // Given
            given(settingsRepository.findByScopeTypeAndScopeId(SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.empty());
            given(reservationRepository.countByReservedByAndReservedDateAndStatusNotIn(eq(USER_ID), eq(RESERVED_DATE), anyList()))
                    .willReturn(0L);
            given(reservationRepository.findBySpaceIdAndReservedDateAndStatusNotIn(eq(SPACE_ID), eq(RESERVED_DATE), anyList()))
                    .willReturn(List.of());
            given(reservationRepository.save(any())).willAnswer(inv -> inv.getArgument(0));
            given(parkingMapper.toVisitorReservationResponse(any())).willReturn(null);

            // When
            parkingVisitorReservationService.create(SCOPE_TYPE, SCOPE_ID, USER_ID, createValidRequest());

            // Then
            verify(reservationRepository).save(any(ParkingVisitorReservationEntity.class));
        }
    }

    // ========================================
    // approve
    // ========================================

    @Nested
    @DisplayName("approve")
    class Approve {

        @Test
        @DisplayName("正常系: 予約が承認される")
        void approve_正常_承認される() {
            // Given
            ParkingVisitorReservationEntity entity = createPendingReservation();
            given(reservationRepository.findById(RESERVATION_ID)).willReturn(Optional.of(entity));
            given(spaceRepository.findByIdAndScopeTypeAndScopeId(SPACE_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createSpaceInScope()));
            given(reservationRepository.save(any())).willAnswer(inv -> inv.getArgument(0));
            given(parkingMapper.toVisitorReservationResponse(any())).willReturn(null);

            // When
            parkingVisitorReservationService.approve(SCOPE_TYPE, SCOPE_ID, RESERVATION_ID, APPROVER_ID, true, false);

            // Then
            assertThat(entity.getStatus()).isEqualTo(VisitorReservationStatus.CONFIRMED);
            assertThat(entity.getApprovedBy()).isEqualTo(APPROVER_ID);
        }

        @Test
        @DisplayName("異常系: PENDING_APPROVAL以外でPARKING_023例外")
        void approve_CONFIRMED状態_PARKING023例外() {
            // Given
            ParkingVisitorReservationEntity entity = createConfirmedReservation();
            given(reservationRepository.findById(RESERVATION_ID)).willReturn(Optional.of(entity));
            given(spaceRepository.findByIdAndScopeTypeAndScopeId(SPACE_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createSpaceInScope()));

            // When / Then
            assertThatThrownBy(() -> parkingVisitorReservationService.approve(SCOPE_TYPE, SCOPE_ID, RESERVATION_ID, APPROVER_ID, true, false))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("PARKING_023"));
        }

        @Test
        @DisplayName("異常系: 予約者本人の承認で他の承認権限者がいれば PARKING_036・状態は変わらない（CMP-261209-0947）")
        void approve_本人かつ他の権限者あり_PARKING036例外() {
            ParkingVisitorReservationEntity entity = createPendingReservation();
            given(reservationRepository.findById(RESERVATION_ID)).willReturn(Optional.of(entity));
            given(spaceRepository.findByIdAndScopeTypeAndScopeId(SPACE_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createSpaceInScope()));

            assertThatThrownBy(() -> parkingVisitorReservationService.approve(SCOPE_TYPE, SCOPE_ID, RESERVATION_ID, USER_ID, true, true))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("PARKING_036"));
            assertThat(entity.getStatus()).isEqualTo(VisitorReservationStatus.PENDING_APPROVAL);
            verify(reservationRepository, never()).save(any());
        }

        @Test
        @DisplayName("正常系: 予約者本人でも他の承認権限者がいなければ承認できる（CMP-261209-0947）")
        void approve_本人かつ唯一の権限者_承認される() {
            ParkingVisitorReservationEntity entity = createPendingReservation();
            given(reservationRepository.findById(RESERVATION_ID)).willReturn(Optional.of(entity));
            given(spaceRepository.findByIdAndScopeTypeAndScopeId(SPACE_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createSpaceInScope()));
            given(reservationRepository.save(any())).willAnswer(inv -> inv.getArgument(0));

            parkingVisitorReservationService.approve(SCOPE_TYPE, SCOPE_ID, RESERVATION_ID, USER_ID, true, false);

            assertThat(entity.getStatus()).isEqualTo(VisitorReservationStatus.CONFIRMED);
            assertThat(entity.getApprovedBy()).isEqualTo(USER_ID);
        }

        @Test
        @DisplayName("正常系: 他の権限者がいても、予約者本人以外による承認は従来どおり（CMP-261209-0947）")
        void approve_本人以外は他の権限者がいても承認される() {
            ParkingVisitorReservationEntity entity = createPendingReservation();
            given(reservationRepository.findById(RESERVATION_ID)).willReturn(Optional.of(entity));
            given(spaceRepository.findByIdAndScopeTypeAndScopeId(SPACE_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createSpaceInScope()));
            given(reservationRepository.save(any())).willAnswer(inv -> inv.getArgument(0));

            parkingVisitorReservationService.approve(SCOPE_TYPE, SCOPE_ID, RESERVATION_ID, APPROVER_ID, true, true);

            assertThat(entity.getStatus()).isEqualTo(VisitorReservationStatus.CONFIRMED);
            assertThat(entity.getApprovedBy()).isEqualTo(APPROVER_ID);
        }

        @Test
        @DisplayName("異常系: 予約が見つからない場合PARKING_006例外")
        void approve_不在_PARKING006例外() {
            // Given
            given(reservationRepository.findById(RESERVATION_ID)).willReturn(Optional.empty());

            // When / Then
            assertThatThrownBy(() -> parkingVisitorReservationService.approve(SCOPE_TYPE, SCOPE_ID, RESERVATION_ID, APPROVER_ID, true, false))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("PARKING_006"));
        }
    }

    // ========================================
    // reject
    // ========================================

    @Nested
    @DisplayName("reject")
    class Reject {

        @Test
        @DisplayName("正常系: 予約が拒否される")
        void reject_正常_拒否される() {
            // Given
            ParkingVisitorReservationEntity entity = createPendingReservation();
            given(reservationRepository.findById(RESERVATION_ID)).willReturn(Optional.of(entity));
            given(spaceRepository.findByIdAndScopeTypeAndScopeId(SPACE_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createSpaceInScope()));
            given(reservationRepository.save(any())).willAnswer(inv -> inv.getArgument(0));
            given(parkingMapper.toVisitorReservationResponse(any())).willReturn(null);

            // When
            parkingVisitorReservationService.reject(SCOPE_TYPE, SCOPE_ID, RESERVATION_ID, APPROVER_ID, "理由", true);

            // Then
            assertThat(entity.getStatus()).isEqualTo(VisitorReservationStatus.REJECTED);
            assertThat(entity.getAdminComment()).isEqualTo("理由");
        }

        @Test
        @DisplayName("異常系: PENDING_APPROVAL以外でPARKING_023例外")
        void reject_CONFIRMED状態_PARKING023例外() {
            // Given
            ParkingVisitorReservationEntity entity = createConfirmedReservation();
            given(reservationRepository.findById(RESERVATION_ID)).willReturn(Optional.of(entity));
            given(spaceRepository.findByIdAndScopeTypeAndScopeId(SPACE_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createSpaceInScope()));

            // When / Then
            assertThatThrownBy(() -> parkingVisitorReservationService.reject(SCOPE_TYPE, SCOPE_ID, RESERVATION_ID, APPROVER_ID, "理由", true))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("PARKING_023"));
        }
    }

    // ========================================
    // checkIn
    // ========================================

    @Nested
    @DisplayName("checkIn")
    class CheckIn {

        @Test
        @DisplayName("正常系: チェックインできる")
        void checkIn_正常_チェックイン() {
            // Given
            ParkingVisitorReservationEntity entity = createConfirmedReservation();
            given(reservationRepository.findById(RESERVATION_ID)).willReturn(Optional.of(entity));
            given(spaceRepository.findByIdAndScopeTypeAndScopeId(SPACE_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createSpaceInScope()));
            given(reservationRepository.save(any())).willAnswer(inv -> inv.getArgument(0));
            given(parkingMapper.toVisitorReservationResponse(any())).willReturn(null);

            // When
            parkingVisitorReservationService.checkIn(SCOPE_TYPE, SCOPE_ID, RESERVATION_ID, APPROVER_ID, true);

            // Then
            assertThat(entity.getStatus()).isEqualTo(VisitorReservationStatus.CHECKED_IN);
        }

        @Test
        @DisplayName("異常系: CONFIRMED以外でPARKING_023例外")
        void checkIn_PENDING状態_PARKING023例外() {
            // Given
            ParkingVisitorReservationEntity entity = createPendingReservation();
            given(reservationRepository.findById(RESERVATION_ID)).willReturn(Optional.of(entity));
            given(spaceRepository.findByIdAndScopeTypeAndScopeId(SPACE_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createSpaceInScope()));

            // When / Then
            assertThatThrownBy(() -> parkingVisitorReservationService.checkIn(SCOPE_TYPE, SCOPE_ID, RESERVATION_ID, APPROVER_ID, true))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("PARKING_023"));
        }
    }

    // ========================================
    // complete
    // ========================================

    @Nested
    @DisplayName("complete")
    class Complete {

        @Test
        @DisplayName("正常系: 完了にできる")
        void complete_正常_完了() {
            // Given
            ParkingVisitorReservationEntity entity = createCheckedInReservation();
            given(reservationRepository.findById(RESERVATION_ID)).willReturn(Optional.of(entity));
            given(spaceRepository.findByIdAndScopeTypeAndScopeId(SPACE_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createSpaceInScope()));
            given(reservationRepository.save(any())).willAnswer(inv -> inv.getArgument(0));
            given(parkingMapper.toVisitorReservationResponse(any())).willReturn(null);

            // When
            parkingVisitorReservationService.complete(SCOPE_TYPE, SCOPE_ID, RESERVATION_ID, APPROVER_ID, true);

            // Then
            assertThat(entity.getStatus()).isEqualTo(VisitorReservationStatus.COMPLETED);
        }

        @Test
        @DisplayName("異常系: CHECKED_IN以外でPARKING_023例外")
        void complete_CONFIRMED状態_PARKING023例外() {
            // Given
            ParkingVisitorReservationEntity entity = createConfirmedReservation();
            given(reservationRepository.findById(RESERVATION_ID)).willReturn(Optional.of(entity));
            given(spaceRepository.findByIdAndScopeTypeAndScopeId(SPACE_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createSpaceInScope()));

            // When / Then
            assertThatThrownBy(() -> parkingVisitorReservationService.complete(SCOPE_TYPE, SCOPE_ID, RESERVATION_ID, APPROVER_ID, true))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("PARKING_023"));
        }
    }

    // ========================================
    // 操作権限（CMP-261209-0439）
    // ========================================

    @Nested
    @DisplayName("承認・却下・チェックイン・完了の操作権限")
    class ManagePermission {

        @Test
        @DisplayName("異常系: canManage=false なら承認・却下は予約を引く前に COMMON_002 で拒否し、状態を変えない")
        void canManageなしは承認却下COMMON002() {
            List<org.junit.jupiter.api.function.Executable> calls = List.of(
                    () -> parkingVisitorReservationService.approve(SCOPE_TYPE, SCOPE_ID, RESERVATION_ID, APPROVER_ID, false, false),
                    () -> parkingVisitorReservationService.reject(SCOPE_TYPE, SCOPE_ID, RESERVATION_ID, APPROVER_ID, "理由", false));

            for (org.junit.jupiter.api.function.Executable call : calls) {
                assertThatThrownBy(call::execute)
                        .isInstanceOf(BusinessException.class)
                        .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                                .isEqualTo("COMMON_002"));
            }
            verify(reservationRepository, never()).findById(any());
            verify(reservationRepository, never()).save(any());
        }
    }

    // ========================================
    // 予約者本人のチェックイン・完了（CMP-261209-0440）
    // =================================    // cancel
    // ========================================

    @Nested
    @DisplayName("cancel（キャンセルポリシー。CMP-261209-0503）")
    class Cancel {

        /** 現在（{@code CURRENT_INSTANT} = 2026-03-15 00:00 サーバー時刻）からの開始日時で予約を作る。 */
        private ParkingVisitorReservationEntity reservationStartingAt(LocalDateTime start, VisitorReservationStatus status,
                                                                      Long reservedBy) {
            return ParkingVisitorReservationEntity.builder()
                    .spaceId(SPACE_ID)
                    .reservedBy(reservedBy)
                    .visitorName("来場者名")
                    .reservedDate(start.toLocalDate())
                    .timeFrom(start.toLocalTime())
                    .timeTo(start.toLocalTime().plusMinutes(30))
                    .status(status)
                    .build();
        }

        private void givenReservation(ParkingVisitorReservationEntity entity) {
            given(reservationRepository.findById(RESERVATION_ID)).willReturn(Optional.of(entity));
            given(spaceRepository.findByIdAndScopeTypeAndScopeId(SPACE_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createSpaceInScope()));
        }

        private void assertRejectedWith(Long actorId, boolean canManage, String code,
                                        ParkingVisitorReservationEntity entity) {
            VisitorReservationStatus before = entity.getStatus();
            assertThatThrownBy(() -> parkingVisitorReservationService.cancel(SCOPE_TYPE, SCOPE_ID, RESERVATION_ID,
                    actorId, canManage))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode()).isEqualTo(code));
            assertThat(entity.getStatus()).isEqualTo(before);
            verify(reservationRepository, never()).save(any());
        }

        private static final LocalDateTime NOW = TODAY.atStartOfDay();

        @Test
        @DisplayName("正常系: 予約者本人は承認待ちの予約を取り消せる")
        void cancel_正常_キャンセル() {
            ParkingVisitorReservationEntity entity = createPendingReservation(); // reservedBy=USER_ID
            givenReservation(entity);

            parkingVisitorReservationService.cancel(SCOPE_TYPE, SCOPE_ID, RESERVATION_ID, USER_ID, false);

            assertThat(entity.getStatus()).isEqualTo(VisitorReservationStatus.CANCELLED);
            verify(reservationRepository).save(entity);
        }

        @Test
        @DisplayName("正常系: canManage なら他人の予約を取り消せる")
        void cancel_管理者_他人の予約を取消できる() {
            ParkingVisitorReservationEntity entity = createPendingReservation(); // reservedBy=USER_ID
            givenReservation(entity);

            parkingVisitorReservationService.cancel(SCOPE_TYPE, SCOPE_ID, RESERVATION_ID, 999L, true);

            assertThat(entity.getStatus()).isEqualTo(VisitorReservationStatus.CANCELLED);
        }

        @Test
        @DisplayName("異常系: canManage でなければ他人の予約は不在と同じ PARKING_006（状態も存在も明かさない）")
        void cancel_権限なし_他人の予約はPARKING006() {
            assertRejectedWithAfterGiven(999L, false, "PARKING_006",
                    reservationStartingAt(NOW.plusDays(3), VisitorReservationStatus.COMPLETED, USER_ID));
        }

        @Test
        @DisplayName("境界: 予約開始のちょうど24時間前は本人は取り消せない（PARKING_038）")
        void cancel_本人_ちょうど24時間前はPARKING038() {
            assertRejectedWithAfterGiven(USER_ID, false, "PARKING_038",
                    reservationStartingAt(NOW.plusHours(24), VisitorReservationStatus.CONFIRMED, USER_ID));
        }

        @Test
        @DisplayName("境界: 予約開始の24時間30分前なら本人は取り消せる")
        void cancel_本人_24時間より前は取消できる() {
            ParkingVisitorReservationEntity entity =
                    reservationStartingAt(NOW.plusHours(24).plusMinutes(30), VisitorReservationStatus.CONFIRMED, USER_ID);
            givenReservation(entity);

            parkingVisitorReservationService.cancel(SCOPE_TYPE, SCOPE_ID, RESERVATION_ID, USER_ID, false);

            assertThat(entity.getStatus()).isEqualTo(VisitorReservationStatus.CANCELLED);
        }

        @Test
        @DisplayName("境界: 予約開始の24時間以内でも canManage なら取り消せる")
        void cancel_管理者_24時間以内も取消できる() {
            ParkingVisitorReservationEntity entity =
                    reservationStartingAt(NOW.plusHours(1), VisitorReservationStatus.CONFIRMED, USER_ID);
            givenReservation(entity);

            parkingVisitorReservationService.cancel(SCOPE_TYPE, SCOPE_ID, RESERVATION_ID, USER_ID, true);

            assertThat(entity.getStatus()).isEqualTo(VisitorReservationStatus.CANCELLED);
        }

        @Test
        @DisplayName("異常系: チェックイン済みは本人は取り消せない（PARKING_038）、canManage なら取り消せる")
        void cancel_チェックイン済み() {
            assertRejectedWithAfterGiven(USER_ID, false, "PARKING_038",
                    reservationStartingAt(NOW.plusDays(3), VisitorReservationStatus.CHECKED_IN, USER_ID));

            ParkingVisitorReservationEntity entity =
                    reservationStartingAt(NOW.plusDays(3), VisitorReservationStatus.CHECKED_IN, USER_ID);
            givenReservation(entity);
            parkingVisitorReservationService.cancel(SCOPE_TYPE, SCOPE_ID, RESERVATION_ID, 999L, true);
            assertThat(entity.getStatus()).isEqualTo(VisitorReservationStatus.CANCELLED);
        }

        @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
        @org.junit.jupiter.params.provider.EnumSource(value = VisitorReservationStatus.class,
                names = {"COMPLETED", "NO_SHOW", "REJECTED", "CANCELLED"})
        @DisplayName("異常系: 終わった予約は本人・管理者とも PARKING_023（409）")
        void cancel_終わった予約はPARKING023(VisitorReservationStatus status) {
            assertRejectedWithAfterGiven(USER_ID, false, "PARKING_023",
                    reservationStartingAt(NOW.plusDays(3), status, USER_ID));
            assertRejectedWithAfterGiven(999L, true, "PARKING_023",
                    reservationStartingAt(NOW.plusDays(3), status, USER_ID));
        }

        private void assertRejectedWithAfterGiven(Long actorId, boolean canManage, String code,
                                                  ParkingVisitorReservationEntity entity) {
            givenReservation(entity);
            assertRejectedWith(actorId, canManage, code, entity);
        }

        @Test
        @DisplayName("異常系: 予約が見つからない場合PARKING_006例外")
        void cancel_不在_PARKING006例外() {
            given(reservationRepository.findById(RESERVATION_ID)).willReturn(Optional.empty());

            assertThatThrownBy(() -> parkingVisitorReservationService.cancel(SCOPE_TYPE, SCOPE_ID, RESERVATION_ID,
                    USER_ID, true))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("PARKING_006"));
        }
    }

    // ========================================
    // getAvailability
    // ========================================

    @Nested
    @DisplayName("getAvailability")
    class GetAvailability {

        @Test
        @DisplayName("正常系: 空き状況が取得できる")
        void getAvailability_正常_空き状況取得() {
            // Given
            ParkingSpaceEntity visitorSpace = ParkingSpaceEntity.builder()
                    .scopeType(SCOPE_TYPE).scopeId(SCOPE_ID)
                    .spaceNumber("V-001").spaceType(SpaceType.VISITOR).createdBy(1L).build();
            given(spaceRepository.findByScopeTypeAndScopeIdAndSpaceType(eq(SCOPE_TYPE), eq(SCOPE_ID),
                    eq(SpaceType.VISITOR), any(Pageable.class)))
                    .willReturn(new PageImpl<>(List.of(visitorSpace)));
            given(reservationRepository.findBySpaceIdInAndReservedDateAndStatusNotIn(anyList(), eq(RESERVED_DATE), anyList()))
                    .willReturn(List.of());

            // When
            AvailabilityResponse result = parkingVisitorReservationService.getAvailability(SCOPE_TYPE, SCOPE_ID, RESERVED_DATE);

            // Then
            assertThat(result).isNotNull();
            assertThat(result.getDate()).isEqualTo(RESERVED_DATE);
            assertThat(result.getSpaces()).hasSize(1);
            assertThat(result.getSpaces().get(0).isAvailable()).isTrue();
        }

        @Test
        @DisplayName("正常系: 予約済み区画はavailable=falseになる")
        void getAvailability_予約済み_falseになる() {
            // Given
            ParkingSpaceEntity visitorSpace = ParkingSpaceEntity.builder()
                    .scopeType(SCOPE_TYPE).scopeId(SCOPE_ID)
                    .spaceNumber("V-001").spaceType(SpaceType.VISITOR).createdBy(1L).build();
            given(spaceRepository.findByScopeTypeAndScopeIdAndSpaceType(eq(SCOPE_TYPE), eq(SCOPE_ID),
                    eq(SpaceType.VISITOR), any(Pageable.class)))
                    .willReturn(new PageImpl<>(List.of(visitorSpace)));
            ParkingVisitorReservationEntity reservation = ParkingVisitorReservationEntity.builder()
                    .spaceId(visitorSpace.getId())
                    .reservedBy(USER_ID)
                    .reservedDate(RESERVED_DATE)
                    .timeFrom(LocalTime.of(10, 0))
                    .timeTo(LocalTime.of(12, 0))
                    .build();
            given(reservationRepository.findBySpaceIdInAndReservedDateAndStatusNotIn(anyList(), eq(RESERVED_DATE), anyList()))
                    .willReturn(List.of(reservation));

            // When
            AvailabilityResponse result = parkingVisitorReservationService.getAvailability(SCOPE_TYPE, SCOPE_ID, RESERVED_DATE);

            // Then
            assertThat(result.getSpaces()).hasSize(1);
            assertThat(result.getSpaces().get(0).isAvailable()).isFalse();
        }

        @Test
        @DisplayName("正常系: 来場者用区画がない場合空リストが返る")
        void getAvailability_区画なし_空リスト() {
            // Given
            given(spaceRepository.findByScopeTypeAndScopeIdAndSpaceType(eq(SCOPE_TYPE), eq(SCOPE_ID),
                    eq(SpaceType.VISITOR), any(Pageable.class)))
                    .willReturn(Page.empty());

            // When
            AvailabilityResponse result = parkingVisitorReservationService.getAvailability(SCOPE_TYPE, SCOPE_ID, RESERVED_DATE);

            // Then
            assertThat(result.getSpaces()).isEmpty();
        }
    }
}
