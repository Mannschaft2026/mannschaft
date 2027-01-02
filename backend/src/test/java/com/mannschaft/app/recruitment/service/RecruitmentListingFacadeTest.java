package com.mannschaft.app.recruitment.service;

import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import com.mannschaft.app.organization.service.OrganizationWaiverScopeLifecycleQuery;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.ScopeClosureState;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.recruitment.RecruitmentDistributionTargetType;
import com.mannschaft.app.recruitment.RecruitmentErrorCode;
import com.mannschaft.app.recruitment.RecruitmentListingStatus;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.RecruitmentVisibility;
import com.mannschaft.app.recruitment.dto.ApplyToRecruitmentRequest;
import com.mannschaft.app.recruitment.dto.CancellationFeeEstimateResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentListingResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentParticipantResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentTemplateResponse;
import com.mannschaft.app.recruitment.service.RecruitmentListingService.ListingAccessScope;
import com.mannschaft.app.recruitment.service.RecruitmentListingService.ListingReadScope;
import com.mannschaft.app.recruitment.service.RecruitmentTemplateService.TemplateAccessScope;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

/**
 * {@link RecruitmentListingFacade}（認可は tx の外・tx 本体は認可に依存しない）の単体テスト（CMP-260923-0954 W5）。
 *
 * <p>認可の検証は旧 Service 単体テスト（{@code RecruitmentListingServiceTest}・{@code RecruitmentTemplateServiceTest} の
 * 管理者判定・メンバー判定）からここへ移した。置き場を認可の置き場に合わせただけで、検証の中身は消していない。
 * 実 DB 越しの応答表は {@code RecruitmentListingTemplateScopeContractIT}、競合・ロック順・クエリ回数は
 * {@code RecruitmentListingFacadeRaceAndQueryIT}。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("RecruitmentListingFacade 単体テスト（認可の外出し）")
class RecruitmentListingFacadeTest {

    @Mock private OrganizationWaiverScopeLifecycleQuery organizationLifecycleQuery;

    @Mock private TeamWaiverScopeLifecycleQuery teamLifecycleQuery;

    @Mock private ScopeLifecycleLockService scopeLifecycleLockService;

    @Mock private RecruitmentListingService listingService;
    @Mock private RecruitmentParticipantService participantService;
    @Mock private RecruitmentTemplateService templateService;
    @Mock private AccessControlService accessControlService;
    @Mock private ContentVisibilityChecker visibilityChecker;
    /** 在籍の判定（親チーム上限つき）の共通の門。canAccessScopeContent は既定 false・isBeyondTeamContentCap は既定 false。 */
    @Mock private com.mannschaft.app.common.ScopeContentAccessGate scopeContentAccessGate;
    /**
     * 募集管理の門（CMP-261217-1436。ADMIN か MANAGE_RECRUITMENTS を持つ DEPUTY_ADMIN で、かつ在籍中）。canManage は既定 false。
     * 管理の許可は旧来の {@code isAdminOrAbove}（DEPUTY_ADMIN を権限不問で通し、在籍も問わない）からこの門へ移した。
     */
    @Mock private RecruitmentManageAccessGate manageAccessGate;

    private static final Long LISTING_ID = 100L;
    private static final Long TEMPLATE_ID = 300L;
    private static final Long TEAM_ID = 10L;
    private static final Long ADMIN_ID = 2L;
    private static final Long MEMBER_ID = 3L;
    private static final Long OUTSIDER_ID = 66L;
    private static final Long OWNER_ID = 7L;

    private RecruitmentListingFacade facade() {
        return new RecruitmentListingFacade(listingService, participantService, templateService,
                accessControlService, visibilityChecker, scopeContentAccessGate, manageAccessGate,
                scopeLifecycleLockService, teamLifecycleQuery, organizationLifecycleQuery);
    }

    private static ListingAccessScope teamListing(RecruitmentListingStatus status, RecruitmentVisibility visibility) {
        return new ListingAccessScope(RecruitmentScopeType.TEAM, TEAM_ID, ADMIN_ID, status, visibility);
    }

    private static ListingAccessScope personalListing(RecruitmentListingStatus status) {
        return new ListingAccessScope(RecruitmentScopeType.PERSONAL, OWNER_ID, OWNER_ID, status,
                RecruitmentVisibility.SCOPE_ONLY);
    }

    private static ErrorCode codeOf(Throwable t) {
        return ((BusinessException) t).getErrorCode();
    }

    // ========================================
    // 募集の書込系
    // ========================================

    @Nested
    @DisplayName("募集の書込系（update・publish・cancel・archive・配信対象・参加者一覧・出席）")
    class ListingWrites {

        @Test
        @DisplayName("管理者は許可。判定は募集管理の門 1 本だけで、SYSTEM_ADMIN・在籍者の判定は足さない。認可の後に tx 本体が呼ばれる")
        void admin_isAllowedWithSingleQuery() {
            // CMP-261217-1436: 許可の判定を isAdminOrAbove から募集管理の門へ置き換えた（御裁可 Q1/Q2/Q7/Q10）。
            given(teamLifecycleQuery.readCommittedState(TEAM_ID)).willReturn(Optional.of(new ScopeClosureState(false, 0L)));
            given(listingService.resolveListingScope(LISTING_ID))
                    .willReturn(teamListing(RecruitmentListingStatus.OPEN, RecruitmentVisibility.SCOPE_ONLY));
            given(manageAccessGate.canManage(ADMIN_ID, RecruitmentScopeType.TEAM, TEAM_ID)).willReturn(true);
            RecruitmentListingResponse response = mock(RecruitmentListingResponse.class);
            given(listingService.publish(LISTING_ID, ADMIN_ID)).willReturn(response);

            assertThat(facade().publish(LISTING_ID, ADMIN_ID)).isSameAs(response);

            InOrder order = Mockito.inOrder(listingService, manageAccessGate);
            order.verify(listingService).resolveListingScope(LISTING_ID);
            order.verify(manageAccessGate).canManage(ADMIN_ID, RecruitmentScopeType.TEAM, TEAM_ID);
            order.verify(listingService).publish(LISTING_ID, ADMIN_ID);
            verifyNoInteractions(accessControlService);
            verify(scopeContentAccessGate, never()).canAccessScopeContent(anyLong(), anyLong(), anyString());
        }

        @Test
        @DisplayName("部外者は非公開物に不在と同一の 404（LISTING_NOT_FOUND）。tx 本体は呼ばれない（FOR UPDATE も走らない）")
        void outsider_isConcealed() {
            given(listingService.resolveListingScope(LISTING_ID))
                    .willReturn(teamListing(RecruitmentListingStatus.OPEN, RecruitmentVisibility.SCOPE_ONLY));

            assertThatThrownBy(() -> facade().archive(LISTING_ID, OUTSIDER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(RecruitmentErrorCode.LISTING_NOT_FOUND));

            verify(listingService, never()).archive(anyLong(), anyLong());
        }

        @Test
        @DisplayName("同スコープの一般メンバーは 403（COMMON_002）。Z-C1: SYSTEM_ADMIN は部外者と同じ 404（LISTING_NOT_FOUND）。tx 本体は呼ばれない")
        void member_isForbidden_systemAdmin_isConcealed() {
            // CMP-261217-1435: 下書きは見られない在籍者にも 404 になったため、在籍者の 403 を確かめる本テストは非公開の公開中
            // （SCOPE_ONLY・OPEN）で行う（旧: DRAFT。下書きの応答は draftWrite_* が固定する）。
            given(listingService.resolveListingScope(LISTING_ID))
                    .willReturn(teamListing(RecruitmentListingStatus.OPEN, RecruitmentVisibility.SCOPE_ONLY));
            lenient().when(scopeContentAccessGate.canAccessScopeContent(MEMBER_ID, TEAM_ID, "TEAM")).thenReturn(true);
            // 戦役 Z-C1: 旧テストは OUTSIDER_ID を isSystemAdmin=true にして 403 を期待していた（運営アカウントにだけ
            // 存在を知らせる特別扱い）。除去後は所属の無い運営アカウントも部外者と同じ 404。
            lenient().when(accessControlService.isSystemAdmin(OUTSIDER_ID)).thenReturn(true);

            assertThatThrownBy(() -> facade().update(LISTING_ID, MEMBER_ID, null))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(CommonErrorCode.COMMON_002));
            assertThatThrownBy(() -> facade().update(LISTING_ID, OUTSIDER_ID, null))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(RecruitmentErrorCode.LISTING_NOT_FOUND));

            verify(listingService, never()).update(anyLong(), anyLong(), any());
        }

        @Test
        @DisplayName("下書きへの書込（CMP-261217-1435 御裁可）: 見られない在籍者は 404、見られる作成者（権限なし）は 403。tx 本体は呼ばれない")
        void draftWrite_concealedUnlessViewer() {
            given(listingService.resolveListingScope(LISTING_ID))
                    .willReturn(teamListing(RecruitmentListingStatus.DRAFT, RecruitmentVisibility.SCOPE_ONLY));
            lenient().when(scopeContentAccessGate.canAccessScopeContent(MEMBER_ID, TEAM_ID, "TEAM")).thenReturn(true);
            given(manageAccessGate.isInScopeForOwnDraft(ADMIN_ID, RecruitmentScopeType.TEAM, TEAM_ID)).willReturn(true);

            assertThatThrownBy(() -> facade().update(LISTING_ID, MEMBER_ID, null))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(RecruitmentErrorCode.LISTING_NOT_FOUND));
            // 作成者 ADMIN_ID は管理できない（門は偽）が在籍中なので下書きは見える: 403
            assertThatThrownBy(() -> facade().archive(LISTING_ID, ADMIN_ID))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(CommonErrorCode.COMMON_002));
            verify(listingService, never()).update(anyLong(), anyLong(), any());
            verify(listingService, never()).archive(anyLong(), anyLong());
        }

        @Test
        @DisplayName("公開物（PUBLIC かつ公開中）への越境書込は 403 のまま（404 に倒さない）")
        void publicObject_isForbiddenNotConcealed() {
            given(listingService.resolveListingScope(LISTING_ID))
                    .willReturn(teamListing(RecruitmentListingStatus.OPEN, RecruitmentVisibility.PUBLIC));

            assertThatThrownBy(() -> facade().cancel(LISTING_ID, OUTSIDER_ID, null))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(CommonErrorCode.COMMON_002));

            verify(listingService, never()).cancelByAdmin(anyLong(), anyLong(), any(), any());
        }

        @Test
        @DisplayName("PUBLIC でも DRAFT・中止済みは公開物ではないので、部外者には 404")
        void publicVisibilityButNotPublished_isConcealed() {
            given(listingService.resolveListingScope(LISTING_ID))
                    .willReturn(teamListing(RecruitmentListingStatus.DRAFT, RecruitmentVisibility.PUBLIC));
            assertThatThrownBy(() -> facade().cancel(LISTING_ID, OUTSIDER_ID, null))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(RecruitmentErrorCode.LISTING_NOT_FOUND));

            given(listingService.resolveListingScope(LISTING_ID))
                    .willReturn(teamListing(RecruitmentListingStatus.CANCELLED, RecruitmentVisibility.PUBLIC));

            assertThatThrownBy(() -> facade().cancel(LISTING_ID, OUTSIDER_ID, null))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(RecruitmentErrorCode.LISTING_NOT_FOUND));
        }

        @Test
        @DisplayName("募集が不在・論理削除済みなら scope 解決の 404 で終わり、認可クラスは呼ばれない")
        void missing_skipsAuthorization() {
            given(listingService.resolveListingScope(LISTING_ID))
                    .willThrow(new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND));

            assertThatThrownBy(() -> facade().listParticipants(LISTING_ID, ADMIN_ID, PageRequest.of(0, 20)))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(RecruitmentErrorCode.LISTING_NOT_FOUND));

            verifyNoInteractions(accessControlService, manageAccessGate, participantService);
        }

        @Test
        @DisplayName("PERSONAL 募集は本人にも部外者にも SYSTEM_ADMIN にも不在と同一の 404（汎用 PATCH・cancel・archive・参加者管理）")
        void personal_isConcealedForEveryone_onGenericEndpoints() {
            given(listingService.resolveListingScope(LISTING_ID))
                    .willReturn(personalListing(RecruitmentListingStatus.OPEN));

            for (Long actor : List.of(OWNER_ID, OUTSIDER_ID)) {
                assertThatThrownBy(() -> facade().update(LISTING_ID, actor, null))
                        .satisfies(e -> assertThat(codeOf(e)).isEqualTo(RecruitmentErrorCode.LISTING_NOT_FOUND));
                assertThatThrownBy(() -> facade().markAttended(LISTING_ID, 1L, actor))
                        .satisfies(e -> assertThat(codeOf(e)).isEqualTo(RecruitmentErrorCode.LISTING_NOT_FOUND));
            }

            verifyNoInteractions(accessControlService, manageAccessGate);
            verify(listingService, never()).update(anyLong(), anyLong(), any());
        }

        @Test
        @DisplayName("PERSONAL 募集の公開・配信対象: 本人は是正前どおり tx 本体の判定へ、SYSTEM_ADMIN（Z-C1: 除去）・部外者は 404")
        void personal_publishAndDistribution_keepOwnerBehaviour() {
            given(listingService.resolveListingScope(LISTING_ID))
                    .willReturn(personalListing(RecruitmentListingStatus.DRAFT));
            given(listingService.getDistributionTargets(LISTING_ID)).willReturn(List.of());

            assertThat(facade().getDistributionTargets(LISTING_ID, OWNER_ID)).isEmpty();
            // 戦役 Z-C1: 旧テストは SYSTEM_ADMIN(99) を 403 COMMON_002 としていた（存在の開示）。部外者と同じ 404 に揃えた。
            assertThatThrownBy(() -> facade().publish(LISTING_ID, 99L))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(RecruitmentErrorCode.LISTING_NOT_FOUND));
            assertThatThrownBy(() -> facade().setDistributionTargets(LISTING_ID, 66L,
                    List.of(RecruitmentDistributionTargetType.MEMBERS)))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(RecruitmentErrorCode.LISTING_NOT_FOUND));

            verify(listingService, never()).publish(anyLong(), anyLong());
            verify(listingService, never()).setDistributionTargets(anyLong(), any(), any());
        }

        @Test
        @DisplayName("参加者一覧: 管理者の認可は募集単位で 1 回。tx 本体は userId を受け取らない")
        void listParticipants_authorizesOncePerListing() {
            given(listingService.resolveListingScope(LISTING_ID))
                    .willReturn(teamListing(RecruitmentListingStatus.OPEN, RecruitmentVisibility.SCOPE_ONLY));
            given(manageAccessGate.canManage(ADMIN_ID, RecruitmentScopeType.TEAM, TEAM_ID)).willReturn(true);
            given(participantService.listParticipants(eq(LISTING_ID), any()))
                    .willReturn(new org.springframework.data.domain.PageImpl<>(List.<RecruitmentParticipantResponse>of()));

            facade().listParticipants(LISTING_ID, ADMIN_ID, PageRequest.of(0, 20));

            // CMP-261217-1436: 門が在籍を要求するので、読み取りに親チーム上限を AND する追加判定（PR-W9）は撃たない。
            verify(manageAccessGate, Mockito.times(1)).canManage(ADMIN_ID, RecruitmentScopeType.TEAM, TEAM_ID);
            verifyNoInteractions(accessControlService);
            verify(scopeContentAccessGate, never()).isBeyondTeamContentCap(anyLong(), anyLong(), anyString());
        }
    }

    // ========================================
    // 作成系（CMP-261217-1436）
    // ========================================

    @Nested
    @DisplayName("作成系（募集の作成・テンプレートからの作成・テンプレートの作成）CMP-261217-1436")
    class Creates {

        @Test
        @DisplayName("門が真なら tx 本体へ進む（認可は門 1 本・tx の外）")
        void manager_goesToBody() {
            given(manageAccessGate.canManage(ADMIN_ID, RecruitmentScopeType.ORGANIZATION, TEAM_ID)).willReturn(true);
            RecruitmentListingResponse listing = mock(RecruitmentListingResponse.class);
            RecruitmentTemplateResponse template = mock(RecruitmentTemplateResponse.class);
            given(listingService.create(RecruitmentScopeType.ORGANIZATION, TEAM_ID, ADMIN_ID, null)).willReturn(listing);
            given(listingService.createFromTemplate(RecruitmentScopeType.ORGANIZATION, TEAM_ID, ADMIN_ID, null))
                    .willReturn(listing);
            given(templateService.create(RecruitmentScopeType.ORGANIZATION, TEAM_ID, ADMIN_ID, null)).willReturn(template);

            assertThat(facade().create(RecruitmentScopeType.ORGANIZATION, TEAM_ID, ADMIN_ID, null)).isSameAs(listing);
            assertThat(facade().createFromTemplate(RecruitmentScopeType.ORGANIZATION, TEAM_ID, ADMIN_ID, null))
                    .isSameAs(listing);
            assertThat(facade().createTemplate(RecruitmentScopeType.ORGANIZATION, TEAM_ID, ADMIN_ID, null))
                    .isSameAs(template);
            verifyNoInteractions(accessControlService, scopeContentAccessGate);
        }

        @Test
        @DisplayName("門が偽なら（権限なしの DEPUTY・在籍していない ADMIN・SYSTEM_ADMIN を問わず）一律 403 COMMON_002 で tx 本体へ進まない")
        void nonManager_isForbidden() {
            assertThatThrownBy(() -> facade().create(RecruitmentScopeType.TEAM, TEAM_ID, MEMBER_ID, null))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(CommonErrorCode.COMMON_002));
            assertThatThrownBy(() -> facade().createFromTemplate(RecruitmentScopeType.TEAM, TEAM_ID, MEMBER_ID, null))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(CommonErrorCode.COMMON_002));
            assertThatThrownBy(() -> facade().createTemplate(RecruitmentScopeType.TEAM, TEAM_ID, MEMBER_ID, null))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(CommonErrorCode.COMMON_002));
            verifyNoInteractions(listingService, templateService, accessControlService);
        }

        @Test
        @DisplayName("札の管理: 門が偽の在籍者（権限なしの DEPUTY・権限を失った作成者）は自分の札でも 403 COMMON_002（Q3）")
        void creatorWithoutPermission_isForbidden() {
            given(listingService.resolveListingScope(LISTING_ID)).willReturn(
                    new ListingAccessScope(RecruitmentScopeType.TEAM, TEAM_ID, MEMBER_ID,
                            RecruitmentListingStatus.DRAFT, RecruitmentVisibility.SCOPE_ONLY));
            // CMP-261217-1435: 下書きは見られる人（在籍中の作成者本人）にだけ 403。在籍の判定は門の isInScopeForOwnDraft
            given(manageAccessGate.isInScopeForOwnDraft(MEMBER_ID, RecruitmentScopeType.TEAM, TEAM_ID)).willReturn(true);

            assertThatThrownBy(() -> facade().publish(LISTING_ID, MEMBER_ID))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(CommonErrorCode.COMMON_002));
            verify(listingService, never()).publish(anyLong(), anyLong());
        }
    }

    // ========================================
    // 募集詳細・申込
    // ========================================

    @Nested
    @DisplayName("一覧（CMP-261217-1435: 下書きの閲覧範囲を tx の外で判定して tx 本体へ渡す）")
    class ListByScope {

        private final PageRequest pageable = PageRequest.of(0, 20);

        @Test
        @DisplayName("管理できる人: manager=true・作成者の腕なしで tx 本体へ。作成者の在籍判定は呼ばない")
        void manager_seesAllDrafts() {
            given(manageAccessGate.canManage(ADMIN_ID, RecruitmentScopeType.TEAM, TEAM_ID)).willReturn(true);

            facade().listByScope(RecruitmentScopeType.TEAM, TEAM_ID, ADMIN_ID, null, pageable);

            verify(scopeContentAccessGate).checkScopeContentAccess(ADMIN_ID, TEAM_ID, "TEAM");
            verify(listingService).listByScope(RecruitmentScopeType.TEAM, TEAM_ID, null, true, null, pageable);
            verify(manageAccessGate, never()).isInScopeForOwnDraft(any(), any(), any());
        }

        @Test
        @DisplayName("管理できない在籍者: manager=false・作成者の腕は本人（自分の下書きだけ含める）")
        void insider_seesOwnDraftsOnly() {
            given(manageAccessGate.isInScopeForOwnDraft(MEMBER_ID, RecruitmentScopeType.TEAM, TEAM_ID)).willReturn(true);

            facade().listByScope(RecruitmentScopeType.TEAM, TEAM_ID, MEMBER_ID, "DRAFT", pageable);

            verify(listingService).listByScope(RecruitmentScopeType.TEAM, TEAM_ID, "DRAFT", false, MEMBER_ID, pageable);
        }

        @Test
        @DisplayName("免除なしの在籍判定が偽（上限越え・SYSTEM_ADMIN の免除で閲覧だけ通った人）: 下書きは 1 件も含めない")
        void notOwnerInScope_seesNoDrafts() {
            facade().listByScope(RecruitmentScopeType.ORGANIZATION, TEAM_ID, MEMBER_ID, null, pageable);

            verify(scopeContentAccessGate).checkScopeContentAccess(MEMBER_ID, TEAM_ID, "ORGANIZATION");
            verify(listingService).listByScope(RecruitmentScopeType.ORGANIZATION, TEAM_ID, null, false, null, pageable);
        }

        @Test
        @DisplayName("一覧の閲覧そのものの拒否（共通の門の 403）は是正前どおりで、tx 本体へ進まない")
        void denied_doesNotReachBody() {
            Mockito.doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                    .when(scopeContentAccessGate).checkScopeContentAccess(OUTSIDER_ID, TEAM_ID, "TEAM");

            assertThatThrownBy(() -> facade().listByScope(RecruitmentScopeType.TEAM, TEAM_ID, OUTSIDER_ID, null, pageable))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(CommonErrorCode.COMMON_002));
            verifyNoInteractions(listingService, manageAccessGate);
        }
    }

    @Nested
    @DisplayName("募集詳細（下書き・個人札）と申込")
    class GetAndApply {

        @Test
        @DisplayName("TEAM の DRAFT: 管理できる人・在籍中の作成者は通り、同スコープ一般メンバー・部外者・SYSTEM_ADMIN は 404（CMP-261217-1435）")
        void draft_splitsByKnowledge() {
            var scope = new ListingReadScope(
                    teamListing(RecruitmentListingStatus.DRAFT, RecruitmentVisibility.SCOPE_ONLY), null, null);
            given(listingService.resolveListingReadScope(LISTING_ID)).willReturn(scope);
            // 作成者（ADMIN_ID）は在籍中だが管理の権限を失っている（門は偽）: 自分の下書きは見るだけ可
            given(manageAccessGate.isInScopeForOwnDraft(ADMIN_ID, RecruitmentScopeType.TEAM, TEAM_ID)).willReturn(true);
            Long manager = 5L;
            given(manageAccessGate.canManage(any(), eq(RecruitmentScopeType.TEAM), eq(TEAM_ID)))
                    .willAnswer(inv -> manager.equals(inv.getArgument(0)));
            // 戦役 Z-C1: 旧テストは SYSTEM_ADMIN(77) を 403 DRAFT_VIEW_DENIED としていた（運営アカウントにだけ存在を知らせる特別扱い）。
            lenient().when(accessControlService.isSystemAdmin(77L)).thenReturn(true);
            RecruitmentListingResponse response = mock(RecruitmentListingResponse.class);
            given(listingService.findAuthorizedListing(LISTING_ID, scope)).willReturn(Optional.of(response));

            assertThat(facade().getListing(LISTING_ID, ADMIN_ID)).isSameAs(response);
            assertThat(facade().getListing(LISTING_ID, manager)).as("作成者でない管理者").isSameAs(response);
            // CMP-261217-1435（マスター御裁可）: 旧テストは同スコープ一般メンバーに 403 DRAFT_VIEW_DENIED（存在を知り得る者への
            // 書き分け）を期待していた。下書きを見られない人には在籍者でも不在と同一の 404 を返す。
            assertThatThrownBy(() -> facade().getListing(LISTING_ID, MEMBER_ID))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(RecruitmentErrorCode.LISTING_NOT_FOUND));
            assertThatThrownBy(() -> facade().getListing(LISTING_ID, 77L))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(RecruitmentErrorCode.LISTING_NOT_FOUND));
            assertThatThrownBy(() -> facade().getListing(LISTING_ID, OUTSIDER_ID))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(RecruitmentErrorCode.LISTING_NOT_FOUND));

            // 作成者（ADMIN_ID）と作成者でない管理者の 2 回だけ読み取りへ進む（見られない 3 者は判定で止まる）
            verify(listingService, Mockito.times(2)).findAuthorizedListing(LISTING_ID, scope);
            verifyNoInteractions(visibilityChecker);
        }

        @Test
        @DisplayName("PERSONAL の公開後は誰にも不在と同一の 404、PERSONAL の DRAFT は本人のみ（SYSTEM_ADMIN・部外者は 404。Z-C1）")
        void personal_visibility() {
            var draft = new ListingReadScope(personalListing(RecruitmentListingStatus.DRAFT), null, null);
            given(listingService.resolveListingReadScope(LISTING_ID))
                    .willReturn(new ListingReadScope(personalListing(RecruitmentListingStatus.OPEN), null, null))
                    .willReturn(draft);
            // 1 回目（OPEN）
            assertThatThrownBy(() -> facade().getListing(LISTING_ID, OWNER_ID))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(RecruitmentErrorCode.LISTING_NOT_FOUND));
            // 2 回目以降（DRAFT）
            RecruitmentListingResponse response = mock(RecruitmentListingResponse.class);
            given(listingService.findAuthorizedListing(LISTING_ID, draft)).willReturn(Optional.of(response));

            assertThat(facade().getListing(LISTING_ID, OWNER_ID)).isSameAs(response);
            // 戦役 Z-C1: 旧テストは SYSTEM_ADMIN(99) を 403 DRAFT_VIEW_DENIED としていた。部外者と同じ 404 に揃えた。
            assertThatThrownBy(() -> facade().getListing(LISTING_ID, 99L))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(RecruitmentErrorCode.LISTING_NOT_FOUND));
            assertThatThrownBy(() -> facade().getListing(LISTING_ID, OUTSIDER_ID))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(RecruitmentErrorCode.LISTING_NOT_FOUND));
        }

        @Test
        @DisplayName("下書きの閲覧許可後に公開状態が変わったら、通常の閲覧判定で再認可してから詳細を返す")
        void detail_reauthorizesAfterPublication() {
            var draft = new ListingReadScope(
                    teamListing(RecruitmentListingStatus.DRAFT, RecruitmentVisibility.SCOPE_ONLY), null, null);
            var published = new ListingReadScope(
                    teamListing(RecruitmentListingStatus.OPEN, RecruitmentVisibility.PUBLIC), null, null);
            var response = mock(RecruitmentListingResponse.class);
            given(listingService.resolveListingReadScope(LISTING_ID)).willReturn(draft, published);
            // CMP-261217-1435: 作成者（ADMIN_ID）が下書きを見られるのは在籍中のとき（門の isInScopeForOwnDraft）。
            // main #6897 の本テストは作成者であることだけで下書きの閲覧を通していたため、在籍の前提を明示する。
            given(manageAccessGate.isInScopeForOwnDraft(ADMIN_ID, RecruitmentScopeType.TEAM, TEAM_ID)).willReturn(true);
            given(listingService.findAuthorizedListing(LISTING_ID, draft)).willReturn(Optional.empty());
            given(listingService.findAuthorizedListing(LISTING_ID, published)).willReturn(Optional.of(response));

            assertThat(facade().getListing(LISTING_ID, ADMIN_ID)).isSameAs(response);

            InOrder order = Mockito.inOrder(listingService, visibilityChecker);
            order.verify(listingService).findAuthorizedListing(LISTING_ID, draft);
            order.verify(visibilityChecker).assertCanView(ReferenceType.RECRUITMENT_LISTING, LISTING_ID, ADMIN_ID);
            order.verify(listingService).findAuthorizedListing(LISTING_ID, published);
        }

        @Test
        @DisplayName("試算は募集詳細と同じ可視性判定の後に、指定時刻と認可対象を処理へ渡す")
        void estimate_authorizesTheSameListingAndPreservesTime() {
            var published = new ListingReadScope(
                    teamListing(RecruitmentListingStatus.OPEN, RecruitmentVisibility.PUBLIC), null, null);
            var at = LocalDateTime.of(2026, 10, 4, 10, 30);
            var estimate = mock(CancellationFeeEstimateResponse.class);
            given(listingService.resolveListingReadScope(LISTING_ID)).willReturn(published);
            given(listingService.estimateAuthorizedCancellationFee(LISTING_ID, published, at))
                    .willReturn(Optional.of(estimate));

            assertThat(facade().estimateCancellationFee(LISTING_ID, MEMBER_ID, at)).isSameAs(estimate);

            InOrder order = Mockito.inOrder(visibilityChecker, listingService);
            order.verify(visibilityChecker).assertCanView(ReferenceType.RECRUITMENT_LISTING, LISTING_ID, MEMBER_ID);
            order.verify(listingService).estimateAuthorizedCancellationFee(LISTING_ID, published, at);
            verify(listingService, never()).findAuthorizedListing(anyLong(), any());
        }

        @Test
        @DisplayName("試算の再取得で公開範囲が変わり、再認可で拒否された場合は既存の拒否コードを返す")
        void estimate_doesNotCalculateAfterVisibilityChangesAndDenies() {
            var publicScope = new ListingReadScope(
                    teamListing(RecruitmentListingStatus.OPEN, RecruitmentVisibility.PUBLIC), null, null);
            var restricted = new ListingReadScope(
                    teamListing(RecruitmentListingStatus.OPEN, RecruitmentVisibility.CUSTOM_TEMPLATE), 30L, null);
            given(listingService.resolveListingReadScope(LISTING_ID)).willReturn(publicScope, restricted);
            given(listingService.estimateAuthorizedCancellationFee(LISTING_ID, publicScope, null))
                    .willReturn(Optional.empty());
            Mockito.doNothing()
                    .doThrow(new BusinessException(com.mannschaft.app.common.visibility.VisibilityErrorCode.VISIBILITY_001))
                    .when(visibilityChecker).assertCanView(ReferenceType.RECRUITMENT_LISTING, LISTING_ID, OUTSIDER_ID);

            assertThatThrownBy(() -> facade().estimateCancellationFee(LISTING_ID, OUTSIDER_ID, null))
                    .satisfies(e -> assertThat(codeOf(e))
                            .isEqualTo(com.mannschaft.app.common.visibility.VisibilityErrorCode.VISIBILITY_001));

            verify(listingService, never()).estimateAuthorizedCancellationFee(LISTING_ID, restricted, null);
        }

        @Test
        @DisplayName("申込: 閲覧できず在籍者でもない者は状態に依らず不在と同一の 404。tx 本体（FOR UPDATE）は呼ばれない")
        void apply_outsiderIsConcealed() {
            // CMP-261217-1435: 下書きは F00 の可視性より前に下書きの閲覧判定（requireDraftViewer）で 404 になる
            given(listingService.resolveListingScope(LISTING_ID))
                    .willReturn(teamListing(RecruitmentListingStatus.DRAFT, RecruitmentVisibility.SCOPE_ONLY));

            assertThatThrownBy(() -> facade().apply(LISTING_ID, OUTSIDER_ID, mock(ApplyToRecruitmentRequest.class)))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(RecruitmentErrorCode.LISTING_NOT_FOUND));
            verifyNoInteractions(visibilityChecker);

            given(listingService.resolveListingScope(LISTING_ID))
                    .willReturn(teamListing(RecruitmentListingStatus.OPEN, RecruitmentVisibility.SCOPE_ONLY));
            given(visibilityChecker.canView(ReferenceType.RECRUITMENT_LISTING, LISTING_ID, OUTSIDER_ID))
                    .willReturn(false);
            assertThatThrownBy(() -> facade().apply(LISTING_ID, OUTSIDER_ID, mock(ApplyToRecruitmentRequest.class)))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(RecruitmentErrorCode.LISTING_NOT_FOUND));

            verifyNoInteractions(participantService);
        }

        @Test
        @DisplayName("申込: 下書きは見られる人（在籍中の作成者・管理できる人）に 409 DRAFT_NOT_APPLICABLE、見られない在籍者に 404。下書き以外で閲覧できない在籍者は 403（VISIBILITY_001）。どれも tx 本体（FOR UPDATE）へ進まない")
        void apply_insiderDeniedAnsweredByFacadeWithoutLock() {
            given(listingService.resolveListingScope(LISTING_ID))
                    .willReturn(teamListing(RecruitmentListingStatus.DRAFT, RecruitmentVisibility.SCOPE_ONLY));
            given(visibilityChecker.canView(ReferenceType.RECRUITMENT_LISTING, LISTING_ID, MEMBER_ID))
                    .willReturn(false);
            given(scopeContentAccessGate.canAccessScopeContent(MEMBER_ID, TEAM_ID, "TEAM")).willReturn(true);
            given(manageAccessGate.isInScopeForOwnDraft(ADMIN_ID, RecruitmentScopeType.TEAM, TEAM_ID)).willReturn(true);
            ApplyToRecruitmentRequest request = mock(ApplyToRecruitmentRequest.class);

            // CMP-261217-1435（マスター御裁可）: 旧テストは見られない在籍者（一般メンバー）にも 409 DRAFT_NOT_APPLICABLE
            // （状態の判定で下書きの存在が分かる）を期待していた。見られない人には不在と同一の 404 を返す。
            assertThatThrownBy(() -> facade().apply(LISTING_ID, MEMBER_ID, request))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(RecruitmentErrorCode.LISTING_NOT_FOUND));
            // 見られる人（在籍中の作成者 ADMIN_ID）には状態の判定の 409
            assertThatThrownBy(() -> facade().apply(LISTING_ID, ADMIN_ID, request))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(RecruitmentErrorCode.DRAFT_NOT_APPLICABLE));

            given(listingService.resolveListingScope(LISTING_ID))
                    .willReturn(teamListing(RecruitmentListingStatus.OPEN, RecruitmentVisibility.CUSTOM_TEMPLATE));
            org.mockito.Mockito.doThrow(new com.mannschaft.app.common.BusinessException(
                            com.mannschaft.app.common.visibility.VisibilityErrorCode.VISIBILITY_001))
                    .when(visibilityChecker).assertCanView(ReferenceType.RECRUITMENT_LISTING, LISTING_ID, MEMBER_ID);

            assertThatThrownBy(() -> facade().apply(LISTING_ID, MEMBER_ID, request))
                    .satisfies(e -> assertThat(codeOf(e))
                            .isEqualTo(com.mannschaft.app.common.visibility.VisibilityErrorCode.VISIBILITY_001));

            verifyNoInteractions(participantService);
        }

        @Test
        @DisplayName("申込: 閲覧できる者（公開物の部外者）は在籍の判定なしで tx 本体へ進む")
        void apply_viewerSkipsInsiderCheck() {
            given(teamLifecycleQuery.readCommittedState(TEAM_ID)).willReturn(Optional.of(new ScopeClosureState(false, 0L)));
            given(listingService.resolveListingScope(LISTING_ID))
                    .willReturn(teamListing(RecruitmentListingStatus.OPEN, RecruitmentVisibility.PUBLIC));
            given(visibilityChecker.canView(ReferenceType.RECRUITMENT_LISTING, LISTING_ID, OUTSIDER_ID))
                    .willReturn(true);
            ApplyToRecruitmentRequest request = mock(ApplyToRecruitmentRequest.class);

            facade().apply(LISTING_ID, OUTSIDER_ID, request);

            verify(request).withMutationScope(new RecruitmentMutationScope(RecruitmentScopeType.TEAM, TEAM_ID, 0L));
            verify(participantService).apply(LISTING_ID, OUTSIDER_ID, request);
            verifyNoInteractions(accessControlService);
        }

        @Test
        @DisplayName("申込: 自分の個人札は可視性の判定をせず tx 本体へ進む（自己応募の禁止は tx 本体）")
        void apply_ownPersonalListingGoesToBody() {
            given(listingService.resolveListingScope(LISTING_ID))
                    .willReturn(personalListing(RecruitmentListingStatus.OPEN));
            ApplyToRecruitmentRequest request = mock(ApplyToRecruitmentRequest.class);

            facade().apply(LISTING_ID, OWNER_ID, request);

            verify(request).withMutationScope(new RecruitmentMutationScope(RecruitmentScopeType.PERSONAL, OWNER_ID, 0L));
            verify(participantService).apply(LISTING_ID, OWNER_ID, request);
            verifyNoInteractions(visibilityChecker, accessControlService);
        }
    }

    // ========================================
    // テンプレート
    // ========================================

    @Nested
    @DisplayName("テンプレート（GET・PATCH・archive）")
    class Templates {

        private void givenTemplate() {
            given(templateService.resolveTemplateScope(TEMPLATE_ID))
                    .willReturn(new TemplateAccessScope(RecruitmentScopeType.TEAM, TEAM_ID));
        }

        @Test
        @DisplayName("GET: 在籍メンバーは isMember 1 本だけで許可（SYSTEM_ADMIN・管理者の判定を足さない）")
        void get_memberIsAllowedWithSingleQuery() {
            givenTemplate();
            given(scopeContentAccessGate.canAccessScopeContent(MEMBER_ID, TEAM_ID, "TEAM")).willReturn(true);
            RecruitmentTemplateResponse response = mock(RecruitmentTemplateResponse.class);
            given(templateService.getTemplate(TEMPLATE_ID)).willReturn(response);

            assertThat(facade().getTemplate(TEMPLATE_ID, MEMBER_ID)).isSameAs(response);

            verify(scopeContentAccessGate).canAccessScopeContent(MEMBER_ID, TEAM_ID, "TEAM");
            verifyNoMoreInteractions(accessControlService);
        }

        @Test
        @DisplayName("GET: 在籍なしの管理者（user_roles のみ）は 403、部外者・SYSTEM_ADMIN（Z-C1）は不在と同一の 404（TEMPLATE_NOT_FOUND）")
        void get_denialSplitsByKnowledge() {
            givenTemplate();
            lenient().when(accessControlService.isAdminOrAbove(55L, TEAM_ID, "TEAM")).thenReturn(true);
            lenient().when(accessControlService.isSystemAdmin(77L)).thenReturn(true);

            assertThatThrownBy(() -> facade().getTemplate(TEMPLATE_ID, 55L))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(CommonErrorCode.COMMON_002));
            // 戦役 Z-C1: 旧テストは SYSTEM_ADMIN(77) を 403 としていた。部外者と同じ 404 に揃えた。
            assertThatThrownBy(() -> facade().getTemplate(TEMPLATE_ID, 77L))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(RecruitmentErrorCode.TEMPLATE_NOT_FOUND));
            assertThatThrownBy(() -> facade().getTemplate(TEMPLATE_ID, OUTSIDER_ID))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(RecruitmentErrorCode.TEMPLATE_NOT_FOUND));

            verify(templateService, never()).getTemplate(anyLong());
        }

        @Test
        @DisplayName("PATCH・archive: 管理者は許可（募集管理の門 1 本）、メンバーは 403、部外者・SYSTEM_ADMIN（Z-C1）は 404。tx 本体は許可時のみ")
        void write_splitsByKnowledge() {
            given(teamLifecycleQuery.readCommittedState(TEAM_ID)).willReturn(Optional.of(new ScopeClosureState(false, 0L)));
            givenTemplate();
            // CMP-261217-1436 Q8: テンプレートの編集・アーカイブも募集管理の門（MANAGE_RECRUITMENTS）に揃えた。
            given(manageAccessGate.canManage(ADMIN_ID, RecruitmentScopeType.TEAM, TEAM_ID)).willReturn(true);
            given(scopeContentAccessGate.canAccessScopeContent(MEMBER_ID, TEAM_ID, "TEAM")).willReturn(true);

            facade().archiveTemplate(TEMPLATE_ID, ADMIN_ID);
            assertThatThrownBy(() -> facade().archiveTemplate(TEMPLATE_ID, MEMBER_ID))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(CommonErrorCode.COMMON_002));
            assertThatThrownBy(() -> facade().updateTemplate(TEMPLATE_ID, OUTSIDER_ID, null))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(RecruitmentErrorCode.TEMPLATE_NOT_FOUND));
            // 戦役 Z-C1: 旧テストは SYSTEM_ADMIN を 403 としていた。所属の無い運営アカウントも部外者と同じ 404。
            lenient().when(accessControlService.isSystemAdmin(77L)).thenReturn(true);
            assertThatThrownBy(() -> facade().updateTemplate(TEMPLATE_ID, 77L, null))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(RecruitmentErrorCode.TEMPLATE_NOT_FOUND));

            verify(templateService, Mockito.times(1)).archive(TEMPLATE_ID,
                    new RecruitmentMutationScope(RecruitmentScopeType.TEAM, TEAM_ID, 0L));
            verify(templateService, never()).update(anyLong(), any(), any());
        }
    }

    // ========================================
    // CMP-261124-0159 PR-W9: 読み取りの管理者要求・下書きの親チーム上限
    // ========================================

    @Nested
    @DisplayName("PR-W9 親チーム上限（参加者一覧・配信対象・下書き）")
    class ParentTeamCap {

        @Test
        @DisplayName("参加者一覧・配信対象: 在籍なしでロールだけ残った管理者は部外者と同一応答（非公開物は不在の 404）。tx 本体へ進まない")
        void roleOnlyAdminBeyondCap_isConcealedOnReads() {
            // CMP-261217-1436: 在籍の要求は募集管理の門に入った（ロールだけ残った管理者は門が偽）。旧来は isAdminOrAbove が真で、
            // 親チーム上限（isBeyondTeamContentCap）の追加判定で落としていた。応答（非公開物は 404）は変わらない。
            given(listingService.resolveListingScope(LISTING_ID))
                    .willReturn(teamListing(RecruitmentListingStatus.OPEN, RecruitmentVisibility.SCOPE_ONLY));
            given(manageAccessGate.canManage(ADMIN_ID, RecruitmentScopeType.TEAM, TEAM_ID)).willReturn(false);

            assertThatThrownBy(() -> facade().listParticipants(LISTING_ID, ADMIN_ID, PageRequest.of(0, 20)))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(RecruitmentErrorCode.LISTING_NOT_FOUND));
            assertThatThrownBy(() -> facade().getDistributionTargets(LISTING_ID, ADMIN_ID))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(RecruitmentErrorCode.LISTING_NOT_FOUND));

            verifyNoInteractions(participantService);
            verify(listingService, never()).getDistributionTargets(anyLong());
        }

        @Test
        @DisplayName("下書き: 上限越えの作成者は不在と同一の 404。Z-C1: 作成者を兼ねる SYSTEM_ADMIN も上限を免除せず同じ 404（main #5590 の免除を撤去）")
        void draft_cappedCreatorConcealed_evenIfSystemAdmin() {
            given(listingService.resolveListingReadScope(LISTING_ID))
                    .willReturn(new ListingReadScope(
                            teamListing(RecruitmentListingStatus.DRAFT, RecruitmentVisibility.SCOPE_ONLY), null, null));
            // CMP-261217-1435: 作成者の在籍は門の isInScopeForOwnDraft（isMember と親チーム上限。SYSTEM_ADMIN の免除なし）
            // で判定する。上限越えはこれが偽になる（旧: 作成者または管理者に isBeyondTeamContentCap を AND していた）。
            given(manageAccessGate.isInScopeForOwnDraft(ADMIN_ID, RecruitmentScopeType.TEAM, TEAM_ID)).willReturn(false);

            assertThatThrownBy(() -> facade().getListing(LISTING_ID, ADMIN_ID))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(RecruitmentErrorCode.LISTING_NOT_FOUND));

            // 戦役 Z-C1: 旧テスト（#5590）は作成者を兼ねる SYSTEM_ADMIN だけ上限を免除して閲覧できるとしていた。
            // SYSTEM_ADMIN はチーム・組織に入らない運用管理専用（マスター決定 2026-12-11）のため、上限越えの作成者と同じ 404。
            lenient().when(scopeContentAccessGate.isSystemAdmin(ADMIN_ID)).thenReturn(true);
            lenient().when(accessControlService.isSystemAdmin(ADMIN_ID)).thenReturn(true);
            assertThatThrownBy(() -> facade().getListing(LISTING_ID, ADMIN_ID))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(RecruitmentErrorCode.LISTING_NOT_FOUND));
            verify(listingService, never()).findAuthorizedListing(anyLong(), any());
        }
    }
}
