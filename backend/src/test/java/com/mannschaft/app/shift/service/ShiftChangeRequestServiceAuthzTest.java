package com.mannschaft.app.shift.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.shift.ChangeRequestStatus;
import com.mannschaft.app.shift.ChangeRequestType;
import com.mannschaft.app.shift.ShiftErrorCode;
import com.mannschaft.app.shift.entity.ShiftChangeRequestEntity;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.dto.CreateChangeRequestRequest;
import com.mannschaft.app.shift.dto.ReviewChangeRequestRequest;
import com.mannschaft.app.shift.repository.ShiftChangeRequestRepository;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link ShiftChangeRequestFacade#review} の per-scope 認可（認可根治 Phase 3-a / 生穴封鎖）単体テスト。
 *
 * <p>本メソッドはかつて認可がなく「認証済みなら誰でも任意のシフト変更依頼を審査（承認/却下）できる」
 * 生穴であった。本テストは {@code scheduleId → teamId} 解決による IDOR 封鎖込みの per-scope 認可
 *（SYSTEM_ADMIN 短絡 or 当該チーム ADMIN/DEPUTY_ADMIN）が効くことを検証する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ShiftChangeRequestService.review 認可（生穴封鎖）単体テスト")
class ShiftChangeRequestServiceAuthzTest {

    @Mock
    private ShiftChangeRequestRepository changeRequestRepository;
    @Mock
    private ShiftScheduleRepository scheduleRepository;
    /** 認可根治 Wave7: create の slotId 帰属検証（BOLA 封鎖）で使用。 */
    @Mock
    private ShiftSlotRepository slotRepository;
    /** 通知イベントの publish 先（本テストは認可の契約だけを見るため中身は検証しない）。 */
    @Mock
    private org.springframework.context.ApplicationEventPublisher eventPublisher;
    @Mock
    private AccessControlService accessControlService;
    @Mock
    private com.mannschaft.app.common.NameResolverService nameResolverService;
    @Mock
    private com.mannschaft.app.team.service.TeamShiftSettingsService teamShiftSettingsService;

    /** 認可は Facade（tx の外）が行い、通ったものを tx 本体が実行する。応答の契約は両者の合成で検証する。 */
    private ShiftChangeRequestFacade service;

    /** Gate は本物、その下の AccessControlService だけモック（存在オラクル是正 W2 で認可が Gate へ移った）。 */
    @org.junit.jupiter.api.BeforeEach
    void setUpService() {
        ShiftChangeRequestService txService = new ShiftChangeRequestService(
                changeRequestRepository, scheduleRepository, slotRepository, eventPublisher);
        service = new ShiftChangeRequestFacade(txService,
                new ShiftManageAccessGate(accessControlService, teamShiftSettingsService,
                        new com.mannschaft.app.common.ScopeContentAccessGate(accessControlService, teamIds -> java.util.Set.of())),
                nameResolverService);
    }

    // シフト表の builder の既定は DRAFT（未公開）。未公開は閲覧権限の無い一般メンバーに不在と同じ応答で隠す
    // （CMP-260905-1630）ので、越境・権限の契約を見る本テストのシフト表は一般メンバーにも見える COLLECTING にする。
    private static final Long REQUEST_ID = 500L;
    private static final Long SCHEDULE_ID = 70L;
    private static final Long TEAM_ID = 10L;
    private static final Long REVIEWER_ID = 9L;

    private ShiftChangeRequestEntity openRequest() {
        return ShiftChangeRequestEntity.builder()
                .id(REQUEST_ID)
                .scheduleId(SCHEDULE_ID)
                .status(ChangeRequestStatus.OPEN)
                .version(0L)
                .build();
    }

    private ReviewChangeRequestRequest reviewReq() {
        return new ReviewChangeRequestRequest(ChangeRequestStatus.ACCEPTED, "承認", 0L);
    }

    @Test
    @DisplayName("同一チームの所属者だが非ADMINは COMMON_002（scheduleId→teamId 解決後に弾く）")
    void review_非権限者_COMMON_002() {
        given(changeRequestRepository.findById(REQUEST_ID)).willReturn(Optional.of(openRequest()));
        given(scheduleRepository.findById(SCHEDULE_ID)).willReturn(Optional.of(
                ShiftScheduleEntity.builder().teamId(TEAM_ID).status(com.mannschaft.app.shift.ShiftScheduleStatus.COLLECTING).build()));
        // MANAGE_SHIFTS 無し（hasAdminOrPermissionInScope は既定で false）の所属者は 403（CMP-261125-2114）
        given(accessControlService.isMember(REVIEWER_ID, TEAM_ID, "TEAM")).willReturn(true);

        assertThatThrownBy(() -> service.review(REQUEST_ID, reviewReq(), REVIEWER_ID))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining(CommonErrorCode.COMMON_002.getMessage());

        // 認可で弾かれたので保存（審査確定）は行われない
        verify(changeRequestRepository, never()).save(any());
    }

    @Test
    @DisplayName("他チーム（非所属）は不在と同一の CHANGE_REQUEST_NOT_FOUND（存在オラクル是正）")
    void review_越境_CHANGE_REQUEST_NOT_FOUND() {
        given(changeRequestRepository.findById(REQUEST_ID)).willReturn(Optional.of(openRequest()));
        given(scheduleRepository.findById(SCHEDULE_ID)).willReturn(Optional.of(
                ShiftScheduleEntity.builder().teamId(TEAM_ID).status(com.mannschaft.app.shift.ShiftScheduleStatus.COLLECTING).build()));
        given(accessControlService.isAdminOrAbove(REVIEWER_ID, TEAM_ID, "TEAM")).willReturn(false);
        given(accessControlService.isMember(REVIEWER_ID, TEAM_ID, "TEAM")).willReturn(false);

        assertThatThrownBy(() -> service.review(REQUEST_ID, reviewReq(), REVIEWER_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ShiftErrorCode.CHANGE_REQUEST_NOT_FOUND));

        // 認可で弾かれたので保存（審査確定）は行われない
        verify(changeRequestRepository, never()).save(any());
    }

    @Test
    @DisplayName("CMP-261125-2114: チームロールを持たない SYSTEM_ADMIN は短絡せず、部外者と同じ CHANGE_REQUEST_NOT_FOUND（SYSTEM_ADMIN 判定を撃たない）")
    void review_SYSTEM_ADMINは短絡しない() {
        given(changeRequestRepository.findById(REQUEST_ID)).willReturn(Optional.of(openRequest()));
        given(scheduleRepository.findById(SCHEDULE_ID)).willReturn(Optional.of(
                ShiftScheduleEntity.builder().teamId(TEAM_ID).status(com.mannschaft.app.shift.ShiftScheduleStatus.COLLECTING).build()));
        given(accessControlService.isMember(REVIEWER_ID, TEAM_ID, "TEAM")).willReturn(false);
        given(accessControlService.isAdminOrAbove(REVIEWER_ID, TEAM_ID, "TEAM")).willReturn(false);

        assertThatThrownBy(() -> service.review(REQUEST_ID, reviewReq(), REVIEWER_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ShiftErrorCode.CHANGE_REQUEST_NOT_FOUND));

        verify(accessControlService, never()).isSystemAdmin(any());
        verify(changeRequestRepository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("ADMIN／MANAGE_SHIFTS 付き DEPUTY_ADMIN（hasAdminOrPermissionInScope が真）は審査できる（通知の受信者と同じ述語）")
    void review_MANAGE_SHIFTS付きは審査できる() {
        given(changeRequestRepository.findById(REQUEST_ID)).willReturn(Optional.of(openRequest()));
        given(scheduleRepository.findById(SCHEDULE_ID)).willReturn(Optional.of(
                ShiftScheduleEntity.builder().teamId(TEAM_ID).status(com.mannschaft.app.shift.ShiftScheduleStatus.COLLECTING).build()));
        given(accessControlService.hasAdminOrPermissionInScope(REVIEWER_ID, TEAM_ID, "TEAM", "MANAGE_SHIFTS"))
                .willReturn(true);
        org.mockito.Mockito.lenient().when(accessControlService.isMember(REVIEWER_ID, TEAM_ID, "TEAM")).thenReturn(true);
        given(changeRequestRepository.saveAndFlush(any())).willAnswer(inv -> inv.getArgument(0));

        service.review(REQUEST_ID, reviewReq(), REVIEWER_ID);

        verify(changeRequestRepository).saveAndFlush(any());
    }

    // ════════════════════════════════════════════════════════════
    // list — 権限昇格（?role=ADMIN）の封鎖
    //
    // 契約テスト（ShiftChangeRequestScopeContractIT）は Docker 前提で skip され得るため、
    // 認可の要（返却範囲の決定）は Docker 非依存の純 UT でも押さえる。
    // ════════════════════════════════════════════════════════════

    /** 一般メンバー（依頼者本人） */
    private static final Long MEMBER_ID = 21L;

    @Test
    @DisplayName("list: 一般メンバーには自分の依頼のみ返す（全件クエリは呼ばれない）")
    void list_一般メンバーは自分の分のみ() {
        given(scheduleRepository.findById(SCHEDULE_ID)).willReturn(Optional.of(
                ShiftScheduleEntity.builder().teamId(TEAM_ID).status(com.mannschaft.app.shift.ShiftScheduleStatus.COLLECTING).build()));
        given(accessControlService.isAdminOrAbove(MEMBER_ID, TEAM_ID, "TEAM")).willReturn(false);
        given(accessControlService.isMember(MEMBER_ID, TEAM_ID, "TEAM")).willReturn(true);
        given(changeRequestRepository.findAllByRequestedByAndScheduleId(MEMBER_ID, SCHEDULE_ID))
                .willReturn(List.of());

        service.list(SCHEDULE_ID, MEMBER_ID);

        // 「自分の分だけ」のクエリのみが使われ、全件取得は行われない
        verify(changeRequestRepository).findAllByRequestedByAndScheduleId(MEMBER_ID, SCHEDULE_ID);
        verify(changeRequestRepository, never()).findAllByScheduleIdOrderByCreatedAtDesc(any());
    }

    @Test
    @DisplayName("list: 当該チーム ADMIN には全件返す")
    void list_ADMINは全件() {
        given(scheduleRepository.findById(SCHEDULE_ID)).willReturn(Optional.of(
                ShiftScheduleEntity.builder().teamId(TEAM_ID).status(com.mannschaft.app.shift.ShiftScheduleStatus.COLLECTING).build()));
        given(accessControlService.isAdminOrAbove(REVIEWER_ID, TEAM_ID, "TEAM")).willReturn(true);
        given(accessControlService.hasAdminOrPermissionInScope(REVIEWER_ID, TEAM_ID, "TEAM", "MANAGE_SHIFTS"))
                .willReturn(true);
        org.mockito.Mockito.lenient().when(accessControlService.isMember(REVIEWER_ID, TEAM_ID, "TEAM")).thenReturn(true);
        given(changeRequestRepository.findAllByScheduleIdOrderByCreatedAtDesc(SCHEDULE_ID))
                .willReturn(List.of());

        service.list(SCHEDULE_ID, REVIEWER_ID);

        verify(changeRequestRepository).findAllByScheduleIdOrderByCreatedAtDesc(SCHEDULE_ID);
        verify(changeRequestRepository, never()).findAllByRequestedByAndScheduleId(any(), any());
    }

    @Test
    @DisplayName("list: 非メンバーは不在scheduleIdと同一の SHIFT_SCHEDULE_NOT_FOUND（存在オラクル是正）")
    void list_非メンバーはCOMMON_002() {
        given(scheduleRepository.findById(SCHEDULE_ID)).willReturn(Optional.of(
                ShiftScheduleEntity.builder().teamId(TEAM_ID).status(com.mannschaft.app.shift.ShiftScheduleStatus.COLLECTING).build()));
        given(accessControlService.isAdminOrAbove(REVIEWER_ID, TEAM_ID, "TEAM")).willReturn(false);
        given(accessControlService.isMember(REVIEWER_ID, TEAM_ID, "TEAM")).willReturn(false);

        assertThatThrownBy(() -> service.list(SCHEDULE_ID, REVIEWER_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND));

        verify(changeRequestRepository, never()).findAllByScheduleIdOrderByCreatedAtDesc(any());
        verify(changeRequestRepository, never()).findAllByRequestedByAndScheduleId(any(), any());
    }

    // ════════════════════════════════════════════════════════════
    // get — 死文だった IDOR チェックの実装
    // ════════════════════════════════════════════════════════════

    @Test
    @DisplayName("get: 依頼者本人は取得できる（親チーム上限の内側。上限を判定するため schedule からチームを解決する。AC-0159-94）")
    void get_依頼者本人はOK() {
        given(changeRequestRepository.findById(REQUEST_ID))
                .willReturn(Optional.of(requestedBy(MEMBER_ID)));
        // 認可用のチームは論理削除済みの親からも引ける専用の経路（findTeamIdIncludingDeleted）で解決する
        given(scheduleRepository.findTeamIdIncludingDeleted(SCHEDULE_ID)).willReturn(Optional.of(TEAM_ID));

        service.get(REQUEST_ID, MEMBER_ID);

        // 本人一致でも、非公開チームの上限を AND するためチームを解決する（公開側のチームでは結果は従来と同一）
        verify(scheduleRepository).findTeamIdIncludingDeleted(SCHEDULE_ID);
        verify(scheduleRepository, never()).findById(any());
    }

    @Test
    @DisplayName("get: 当該チーム ADMIN は他人の依頼も取得できる")
    void get_チームADMINはOK() {
        given(changeRequestRepository.findById(REQUEST_ID))
                .willReturn(Optional.of(requestedBy(MEMBER_ID)));
        given(scheduleRepository.findById(SCHEDULE_ID)).willReturn(Optional.of(
                ShiftScheduleEntity.builder().teamId(TEAM_ID).status(com.mannschaft.app.shift.ShiftScheduleStatus.COLLECTING).build()));
        given(accessControlService.isAdminOrAbove(REVIEWER_ID, TEAM_ID, "TEAM")).willReturn(true);
        given(accessControlService.hasAdminOrPermissionInScope(REVIEWER_ID, TEAM_ID, "TEAM", "MANAGE_SHIFTS"))
                .willReturn(true);
        org.mockito.Mockito.lenient().when(accessControlService.isMember(REVIEWER_ID, TEAM_ID, "TEAM")).thenReturn(true);

        service.get(REQUEST_ID, REVIEWER_ID);
    }

    @Test
    @DisplayName("get: 他人かつ非 ADMIN は 404 相当（CHANGE_REQUEST_NOT_FOUND / 存在秘匿）")
    void get_他人かつ非ADMINは存在秘匿() {
        given(changeRequestRepository.findById(REQUEST_ID))
                .willReturn(Optional.of(requestedBy(MEMBER_ID)));
        given(scheduleRepository.findById(SCHEDULE_ID)).willReturn(Optional.of(
                ShiftScheduleEntity.builder().teamId(TEAM_ID).status(com.mannschaft.app.shift.ShiftScheduleStatus.COLLECTING).build()));
        given(accessControlService.isAdminOrAbove(REVIEWER_ID, TEAM_ID, "TEAM")).willReturn(false);

        assertThatThrownBy(() -> service.get(REQUEST_ID, REVIEWER_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ShiftErrorCode.CHANGE_REQUEST_NOT_FOUND));
    }

    // ════════════════════════════════════════════════════════════
    // create — 認可根治 Wave7（非メンバーによる他チームへの依頼投入の封鎖）
    // ════════════════════════════════════════════════════════════

    private static final Long SLOT_ID = 800L;

    private CreateChangeRequestRequest createReq(Long slotId) {
        return new CreateChangeRequestRequest(SCHEDULE_ID, slotId, ChangeRequestType.OPEN_CALL, "理由");
    }

    @Test
    @DisplayName("create: 非メンバーは不在scheduleIdと同一の SHIFT_SCHEDULE_NOT_FOUND（存在オラクル是正）")
    void create_非メンバーは不在と同一() {
        given(scheduleRepository.findById(SCHEDULE_ID)).willReturn(Optional.of(
                ShiftScheduleEntity.builder().teamId(TEAM_ID).status(com.mannschaft.app.shift.ShiftScheduleStatus.COLLECTING).build()));
        given(accessControlService.isMember(REVIEWER_ID, TEAM_ID, "TEAM")).willReturn(false);
        given(accessControlService.isAdminOrAbove(REVIEWER_ID, TEAM_ID, "TEAM")).willReturn(false);

        assertThatThrownBy(() -> service.create(createReq(null), REVIEWER_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND));

        verify(changeRequestRepository, never()).save(any());
    }

    @Test
    @DisplayName("create: チームロールを持たない SYSTEM_ADMIN は部外者と同じ SHIFT_SCHEDULE_NOT_FOUND（SYSTEM_ADMIN を特別扱いしない。CMP-261125-2114）")
    void create_非メンバーSYSTEM_ADMINは部外者と同じ() {
        given(scheduleRepository.findById(SCHEDULE_ID)).willReturn(Optional.of(
                ShiftScheduleEntity.builder().teamId(TEAM_ID).status(com.mannschaft.app.shift.ShiftScheduleStatus.COLLECTING).build()));
        given(accessControlService.isMember(REVIEWER_ID, TEAM_ID, "TEAM")).willReturn(false);
        given(accessControlService.isAdminOrAbove(REVIEWER_ID, TEAM_ID, "TEAM")).willReturn(false);

        assertThatThrownBy(() -> service.create(createReq(null), REVIEWER_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND));

        verify(accessControlService, never()).isSystemAdmin(any());
        verify(changeRequestRepository, never()).save(any());
    }

    @Test
    @DisplayName("create: 在籍メンバーでもある SYSTEM_ADMIN は、メンバーとして作成できる")
    void create_メンバーSYSTEM_ADMINは作成できる() {
        given(scheduleRepository.findById(SCHEDULE_ID)).willReturn(Optional.of(
                ShiftScheduleEntity.builder().teamId(TEAM_ID).status(com.mannschaft.app.shift.ShiftScheduleStatus.COLLECTING).build()));
        given(accessControlService.isMember(REVIEWER_ID, TEAM_ID, "TEAM")).willReturn(true);
        given(changeRequestRepository.save(any())).willAnswer(inv -> inv.getArgument(0));

        service.create(createReq(null), REVIEWER_ID);

        verify(changeRequestRepository).save(any());
    }

    @Test
    @DisplayName("create: 別スケジュールの slotId を指定すると SHIFT_SLOT_NOT_FOUND（BOLA・存在秘匿）")
    void create_別スケジュールのslotは404() {
        given(scheduleRepository.findById(SCHEDULE_ID)).willReturn(Optional.of(
                ShiftScheduleEntity.builder().teamId(TEAM_ID).status(com.mannschaft.app.shift.ShiftScheduleStatus.COLLECTING).build()));
        given(accessControlService.isMember(MEMBER_ID, TEAM_ID, "TEAM")).willReturn(true);
        given(slotRepository.findById(SLOT_ID)).willReturn(Optional.of(
                ShiftSlotEntity.builder().scheduleId(999L).build()));

        assertThatThrownBy(() -> service.create(createReq(SLOT_ID), MEMBER_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ShiftErrorCode.SHIFT_SLOT_NOT_FOUND));

        verify(changeRequestRepository, never()).save(any());
    }

    @Test
    @DisplayName("create: メンバー＋自スケジュールの slot なら作成できる（機能非回帰）")
    void create_メンバーは作成できる() {
        given(scheduleRepository.findById(SCHEDULE_ID)).willReturn(Optional.of(
                ShiftScheduleEntity.builder().teamId(TEAM_ID).status(com.mannschaft.app.shift.ShiftScheduleStatus.COLLECTING).build()));
        given(accessControlService.isMember(MEMBER_ID, TEAM_ID, "TEAM")).willReturn(true);
        given(slotRepository.findById(SLOT_ID)).willReturn(Optional.of(
                ShiftSlotEntity.builder().scheduleId(SCHEDULE_ID).build()));
        given(changeRequestRepository.countByRequestedByAndRequestTypeInCurrentMonth(
                MEMBER_ID, ChangeRequestType.OPEN_CALL)).willReturn(0L);
        given(changeRequestRepository.save(any())).willAnswer(inv -> inv.getArgument(0));

        service.create(createReq(SLOT_ID), MEMBER_ID);

        verify(changeRequestRepository).save(any());
    }

    @Test
    @DisplayName("create: SUPPORTER は 403 COMMON_002。シフト表の状態に関わらず保存されず、状態も読まれない（CMP-260826-2127 P2）")
    void create_SUPPORTERは状態に依らず403() {
        for (com.mannschaft.app.shift.ShiftScheduleStatus status : new com.mannschaft.app.shift.ShiftScheduleStatus[] {com.mannschaft.app.shift.ShiftScheduleStatus.DRAFT, com.mannschaft.app.shift.ShiftScheduleStatus.PUBLISHED}) {
            given(scheduleRepository.findById(SCHEDULE_ID)).willReturn(Optional.of(
                    ShiftScheduleEntity.builder().teamId(TEAM_ID).status(status)
                            .publishedAt(status == com.mannschaft.app.shift.ShiftScheduleStatus.PUBLISHED
                                    ? java.time.LocalDateTime.of(2026, 2, 20, 10, 0) : null).build()));
            given(accessControlService.isMember(MEMBER_ID, TEAM_ID, "TEAM")).willReturn(true);
            given(accessControlService.isSupporter(MEMBER_ID, TEAM_ID, "TEAM")).willReturn(true);

            assertThatThrownBy(() -> service.create(createReq(null), MEMBER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_002));
        }
        verify(changeRequestRepository, never()).save(any());
    }

    @Test
    @DisplayName("親スケジュール削除済みの他人の依頼は、get・review・withdraw とも不在依頼と同じ CHANGE_REQUEST_NOT_FOUND（SHIFT_001 を漏らさない）")
    void 親削除済みの他人の依頼は不在依頼と同一応答() {
        given(changeRequestRepository.findById(REQUEST_ID)).willReturn(Optional.of(requestedBy(77L)));
        given(scheduleRepository.findById(SCHEDULE_ID)).willReturn(Optional.empty());

        org.assertj.core.api.ThrowableAssert.ThrowingCallable[] calls = {
                () -> service.get(REQUEST_ID, REVIEWER_ID),
                () -> service.review(REQUEST_ID, reviewReq(), REVIEWER_ID),
                () -> service.withdraw(REQUEST_ID, REVIEWER_ID)};
        for (org.assertj.core.api.ThrowableAssert.ThrowingCallable call : calls) {
            assertThatThrownBy(call)
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(ShiftErrorCode.CHANGE_REQUEST_NOT_FOUND));
        }
        verify(changeRequestRepository, never()).save(any());
    }

    /** 指定ユーザーが依頼者である変更依頼を作る */
    private ShiftChangeRequestEntity requestedBy(Long requesterId) {
        return ShiftChangeRequestEntity.builder()
                .id(REQUEST_ID)
                .scheduleId(SCHEDULE_ID)
                .status(ChangeRequestStatus.OPEN)
                .requestedBy(requesterId)
                .version(0L)
                .build();
    }

    @Test
    @DisplayName("withdraw: チームロールを持たない SYSTEM_ADMIN は部外者と同じ CHANGE_REQUEST_NOT_FOUND（特別扱いしない）")
    void withdraw_SYSTEM_ADMINは部外者と同じ() {
        ShiftChangeRequestEntity entity = requestedBy(MEMBER_ID);
        given(changeRequestRepository.findById(REQUEST_ID)).willReturn(Optional.of(entity));
        given(scheduleRepository.findById(SCHEDULE_ID)).willReturn(Optional.of(
                ShiftScheduleEntity.builder().teamId(TEAM_ID).status(com.mannschaft.app.shift.ShiftScheduleStatus.COLLECTING).build()));
        given(accessControlService.isMember(REVIEWER_ID, TEAM_ID, "TEAM")).willReturn(false);
        given(accessControlService.isAdminOrAbove(REVIEWER_ID, TEAM_ID, "TEAM")).willReturn(false);

        assertThatThrownBy(() -> service.withdraw(REQUEST_ID, REVIEWER_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ShiftErrorCode.CHANGE_REQUEST_NOT_FOUND));

        assertThat(entity.getStatus()).isEqualTo(ChangeRequestStatus.OPEN);
        verify(changeRequestRepository, never()).save(any());
    }

    @Test
    @DisplayName("withdraw: 依頼者本人は取り下げられる")
    void withdraw_本人かつSYSTEM_ADMINは取り下げられる() {
        ShiftChangeRequestEntity entity = requestedBy(REVIEWER_ID);
        given(changeRequestRepository.findById(REQUEST_ID)).willReturn(Optional.of(entity));
        given(scheduleRepository.findTeamIdIncludingDeleted(SCHEDULE_ID)).willReturn(Optional.of(TEAM_ID));

        service.withdraw(REQUEST_ID, REVIEWER_ID);

        assertThat(entity.getStatus()).isEqualTo(ChangeRequestStatus.WITHDRAWN);
        verify(changeRequestRepository).save(entity);
    }
}
