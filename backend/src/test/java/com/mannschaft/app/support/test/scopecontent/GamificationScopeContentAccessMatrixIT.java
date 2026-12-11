package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.stream.Stream;

/**
 * CMP-261124-0159 PR-W6: ゲーミフィケーション（バッジ・ポイント・ランキング・設定・ポイントルール）の親チーム上限 Matrix IT
 * （F00 §20.5.2 gamification 行）。
 *
 * <p>非公開チーム（{@code MEMBERS_AND_ABOVE}）では ADMIN / DEPUTY_ADMIN / MEMBER だけが読める
 * （バッジ一覧・設定・ポイントルールは管理者専用で、MEMBER は既存どおり 403）。在籍サポーター（是正前データ）・ゲスト・部外者・
 * 他チーム・他組織・在籍を失って ADMIN ロールだけ残った人は、部外者と同一の 403（COMMON_002）。
 * ランキングの機能フラグ（FEATURE_GAMIFICATION_ENABLED）は試験中だけ開け、終了時に元へ戻す。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W6 gamification の親チーム上限 Matrix IT")
class GamificationScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    private static final String FLAG = "FEATURE_GAMIFICATION_ENABLED";

    @Autowired private FeatureFlagRepository featureFlagRepository;
    @Autowired private ObjectProvider<CacheManager> cacheManager;
    @Autowired private PlatformTransactionManager tm;

    /** 開始前のフラグ値（null = 行なし）。 */
    private Boolean flagBefore;
    private boolean flagSeeded;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "gamification.yaml");
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        // is_enabled は BOOLEAN 列でドライバが Boolean を返し得るため、ネイティブ結果を数値へキャストせずエンティティで読む
        flagBefore = featureFlagRepository.findByFlagKey(FLAG).map(e -> {
            em.detach(e);
            return e.getIsEnabled();
        }).orElse(null);
        em.createNativeQuery("INSERT INTO feature_flags (flag_key, is_enabled, description, created_at, updated_at) "
                + "VALUES (:k, TRUE, 'gamification', UTC_TIMESTAMP(), UTC_TIMESTAMP()) "
                + "ON DUPLICATE KEY UPDATE is_enabled = TRUE").setParameter("k", FLAG).executeUpdate();
        flagSeeded = true;
    }

    /** 直接 SQL で変えたフラグを、FeatureFlagService.isEnabled のキャッシュへ反映させる（基底のフィクスチャ作成のコミット後に走る）。 */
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

    /** 基底の後始末（フィクスチャ削除）より先に走る。フラグを元へ戻し、キャッシュも無効化して後続の試験へ持ち越さない。 */
    @AfterEach
    void restoreFlag() {
        if (!flagSeeded) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            if (flagBefore == null) {
                em.createNativeQuery("DELETE FROM feature_flags WHERE flag_key = :k").setParameter("k", FLAG)
                        .executeUpdate();
            } else {
                em.createNativeQuery("UPDATE feature_flags SET is_enabled = :v WHERE flag_key = :k")
                        .setParameter("v", flagBefore).setParameter("k", FLAG).executeUpdate();
            }
        });
        evictFlagCache();
        flagSeeded = false;
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }

    @TestFactory
    @DisplayName("在籍なし・ADMIN ロールだけ残った人は部外者と同一応答")
    Stream<DynamicTest> 在籍なしのロールだけの管理者は部外者と同一応答() {
        return roleOnlyAdminIsConcealed();
    }
}
