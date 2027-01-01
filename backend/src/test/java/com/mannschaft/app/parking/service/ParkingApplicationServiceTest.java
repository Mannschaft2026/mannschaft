package com.mannschaft.app.parking.service;

import com.mannschaft.app.auth.service.UserRowLockService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.DomainEventPublisher;
import com.mannschaft.app.parking.AllocationMethod;
import com.mannschaft.app.parking.ApplicationSourceType;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.parking.ApplicationStatus;
import com.mannschaft.app.parking.ParkingApplicationStatus;
import com.mannschaft.app.parking.ParkingMapper;
import com.mannschaft.app.parking.dto.ApplicationResponse;
import com.mannschaft.app.parking.dto.CreateApplicationRequest;
import com.mannschaft.app.parking.dto.RejectApplicationRequest;
import com.mannschaft.app.parking.entity.ParkingApplicationEntity;
import com.mannschaft.app.parking.entity.ParkingAssignmentEntity;
import com.mannschaft.app.parking.entity.ParkingSpaceEntity;
import com.mannschaft.app.parking.repository.ParkingApplicationRepository;
import com.mannschaft.app.parking.repository.ParkingSpaceRepository;
import com.mannschaft.app.proxy.ProxyInputContext;
import com.mannschaft.app.proxy.repository.ProxyInputRecordRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.springframework.test.util.ReflectionTestUtils;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link ParkingApplicationService} の単体テスト。
 * 区画申請の作成・承認・拒否・キャンセル・抽選ロジックを検証する。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ParkingApplicationService 単体テスト")
class ParkingApplicationServiceTest {

    @Mock
    private ParkingApplicationRepository applicationRepository;

    @Mock
    private ParkingSpaceRepository spaceRepository;

    @Mock
    private ParkingMapper parkingMapper;

    @Mock
    private ProxyInputContext proxyInputContext;

    @Mock
    private ProxyInputRecordRepository proxyInputRecordRepository;

    @Mock
    private AccessControlService accessControlService;

    @Mock private ParkingAssignmentWriter assignmentWriter;
    @Mock private UserRowLockService userRowLockService;
    @Mock private ParkingApplicationResponses responses;
    @Mock private DomainEventPublisher eventPublisher;
    @Spy private Clock wallClock = Clock.fixed(Instant.parse("2026-11-24T00:00:00Z"), ZoneOffset.UTC);

    @InjectMocks
    private ParkingApplicationService parkingApplicationService;

    // ========================================
    // テスト用定数・ヘルパー
    // ========================================

    private static final String SCOPE_TYPE = "TEAM";
    private static final Long SCOPE_ID = 1L;
    private static final Long SPACE_ID = 1L;
    private static final Long USER_ID = 100L;
    private static final Long VEHICLE_ID = 200L;
    private static final Long APPLICATION_ID = 10L;

    private ParkingApplicationEntity createPendingApplication() {
        return ParkingApplicationEntity.builder()
                .spaceId(SPACE_ID)
                .userId(USER_ID)
                .vehicleId(VEHICLE_ID)
                .message("申請メッセージ")
                .build();
    }

    private ParkingApplicationEntity createLotteryPendingApplication() {
        ParkingApplicationEntity entity = ParkingApplicationEntity.builder()
                .spaceId(SPACE_ID)
                .userId(USER_ID)
                .vehicleId(VEHICLE_ID)
                .build();
        entity.markLotteryPending(1);
        return entity;
    }

    private ParkingSpaceEntity createAcceptingSpace() {
        ParkingSpaceEntity space = ParkingSpaceEntity.builder()
                .scopeType("TEAM")
                .scopeId(1L)
                .spaceNumber("A-001")
                .spaceType(com.mannschaft.app.parking.SpaceType.INDOOR)
                .applicationStatus(ApplicationStatus.ACCEPTING)
                .createdBy(1L)
                .build();
        ReflectionTestUtils.setField(space, "id", SPACE_ID);
        return space;
    }

    private ParkingSpaceEntity createNotAcceptingSpace() {
        return ParkingSpaceEntity.builder()
                .scopeType("TEAM")
                .scopeId(1L)
                .spaceNumber("A-002")
                .spaceType(com.mannschaft.app.parking.SpaceType.INDOOR)
                .applicationStatus(ApplicationStatus.NOT_ACCEPTING)
                .createdBy(1L)
                .build();
    }

    private ApplicationResponse createApplicationResponse() {
        return new ApplicationResponse(APPLICATION_ID, SPACE_ID, USER_ID, VEHICLE_ID,
                "VACANCY", null, "PENDING", 0, "申請メッセージ", null, null, null, null);
    }

    // ========================================
    // list
    // ========================================

    @Nested
    @DisplayName("list")
    class List_ {

        private void givenSpaces(List<Long> ids) {
            List<ParkingSpaceEntity> spaces = ids.stream().map(id -> {
                ParkingSpaceEntity e = org.mockito.Mockito.mock(ParkingSpaceEntity.class);
                given(e.getId()).willReturn(id);
                return e;
            }).toList();
            given(spaceRepository.findByScopeTypeAndScopeId(eq(SCOPE_TYPE), eq(SCOPE_ID), any(Pageable.class)))
                    .willReturn(new PageImpl<>(spaces));
        }

        @Test
        @DisplayName("正常系: スコープに区画が無い場合空ページが返る")
        void list_区画なし_空ページが返る() {
            // Given
            Pageable pageable = PageRequest.of(0, 10);
            givenSpaces(List.of());

            // When
            Page<ApplicationResponse> result =
                    parkingApplicationService.list(SCOPE_TYPE, SCOPE_ID, USER_ID, false, null, pageable);

            // Then
            assertThat(result).isEmpty();
        }

        @Test
        @DisplayName("正常系: 全件閲覧権限ありでステータス指定あり、絞り込み取得できる")
        void list_管理権限_ステータス指定あり_絞り込み取得() {
            // Given
            Pageable pageable = PageRequest.of(0, 10);
            List<Long> spaceIds = List.of(SPACE_ID);
            givenSpaces(spaceIds);
            ParkingApplicationEntity entity = createPendingApplication();
            given(applicationRepository.findBySpaceIdInAndStatus(spaceIds, ParkingApplicationStatus.PENDING, pageable))
                    .willReturn(new PageImpl<>(List.of(entity)));
            given(responses.forApplications(anyList(), anyMap())).willReturn(parkingMapper::toApplicationResponse);
            given(parkingMapper.toApplicationResponse(entity)).willReturn(createApplicationResponse());

            // When
            Page<ApplicationResponse> result =
                    parkingApplicationService.list(SCOPE_TYPE, SCOPE_ID, USER_ID, true, "PENDING", pageable);

            // Then
            assertThat(result.getContent()).hasSize(1);
        }

        @Test
        @DisplayName("正常系: 全件閲覧権限ありでステータス指定なし、全件取得できる")
        void list_管理権限_ステータス指定なし_全件取得() {
            // Given
            Pageable pageable = PageRequest.of(0, 10);
            List<Long> spaceIds = List.of(SPACE_ID);
            givenSpaces(spaceIds);
            given(applicationRepository.findBySpaceIdIn(spaceIds, pageable))
                    .willReturn(new PageImpl<>(List.of(createPendingApplication())));
            given(responses.forApplications(anyList(), anyMap())).willReturn(parkingMapper::toApplicationResponse);
            given(parkingMapper.toApplicationResponse(any())).willReturn(createApplicationResponse());

            // When
            Page<ApplicationResponse> result =
                    parkingApplicationService.list(SCOPE_TYPE, SCOPE_ID, USER_ID, true, null, pageable);

            // Then
            assertThat(result.getContent()).hasSize(1);
            verify(applicationRepository, never()).findBySpaceIdInAndUserId(any(), any(), any());
        }

        @Test
        @DisplayName("正常系: 全件閲覧権限なしは本人分のみ（user_id で絞り込む）")
        void list_権限なし_本人分のみ() {
            // Given
            Pageable pageable = PageRequest.of(0, 10);
            List<Long> spaceIds = List.of(SPACE_ID);
            givenSpaces(spaceIds);
            given(applicationRepository.findBySpaceIdInAndUserId(spaceIds, USER_ID, pageable))
                    .willReturn(new PageImpl<>(List.of(createPendingApplication())));
            given(responses.forApplications(anyList(), anyMap())).willReturn(parkingMapper::toApplicationResponse);
            given(parkingMapper.toApplicationResponse(any())).willReturn(createApplicationResponse());

            // When
            Page<ApplicationResponse> result =
                    parkingApplicationService.list(SCOPE_TYPE, SCOPE_ID, USER_ID, false, null, pageable);

            // Then
            assertThat(result.getContent()).hasSize(1);
            verify(applicationRepository, never()).findBySpaceIdIn(any(), any());
        }

        @Test
        @DisplayName("正常系: 全件閲覧権限なし＋ステータス指定も本人分のみ")
        void list_権限なし_ステータス指定_本人分のみ() {
            // Given
            Pageable pageable = PageRequest.of(0, 10);
            List<Long> spaceIds = List.of(SPACE_ID);
            givenSpaces(spaceIds);
            given(applicationRepository.findBySpaceIdInAndUserIdAndStatus(
                    spaceIds, USER_ID, ParkingApplicationStatus.PENDING, pageable))
                    .willReturn(new PageImpl<>(List.of(createPendingApplication())));
            given(responses.forApplications(anyList(), anyMap())).willReturn(parkingMapper::toApplicationResponse);
            given(parkingMapper.toApplicationResponse(any())).willReturn(createApplicationResponse());

            // When
            Page<ApplicationResponse> result =
                    parkingApplicationService.list(SCOPE_TYPE, SCOPE_ID, USER_ID, false, "PENDING", pageable);

            // Then
            assertThat(result.getContent()).hasSize(1);
        }

        @Test
        @DisplayName("異常系: 未定義のステータス（小文字含む）は COMMON_001（400）")
        void list_不正ステータス_COMMON001() {
            Pageable pageable = PageRequest.of(0, 10);

            assertThatThrownBy(() -> parkingApplicationService.list(SCOPE_TYPE, SCOPE_ID, USER_ID, true, "pending", pageable))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("COMMON_001"));
        }
    }

    // ========================================
    // create
    // ========================================

    @Nested
    @DisplayName("create")
    class Create {

        @Test
        @DisplayName("正常系: 申請が作成される")
        void create_正常_申請が作成される() {
            // Given
            List<Long> spaceIds = List.of(SPACE_ID);
            CreateApplicationRequest request = new CreateApplicationRequest(SPACE_ID, VEHICLE_ID, "申請メッセージ");
            ParkingSpaceEntity space = createAcceptingSpace();
            given(spaceRepository.findByIdForUpdate(SPACE_ID)).willReturn(Optional.of(space));
            given(userRowLockService.lock(USER_ID)).willReturn(UserRowLockService.UserState.ACTIVE);
            given(applicationRepository.save(any())).willAnswer(inv -> inv.getArgument(0));
            given(parkingMapper.toApplicationResponse(any())).willReturn(createApplicationResponse());

            // When
            ApplicationResponse result = parkingApplicationService.create(spaceIds, USER_ID, request);

            // Then
            assertThat(result).isNotNull();
            verify(applicationRepository).save(any(ParkingApplicationEntity.class));
        }

        @Test
        @DisplayName("異常系: スコープ不一致でPARKING_020例外")
        void create_スコープ不一致_PARKING020例外() {
            // Given
            List<Long> spaceIds = List.of(999L);
            CreateApplicationRequest request = new CreateApplicationRequest(SPACE_ID, VEHICLE_ID, null);

            // When / Then
            assertThatThrownBy(() -> parkingApplicationService.create(spaceIds, USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("PARKING_020"));
        }

        @Test
        @DisplayName("異常系: 区画が見つからない場合PARKING_001例外")
        void create_区画不在_PARKING001例外() {
            // Given
            List<Long> spaceIds = List.of(SPACE_ID);
            CreateApplicationRequest request = new CreateApplicationRequest(SPACE_ID, VEHICLE_ID, null);
            given(spaceRepository.findByIdForUpdate(SPACE_ID)).willReturn(Optional.empty());

            // When / Then
            assertThatThrownBy(() -> parkingApplicationService.create(spaceIds, USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("PARKING_001"));
        }

        @Test
        @DisplayName("異常系: 申請受付中でない場合PARKING_013例外")
        void create_申請受付中でない_PARKING013例外() {
            // Given
            List<Long> spaceIds = List.of(SPACE_ID);
            CreateApplicationRequest request = new CreateApplicationRequest(SPACE_ID, VEHICLE_ID, null);
            given(spaceRepository.findByIdForUpdate(SPACE_ID)).willReturn(Optional.of(createNotAcceptingSpace()));

            // When / Then
            assertThatThrownBy(() -> parkingApplicationService.create(spaceIds, USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("PARKING_013"));
        }

        @Test
        @DisplayName("異常系: 重複申請でPARKING_014例外")
        void create_重複申請_PARKING014例外() {
            // Given
            List<Long> spaceIds = List.of(SPACE_ID);
            CreateApplicationRequest request = new CreateApplicationRequest(SPACE_ID, VEHICLE_ID, null);
            given(spaceRepository.findByIdForUpdate(SPACE_ID)).willReturn(Optional.of(createAcceptingSpace()));
            given(applicationRepository.existsBySpaceIdAndUserIdAndStatusIn(eq(SPACE_ID), eq(USER_ID), anyList()))
                    .willReturn(true);

            // When / Then
            assertThatThrownBy(() -> parkingApplicationService.create(spaceIds, USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("PARKING_014"));
        }
    }

    // ========================================
    // approve
    // ========================================

    @Nested
    @DisplayName("approve")
    class Approve {

        @Test
        @DisplayName("正常系: PENDINGの申請が承認される")
        void approve_PENDING_承認される() {
            // Given
            ParkingApplicationEntity entity = createPendingApplication();
            given(applicationRepository.findSpaceIdById(APPLICATION_ID)).willReturn(Optional.of(SPACE_ID));
            given(applicationRepository.findById(APPLICATION_ID)).willReturn(Optional.of(entity));
            given(spaceRepository.findScopedForUpdate(SPACE_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createAcceptingSpace()));
            givenWinner(entity);
            given(responses.forApplications(anyList(), anyMap())).willReturn(parkingMapper::toApplicationResponse);
            given(parkingMapper.toApplicationResponse(any())).willReturn(createApplicationResponse());

            // When
            ApplicationResponse result = parkingApplicationService.approve(SCOPE_TYPE, SCOPE_ID, APPLICATION_ID, USER_ID);

            // Then
            assertThat(result).isNotNull();
            assertThat(entity.getStatus()).isEqualTo(ParkingApplicationStatus.APPROVED);
            verify(eventPublisher).publish(any());
        }

        @Test
        @DisplayName("正常系: LOTTERY_PENDINGの申請が承認される")
        void approve_LOTTERY_PENDING_承認される() {
            // Given
            ParkingApplicationEntity entity = createLotteryPendingApplication();
            given(applicationRepository.findSpaceIdById(APPLICATION_ID)).willReturn(Optional.of(SPACE_ID));
            given(applicationRepository.findById(APPLICATION_ID)).willReturn(Optional.of(entity));
            given(spaceRepository.findScopedForUpdate(SPACE_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createAcceptingSpace()));
            givenWinner(entity);
            given(responses.forApplications(anyList(), anyMap())).willReturn(parkingMapper::toApplicationResponse);
            given(parkingMapper.toApplicationResponse(any())).willReturn(createApplicationResponse());

            // When
            ApplicationResponse result = parkingApplicationService.approve(SCOPE_TYPE, SCOPE_ID, APPLICATION_ID, USER_ID);

            // Then
            assertThat(result).isNotNull();
            assertThat(entity.getStatus()).isEqualTo(ParkingApplicationStatus.APPROVED);
        }

        @Test
        @DisplayName("異常系: 申請が見つからない場合PARKING_004例外")
        void approve_申請不在_PARKING004例外() {
            // Given
            given(applicationRepository.findSpaceIdById(APPLICATION_ID)).willReturn(Optional.empty());

            // When / Then
            assertThatThrownBy(() -> parkingApplicationService.approve(SCOPE_TYPE, SCOPE_ID, APPLICATION_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("PARKING_004"));
        }

        @Test
        @DisplayName("異常系: 他スコープの申請はPARKING_004例外（BOLA防止）")
        void approve_他スコープ_PARKING004例外() {
            // Given
            given(applicationRepository.findSpaceIdById(APPLICATION_ID)).willReturn(Optional.of(SPACE_ID));
            given(spaceRepository.findScopedForUpdate(SPACE_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.empty());

            // When / Then
            assertThatThrownBy(() -> parkingApplicationService.approve(SCOPE_TYPE, SCOPE_ID, APPLICATION_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("PARKING_004"));
        }

        @Test
        @DisplayName("異常系: APPROVED状態でPARKING_015例外")
        void approve_APPROVED状態_PARKING015例外() {
            // Given
            ParkingApplicationEntity entity = createPendingApplication();
            entity.approve(); // 既にAPPROVED
            given(applicationRepository.findSpaceIdById(APPLICATION_ID)).willReturn(Optional.of(SPACE_ID));
            given(applicationRepository.findById(APPLICATION_ID)).willReturn(Optional.of(entity));
            given(spaceRepository.findScopedForUpdate(SPACE_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createAcceptingSpace()));

            // When / Then
            assertThatThrownBy(() -> parkingApplicationService.approve(SCOPE_TYPE, SCOPE_ID, APPLICATION_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("PARKING_015"));
        }
    }

    // ========================================
    // reject
    // ========================================

    @Nested
    @DisplayName("reject")
    class Reject {

        @Test
        @DisplayName("正常系: 申請が拒否される")
        void reject_正常_拒否される() {
            // Given
            ParkingApplicationEntity entity = createPendingApplication();
            RejectApplicationRequest request = new RejectApplicationRequest("条件不備");
            given(applicationRepository.findSpaceIdById(APPLICATION_ID)).willReturn(Optional.of(SPACE_ID));
            given(applicationRepository.findById(APPLICATION_ID)).willReturn(Optional.of(entity));
            given(spaceRepository.findScopedForUpdate(SPACE_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createAcceptingSpace()));
            given(applicationRepository.save(any())).willAnswer(inv -> inv.getArgument(0));
            given(responses.toResponse(any())).willReturn(createApplicationResponse());

            // When
            ApplicationResponse result = parkingApplicationService.reject(SCOPE_TYPE, SCOPE_ID, APPLICATION_ID, request, USER_ID);

            // Then
            assertThat(result).isNotNull();
            assertThat(entity.getStatus()).isEqualTo(ParkingApplicationStatus.REJECTED);
            assertThat(entity.getRejectionReason()).isEqualTo("条件不備");
        }

        @Test
        @DisplayName("異常系: 申請が見つからない場合PARKING_004例外")
        void reject_申請不在_PARKING004例外() {
            // Given
            given(applicationRepository.findSpaceIdById(APPLICATION_ID)).willReturn(Optional.empty());

            // When / Then
            assertThatThrownBy(() -> parkingApplicationService.reject(SCOPE_TYPE, SCOPE_ID, APPLICATION_ID,
                    new RejectApplicationRequest("理由"), USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("PARKING_004"));
        }

        @Test
        @DisplayName("異常系: CANCELLED状態でPARKING_015例外")
        void reject_CANCELLED状態_PARKING015例外() {
            // Given
            ParkingApplicationEntity entity = createPendingApplication();
            entity.cancel();
            given(applicationRepository.findSpaceIdById(APPLICATION_ID)).willReturn(Optional.of(SPACE_ID));
            given(applicationRepository.findById(APPLICATION_ID)).willReturn(Optional.of(entity));
            given(spaceRepository.findScopedForUpdate(SPACE_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createAcceptingSpace()));

            // When / Then
            assertThatThrownBy(() -> parkingApplicationService.reject(SCOPE_TYPE, SCOPE_ID, APPLICATION_ID,
                    new RejectApplicationRequest("理由"), USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("PARKING_015"));
        }
    }

    // ========================================
    // cancel
    // ========================================

    @Nested
    @DisplayName("cancel")
    class Cancel {

        @Test
        @DisplayName("正常系: 申請者本人がキャンセルできる")
        void cancel_正常_キャンセルされる() {
            // Given
            ParkingApplicationEntity entity = createPendingApplication();
            given(applicationRepository.findSpaceIdById(APPLICATION_ID)).willReturn(Optional.of(SPACE_ID));
            given(applicationRepository.findById(APPLICATION_ID)).willReturn(Optional.of(entity));
            given(spaceRepository.findScopedForUpdate(SPACE_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createAcceptingSpace()));

            // When
            parkingApplicationService.cancel(SCOPE_TYPE, SCOPE_ID, APPLICATION_ID, USER_ID);

            // Then
            assertThat(entity.getStatus()).isEqualTo(ParkingApplicationStatus.CANCELLED);
            verify(applicationRepository).save(entity);
        }

        @Test
        @DisplayName("異常系: 本人以外はADMINでもキャンセルできない（COMMON_002・CMP-260930-0233 マスター裁定）")
        void cancel_他人の申請はADMINでも403() {
            // Given
            ParkingApplicationEntity entity = createPendingApplication(); // userId=USER_ID
            Long adminUserId = 999L;
            given(applicationRepository.findSpaceIdById(APPLICATION_ID)).willReturn(Optional.of(SPACE_ID));
            given(applicationRepository.findById(APPLICATION_ID)).willReturn(Optional.of(entity));
            given(spaceRepository.findScopedForUpdate(SPACE_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createAcceptingSpace()));

            // When / Then
            assertThatThrownBy(() -> parkingApplicationService.cancel(SCOPE_TYPE, SCOPE_ID, APPLICATION_ID, adminUserId))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("COMMON_002"));
            assertThat(entity.getStatus()).isEqualTo(ParkingApplicationStatus.PENDING);
            verify(applicationRepository, never()).save(any());
        }

        @Test
        @DisplayName("異常系: 申請が見つからない場合PARKING_004例外")
        void cancel_申請不在_PARKING004例外() {
            // Given
            given(applicationRepository.findSpaceIdById(APPLICATION_ID)).willReturn(Optional.empty());

            // When / Then
            assertThatThrownBy(() -> parkingApplicationService.cancel(SCOPE_TYPE, SCOPE_ID, APPLICATION_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("PARKING_004"));
        }

        @Test
        @DisplayName("異常系: REJECTED状態でPARKING_015例外")
        void cancel_REJECTED状態_PARKING015例外() {
            // Given
            ParkingApplicationEntity entity = createPendingApplication();
            entity.reject("拒否理由");
            given(applicationRepository.findSpaceIdById(APPLICATION_ID)).willReturn(Optional.of(SPACE_ID));
            given(applicationRepository.findById(APPLICATION_ID)).willReturn(Optional.of(entity));
            given(spaceRepository.findScopedForUpdate(SPACE_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createAcceptingSpace()));

            // When / Then
            assertThatThrownBy(() -> parkingApplicationService.cancel(SCOPE_TYPE, SCOPE_ID, APPLICATION_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("PARKING_015"));
        }
    }

    // ========================================
    // executeLottery
    // ========================================

    @Nested
    @DisplayName("executeLottery")
    class ExecuteLottery {

        @Test
        @DisplayName("正常系: 抽選が実行される")
        void executeLottery_正常_抽選実行() {
            ParkingSpaceEntity space = createClosedLotterySpace();
            given(spaceRepository.findScopedForUpdate(SPACE_ID, SCOPE_TYPE, SCOPE_ID)).willReturn(Optional.of(space));
            ParkingApplicationEntity winner = ParkingApplicationEntity.builder()
                    .spaceId(SPACE_ID).userId(USER_ID).vehicleId(VEHICLE_ID).priority(10).build();
            ParkingApplicationEntity loser = ParkingApplicationEntity.builder()
                    .spaceId(SPACE_ID).userId(101L).vehicleId(201L).build();
            ReflectionTestUtils.setField(loser, "id", 11L);
            givenWinner(winner);
            given(applicationRepository.findBySpaceIdAndSourceTypeAndStatusIn(eq(SPACE_ID),
                    eq(ApplicationSourceType.VACANCY), anyList())).willReturn(List.of(winner, loser));
            given(responses.forApplications(anyList(), anyMap())).willReturn(parkingMapper::toApplicationResponse);
            given(parkingMapper.toApplicationResponse(any())).willReturn(createApplicationResponse());

            List<ApplicationResponse> result = parkingApplicationService.executeLottery(SCOPE_TYPE, SCOPE_ID, SPACE_ID, USER_ID);

            assertThat(result).hasSize(2);
            assertThat(winner.getStatus()).isEqualTo(ParkingApplicationStatus.APPROVED);
            assertThat(loser.getStatus()).isEqualTo(ParkingApplicationStatus.REJECTED);
            assertThat(winner.getLotteryNumber()).isBetween(1, 10_000);
            assertThat(loser.getLotteryNumber()).isBetween(1, 10_000);
        }

        @Test
        @DisplayName("異常系: 区画が見つからない場合PARKING_001例外")
        void executeLottery_区画不在_PARKING001例外() {
            // Given
            given(spaceRepository.findScopedForUpdate(SPACE_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.empty());

            // When / Then
            assertThatThrownBy(() -> parkingApplicationService.executeLottery(SCOPE_TYPE, SCOPE_ID, SPACE_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("PARKING_001"));
        }

        @Test
        @DisplayName("異常系: 候補者がいない場合PARKING_033例外")
        void executeLottery_候補者なし_PARKING033例外() {
            // Given
            given(spaceRepository.findScopedForUpdate(SPACE_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(createClosedLotterySpace()));
            given(applicationRepository.findBySpaceIdAndSourceTypeAndStatusIn(eq(SPACE_ID),
                    eq(ApplicationSourceType.VACANCY), anyList()))
                    .willReturn(List.of());

            // When / Then
            assertThatThrownBy(() -> parkingApplicationService.executeLottery(SCOPE_TYPE, SCOPE_ID, SPACE_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("PARKING_033"));
        }

        @Test
        @DisplayName("境界値: 候補者が1人の場合は抽選不可")
        void executeLottery_候補者一人は例外() {
            ParkingSpaceEntity space = createClosedLotterySpace();
            given(spaceRepository.findScopedForUpdate(SPACE_ID, SCOPE_TYPE, SCOPE_ID)).willReturn(Optional.of(space));
            ParkingApplicationEntity single = createPendingApplication();
            given(applicationRepository.findBySpaceIdAndSourceTypeAndStatusIn(eq(SPACE_ID),
                    eq(ApplicationSourceType.VACANCY), anyList())).willReturn(List.of(single));

            assertThatThrownBy(() -> parkingApplicationService.executeLottery(SCOPE_TYPE, SCOPE_ID, SPACE_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode()).isEqualTo("PARKING_033"));
            assertThat(single.getStatus()).isEqualTo(ParkingApplicationStatus.PENDING);
            assertThat(single.getLotteryNumber()).isNull();
        }
    }

    private ParkingSpaceEntity createClosedLotterySpace() {
        ParkingSpaceEntity space = createAcceptingSpace();
        space.acceptApplications(AllocationMethod.LOTTERY, null);
        space.closeLottery();
        return space;
    }

    private void givenWinner(ParkingApplicationEntity entity) {
        ReflectionTestUtils.setField(entity, "id", APPLICATION_ID);
        given(userRowLockService.lock(USER_ID)).willReturn(UserRowLockService.UserState.ACTIVE);
        ParkingAssignmentEntity assignment = ParkingAssignmentEntity.builder().build();
        ReflectionTestUtils.setField(assignment, "id", 21L);
        given(assignmentWriter.assign(any(), any(), eq(USER_ID), any())).willReturn(assignment);
    }
}
