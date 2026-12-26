package com.mannschaft.app.organization;

import static com.mannschaft.app.role.service.PlatformAccountJudgedFixture.judged;
import static com.mannschaft.app.role.service.PlatformAccountJudgedFixture.general;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.event.PersonalInviteScopeClosedEvent;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.duplicatename.DuplicateNameCandidate;
import com.mannschaft.app.common.duplicatename.DuplicateNameConfirmationDetails;
import com.mannschaft.app.common.duplicatename.DuplicateNameConfirmationRequiredException;
import com.mannschaft.app.common.duplicatename.DuplicateNameGuardService;
import com.mannschaft.app.common.duplicatename.DuplicateNameScopeKind;
import com.mannschaft.app.common.storage.MediaUrlResolver;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.dto.MembershipCreateRequest;
import com.mannschaft.app.membership.service.MembershipService;
import com.mannschaft.app.organization.dto.CreateOrganizationRequest;
import com.mannschaft.app.organization.dto.OrganizationResponse;
import com.mannschaft.app.organization.dto.OrganizationSummaryResponse;
import com.mannschaft.app.organization.dto.UpdateOrganizationRequest;
import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.organization.repository.OrganizationRepository;
import com.mannschaft.app.organization.service.OrganizationHierarchyService;
import com.mannschaft.app.organization.service.OrganizationMembershipService;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.role.entity.UserRoleEntity;
import com.mannschaft.app.role.repository.RoleRepository;
import com.mannschaft.app.role.repository.UserRoleRepository;
import com.mannschaft.app.role.service.AdminRoleMutationLockService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.springframework.context.ApplicationEventPublisher;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link OrganizationService} の単体テスト（ファサード自身が担う組織 CRUD・アーカイブ・検索）。
 *
 * <p>リファクタリング Phase 5: メンバー・フォロー系は {@link OrganizationMembershipService} へ、
 * 階層表示は {@link OrganizationHierarchyService} へ切り出された。
 * これらに委譲されるメソッド (getMembers/followOrganization/unfollowOrganization/getTeams/
 * getAllMembers/getAncestors/getChildren) のテストは各サービス専用のテストクラスに移送済み。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("OrganizationService 単体テスト")
class OrganizationServiceTest {

    private static final Long USER_ID = 1L;
    private static final Long ORG_ID = 10L;
    private static final String ORG_SLUG = "test-org";
    private static final Long ADMIN_ROLE_ID = 100L;

    @Mock private com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService scopeLifecycleLockService;

    @Mock
    private OrganizationRepository organizationRepository;

    @Mock
    private UserRoleRepository userRoleRepository;

    @Mock
    private RoleRepository roleRepository;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    @Mock
    private OrganizationMembershipService organizationMembershipService;

    @Mock
    private OrganizationHierarchyService organizationHierarchyService;

    @Mock
    private MembershipService membershipService;

    @Mock
    private MediaUrlResolver mediaUrlResolver;

    @Mock
    private AdminRoleMutationLockService adminRoleMutationLockService;

    @Mock
    private DuplicateNameGuardService duplicateNameGuardService;

    /** F01.2.1 2-D: 組織の論理削除でチームグループを同じ tx で論理削除する。 */
    @Mock
    private com.mannschaft.app.organization.teamgroup.repository.OrgTeamGroupRepository orgTeamGroupRepository;

    /** CMP-261021-0838: 自動採番は slug 履歴の予約も確認する。 */
    @Mock
    private com.mannschaft.app.organization.repository.OrganizationSlugHistoryRepository organizationSlugHistoryRepository;

    @org.mockito.Mock
    private com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy platformAccountAffiliationPolicy;

    @InjectMocks
    private OrganizationService organizationService;

    @BeforeEach
    void injectClockAndScopeLifecycleLock() {
        // Clock は Mockito で作れない（abstract の JDK 型を spy しない）ので、実時計を差し込む
        ReflectionTestUtils.setField(organizationService, "clock", java.time.Clock.systemUTC());
        ReflectionTestUtils.setField(organizationService, "scopeLifecycleLockService", scopeLifecycleLockService);
    }

    /**
     * 検分 P1-2 是正: {@code checkForCreateAndRun} は「候補判定→createAction 実行」を
     * ロック保持中に一体で行う契約になったため、既定では候補ゼロ相当として
     * {@code createAction} をそのまま実行し結果を返すようスタブする（多数の既存テストが
     * 「重複なしで正常作成される」前提のため）。重複確認フローそのものを検証するテストは
     * このデフォルトを個別に上書きする。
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

    // ========================================
    // createOrganization
    // ========================================

    @Nested
    @DisplayName("createOrganization")
    class CreateOrganization {

        @Test
        @DisplayName("正常作成_組織とADMINロールが保存される")
        void 正常作成_組織とADMINロールが保存される() {
            CreateOrganizationRequest req = new CreateOrganizationRequest(
                    "テスト組織", "SCHOOL", "東京都", "渋谷区", "PUBLIC", null, null);

            given(adminRoleMutationLockService.lockAdminRoleIdForCreation(USER_ID))
                    .willReturn(Optional.of(ADMIN_ROLE_ID));

            given(organizationRepository.save(any(OrganizationEntity.class)))
                    .willAnswer(inv -> inv.getArgument(0));

            ApiResponse<OrganizationResponse> response =
                    judged(general(USER_ID), () -> organizationService.createOrganization(USER_ID, req));

            assertThat(response.getData().getBasicInfo().name()).isEqualTo("テスト組織");
            assertThat(response.getData().getHierarchy().orgType()).isEqualTo("SCHOOL");
            assertThat(response.getData().getVisibility().visibility()).isEqualTo("PUBLIC");
            verify(organizationRepository).save(any(OrganizationEntity.class));
            verify(userRoleRepository).save(any(UserRoleEntity.class));
            // F00.5 認可基盤根治: memberships にも MEMBER として入会させる（join 経由）
            org.mockito.ArgumentCaptor<MembershipCreateRequest> captor =
                    org.mockito.ArgumentCaptor.forClass(MembershipCreateRequest.class);
            verify(membershipService).join(captor.capture());
            MembershipCreateRequest joinReq = captor.getValue();
            assertThat(joinReq.getUserId()).isEqualTo(USER_ID);
            assertThat(joinReq.getScopeType()).isEqualTo(ScopeType.ORGANIZATION);
            assertThat(joinReq.getRoleKind()).isEqualTo(RoleKind.MEMBER);
            assertThat(joinReq.getSource()).isEqualTo("ORG_CREATE");
        }

        @Test
        @DisplayName("不正なorgTypeはCOMMON_001へ変換され、組織を保存しない")
        void 不正なorgTypeは入力エラー() {
            CreateOrganizationRequest req = new CreateOrganizationRequest(
                    "テスト組織", "CLUB", "東京都", "渋谷区", "PUBLIC", null, null);

            assertThatThrownBy(() -> judged(general(USER_ID), () -> organizationService.createOrganization(USER_ID, req)))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_001));
            verifyNoInteractions(duplicateNameGuardService);
            verify(organizationRepository, org.mockito.Mockito.never()).save(any(OrganizationEntity.class));
            verify(userRoleRepository, org.mockito.Mockito.never()).save(any(UserRoleEntity.class));
        }

        @Test
        @DisplayName("柱③-A AC-02: 同名候補があり未確認なら"
                + "DuplicateNameConfirmationRequiredExceptionをそのまま伝播する")
        void 組織名重複_確認要求例外を伝播する() {
            CreateOrganizationRequest req = new CreateOrganizationRequest(
                    "既存組織", "SCHOOL", null, null, null, null, null);
            req.setConfirmDuplicate(false);

            DuplicateNameConfirmationRequiredException expected =
                    new DuplicateNameConfirmationRequiredException(
                            new DuplicateNameConfirmationDetails("fp", 123L, java.util.List.of(), 0));
            org.mockito.BDDMockito.willThrow(expected)
                    .given(duplicateNameGuardService)
                    .checkForCreateAndRun(eq(DuplicateNameScopeKind.ORGANIZATION), eq("既存組織"), eq(USER_ID),
                            eq(false), org.mockito.ArgumentMatchers.isNull(), any(), any());

            assertThatThrownBy(() -> judged(general(USER_ID), () -> organizationService.createOrganization(USER_ID, req)))
                    .isSameAs(expected);
            // 作成処理（save/ADMIN紐付け）まで到達していないことを確認する。
            verify(organizationRepository, org.mockito.Mockito.never()).save(any(OrganizationEntity.class));
        }

        @Test
        @DisplayName("柱③-A AC-06/AC-10: guardが続行を許可(通常返り)すればconfirmDuplicate=true"
                + "＋有効fingerprintでも同名で作成できる")
        void 組織名重複_確認済みなら作成できる() {
            CreateOrganizationRequest req = new CreateOrganizationRequest(
                    "既存組織", "SCHOOL", null, null, null, null, null);
            req.setConfirmDuplicate(true);
            req.setDuplicateNameFingerprint("valid-fingerprint");

            // guard は confirmDuplicate=true + 有効 fingerprint の場合、例外を投げず正常返却する
            // （デフォルトの mock void 挙動＝何もしない、をもって「続行許可」を表現）。
            given(adminRoleMutationLockService.lockAdminRoleIdForCreation(USER_ID))
                    .willReturn(Optional.of(ADMIN_ROLE_ID));
            given(organizationRepository.save(any(OrganizationEntity.class)))
                    .willAnswer(inv -> inv.getArgument(0));

            ApiResponse<OrganizationResponse> response =
                    judged(general(USER_ID), () -> organizationService.createOrganization(USER_ID, req));

            assertThat(response.getData().getBasicInfo().name()).isEqualTo("既存組織");
            verify(duplicateNameGuardService).checkForCreateAndRun(
                    eq(DuplicateNameScopeKind.ORGANIZATION), eq("既存組織"), eq(USER_ID),
                    eq(true), eq("valid-fingerprint"), any(), any());
        }

        @Test
        @DisplayName("柱③-A AC-05: 候補供給コールバックはfindActiveByNormalizedNameForUpdateの結果を"
                + "可視性ルールに従い変換する")
        void 候補供給コールバック_可視性ルールで変換() {
            CreateOrganizationRequest req = new CreateOrganizationRequest(
                    "既存組織", "SCHOOL", null, null, null, null, null);

            OrganizationEntity publicCandidate = OrganizationEntity.builder()
                    .name("既存組織").visibility(OrganizationEntity.Visibility.PUBLIC).build();
            ReflectionTestUtils.setField(publicCandidate, "id", 10L);
            OrganizationEntity privateCandidate = OrganizationEntity.builder()
                    .name("既存組織").visibility(OrganizationEntity.Visibility.PRIVATE).build();
            ReflectionTestUtils.setField(privateCandidate, "id", 20L);
            given(organizationRepository.findActiveByNormalizedNameForUpdate("既存組織"))
                    .willReturn(java.util.List.of(publicCandidate, privateCandidate));
            given(adminRoleMutationLockService.lockAdminRoleIdForCreation(USER_ID))
                    .willReturn(Optional.of(ADMIN_ROLE_ID));
            given(organizationRepository.save(any(OrganizationEntity.class)))
                    .willAnswer(inv -> inv.getArgument(0));

            org.mockito.ArgumentCaptor<java.util.function.Supplier<java.util.List<DuplicateNameCandidate>>>
                    supplierCaptor = org.mockito.ArgumentCaptor.forClass(java.util.function.Supplier.class);

            judged(general(USER_ID), () -> organizationService.createOrganization(USER_ID, req));

            verify(duplicateNameGuardService).checkForCreateAndRun(
                    eq(DuplicateNameScopeKind.ORGANIZATION), eq("既存組織"), eq(USER_ID),
                    eq(false), org.mockito.ArgumentMatchers.isNull(), supplierCaptor.capture(), any());
            java.util.List<DuplicateNameCandidate> candidates = supplierCaptor.getValue().get();
            assertThat(candidates).hasSize(2);
            DuplicateNameCandidate publicResult =
                    candidates.stream().filter(c -> c.id().equals("10")).findFirst().orElseThrow();
            assertThat(publicResult.nameVisible()).isTrue();
            assertThat(publicResult.name()).isEqualTo("既存組織");
            DuplicateNameCandidate privateResult =
                    candidates.stream().filter(c -> c.id().equals("20")).findFirst().orElseThrow();
            assertThat(privateResult.nameVisible()).isFalse();
            assertThat(privateResult.name()).isNull();
        }

        @Test
        @DisplayName("ADMINロール未定義_ORG_005例外")
        void ADMINロール未定義_ORG_005例外() {
            CreateOrganizationRequest req = new CreateOrganizationRequest(
                    "新組織", "COMPANY", null, null, null, null, null);

            given(adminRoleMutationLockService.lockAdminRoleIdForCreation(USER_ID)).willReturn(Optional.empty());

            assertThatThrownBy(() -> judged(general(USER_ID), () -> organizationService.createOrganization(USER_ID, req)))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("ORG_005"));
        }

        @Test
        @DisplayName("visibility省略時_PRIVATEがデフォルト")
        void visibility省略時_PRIVATEがデフォルト() {
            CreateOrganizationRequest req = new CreateOrganizationRequest(
                    "非公開組織", "NPO", null, null, null, null, null);


            given(adminRoleMutationLockService.lockAdminRoleIdForCreation(USER_ID))
                    .willReturn(Optional.of(ADMIN_ROLE_ID));

            given(organizationRepository.save(any(OrganizationEntity.class)))
                    .willAnswer(inv -> inv.getArgument(0));

            ApiResponse<OrganizationResponse> response =
                    judged(general(USER_ID), () -> organizationService.createOrganization(USER_ID, req));

            assertThat(response.getData().getVisibility().visibility()).isEqualTo("PRIVATE");
        }

        @Test
        @DisplayName("正常系: parentOrganizationId付きで作成される")
        void parentOrganizationId付き_正常作成() {
            CreateOrganizationRequest req = new CreateOrganizationRequest(
                    "子組織", "SCHOOL", "東京都", "渋谷区", "PUBLIC", 5L, null);


            given(adminRoleMutationLockService.lockAdminRoleIdForCreation(USER_ID))
                    .willReturn(Optional.of(ADMIN_ROLE_ID));

            given(organizationRepository.save(any(OrganizationEntity.class)))
                    .willAnswer(inv -> {
                        OrganizationEntity saved = inv.getArgument(0);
                        assertThat(saved.getParentOrganizationId()).isEqualTo(5L);
                        return saved;
                    });

            ApiResponse<OrganizationResponse> response =
                    judged(general(USER_ID), () -> organizationService.createOrganization(USER_ID, req));

            assertThat(response.getData().getBasicInfo().name()).isEqualTo("子組織");
        }
    }

    // ========================================
    // getOrganization
    // ========================================

    @Nested
    @DisplayName("getOrganization")
    class GetOrganization {

        @Test
        @DisplayName("正常取得_組織情報が返される")
        void 正常取得_組織情報が返される() {
            OrganizationEntity org = createOrganization();
            given(organizationRepository.findBySlugAndDeletedAtIsNullAndLifecycleStatus(ORG_SLUG, OrganizationEntity.LifecycleStatus.ACTIVE)).willReturn(Optional.of(org));
            given(organizationRepository.countLiveMembersByScopeIds(List.of(ORG_ID)))
                    .willReturn(List.<Object[]>of(new Object[]{ORG_ID, 5L}));

            ApiResponse<OrganizationResponse> response =
                    organizationService.getOrganization(ORG_SLUG);

            assertThat(response.getData().getBasicInfo().name()).isEqualTo("テスト組織");
            assertThat(response.getData().getMetadata().memberCount()).isEqualTo(5);
        }

        @Test
        @DisplayName("F09.19.10: numericIdに内部BIGINT IDが返される(Spotlight scopeId解決用)")
        void numericIdに内部BIGINT_IDが返される() {
            OrganizationEntity org = createOrganization();
            given(organizationRepository.findBySlugAndDeletedAtIsNullAndLifecycleStatus(ORG_SLUG, OrganizationEntity.LifecycleStatus.ACTIVE)).willReturn(Optional.of(org));

            ApiResponse<OrganizationResponse> response =
                    organizationService.getOrganization(ORG_SLUG);

            assertThat(response.getData().getNumericId()).isEqualTo(ORG_ID);
            // id/slug は URL識別子のまま（正準はslug。numericIdはURLに使わない内部連携専用）
            assertThat(response.getData().getId()).isEqualTo(response.getData().getSlug());
        }

        @Test
        @DisplayName("画像URL根治Phase2_icon/bannerが署名付き表示URLへ解決される")
        void icon_bannerが署名付き表示URLへ解決される() {
            OrganizationEntity org = createOrganization();
            ReflectionTestUtils.setField(org, "iconUrl", "org/10/icon/raw.png");
            ReflectionTestUtils.setField(org, "bannerUrl", "org/10/banner/raw.png");
            given(organizationRepository.findBySlugAndDeletedAtIsNullAndLifecycleStatus(ORG_SLUG, OrganizationEntity.LifecycleStatus.ACTIVE)).willReturn(Optional.of(org));
            given(mediaUrlResolver.resolve("org/10/icon/raw.png"))
                    .willReturn("https://cdn.example.com/signed/icon.png");
            given(mediaUrlResolver.resolve("org/10/banner/raw.png"))
                    .willReturn("https://cdn.example.com/signed/banner.png");

            ApiResponse<OrganizationResponse> response =
                    organizationService.getOrganization(ORG_SLUG);

            assertThat(response.getData().getMetadata().iconUrl())
                    .isEqualTo("https://cdn.example.com/signed/icon.png");
            assertThat(response.getData().getMetadata().bannerUrl())
                    .isEqualTo("https://cdn.example.com/signed/banner.png");
        }

        @Test
        @DisplayName("組織不在_ORG_001例外")
        void 組織不在_ORG_001例外() {
            String unknownSlug = "unknown-org-999";
            given(organizationRepository.findBySlugAndDeletedAtIsNullAndLifecycleStatus(unknownSlug, OrganizationEntity.LifecycleStatus.ACTIVE)).willReturn(Optional.empty());

            assertThatThrownBy(() -> organizationService.getOrganization(unknownSlug))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("ORG_001"));
        }
    }

    // ========================================
    // updateOrganization
    // ========================================

    @Nested
    @DisplayName("updateOrganization")
    class UpdateOrganization {

        @Test
        @DisplayName("正常更新_指定フィールドのみ更新される")
        void 正常更新_指定フィールドのみ更新される() {
            OrganizationEntity org = createOrganization();
            given(organizationRepository.findByIdForUpdate(ORG_ID)).willReturn(Optional.of(org));
            given(organizationRepository.saveAndFlush(any(OrganizationEntity.class)))
                    .willAnswer(inv -> inv.getArgument(0));
            given(userRoleRepository.countByOrganizationId(ORG_ID)).willReturn(3L);

            UpdateOrganizationRequest req = new UpdateOrganizationRequest(
                    "更新後の名前", null, null, null, "大阪府", null, null, null, null, 0L);

            ApiResponse<OrganizationResponse> response =
                    organizationService.updateOrganization(ORG_ID, req);

            assertThat(response.getData().getBasicInfo().name()).isEqualTo("更新後の名前");
            assertThat(response.getData().getLocation().prefecture()).isEqualTo("大阪府");
            // 未指定フィールドは元のまま
            assertThat(response.getData().getHierarchy().orgType()).isEqualTo("SCHOOL");
        }

        @Test
        @DisplayName("回帰防止: 既存エンティティをUPDATE_id不変かつ新規行を作らない(toBuilder id欠落INSERT化の根治)")
        void 更新_既存エンティティをUPDATE_id不変かつ新規行を作らない() {
            // Given: createOrganization() は id=ORG_ID を採番済み（findById 取得の managed entity を模す）
            OrganizationEntity org = createOrganization();
            given(organizationRepository.findByIdForUpdate(ORG_ID)).willReturn(Optional.of(org));
            given(organizationRepository.saveAndFlush(any(OrganizationEntity.class)))
                    .willAnswer(inv -> inv.getArgument(0));
            given(userRoleRepository.countByOrganizationId(ORG_ID)).willReturn(3L);

            UpdateOrganizationRequest req = new UpdateOrganizationRequest(
                    "更新後の名前", null, null, null, null, null, null, null, null, 0L);

            // When
            organizationService.updateOrganization(ORG_ID, req);

            // Then: saveAndFlush に渡るのは findByIdForUpdate で取得した「まさにその」managed entity（別インスタンスではない）。
            // id が保持されているので save は UPDATE になり、新規 INSERT（id=null・slug 一意制約違反500）は起きない。
            ArgumentCaptor<OrganizationEntity> captor =
                    ArgumentCaptor.forClass(OrganizationEntity.class);
            verify(organizationRepository).saveAndFlush(captor.capture());
            OrganizationEntity saved = captor.getValue();
            assertThat(saved).isSameAs(org);
            assertThat(saved.getId()).isEqualTo(ORG_ID); // id 欠落（INSERT 化）が起きていない
            assertThat(saved.getName()).isEqualTo("更新後の名前"); // 部分更新が反映
            assertThat(saved.getOrgType()).isEqualTo(OrganizationEntity.OrgType.SCHOOL); // 未指定は現値維持
        }

        @Test
        @DisplayName("アーカイブ済み組織_ORG_003例外")
        void アーカイブ済み組織_ORG_003例外() {
            OrganizationEntity org = createArchivedOrganization();
            given(organizationRepository.findByIdForUpdate(ORG_ID)).willReturn(Optional.of(org));

            UpdateOrganizationRequest req = new UpdateOrganizationRequest(
                    "更新", null, null, null, null, null, null, null, null, 0L);

            assertThatThrownBy(() -> organizationService.updateOrganization(ORG_ID, req))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("ORG_003"));
        }

        @Test
        @DisplayName("正常系: 組織不在でORG_001例外")
        void 組織不在_ORG_001例外() {
            given(organizationRepository.findByIdForUpdate(999L)).willReturn(Optional.empty());

            UpdateOrganizationRequest req = new UpdateOrganizationRequest(
                    "更新", null, null, null, null, null, null, null, null, 0L);

            assertThatThrownBy(() -> organizationService.updateOrganization(999L, req))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("ORG_001"));
        }

        @Test
        @DisplayName("CMP-261010-1127: 古い version は楽観ロック競合（409 COMMON_003）で、どの項目も変えない")
        void 古い版は何も変えない() {
            OrganizationEntity org = createOrganization();
            given(organizationRepository.findByIdForUpdate(ORG_ID)).willReturn(Optional.of(org));

            UpdateOrganizationRequest req = new UpdateOrganizationRequest(
                    "古い版の名前", null, null, null, null, null, "PRIVATE", null, false, 7L);

            assertThatThrownBy(() -> organizationService.updateOrganization(ORG_ID, req))
                    .isInstanceOf(org.springframework.orm.ObjectOptimisticLockingFailureException.class);
            assertThat(org.getName()).isNotEqualTo("古い版の名前");
            verify(organizationRepository, never()).saveAndFlush(any(OrganizationEntity.class));
        }

        @Test
        @DisplayName("正常系: 全フィールド更新")
        void 全フィールド更新() {
            OrganizationEntity org = createOrganization();
            given(organizationRepository.findByIdForUpdate(ORG_ID)).willReturn(Optional.of(org));
            given(organizationRepository.saveAndFlush(any(OrganizationEntity.class)))
                    .willAnswer(inv -> inv.getArgument(0));
            given(userRoleRepository.countByOrganizationId(ORG_ID)).willReturn(3L);

            UpdateOrganizationRequest req = new UpdateOrganizationRequest(
                    "新名前", "しんなまえ", "ニックネーム1", "ニックネーム2",
                    "大阪府", "大阪市", "PUBLIC", "FULL", true, 0L);

            ApiResponse<OrganizationResponse> response =
                    organizationService.updateOrganization(ORG_ID, req);

            assertThat(response.getData().getBasicInfo().name()).isEqualTo("新名前");
            assertThat(response.getData().getBasicInfo().nameKana()).isEqualTo("しんなまえ");
            assertThat(response.getData().getBasicInfo().nickname1()).isEqualTo("ニックネーム1");
            assertThat(response.getData().getBasicInfo().nickname2()).isEqualTo("ニックネーム2");
            assertThat(response.getData().getLocation().prefecture()).isEqualTo("大阪府");
            assertThat(response.getData().getLocation().city()).isEqualTo("大阪市");
            assertThat(response.getData().getVisibility().supporterEnabled()).isTrue();
        }
    }

    // ========================================
    // deleteOrganization
    // ========================================

    @Nested
    @DisplayName("deleteOrganization")
    class DeleteOrganization {

        @Test
        @DisplayName("正常削除_論理削除と個人招待の閉鎖世代通知が実行される")
        void 正常削除_論理削除と招待トークン失効が実行される() {
            OrganizationEntity org = createOrganization();
            given(organizationRepository.findByIdForUpdate(ORG_ID)).willReturn(Optional.of(org));

            organizationService.deleteOrganization(ORG_ID, USER_ID);

            assertThat(org.getDeletedAt()).isNotNull();
            assertThat(org.getClosureGeneration()).as("F01.2.1 §4.5: 論理削除（閉鎖）で閉鎖の世代が進む").isEqualTo(1L);
            // 実失効/rollbackはInviteGenerationLifecycleITのcommit済みMySQL契約で検証する。
            verify(eventPublisher).publishEvent(argThat((Object event) -> event instanceof PersonalInviteScopeClosedEvent closed
                    && "ORGANIZATION".equals(closed.getScopeType()) && ORG_ID.equals(closed.getScopeId())
                    && closed.getClosureGeneration() == 1));
        }

        @Test
        @DisplayName("組織不在_ORG_001例外")
        void 組織不在_ORG_001例外() {
            given(organizationRepository.findByIdForUpdate(999L)).willReturn(Optional.empty());

            assertThatThrownBy(() -> organizationService.deleteOrganization(999L, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("ORG_001"));
        }

        @Test
        @DisplayName("正常系: 招待トークンなしでも正常に削除される")
        void 招待トークンなし_正常削除() {
            OrganizationEntity org = createOrganization();
            given(organizationRepository.findByIdForUpdate(ORG_ID)).willReturn(Optional.of(org));
            organizationService.deleteOrganization(ORG_ID, USER_ID);

            assertThat(org.getDeletedAt()).isNotNull();
        }
    }

    // ========================================
    // archiveOrganization / unarchiveOrganization
    // ========================================

    @Nested
    @DisplayName("archiveOrganization")
    class ArchiveOrganization {

        @Test
        @DisplayName("正常アーカイブ_archivedAtが設定される")
        void 正常アーカイブ_archivedAtが設定される() {
            OrganizationEntity org = createOrganization();
            given(organizationRepository.findByIdForUpdate(ORG_ID)).willReturn(Optional.of(org));

            organizationService.archiveOrganization(ORG_ID);

            assertThat(org.getArchivedAt()).isNotNull();
            assertThat(org.getClosureGeneration()).as("F01.2.1 §4.5: アーカイブ（閉鎖）で閉鎖の世代が進む").isEqualTo(1L);
        }

        @Test
        @DisplayName("既にアーカイブ済み_ORG_003例外")
        void 既にアーカイブ済み_ORG_003例外() {
            OrganizationEntity org = createArchivedOrganization();
            given(organizationRepository.findByIdForUpdate(ORG_ID)).willReturn(Optional.of(org));

            assertThatThrownBy(() -> organizationService.archiveOrganization(ORG_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("ORG_003"));
        }

        @Test
        @DisplayName("組織不在_ORG_001例外")
        void 組織不在_ORG_001例外() {
            given(organizationRepository.findByIdForUpdate(999L)).willReturn(Optional.empty());

            assertThatThrownBy(() -> organizationService.archiveOrganization(999L))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("ORG_001"));
        }
    }

    @Nested
    @DisplayName("unarchiveOrganization")
    class UnarchiveOrganization {

        @Test
        @DisplayName("正常アーカイブ解除_archivedAtがnullになる")
        void 正常アーカイブ解除_archivedAtがnullになる() {
            OrganizationEntity org = createArchivedOrganization();
            given(organizationRepository.findById(ORG_ID)).willReturn(Optional.of(org));
            long generation = org.getClosureGeneration();

            organizationService.unarchiveOrganization(ORG_ID);

            assertThat(org.getArchivedAt()).isNull();
            assertThat(org.getClosureGeneration()).as("F01.2.1 §4.5: 解除では閉鎖の世代を戻さない").isEqualTo(generation);
        }

        @Test
        @DisplayName("組織不在_ORG_001例外")
        void 組織不在_ORG_001例外() {
            given(organizationRepository.findById(999L)).willReturn(Optional.empty());

            assertThatThrownBy(() -> organizationService.unarchiveOrganization(999L))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("ORG_001"));
        }
    }

    // ========================================
    // searchOrganizations
    // ========================================

    @Nested
    @DisplayName("searchOrganizations")
    class SearchOrganizations {

        @Test
        @DisplayName("キーワード検索_ページングされた結果が返される")
        void キーワード検索_ページングされた結果が返される() {
            OrganizationEntity org = createOrganization();
            Pageable pageable = PageRequest.of(0, 10);
            given(organizationRepository.searchByKeyword("テスト", pageable))
                    .willReturn(new PageImpl<>(List.of(org), pageable, 1));
            given(organizationRepository.countLiveMembersByScopeIds(List.of(ORG_ID)))
                    .willReturn(List.<Object[]>of(new Object[]{ORG_ID, 3L}));

            PagedResponse<OrganizationSummaryResponse> response =
                    organizationService.searchOrganizations("テスト", pageable);

            assertThat(response.getData()).hasSize(1);
            assertThat(response.getData().get(0).getName()).isEqualTo("テスト組織");
            assertThat(response.getData().get(0).getMemberCount()).isEqualTo(3);
            verify(organizationRepository).countLiveMembersByScopeIds(List.of(ORG_ID));
            assertThat(response.getMeta().getTotal()).isEqualTo(1);
        }

        @Test
        @DisplayName("キーワードnullの場合_空文字で検索される")
        void キーワードnull_空文字で検索() {
            Pageable pageable = PageRequest.of(0, 10);
            given(organizationRepository.searchByKeyword("", pageable))
                    .willReturn(new PageImpl<>(List.of(), pageable, 0));

            PagedResponse<OrganizationSummaryResponse> response =
                    organizationService.searchOrganizations(null, pageable);

            assertThat(response.getData()).isEmpty();
            assertThat(response.getMeta().getTotal()).isZero();
            verify(organizationRepository, never())
                    .countLiveMembersByScopeIds(any());
        }

        @Test
        @DisplayName("検索結果なし_空リストが返される")
        void 検索結果なし_空リスト() {
            Pageable pageable = PageRequest.of(0, 10);
            given(organizationRepository.searchByKeyword("存在しない", pageable))
                    .willReturn(new PageImpl<>(List.of(), pageable, 0));

            PagedResponse<OrganizationSummaryResponse> response =
                    organizationService.searchOrganizations("存在しない", pageable);

            assertThat(response.getData()).isEmpty();
        }
    }

    // ========================================
    // ヘルパー
    // ========================================

    @Nested
    @DisplayName("assertActiveOrganizationExists")
    class AssertActiveOrganizationExists {

        @Test
        @DisplayName("ACTIVE組織は通過する")
        void activeは通過する() {
            OrganizationEntity org = createOrganization();
            given(organizationRepository.findById(ORG_ID)).willReturn(Optional.of(org));

            organizationService.assertActiveOrganizationExists(ORG_ID);

            verify(organizationRepository).findById(ORG_ID);
        }

        @Test
        @DisplayName("PROVISIONED組織はORG_001で拒否する")
        void provisionedは拒否する() {
            OrganizationEntity org = createOrganization();
            ReflectionTestUtils.setField(
                    org, "lifecycleStatus", OrganizationEntity.LifecycleStatus.PROVISIONED);
            given(organizationRepository.findById(ORG_ID)).willReturn(Optional.of(org));

            assertThatThrownBy(() -> organizationService.assertActiveOrganizationExists(ORG_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(OrgErrorCode.ORG_001));
        }
    }

    private OrganizationEntity createOrganization() {
        OrganizationEntity org = OrganizationEntity.builder()
                .name("テスト組織")
                .orgType(OrganizationEntity.OrgType.SCHOOL)
                .prefecture("東京都")
                .city("渋谷区")
                .visibility(OrganizationEntity.Visibility.PUBLIC)
                .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE)
                .supporterEnabled(false)
                .version(0L)
                .build();
        // テスト用にBIGINT IDを設定（JPA未永続エンティティはgetId()がnullになるため）
        ReflectionTestUtils.setField(org, "id", ORG_ID);
        return org;
    }

    private OrganizationEntity createArchivedOrganization() {
        return OrganizationEntity.builder()
                .name("アーカイブ組織")
                .orgType(OrganizationEntity.OrgType.COMPANY)
                .prefecture("東京都")
                .city("千代田区")
                .visibility(OrganizationEntity.Visibility.PRIVATE)
                .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE)
                .supporterEnabled(false)
                .archivedAt(LocalDateTime.now())
                .version(0L)
                .build();
    }
}
