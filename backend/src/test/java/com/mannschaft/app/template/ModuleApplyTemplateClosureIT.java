package com.mannschaft.app.template;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.template.dto.ToggleModuleRequest;
import com.mannschaft.app.template.entity.ModuleDefinitionEntity;
import com.mannschaft.app.template.entity.ModuleLevelAvailabilityEntity;
import com.mannschaft.app.template.entity.TeamEnabledModuleEntity;
import com.mannschaft.app.template.service.ModuleService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 試練（陣 A4-7 T1・S3b）: テンプレート適用（AC-3）。
 *
 * <ul>
 *   <li>追加する候補を先に確定する（既存の行が無いもの。閉鎖中は範囲内だけ。レベル不可は除く）。</li>
 *   <li>有料の資格が無い候補があれば {@code TMPL_004}、上限を超えれば {@code TMPL_003}。どちらも全体を拒否し DB は変えない。</li>
 *   <li>DB 例外は全件 rollback。</li>
 *   <li>適用と切替（切替どうしも）を並行に流しても、grandfather でない有効件数が 10 以下（チーム行のロックで直列化）。</li>
 * </ul>
 *
 * <p>コミットと並行の結果を見るため、テスト TX を張らない（{@code @Transactional} なし）。作ったデータは
 * {@link #cleanUp()} で ID を指定して消す。Service を直接呼ぶので HTTP 要求は無い（表示版は閉鎖キーをそのまま評価する。T0 の契約）。</p>
 */
@Isolated
@DisplayName("テンプレート適用の閉鎖・上限・有料・rollback・並行（A4-7 T1 / S3b・AC-3）")
class ModuleApplyTemplateClosureIT extends AbstractModuleScopeIT {

    private static final long ACTOR = 926_171_201L;
    private static final int ROUNDS = 6;

    @Autowired
    private ModuleService moduleService;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private com.mannschaft.app.billing.FeatureCatalogRepository featureCatalogRepository;
    @Autowired
    private com.mannschaft.app.billing.EntitlementRepository entitlementRepository;

    private TransactionTemplate tx;
    private final List<Long> teamIds = new ArrayList<>();
    private final List<Long> moduleIds = new ArrayList<>();
    private final List<Long> templateIds = new ArrayList<>();
    private int seq;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        clearModuleCaches();
    }

    @AfterEach
    void cleanUp() {
        tx.executeWithoutResult(s -> {
            for (Long teamId : teamIds) {
                em.createNativeQuery("DELETE FROM team_enabled_modules WHERE team_id = :t").setParameter("t", teamId)
                        .executeUpdate();
                em.createNativeQuery("DELETE FROM teams WHERE id = :t").setParameter("t", teamId).executeUpdate();
            }
            for (Long templateId : templateIds) {
                em.createNativeQuery("DELETE FROM template_modules WHERE template_id = :t").setParameter("t", templateId)
                        .executeUpdate();
                em.createNativeQuery("DELETE FROM team_templates WHERE id = :t").setParameter("t", templateId)
                        .executeUpdate();
            }
            for (Long moduleId : moduleIds) {
                em.createNativeQuery("DELETE FROM module_level_availability WHERE module_id = :m")
                        .setParameter("m", moduleId).executeUpdate();
                em.createNativeQuery("DELETE FROM module_definitions WHERE id = :m").setParameter("m", moduleId)
                        .executeUpdate();
            }
        });
        clearModuleCaches();
    }

    // ── 準備（コミットする） ──

    private <T> T committed(Supplier<T> work) {
        return tx.execute(s -> work.get());
    }

    private Long newTeam() {
        Long id = committed(() -> team("a47t1-at-" + System.nanoTime()));
        teamIds.add(id);
        return id;
    }

    private Long newModule(String slug) {
        return newModule(slug, false, 14);
    }

    private Long newModule(String slug, boolean paid, Integer trialDays) {
        int number = 200 + seq++;
        Long id = committed(() -> module(slug, ModuleDefinitionEntity.ModuleType.OPTIONAL, number, paid, trialDays));
        moduleIds.add(id);
        return id;
    }

    private Long newTemplate(Long... modules) {
        Long id = committed(() -> template("a47t1-at-tpl-" + System.nanoTime(), modules));
        templateIds.add(id);
        return id;
    }

    /** 範囲内の OPTIONAL を n 個作ってチームで有効にする。 */
    private void enableInScope(Long teamId, int n, boolean grandfathered) {
        for (int i = 0; i < n; i++) {
            Long m = newModule("social");
            committed(() -> teamEnabledModuleRepository.save(TeamEnabledModuleEntity.builder()
                    .teamId(teamId).moduleId(m).isEnabled(true).isGrandfathered(grandfathered)
                    .enabledAt(LocalDateTime.of(2026, 1, 2, 3, 4, 5)).trialUsed(false).build()));
        }
    }

    private void close() {
        tx.executeWithoutResult(s -> setOpen(false));
    }

    private Map<Long, String> rows(Long teamId) {
        return committed(() -> teamRows(teamId));
    }

    private long countedEnabled(Long teamId) {
        return committed(() -> teamEnabledModuleRepository.findByTeamId(teamId).stream()
                .filter(r -> Boolean.TRUE.equals(r.getIsEnabled()))
                .filter(r -> !Boolean.TRUE.equals(r.getIsGrandfathered()))
                .count());
    }

    private static String code(Throwable t) {
        return t instanceof BusinessException be ? be.getErrorCode().getCode() : t.getClass().getSimpleName();
    }

    // ── 候補の確定 ──

    @Test
    @DisplayName("閉鎖中: 範囲外・レベル不可・既存の行はスキップし、範囲内だけを追加する")
    void 閉鎖中は範囲内だけを追加する() {
        Long teamId = newTeam();
        Long gallery = newModule("gallery");
        Long shift = newModule("shift");
        Long levelNg = newModule("voting");
        committed(() -> {
            levelUnavailable(levelNg, ModuleLevelAvailabilityEntity.Level.TEAM);
            return null;
        });
        Long existing = newModule("contact");
        committed(() -> teamEnabledModuleRepository.save(TeamEnabledModuleEntity.builder()
                .teamId(teamId).moduleId(existing).isEnabled(false).trialUsed(false).build()));
        Long templateId = newTemplate(gallery, shift, levelNg, existing);
        close();

        moduleService.applyTemplate(teamId, templateId, ACTOR);

        Map<Long, String> after = rows(teamId);
        assertThat(after.keySet()).containsExactlyInAnyOrder(gallery, existing);
        assertThat(after.get(gallery)).startsWith("true/");
        assertThat(after.get(existing)).as("既存の行は変えない").startsWith("false/");
    }

    @Test
    @DisplayName("候補は有効な OPTIONAL だけ: 9 件のチームに DEFAULT・無効化済みの定義を含むテンプレートを適用すると、OPTIONAL の 1 件だけを追加して成功する")
    void 候補は有効なOPTIONALだけ() {
        Long teamId = newTeam();
        enableInScope(teamId, 9, false);
        Long gallery = newModule("gallery");
        int number = 200 + seq++;
        Long schedule = committed(() -> module("schedule", ModuleDefinitionEntity.ModuleType.DEFAULT, number, false, null));
        moduleIds.add(schedule);
        Long inactive = newModule("contact");
        committed(() -> em.createNativeQuery("UPDATE module_definitions SET is_active = false WHERE id = :m")
                .setParameter("m", inactive).executeUpdate());
        Long paidInactive = newModule("social", true, 14);
        committed(() -> em.createNativeQuery("UPDATE module_definitions SET is_active = false WHERE id = :m")
                .setParameter("m", paidInactive).executeUpdate());
        Long templateId = newTemplate(schedule, gallery, inactive, paidInactive);
        Map<Long, String> before = rows(teamId);

        moduleService.applyTemplate(teamId, templateId, ACTOR);

        Map<Long, String> after = rows(teamId);
        assertThat(after.size() - before.size()).as("追加は gallery の 1 件だけ").isEqualTo(1);
        assertThat(after).containsKey(gallery).doesNotContainKeys(schedule, inactive, paidInactive);
        assertThat(countedEnabled(teamId)).isEqualTo(10);
    }

    @Test
    @DisplayName("開放中は範囲外も追加する（レベル不可はスキップ）")
    void 開放中は範囲外も追加する() {
        Long teamId = newTeam();
        Long gallery = newModule("gallery");
        Long shift = newModule("shift");
        Long templateId = newTemplate(gallery, shift);

        moduleService.applyTemplate(teamId, templateId, ACTOR);

        assertThat(rows(teamId).keySet()).containsExactlyInAnyOrder(gallery, shift);
    }

    // ── 全体拒否 ──

    @Test
    @DisplayName("有料の資格が無い候補があれば TMPL_004 で全体を拒否し、DB は変えない")
    void 有料の候補はTMPL_004で全体拒否() {
        Long teamId = newTeam();
        Long gallery = newModule("gallery");
        Long paid = newModule("contact", true, 14);
        Long templateId = newTemplate(gallery, paid);

        assertThatThrownBy(() -> moduleService.applyTemplate(teamId, templateId, ACTOR))
                .satisfies(t -> assertThat(code(t)).isEqualTo("TMPL_004"));
        assertThat(rows(teamId)).isEmpty();
    }

    @Test
    @DisplayName("上限を超えれば TMPL_003 で全体を拒否し、DB は変えない（9 件＋2 件）")
    void 上限超過はTMPL_003で全体拒否() {
        Long teamId = newTeam();
        enableInScope(teamId, 9, false);
        Map<Long, String> before = rows(teamId);
        Long templateId = newTemplate(newModule("gallery"), newModule("contact"));

        assertThatThrownBy(() -> moduleService.applyTemplate(teamId, templateId, ACTOR))
                .satisfies(t -> assertThat(code(t)).isEqualTo("TMPL_003"));
        assertThat(rows(teamId)).isEqualTo(before);
    }

    @Test
    @DisplayName("上限 10 ちょうどは成功する（8 件＋2 件）。grandfather 行は数えない")
    void 上限ちょうどは成功() {
        Long teamId = newTeam();
        enableInScope(teamId, 8, false);
        enableInScope(teamId, 3, true);
        Long templateId = newTemplate(newModule("gallery"), newModule("contact"));

        moduleService.applyTemplate(teamId, templateId, ACTOR);

        assertThat(countedEnabled(teamId)).isEqualTo(10);
    }

    @Test
    @DisplayName("DB 例外は全件 rollback（範囲内 1 件を保存した後に、保存できない行で失敗する）")
    void DB例外は全件rollback() {
        Long teamId = newTeam();
        Long gallery = newModule("gallery");
        // トライアル期限が DATETIME の範囲を超え、INSERT が DB で失敗する
        Long broken = newModule("contact", false, Integer.MAX_VALUE);
        Long templateId = newTemplate(gallery, broken);

        // 構成は登録順（id 昇順）に挿入するので、gallery の行が先に INSERT され、次の broken の INSERT が DB で失敗する。
        org.hibernate.stat.Statistics stats = em.getEntityManagerFactory()
                .unwrap(org.hibernate.SessionFactory.class).getStatistics();
        boolean originallyEnabled = stats.isStatisticsEnabled();
        long insertedBeforeFailure;
        try {
            stats.setStatisticsEnabled(true);
            stats.clear();
            assertThatThrownBy(() -> moduleService.applyTemplate(teamId, templateId, ACTOR))
                    .as("業務例外（BusinessException）ではなく、INSERT の DB 例外で失敗する")
                    .isInstanceOf(org.springframework.dao.DataAccessException.class)
                    .isNotInstanceOf(BusinessException.class)
                    .hasRootCauseInstanceOf(java.sql.SQLException.class);
            insertedBeforeFailure = stats.getEntityInsertCount();
        } finally {
            stats.setStatisticsEnabled(originallyEnabled);
        }
        assertThat(insertedBeforeFailure).as("失敗の前に gallery の 1 行だけが挿入されていた").isEqualTo(1);
        assertThat(rows(teamId)).as("先に挿入した gallery も取り消され、1 行も残らない").isEmpty();
    }

    // ── 並行 ──

    @Test
    @DisplayName("候補の数が増えても、挿入以外の SQL の本数は変わらず 8 本以下（レベルの利用可否は 1 本で読む。N+1 なし）")
    void 適用のSQL数は候補数に依らない() {
        long few = nonInsertStatementsOfApply(2, false);
        long many = nonInsertStatementsOfApply(6, false);
        assertThat(many).as("候補 6 件の挿入以外の SQL 数（候補 2 件: " + few + "）").isEqualTo(few);
        assertThat(many).as("挿入以外の SQL 数の上限（本体の予算）").isLessThanOrEqualTo(8);
    }

    @Test
    @DisplayName("有料の候補があり資格キャッシュが冷えていても、資格判定は 1 回だけ。挿入以外の SQL は有料候補の数に依らず 13 本以下（本体 8＋資格判定 5）")
    void 有料候補の資格判定は1回分の予算() {
        String featureKey = com.mannschaft.app.billing.FeatureKeys.TEMPLATE_PREMIUM_MODULES;
        boolean createdFeature = committed(() -> {
            if (featureCatalogRepository.existsById(featureKey)) {
                return false;
            }
            featureCatalogRepository.save(com.mannschaft.app.billing.FeatureCatalogEntity.builder()
                    .featureKey(featureKey).category(com.mannschaft.app.billing.FeatureCategory.INTERNAL)
                    .addonAvailable(false).freeForNonprofit(false).displayNameKey("a47t1").descriptionKey("a47t1")
                    .sortOrder(0).enabled(true).build());
            return true;
        });
        try {
            long one = nonInsertStatementsOfApply(1, true);
            long three = nonInsertStatementsOfApply(3, true);
            assertThat(three).as("有料候補 3 件の挿入以外の SQL 数（1 件: " + one + "）").isEqualTo(one);
            assertThat(three).as("挿入以外の SQL 数の上限（本体 8＋資格判定 1 回分 5）").isLessThanOrEqualTo(13);
        } finally {
            tx.executeWithoutResult(st -> {
                for (Long teamId : teamIds) {
                    em.createNativeQuery("DELETE FROM entitlements WHERE scope_kind = 'TEAM' AND scope_id = :t")
                            .setParameter("t", teamId).executeUpdate();
                }
                if (createdFeature) {
                    em.createNativeQuery("DELETE FROM feature_catalog WHERE feature_key = :k")
                            .setParameter("k", featureKey).executeUpdate();
                }
            });
            org.springframework.cache.Cache entitlementCache = cacheManager.getCache("entitlement:check");
            if (entitlementCache != null) {
                entitlementCache.clear();
            }
        }
    }

    /**
     * 候補 n 件（範囲内・レベル登録あり）のテンプレートを開放中に適用し、挿入以外の SQL の本数を返す。
     * {@code paid} なら候補はすべて有料で、チームに資格を付与し、資格判定のキャッシュを冷やしてから適用する。
     */
    private long nonInsertStatementsOfApply(int n, boolean paid) {
        Long teamId = newTeam();
        if (paid) {
            committed(() -> entitlementRepository.save(com.mannschaft.app.billing.EntitlementEntity.builder()
                    .scopeKind(com.mannschaft.app.billing.EntitlementScopeKind.TEAM).scopeId(teamId)
                    .featureKey(com.mannschaft.app.billing.FeatureKeys.TEMPLATE_PREMIUM_MODULES)
                    .sourceKind(com.mannschaft.app.billing.EntitlementSourceKind.ADDON)
                    .sourceRefId(java.util.UUID.randomUUID())
                    .validFrom(LocalDateTime.now().minusDays(1)).build()));
            org.springframework.cache.Cache entitlementCache = cacheManager.getCache("entitlement:check");
            if (entitlementCache != null) {
                entitlementCache.clear();
            }
        }
        Long[] modules = new Long[n];
        for (int i = 0; i < n; i++) {
            Long m = newModule("gallery", paid, 14);
            modules[i] = m;
            // 登録のある行も読む（利用可）。候補ごとに問い合わせていれば、ここで本数が増える。
            committed(() -> {
                moduleLevelAvailabilityRepository.save(ModuleLevelAvailabilityEntity.builder()
                        .moduleId(m).level(ModuleLevelAvailabilityEntity.Level.TEAM).isAvailable(true).build());
                return null;
            });
        }
        Long templateId = newTemplate(modules);
        org.hibernate.stat.Statistics stats = em.getEntityManagerFactory()
                .unwrap(org.hibernate.SessionFactory.class).getStatistics();
        boolean originallyEnabled = stats.isStatisticsEnabled();
        try {
            stats.setStatisticsEnabled(true);
            stats.clear();
            moduleService.applyTemplate(teamId, templateId, ACTOR);
            assertThat(stats.getEntityInsertCount()).as("前提: 候補は全件追加").isEqualTo(n);
            return stats.getPrepareStatementCount() - stats.getEntityInsertCount();
        } finally {
            stats.setStatisticsEnabled(originallyEnabled);
        }
    }

    @Test
    @DisplayName("適用と切替を CountDownLatch で 2 本同時に流しても、grandfather でない有効件数は 10 以下（8 件＋適用 2＋切替 1）")
    void 適用と切替の並行で上限を超えない() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            Long teamId = newTeam();
            enableInScope(teamId, 8, false);
            Long templateId = newTemplate(newModule("gallery"), newModule("contact"));
            Long single = newModule("voting");
            List<String> outcomes = race(
                    () -> moduleService.applyTemplate(teamId, templateId, ACTOR),
                    () -> moduleService.toggleTeamModule(teamId, new ToggleModuleRequest(single, true), ACTOR));
            // 適用が先なら 8＋2＝10 で切替が TMPL_003、切替が先なら 8＋1＝9 で適用（9＋2＞10）が TMPL_003。
            assertThat(countedEnabled(teamId)).as("round " + round + " " + outcomes).isIn(9L, 10L);
            assertThat(outcomes).as("round " + round).containsExactlyInAnyOrder("OK", "TMPL_003");
        }
    }

    @Test
    @DisplayName("切替どうしを 2 本同時に流しても、grandfather でない有効件数は 10 以下（9 件＋1＋1）")
    void 切替どうしの並行で上限を超えない() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            Long teamId = newTeam();
            enableInScope(teamId, 9, false);
            Long a = newModule("gallery");
            Long b = newModule("contact");
            List<String> outcomes = race(
                    () -> moduleService.toggleTeamModule(teamId, new ToggleModuleRequest(a, true), ACTOR),
                    () -> moduleService.toggleTeamModule(teamId, new ToggleModuleRequest(b, true), ACTOR));
            assertThat(countedEnabled(teamId)).as("round " + round + " " + outcomes).isEqualTo(10);
            assertThat(outcomes).containsExactlyInAnyOrder("OK", "TMPL_003");
        }
    }

    /** 2 本を同時に始め、それぞれの結果（成功は OK、失敗はエラーコード）を返す。 */
    private List<String> race(Runnable first, Runnable second) throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        List<String> outcomes = new CopyOnWriteArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (Runnable work : List.of(first, second)) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await();
                        work.run();
                        outcomes.add("OK");
                    } catch (Throwable t) {
                        outcomes.add(code(t));
                    }
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<?> f : futures) {
                f.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        return outcomes;
    }
}
