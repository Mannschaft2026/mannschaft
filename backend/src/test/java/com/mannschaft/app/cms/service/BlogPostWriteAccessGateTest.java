package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.publicview.error.PublicViewErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * CMP-261125-2033 ブログ記事の書込の門（{@link BlogPostViewAccessGuard} の書込版）の単体試練。
 *
 * <p>判定は3段（順序厳守）: ①書込可（作者・スコープ ADMIN/DEPUTY_ADMIN）→ 通す（閲覧判定はしない）、
 * ②書込不可で閲覧不可 → 不存在と同一の 404 CMS_001、③書込不可で閲覧可 → 403。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261125-2033 ブログ記事の書込の門（3段判定）")
class BlogPostWriteAccessGateTest {

    private static final long POST_ID = 10L;
    private static final long AUTHOR_ID = 1L;
    private static final long ACTOR_ID = 2L;
    private static final long TEAM_ID = 100L;
    private static final long ORG_ID = 200L;

    @Mock
    private ContentVisibilityChecker checker;

    @Mock
    private AccessControlService accessControlService;

    private static BlogPostEntity post(Long teamId, Long orgId, Long userId) {
        BlogPostEntity post = BlogPostEntity.builder()
                .teamId(teamId).organizationId(orgId).userId(userId).authorId(AUTHOR_ID)
                .title("t").slug("s").body("b").build();
        ReflectionTestUtils.setField(post, "id", POST_ID);
        return post;
    }

    private static BlogPostEntity teamPost() {
        return post(TEAM_ID, null, null);
    }

    /** 記事の属するチームは閲覧できる（個人記事の試験では使われないので lenient）。 */
    private void teamVisible() {
        org.mockito.Mockito.lenient().when(checker.canView(ReferenceType.TEAM, TEAM_ID, ACTOR_ID)).thenReturn(true);
    }

    private void hidden() {
        teamVisible();
        given(checker.canView(ReferenceType.BLOG_POST, POST_ID, ACTOR_ID)).willReturn(false);
    }

    private void visible() {
        teamVisible();
        given(checker.canView(ReferenceType.BLOG_POST, POST_ID, ACTOR_ID)).willReturn(true);
    }

    @Nested
    @DisplayName("①書込可 → 通す（閲覧判定はしない）")
    class Writable {

        @Test
        @DisplayName("個人記事の作者本人は通る。スコープ判定も閲覧判定もしない")
        void 作者本人は通る() {
            assertThatCode(() -> BlogPostViewAccessGuard.assertWritableOrHide(
                    checker, accessControlService, post(null, null, AUTHOR_ID), AUTHOR_ID)).doesNotThrowAnyException();
            verifyNoInteractions(checker, accessControlService);
        }

        @Test
        @DisplayName("チーム記事のチーム ADMIN は通る。閲覧不可（他人の下書き）でも閲覧判定を呼ばない")
        void チームADMINは閲覧判定なしで通る() {
            given(accessControlService.hasAdminOrDelegatedPermissionInScope(ACTOR_ID, TEAM_ID, "TEAM", "MANAGE_CONTENT")).willReturn(true);

            assertThatCode(() -> BlogPostViewAccessGuard.assertWritableOrHide(
                    checker, accessControlService, teamPost(), ACTOR_ID)).doesNotThrowAnyException();
            verifyNoInteractions(checker);
        }

        @Test
        @DisplayName("組織記事の組織 ADMIN は通る（ORGANIZATION スコープで判定）")
        void 組織ADMINは通る() {
            given(accessControlService.hasAdminOrDelegatedPermissionInScope(ACTOR_ID, ORG_ID, "ORGANIZATION", "MANAGE_CONTENT")).willReturn(true);

            assertThatCode(() -> BlogPostViewAccessGuard.assertWritableOrHide(
                    checker, accessControlService, post(null, ORG_ID, null), ACTOR_ID)).doesNotThrowAnyException();
            verifyNoInteractions(checker);
        }

        @Test
        @DisplayName("canWrite: 個人記事の作者・スコープ管理者は true、個人記事の他人は管理者判定を呼ばず false")
        void canWriteの真偽() {
            given(accessControlService.hasAdminOrDelegatedPermissionInScope(ACTOR_ID, TEAM_ID, "TEAM", "MANAGE_CONTENT")).willReturn(false);

            assertThat(BlogPostViewAccessGuard.canWrite(accessControlService, post(null, null, AUTHOR_ID), AUTHOR_ID))
                    .isTrue();
            assertThat(BlogPostViewAccessGuard.canWrite(accessControlService, teamPost(), ACTOR_ID)).isFalse();
            assertThat(BlogPostViewAccessGuard.canWrite(accessControlService, post(null, null, AUTHOR_ID), ACTOR_ID))
                    .isFalse();
            assertThat(BlogPostViewAccessGuard.canWrite(accessControlService, teamPost(), null)).isFalse();
        }
    }

    @Nested
    @DisplayName("②書込不可で閲覧不可 → 不存在と同一の 404 CMS_001")
    class HiddenIsNotFound {

        @Test
        @DisplayName("チーム記事で管理者でない者が閲覧不可なら 404 CMS_001（監査を書く assertCanView は使わない）")
        void 閲覧不可は404() {
            given(accessControlService.hasAdminOrDelegatedPermissionInScope(ACTOR_ID, TEAM_ID, "TEAM", "MANAGE_CONTENT")).willReturn(false);
            hidden();

            assertThatThrownBy(() -> BlogPostViewAccessGuard.assertWritableOrHide(
                    checker, accessControlService, teamPost(), ACTOR_ID))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(CmsErrorCode.POST_NOT_FOUND);
            verify(checker, never()).assertCanView(any(), any(), any());
        }

        @Test
        @DisplayName("個人記事の他人は管理者判定を呼ばず、閲覧不可なら 404 CMS_001")
        void 個人記事の他人で閲覧不可は404() {
            hidden();

            assertThatThrownBy(() -> BlogPostViewAccessGuard.assertWritableOrHide(
                    checker, accessControlService, post(null, null, AUTHOR_ID), ACTOR_ID))
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(CmsErrorCode.POST_NOT_FOUND);
            verify(accessControlService, never()).hasAdminOrDelegatedPermissionInScope(any(), any(), any(), any());
        }

        @Test
        @DisplayName("記事は閲覧できてもチームが閲覧できない（論理削除・アーカイブ・不存在・非公開）なら 404 CMS_001（読取の詳細経路と揃える）")
        void チームが閲覧不可なら404() {
            given(accessControlService.hasAdminOrDelegatedPermissionInScope(ACTOR_ID, TEAM_ID, "TEAM", "MANAGE_CONTENT")).willReturn(false);
            given(checker.canView(ReferenceType.TEAM, TEAM_ID, ACTOR_ID)).willReturn(false);

            assertThatThrownBy(() -> BlogPostViewAccessGuard.assertWritableOrHide(
                    checker, accessControlService, teamPost(), ACTOR_ID))
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(CmsErrorCode.POST_NOT_FOUND);
            verify(checker, never()).canView(ReferenceType.BLOG_POST, POST_ID, ACTOR_ID);
        }

        @Test
        @DisplayName("組織記事は組織が閲覧できないなら 404 CMS_001")
        void 組織が閲覧不可なら404() {
            given(accessControlService.hasAdminOrDelegatedPermissionInScope(ACTOR_ID, ORG_ID, "ORGANIZATION", "MANAGE_CONTENT")).willReturn(false);
            given(checker.canView(ReferenceType.ORGANIZATION, ORG_ID, ACTOR_ID)).willReturn(false);

            assertThatThrownBy(() -> BlogPostViewAccessGuard.assertWritableOrHide(
                    checker, accessControlService, post(null, ORG_ID, null), ACTOR_ID))
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(CmsErrorCode.POST_NOT_FOUND);
            verify(checker, never()).canView(ReferenceType.BLOG_POST, POST_ID, ACTOR_ID);
        }

        @Test
        @DisplayName("一括操作版もチームが閲覧できないなら skip（false）")
        void 一括操作もチームが閲覧不可ならskip() {
            given(accessControlService.hasAdminOrDelegatedPermissionInScope(ACTOR_ID, TEAM_ID, "TEAM", "MANAGE_CONTENT")).willReturn(false);
            given(checker.canView(ReferenceType.TEAM, TEAM_ID, ACTOR_ID)).willReturn(false);

            assertThat(BlogPostViewAccessGuard.writableOrSkipHidden(
                    checker, accessControlService, teamPost(), ACTOR_ID)).isFalse();
        }

        @Test
        @DisplayName("閲覧判定の障害（例外）は 404 に畳まずそのまま伝播する（fail-closed・握りつぶさない）")
        void 閲覧判定の障害は伝播() {
            given(accessControlService.hasAdminOrDelegatedPermissionInScope(ACTOR_ID, TEAM_ID, "TEAM", "MANAGE_CONTENT")).willReturn(false);
            IllegalStateException failure = new IllegalStateException("DB 障害");
            teamVisible();
            given(checker.canView(ReferenceType.BLOG_POST, POST_ID, ACTOR_ID)).willThrow(failure);

            assertThatThrownBy(() -> BlogPostViewAccessGuard.assertWritableOrHide(
                    checker, accessControlService, teamPost(), ACTOR_ID))
                    .isSameAs(failure);
        }
    }

    @Nested
    @DisplayName("③書込不可で閲覧可 → 403")
    class VisibleIsForbidden {

        @Test
        @DisplayName("チーム記事を閲覧できる一般メンバーは 403 COMMON_002")
        void 閲覧可は403() {
            given(accessControlService.hasAdminOrDelegatedPermissionInScope(ACTOR_ID, TEAM_ID, "TEAM", "MANAGE_CONTENT")).willReturn(false);
            visible();

            assertThatThrownBy(() -> BlogPostViewAccessGuard.assertWritableOrHide(
                    checker, accessControlService, teamPost(), ACTOR_ID))
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(CommonErrorCode.COMMON_002);
        }

        @Test
        @DisplayName("個人記事を閲覧できる他人は 403 COMMON_002")
        void 個人記事で閲覧可は403() {
            visible();

            assertThatThrownBy(() -> BlogPostViewAccessGuard.assertWritableOrHide(
                    checker, accessControlService, post(null, null, AUTHOR_ID), ACTOR_ID))
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(CommonErrorCode.COMMON_002);
        }
    }

    @Nested
    @DisplayName("掲載申請モデル: チーム・組織の記事はスコープ管理者だけが書ける（CMP-261207-0832）")
    class ScopeManagerOnly {

        @Test
        @DisplayName("チーム記事の作者本人でもスコープ管理者でなければ書込不可（閲覧できる自分の記事なら 403 COMMON_002）")
        void チーム記事の作者でも管理者でなければ403() {
            given(accessControlService.hasAdminOrDelegatedPermissionInScope(AUTHOR_ID, TEAM_ID, "TEAM", "MANAGE_CONTENT"))
                    .willReturn(false);
            given(checker.canView(ReferenceType.TEAM, TEAM_ID, AUTHOR_ID)).willReturn(true);
            given(checker.canView(ReferenceType.BLOG_POST, POST_ID, AUTHOR_ID)).willReturn(true);

            assertThat(BlogPostViewAccessGuard.canWrite(accessControlService, teamPost(), AUTHOR_ID)).isFalse();
            assertThatThrownBy(() -> BlogPostViewAccessGuard.assertWritableOrHide(
                    checker, accessControlService, teamPost(), AUTHOR_ID))
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(CommonErrorCode.COMMON_002);
        }

        @Test
        @DisplayName("組織記事の作者本人でもスコープ管理者でなければ書込不可")
        void 組織記事の作者でも管理者でなければ書込不可() {
            given(accessControlService.hasAdminOrDelegatedPermissionInScope(AUTHOR_ID, ORG_ID, "ORGANIZATION", "MANAGE_CONTENT"))
                    .willReturn(false);

            assertThat(BlogPostViewAccessGuard.canWrite(accessControlService, post(null, ORG_ID, null), AUTHOR_ID))
                    .isFalse();
        }

        @Test
        @DisplayName("判定は ADMIN または MANAGE_CONTENT を持つ DEPUTY_ADMIN（hasAdminOrDelegatedPermissionInScope）で、isAdminOrAbove は使わない")
        void 管理者判定はMANAGE_CONTENT付き() {
            given(accessControlService.hasAdminOrDelegatedPermissionInScope(ACTOR_ID, TEAM_ID, "TEAM", "MANAGE_CONTENT"))
                    .willReturn(true);

            assertThat(BlogPostViewAccessGuard.canWrite(accessControlService, teamPost(), ACTOR_ID)).isTrue();
            verify(accessControlService, never()).isAdminOrAbove(any(), any(), any());
        }

        @Test
        @DisplayName("チームと組織の両方を持つ記事はチームで判定する（組織の管理者では書けない）")
        void チーム優先() {
            given(accessControlService.hasAdminOrDelegatedPermissionInScope(ACTOR_ID, TEAM_ID, "TEAM", "MANAGE_CONTENT"))
                    .willReturn(false);

            assertThat(BlogPostViewAccessGuard.canWrite(accessControlService, post(TEAM_ID, ORG_ID, null), ACTOR_ID))
                    .isFalse();
            verify(accessControlService, never())
                    .hasAdminOrDelegatedPermissionInScope(ACTOR_ID, ORG_ID, "ORGANIZATION", "MANAGE_CONTENT");
        }
    }

    @Nested
    @DisplayName("下位版（書込可否と 403 例外を差し替える。public-visible 用）")
    class LowerLevel {

        @Test
        @DisplayName("書込可なら閲覧判定をせず通る")
        void 書込可は通る() {
            assertThatCode(() -> BlogPostViewAccessGuard.assertWritableOrHide(
                    checker, teamPost(), ACTOR_ID, true, PublicViewErrorCode.PUBLIC_011)).doesNotThrowAnyException();
            verifyNoInteractions(checker);
        }

        @Test
        @DisplayName("書込不可で閲覧可なら差し替えた 403（PUBLIC_011）")
        void 閲覧可は差し替えた403() {
            visible();

            assertThatThrownBy(() -> BlogPostViewAccessGuard.assertWritableOrHide(
                    checker, teamPost(), ACTOR_ID, false, PublicViewErrorCode.PUBLIC_011))
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(PublicViewErrorCode.PUBLIC_011);
        }

        @Test
        @DisplayName("書込不可で閲覧不可なら 404 CMS_001")
        void 閲覧不可は404() {
            hidden();

            assertThatThrownBy(() -> BlogPostViewAccessGuard.assertWritableOrHide(
                    checker, teamPost(), ACTOR_ID, false, PublicViewErrorCode.PUBLIC_011))
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(CmsErrorCode.POST_NOT_FOUND);
        }
    }

    @Nested
    @DisplayName("一括操作版（閲覧不可は不存在と同じく skip、例外を投げない判定で行う）")
    class Bulk {

        @Test
        @DisplayName("書込可なら true（閲覧判定なし）")
        void 書込可はtrue() {
            given(accessControlService.hasAdminOrDelegatedPermissionInScope(ACTOR_ID, TEAM_ID, "TEAM", "MANAGE_CONTENT")).willReturn(true);

            assertThat(BlogPostViewAccessGuard.writableOrSkipHidden(
                    checker, accessControlService, teamPost(), ACTOR_ID)).isTrue();
            verifyNoInteractions(checker);
        }

        @Test
        @DisplayName("書込不可で閲覧不可なら false（skip）。例外を投げる assertCanView は使わない")
        void 閲覧不可はfalse() {
            given(accessControlService.hasAdminOrDelegatedPermissionInScope(ACTOR_ID, TEAM_ID, "TEAM", "MANAGE_CONTENT")).willReturn(false);
            hidden();

            assertThat(BlogPostViewAccessGuard.writableOrSkipHidden(
                    checker, accessControlService, teamPost(), ACTOR_ID)).isFalse();
            verify(checker, never()).assertCanView(any(), any(), any());
        }

        @Test
        @DisplayName("書込不可で閲覧可なら 403 COMMON_002（全体中断）")
        void 閲覧可は403() {
            given(accessControlService.hasAdminOrDelegatedPermissionInScope(ACTOR_ID, TEAM_ID, "TEAM", "MANAGE_CONTENT")).willReturn(false);
            visible();

            assertThatThrownBy(() -> BlogPostViewAccessGuard.writableOrSkipHidden(
                    checker, accessControlService, teamPost(), ACTOR_ID))
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(CommonErrorCode.COMMON_002);
        }
    }
}
