package com.mannschaft.app.cms;

import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.repository.BlogPostRepository;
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
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

/**
 * {@link BlogPostShareService} の単体テスト。
 *
 * <p>リファクタリング第10弾で BlogPostService から分離した
 * プレビュートークン処理を検証する（旧共有の処理と単体テストは CMP-261216-1649 で撤去した）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("BlogPostShareService 単体テスト")
class BlogPostShareServiceTest {

    @Mock
    private BlogPostRepository postRepository;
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
        org.mockito.Mockito.lenient().when(accessControlService.hasAdminOrDelegatedPermissionInScope(
                org.mockito.ArgumentMatchers.eq(USER_ID), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.eq("MANAGE_CONTENT")))
                .thenReturn(true);
    }

    private static final Long TEAM_ID = 1L;
    private static final Long USER_ID = 100L;
    private static final Long POST_ID = 10L;

    /**
     * 個人記事（プレビュートークンの閲覧不可状態の検証の土台）。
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
     * チーム記事。プレビュートークン（スコープ ADMIN の書込可否を見る経路）の土台。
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
            given(accessControlService.hasAdminOrDelegatedPermissionInScope(otherUserId, TEAM_ID, "TEAM", "MANAGE_CONTENT")).willReturn(false);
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

            com.mannschaft.app.cms.dto.BlogPreviewTokenRevokeResponse result =
                    service.revokePreviewToken(POST_ID, USER_ID);

            verify(postRepository).save(entity);
            verify(postRepository).flush();
            assertThat(result.postId()).isEqualTo(POST_ID);
            assertThat(result.version()).isEqualTo(entity.getVersion());
            assertThat(entity.getPreviewTokenHash()).isNull();
            assertThat(entity.getPreviewTokenExpiresAt()).isNull();
        }
    }
}
