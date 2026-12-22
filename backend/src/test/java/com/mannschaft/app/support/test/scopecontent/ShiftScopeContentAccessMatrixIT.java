package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.shift.entity.MemberWorkConstraintEntity;
import com.mannschaft.app.shift.repository.MemberWorkConstraintRepository;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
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

import java.math.BigDecimal;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.stream.Stream;

/**
 * CMP-261124-0159 PR-W5: シフト（メンバー勤務制約の読み取り経路）の親チーム上限 Matrix IT（F00 §20.5.2 shift 行）。
 *
 * <p>非公開チームでは ADMIN / DEPUTY_ADMIN / MEMBER だけが読める。在籍サポーター（是正前データ）・ゲスト・部外者・
 * 他チーム・他組織は部外者と同一の応答。公開チームでは在籍サポーターの結果が本戦役前と同一。</p>
 *
 * <p>経路は機能フラグ {@code FEATURE_EXTENDED_SCOPE_ENABLED} の下にあるため、試験の間だけ有効にし、開始前の値
 * （行なし／既存値）へ戻してキャッシュも無効化する（共有の機能フラグを持ち越さない）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W5 shift の親チーム上限 Matrix IT")
class ShiftScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    private static final String FLAG = "FEATURE_EXTENDED_SCOPE_ENABLED";

    @Autowired private FeatureFlagRepository featureFlagRepository;
    @Autowired private MemberWorkConstraintRepository constraintRepository;
    @Autowired private PlatformTransactionManager tm;
    @Autowired private ObjectProvider<CacheManager> cacheManager;

    /** 開始前のフラグ値（null = 行なし）。 */
    private Boolean flagBefore;
    private Long memberUserId;
    private Long teamIdForCleanup;

    @Override
    protected String resolveParam(String name, String value) {
        if ("@member".equals(value)) {
            return String.valueOf(memberUserId);
        }
        return super.resolveParam(name, value);
    }

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "shift.yaml");
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        // is_enabled は BOOLEAN 列でドライバが Boolean を返し得るため、ネイティブ結果を数値へキャストせずエンティティで読む
        flagBefore = featureFlagRepository.findByFlagKey(FLAG).map(e -> {
            em.detach(e);
            return e.getIsEnabled();
        }).orElse(null);
        em.createNativeQuery("INSERT INTO feature_flags (flag_key, is_enabled, description, created_at, updated_at) "
                + "VALUES (:k, TRUE, 'extended scope', UTC_TIMESTAMP(), UTC_TIMESTAMP()) "
                + "ON DUPLICATE KEY UPDATE is_enabled = TRUE").setParameter("k", FLAG).executeUpdate();

        // 権限あり側がデータ不在の 404 にならないよう、チームデフォルトと MEMBER 本人の個別制約を用意する。
        // Entity 経由で保存する（ネイティブ SQL には列既定値も @Builder.Default も効かないため）。
        memberUserId = fx.user(Actor.MEMBER);
        teamIdForCleanup = fx.teamId;
        constraintRepository.saveAndFlush(MemberWorkConstraintEntity.builder()
                .teamId(fx.teamId).maxMonthlyHours(new BigDecimal("160.00")).build());
        constraintRepository.saveAndFlush(MemberWorkConstraintEntity.builder()
                .teamId(fx.teamId).userId(memberUserId).maxMonthlyHours(new BigDecimal("80.00")).build());
    }

    /** 直接 SQL で変えたフラグを FeatureFlagService.isEnabled のキャッシュへ反映させる（フィクスチャ作成のコミット後に走る）。 */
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

    /** 基底の後始末より先に走る。フラグを開始前の値へ戻し、キャッシュも無効化する。 */
    @AfterEach
    void restoreFlag() {
        // 基底の fixture はシードのコミット成功後にだけ代入される。シード失敗では後始末をせず元の失敗だけを報告する。
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            em.createNativeQuery("DELETE FROM member_work_constraints WHERE team_id = :id")
                    .setParameter("id", teamIdForCleanup).executeUpdate();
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

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }
}
