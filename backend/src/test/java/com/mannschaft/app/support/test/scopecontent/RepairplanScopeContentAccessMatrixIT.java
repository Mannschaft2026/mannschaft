package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.repairplan.entity.BoardHandoverPack;
import com.mannschaft.app.repairplan.entity.RepairPlanItem;
import com.mannschaft.app.repairplan.entity.RepairQuoteKanban;
import com.mannschaft.app.repairplan.entity.RepairSimulationScenario;
import com.mannschaft.app.repairplan.entity.TeamMemberTerm;
import com.mannschaft.app.repairplan.repository.BoardHandoverPackRepository;
import com.mannschaft.app.repairplan.repository.RepairPlanItemRepository;
import com.mannschaft.app.repairplan.repository.RepairQuoteKanbanRepository;
import com.mannschaft.app.repairplan.repository.RepairSimulationScenarioRepository;
import com.mannschaft.app.repairplan.repository.TeamMemberTermRepository;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.template.entity.ModuleDefinitionEntity;
import com.mannschaft.app.template.entity.TeamEnabledModuleEntity;
import com.mannschaft.app.template.repository.ModuleDefinitionRepository;
import com.mannschaft.app.template.repository.TeamEnabledModuleRepository;
import org.junit.jupiter.api.AfterEach;
import org.springframework.http.MediaType;
import org.springframework.cache.CacheManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.nio.file.Paths;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-W1: 修繕計画（F08.8）の読み取り経路の親チーム上限 Matrix IT（F00 §20.9 AC-0159-25 への寄与）。
 *
 * <p>表: {@code scope_content_matrix/repairplan.yaml}。非公開チーム（MEMBERS_AND_ABOVE）で、権限あり（ADMIN / DEPUTY_ADMIN / MEMBER）は
 * 従来の許可どおり、在籍サポーター・GUEST・部外者・他チーム・他組織は部外者と同一応答（status・error.code・error.message）。
 * 修繕計画のモジュール（apartment テンプレート＋モジュール有効化）と機能フラグ（seed 済み）は実データで満たし、
 * テナント組織はヘッダ {@code X-Organization-Id} で渡す。申し送りパックの署名付き URL は、生成中の行を置くため
 * 権限ありでも 409（PACK_NOT_READY）で、門を通ったことだけを確かめる（URL 発行そのものは対象外）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W1 repairplan の親チーム上限 Matrix IT（AC-0159-25）")
class RepairplanScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    private static final String[] TABLES = {"repair_plan_items", "repair_simulation_scenarios", "repair_quote_kanbans",
            "board_handover_packs", "team_member_terms"};

    @Autowired private PlatformTransactionManager tm;
    @Autowired private FeatureFlagRepository featureFlagRepository;
    @Autowired private CacheManager cacheManager;
    @Autowired private ModuleDefinitionRepository moduleDefinitionRepository;
    @Autowired private TeamEnabledModuleRepository teamEnabledModuleRepository;
    @Autowired private RepairPlanItemRepository itemRepository;
    @Autowired private RepairSimulationScenarioRepository scenarioRepository;
    @Autowired private RepairQuoteKanbanRepository kanbanRepository;
    @Autowired private BoardHandoverPackRepository packRepository;
    @Autowired private TeamMemberTermRepository termRepository;

    private String itemId;
    private String scenarioId;
    private String kanbanId;
    private String packId;
    private String termId;
    private String otherKanbanId;
    private static final String DASHBOARD_FLAG = "FEATURE_PROPERTY_REPAIRPLAN_ENABLED";
    private static final String MODULE_SLUG = "repair_longterm_plan";
    /** シード前の機能フラグの値（行が無かったときは null）。 */
    private Boolean flagBefore;
    /** この IT がモジュール定義の行を新規に作ったか（作った行だけ後始末で消す）。 */
    private boolean moduleCreated;

    private static Boolean toBoolean(Object value) {
        return value instanceof Boolean b ? b : ((Number) value).intValue() != 0;
    }

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "repairplan.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        return switch (value) {
            case "@item" -> itemId;
            case "@scenario" -> scenarioId;
            case "@kanban" -> kanbanId;
            case "@pack" -> packId;
            case "@term" -> termId;
            default -> super.resolveParam(name, value);
        };
    }

    @Override
    protected MockHttpServletRequestBuilder customizeRequest(MockHttpServletRequestBuilder builder,
                                                             ScopeContentMatrixTable.Route route) {
        MockHttpServletRequestBuilder withOrg = builder.header("X-Organization-Id", String.valueOf(fixture.parentOrgId));
        if (route.path().endsWith("/scenarios/simulate")) {
            // 保存せず計算結果を返す読み取り用 POST。検証を通る有効な本文（Redis は基底クラスが ValueOperations のモックを返す）
            return withOrg.contentType(MediaType.APPLICATION_JSON).content(SIMULATE_BODY);
        }
        return withOrg;
    }

    private static final String SIMULATE_BODY = "{\"monthlyFee\":10000,\"dwellingUnits\":10,"
            + "\"reserveInflationRate\":0.01,\"cpiInflationRate\":0.01,\"deferralYears\":0,\"loanPrincipal\":0,"
            + "\"loanInterestRate\":0,\"loanTermYears\":0,\"fixedManagementCostYearly\":0,"
            + "\"scenarioHorizonYears\":10,\"baselineAt\":\"2030-04-01T00:00:00\"}";

    @Override
    protected void seed(ScopeContentFixture fx) {
        Long admin = fx.user(ScopeContentFixture.Actor.ADMIN);
        Long member = fx.user(ScopeContentFixture.Actor.MEMBER);
        Long org = fx.parentOrgId;
        // 必須列・既定値を満たすため、ネイティブ SQL ではなくエンティティ経由で保存する
        em.createNativeQuery("UPDATE teams SET template = 'apartment' WHERE id = :team")
                .setParameter("team", fx.teamId).executeUpdate();
        // ダッシュボードの機能フラグ（テストは Flyway の seed が走らず feature_flags が空＝フェイルクローズのため明示的に開ける）。
        // 共有の状態なので、元の状態を覚えておき後始末で戻す
        List<?> before = em.createNativeQuery("SELECT is_enabled FROM feature_flags WHERE flag_key = :k")
                .setParameter("k", DASHBOARD_FLAG).getResultList();
        flagBefore = before.isEmpty() ? null : toBoolean(before.get(0));
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, DASHBOARD_FLAG);
        // モジュール定義も Flyway の seed で作られるため、無ければ作ってこのチームで有効化する
        Optional<ModuleDefinitionEntity> existingModule = moduleDefinitionRepository.findBySlug(MODULE_SLUG);
        moduleCreated = existingModule.isEmpty();
        ModuleDefinitionEntity module = existingModule
                .orElseGet(() -> moduleDefinitionRepository.saveAndFlush(ModuleDefinitionEntity.builder()
                        .name("修繕長期計画ダッシュボード").slug("repair_longterm_plan")
                        .moduleType(ModuleDefinitionEntity.ModuleType.OPTIONAL).moduleNumber(48)
                        .requiresPaidPlan(true).isActive(true).build()));
        teamEnabledModuleRepository.saveAndFlush(TeamEnabledModuleEntity.builder().teamId(fx.teamId)
                .moduleId(module.getId()).isEnabled(true).trialUsed(false).build());

        itemId = itemRepository.saveAndFlush(RepairPlanItem.builder().organizationId(org).scopeType("TEAM")
                .scopeId(fx.teamId).category("ROOF").title("上限試練の修繕項目").plannedYear(2032)
                .estimatedAmount(1_000_000L).cpiInflationBasisYear(2026).status("PLANNED").createdBy(admin)
                .build()).getId().toString();
        scenarioId = scenarioRepository.saveAndFlush(RepairSimulationScenario.builder().organizationId(org)
                .scopeType("TEAM").scopeId(fx.teamId).name("上限試練のシナリオ").paramsJson("{}")
                .computedSummaryJson("{}").engineVersion("v1").contentSha256("a".repeat(64))
                .baselineAt(LocalDateTime.of(2030, 4, 1, 0, 0)).createdBy(admin).build()).getId().toString();
        kanbanId = kanban(org, fx.teamId, "上限試練のカンバン", admin);
        otherKanbanId = kanban(org, fx.otherTeamId, "別チームのカンバン", admin);
        packId = packRepository.saveAndFlush(BoardHandoverPack.builder().organizationId(org).scopeType("TEAM")
                .scopeId(fx.teamId).termYear(2030).periodStart(LocalDate.of(2030, 4, 1))
                .periodEnd(LocalDate.of(2031, 3, 31)).piiLevel("STANDARD").status("GENERATING")
                .passwordSeparatelySent(false).generatedBy(admin).build()).getId().toString();
        termId = termRepository.saveAndFlush(TeamMemberTerm.builder().organizationId(org).scopeType("TEAM")
                .scopeId(fx.teamId).userId(member).roleLabel("理事").termStart(LocalDate.of(2030, 4, 1))
                .termEnd(LocalDate.of(2031, 3, 31)).isActive(true).build()).getId().toString();
    }

    private String kanban(Long org, Long team, String title, Long admin) {
        return kanbanRepository.saveAndFlush(RepairQuoteKanban.builder().organizationId(org).scopeType("TEAM")
                .scopeId(team).workPackageId(1L).title(title).visibilityToMember("ANONYMIZED").status("OPEN")
                .createdBy(admin).build()).getId().toString();
    }

    @Test
    @DisplayName("修繕計画の全読み取り経路（経路台帳 R-repairplan-1〜13）が Matrix 表に載っている")
    void 表に全読み取り経路が載っている() {
        Set<String> ids = new LinkedHashSet<>();
        for (int i = 1; i <= 13; i++) {
            ids.add("R-repairplan-" + i);
        }
        assertThat(ScopeContentMatrixTable.load(matrixFile()).ids()).containsExactlyInAnyOrderElementsOf(ids);
    }

    @Test
    @DisplayName("IDOR: 自チームの URL で別チームの相見積もりカンバン ID を引くと不在と同一の応答（タイトル・状態を返さない）")
    void 別チームのカンバンIDは不在と同一応答() throws Exception {
        for (ScopeContentFixture.Actor actor : new ScopeContentFixture.Actor[]{ScopeContentFixture.Actor.ADMIN,
                ScopeContentFixture.Actor.MEMBER}) {
            assertOtherScopeIdIsConcealed("/api/v1/teams/{teamId}/repair-plan/quote-kanbans/{x}", "x", otherKanbanId, actor);
        }
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一（AC-0159-25）")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }

    /** 作成したテストデータだけを消す（フィクスチャ本体の後始末は基底クラス）。 */
    @AfterEach
    void deleteSeededRows() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            for (String table : TABLES) {
                em.createNativeQuery("DELETE FROM " + table + " WHERE scope_type = 'TEAM' AND scope_id IN (:team, :other)")
                        .setParameter("team", fixture.teamId).setParameter("other", fixture.otherTeamId).executeUpdate();
            }
            em.createNativeQuery("DELETE FROM team_enabled_modules WHERE team_id = :team")
                    .setParameter("team", fixture.teamId).executeUpdate();
            if (moduleCreated) {
                em.createNativeQuery("DELETE FROM module_definitions WHERE slug = :slug")
                        .setParameter("slug", MODULE_SLUG).executeUpdate();
            }
            // 共有の機能フラグを元の状態へ戻す（行が無かったなら消す）
            if (flagBefore == null) {
                em.createNativeQuery("DELETE FROM feature_flags WHERE flag_key = :k")
                        .setParameter("k", DASHBOARD_FLAG).executeUpdate();
            } else {
                em.createNativeQuery("UPDATE feature_flags SET is_enabled = :v WHERE flag_key = :k")
                        .setParameter("v", flagBefore).setParameter("k", DASHBOARD_FLAG).executeUpdate();
            }
        });
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }
}
