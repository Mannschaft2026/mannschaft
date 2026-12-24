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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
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
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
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

    /**
     * ACCEPTER_ID を指名した PENDING の交代依頼。CMP-261223-1753: 指名した依頼は指名された人しか承諾できないので、
     * 承諾・承認の正常系は「指名された ACCEPTER_ID」の形にする（以前は宛先 null の SPECIFIC で、誰でも承諾できる不具合に依存していた）。
     */
    private ShiftSwapRequestEntity createPendingSwap() {
        return createPendingSwapTo("SPECIFIC", false, "[" + ACCEPTER_ID + "]");
    }

    private ShiftSwapRequestEntity createPendingSwapTo(String recipientMode, boolean isOpenCall, String targetUserIds) {
        ShiftSwapRequestEntity entity = ShiftSwapRequestEntity.builder()
                .slotId(SLOT_ID)
                .requesterId(REQUESTER_ID)
                .status(SwapRequestStatus.PENDING)
                .reason("体調不良のため")
                .recipientMode(recipientMode)
                .isOpenCall(isOpenCall)
                .targetUserIds(targetUserIds)
                .build();
        callOnCreate(entity);
        return entity;
    }

    /** 指名されていない（OTHER_MEMBER_ID だけを指名した）PENDING の交代依頼。 */
    private ShiftSwapRequestEntity createPendingSwapToOther() {
        return createPendingSwapTo("SPECIFIC", false, "[" + OTHER_MEMBER_ID + "]");
    }

    private static void assertErrorCode(Throwable thrown, com.mannschaft.app.common.ErrorCode expected) {
        assertThat(thrown).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) thrown).getErrorCode()).isEqualTo(expected);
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

        @ParameterizedTest(name = "recipientMode={0}")
        @NullSource
        @ValueSource(strings = {"TEMPLATE", ""})
        @DisplayName("CMP-261223-1753: 未知の募集モードは宛先に含まれるだけでは一覧に出ず、申請者・受諾者には引き続き見える")
        void 未知の募集モードは関係者だけに見える(String recipientMode) {
            givenTeamMemberForList(ACCEPTER_ID);
            ShiftSwapRequestEntity addressed =
                    swapWith(REQUESTER_ID, REASON_SPECIFIC_TO_ME, recipientMode, "[" + ACCEPTER_ID + "]");
            ShiftSwapRequestEntity accepted = swapWith(REQUESTER_ID, REASON_OTHERS, recipientMode, null);
            accepted.accept(ACCEPTER_ID);
            ShiftSwapRequestEntity mine = swapWith(ACCEPTER_ID, REASON_MINE, recipientMode, null);
            given(swapRepository.findNotHiddenByTeamIdOrderByCreatedAtAsc(TEAM_ID))
                    .willReturn(List.of(addressed, accepted, mine));
            givenMapperEchoesReasons();

            List<SwapRequestResponse> result = swapFacade.listSwapRequests(TEAM_ID, null, ACCEPTER_ID);

            assertThat(result).extracting(SwapRequestResponse::getReason)
                    .containsExactly(REASON_OTHERS, REASON_MINE);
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

        // ── CMP-261223-1753: 指名した依頼は指名された人だけが承諾できる ──

        @Test
        @DisplayName("CMP-261223-1753: 指名されていない一般メンバーの承諾は不在と同じ 404 SHIFT_005 で、書き込みをしない")
        void 指名外の一般メンバーは404() {
            ShiftSwapRequestEntity entity = createPendingSwapToOther();
            given(swapRepository.findById(SWAP_ID)).willReturn(Optional.of(entity));
            givenTeamMember(ACCEPTER_ID);

            assertErrorCode(catchThrowable(() -> swapFacade.acceptSwapRequest(SWAP_ID, ACCEPTER_ID)),
                    ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
            assertThat(entity.getStatus()).isEqualTo(SwapRequestStatus.PENDING);
            assertThat(entity.getAccepterId()).isNull();
            verify(swapRepository, never()).save(any());
        }

        @ParameterizedTest(name = "targetUserIds={0}")
        @NullSource
        @ValueSource(strings = {"", "[]", "not-json", "{\"a\":1}"})
        @DisplayName("CMP-261223-1753: 宛先が null・空・壊れた値の SPECIFIC は誰も承諾できない（一般メンバーには 404）")
        void 宛先なしのSPECIFICは誰も承諾できない(String targetUserIds) {
            ShiftSwapRequestEntity entity = createPendingSwapTo("SPECIFIC", false, targetUserIds);
            given(swapRepository.findById(SWAP_ID)).willReturn(Optional.of(entity));
            givenTeamMember(ACCEPTER_ID);

            assertErrorCode(catchThrowable(() -> swapFacade.acceptSwapRequest(SWAP_ID, ACCEPTER_ID)),
                    ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
            assertThat(entity.getStatus()).isEqualTo(SwapRequestStatus.PENDING);
            verify(swapRepository, never()).save(any());
        }

        @ParameterizedTest(name = "targetUserIds={0}")
        @ValueSource(strings = {"[%d.9]", "[%d.0]", "[%de0]", "[\"%d\"]", "[%d, true]", "[%d, 1e2]",
                "[%d, {}]", "[%d, [1]]", "[%d, 9223372036854775808]", "[%d] x"})
        @DisplayName("CMP-261223-1753: 整数以外を含む宛先は壊れた値で、切り捨てや型変換で指名扱いにしない（404）")
        void 整数以外を含む宛先は誰も承諾できない(String template) {
            ShiftSwapRequestEntity entity =
                    createPendingSwapTo("SPECIFIC", false, String.format(template, ACCEPTER_ID));
            given(swapRepository.findById(SWAP_ID)).willReturn(Optional.of(entity));
            givenTeamMember(ACCEPTER_ID);

            assertErrorCode(catchThrowable(() -> swapFacade.acceptSwapRequest(SWAP_ID, ACCEPTER_ID)),
                    ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
            assertThat(entity.getStatus()).isEqualTo(SwapRequestStatus.PENDING);
            verify(swapRepository, never()).save(any());
        }

        @ParameterizedTest(name = "targetUserIds={0}")
        @ValueSource(strings = {"[%d]", "[null, %d]"})
        @DisplayName("CMP-261223-1753: 整数の宛先に含まれる人は承諾できる（null 要素は除いて読む・対照）")
        void 整数の宛先は承諾できる(String template) {
            ShiftSwapRequestEntity entity =
                    createPendingSwapTo("SPECIFIC", false, String.format(template, ACCEPTER_ID));
            given(swapRepository.findById(SWAP_ID)).willReturn(Optional.of(entity));
            givenTeamMember(ACCEPTER_ID);
            given(swapRepository.save(entity)).willReturn(entity);
            given(shiftMapper.toSwapResponse(entity)).willReturn(createSwapResponse());

            swapFacade.acceptSwapRequest(SWAP_ID, ACCEPTER_ID);

            assertThat(entity.getAccepterId()).isEqualTo(ACCEPTER_ID);
        }

        @ParameterizedTest(name = "recipientMode={0}")
        @NullSource
        @ValueSource(strings = {"TEMPLATE", ""})
        @DisplayName("CMP-261223-1753: 未知の募集モードは宛先に本人が含まれても承諾できない（404）")
        void 未知の募集モードは誰も承諾できない(String recipientMode) {
            ShiftSwapRequestEntity entity =
                    createPendingSwapTo(recipientMode, false, "[" + ACCEPTER_ID + "]");
            given(swapRepository.findById(SWAP_ID)).willReturn(Optional.of(entity));
            givenTeamMember(ACCEPTER_ID);
            org.mockito.Mockito.lenient().when(swapRepository.save(entity)).thenReturn(entity);

            assertErrorCode(catchThrowable(() -> swapFacade.acceptSwapRequest(SWAP_ID, ACCEPTER_ID)),
                    ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
            assertThat(entity.getStatus()).isEqualTo(SwapRequestStatus.PENDING);
            verify(swapRepository, never()).save(any());
        }

        @Test
        @DisplayName("CMP-261223-1753: 閲覧できる指名外（当該チームの ADMIN）の承諾は 403 COMMON_002 で、書き込みをしない")
        void 指名外の管理者は403() {
            ShiftSwapRequestEntity entity = createPendingSwapToOther();
            given(swapRepository.findById(SWAP_ID)).willReturn(Optional.of(entity));
            givenTeamAdmin(ADMIN_ID);
            org.mockito.Mockito.lenient().when(accessControlService.isAdminOrAbove(ADMIN_ID, TEAM_ID, "TEAM"))
                    .thenReturn(true);

            assertErrorCode(catchThrowable(() -> swapFacade.acceptSwapRequest(SWAP_ID, ADMIN_ID)),
                    CommonErrorCode.COMMON_002);
            assertThat(entity.getStatus()).isEqualTo(SwapRequestStatus.PENDING);
            verify(swapRepository, never()).save(any());
        }

        @Test
        @DisplayName("CMP-261223-1753: 全体募集（OPEN_CALL）は指名に依らず一般メンバーが承諾できる（対照）")
        void 全体募集は承諾できる() {
            ShiftSwapRequestEntity entity = createPendingSwapTo("OPEN_CALL", true, null);
            given(swapRepository.findById(SWAP_ID)).willReturn(Optional.of(entity));
            givenTeamMember(ACCEPTER_ID);
            given(swapRepository.save(entity)).willReturn(entity);
            given(shiftMapper.toSwapResponse(entity)).willReturn(createSwapResponse());

            swapFacade.acceptSwapRequest(SWAP_ID, ACCEPTER_ID);

            assertThat(entity.getStatus()).isEqualTo(SwapRequestStatus.ACCEPTED);
            assertThat(entity.getAccepterId()).isEqualTo(ACCEPTER_ID);
        }

        @Test
        @DisplayName("CMP-261223-1753: isOpenCall=true だけが立つ旧行（recipientMode=SPECIFIC）も全体募集として承諾できる（対照）")
        void isOpenCallだけの旧行も全体募集() {
            ShiftSwapRequestEntity entity = createPendingSwapTo("SPECIFIC", true, null);
            given(swapRepository.findById(SWAP_ID)).willReturn(Optional.of(entity));
            givenTeamMember(ACCEPTER_ID);
            given(swapRepository.save(entity)).willReturn(entity);
            given(shiftMapper.toSwapResponse(entity)).willReturn(createSwapResponse());

            swapFacade.acceptSwapRequest(SWAP_ID, ACCEPTER_ID);

            assertThat(entity.getAccepterId()).isEqualTo(ACCEPTER_ID);
        }

        @Test
        @DisplayName("CMP-261223-1753: 指名外の一般メンバーが PENDING 以外の依頼を叩いても 409 でなく 404（状態の差で実在を漏らさない）")
        void 指名外はPENDING以外でも404() {
            ShiftSwapRequestEntity entity = createPendingSwapToOther();
            entity.accept(OTHER_MEMBER_ID);
            given(swapRepository.findById(SWAP_ID)).willReturn(Optional.of(entity));
            givenTeamMember(ACCEPTER_ID);

            assertErrorCode(catchThrowable(() -> swapFacade.acceptSwapRequest(SWAP_ID, ACCEPTER_ID)),
                    ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
            verify(swapRepository, never()).save(any());
        }

        @Test
        @DisplayName("CMP-261223-1753: TX 本体も読み直した依頼で承諾資格を再判定し、指名外は 404（状態の 409 より前）")
        void TX本体でも指名外は404() {
            ShiftSwapRequestEntity entity = createPendingSwapToOther();
            entity.accept(OTHER_MEMBER_ID);
            given(swapRepository.findById(SWAP_ID)).willReturn(Optional.of(entity));
            givenScopeResolvable();

            assertErrorCode(catchThrowable(() -> shiftSwapService.acceptSwapRequest(SWAP_ID, ACCEPTER_ID)),
                    ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
            verify(swapRepository, never()).save(any());
        }

        @Test
        @DisplayName("CMP-261223-1753: TX 本体の再判定は申請者以外だけ。申請者本人は指名に依らず従来どおり PENDING なら 400 SHIFT_016")
        void TX本体の申請者本人は従来どおり400() {
            ShiftSwapRequestEntity entity = createPendingSwapToOther();
            given(swapRepository.findById(SWAP_ID)).willReturn(Optional.of(entity));
            givenScopeResolvable();

            assertErrorCode(catchThrowable(() -> shiftSwapService.acceptSwapRequest(SWAP_ID, REQUESTER_ID)),
                    ShiftErrorCode.SWAP_SELF_REQUEST);
        }

        @Test
        @DisplayName("CMP-261223-1753: 申請者本人は従来どおり状態の 409 が先（PENDING 以外は SHIFT_013）")
        void TX本体の申請者本人は状態の409が先() {
            ShiftSwapRequestEntity entity = createPendingSwapToOther();
            entity.accept(OTHER_MEMBER_ID);
            given(swapRepository.findById(SWAP_ID)).willReturn(Optional.of(entity));
            givenScopeResolvable();

            assertErrorCode(catchThrowable(() -> shiftSwapService.acceptSwapRequest(SWAP_ID, REQUESTER_ID)),
                    ShiftErrorCode.INVALID_SWAP_STATUS);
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

        // ── CMP-261223-1753: 承認時にも指名を確かめる（マスター裁可 2026-12-23） ──

        @ParameterizedTest(name = "targetUserIds={0}")
        @NullSource
        @ValueSource(strings = {"[99]", "[]", "not-json"})
        @DisplayName("CMP-261223-1753: 受諾者が宛先に含まれない SPECIFIC の ACCEPTED は APPROVE を 403 COMMON_002 で拒否し、担当を差し替えない")
        void 指名外の受諾は承認できない(String targetUserIds) {
            ShiftSwapRequestEntity entity = createPendingSwapTo("SPECIFIC", false, targetUserIds);
            entity.accept(ACCEPTER_ID);
            ResolveSwapRequestRequest req = new ResolveSwapRequestRequest("APPROVE", "承認します");
            given(swapRepository.findById(SWAP_ID)).willReturn(Optional.of(entity));
            givenTeamAdmin(ADMIN_ID);
            org.mockito.Mockito.lenient().when(accessControlService.isMember(ACCEPTER_ID, TEAM_ID, "TEAM"))
                    .thenReturn(true);
            org.mockito.Mockito.lenient().when(userStatusLookupService.isActive(ACCEPTER_ID)).thenReturn(true);
            org.mockito.Mockito.lenient().when(scheduleRepository.findByIdForUpdate(SCHEDULE_ID)).thenReturn(Optional.of(
                    ShiftScheduleEntity.builder().status(ShiftScheduleStatus.PUBLISHED)
                            .publishedAt(LocalDateTime.of(2026, 2, 20, 10, 0)).build()));
            org.mockito.Mockito.lenient().when(swapRepository.save(entity)).thenReturn(entity);

            assertErrorCode(catchThrowable(() -> swapFacade.resolveSwapRequest(SWAP_ID, req, ADMIN_ID)),
                    CommonErrorCode.COMMON_002);
            assertThat(entity.getStatus()).isEqualTo(SwapRequestStatus.ACCEPTED);
            assertThat(entity.getResolvedBy()).isNull();
            verify(slotService, never()).replaceAssignmentForSwap(any(), any(), any(), any());
        }

        @ParameterizedTest(name = "recipientMode={0}")
        @NullSource
        @ValueSource(strings = {"TEMPLATE", ""})
        @DisplayName("CMP-261223-1753: 未知の募集モードの ACCEPTED は受諾者が宛先に含まれても承認できない（403）")
        void 未知の募集モードは承認できない(String recipientMode) {
            ShiftSwapRequestEntity entity =
                    createPendingSwapTo(recipientMode, false, "[" + ACCEPTER_ID + "]");
            entity.accept(ACCEPTER_ID);
            ResolveSwapRequestRequest req = new ResolveSwapRequestRequest("APPROVE", "承認します");
            given(swapRepository.findById(SWAP_ID)).willReturn(Optional.of(entity));
            givenTeamAdmin(ADMIN_ID);
            org.mockito.Mockito.lenient().when(accessControlService.isMember(ACCEPTER_ID, TEAM_ID, "TEAM"))
                    .thenReturn(true);
            org.mockito.Mockito.lenient().when(userStatusLookupService.isActive(ACCEPTER_ID)).thenReturn(true);
            org.mockito.Mockito.lenient().when(scheduleRepository.findByIdForUpdate(SCHEDULE_ID)).thenReturn(Optional.of(
                    ShiftScheduleEntity.builder().status(ShiftScheduleStatus.PUBLISHED)
                            .publishedAt(LocalDateTime.of(2026, 2, 20, 10, 0)).build()));
            org.mockito.Mockito.lenient().when(swapRepository.save(entity)).thenReturn(entity);

            assertErrorCode(catchThrowable(() -> swapFacade.resolveSwapRequest(SWAP_ID, req, ADMIN_ID)),
                    CommonErrorCode.COMMON_002);
            assertThat(entity.getStatus()).isEqualTo(SwapRequestStatus.ACCEPTED);
            verify(slotService, never()).replaceAssignmentForSwap(any(), any(), any(), any());
        }

        @Test
        @DisplayName("CMP-261223-1753: 指名外の受諾も REJECT（却下）はできる")
        void 指名外の受諾も却下はできる() {
            ShiftSwapRequestEntity entity = createPendingSwapToOther();
            entity.accept(ACCEPTER_ID);
            ResolveSwapRequestRequest req = new ResolveSwapRequestRequest("REJECT", "却下理由");
            given(swapRepository.findById(SWAP_ID)).willReturn(Optional.of(entity));
            givenTeamAdmin(ADMIN_ID);
            given(swapRepository.save(entity)).willReturn(entity);
            given(shiftMapper.toSwapResponse(entity)).willReturn(createSwapResponse());

            swapFacade.resolveSwapRequest(SWAP_ID, req, ADMIN_ID);

            assertThat(entity.getStatus()).isEqualTo(SwapRequestStatus.REJECTED);
            verifyNoInteractions(slotService);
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

            // When & Then（ACCEPTER_ID は受諾者で、一覧に出る関係者なので 403。CMP-261224-1608）
            assertErrorCode(catchThrowable(() -> swapFacade.resolveSwapRequest(SWAP_ID, req, ACCEPTER_ID)),
                    CommonErrorCode.COMMON_002);
            assertThat(entity.getStatus()).isEqualTo(SwapRequestStatus.ACCEPTED);
        }

        @Test
        @DisplayName("CMP-261224-1608: 一覧に出ない（指名されず受諾者でもない）一般メンバーの承認・却下は不在と同じ 404 SHIFT_005 で、状態を変えない")
        void 交代リクエスト承認_一覧に出ない一般メンバー_404() {
            // Given: OTHER_MEMBER_ID だけを指名し、第三者が受諾済みの依頼（ACCEPTER_ID には関係が無い）
            ShiftSwapRequestEntity entity = createPendingSwapToOther();
            entity.accept(OTHER_MEMBER_ID);
            given(swapRepository.findById(SWAP_ID)).willReturn(Optional.of(entity));
            givenScopeResolvable();
            // 在籍する一般メンバー（関係の無い依頼では在籍を照会しなくてよいので lenient）
            org.mockito.Mockito.lenient().when(accessControlService.isMember(ACCEPTER_ID, TEAM_ID, "TEAM")).thenReturn(true);

            // When & Then
            for (String action : List.of("APPROVE", "REJECT")) {
                assertErrorCode(catchThrowable(() -> swapFacade.resolveSwapRequest(SWAP_ID,
                        new ResolveSwapRequestRequest(action, null), ACCEPTER_ID)), ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
            }
            assertThat(entity.getStatus()).isEqualTo(SwapRequestStatus.ACCEPTED);
            verify(swapRepository, never()).save(any());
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

            // When & Then（ACCEPTER_ID は指名されていて一覧に出る関係者なので 403。CMP-261224-1608）
            assertErrorCode(catchThrowable(() -> swapFacade.cancelSwapRequest(SWAP_ID, ACCEPTER_ID)),
                    CommonErrorCode.COMMON_002);
            assertThat(entity.getStatus()).isEqualTo(SwapRequestStatus.PENDING);
        }

        @Test
        @DisplayName("CMP-261224-1608: 一覧に出ない（指名されていない）一般メンバーによる他人の取消は不在と同じ 404 SHIFT_005 で、状態を変えない")
        void 交代リクエストキャンセル_一覧に出ない一般メンバー_404() {
            // Given
            ShiftSwapRequestEntity entity = createPendingSwapToOther();
            given(swapRepository.findById(SWAP_ID)).willReturn(Optional.of(entity));
            givenScopeResolvable();
            // 在籍する一般メンバー（関係の無い依頼では在籍を照会しなくてよいので lenient）
            org.mockito.Mockito.lenient().when(accessControlService.isMember(ACCEPTER_ID, TEAM_ID, "TEAM")).thenReturn(true);

            // When & Then
            assertErrorCode(catchThrowable(() -> swapFacade.cancelSwapRequest(SWAP_ID, ACCEPTER_ID)),
                    ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
            assertThat(entity.getStatus()).isEqualTo(SwapRequestStatus.PENDING);
            verify(swapRepository, never()).save(any());
        }
    }
}
