package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.admin.entity.FeatureFlagEntity;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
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
    @Autowired private FeatureFlagRepository featureFlagRepository;
    @Autowired private ObjectProvider<CacheManager> cacheManager;

    private String marker;
    private String postTitle;
    private String screenName;
    private String token;
    private Long listingId;
    /** 公開の対照チーム（fixture の別チーム）の募集。非公開化の前後とも一覧に残り、総件数の比較の基準になる。 */
    private Long controlListingId;
    private String listingTitle;
    private Long postId;
    private Long authorId;
    private Long categoryId;
    private Long screenId;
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
            case "@listingTitle" -> listingTitle;
            case "@controlListing" -> String.valueOf(controlListingId);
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
        marker = "C59PUB" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        postTitle = marker + "-post";
        listingTitle = marker + " 募集";
        screenName = marker + "-screen";
        authorId = fx.user(Actor.MEMBER);
        Long admin = fx.user(Actor.ADMIN);

        // マーケット公開 API の機能フラグ（開始前の値を覚えて後で戻す）
        // is_enabled は BOOLEAN 列でドライバが Boolean を返し得るため、ネイティブ結果を数値へキャストせずエンティティで読む
        flagBefore = featureFlagRepository.findByFlagKey(FLAG).map(e -> {
            em.detach(e);
            return e.getIsEnabled();
        }).orElse(null);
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
                .title(listingTitle).participationType(RecruitmentParticipationType.INDIVIDUAL)
                .startAt(start).endAt(start.plusHours(2)).applicationDeadline(start.minusDays(1))
                .autoCancelAt(start.minusDays(2)).capacity(10).minCapacity(1)
                .visibility(RecruitmentVisibility.PUBLIC).location("上限試練 会場")
                .status(RecruitmentListingStatus.OPEN).createdBy(admin).build()).getId();
        regionRepository.save(RecruitmentListingRegionEntity.of(listingId, PREF_CODE, CITY_CODE));
        // 公開の対照募集（別チーム・公開）。同じキーワードに一致し、開催日時を後ろにして既定の並び（開催日時が近い順）で
        // 2 件目に置く。一覧は size=1 で引くため、非公開化の前後とも頁が埋まり件数クエリが必ず走る（AC-0159-27）。
        ScopeContentFixture.setTeamVisibility(em, fx.otherTeamId, "PUBLIC");
        controlListingId = listingRepository.save(RecruitmentListingEntity.builder()
                .scopeType(RecruitmentScopeType.TEAM).scopeId(fx.otherTeamId).categoryId(categoryId)
                .title(marker + " 対照").participationType(RecruitmentParticipationType.INDIVIDUAL)
                .startAt(start.plusDays(1)).endAt(start.plusDays(1).plusHours(2))
                .applicationDeadline(start.minusDays(1)).autoCancelAt(start.minusDays(2)).capacity(10).minCapacity(1)
                .visibility(RecruitmentVisibility.PUBLIC).location("上限試練 対照会場")
                .status(RecruitmentListingStatus.OPEN).createdBy(admin).build()).getId();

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

    /**
     * 直接 SQL で変えたフラグを、FeatureFlagService.isEnabled のキャッシュへ反映させる（基底のフィクスチャ作成のコミット後に走る）。
     * 同じコンテキストで無効値が先にキャッシュされていると、公開中の対照まで 403 になる（テストの独立性）。
     */
    @BeforeEach
    void evictFlagCacheAfterSeed() {
        evictFlagCache();
    }

    private void evictFlagCache() {
        CacheManager manager = cacheManager.getIfAvailable();
        if (manager == null) {
            return;
        }
        Cache flags = manager.getCache("featureFlags");
        if (flags != null) {
            flags.evict(FLAG);
        }
        Cache publicList = manager.getCache("featureFlagsPublicList");
        if (publicList != null) {
            publicList.clear();
        }
    }

    /** 基底の後始末（フィクスチャ削除）より先に走る。フラグを戻した後もキャッシュを無効化し、後続の試験へ持ち越さない。 */
    @AfterEach
    void deleteSeededData() {
        // 基底の fixture はシードのコミット成功後にだけ代入される。シード失敗（ロールバック済み）では後始末をせず、
        // 元のセットアップ失敗だけを報告する（未設定の ID で別の例外を起こして原因を隠さない）。
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            em.createNativeQuery("DELETE FROM signage_access_tokens WHERE screen_id = :id")
                    .setParameter("id", screenId).executeUpdate();
            em.createNativeQuery("DELETE FROM signage_screens WHERE id = :id")
                    .setParameter("id", screenId).executeUpdate();
            em.createNativeQuery("DELETE FROM blog_posts WHERE id = :id").setParameter("id", postId).executeUpdate();
            em.createNativeQuery("DELETE FROM recruitment_listings WHERE id IN (:ids)")
                    .setParameter("ids", List.of(listingId, controlListingId)).executeUpdate();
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
        evictFlagCache();
    }
}
