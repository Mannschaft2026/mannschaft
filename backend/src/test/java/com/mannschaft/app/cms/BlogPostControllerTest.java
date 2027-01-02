package com.mannschaft.app.cms;

import com.mannschaft.app.cms.controller.BlogPostController;
import com.mannschaft.app.cms.dto.AutoSaveRequest;
import com.mannschaft.app.cms.dto.BlogPostResponse;
import com.mannschaft.app.cms.dto.BulkActionRequest;
import com.mannschaft.app.cms.dto.BulkActionResponse;
import com.mannschaft.app.cms.dto.CreateBlogPostRequest;
import com.mannschaft.app.cms.dto.PublishRequest;
import com.mannschaft.app.cms.dto.UpdateBlogPostRequest;
import com.mannschaft.app.cms.dto.BlogReactionResponse;
import com.mannschaft.app.cms.service.BlogFeedService;
import com.mannschaft.app.cms.service.BlogPostScopeSlugResolver;
import com.mannschaft.app.cms.service.BlogPostService;
import com.mannschaft.app.cms.service.BlogPostDirectWriteFacade;
import com.mannschaft.app.cms.service.BlogReactionService;
import com.mannschaft.app.cms.service.BlogScopeAccessGuard;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.PagedResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;

/**
 * {@link BlogPostController} の単体テスト。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("BlogPostController 単体テスト")
class BlogPostControllerTest {

    @Mock
    private BlogPostService postService;

    @Mock
    private BlogPostDirectWriteFacade postWrites;

    @Mock
    private com.mannschaft.app.cms.service.BlogRanchNativeOperationFacade ranchNative;

    @Mock
    private BlogScopeAccessGuard scopeAccessGuard;

    @Mock
    private BlogFeedService feedService;

    @Mock
    private BlogReactionService reactionService;

    /** スコープ slug の付与はこの単体テストの関心外のため、入力をそのまま返す（付与自体は BlogPostScopeSlugResolverTest・BlogPostScopeSlugIT）。 */
    @Mock
    private BlogPostScopeSlugResolver scopeSlugResolver;

    @Mock
    private com.mannschaft.app.cms.service.BlogPostEditSourceService editSourceService;

    /** 複製の入口（名義の検証つき。CMP-261206-2114）。 */
    @Mock
    private com.mannschaft.app.cms.service.BlogPostDuplicateService duplicateService;

    /** 版の履歴の退会者 ID 秘匿（CMP-261218-1621 PR3）。 */
    @Mock
    private com.mannschaft.app.cms.service.BlogWithdrawnUserIdMasker withdrawnUserIdMasker;

    @InjectMocks
    private BlogPostController controller;

    private static final Long USER_ID = 1L;
    private static final Long TEAM_ID = 10L;
    private static final Long ORG_ID = 20L;
    private static final Long POST_ID = 100L;
    /** GET /posts の teamId / organizationId クエリパラメータ（String型） */
    private static final String TEAM_ID_STR = TEAM_ID.toString();
    private static final String ORG_ID_STR = ORG_ID.toString();

    @BeforeEach
    void setUp() {
        lenient().when(scopeSlugResolver.attach(any())).thenAnswer(inv -> inv.getArgument(0));
        lenient().when(scopeSlugResolver.attachAll(any())).thenAnswer(inv -> inv.getArgument(0));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(USER_ID.toString(), null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private BlogPostResponse mockResponse() {
        return BlogPostResponse.builder()
                .id(POST_ID)
                .scope(new BlogPostResponse.BlogPostScopeDto(TEAM_ID, null, null, USER_ID))
                .content(new BlogPostResponse.BlogPostContentDto("テスト記事", "test-post", "本文", null, null))
                .meta(new BlogPostResponse.BlogPostMetaDto("BLOG", "MEMBERS_ONLY", "NORMAL", "DRAFT", false, false, true))
                .stats(new BlogPostResponse.BlogPostStatisticsDto(0, (short) 1, false, 0))
                .audit(new BlogPostResponse.BlogPostAuditDto(null, 1, null, null))
                .tags(List.of())
                .build();
    }

    // ========================================
    // getEditSource（CMP-261202-1046）
    // ========================================

    @Test
    @DisplayName("edit-source: 認証ユーザーIDで編集用サービスへ委譲し、応答を返す")
    void getEditSource_委譲() {
        BlogPostResponse res = mockResponse();
        org.mockito.Mockito.when(editSourceService.getEditablePostById(POST_ID, USER_ID)).thenReturn(res);

        var result = controller.getEditSource(POST_ID);

        org.assertj.core.api.Assertions.assertThat(result.getStatusCode().value()).isEqualTo(200);
        org.assertj.core.api.Assertions.assertThat(result.getBody().getData()).isSameAs(res);
    }

    // ========================================
    // listPosts
    // ========================================

    @Nested
    @DisplayName("listPosts")
    class ListPosts {

        @Test
        @DisplayName("正常系: teamIdで記事一覧が返却される")
        void チームID指定_記事一覧_正常() {
            Page<BlogPostResponse> page = new PageImpl<>(List.of(mockResponse()));
            given(scopeAccessGuard.resolveVisibleTeam(eq(TEAM_ID_STR), any())).willReturn(TEAM_ID);
            given(scopeAccessGuard.isScopeManager(eq(USER_ID), eq(true), eq(TEAM_ID))).willReturn(true);
            given(postService.listByTeam(eq(TEAM_ID_STR), any(), eq(true))).willReturn(page);

            ResponseEntity<PagedResponse<BlogPostResponse>> result =
                    controller.listPosts(TEAM_ID_STR, null, null, null, null, null, null, null, 0, 20);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(result.getBody()).isNotNull();
            assertThat(result.getBody().getData()).hasSize(1);
            org.mockito.Mockito.verify(scopeAccessGuard).isScopeManager(USER_ID, true, TEAM_ID);
            org.mockito.Mockito.verify(postService).listByTeam(eq(TEAM_ID_STR), any(), eq(true));
        }

        @Test
        @DisplayName("正常系: organizationIdで記事一覧が返却される")
        void 組織ID指定_記事一覧_正常() {
            Page<BlogPostResponse> page = new PageImpl<>(List.of(mockResponse()));
            given(scopeAccessGuard.resolveVisibleOrganization(eq(ORG_ID_STR), any())).willReturn(ORG_ID);
            given(scopeAccessGuard.isScopeManager(eq(USER_ID), eq(false), eq(ORG_ID))).willReturn(true);
            given(postService.listByOrganization(eq(ORG_ID_STR), any(), eq(true))).willReturn(page);

            ResponseEntity<PagedResponse<BlogPostResponse>> result =
                    controller.listPosts(null, ORG_ID_STR, null, null, null, null, null, null, 0, 20);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
            org.mockito.Mockito.verify(scopeAccessGuard).isScopeManager(USER_ID, false, ORG_ID);
            org.mockito.Mockito.verify(postService).listByOrganization(eq(ORG_ID_STR), any(), eq(true));
        }

        @Test
        @DisplayName("正常系: UUID文字列のteamIdで記事一覧が返却される")
        void チームUUID指定_記事一覧_正常() {
            String teamUuid = "01961234-5678-7000-9abc-def012345678";
            Page<BlogPostResponse> page = new PageImpl<>(List.of(mockResponse()));
            // slug 等の識別子は門が内部IDへ解決し、Service には解決済みIDだけが渡る
            given(scopeAccessGuard.resolveVisibleTeam(eq(teamUuid), any())).willReturn(TEAM_ID);
            given(scopeAccessGuard.isScopeManager(eq(USER_ID), eq(true), eq(TEAM_ID))).willReturn(true);
            given(postService.listByTeam(eq(TEAM_ID_STR), any(), eq(true))).willReturn(page);

            ResponseEntity<PagedResponse<BlogPostResponse>> result =
                    controller.listPosts(teamUuid, null, null, null, null, null, null, null, 0, 20);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
            org.mockito.Mockito.verify(scopeAccessGuard).isScopeManager(USER_ID, true, TEAM_ID);
            org.mockito.Mockito.verify(postService).listByTeam(eq(TEAM_ID_STR), any(), eq(true));
        }
    }

    // ========================================
    // getPostBySlug
    // ========================================

    @Nested
    @DisplayName("getPostBySlug")
    class GetPostBySlug {

        @Test
        @DisplayName("正常系: slug取得")
        void slug取得_プレビューなし_正常() {
            given(scopeAccessGuard.resolveVisibleScopeForDetail(eq(TEAM_ID_STR), eq(null), any()))
                    .willReturn(new BlogScopeAccessGuard.ResolvedScope(TEAM_ID, null));
            // userId 未指定は個人記事経路を使わない（null）。Long の既定値 0 を渡させない
            given(scopeAccessGuard.parsePersonalUserId(null)).willReturn(null);
            given(postService.getBySlug(TEAM_ID, null, null, "my-post")).willReturn(mockResponse());
            given(reactionService.getReactionStatus(eq(POST_ID), any()))
                    .willReturn(new BlogReactionResponse(POST_ID, false, 0));

            ResponseEntity<ApiResponse<BlogPostResponse>> result =
                    controller.getPostBySlug("my-post", TEAM_ID.toString(), null, null);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(result.getBody().getData().getContent().title()).isEqualTo("テスト記事");
        }
    }

    // ========================================
    // createPost
    // ========================================

    @Nested
    @DisplayName("createPost")
    class CreatePost {

        @Test
        @DisplayName("正常系: 記事が作成される (201)")
        void 記事作成_正常_201() {
            CreateBlogPostRequest request = new CreateBlogPostRequest(
                    TEAM_ID_STR, null, null, "新記事", null, "本文",
                    null, null, null, null, null, null, null, null, null, null, null);
            given(postWrites.createPost(eq(USER_ID), any())).willReturn(mockResponse());

            ResponseEntity<ApiResponse<BlogPostResponse>> result = controller.createPost(request);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        }
    }

    // ========================================
    // updatePost
    // ========================================

    @Nested
    @DisplayName("updatePost")
    class UpdatePost {

        @Test
        @DisplayName("正常系: 記事が更新される")
        void 記事更新_正常() {
            UpdateBlogPostRequest request = new UpdateBlogPostRequest(
                    "更新タイトル", null, "更新本文", null, null, null, null, null, null, null, null, null, 1);
            given(postWrites.updatePost(eq(POST_ID), eq(USER_ID), any())).willReturn(mockResponse());

            ResponseEntity<ApiResponse<BlogPostResponse>> result = controller.updatePost(POST_ID, request);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        }
    }

    // ========================================
    // deletePost
    // ========================================

    @Nested
    @DisplayName("deletePost")
    class DeletePost {

        @Test
        @DisplayName("正常系: 記事が削除される (204)")
        void 記事削除_正常_204() {
            ResponseEntity<Void> result = controller.deletePost(POST_ID);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
            verify(postWrites).deletePost(POST_ID, USER_ID);
        }
    }

    // ========================================
    // changeStatus
    // ========================================

    @Nested
    @DisplayName("changeStatus")
    class ChangeStatus {

        @Test
        @DisplayName("正常系: ステータス変更される")
        void ステータス変更_正常() {
            PublishRequest request = new PublishRequest("PUBLISHED", null, null);
            given(postService.changeStatus(eq(POST_ID), eq(USER_ID), any())).willReturn(mockResponse());

            ResponseEntity<ApiResponse<BlogPostResponse>> result = controller.changeStatus(POST_ID, request, new org.springframework.mock.web.MockHttpServletRequest());

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        }
    }

    // ========================================
    // autoSave
    // ========================================

    @Nested
    @DisplayName("autoSave")
    class AutoSave {

        @Test
        @DisplayName("正常系: 自動保存される")
        void 自動保存_正常() {
            AutoSaveRequest request = new AutoSaveRequest("新タイトル", "新本文", null, 1);
            given(postService.autoSave(eq(POST_ID), eq(USER_ID), any())).willReturn(mockResponse());

            ResponseEntity<ApiResponse<BlogPostResponse>> result = controller.autoSave(POST_ID, request);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        }
    }

    // ========================================
    // bulkAction
    // ========================================

    @Nested
    @DisplayName("bulkAction")
    class BulkActionTest {

        @Test
        @DisplayName("正常系: 一括操作が実行される")
        void 一括操作_正常() {
            BulkActionRequest request = new BulkActionRequest(List.of(1L, 2L), "DELETE");
            BulkActionResponse response = new BulkActionResponse(2, List.of(), "DELETE");
            given(postService.bulkAction(any(), eq(USER_ID))).willReturn(response);

            ResponseEntity<ApiResponse<BulkActionResponse>> result = controller.bulkAction(request);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(result.getBody().getData().getProcessedCount()).isEqualTo(2);
        }
    }

    // ========================================
    // getFeed
    // ========================================

    @Nested
    @DisplayName("getFeed")
    class GetFeed {

        @Test
        @DisplayName("正常系: RSSフィードが取得される")
        void RSSフィード取得_正常() {
            given(postService.listPublicPostsForFeed(TEAM_ID, null)).willReturn(List.of());
            given(feedService.generateFeedXml(any(), eq("rss"), eq(TEAM_ID), eq(null)))
                    .willReturn("<rss>...</rss>");

            ResponseEntity<String> result = controller.getFeed(TEAM_ID, null, "rss");

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(result.getHeaders().getFirst("Content-Type"))
                    .contains("application/rss+xml");
        }

        @Test
        @DisplayName("正常系: Atomフィードが取得される")
        void Atomフィード取得_正常() {
            given(postService.listPublicPostsForFeed(null, ORG_ID)).willReturn(List.of());
            given(feedService.generateFeedXml(any(), eq("atom"), eq(null), eq(ORG_ID)))
                    .willReturn("<feed>...</feed>");

            ResponseEntity<String> result = controller.getFeed(null, ORG_ID, "atom");

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(result.getHeaders().getFirst("Content-Type"))
                    .contains("application/atom+xml");
        }
    }

    // ========================================
    // duplicatePost
    // ========================================

    @Nested
    @DisplayName("duplicatePost")
    class DuplicatePost {

        @Test
        @DisplayName("正常系: 記事が複製される (201)")
        void 記事複製_正常_201() {
            given(duplicateService.duplicate(eq(POST_ID), eq(USER_ID))).willReturn(mockResponse());

            ResponseEntity<ApiResponse<BlogPostResponse>> result = controller.duplicatePost(POST_ID);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        }
    }

    // ========================================
    // listRevisions
    // ========================================

    @Nested
    @DisplayName("listRevisions")
    class ListRevisions {

        @Test
        @DisplayName("正常系: リビジョン一覧が返却される")
        void リビジョン一覧_正常() {
            given(postService.listRevisions(POST_ID)).willReturn(List.of());

            ResponseEntity<ApiResponse<List<com.mannschaft.app.cms.dto.RevisionResponse>>> result =
                    controller.listRevisions(POST_ID);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        }
    }

    // ========================================
    // restoreRevision
    // ========================================

    @Nested
    @DisplayName("restoreRevision")
    class RestoreRevision {

        @Test
        @DisplayName("正常系: リビジョンが復元される")
        void リビジョン復元_正常() {
            given(postService.restoreRevision(eq(POST_ID), eq(5L), eq(USER_ID))).willReturn(mockResponse());

            ResponseEntity<ApiResponse<BlogPostResponse>> result = controller.restoreRevision(POST_ID, 5L);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        }
    }

    // ========================================
    // issuePreviewToken / revokePreviewToken
    // ========================================

    @Nested
    @DisplayName("issuePreviewToken")
    class IssuePreviewToken {

        @Test
        @DisplayName("正常系: プレビュートークンが発行される")
        void プレビュートークン発行_正常() {
            com.mannschaft.app.cms.dto.BlogPreviewTokenResponse issued = new com.mannschaft.app.cms.dto.BlogPreviewTokenResponse(
                    POST_ID, "tok", "https://example.com/blog/preview/tok", java.time.OffsetDateTime.now(), 4);
            given(postService.issuePreviewToken(POST_ID, USER_ID)).willReturn(issued);

            ResponseEntity<ApiResponse<com.mannschaft.app.cms.dto.BlogPreviewTokenResponse>> result =
                    controller.issuePreviewToken(POST_ID);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(result.getBody().getData().previewToken()).isEqualTo("tok");
            assertThat(result.getBody().getData().version()).isEqualTo(4);
            // 平文を含む応答はキャッシュさせない
            assertThat(result.getHeaders().getCacheControl()).contains("no-store");
        }
    }

    @Nested
    @DisplayName("revokePreviewToken")
    class RevokePreviewToken {

        @Test
        @DisplayName("正常系: プレビュートークンが無効化され、加算後の version を返す (200)")
        void プレビュートークン無効化_正常_200() {
            com.mannschaft.app.cms.dto.BlogPreviewTokenRevokeResponse revoked =
                    new com.mannschaft.app.cms.dto.BlogPreviewTokenRevokeResponse(POST_ID, 5);
            given(postService.revokePreviewToken(POST_ID, USER_ID)).willReturn(revoked);

            ResponseEntity<ApiResponse<com.mannschaft.app.cms.dto.BlogPreviewTokenRevokeResponse>> result = controller.revokePreviewToken(POST_ID);

            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(result.getBody().getData()).isEqualTo(revoked);
            verify(postService).revokePreviewToken(POST_ID, USER_ID);
        }
    }
}
