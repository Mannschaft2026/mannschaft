package com.mannschaft.app.cms;

import com.mannschaft.app.cms.dto.BlogPostResponse;
import com.mannschaft.app.cms.dto.RevisionResponse;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.entity.BlogPostRevisionEntity;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.cms.repository.BlogPostRevisionRepository;
import com.mannschaft.app.cms.service.BlogPostRevisionService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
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
 * {@link BlogPostRevisionService} の単体テスト。
 *
 * <p>リファクタリング第10弾で BlogPostService から分離したリビジョン管理処理を検証する。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("BlogPostRevisionService 単体テスト")
class BlogPostRevisionServiceTest {

    @Mock
    private BlogPostRepository postRepository;
    @Mock
    private BlogPostRevisionRepository revisionRepository;
    @Mock
    private CmsMapper cmsMapper;
    @Mock
    private AccessControlService accessControlService;
    @Mock
    private ContentVisibilityChecker contentVisibilityChecker;

    @InjectMocks
    private BlogPostRevisionService service;


    /**
     * CMP-261207-0832: チーム・組織の記事を直接書けるのはスコープ管理者（ADMIN、MANAGE_CONTENT の DEPUTY_ADMIN）だけ
     * （作者本人であることでは通さない）。既定では作者 {@code USER_ID} をそのスコープの管理者として扱う。
     */
    @org.junit.jupiter.api.BeforeEach
    void 作者はスコープ管理者() {
        org.mockito.Mockito.lenient().when(accessControlService.hasAdminOrDelegatedPermissionInScope(
                org.mockito.ArgumentMatchers.eq(USER_ID), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.eq("MANAGE_CONTENT")))
                .thenReturn(true);
    }

    private static final Long TEAM_ID = 1L;
    private static final Long USER_ID = 100L;
    private static final Long POST_ID = 10L;

    private BlogPostEntity createPostEntity(PostStatus status) {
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
    @DisplayName("listRevisions")
    class ListRevisions {

        @Test
        @DisplayName("正常系: リビジョン一覧が返却される")
        void リビジョン一覧_正常_返却() {
            BlogPostEntity entity = createPostEntity(PostStatus.PUBLISHED);
            given(postRepository.findById(POST_ID)).willReturn(Optional.of(entity));
            given(revisionRepository.findByBlogPostIdOrderByCreatedAtDesc(POST_ID)).willReturn(List.of());
            given(cmsMapper.toRevisionResponseList(any())).willReturn(List.of());

            List<RevisionResponse> result = service.listRevisions(POST_ID);

            assertThat(result).isEmpty();
        }

        @Test
        @DisplayName("異常系: 記事不在でCMS_001例外")
        void 記事不在_例外() {
            given(postRepository.findById(POST_ID)).willReturn(Optional.empty());

            assertThatThrownBy(() -> service.listRevisions(POST_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("CMS_001"));
        }
    }

    @Nested
    @DisplayName("restoreRevision")
    class RestoreRevision {

        @Test
        @DisplayName("異常系: リビジョン不在でCMS_004例外")
        void 復元_リビジョン不在_例外() {
            BlogPostEntity entity = createPostEntity(PostStatus.PUBLISHED);
            given(postRepository.findForPublicationUpdate(POST_ID)).willReturn(Optional.of(entity));
            given(revisionRepository.findById(99L)).willReturn(Optional.empty());

            assertThatThrownBy(() -> service.restoreRevision(POST_ID, 99L, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("CMS_004"));
        }

        @Test
        @DisplayName("正常系: リビジョンから題名・本文が復元され、PUBLISHED のまま（CMP-261206-2116）")
        void 復元_正常_公開のまま() {
            java.time.LocalDateTime publishedAt = java.time.LocalDateTime.of(2026, 11, 1, 9, 30);
            java.time.Instant firstPublishedAt = java.time.Instant.parse("2026-11-01T00:30:00Z");
            BlogPostEntity entity = BlogPostEntity.builder()
                    .teamId(TEAM_ID).authorId(USER_ID).title("テスト記事").slug("test-article").body("テスト本文")
                    .postType(PostType.BLOG).visibility(Visibility.MEMBERS_ONLY).priority(PostPriority.NORMAL)
                    .status(PostStatus.PUBLISHED).publishedAt(publishedAt).firstPublishedAt(firstPublishedAt)
                    .readingTimeMinutes((short) 1).build();
            given(postRepository.findForPublicationUpdate(POST_ID)).willReturn(Optional.of(entity));
            BlogPostRevisionEntity revision = BlogPostRevisionEntity.builder()
                    .blogPostId(POST_ID).revisionNumber(2).title("旧タイトル").body("旧本文").editorId(USER_ID).build();
            given(revisionRepository.findById(5L)).willReturn(Optional.of(revision));
            given(revisionRepository.findMaxRevisionNumberByBlogPostId(any())).willReturn(Optional.of(1));
            given(postRepository.save(entity)).willReturn(entity);
            given(cmsMapper.toBlogPostResponse(entity)).willReturn(createPostResponse());

            BlogPostResponse result = service.restoreRevision(POST_ID, 5L, USER_ID);

            assertThat(result).isNotNull();
            assertThat(entity.getStatus()).isEqualTo(PostStatus.PUBLISHED);
            assertThat(entity.getTitle()).isEqualTo("旧タイトル");
            assertThat(entity.getBody()).isEqualTo("旧本文");
            assertThat(entity.getPublishedAt()).isEqualTo(publishedAt);
            assertThat(entity.getFirstPublishedAt()).isEqualTo(firstPublishedAt);
            // flush して応答の audit.version を加算後の値にする（保存の後に flush）
            org.mockito.InOrder flushOrder = org.mockito.Mockito.inOrder(postRepository);
            flushOrder.verify(postRepository).save(entity);
            flushOrder.verify(postRepository).flush();
            // 復元前に現状をリビジョン保存する
            verify(revisionRepository).saveAndFlush(any(BlogPostRevisionEntity.class));
            // 記事行は FOR UPDATE（findForPublicationUpdate）で最初に読み、採番より前にロックする。非ロック読みは使わない
            org.mockito.InOrder lockOrder = org.mockito.Mockito.inOrder(postRepository, revisionRepository);
            lockOrder.verify(postRepository).findForPublicationUpdate(POST_ID);
            lockOrder.verify(revisionRepository).findMaxRevisionNumberByBlogPostId(any());
            verify(postRepository, never()).findById(any());
        }

        @Test
        @DisplayName("異常系(認可根治Wave3-B7・BOLA): リビジョンが他postID配下でCMS_004例外（存在秘匿）")
        void 復元_他post配下のリビジョン_例外() {
            BlogPostEntity entity = createPostEntity(PostStatus.PUBLISHED);
            given(postRepository.findForPublicationUpdate(POST_ID)).willReturn(Optional.of(entity));
            // revision.blogPostId=999（POST_ID=10 とは別記事）＝越境アクセス
            BlogPostRevisionEntity otherPostRevision = BlogPostRevisionEntity.builder()
                    .blogPostId(999L).revisionNumber(1).title("他post").body("他post本文").editorId(USER_ID).build();
            given(revisionRepository.findById(77L)).willReturn(Optional.of(otherPostRevision));

            assertThatThrownBy(() -> service.restoreRevision(POST_ID, 77L, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("CMS_004"));
        }

        @Test
        @DisplayName("異常系(認可根治Wave3-B7): 閲覧できる個人記事(team/org無し)を非所有者が復元しようとすると403(COMMON_002)")
        void 復元_個人記事_非所有者_例外() {
            BlogPostEntity entity = BlogPostEntity.builder()
                    .userId(USER_ID).authorId(USER_ID)
                    .title("個人記事").slug("s").body("b")
                    .postType(PostType.BLOG).visibility(Visibility.MEMBERS_ONLY)
                    .priority(PostPriority.NORMAL).status(PostStatus.PUBLISHED)
                    .readingTimeMinutes((short) 1).build();
            given(postRepository.findForPublicationUpdate(POST_ID)).willReturn(Optional.of(entity));
            org.mockito.BDDMockito.given(contentVisibilityChecker.canView(
                    org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(999L))).willReturn(true);

            assertThatThrownBy(() -> service.restoreRevision(POST_ID, 5L, 999L))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("COMMON_002"));
            verify(revisionRepository, never()).findById(any());
        }

        @Test
        @DisplayName("異常系(CMP-261125-2033): 閲覧できない個人記事を非所有者が復元しようとすると revisionId を引かず不存在と同一の404(CMS_001)")
        void 復元_個人記事_非所有者_閲覧不可は404() {
            BlogPostEntity entity = BlogPostEntity.builder()
                    .userId(USER_ID).authorId(USER_ID)
                    .title("個人記事").slug("s").body("b")
                    .postType(PostType.BLOG).visibility(Visibility.MEMBERS_ONLY)
                    .priority(PostPriority.NORMAL).status(PostStatus.DRAFT)
                    .readingTimeMinutes((short) 1).build();
            given(postRepository.findForPublicationUpdate(POST_ID)).willReturn(Optional.of(entity));
            // 閲覧判定（canView）は既定で false＝閲覧不可。

            assertThatThrownBy(() -> service.restoreRevision(POST_ID, 5L, 999L))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("CMS_001"));
            verify(revisionRepository, never()).findById(any());
        }
    }

    @Nested
    @DisplayName("saveRevision (package-private)")
    class SaveRevision {

        @Test
        @DisplayName("正常系: リビジョンが無ければ番号1で保存される")
        void リビジョン保存_正常() {
            BlogPostEntity entity = createPostEntity(PostStatus.PUBLISHED);
            given(revisionRepository.findMaxRevisionNumberByBlogPostId(any())).willReturn(Optional.empty());
            given(revisionRepository.findByBlogPostIdOrderByRevisionNumberDesc(any())).willReturn(List.of());

            service.saveRevision(entity, USER_ID);

            org.mockito.ArgumentCaptor<BlogPostRevisionEntity> captor =
                    org.mockito.ArgumentCaptor.forClass(BlogPostRevisionEntity.class);
            verify(revisionRepository).saveAndFlush(captor.capture());
            assertThat(captor.getValue().getRevisionNumber()).isEqualTo(1);
        }

        @Test
        @DisplayName("正常系: 採番は最大番号+1で、上限超過分は古い順に削除される")
        void リビジョン保存_最大番号採番_超過削除() {
            BlogPostEntity entity = createPostEntity(PostStatus.PUBLISHED);
            given(revisionRepository.findMaxRevisionNumberByBlogPostId(any())).willReturn(Optional.of(25));
            List<BlogPostRevisionEntity> newestFirst = new java.util.ArrayList<>();
            for (int n = 26; n >= 15; n--) {
                newestFirst.add(BlogPostRevisionEntity.builder()
                        .blogPostId(POST_ID).revisionNumber(n).title("t").body("b").build());
            }
            given(revisionRepository.findByBlogPostIdOrderByRevisionNumberDesc(any())).willReturn(newestFirst);

            service.saveRevision(entity, USER_ID);

            org.mockito.ArgumentCaptor<BlogPostRevisionEntity> captor =
                    org.mockito.ArgumentCaptor.forClass(BlogPostRevisionEntity.class);
            verify(revisionRepository).saveAndFlush(captor.capture());
            assertThat(captor.getValue().getRevisionNumber()).isEqualTo(26);
            // 採番は最大番号の読み取り → 保存 → 一覧取得 → 刈り込みの順（保存の前に刈り込まない）
            org.mockito.InOrder order = org.mockito.Mockito.inOrder(revisionRepository);
            order.verify(revisionRepository).findMaxRevisionNumberByBlogPostId(any());
            order.verify(revisionRepository).saveAndFlush(any(BlogPostRevisionEntity.class));
            order.verify(revisionRepository).findByBlogPostIdOrderByRevisionNumberDesc(any());
            order.verify(revisionRepository).deleteAll(newestFirst.subList(10, 12));
        }
    }
}
