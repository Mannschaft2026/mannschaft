package com.mannschaft.app.cms;

import com.mannschaft.app.cms.dto.BlogPostResponse;
import com.mannschaft.app.cms.dto.SharePostRequest;
import com.mannschaft.app.cms.dto.SharePostResponse;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.entity.BlogPostShareEntity;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.cms.repository.BlogPostShareRepository;
import com.mannschaft.app.cms.service.BlogPostShareService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Spy;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

/**
 * {@link BlogPostShareService} の単体テスト。
 *
 * <p>リファクタリング第10弾で BlogPostService から分離した
 * 共有・プレビュートークン処理を検証する。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("BlogPostShareService 単体テスト")
class BlogPostShareServiceTest {

    @Mock
    private BlogPostRepository postRepository;
    @Mock
    private BlogPostShareRepository shareRepository;
    @Mock
    private CmsMapper cmsMapper;
    @Mock
    private AccessControlService accessControlService;
    @Mock
    private com.mannschaft.app.common.visibility.ContentVisibilityChecker contentVisibilityChecker;

    /** 本番の {@code ClockConfig#utcClock} と同じ UTC 固定 Clock を実インスタンスで注入する。 */
    @Spy
    private java.time.Clock clock = java.time.Clock.systemUTC();

    /** 秘密トークンの金庫は本物（乱数とハッシュの実挙動で検証する）。 */
    @Spy
    private com.mannschaft.app.common.token.SecretTokenVault secretTokenVault =
            new com.mannschaft.app.common.token.SecretTokenVault();

    @InjectMocks
    private BlogPostShareService service;


    /**
     * CMP-261207-0832: チーム・組織の記事を直接書けるのはスコープ管理者（ADMIN、MANAGE_CONTENT の DEPUTY_ADMIN）だけ
     * （作者本人であることでは通さない）。既定では作者 {@code USER_ID} をそのスコープの管理者として扱う。
     */
    @org.junit.jupiter.api.BeforeEach
    void 作者はスコープ管理者() {
        org.mockito.Mockito.lenient().when(accessControlService.hasAdminOrPermissionInScope(
                org.mockito.ArgumentMatchers.eq(USER_ID), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.eq("MANAGE_CONTENT")))
                .thenReturn(true);
    }

    private static final Long TEAM_ID = 1L;
    private static final Long ORG_ID = 2L;
    private static final Long USER_ID = 100L;
    private static final Long POST_ID = 10L;

    /**
     * 共有（sharePost）の土台となる個人記事。個人用の共有経路は個人記事専用（CMP-261202-1740）。
     */
    private BlogPostEntity createPostEntity(PostStatus status) {
        return BlogPostEntity.builder()
                .userId(USER_ID)
                .authorId(USER_ID)
                .title("テスト記事")
                .slug("test-article")
                .body("テスト本文")
                .postType(PostType.BLOG)
                .visibility(Visibility.MEMBERS_ONLY)
                .priority(PostPriority.NORMAL)
                .status(status)
                .readingTimeMinutes((short) 1)
                .build();
    }

    /**
     * チーム記事。共有の取消・プレビュートークン（スコープ ADMIN の書込可否を見る経路）の土台。
     */
    private BlogPostEntity createTeamPostEntity(PostStatus status) {
        return BlogPostEntity.builder()
                .teamId(TEAM_ID)
                .authorId(USER_ID)
                .title("テスト記事")
                .slug("test-article")
                .body("テスト本文")
                .postType(PostType.BLOG)
                .visibility(Visibility.MEMBERS_ONLY)
                .priority(PostPriority.NORMAL)
                .status(status)
                .readingTimeMinutes((short) 1)
                .build();
    }

    private BlogPostResponse createPostResponse() {
        return BlogPostResponse.builder()
                .stats(new BlogPostResponse.BlogPostStatisticsDto(null, null, false, 0))
                .build();
    }

    @Nested
    @DisplayName("sharePost")
    class SharePost {

        @Test
        @DisplayName("異常系: ソーシャルプロフィール記事の共有でCMS_012例外")
        void 共有_ソーシャルプロフィール_例外() {
            BlogPostEntity entity = BlogPostEntity.builder()
                    .userId(USER_ID)
                    .authorId(USER_ID)
                    .title("テスト記事")
                    .slug("test")
                    .body("本文")
                    .socialProfileId(5L)
                    .postType(PostType.BLOG)
                    .visibility(Visibility.MEMBERS_ONLY)
                    .status(PostStatus.PUBLISHED)
                    .readingTimeMinutes((short) 1)
                    .build();
            given(postRepository.findById(POST_ID)).willReturn(Optional.of(entity));
            SharePostRequest request = new SharePostRequest(2L, null);

            assertThatThrownBy(() -> service.sharePost(POST_ID, USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("CMS_012"));
        }

        @Test
        @DisplayName("異常系: チームスコープで重複共有でCMS_013例外")
        void 共有_チーム重複_例外() {
            BlogPostEntity entity = createPostEntity(PostStatus.PUBLISHED);
            given(postRepository.findById(POST_ID)).willReturn(Optional.of(entity));
            SharePostRequest request = new SharePostRequest(2L, null);
            given(shareRepository.findByBlogPostIdAndTeamId(POST_ID, 2L))
                    .willReturn(Optional.of(BlogPostShareEntity.builder().build()));

            assertThatThrownBy(() -> service.sharePost(POST_ID, USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("CMS_013"));
        }

        @Test
        @DisplayName("正常系: 組織スコープで記事が共有される")
        void 共有_組織スコープ_正常() {
            BlogPostEntity entity = createPostEntity(PostStatus.PUBLISHED);
            given(postRepository.findById(POST_ID)).willReturn(Optional.of(entity));
            given(shareRepository.findByBlogPostIdAndOrganizationId(POST_ID, ORG_ID))
                    .willReturn(Optional.empty());
            BlogPostShareEntity share = BlogPostShareEntity.builder()
                    .blogPostId(POST_ID).organizationId(ORG_ID).sharedBy(USER_ID).build();
            given(shareRepository.save(any())).willReturn(share);

            SharePostRequest request = new SharePostRequest(null, ORG_ID);
            SharePostResponse result = service.sharePost(POST_ID, USER_ID, request);

            assertThat(result).isNotNull();
        }

        @Test
        @DisplayName("異常系(認可根治Wave3-B7): 閲覧できる個人記事の非所有者による共有は403(COMMON_002・IDOR対策)")
        void 共有_非所有者_例外() {
            // entity.userId/authorId=USER_ID（個人ブログ・team/org無し）。actor=999L は非所有者。
            BlogPostEntity entity = BlogPostEntity.builder()
                    .userId(USER_ID).authorId(USER_ID)
                    .title("個人記事").slug("s").body("b")
                    .postType(PostType.BLOG).visibility(Visibility.MEMBERS_ONLY)
                    .priority(PostPriority.NORMAL).status(PostStatus.PUBLISHED)
                    .readingTimeMinutes((short) 1).build();
            given(postRepository.findById(POST_ID)).willReturn(Optional.of(entity));
            org.mockito.BDDMockito.given(contentVisibilityChecker.canView(
                    org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(999L))).willReturn(true);
            SharePostRequest request = new SharePostRequest(2L, null);

            assertThatThrownBy(() -> service.sharePost(POST_ID, 999L, request))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("COMMON_002"));
            verify(shareRepository, org.mockito.Mockito.never()).save(any());
        }

        @Test
        @DisplayName("異常系: 組織スコープで重複共有でCMS_013例外")
        void 共有_組織重複_例外() {
            BlogPostEntity entity = createPostEntity(PostStatus.PUBLISHED);
            given(postRepository.findById(POST_ID)).willReturn(Optional.of(entity));
            given(shareRepository.findByBlogPostIdAndOrganizationId(POST_ID, ORG_ID))
                    .willReturn(Optional.of(BlogPostShareEntity.builder().build()));

            SharePostRequest request = new SharePostRequest(null, ORG_ID);

            assertThatThrownBy(() -> service.sharePost(POST_ID, USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("CMS_013"));
        }

        @Test
        @DisplayName("異常系(CMP-261202-1740): チーム記事は作者でも不存在と同一の404(CMS_001)。書込の門より前に落ち、save されない")
        void 共有_チーム記事は404() {
            BlogPostEntity entity = createTeamPostEntity(PostStatus.PUBLISHED);
            given(postRepository.findById(POST_ID)).willReturn(Optional.of(entity));

            assertThatThrownBy(() -> service.sharePost(POST_ID, USER_ID, new SharePostRequest(TEAM_ID, null)))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CmsErrorCode.POST_NOT_FOUND));
            verify(shareRepository, org.mockito.Mockito.never()).save(any());
            org.mockito.Mockito.verifyNoInteractions(accessControlService, contentVisibilityChecker);
        }

        @Test
        @DisplayName("異常系(CMP-261202-1740): 組織記事は作者でも不存在と同一の404(CMS_001)。書込の門より前に落ち、save されない")
        void 共有_組織記事は404() {
            BlogPostEntity entity = createTeamPostEntity(PostStatus.PUBLISHED).toBuilder()
                    .teamId(null).organizationId(ORG_ID).build();
            given(postRepository.findById(POST_ID)).willReturn(Optional.of(entity));

            assertThatThrownBy(() -> service.sharePost(POST_ID, USER_ID, new SharePostRequest(null, ORG_ID)))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CmsErrorCode.POST_NOT_FOUND));
            verify(shareRepository, org.mockito.Mockito.never()).save(any());
            org.mockito.Mockito.verifyNoInteractions(accessControlService, contentVisibilityChecker);
        }

        @Test
        @DisplayName("異常系(CMP-261202-1740): 不存在の記事も同じ 404(CMS_001)")
        void 共有_不存在は404() {
            given(postRepository.findById(POST_ID)).willReturn(Optional.empty());

            assertThatThrownBy(() -> service.sharePost(POST_ID, USER_ID, new SharePostRequest(TEAM_ID, null)))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CmsErrorCode.POST_NOT_FOUND));
            verify(shareRepository, org.mockito.Mockito.never()).save(any());
            org.mockito.Mockito.verifyNoInteractions(accessControlService, contentVisibilityChecker);
        }
    }

    @Nested
    @DisplayName("revokeShare")
    class RevokeShare {

        @Test
        @DisplayName("異常系: 共有不在でCMS_019例外")
        void 共有取消_不在_例外() {
            BlogPostEntity entity = createTeamPostEntity(PostStatus.PUBLISHED);
            given(postRepository.findById(POST_ID)).willReturn(Optional.of(entity));
            given(shareRepository.findById(99L)).willReturn(Optional.empty());

            assertThatThrownBy(() -> service.revokeShare(POST_ID, 99L, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("CMS_019"));
        }

        @Test
        @DisplayName("異常系: 共有の記事IDが不一致でCMS_019例外（BOLA存在秘匿）")
        void 共有取消_記事ID不一致_例外() {
            BlogPostEntity entity = createTeamPostEntity(PostStatus.PUBLISHED);
            given(postRepository.findById(POST_ID)).willReturn(Optional.of(entity));
            // share.blogPostId = 99 ≠ POST_ID = 10
            BlogPostShareEntity share = BlogPostShareEntity.builder()
                    .blogPostId(99L).teamId(1L).sharedBy(USER_ID).build();
            given(shareRepository.findById(5L)).willReturn(Optional.of(share));

            assertThatThrownBy(() -> service.revokeShare(POST_ID, 5L, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("CMS_019"));
        }

        @Test
        @DisplayName("正常系: 共有が取り消される")
        void 共有取消_正常_削除実行() {
            BlogPostEntity entity = createTeamPostEntity(PostStatus.PUBLISHED);
            given(postRepository.findById(POST_ID)).willReturn(Optional.of(entity));
            BlogPostShareEntity share = BlogPostShareEntity.builder()
                    .blogPostId(POST_ID).teamId(1L).sharedBy(USER_ID).build();
            given(shareRepository.findById(5L)).willReturn(Optional.of(share));

            service.revokeShare(POST_ID, 5L, USER_ID);

            verify(shareRepository).delete(share);
        }

        @Test
        @DisplayName("異常系(認可根治Wave3-B7): 閲覧できる記事の非所有者かつ非ADMINによる共有取消は403(COMMON_002)")
        void 共有取消_非所有者非ADMIN_例外() {
            // entity.authorId=USER_ID, teamId=TEAM_ID。非所有者・非ADMINなので拒否。
            BlogPostEntity entity = createTeamPostEntity(PostStatus.PUBLISHED);
            given(postRepository.findById(POST_ID)).willReturn(Optional.of(entity));
            Long otherUserId = 999L;
            given(accessControlService.hasAdminOrPermissionInScope(otherUserId, TEAM_ID, "TEAM", "MANAGE_CONTENT")).willReturn(false);
            org.mockito.BDDMockito.given(contentVisibilityChecker.canView(
                    org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(otherUserId))).willReturn(true);

            assertThatThrownBy(() -> service.revokeShare(POST_ID, 5L, otherUserId))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("COMMON_002"));
            verify(shareRepository, org.mockito.Mockito.never()).findById(any());
        }

        @Test
        @DisplayName("異常系(CMP-261125-2033): 閲覧できない記事の共有取消は shareId を引かず不存在と同一の404(CMS_001)")
        void 共有取消_閲覧不可は404() {
            BlogPostEntity entity = createTeamPostEntity(PostStatus.DRAFT);
            given(postRepository.findById(POST_ID)).willReturn(Optional.of(entity));
            Long otherUserId = 999L;
            given(accessControlService.hasAdminOrPermissionInScope(otherUserId, TEAM_ID, "TEAM", "MANAGE_CONTENT")).willReturn(false);
            // 閲覧判定（canView）は既定で false＝閲覧不可。

            assertThatThrownBy(() -> service.revokeShare(POST_ID, 5L, otherUserId))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("CMS_001"));
            verify(shareRepository, org.mockito.Mockito.never()).findById(any());
        }
    }

    @Nested
    @DisplayName("issuePreviewToken")
    class IssuePreviewToken {

        @Test
        @DisplayName("異常系: 公開済み記事でCMS_010例外")
        void プレビュートークン_公開済み_例外() {
            BlogPostEntity entity = createTeamPostEntity(PostStatus.PUBLISHED);
            given(postRepository.findById(POST_ID)).willReturn(Optional.of(entity));

            assertThatThrownBy(() -> service.issuePreviewToken(POST_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("CMS_010"));
        }

        @org.junit.jupiter.params.ParameterizedTest
        @org.junit.jupiter.params.provider.EnumSource(value = PostStatus.class,
                names = {"ARCHIVED", "REJECTED", "PENDING_SELF_REVIEW"})
        @DisplayName("異常系: 閲覧できない状態の記事はCMS_029例外")
        void プレビュートークン_閲覧不可の状態_例外(PostStatus status) {
            BlogPostEntity entity = createPostEntity(status);
            given(postRepository.findById(POST_ID)).willReturn(Optional.of(entity));

            assertThatThrownBy(() -> service.issuePreviewToken(POST_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("CMS_029"));
        }

        @Test
        @DisplayName("正常系: ドラフト記事にプレビュートークンが発行される")
        void プレビュートークン_ドラフト_正常発行() {
            BlogPostEntity entity = createTeamPostEntity(PostStatus.DRAFT);
            given(postRepository.findById(POST_ID)).willReturn(Optional.of(entity));
            given(postRepository.save(entity)).willReturn(entity);

            com.mannschaft.app.cms.dto.BlogPreviewTokenResponse result = service.issuePreviewToken(POST_ID, USER_ID);

            assertThat(result.previewToken()).matches("^[A-Za-z0-9_-]{43}$");
            // 保存されるのはハッシュだけ。平文は応答の1回だけ。
            assertThat(entity.getPreviewTokenHash()).isEqualTo(secretTokenVault.hash(result.previewToken()));
            assertThat(entity.getPreviewTokenHash()).isNotEqualTo(result.previewToken());
            assertThat(entity.getPreviewTokenExpiresAt()).isNotNull();
            assertThat(result.toString()).doesNotContain(result.previewToken());
        }

        @Test
        @DisplayName("異常系(認可根治Wave3-B7): 閲覧できる記事の非所有者かつ非ADMINによるプレビュートークン発行は403(COMMON_002)")
        void プレビュートークン発行_非所有者非ADMIN_例外() {
            BlogPostEntity entity = createTeamPostEntity(PostStatus.DRAFT);
            given(postRepository.findById(POST_ID)).willReturn(Optional.of(entity));
            Long otherUserId = 999L;
            given(accessControlService.hasAdminOrPermissionInScope(otherUserId, TEAM_ID, "TEAM", "MANAGE_CONTENT")).willReturn(false);
            org.mockito.BDDMockito.given(contentVisibilityChecker.canView(
                    org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(otherUserId))).willReturn(true);

            assertThatThrownBy(() -> service.issuePreviewToken(POST_ID, otherUserId))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("COMMON_002"));
        }
    }

    @Nested
    @DisplayName("revokePreviewToken")
    class RevokePreviewToken {

        @Test
        @DisplayName("正常系: プレビュートークンが無効化される")
        void プレビュートークン無効化_正常() {
            BlogPostEntity entity = createTeamPostEntity(PostStatus.DRAFT);
            given(postRepository.findById(POST_ID)).willReturn(Optional.of(entity));

            entity.issuePreviewToken("h".repeat(64), java.time.LocalDateTime.now().plusHours(1));

            service.revokePreviewToken(POST_ID, USER_ID);

            verify(postRepository).save(entity);
            assertThat(entity.getPreviewTokenHash()).isNull();
            assertThat(entity.getPreviewTokenExpiresAt()).isNull();
        }
    }
}
