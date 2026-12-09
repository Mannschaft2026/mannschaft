package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.common.visibility.VisibilityErrorCode;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.payment.constant.ContentGateType;
import com.mannschaft.app.payment.dto.GateCheckResponse;
import com.mannschaft.app.payment.service.PaymentGateService;
import com.mannschaft.app.payment.spi.ContentGateTarget;
import com.mannschaft.app.team.service.TeamService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willReturn;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
@DisplayName("BlogPostIdReadGate（CMP-261125-2120 記事 ID 経路の読取の門）")
class BlogPostIdReadGateTest {

    private static final Long POST_ID = 100L;
    private static final Long TEAM_ID = 10L;
    private static final Long ORG_ID = 20L;
    private static final Long VIEWER_ID = 7L;

    @Mock
    private BlogPostRepository postRepository;
    @Mock
    private BlogScopeAccessGuard scopeAccessGuard;
    @Mock
    private ContentVisibilityChecker contentVisibilityChecker;
    @Mock
    private TeamService teamService;
    @Mock
    private OrganizationService organizationService;
    @Mock
    private PaymentGateService paymentGateService;
    @Mock
    private AccessControlService accessControlService;

    @InjectMocks
    private BlogPostIdReadGate gate;

    @Nested
    @DisplayName("assertReadableById（ログイン後の記事詳細と同じ判定・拒否は 404 CMS_001）")
    class AssertReadableById {

        @Test
        @DisplayName("不存在の記事は CMS_001")
        void missing() {
            given(postRepository.findById(POST_ID)).willReturn(Optional.empty());

            assertNotFound();
            verifyNoInteractions(scopeAccessGuard, contentVisibilityChecker, paymentGateService);
        }

        @Test
        @DisplayName("スコープの門は slug 詳細と同じ部品へ 記事のチーム ID を渡して判定させ、拒否はそのまま CMS_001 で止まる")
        void scopeDenied() {
            givenPost(post(TEAM_ID, null, Visibility.PUBLIC, PostStatus.PUBLISHED, true));
            given(scopeAccessGuard.resolveVisibleScopeForDetail(TEAM_ID.toString(), null, VIEWER_ID))
                    .willThrow(new BusinessException(CmsErrorCode.POST_NOT_FOUND));

            assertNotFound();
            verifyNoInteractions(contentVisibilityChecker, paymentGateService);
        }

        @Test
        @DisplayName("組織記事は 組織 ID をスコープの門へ渡す")
        void organizationScopeIsPassed() {
            givenPost(post(null, ORG_ID, Visibility.PUBLIC, PostStatus.PUBLISHED, true));
            givenGate(true, false);

            assertThatCode(() -> gate.assertReadableById(POST_ID, VIEWER_ID)).doesNotThrowAnyException();
            verify(scopeAccessGuard).resolveVisibleScopeForDetail(null, ORG_ID.toString(), VIEWER_ID);
        }

        @Test
        @DisplayName("記事自体が F00 で見えない（VISIBILITY_001）なら CMS_001 で、有料ゲートを見ない")
        void postNotViewable() {
            givenPost(post(TEAM_ID, null, Visibility.MEMBERS_ONLY, PostStatus.DRAFT, true));
            willThrow(new BusinessException(VisibilityErrorCode.VISIBILITY_001))
                    .given(contentVisibilityChecker).assertCanView(ReferenceType.BLOG_POST, POST_ID, VIEWER_ID);

            assertNotFound();
            verifyNoInteractions(paymentGateService);
        }

        @Test
        @DisplayName("titleHidden の有料ゲートで未課金なら CMS_001")
        void titleHiddenUnpaid() {
            givenPost(post(TEAM_ID, null, Visibility.PUBLIC, PostStatus.PUBLISHED, true));
            givenGate(false, true);

            assertNotFound();
        }

        @Test
        @DisplayName("titleHidden=false で未課金（ロック中）は通す（現状維持）")
        void lockedButTitleVisible() {
            givenPost(post(TEAM_ID, null, Visibility.PUBLIC, PostStatus.PUBLISHED, true));
            givenGate(false, false);

            assertThatCode(() -> gate.assertReadableById(POST_ID, VIEWER_ID)).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("課金判定が例外・null なら CMS_001（fail-closed）")
        void gateFailureIsClosed() {
            givenPost(post(TEAM_ID, null, Visibility.PUBLIC, PostStatus.PUBLISHED, true));
            given(paymentGateService.checkAccess(anyString(), anyLong(), any(), any()))
                    .willThrow(new IllegalStateException("boom"));
            assertNotFound();

            willReturn(null).given(paymentGateService).checkAccess(anyString(), anyLong(), any(), any());
            assertNotFound();
        }

        @Test
        @DisplayName("SYSTEM_ADMIN は有料ゲートだけを迂回する（スコープ・F00 は通す）")
        void systemAdminBypassesOnlyPaywall() {
            givenPost(post(TEAM_ID, null, Visibility.PUBLIC, PostStatus.PUBLISHED, true));
            given(accessControlService.isSystemAdmin(VIEWER_ID)).willReturn(true);

            assertThatCode(() -> gate.assertReadableById(POST_ID, VIEWER_ID)).doesNotThrowAnyException();
            verify(scopeAccessGuard).resolveVisibleScopeForDetail(TEAM_ID.toString(), null, VIEWER_ID);
            verify(contentVisibilityChecker).assertCanView(ReferenceType.BLOG_POST, POST_ID, VIEWER_ID);
            verifyNoInteractions(paymentGateService);
        }

        @Test
        @DisplayName("課金判定には記事の実スコープを渡す")
        void gateReceivesRealScope() {
            givenPost(post(TEAM_ID, null, Visibility.PUBLIC, PostStatus.PUBLISHED, true));
            givenGate(true, false);

            gate.assertReadableById(POST_ID, VIEWER_ID);

            verify(paymentGateService).checkAccess(ContentGateType.POST, POST_ID, VIEWER_ID,
                    new ContentGateTarget(POST_ID, TEAM_ID, null));
        }

        private void assertNotFound() {
            assertThatThrownBy(() -> gate.assertReadableById(POST_ID, VIEWER_ID))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(CmsErrorCode.POST_NOT_FOUND);
        }
    }

    @Nested
    @DisplayName("isPublicCommentTarget（未ログイン公開ページの記事詳細と同じ判定）")
    class IsPublicCommentTarget {

        @Test
        @DisplayName("公開チームの公開記事で有料ゲートが無ければ true")
        void publicTeamPost() {
            givenPost(post(TEAM_ID, null, Visibility.PUBLIC, PostStatus.PUBLISHED, true));
            given(teamService.findPublicTeamNameById(TEAM_ID)).willReturn(Optional.of("公開チーム"));
            givenGate(true, false);

            assertThat(gate.isPublicCommentTarget(POST_ID, null)).isTrue();
        }

        @Test
        @DisplayName("公開組織の公開記事は 組織の公開状態で判定する")
        void publicOrganizationPost() {
            givenPost(post(null, ORG_ID, Visibility.PUBLIC, PostStatus.PUBLISHED, true));
            given(organizationService.findPublicOrganizationNameById(ORG_ID)).willReturn(Optional.of("公開組織"));
            givenGate(true, false);

            assertThat(gate.isPublicCommentTarget(POST_ID, null)).isTrue();
            verifyNoInteractions(teamService);
        }

        @Test
        @DisplayName("不存在の記事は false")
        void missing() {
            given(postRepository.findById(POST_ID)).willReturn(Optional.empty());

            assertThat(gate.isPublicCommentTarget(POST_ID, VIEWER_ID)).isFalse();
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"NOT_PUBLIC", "NOT_PUBLISHED", "PUBLIC_VISIBLE_FALSE"})
        @DisplayName("記事自体が公開条件を満たさなければ false で、スコープ・有料ゲートを見ない")
        void postNotPublic(String reason) {
            givenPost(switch (reason) {
                case "NOT_PUBLIC" -> post(TEAM_ID, null, Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED, true);
                case "NOT_PUBLISHED" -> post(TEAM_ID, null, Visibility.PUBLIC, PostStatus.DRAFT, true);
                default -> post(TEAM_ID, null, Visibility.PUBLIC, PostStatus.PUBLISHED, false);
            });

            assertThat(gate.isPublicCommentTarget(POST_ID, VIEWER_ID)).isFalse();
            verifyNoInteractions(teamService, organizationService, paymentGateService);
        }

        @Test
        @DisplayName("チームが公開状態でなければ（非公開・アーカイブ・削除・PROVISIONED・不在）false")
        void teamNotPublic() {
            givenPost(post(TEAM_ID, null, Visibility.PUBLIC, PostStatus.PUBLISHED, true));
            given(teamService.findPublicTeamNameById(TEAM_ID)).willReturn(Optional.empty());

            assertThat(gate.isPublicCommentTarget(POST_ID, VIEWER_ID)).isFalse();
            verifyNoInteractions(paymentGateService);
        }

        @Test
        @DisplayName("組織が公開状態でなければ false")
        void organizationNotPublic() {
            givenPost(post(null, ORG_ID, Visibility.PUBLIC, PostStatus.PUBLISHED, true));
            given(organizationService.findPublicOrganizationNameById(ORG_ID)).willReturn(Optional.empty());

            assertThat(gate.isPublicCommentTarget(POST_ID, VIEWER_ID)).isFalse();
        }

        @Test
        @DisplayName("個人記事（チームも組織も持たない）は false")
        void personalPost() {
            givenPost(post(null, null, Visibility.PUBLIC, PostStatus.PUBLISHED, true));

            assertThat(gate.isPublicCommentTarget(POST_ID, VIEWER_ID)).isFalse();
            verifyNoInteractions(teamService, organizationService, paymentGateService);
        }

        @Test
        @DisplayName("titleHidden の有料ゲートで未課金なら false、課金済み・titleHidden=false なら true")
        void paywall() {
            givenPost(post(TEAM_ID, null, Visibility.PUBLIC, PostStatus.PUBLISHED, true));
            given(teamService.findPublicTeamNameById(TEAM_ID)).willReturn(Optional.of("公開チーム"));

            givenGate(false, true);
            assertThat(gate.isPublicCommentTarget(POST_ID, VIEWER_ID)).isFalse();

            givenGate(false, false);
            assertThat(gate.isPublicCommentTarget(POST_ID, VIEWER_ID)).isTrue();

            givenGate(true, false);
            assertThat(gate.isPublicCommentTarget(POST_ID, VIEWER_ID)).isTrue();
        }

        @Test
        @DisplayName("課金判定が例外なら false（fail-closed）")
        void gateFailureIsClosed() {
            givenPost(post(TEAM_ID, null, Visibility.PUBLIC, PostStatus.PUBLISHED, true));
            given(teamService.findPublicTeamNameById(TEAM_ID)).willReturn(Optional.of("公開チーム"));
            given(paymentGateService.checkAccess(anyString(), anyLong(), any(), any()))
                    .willThrow(new IllegalStateException("boom"));

            assertThat(gate.isPublicCommentTarget(POST_ID, VIEWER_ID)).isFalse();
        }

        @Test
        @DisplayName("SYSTEM_ADMIN は有料ゲートだけを迂回する（スコープが非公開なら false のまま）")
        void systemAdmin() {
            givenPost(post(TEAM_ID, null, Visibility.PUBLIC, PostStatus.PUBLISHED, true));
            given(teamService.findPublicTeamNameById(TEAM_ID)).willReturn(Optional.of("公開チーム"));
            given(accessControlService.isSystemAdmin(VIEWER_ID)).willReturn(true);

            assertThat(gate.isPublicCommentTarget(POST_ID, VIEWER_ID)).isTrue();
            verify(paymentGateService, never()).checkAccess(anyString(), anyLong(), any(), any());

            given(teamService.findPublicTeamNameById(TEAM_ID)).willReturn(Optional.empty());
            assertThat(gate.isPublicCommentTarget(POST_ID, VIEWER_ID)).isFalse();
        }
    }

    private void givenPost(BlogPostEntity post) {
        given(postRepository.findById(POST_ID)).willReturn(Optional.of(post));
    }

    private void givenGate(boolean accessible, boolean titleHidden) {
        given(paymentGateService.checkAccess(eq(ContentGateType.POST), eq(POST_ID), any(), any()))
                .willReturn(new GateCheckResponse(accessible, titleHidden, List.of()));
    }

    private static BlogPostEntity post(Long teamId, Long orgId, Visibility visibility, PostStatus status,
                                       boolean publicVisible) {
        return BlogPostEntity.builder()
                .id(POST_ID)
                .teamId(teamId).organizationId(orgId).authorId(1L)
                .title("記事").slug("slug").body("本文")
                .visibility(visibility).status(status).publicVisible(publicVisible)
                .build();
    }
}
