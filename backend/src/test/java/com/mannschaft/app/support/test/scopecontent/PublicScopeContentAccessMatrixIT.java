package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.cms.PostPriority;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PostType;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.recruitment.RecruitmentListingStatus;
import com.mannschaft.app.recruitment.RecruitmentParticipationType;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.RecruitmentVisibility;
import com.mannschaft.app.recruitment.entity.RecruitmentCategoryEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentListingEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentListingRegionEntity;
import com.mannschaft.app.recruitment.repository.RecruitmentCategoryRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentListingRegionRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentListingRepository;
import com.mannschaft.app.signage.SignageLayout;
import com.mannschaft.app.signage.SignageTransitionEffect;
import com.mannschaft.app.signage.entity.SignageScreenEntity;
import com.mannschaft.app.signage.repository.SignageScreenRepository;
import com.mannschaft.app.signage.service.SignageAccessTokenService;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * CMP-261124-0159 PR-P: 公開経路（公開マーケットの一覧・詳細・集計、公開記事コメント、ユーザーの公開投稿一覧、
 * サイネージ表示）の親チーム上限 Matrix IT（F00 §20.5.3・§20.6）。
 *
 * <p>公開経路は閲覧者の所属に依らず上限が掛かる。公開チーム（対照）では成功して目印が見え、
 * 非公開チーム（MEMBERS_AND_ABOVE）では 8 区分すべてで目印を返さず、不在データと同一応答になること。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-P 公開経路の親チーム上限 Matrix IT（F00 §20.6）")
class PublicScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    private static final String CITY_CODE = "99977";
    private static final String PREF_CODE = "99";
    private static final String FLAG = "FEATURE_MARKET_ENABLED";

    @Autowired private BlogPostRepository postRepository;
    @Autowired private RecruitmentCategoryRepository categoryRepository;
    @Autowired private RecruitmentListingRepository listingRepository;
    @Autowired private RecruitmentListingRegionRepository regionRepository;
    @Autowired private SignageScreenRepository screenRepository;
    @Autowired private SignageAccessTokenService tokenService;
    @Autowired private PlatformTransactionManager tm;

    private String marker;
    private String postTitle;
    private String screenName;
    private String token;
    private Long listingId;
    private Long postId;
    private Long authorId;
    private Long categoryId;
    private Long screenId;
    private Long teamIdForCleanup;
    /** 開始前のフラグ値（null = 行なし）。 */
    private Boolean flagBefore;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "public.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        return switch (value) {
            case "@marker" -> marker;
            case "@cityCode" -> CITY_CODE;
            case "@listing" -> String.valueOf(listingId);
            case "@post" -> String.valueOf(postId);
            case "@author" -> String.valueOf(authorId);
            case "@postTitle" -> postTitle;
            case "@token" -> token;
            case "@screenName" -> screenName;
            default -> super.resolveParam(name, value);
        };
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        teamIdForCleanup = fx.teamId;
        marker = "C59PUB" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        postTitle = marker + "-post";
        screenName = marker + "-screen";
        authorId = fx.user(Actor.MEMBER);
        Long admin = fx.user(Actor.ADMIN);

        // マーケット公開 API の機能フラグ（開始前の値を覚えて後で戻す）
        List<?> rows = em.createNativeQuery("SELECT is_enabled FROM feature_flags WHERE flag_key = :k")
                .setParameter("k", FLAG).getResultList();
        flagBefore = rows.isEmpty() ? null : ((Number) rows.get(0)).intValue() != 0;
        em.createNativeQuery("INSERT INTO feature_flags (flag_key, is_enabled, description, created_at, updated_at) "
                + "VALUES (:k, TRUE, 'market', UTC_TIMESTAMP(), UTC_TIMESTAMP()) "
                + "ON DUPLICATE KEY UPDATE is_enabled = TRUE").setParameter("k", FLAG).executeUpdate();

        // 記事・公開プロフィール
        em.createNativeQuery("UPDATE users SET public_profile_enabled = TRUE WHERE id = :id")
                .setParameter("id", authorId).executeUpdate();
        postId = postRepository.saveAndFlush(BlogPostEntity.builder()
                .teamId(fx.teamId).authorId(authorId).title(postTitle)
                .slug("c59pub-" + UUID.randomUUID()).body("本文 " + postTitle)
                .postType(PostType.BLOG).visibility(Visibility.PUBLIC).priority(PostPriority.NORMAL)
                .status(PostStatus.PUBLISHED).publishedAt(LocalDateTime.now().minusHours(1))
                .readingTimeMinutes((short) 1).build()).getId();

        // 募集（一覧・詳細・集計。集計の目印は専用の市コード）
        categoryId = categoryRepository.save(RecruitmentCategoryEntity.builder()
                .code("C59P_" + marker).nameI18nKey("recruitment.category.c59")
                .defaultParticipationType(RecruitmentParticipationType.INDIVIDUAL)
                .displayOrder(0).isActive(true).build()).getId();
        LocalDateTime start = LocalDateTime.now().plusDays(30).withNano(0);
        listingId = listingRepository.save(RecruitmentListingEntity.builder()
                .scopeType(RecruitmentScopeType.TEAM).scopeId(fx.teamId).categoryId(categoryId)
                .title(marker + " 募集").participationType(RecruitmentParticipationType.INDIVIDUAL)
                .startAt(start).endAt(start.plusHours(2)).applicationDeadline(start.minusDays(1))
                .autoCancelAt(start.minusDays(2)).capacity(10).minCapacity(1)
                .visibility(RecruitmentVisibility.PUBLIC).location("上限試練 会場")
                .status(RecruitmentListingStatus.OPEN).createdBy(admin).build()).getId();
        regionRepository.save(RecruitmentListingRegionEntity.of(listingId, PREF_CODE, CITY_CODE));

        // サイネージ（トークンは公開中にだけ発行できるため、一時的に公開にする）
        screenId = screenRepository.save(SignageScreenEntity.builder().scopeType("TEAM").scopeId(fx.teamId)
                .name(screenName).layout(SignageLayout.LANDSCAPE).defaultSlideDuration(10)
                .transitionEffect(SignageTransitionEffect.FADE).isActive(true).createdBy(admin).build()).getId();
        em.flush();
        ScopeContentFixture.setTeamVisibility(em, fx.teamId, "PUBLIC");
        token = tokenService.issueToken(screenId, admin,
                new SignageAccessTokenService.IssueSignageTokenRequest("上限試練", null, null)).token();
        ScopeContentFixture.setTeamVisibility(em, fx.teamId, "MEMBERS_AND_ABOVE");
        em.flush();
    }

    /** 基底の後始末（フィクスチャ削除）より先に走る。 */
    @AfterEach
    void deleteSeededData() {
        if (teamIdForCleanup == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            em.createNativeQuery("DELETE FROM signage_access_tokens WHERE screen_id = :id")
                    .setParameter("id", screenId).executeUpdate();
            em.createNativeQuery("DELETE FROM signage_screens WHERE id = :id")
                    .setParameter("id", screenId).executeUpdate();
            em.createNativeQuery("DELETE FROM blog_posts WHERE id = :id").setParameter("id", postId).executeUpdate();
            em.createNativeQuery("DELETE FROM recruitment_listings WHERE id = :id")
                    .setParameter("id", listingId).executeUpdate();
            em.createNativeQuery("DELETE FROM recruitment_categories WHERE id = :id")
                    .setParameter("id", categoryId).executeUpdate();
            if (flagBefore == null) {
                em.createNativeQuery("DELETE FROM feature_flags WHERE flag_key = :k").setParameter("k", FLAG)
                        .executeUpdate();
            } else {
                em.createNativeQuery("UPDATE feature_flags SET is_enabled = :v WHERE flag_key = :k")
                        .setParameter("v", flagBefore).setParameter("k", FLAG).executeUpdate();
            }
        });
    }
}
