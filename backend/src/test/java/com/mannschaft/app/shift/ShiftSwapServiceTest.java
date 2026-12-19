package com.mannschaft.app.shift;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.UserStatusLookupService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeConcealingAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.shift.dto.CreateSwapRequestRequest;
import com.mannschaft.app.shift.dto.ResolveSwapRequestRequest;
import com.mannschaft.app.shift.dto.SwapRequestResponse;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.entity.ShiftSwapRequestEntity;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.shift.repository.ShiftSwapRequestRepository;
import com.mannschaft.app.shift.service.ShiftSwapFacade;
import com.mannschaft.app.shift.service.ShiftSlotService;
import com.mannschaft.app.shift.service.ShiftSwapService;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;

import java.lang.reflect.Method;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link ShiftSwapFacade}（認可）＋{@link ShiftSwapService}（tx 本体）の単体テスト。
 * シフト交代リクエストの作成・承諾・承認・却下・キャンセルを検証する。
 *
 * <p>認可根治 Wave6 で全 public メソッドが per-scope 認可を行うようになったため、
 * 交代申請 → シフト枠 → スケジュール → teamId の解決経路と
 * {@link AccessControlService} の判定をモックで満たしたうえで業務ロジックを検証する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ShiftSwapService 単体テスト")
class ShiftSwapServiceTest {

    @Mock
    private ShiftSwapRequestRepository swapRepository;

    @Mock
    private ShiftSlotRepository slotRepository;

    @Mock
    private ShiftScheduleRepository scheduleRepository;

    @Mock
    private AccessControlService accessControlService;

    @Mock
    private ShiftMapper shiftMapper;

    @Mock
    private EntityManager entityManager;

    @Mock
    private ShiftSlotService slotService;

    @Mock
    private UserStatusLookupService userStatusLookupService;

    @Mock
    private com.mannschaft.app.common.NameResolverService nameResolverService;

    @Mock
    private com.mannschaft.app.team.service.TeamShiftSettingsService teamShiftSettingsService;

    @Spy
    private ObjectMapper objectMapper = new ObjectMapper();

    private ShiftSwapService shiftSwapService;

    private ShiftSwapFacade swapFacade;

    /**
     * Gate は本物（{@link ScopeConcealingAccessGate}）を、その下の {@link AccessControlService} だけモックにして組む。
     * 存在オラクル是正（CMP-260923-0954 W2）で認可判定の中身が Gate へ移ったため、
     * サービスへは Gate を注入する。
     */
    @org.junit.jupiter.api.BeforeEach
    void setUpService() {
        shiftSwapService = new ShiftSwapService(swapRepository, slotRepository, scheduleRepository,
                shiftMapper, objectMapper, entityManager, slotService);
        // 認可は Facade（tx の外）が行う。応答の契約は Facade→tx 本体の合成で検証する。
        swapFacade = new ShiftSwapFacade(shiftSwapService,
                new com.mannschaft.app.shift.service.ShiftManageAccessGate(accessControlService,
                        teamShiftSettingsService,
                        new com.mannschaft.app.common.ScopeContentAccessGate(accessControlService,
                                teamIds -> java.util.Set.of())),
                accessControlService, userStatusLookupService, nameResolverService);
    }

    // ========================================
    // テスト用定数・ヘルパー
    // ========================================

    private static final Long SWAP_ID = 400L;
    private static final Long SLOT_ID = 200L;
    private static final Long SCHEDULE_ID = 300L;
    private static final Long TEAM_ID = 100L;
    private static final Long REQUESTER_ID = 10L;
    private static final Long ACCEPTER_ID = 20L;
    private static final Long ADMIN_ID = 30L;

    /** slotId → scheduleId → teamId の scope 解決経路をモックする。 */
    private void givenScopeResolvable() {
        given(slotRepository.findById(SLOT_ID)).willReturn(Optional.of(ShiftSlotEntity.builder()
                .id(SLOT_ID)
                .scheduleId(SCHEDULE_ID)
                .slotDate(LocalDate.of(2026, 3, 1))
                .startTime(LocalTime.of(9, 0))
                .endTime(LocalTime.of(18, 0))
                .assignedUserIds("[" + REQUESTER_ID + "]")
                .build()));
        given(scheduleRepository.findById(SCHEDULE_ID)).willReturn(Optional.of(ShiftScheduleEntity.builder()
                .teamId(TEAM_ID)
                .title("テストシフト")
                .periodType(ShiftPeriodType.WEEKLY)
                .startDate(LocalDate.of(2026, 3, 1))
                .endDate(LocalDate.of(2026, 3, 7))
                // CMP-260903-0701: Facade は scope の公開状態で未公開（DRAFT 等）を閲覧権限の無い人から不在と同じ 404 で隠す。
                // 本テストは公開側の認可と tx 本体の契約を見るので、scope の親は公開済みにする（秘匿は
                // ShiftUnpublishedReadConcealmentFacadeTest・ShiftSwapUnpublishedConcealmentContractIT が固定する）。
                .status(ShiftScheduleStatus.PUBLISHED)
                .publishedAt(java.time.LocalDateTime.of(2026, 2, 20, 9, 0))
                .build()));
    }

    /** 当該ユーザーを「当該チームの一般メンバー（SUPPORTER でない）」として認可を通す。 */
    private void givenTeamMember(Long userId) {
        givenScopeResolvable();
        given(accessControlService.isMember(userId, TEAM_ID, "TEAM")).willReturn(true);
        given(accessControlService.isSupporter(userId, TEAM_ID, "TEAM")).willReturn(false);
    }

    /**
     * 当該ユーザーを「当該チームの ADMIN（または MANAGE_SHIFTS 付き DEPUTY_ADMIN）」として認可を通す。
     * 管理操作の判定は ShiftManageAccessGate が hasAdminOrPermissionInScope を見る（CMP-261125-2114）。
     */
    private void givenTeamAdmin(Long userId) {
        givenScopeResolvable();
        org.mockito.Mockito.lenient().when(accessControlService.hasAdminOrPermissionInScope(
                userId, TEAM_ID, "TEAM", "MANAGE_SHIFTS")).thenReturn(true);
        org.mockito.Mockito.lenient().when(accessControlService.isMember(userId, TEAM_ID, "TEAM")).thenReturn(true);
    }

    private ShiftSwapRequestEntity createPendingSwap() {
        ShiftSwapRequestEntity entity = ShiftSwapRequestEntity.builder()
                .slotId(SLOT_ID)
                .requesterId(REQUESTER_ID)
                .status(SwapRequestStatus.PENDING)
                .reason("体調不良のため")
                .build();
        callOnCreate(entity);
        return entity;
    }

    private ShiftSwapRequestEntity createAcceptedSwap() {
        ShiftSwapRequestEntity entity = createPendingSwap();
        entity.accept(ACCEPTER_ID);
        return entity;
    }

    private SwapRequestResponse createSwapResponse() {
        return SwapRequestResponse.builder()
                .id(SWAP_ID)
                .slotId(SLOT_ID)
                .requesterId(REQUESTER_ID)
                .status("PENDING")
                .reason("体調不良のため")
                .createdAt(LocalDateTime.now())
                .recipientMode("SPECIFIC")
                .build();
    }

    private void callOnCreate(Object entity) {
        try {
            Method method = entity.getClass().getSuperclass().getDeclaredMethod("onCreate");
            method.setAccessible(true);
            method.invoke(entity);
        } catch (Exception ignored) {
        }
    }

    private static final Long OUTSIDER_ID = 40L;
    private static final Long SUPPORTER_ID = 50L;
    private static final Long OTHER_MEMBER_ID = 99L;

    private static final String REASON_OTHERS = "他人同士の依頼（見えてはならない）";
    private static final String REASON_SPECIFIC_TO_ME = "自分が指名された依頼";
    private static final String REASON_OPEN_CALL = "指名なしの依頼";
    private static final String REASON_MINE = "自分が申請した依頼";

    /** 一覧 API の「当該チーム ADMIN」認可をモックする。 */
    private void givenTeamAdminForList(Long userId) {
        given(accessControlService.isAdminOrAbove(userId, TEAM_ID, "TEAM")).willReturn(true);
        given(accessControlService.hasAdminOrPermissionInScope(userId, TEAM_ID, "TEAM", "MANAGE_SHIFTS"))
                .willReturn(true);
        org.mockito.Mockito.lenient().when(accessControlService.isMember(userId, TEAM_ID, "TEAM")).thenReturn(true);
    }

    /** 一覧 API の「当該チームの一般メンバー（SUPPORTER でない）」認可をモックする。 */
    private void givenTeamMemberForList(Long userId) {
        given(accessControlService.isAdminOrAbove(userId, TEAM_ID, "TEAM")).willReturn(false);
        given(accessControlService.isMember(userId, TEAM_ID, "TEAM")).willReturn(true);
        given(accessControlService.isSupporter(userId, TEAM_ID, "TEAM")).willReturn(false);
    }

    /** マッパーを「理由文と申請者だけを写す」実装として振る舞わせ、絞り込み結果をレスポンスで観測できるようにする。 */
    @SuppressWarnings("unchecked")
    private void givenMapperEchoesReasons() {
        given(shiftMapper.toSwapResponseList(any())).willAnswer(invocation -> {
            List<ShiftSwapRequestEntity> entities =
                    (List<ShiftSwapRequestEntity>) invocation.getArgument(0);
            return entities.stream()
                    .map(e -> SwapRequestResponse.builder()
                            .requesterId(e.getRequesterId())
                            .reason(e.getReason())
                            .build())
                    .toList();
        });
    }

    private ShiftSwapRequestEntity swapWith(Long requesterId, String reason,
                                            String recipientMode, String targetUserIdsJson) {
        ShiftSwapRequestEntity entity = ShiftSwapRequestEntity.builder()
                .slotId(SLOT_ID)
                .requesterId(requesterId)
                .status(SwapRequestStatus.PENDING)
                .reason(reason)
                .isOpenCall("OPEN_CALL".equals(recipientMode))
                .recipientMode(recipientMode)
                .targetUserIds(targetUserIdsJson)
                .build();
        callOnCreate(entity);
        return entity;
    }

    /** 自分が関与しない他人同士の依頼（レスポンスに乗ってはならない）。 */
    private ShiftSwapRequestEntity swapOfOthers() {
        return swapWith(REQUESTER_ID, REASON_OTHERS, "SPECIFIC", "[" + OTHER_MEMBER_ID + "]");
    }

    /** 指定ユーザーが交代候補として指名されている依頼。 */
    private ShiftSwapRequestEntity swapSpecificTo(Long targetUserId) {
        return swapWith(REQUESTER_ID, REASON_SPECIFIC_TO_ME, "SPECIFIC", "[" + targetUserId + "]");
    }

    /** 指名なし（OPEN_CALL）の依頼。同一チームの誰でも承諾できる。 */
    private ShiftSwapRequestEntity swapOpenCall() {
        return swapWith(REQUESTER_ID, REASON_OPEN_CALL, "OPEN_CALL", null);
    }

    /** 指定ユーザー自身が申請した依頼。 */
    private ShiftSwapRequestEntity swapRequestedBy(Long requesterId) {
        return swapWith(requesterId, REASON_MINE, "SPECIFIC", null);
    }

    // ========================================
    // listSwapRequests
    // ========================================

    @Nested
    @DisplayName("listSwapRequests")
    class ListSwapRequests {

        @Test
        void 関係する依頼だけの枠と氏名を一括解決する() {
            givenTeamMemberForList(ACCEPTER_ID);
            ShiftSwapRequestEntity visible = swapSpecificTo(ACCEPTER_ID);
            ShiftSwapRequestEntity hidden = swapOfOthers().toBuilder().slotId(999L).requesterId(OTHER_MEMBER_ID).build();
            // CMP-260903-0701: 一般メンバーは未公開シフト表の枠の依頼を除く問い合わせを使う。
            given(swapRepository.findNotHiddenByTeamIdOrderByCreatedAtAsc(TEAM_ID)).willReturn(List.of(hidden, visible));
            SwapRequestResponse row = SwapRequestResponse.builder().slotId(SLOT_ID)
                    .requesterId(REQUESTER_ID).accepterId(ACCEPTER_ID).build();
            given(shiftMapper.toSwapResponseList(List.of(visible))).willReturn(List.of(row, row));
            ShiftSlotEntity slot = ShiftSlotEntity.builder().id(SLOT_ID).scheduleId(SCHEDULE_ID)
                    .slotDate(LocalDate.of(2026, 3, 1)).startTime(LocalTime.of(22, 0))
                    .endTime(LocalTime.of(2, 0)).endsNextDay(true).build();
            given(slotRepository.findAllByIdIn(List.of(SLOT_ID))).willReturn(List.of(slot));
            given(nameResolverService.resolveUserFullNames(List.of(REQUESTER_ID, ACCEPTER_ID)))
                    .willReturn(java.util.Map.of(REQUESTER_ID, "申請者", ACCEPTER_ID, "交代相手"));

            List<SwapRequestResponse> result = swapFacade.listSwapRequests(TEAM_ID, null, ACCEPTER_ID);

            assertThat(result).hasSize(2).allSatisfy(item -> {
                assertThat(item.getRequesterName()).isEqualTo("申請者");
                assertThat(item.getAccepterName()).isEqualTo("交代相手");
                assertThat(item.getSlotDate()).isEqualTo(LocalDate.of(2026, 3, 1));
                assertThat(item.getEndsNextDay()).isTrue();
            });
            verify(slotRepository).findAllByIdIn(List.of(SLOT_ID));
            verify(nameResolverService).resolveUserFullNames(List.of(REQUESTER_ID, ACCEPTER_ID));
        }

        @Test
        void 空一覧は枠も氏名も取得しない() {
            givenTeamAdminForList(ADMIN_ID);
            given(swapRepository.findByTeamIdOrderByCreatedAtAsc(TEAM_ID)).willReturn(List.of());
            given(shiftMapper.toSwapResponseList(List.of())).willReturn(List.of());

            assertThat(swapFacade.listSwapRequests(TEAM_ID, null, ADMIN_ID)).isEmpty();
            verifyNoInteractions(nameResolverService);
            verify(slotRepository, org.mockito.Mockito.never()).findAllByIdIn(any());
        }

        @Test
        void 枠と氏名が解決できなくても既存情報を返す() {
            givenTeamAdminForList(ADMIN_ID);
            ShiftSwapRequestEntity entity = createPendingSwap();
            given(swapRepository.findByTeamIdOrderByCreatedAtAsc(TEAM_ID)).willReturn(List.of(entity));
            SwapRequestResponse row = SwapRequestResponse.builder().id(SWAP_ID).slotId(SLOT_ID)
                    .requesterId(REQUESTER_ID).reason("理由").build();
            given(shiftMapper.toSwapResponseList(List.of(entity))).willReturn(List.of(row));
            given(slotRepository.findAllByIdIn(List.of(SLOT_ID))).willReturn(List.of());
            given(nameResolverService.resolveUserFullNames(List.of(REQUESTER_ID))).willReturn(java.util.Map.of());

            SwapRequestResponse result = swapFacade.listSwapRequests(TEAM_ID, null, ADMIN_ID).get(0);
            assertThat(result.getId()).isEqualTo(SWAP_ID);
            assertThat(result.getReason()).isEqualTo("理由");
            assertThat(result.getRequesterName()).isNull();
            assertThat(result.getAccepterName()).isNull();
            assertThat(result.getSlotDate()).isNull();
            assertThat(result.getEndsNextDay()).isNull();
        }

        @Test
        @DisplayName("交代リクエスト一覧_ステータス指定_当該チームのフィルタ結果返却")
        void 交代リクエスト一覧_ステータス指定_当該チームのフィルタ結果返却() {
            // Given
            ShiftSwapRequestEntity entity = createPendingSwap();
            SwapRequestResponse response = createSwapResponse();
            givenTeamAdminForList(ADMIN_ID);
            given(swapRepository.findByTeamIdAndStatusOrderByCreatedAtAsc(TEAM_ID, SwapRequestStatus.PENDING))
                    .willReturn(List.of(entity));
            given(shiftMapper.toSwapResponseList(List.of(entity)))
                    .willReturn(List.of(response));

            // When
            List<SwapRequestResponse> result = swapFacade.listSwapRequests(TEAM_ID, "PENDING", ADMIN_ID);

            // Then
            assertThat(result).hasSize(1);
        }

        @Test
        @DisplayName("交代リクエスト一覧_ステータス未指定_当該チーム全件返却（全テナント横断しない）")
        void 交代リクエスト一覧_ステータス未指定_当該チーム全件返却() {
            // Given
            ShiftSwapRequestEntity entity = createPendingSwap();
            SwapRequestResponse response = createSwapResponse();
            givenTeamAdminForList(ADMIN_ID);
            given(swapRepository.findByTeamIdOrderByCreatedAtAsc(TEAM_ID))
                    .willReturn(List.of(entity));
            given(shiftMapper.toSwapResponseList(List.of(entity)))
                    .willReturn(List.of(response));

            // When
            List<SwapRequestResponse> result = swapFacade.listSwapRequests(TEAM_ID, null, ADMIN_ID);

            // Then
            assertThat(result).hasSize(1);
            // team スコープの引きのみを使い、全件取得（findAll）へは決して落ちないこと
            verify(swapRepository).findByTeamIdOrderByCreatedAtAsc(TEAM_ID);
            verify(swapRepository, org.mockito.Mockito.never())
                    .findAll(any(org.springframework.data.domain.Pageable.class));
        }

        @Test
        @DisplayName("交代リクエスト一覧_管理者は他人同士の依頼も含め全件見える（回帰防止）")
        void 交代リクエスト一覧_管理者は全件見える() {
            // Given
            givenTeamAdminForList(ADMIN_ID);
            given(swapRepository.findByTeamIdOrderByCreatedAtAsc(TEAM_ID))
                    .willReturn(List.of(swapOfOthers(), swapSpecificTo(ACCEPTER_ID), swapOpenCall()));
            givenMapperEchoesReasons();

            // When
            List<SwapRequestResponse> result = swapFacade.listSwapRequests(TEAM_ID, null, ADMIN_ID);

            // Then
            assertThat(result).extracting(SwapRequestResponse::getReason)
                    .containsExactly(REASON_OTHERS, REASON_SPECIFIC_TO_ME, REASON_OPEN_CALL);
        }

        @Test
        @DisplayName("交代リクエスト一覧_一般メンバーは自分に関係する依頼のみ返る（他人同士の依頼は含まれない）")
        void 交代リクエスト一覧_一般メンバーは自分に関係する依頼のみ() {
            // Given: 一般メンバー（ADMIN でない）でも 403 にならず一覧を引ける
            givenTeamMemberForList(ACCEPTER_ID);
            given(swapRepository.findNotHiddenByTeamIdOrderByCreatedAtAsc(TEAM_ID))
                    .willReturn(List.of(swapOfOthers(), swapSpecificTo(ACCEPTER_ID),
                            swapOpenCall(), swapRequestedBy(ACCEPTER_ID)));
            givenMapperEchoesReasons();

            // When
            List<SwapRequestResponse> result = swapFacade.listSwapRequests(TEAM_ID, null, ACCEPTER_ID);

            // Then: 指名された依頼・指名なし依頼・自分の依頼のみ。他人同士の依頼（理由文が漏れる）は含まれない
            assertThat(result).extracting(SwapRequestResponse::getReason)
                    .containsExactly(REASON_SPECIFIC_TO_ME, REASON_OPEN_CALL, REASON_MINE)
                    .doesNotContain(REASON_OTHERS);
            // CMP-260903-0701: 一般メンバーは未公開シフト表の枠の依頼を含む全件の問い合わせを使わない。
            verify(swapRepository, org.mockito.Mockito.never()).findByTeamIdOrderByCreatedAtAsc(TEAM_ID);
        }

        @Test
        @DisplayName("交代リクエスト一覧_一般メンバー_ステータス指定でも他人同士の依頼は含まれない")
        void 交代リクエスト一覧_一般メンバー_ステータス指定でも絞り込まれる() {
            // Given
            givenTeamMemberForList(ACCEPTER_ID);
            given(swapRepository.findNotHiddenByTeamIdAndStatusOrderByCreatedAtAsc(TEAM_ID, SwapRequestStatus.PENDING))
                    .willReturn(List.of(swapOfOthers(), swapOpenCall()));
            givenMapperEchoesReasons();

            // When
            List<SwapRequestResponse> result = swapFacade.listSwapRequests(TEAM_ID, "PENDING", ACCEPTER_ID);

            // Then
            assertThat(result).extracting(SwapRequestResponse::getReason)
                    .containsExactly(REASON_OPEN_CALL);
        }

        @Test
        @DisplayName("交代リクエスト一覧_当該チームのメンバーでない_BusinessException")
        void 交代リクエスト一覧_当該チームのメンバーでない_BusinessException() {
            // Given: SYSTEM_ADMIN でも ADMIN でもメンバーでもない部外者
            given(accessControlService.isAdminOrAbove(OUTSIDER_ID, TEAM_ID, "TEAM")).willReturn(false);
            given(accessControlService.isMember(OUTSIDER_ID, TEAM_ID, "TEAM")).willReturn(false);

            // When & Then
            assertThatThrownBy(() -> swapFacade.listSwapRequests(TEAM_ID, null, OUTSIDER_ID))
                    .isInstanceOf(BusinessException.class);
        }

        @Test
        @DisplayName("交代リクエスト一覧_SUPPORTERは閲覧できない_BusinessException")
        void 交代リクエスト一覧_SUPPORTERは閲覧できない() {
            // Given
            given(accessControlService.isAdminOrAbove(SUPPORTER_ID, TEAM_ID, "TEAM")).willReturn(false);
            given(accessControlService.isMember(SUPPORTER_ID, TEAM_ID, "TEAM")).willReturn(true);
            given(accessControlService.isSupporter(SUPPORTER_ID, TEAM_ID, "TEAM")).willReturn(true);

            // When & Then
            assertThatThrownBy(() -> swapFacade.listSwapRequests(TEAM_ID, null, SUPPORTER_ID))
                    .isInstanceOf(BusinessException.class);
        }
    }

    // ========================================
    // listMySwapRequests
    // ========================================

    @Nested
    @DisplayName("listMySwapRequests")
    class ListMySwapRequests {

        @Test
        @DisplayName("自分の交代リクエスト一覧取得_正常_リスト返却")
        void 自分の交代リクエスト一覧取得_正常_リスト返却() {
            // Given
            ShiftSwapRequestEntity entity = createPendingSwap();
            SwapRequestResponse response = createSwapResponse();
            given(swapRepository.findByRequesterIdOrderByCreatedAtDesc(REQUESTER_ID))
                    .willReturn(List.of(entity));
            given(shiftMapper.toSwapResponseList(List.of(entity)))
                    .willReturn(List.of(response));

            // When
            List<SwapRequestResponse> result = shiftSwapService.listMySwapRequests(REQUESTER_ID);

            // Then
            assertThat(result).hasSize(1);
        }
    }

    // ========================================
    // createSwapRequest
    // ========================================

    @Nested
    @DisplayName("createSwapRequest")
    class CreateSwapRequest {

        @org.junit.jupiter.api.BeforeEach
        void 作成対象は公開済み本人担当() {
            given(scheduleRepository.findByIdForUpdate(SCHEDULE_ID)).willReturn(Optional.of(
                    ShiftScheduleEntity.builder().teamId(TEAM_ID).title("公開済みの作成対象")
                            .periodType(ShiftPeriodType.WEEKLY).startDate(LocalDate.of(2026, 3, 1))
                            .endDate(LocalDate.of(2026, 3, 7)).status(ShiftScheduleStatus.PUBLISHED)
                            .publishedAt(LocalDateTime.of(2026, 2, 20, 10, 0)).build()));
        }

        @Test
        @DisplayName("交代リクエスト作成_正常_レスポンス返却")
        void 交代リクエスト作成_正常_レスポンス返却() {
            // Given
            CreateSwapRequestRequest req = new CreateSwapRequestRequest(SLOT_ID, "体調不良のため", false, null);
            ShiftSwapRequestEntity savedEntity = createPendingSwap();
            SwapRequestResponse response = createSwapResponse();
            givenTeamMember(REQUESTER_ID);
            given(swapRepository.save(any(ShiftSwapRequestEntity.class))).willReturn(savedEntity);
            given(shiftMapper.toSwapResponse(savedEntity)).willReturn(response);

            // When
            SwapRequestResponse result = swapFacade.createSwapRequest(req, REQUESTER_ID);

            // Then
            assertThat(result).isNotNull();
            verify(swapRepository).save(any(ShiftSwapRequestEntity.class));
        }

        @Test
        @DisplayName("交代リクエスト作成_OPEN_CALL_recipientModeがOPEN_CALL")
        void 交代リクエスト作成_OPEN_CALL_recipientModeがOPEN_CALL() {
            // Given
            CreateSwapRequestRequest req = new CreateSwapRequestRequest(SLOT_ID, "急な用事のため", true, null);
            ShiftSwapRequestEntity savedEntity = ShiftSwapRequestEntity.builder()
                    .slotId(SLOT_ID).requesterId(REQUESTER_ID)
                    .status(SwapRequestStatus.PENDING).isOpenCall(true)
                    .recipientMode("OPEN_CALL").build();
            SwapRequestResponse response = createSwapResponse();
            givenTeamMember(REQUESTER_ID);
            given(swapRepository.save(any(ShiftSwapRequestEntity.class))).willReturn(savedEntity);
            given(shiftMapper.toSwapResponse(savedEntity)).willReturn(response);

            // When
            SwapRequestResponse result = swapFacade.createSwapRequest(req, REQUESTER_ID);

            // Then
            assertThat(result).isNotNull();
            verify(swapRepository).save(any(ShiftSwapRequestEntity.class));
        }

        @Test
        @DisplayName("交代リクエスト作成_SPECIFIC_targetUserIds指定あり")
        void 交代リクエスト作成_SPECIFIC_targetUserIds指定あり() {
            // Given
            CreateSwapRequestRequest req = new CreateSwapRequestRequest(SLOT_ID, "理由", false, List.of(20L, 30L));
            ShiftSwapRequestEntity savedEntity = createPendingSwap();
            SwapRequestResponse response = createSwapResponse();
            givenTeamMember(REQUESTER_ID);
            given(swapRepository.save(any(ShiftSwapRequestEntity.class))).willReturn(savedEntity);
            given(shiftMapper.toSwapResponse(savedEntity)).willReturn(response);

            // When
            SwapRequestResponse result = swapFacade.createSwapRequest(req, REQUESTER_ID);

            // Then
            assertThat(result).isNotNull();
            verify(swapRepository).save(any(ShiftSwapRequestEntity.class));
        }
    }

    // ========================================
    // acceptSwapRequest
    // ========================================

    @Nested
    @DisplayName("acceptSwapRequest")
    class AcceptSwapRequest {

        @Test
        @DisplayName("交代リクエスト承諾_正常_ステータスACCEPTED")
        void 交代リクエスト承諾_正常_ステータスACCEPTED() {
            // Given
            ShiftSwapRequestEntity entity = createPendingSwap();
            SwapRequestResponse response = createSwapResponse();
            given(swapRepository.findById(SWAP_ID)).willReturn(Optional.of(entity));
            givenTeamMember(ACCEPTER_ID);
            given(swapRepository.save(entity)).willReturn(entity);
            given(shiftMapper.toSwapResponse(entity)).willReturn(response);

            // When
            swapFacade.acceptSwapRequest(SWAP_ID, ACCEPTER_ID);

            // Then
            assertThat(entity.getStatus()).isEqualTo(SwapRequestStatus.ACCEPTED);
            assertThat(entity.getAccepterId()).isEqualTo(ACCEPTER_ID);
        }

        @Test
        @DisplayName("交代リクエスト承諾_自分自身_BusinessException")
        void 交代リクエスト承諾_自分自身_BusinessException() {
            // Given
            ShiftSwapRequestEntity entity = createPendingSwap();
            given(swapRepository.findById(SWAP_ID)).willReturn(Optional.of(entity));
            givenTeamMember(REQUESTER_ID);

            // When & Then
            assertThatThrownBy(() -> swapFacade.acceptSwapRequest(SWAP_ID, REQUESTER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(ShiftErrorCode.SWAP_SELF_REQUEST));
        }

        @Test
        @DisplayName("交代リクエスト承諾_PENDING以外_BusinessException")
        void 交代リクエスト承諾_PENDING以外_BusinessException() {
            // Given
            ShiftSwapRequestEntity entity = createAcceptedSwap();
            given(swapRepository.findById(SWAP_ID)).willReturn(Optional.of(entity));
            givenTeamMember(ACCEPTER_ID);

            // When & Then
            assertThatThrownBy(() -> swapFacade.acceptSwapRequest(SWAP_ID, ACCEPTER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(ShiftErrorCode.INVALID_SWAP_STATUS));
        }

        @Test
        @DisplayName("交代リクエスト承諾_存在しない_BusinessException")
        void 交代リクエスト承諾_存在しない_BusinessException() {
            // Given
            given(swapRepository.findById(SWAP_ID)).willReturn(Optional.empty());

            // When & Then
            assertThatThrownBy(() -> swapFacade.acceptSwapRequest(SWAP_ID, ACCEPTER_ID))
                    .isInstanceOf(BusinessException.class);
        }
    }

    // ========================================
    // resolveSwapRequest
    // ========================================

    @Nested
    @DisplayName("resolveSwapRequest")
    class ResolveSwapRequest {

        @Test
        @DisplayName("交代リクエスト承認_APPROVE_正常")
        void 交代リクエスト承認_APPROVE_正常() {
            // Given
            ShiftSwapRequestEntity entity = createAcceptedSwap();
            ResolveSwapRequestRequest req = new ResolveSwapRequestRequest("APPROVE", "承認します");
            SwapRequestResponse response = createSwapResponse();
            given(swapRepository.findById(SWAP_ID)).willReturn(Optional.of(entity));
            givenTeamAdmin(ADMIN_ID);
            given(accessControlService.isMember(ACCEPTER_ID, TEAM_ID, "TEAM")).willReturn(true);
            given(userStatusLookupService.isActive(ACCEPTER_ID)).willReturn(true);
            given(scheduleRepository.findByIdForUpdate(SCHEDULE_ID)).willReturn(Optional.of(
                    ShiftScheduleEntity.builder().status(ShiftScheduleStatus.PUBLISHED)
                            .publishedAt(LocalDateTime.of(2026, 2, 20, 10, 0)).build()));
            given(swapRepository.save(entity)).willReturn(entity);
            given(shiftMapper.toSwapResponse(entity)).willReturn(response);

            // When
            swapFacade.resolveSwapRequest(SWAP_ID, req, ADMIN_ID);

            // Then
            assertThat(entity.getStatus()).isEqualTo(SwapRequestStatus.APPROVED);
            assertThat(entity.getResolvedBy()).isEqualTo(ADMIN_ID);
            assertThat(entity.getAdminNote()).isEqualTo("承認します");
            verify(slotService).replaceAssignmentForSwap(
                    eq(SLOT_ID), eq(REQUESTER_ID), eq(ACCEPTER_ID), eq(ADMIN_ID));
        }

        @Test
        @DisplayName("交代リクエスト却下_REJECT_正常")
        void 交代リクエスト却下_REJECT_正常() {
            // Given
            ShiftSwapRequestEntity entity = createAcceptedSwap();
            ResolveSwapRequestRequest req = new ResolveSwapRequestRequest("REJECT", "却下理由");
            SwapRequestResponse response = createSwapResponse();
            given(swapRepository.findById(SWAP_ID)).willReturn(Optional.of(entity));
            givenTeamAdmin(ADMIN_ID);
            given(swapRepository.save(entity)).willReturn(entity);
            given(shiftMapper.toSwapResponse(entity)).willReturn(response);

            // When
            swapFacade.resolveSwapRequest(SWAP_ID, req, ADMIN_ID);

            // Then
            assertThat(entity.getStatus()).isEqualTo(SwapRequestStatus.REJECTED);
            verifyNoInteractions(slotService, userStatusLookupService);
        }

        @Test
        @DisplayName("交代リクエスト処理_ACCEPTED以外_BusinessException")
        void 交代リクエスト処理_ACCEPTED以外_BusinessException() {
            // Given
            ShiftSwapRequestEntity entity = createPendingSwap();
            ResolveSwapRequestRequest req = new ResolveSwapRequestRequest("APPROVE", null);
            given(swapRepository.findById(SWAP_ID)).willReturn(Optional.of(entity));
            givenTeamAdmin(ADMIN_ID);

            // When & Then
            assertThatThrownBy(() -> swapFacade.resolveSwapRequest(SWAP_ID, req, ADMIN_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(ShiftErrorCode.INVALID_SWAP_STATUS));
        }

        @Test
        @DisplayName("交代リクエスト処理_不正アクション_BusinessException")
        void 交代リクエスト処理_不正アクション_BusinessException() {
            // Given
            ShiftSwapRequestEntity entity = createAcceptedSwap();
            ResolveSwapRequestRequest req = new ResolveSwapRequestRequest("INVALID_ACTION", null);
            given(swapRepository.findById(SWAP_ID)).willReturn(Optional.of(entity));
            givenTeamAdmin(ADMIN_ID);

            // When & Then
            assertThatThrownBy(() -> swapFacade.resolveSwapRequest(SWAP_ID, req, ADMIN_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_001));
        }

        @Test
        @DisplayName("交代リクエスト承認_当該チームのADMINでない_BusinessExceptionでステータス不変")
        void 交代リクエスト承認_当該チームのADMINでない_BusinessException() {
            // Given
            ShiftSwapRequestEntity entity = createAcceptedSwap();
            ResolveSwapRequestRequest req = new ResolveSwapRequestRequest("APPROVE", "承認します");
            given(swapRepository.findById(SWAP_ID)).willReturn(Optional.of(entity));
            givenScopeResolvable();
            // 同一チームの所属者だが ADMIN／MANAGE_SHIFTS 付き DEPUTY_ADMIN ではない（hasAdminOrPermissionInScope は既定で false。
            // Gate は所属者として 403 COMMON_002 を返す）
            given(accessControlService.isMember(ACCEPTER_ID, TEAM_ID, "TEAM")).willReturn(true);

            // When & Then
            assertThatThrownBy(() -> swapFacade.resolveSwapRequest(SWAP_ID, req, ACCEPTER_ID))
                    .isInstanceOf(BusinessException.class);
            assertThat(entity.getStatus()).isEqualTo(SwapRequestStatus.ACCEPTED);
        }
    }

    // ========================================
    // cancelSwapRequest
    // ========================================

    @Nested
    @DisplayName("cancelSwapRequest")
    class CancelSwapRequest {

        @Test
        @DisplayName("交代リクエストキャンセル_正常_ステータスCANCELLED")
        void 交代リクエストキャンセル_正常_ステータスCANCELLED() {
            // Given
            ShiftSwapRequestEntity entity = createPendingSwap();
            given(swapRepository.findById(SWAP_ID)).willReturn(Optional.of(entity));
            given(swapRepository.save(entity)).willReturn(entity);

            // When
            swapFacade.cancelSwapRequest(SWAP_ID, REQUESTER_ID);

            // Then
            assertThat(entity.getStatus()).isEqualTo(SwapRequestStatus.CANCELLED);
            verify(swapRepository).save(entity);
        }

        @Test
        @DisplayName("交代リクエストキャンセル_PENDING以外_BusinessException")
        void 交代リクエストキャンセル_PENDING以外_BusinessException() {
            // Given
            ShiftSwapRequestEntity entity = createAcceptedSwap();
            given(swapRepository.findById(SWAP_ID)).willReturn(Optional.of(entity));

            // When & Then
            assertThatThrownBy(() -> swapFacade.cancelSwapRequest(SWAP_ID, REQUESTER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(ShiftErrorCode.INVALID_SWAP_STATUS));
        }

        @Test
        @DisplayName("交代リクエストキャンセル_存在しない_BusinessException")
        void 交代リクエストキャンセル_存在しない_BusinessException() {
            // Given
            given(swapRepository.findById(SWAP_ID)).willReturn(Optional.empty());

            // When & Then
            assertThatThrownBy(() -> swapFacade.cancelSwapRequest(SWAP_ID, REQUESTER_ID))
                    .isInstanceOf(BusinessException.class);
        }

        @Test
        @DisplayName("交代リクエストキャンセル_申請者でもADMINでもない_BusinessExceptionでステータス不変")
        void 交代リクエストキャンセル_申請者でもADMINでもない_BusinessException() {
            // Given
            ShiftSwapRequestEntity entity = createPendingSwap();
            given(swapRepository.findById(SWAP_ID)).willReturn(Optional.of(entity));
            givenScopeResolvable();
            // 同一チームの所属者だが ADMIN／MANAGE_SHIFTS 付き DEPUTY_ADMIN ではない（Gate は 403 COMMON_002 を返す）
            given(accessControlService.isMember(ACCEPTER_ID, TEAM_ID, "TEAM")).willReturn(true);

            // When & Then
            assertThatThrownBy(() -> swapFacade.cancelSwapRequest(SWAP_ID, ACCEPTER_ID))
                    .isInstanceOf(BusinessException.class);
            assertThat(entity.getStatus()).isEqualTo(SwapRequestStatus.PENDING);
        }
    }
}
