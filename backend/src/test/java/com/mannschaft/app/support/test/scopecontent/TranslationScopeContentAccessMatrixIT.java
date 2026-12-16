package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import com.mannschaft.app.translation.entity.ContentTranslationEntity;
import com.mannschaft.app.translation.repository.ContentTranslationRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIf;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import java.time.LocalDateTime;

/**
 * CMP-261124-0159 PR-W10: translation（翻訳本文・一覧・ダッシュボード・担当・設定）の親チーム上限 Matrix IT（F00 §20.5.2 translation 行）。
 *
 * <p>表: {@code scope_content_matrix/translation.yaml}。非公開チームの翻訳は正式メンバー以上だけが既存どおり読め、それ以外は
 * 部外者と同一応答。翻訳 ID は URL のチームに束縛して引く（別チームの翻訳 ID は不在 ID と同一応答。IDOR）。</p>
 *
 * <p>翻訳設定の機能フラグ {@value #FLAG} は IT の中で開け、後始末で既存値へ戻す（行が無かったときは作った行を消す）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W10 translation の親チーム上限 Matrix IT")
class TranslationScopeContentAccessMatrixIT extends AbstractW10ScopeContentMatrixIT {

    private static final String FLAG = "FEATURE_TRANSLATION_SEARCH_ENABLED";
    private static final long SOURCE_ID = 959_000_001L;

    @Autowired private ContentTranslationRepository translationRepository;
    @Autowired private FeatureFlagRepository featureFlagRepository;
    @Autowired private CacheManager cacheManager;
    @Autowired private PlatformTransactionManager tm;

    private Long translationId;
    private Long otherTeamTranslationId;
    private Boolean flagBefore;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "translation.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        if ("@translation".equals(value)) {
            return String.valueOf(translationId);
        }
        if ("@source".equals(value)) {
            return String.valueOf(SOURCE_ID);
        }
        return super.resolveParam(name, value);
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        translationId = translationRepository.save(translation(fx.teamId)).getId();
        otherTeamTranslationId = translationRepository.save(translation(fx.otherTeamId)).getId();
        flagBefore = featureFlagRepository.findByFlagKey(FLAG).map(e -> {
            em.detach(e);
            return e.getIsEnabled();
        }).orElse(null);
        em.createNativeQuery("INSERT INTO feature_flags (flag_key, is_enabled, description, created_at, updated_at) "
                        + "VALUES (:k, TRUE, :k, UTC_TIMESTAMP(), UTC_TIMESTAMP()) "
                        + "ON DUPLICATE KEY UPDATE is_enabled = TRUE")
                .setParameter("k", FLAG).executeUpdate();
        seedRoleOnlyAdmin(fx);
    }

    private static ContentTranslationEntity translation(Long teamId) {
        return ContentTranslationEntity.builder()
                .scopeType("TEAM").scopeId(teamId)
                .sourceType("BLOG_POST").sourceId(SOURCE_ID)
                .language("en").status("DRAFT")
                .translatedTitle("上限試練の翻訳").translatedBody("上限試練の翻訳本文")
                .sourceUpdatedAt(LocalDateTime.now())
                .build();
    }

    /** 直接 SQL で変えたフラグを FeatureFlagService のキャッシュへ反映させる（基底のフィクスチャ作成のコミット後に走る）。 */
    @BeforeEach
    void evictFlagCacheAfterSeed() {
        evictFlagCache();
    }

    @AfterEach
    void deleteSeededRows() {
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            em.createNativeQuery("DELETE FROM content_translations WHERE scope_type = 'TEAM' AND scope_id IN (:ids)")
                    .setParameter("ids", java.util.List.of(fixture.teamId, fixture.otherTeamId)).executeUpdate();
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

    private void evictFlagCache() {
        Cache flags = cacheManager.getCache("featureFlags");
        if (flags != null) {
            flags.evict(FLAG);
        }
        Cache publicList = cacheManager.getCache("featureFlagsPublicList");
        if (publicList != null) {
            publicList.clear();
        }
    }

    @Test
    @DisplayName("translation の全読み取り経路（経路台帳 R-translation-1〜8）が Matrix 表に載っている")
    void 表に全読み取り経路が載っている() {
        assertThat(ScopeContentMatrixTable.load(matrixFile()).ids()).containsExactlyInAnyOrderElementsOf(Set.of(
                "R-translation-1", "R-translation-2", "R-translation-3", "R-translation-4", "R-translation-5",
                "R-translation-6", "R-translation-7", "R-translation-8"));
    }

    @Test
    @DisplayName("IDOR: 非公開チームの URL で別チームの翻訳 ID を引いても不在 ID と同一応答（翻訳本文・担当一覧）")
    void 別チームの翻訳IDは不在と同一応答() throws Exception {
        assertOtherTeamIdIsConcealed("/api/v1/teams/{teamId}/translations/{translationId}", "translationId",
                String.valueOf(otherTeamTranslationId), Actor.ADMIN);
        assertOtherTeamIdIsConcealed("/api/v1/teams/{teamId}/translations/assignments?translationId={translationId}",
                "translationId", String.valueOf(otherTeamTranslationId), Actor.ADMIN);
    }

    @TestFactory
    @DisplayName("ロールだけ残った元管理者・非在籍の親組織 ADMIN は部外者と同一応答")
    Stream<DynamicTest> ロールだけ残った元管理者と親組織ADMINは部外者と同一() {
        return roleOnlyAdminAndParentOrgAdminAreOutsiders(Set.of("R-translation-1", "R-translation-2",
                "R-translation-3", "R-translation-4", "R-translation-5", "R-translation-6", "R-translation-7",
                "R-translation-8"));
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }
}
