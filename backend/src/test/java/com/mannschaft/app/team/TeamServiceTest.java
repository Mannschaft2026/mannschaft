package com.mannschaft.app.team;

import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.duplicatename.DuplicateNameConfirmationDetails;
import com.mannschaft.app.common.duplicatename.DuplicateNameConfirmationRequiredException;
import com.mannschaft.app.common.duplicatename.DuplicateNameGuardService;
import com.mannschaft.app.common.duplicatename.DuplicateNameScopeKind;
import com.mannschaft.app.common.storage.MediaUrlResolver;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.dto.MembershipCreateRequest;
import com.mannschaft.app.membership.entity.MembershipEntity;
import com.mannschaft.app.membership.repository.MembershipRepository;
import com.mannschaft.app.membership.service.MembershipService;
import com.mannschaft.app.membership.query.MemberQueryDispatcher;
import com.mannschaft.app.membership.service.ScopeMemberCalendarSettingService;
import com.mannschaft.app.role.entity.UserRoleEntity;
import com.mannschaft.app.role.repository.RoleRepository;
import com.mannschaft.app.role.repository.UserRoleRepository;
import com.mannschaft.app.role.service.AdminRoleMutationLockService;
import com.mannschaft.app.team.dto.CreateTeamRequest;
import com.mannschaft.app.team.dto.TeamResponse;
import com.mannschaft.app.team.dto.UpdateTeamRequest;
import com.mannschaft.app.team.entity.TeamEntity;
import com.mannschaft.app.social.repository.TeamFriendRepository;
import com.mannschaft.app.team.repository.TeamBlockRepository;
import com.mannschaft.app.team.repository.TeamRepository;
import com.mannschaft.app.team.service.TeamService;
import com.mannschaft.app.team.service.TeamShiftSettingsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.springframework.context.ApplicationEventPublisher;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
@DisplayName("TeamService 単体テスト")
class TeamServiceTest {

    @Mock private TeamRepository teamRepository;
    @Mock private TeamBlockRepository teamBlockRepository;
    @Mock private UserRoleRepository userRoleRepository;
    @Mock private RoleRepository roleRepository;
    @Mock private UserRepository userRepository;
    @Mock private TeamFriendRepository teamFriendRepository;
    @Mock private TeamShiftSettingsService teamShiftSettingsService;
    @Mock private MembershipService membershipService;
    @Mock private MembershipRepository membershipRepository;
    @Mock private ApplicationEventPublisher eventPublisher;
    @Mock private MediaUrlResolver mediaUrlResolver;
    @Mock private MemberQueryDispatcher memberQueryDispatcher;
    @Mock private ScopeMemberCalendarSettingService scopeMemberCalendarSettingService;
    @Mock private AdminRoleMutationLockService adminRoleMutationLockService;
    @Mock private DuplicateNameGuardService duplicateNameGuardService;
    @Mock private com.mannschaft.app.team.service.TeamOrgLifecycleCleanupService teamOrgLifecycleCleanupService;
    @Mock private com.mannschaft.app.common.featuregate.ExtendedScopeGate extendedScopeGate;
    @InjectMocks private TeamService service;

    @org.junit.jupiter.api.BeforeEach
    void injectExtendedScopeGate() {
        // 本体はフィールド注入（コンストラクタを変えない）。@InjectMocks は構築後にフィールドへ入れないので手で入れる。
        org.springframework.test.util.ReflectionTestUtils.setField(service, "extendedScopeGate", extendedScopeGate);
    }

    private static final Long USER_ID = 1L;
    private static final Long TEAM_ID = 10L;
    private static final String TEAM_SLUG = "test-team";

    /**
     * 検分 P1-2 是正: {@code checkForCreateAndRun} は「候補判定→createAction 実行」を一体で
     * 行う契約になったため、既定では候補ゼロ相当として {@code createAction} をそのまま実行し
     * 結果を返すようスタブする。重複確認フローそのものを検証するテストは個別に上書きする。
     */
    @BeforeEach
    void stubDuplicateNameGuardToProceedByDefault() {
        lenient().when(duplicateNameGuardService.checkForCreateAndRun(
                        any(), any(), any(), anyBoolean(), any(), any(), any()))
                .thenAnswer(inv -> {
                    java.util.function.Supplier<?> createAction = inv.getArgument(6);
                    return createAction.get();
                });
    }

    @Nested
    @DisplayName("createTeam")
    class CreateTeam {

        @Test
        @DisplayName("正常系: チームが作成され作成者がADMINになる")
        void 作成_正常_保存() {
            // Given
            CreateTeamRequest req = new CreateTeamRequest("テストチーム", "sports", "東京都", "渋谷区", null, null, null, null, false, null);
            given(adminRoleMutationLockService.lockAdminRoleIdForCreation(USER_ID)).willReturn(Optional.of(1L));
            given(userRoleRepository.save(any(UserRoleEntity.class))).willAnswer(inv -> inv.getArgument(0));
            given(teamFriendRepository.countFriendsByTeamId(any())).willReturn(0L);
            // F00.5 Phase 5: SUPPORTER カウントを memberships 経由に切替
            given(membershipRepository.countActiveByScopeAndRoleKind(any(), any(), any())).willReturn(0L);

            // When
            ApiResponse<TeamResponse> result = service.createTeam(USER_ID, req);

            // Then
            assertThat(result.getData().getBasicInfo().name()).isEqualTo("テストチーム");
            verify(teamRepository).save(any(TeamEntity.class));
            verify(userRoleRepository).save(any(UserRoleEntity.class));
            // F00.5 認可基盤根治: memberships にも MEMBER として入会させる（join 経由）
            org.mockito.ArgumentCaptor<MembershipCreateRequest> captor =
                    org.mockito.ArgumentCaptor.forClass(MembershipCreateRequest.class);
            verify(membershipService).join(captor.capture());
            MembershipCreateRequest joinReq = captor.getValue();
            assertThat(joinReq.getUserId()).isEqualTo(USER_ID);
            assertThat(joinReq.getScopeType()).isEqualTo(ScopeType.TEAM);
            assertThat(joinReq.getRoleKind()).isEqualTo(RoleKind.MEMBER);
            assertThat(joinReq.getSource()).isEqualTo("TEAM_CREATE");
        }

        @Test
        @DisplayName("柱③-A AC-02: 同名候補があり未確認なら"
                + "DuplicateNameConfirmationRequiredExceptionをそのまま伝播する")
        void 作成_チーム名重複_確認要求例外を伝播する() {
            CreateTeamRequest req = new CreateTeamRequest(
                    "既存チーム", "sports", null, null, null, null, null, null, false, null);

            DuplicateNameConfirmationRequiredException expected =
                    new DuplicateNameConfirmationRequiredException(
                            new DuplicateNameConfirmationDetails("fp", 123L, java.util.List.of(), 0));
            org.mockito.BDDMockito.willThrow(expected)
                    .given(duplicateNameGuardService)
                    .checkForCreateAndRun(eq(DuplicateNameScopeKind.TEAM), eq("既存チーム"), eq(USER_ID),
                            eq(false), org.mockito.ArgumentMatchers.isNull(), any(), any());

            assertThatThrownBy(() -> service.createTeam(USER_ID, req))
                    .isSameAs(expected);
            verify(teamRepository, org.mockito.Mockito.never()).save(any(TeamEntity.class));
        }

        @Test
        @DisplayName("柱③-A AC-06/AC-10: guardが続行を許可すればconfirmDuplicate=true"
                + "＋fingerprintでも同名チームを作成できる")
        void 作成_チーム名重複_確認済みなら作成できる() {
            CreateTeamRequest req = new CreateTeamRequest(
                    "既存チーム", "sports", null, null, null, null, null, null,
                    true, "valid-fingerprint");
            given(adminRoleMutationLockService.lockAdminRoleIdForCreation(USER_ID)).willReturn(Optional.of(1L));
            given(userRoleRepository.save(any(UserRoleEntity.class))).willAnswer(inv -> inv.getArgument(0));
            given(teamFriendRepository.countFriendsByTeamId(any())).willReturn(0L);
            given(membershipRepository.countActiveByScopeAndRoleKind(any(), any(), any())).willReturn(0L);

            ApiResponse<TeamResponse> result = service.createTeam(USER_ID, req);

            assertThat(result.getData().getBasicInfo().name()).isEqualTo("既存チーム");
            verify(duplicateNameGuardService).checkForCreateAndRun(
                    eq(DuplicateNameScopeKind.TEAM), eq("既存チーム"), eq(USER_ID),
                    eq(true), eq("valid-fingerprint"), any(), any());
        }
    }

    @Nested
    @DisplayName("getTeam")
    class GetTeam {

        @Test
        @DisplayName("異常系: チーム不在でTEAM_001例外")
        void 取得_不在_例外() {
            // Given
            given(teamRepository.findBySlugAndDeletedAtIsNullAndLifecycleStatus(TEAM_SLUG, TeamEntity.LifecycleStatus.ACTIVE)).willReturn(Optional.empty());

            // When / Then
            assertThatThrownBy(() -> service.getTeam(TEAM_SLUG))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("TEAM_001"));
        }

        @Test
        @DisplayName("F09.19.10: numericIdに内部BIGINT IDが返される(Spotlight scopeId解決用)")
        void numericIdに内部BIGINT_IDが返される() {
            // Given: slug は名称由来の非数値文字列（数値化不能な現実のケースを模す）
            TeamEntity team = TeamEntity.builder()
                    .slug(TEAM_SLUG).name("テストチーム").template("sports")
                    .visibility(TeamEntity.Visibility.PUBLIC)
                    .build();
            org.springframework.test.util.ReflectionTestUtils.setField(team, "id", TEAM_ID);
            given(teamRepository.findBySlugAndDeletedAtIsNullAndLifecycleStatus(TEAM_SLUG, TeamEntity.LifecycleStatus.ACTIVE)).willReturn(Optional.of(team));
            given(teamFriendRepository.countFriendsByTeamId(any())).willReturn(0L);
            given(membershipRepository.countActiveByScopeAndRoleKind(any(), any(), any())).willReturn(0L);
            given(userRoleRepository.countByTeamId(any())).willReturn(0L);

            // When
            TeamResponse res = service.getTeam(TEAM_SLUG).getData();

            // Then
            assertThat(res.getNumericId()).isEqualTo(TEAM_ID);
            // id/slug は URL識別子のまま（正準はslug。numericIdはURLに使わない内部連携専用）
            assertThat(res.getId()).isEqualTo(res.getSlug());
        }
    }

    /**
     * F15.4 Phase 5-α: 未ログイン公開エンドポイント用 {@code getPublicTeam}。
     * 設計書 §4.3 のステータスマッピング（不在 / 削除 / archived / 非 PUBLIC → 404）を確認する。
     */
    @Nested
    @DisplayName("getPublicTeam (F15.4 Phase 5-α)")
    class GetPublicTeam {

        @Test
        @DisplayName("正常系: PUBLIC かつ未 archive かつ未削除なら DTO を返す")
        void 公開取得_正常() {
            TeamEntity team = TeamEntity.builder()
                    .name("公開店舗")
                    .template("salon")
                    .visibility(TeamEntity.Visibility.PUBLIC)
                    .supporterEnabled(true)
                    .build();
            given(teamRepository.findById(TEAM_ID)).willReturn(Optional.of(team));

            var dto = service.getPublicTeam(TEAM_ID);

            assertThat(dto).isNotNull();
            assertThat(dto.name()).isEqualTo("公開店舗");
            assertThat(dto.template()).isEqualTo("salon");
        }

        @Test
        @DisplayName("異常系: チーム不在 → TEAM_001（404 にマップ）")
        void 公開取得_不在_404() {
            given(teamRepository.findById(TEAM_ID)).willReturn(Optional.empty());

            assertThatThrownBy(() -> service.getPublicTeam(TEAM_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("TEAM_001"));
        }

        @Test
        @DisplayName("異常系: archived チーム → TEAM_001（マスター裁可: 一律 404）")
        void 公開取得_archived_404() {
            TeamEntity team = TeamEntity.builder()
                    .name("凍結店舗")
                    .template("salon")
                    .visibility(TeamEntity.Visibility.PUBLIC)
                    .supporterEnabled(true)
                    .build();
            team.archive();
            given(teamRepository.findById(TEAM_ID)).willReturn(Optional.of(team));

            assertThatThrownBy(() -> service.getPublicTeam(TEAM_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("TEAM_001"));
        }

        @Test
        @DisplayName("異常系: 論理削除済み → TEAM_001（@SQLRestriction 抜けの安全網）")
        void 公開取得_deleted_404() {
            TeamEntity team = TeamEntity.builder()
                    .name("削除店舗")
                    .template("salon")
                    .visibility(TeamEntity.Visibility.PUBLIC)
                    .supporterEnabled(true)
                    .build();
            team.softDelete();
            given(teamRepository.findById(TEAM_ID)).willReturn(Optional.of(team));

            assertThatThrownBy(() -> service.getPublicTeam(TEAM_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("TEAM_001"));
        }

        @Test
        @DisplayName("異常系: visibility=GUESTS_AND_ABOVE → TEAM_001（IDOR 対策で 404）")
        void 公開取得_guestsAndAbove_404() {
            TeamEntity team = TeamEntity.builder()
                    .name("組織内店舗")
                    .template("salon")
                    .visibility(TeamEntity.Visibility.GUESTS_AND_ABOVE)
                    .supporterEnabled(true)
                    .build();
            given(teamRepository.findById(TEAM_ID)).willReturn(Optional.of(team));

            assertThatThrownBy(() -> service.getPublicTeam(TEAM_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("TEAM_001"));
        }

        @Test
        @DisplayName("異常系: visibility=MEMBERS_AND_ABOVE → TEAM_001（IDOR 対策で 404）")
        void 公開取得_membersAndAbove_404() {
            TeamEntity team = TeamEntity.builder()
                    .name("非公開店舗")
                    .template("salon")
                    .visibility(TeamEntity.Visibility.MEMBERS_AND_ABOVE)
                    .supporterEnabled(false)
                    .build();
            given(teamRepository.findById(TEAM_ID)).willReturn(Optional.of(team));

            assertThatThrownBy(() -> service.getPublicTeam(TEAM_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("TEAM_001"));
        }
    }

    @Nested
    @DisplayName("archiveTeam")
    class ArchiveTeam {

        @Test
        @DisplayName("異常系: 既にアーカイブ済みでTEAM_002例外")
        void アーカイブ_既済_例外() {
            // Given
            TeamEntity team = TeamEntity.builder().name("テスト").template("sports")
                    .visibility(TeamEntity.Visibility.GUESTS_AND_ABOVE).build();
            team.archive(); // archivedAtをセット
            given(teamRepository.findByIdForUpdate(TEAM_ID)).willReturn(Optional.of(team));

            // When / Then
            assertThatThrownBy(() -> service.archiveTeam(TEAM_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("TEAM_002"));
        }

        @Test
        @DisplayName("CMP-261203-1520: チーム自身のアーカイブ API も TeamArchivedEvent を発行する（会費契約の期末解約のきっかけ）")
        void 自身のアーカイブもイベントを発行する() {
            TeamEntity team = TeamEntity.builder().name("テスト").template("sports")
                    .visibility(TeamEntity.Visibility.GUESTS_AND_ABOVE).build();
            given(teamRepository.findByIdForUpdate(TEAM_ID)).willReturn(Optional.of(team));

            service.archiveTeam(TEAM_ID);

            org.mockito.ArgumentCaptor<Object> event = org.mockito.ArgumentCaptor.forClass(Object.class);
            org.mockito.Mockito.verify(eventPublisher, org.mockito.Mockito.atLeastOnce()).publishEvent(event.capture());
            assertThat(event.getAllValues())
                    .filteredOn(value -> value instanceof com.mannschaft.app.team.event.TeamArchivedEvent)
                    .singleElement().isInstanceOfSatisfying(
                            com.mannschaft.app.team.event.TeamArchivedEvent.class,
                            e -> assertThat(e.getTeamId()).isEqualTo(TEAM_ID));
        }

        @Test
        @DisplayName("F01.2.1 2-D: 他ドメインの tx からのアーカイブは、加盟の片付けを持ち込まず TeamArchivedEvent を発行する")
        void 他ドメインからのアーカイブはイベントを発行する() {
            TeamEntity team = TeamEntity.builder().name("テスト").template("sports")
                    .visibility(TeamEntity.Visibility.GUESTS_AND_ABOVE).build();
            given(teamRepository.findByIdForUpdate(TEAM_ID)).willReturn(Optional.of(team));

            service.archiveTeamDeferringAffiliationCleanup(TEAM_ID);

            assertThat(team.getArchivedAt()).isNotNull();
            org.mockito.ArgumentCaptor<Object> event = org.mockito.ArgumentCaptor.forClass(Object.class);
            org.mockito.Mockito.verify(eventPublisher, org.mockito.Mockito.times(2)).publishEvent(event.capture());
            assertThat(event.getAllValues()).filteredOn(value -> value instanceof com.mannschaft.app.team.event.TeamArchivedEvent)
                    .singleElement().isInstanceOfSatisfying(
                    com.mannschaft.app.team.event.TeamArchivedEvent.class,
                    e -> assertThat(e.getTeamId()).isEqualTo(TEAM_ID));
            assertThat(event.getAllValues()).filteredOn(value -> value instanceof com.mannschaft.app.common.event.PersonalInviteScopeClosedEvent)
                    .singleElement().isInstanceOfSatisfying(com.mannschaft.app.common.event.PersonalInviteScopeClosedEvent.class,
                            e -> {
                                assertThat(e.getScopeType()).isEqualTo("TEAM");
                                assertThat(e.getScopeId()).isEqualTo(TEAM_ID);
                                assertThat(e.getClosureGeneration()).isEqualTo(1);
                            });
        }
    }

    @Nested
    @DisplayName("unarchiveTeam")
    class UnarchiveTeam {

        @Test
        @DisplayName("F01.2.1 2-D・§4.5: 片付けの前に解除されても、チーム行をロックして残った PENDING を同じ tx で片付ける（復元しない）。"
                + "片付けの削除は永続化コンテキストをクリアするので、解除は片付けより前に済ませる（検分3巡目 High 1）")
        void 解除の前に残ったPENDINGを片付ける() {
            TeamEntity team = TeamEntity.builder().name("テスト").template("sports")
                    .visibility(TeamEntity.Visibility.GUESTS_AND_ABOVE).build();
            team.archive();
            given(teamRepository.findByIdForUpdate(TEAM_ID)).willReturn(Optional.of(team));
            given(teamOrgLifecycleCleanupService.cancelPendingOfArchivedTeam(any(), eq("テスト")))
                    .willAnswer(inv -> {
                        // 片付けの前に解除が済んでいること（片付けの後の Entity の変更は detached で保存されない）
                        assertThat(team.getArchivedAt()).isNull();
                        return 1;
                    });

            service.unarchiveTeam(TEAM_ID);

            assertThat(team.getArchivedAt()).isNull();
            verify(teamOrgLifecycleCleanupService).cancelPendingOfArchivedTeam(any(), eq("テスト"));
        }

        @Test
        @DisplayName("アーカイブされていないチームの解除では片付けを呼ばない")
        void 未アーカイブなら片付けを呼ばない() {
            TeamEntity team = TeamEntity.builder().name("テスト").template("sports")
                    .visibility(TeamEntity.Visibility.GUESTS_AND_ABOVE).build();
            given(teamRepository.findByIdForUpdate(TEAM_ID)).willReturn(Optional.of(team));

            service.unarchiveTeam(TEAM_ID);

            org.mockito.Mockito.verifyNoInteractions(teamOrgLifecycleCleanupService);
        }

        @Test
        @DisplayName("F01.2.1 2-D D-3T: 他ドメインの tx からの解除は、加盟の片付けを持ち込まず TeamUnarchivedEvent を発行する")
        void 他ドメインからの解除はイベントを発行する() {
            TeamEntity team = TeamEntity.builder().name("テスト").template("sports")
                    .visibility(TeamEntity.Visibility.GUESTS_AND_ABOVE).build();
            team.archive();
            assertThat(team.getClosureGeneration()).as("アーカイブ（閉鎖）で閉鎖の世代が進む").isEqualTo(1L);
            given(teamRepository.findByIdForUpdate(TEAM_ID)).willReturn(Optional.of(team));

            service.unarchiveTeamDeferringAffiliationCleanup(TEAM_ID);

            assertThat(team.getArchivedAt()).isNull();
            assertThat(team.getClosureGeneration()).as("閉鎖の世代は解除しても戻らない").isEqualTo(1L);
            org.mockito.Mockito.verifyNoInteractions(teamOrgLifecycleCleanupService);
            org.mockito.ArgumentCaptor<Object> event = org.mockito.ArgumentCaptor.forClass(Object.class);
            org.mockito.Mockito.verify(eventPublisher).publishEvent(event.capture());
            assertThat(event.getValue()).isInstanceOfSatisfying(
                    com.mannschaft.app.team.event.TeamUnarchivedEvent.class,
                    e -> assertThat(e.getTeamId()).isEqualTo(TEAM_ID));
        }
    }

    @Nested
    @DisplayName("updateTeam")
    class UpdateTeam {

        @Test
        @DisplayName("正常系: F15.4 Phase 5-β - mapEmbedUrl が保存されレスポンスに含まれる")
        void 更新_mapEmbedUrl_保存() {
            // Given
            TeamEntity team = TeamEntity.builder()
                    .name("テスト").template("sports")
                    .visibility(TeamEntity.Visibility.PUBLIC)
                    .supporterEnabled(false)
                    .build();
            given(teamRepository.findById(TEAM_ID)).willReturn(Optional.of(team));
            given(teamRepository.save(any(TeamEntity.class))).willAnswer(inv -> inv.getArgument(0));
            given(teamFriendRepository.countFriendsByTeamId(any())).willReturn(0L);
            given(membershipRepository.countActiveByScopeAndRoleKind(any(), any(), any())).willReturn(0L);

            String embedUrl = "https://www.google.com/maps/embed?pb=!1m18!1m12!1m3!1d12345";
            UpdateTeamRequest req = new UpdateTeamRequest(
                    null, null, null, null, null, null, null, null, null,
                    embedUrl, 1L);

            // When
            ApiResponse<TeamResponse> result = service.updateTeam(TEAM_ID, req);

            // Then
            assertThat(result.getData().getMetadata().mapEmbedUrl()).isEqualTo(embedUrl);
            verify(teamRepository).save(any(TeamEntity.class));
        }

        @Test
        @DisplayName("回帰防止: 既存エンティティをUPDATE_id不変かつ新規行を作らない(toBuilder id欠落INSERT化の根治)")
        void 更新_既存エンティティをUPDATE_id不変かつ新規行を作らない() {
            // Given: findById で取得した id 採番済みの managed entity を模す。
            // BaseEntity#id は setter を持たないため ReflectionTestUtils で採番済み状態を再現する。
            TeamEntity team = TeamEntity.builder()
                    .slug(TEAM_SLUG)
                    .name("旧名称").template("sports")
                    .visibility(TeamEntity.Visibility.PUBLIC)
                    .supporterEnabled(false)
                    .build();
            org.springframework.test.util.ReflectionTestUtils.setField(team, "id", TEAM_ID);
            given(teamRepository.findById(TEAM_ID)).willReturn(Optional.of(team));
            given(teamRepository.save(any(TeamEntity.class))).willAnswer(inv -> inv.getArgument(0));
            given(teamFriendRepository.countFriendsByTeamId(any())).willReturn(0L);
            given(membershipRepository.countActiveByScopeAndRoleKind(any(), any(), any())).willReturn(0L);

            UpdateTeamRequest req = new UpdateTeamRequest(
                    "新名称", null, null, null, null, null, null, null, null,
                    null, 1L);

            // When
            service.updateTeam(TEAM_ID, req);

            // Then: save に渡るのは findById で取得した「まさにその」managed entity（別インスタンスではない）。
            // id が保持されているので save は UPDATE になり、新規 INSERT（id=null・slug 一意制約違反500）は起きない。
            org.mockito.ArgumentCaptor<TeamEntity> captor =
                    org.mockito.ArgumentCaptor.forClass(TeamEntity.class);
            verify(teamRepository).save(captor.capture());
            TeamEntity saved = captor.getValue();
            assertThat(saved).isSameAs(team);
            assertThat(saved.getId()).isEqualTo(TEAM_ID); // id 欠落（INSERT 化）が起きていない
            assertThat(saved.getSlug()).isEqualTo(TEAM_SLUG); // slug 据置
            assertThat(saved.getName()).isEqualTo("新名称"); // 部分更新が反映
        }

        @Test
        @DisplayName("正常系: mapEmbedUrl=null の場合は既存値が保持される")
        void 更新_mapEmbedUrl_null時既存維持() {
            // Given
            TeamEntity team = TeamEntity.builder()
                    .name("テスト").template("sports")
                    .visibility(TeamEntity.Visibility.PUBLIC)
                    .supporterEnabled(false)
                    .mapEmbedUrl("https://www.google.com/maps/embed?pb=existing")
                    .build();
            given(teamRepository.findById(TEAM_ID)).willReturn(Optional.of(team));
            given(teamRepository.save(any(TeamEntity.class))).willAnswer(inv -> inv.getArgument(0));
            given(teamFriendRepository.countFriendsByTeamId(any())).willReturn(0L);
            given(membershipRepository.countActiveByScopeAndRoleKind(any(), any(), any())).willReturn(0L);

            UpdateTeamRequest req = new UpdateTeamRequest(
                    "新名称", null, null, null, null, null, null, null, null,
                    null, 1L);

            // When
            ApiResponse<TeamResponse> result = service.updateTeam(TEAM_ID, req);

            // Then
            assertThat(result.getData().getMetadata().mapEmbedUrl()).isEqualTo("https://www.google.com/maps/embed?pb=existing");
        }
    }

    @Nested
    @DisplayName("followTeam")
    class FollowTeam {

        @Test
        @DisplayName("異常系: ブロックされている場合TEAM_004例外")
        void フォロー_ブロック_例外() {
            // Given
            TeamEntity team = TeamEntity.builder().name("テスト").template("sports")
                    .visibility(TeamEntity.Visibility.GUESTS_AND_ABOVE).build();
            given(teamRepository.findById(TEAM_ID)).willReturn(Optional.of(team));
            given(teamBlockRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).willReturn(true);

            // When / Then
            assertThatThrownBy(() -> service.followTeam(USER_ID, TEAM_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("TEAM_004"));
        }

        @Test
        @DisplayName("異常系: 既にSUPPORTERとして所属している場合TEAM_003例外")
        void フォロー_既所属_例外() {
            // Given
            TeamEntity team = TeamEntity.builder().name("テスト").template("sports")
                    .visibility(TeamEntity.Visibility.GUESTS_AND_ABOVE).build();
            given(teamRepository.findById(TEAM_ID)).willReturn(Optional.of(team));
            given(teamBlockRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).willReturn(false);
            // F00.5 Phase 5: memberships ベースの重複チェック
            given(membershipRepository.existsActiveByUserAndScopeAndRoleKind(
                    USER_ID, ScopeType.TEAM, TEAM_ID, RoleKind.SUPPORTER)).willReturn(true);

            // When / Then
            assertThatThrownBy(() -> service.followTeam(USER_ID, TEAM_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("TEAM_003"));
        }

        @Test
        @DisplayName("正常系: memberships に SUPPORTER として入会される")
        void フォロー_正常_入会() {
            // Given
            TeamEntity team = TeamEntity.builder().name("テスト").template("sports")
                    .visibility(TeamEntity.Visibility.GUESTS_AND_ABOVE).build();
            given(teamRepository.findById(TEAM_ID)).willReturn(Optional.of(team));
            given(teamBlockRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).willReturn(false);
            given(membershipRepository.existsActiveByUserAndScopeAndRoleKind(
                    USER_ID, ScopeType.TEAM, TEAM_ID, RoleKind.SUPPORTER)).willReturn(false);

            // When
            service.followTeam(USER_ID, TEAM_ID);

            // Then
            verify(membershipService).join(any(MembershipCreateRequest.class));
        }
    }

    /**
     * 画像 URL 根治 Phase 1: チーム詳細（toResponse）・公開詳細（getPublicTeam）の
     * icon/banner が生 R2 キーではなく {@link MediaUrlResolver} の解決済み署名付き表示 URL に
     * なることを検証する。{@code mapEmbedUrl} は R2 キーではないため素通し（resolver を通さない）。
     */
    @Nested
    @DisplayName("画像URL解決（MediaUrlResolver 配線）")
    class MediaUrlResolution {

        private static final String ICON_KEY = "team/10/icon/x.png";
        private static final String BANNER_KEY = "team/10/banner/y.png";
        private static final String SIGNED_ICON = "https://signed/icon.png?sig=ic";
        private static final String SIGNED_BANNER = "https://signed/banner.png?sig=bn";
        private static final String MAP_EMBED = "https://www.google.com/maps/embed?pb=!1m18";

        private void stubCommonCounts() {
            given(teamFriendRepository.countFriendsByTeamId(any())).willReturn(0L);
            given(membershipRepository.countActiveByScopeAndRoleKind(any(), any(), any())).willReturn(0L);
            given(userRoleRepository.countByTeamId(any())).willReturn(0L);
        }

        @Test
        @DisplayName("AC-6/AC-10: toResponse の metadata.iconUrl/bannerUrl は解決値・mapEmbedUrl は素通し")
        void toResponse_解決値が乗る_mapEmbedは素通し() {
            // Given
            TeamEntity team = TeamEntity.builder()
                    .slug(TEAM_SLUG).name("画像チーム").template("sports")
                    .visibility(TeamEntity.Visibility.PUBLIC)
                    .iconUrl(ICON_KEY).bannerUrl(BANNER_KEY).mapEmbedUrl(MAP_EMBED)
                    .build();
            given(teamRepository.findBySlugAndDeletedAtIsNullAndLifecycleStatus(TEAM_SLUG, TeamEntity.LifecycleStatus.ACTIVE)).willReturn(Optional.of(team));
            stubCommonCounts();
            given(mediaUrlResolver.resolve(ICON_KEY)).willReturn(SIGNED_ICON);
            given(mediaUrlResolver.resolve(BANNER_KEY)).willReturn(SIGNED_BANNER);

            // When
            TeamResponse res = service.getTeam(TEAM_SLUG).getData();

            // Then: icon/banner は署名付き表示 URL へ解決される
            assertThat(res.getMetadata().iconUrl()).isEqualTo(SIGNED_ICON);
            assertThat(res.getMetadata().bannerUrl()).isEqualTo(SIGNED_BANNER);
            // AC-10: mapEmbedUrl は R2 キーではないため resolver を通さず素通し
            assertThat(res.getMetadata().mapEmbedUrl()).isEqualTo(MAP_EMBED);
            verify(mediaUrlResolver, org.mockito.Mockito.never()).resolve(MAP_EMBED);
        }

        @Test
        @DisplayName("AC-7: DB の icon/banner が null ならレスポンスも null（resolver(null)→null 経由）")
        void toResponse_DBがnullならnull() {
            // Given: icon/banner 未設定（null）
            TeamEntity team = TeamEntity.builder()
                    .slug(TEAM_SLUG).name("画像なしチーム").template("sports")
                    .visibility(TeamEntity.Visibility.PUBLIC)
                    .build();
            given(teamRepository.findBySlugAndDeletedAtIsNullAndLifecycleStatus(TEAM_SLUG, TeamEntity.LifecycleStatus.ACTIVE)).willReturn(Optional.of(team));
            stubCommonCounts();
            // resolver はモック既定で null を返す（resolve(null)→null の縮退を模す）

            // When
            TeamResponse res = service.getTeam(TEAM_SLUG).getData();

            // Then
            assertThat(res.getMetadata().iconUrl()).isNull();
            assertThat(res.getMetadata().bannerUrl()).isNull();
        }

        @Test
        @DisplayName("AC-6(公開詳細): getPublicTeam の icon/banner も解決値・mapEmbedUrl は素通し")
        void getPublicTeam_解決値が乗る() {
            // Given
            TeamEntity team = TeamEntity.builder()
                    .name("公開画像店舗").template("salon")
                    .visibility(TeamEntity.Visibility.PUBLIC)
                    .iconUrl(ICON_KEY).bannerUrl(BANNER_KEY).mapEmbedUrl(MAP_EMBED)
                    .build();
            given(teamRepository.findById(TEAM_ID)).willReturn(Optional.of(team));
            given(mediaUrlResolver.resolve(ICON_KEY)).willReturn(SIGNED_ICON);
            given(mediaUrlResolver.resolve(BANNER_KEY)).willReturn(SIGNED_BANNER);

            // When
            var dto = service.getPublicTeam(TEAM_ID);

            // Then
            assertThat(dto.iconUrl()).isEqualTo(SIGNED_ICON);
            assertThat(dto.bannerUrl()).isEqualTo(SIGNED_BANNER);
            assertThat(dto.mapEmbedUrl()).isEqualTo(MAP_EMBED);
            verify(mediaUrlResolver, org.mockito.Mockito.never()).resolve(MAP_EMBED);
        }
    }

    @Nested
    @DisplayName("assertActiveTeamExists")
    class AssertActiveTeamExists {

        @Test
        @DisplayName("ACTIVEチームは通過する")
        void activeは通過する() {
            TeamEntity team = TeamEntity.builder()
                    .name("有効チーム")
                    .template("sports")
                    .lifecycleStatus(TeamEntity.LifecycleStatus.ACTIVE)
                    .build();
            given(teamRepository.findById(TEAM_ID)).willReturn(Optional.of(team));

            service.assertActiveTeamExists(TEAM_ID);

            verify(teamRepository).findById(TEAM_ID);
        }

        @Test
        @DisplayName("PROVISIONEDチームはTEAM_001で拒否する")
        void provisionedは拒否する() {
            TeamEntity team = TeamEntity.builder()
                    .name("承諾前チーム")
                    .template("sports")
                    .lifecycleStatus(TeamEntity.LifecycleStatus.PROVISIONED)
                    .build();
            given(teamRepository.findById(TEAM_ID)).willReturn(Optional.of(team));

            assertThatThrownBy(() -> service.assertActiveTeamExists(TEAM_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(TeamErrorCode.TEAM_001));
        }
    }

    /**
     * CMP-260912-1525: チームメンバーの一括取得。
     *
     * <p>ページング経路（{@code getMembers}）は 1 ページ要求ごとに
     * {@code queryMemberIdentities} を呼ぶ＝所属情報を全件走査する。したがって
     * 全員を見たい画面が全ページをめくると総走査量が「人数 × ページ数」になる。
     * 一括経路はページ数に関係なく走査を 1 回に固定する。ここではその
     * <b>呼び出し回数そのもの</b>を機械的に押さえる（「1 回あたりが軽い」では不可）。</p>
     */
    @Nested
    @DisplayName("getAllMembers（全メンバー一括取得）")
    class GetAllMembers {

        private static final int MEMBER_COUNT = 250;
        private static final int PAGE_SIZE = 100;

        /** 走査結果に相当する軽量行（表示名・アバターは未解決）。 */
        private java.util.List<com.mannschaft.app.membership.dto.MemberDto> identities() {
            java.util.List<com.mannschaft.app.membership.dto.MemberDto> list = new java.util.ArrayList<>();
            for (int i = 0; i < MEMBER_COUNT; i++) {
                list.add(new com.mannschaft.app.membership.dto.MemberDto(
                        (long) i, null, null, "MEMBER", java.time.LocalDateTime.of(2026, 1, 1, 0, 0)));
            }
            return list;
        }

        /** 実体化は「表示名を埋めて返す」ものとして振る舞わせる（件数・並び順は入力どおり）。 */
        private void stubDispatcher() {
            given(teamRepository.findById(TEAM_ID)).willReturn(Optional.of(TeamEntity.builder()
                    .name("大規模チーム").template("sports")
                    .visibility(TeamEntity.Visibility.PUBLIC)
                    .build()));
            given(memberQueryDispatcher.queryMemberIdentities(TEAM_ID, ScopeType.TEAM, null))
                    .willReturn(identities());
            given(memberQueryDispatcher.hydrate(any())).willAnswer(inv -> {
                java.util.List<com.mannschaft.app.membership.dto.MemberDto> in = inv.getArgument(0);
                return in.stream()
                        .map(d -> new com.mannschaft.app.membership.dto.MemberDto(
                                d.userId(), "user" + d.userId(), null, d.roleName(), d.joinedAt()))
                        .toList();
            });
            given(scopeMemberCalendarSettingService.resolveColors(eq(ScopeType.TEAM), eq(TEAM_ID), any()))
                    .willReturn(java.util.Map.of());
        }

        @Test
        @DisplayName("AC-2/AC-3: 全員を 1 回で返し、所属情報の走査はちょうど 1 回に留まる")
        void 一括取得_走査は1回() {
            // Given
            stubDispatcher();

            // When
            var all = service.getAllMembers(TEAM_ID);

            // Then: 全員が 1 回の呼び出しで揃う
            assertThat(all).hasSize(MEMBER_COUNT);
            // 所属情報の全件走査（＝重い処理）はちょうど 1 回。ページ数に比例して増えない。
            verify(memberQueryDispatcher, org.mockito.Mockito.times(1))
                    .queryMemberIdentities(TEAM_ID, ScopeType.TEAM, null);
            // 実体化も 1 回で、渡されるのは全員ぶん（ページごとの小分けではない）
            org.mockito.ArgumentCaptor<java.util.List<com.mannschaft.app.membership.dto.MemberDto>> captor =
                    org.mockito.ArgumentCaptor.forClass(java.util.List.class);
            verify(memberQueryDispatcher, org.mockito.Mockito.times(1)).hydrate(captor.capture());
            assertThat(captor.getValue()).hasSize(MEMBER_COUNT);
            verify(scopeMemberCalendarSettingService, org.mockito.Mockito.times(1))
                    .resolveColors(eq(ScopeType.TEAM), eq(TEAM_ID), any());
        }

        @Test
        @DisplayName("AC-3: 同じ人数をページング経路で全ページめくると走査がページ数ぶん走る（一括はその 1/N）")
        void ページング経路は走査がページ数に比例する() {
            // Given
            stubDispatcher();
            int totalPages = (MEMBER_COUNT + PAGE_SIZE - 1) / PAGE_SIZE;

            // When: 全ページをめくる
            for (int page = 0; page < totalPages; page++) {
                service.getMembers(TEAM_ID, org.springframework.data.domain.PageRequest.of(page, PAGE_SIZE));
            }

            // Then: 走査はページ数ぶん走っている（これが二乗の正体）
            verify(memberQueryDispatcher, org.mockito.Mockito.times(totalPages))
                    .queryMemberIdentities(TEAM_ID, ScopeType.TEAM, null);
            assertThat(totalPages).isGreaterThan(1);
        }

        @Test
        @DisplayName("AC-4: 一括取得の内容・並び順・件数が全ページを連結したものと一致する")
        void 一括とページング連結が一致する() {
            // Given
            stubDispatcher();
            int totalPages = (MEMBER_COUNT + PAGE_SIZE - 1) / PAGE_SIZE;

            // When
            var all = service.getAllMembers(TEAM_ID);
            java.util.List<com.mannschaft.app.role.dto.MemberResponse> concatenated = new java.util.ArrayList<>();
            long totalElements = 0;
            for (int page = 0; page < totalPages; page++) {
                var paged = service.getMembers(TEAM_ID, org.springframework.data.domain.PageRequest.of(page, PAGE_SIZE));
                concatenated.addAll(paged.getData());
                totalElements = paged.getMeta().getTotal();
            }

            // Then
            assertThat(totalElements).isEqualTo(MEMBER_COUNT);
            assertThat(all).hasSameSizeAs(concatenated);
            assertThat(all.stream().map(com.mannschaft.app.role.dto.MemberResponse::getUserId).toList())
                    .isEqualTo(concatenated.stream()
                            .map(com.mannschaft.app.role.dto.MemberResponse::getUserId).toList());
            assertThat(all.stream().map(com.mannschaft.app.role.dto.MemberResponse::getRoleName).toList())
                    .isEqualTo(concatenated.stream()
                            .map(com.mannschaft.app.role.dto.MemberResponse::getRoleName).toList());
        }
    }
}
