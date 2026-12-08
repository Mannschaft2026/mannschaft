package com.mannschaft.app.support.test.scopecontent;

import org.junit.jupiter.api.AfterEach;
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

    private String itemId;
    private String scenarioId;
    private String kanbanId;
    private String packId;
    private String termId;
    private String otherKanbanId;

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
    protected MockHttpServletRequestBuilder customizeRequest(MockHttpServletRequestBuilder builder) {
        return builder.header("X-Organization-Id", String.valueOf(fixture.parentOrgId));
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        Long admin = fx.user(ScopeContentFixture.Actor.ADMIN);
        Long member = fx.user(ScopeContentFixture.Actor.MEMBER);
        em.createNativeQuery("UPDATE teams SET template = 'apartment' WHERE id = :team")
                .setParameter("team", fx.teamId).executeUpdate();
        em.createNativeQuery("INSERT INTO team_enabled_modules (team_id, module_id, is_enabled, created_at, updated_at) "
                + "SELECT :team, id, 1, NOW(), NOW() FROM module_definitions WHERE slug = 'repair_longterm_plan'")
                .setParameter("team", fx.teamId).executeUpdate();
        itemId = UUID.randomUUID().toString();
        em.createNativeQuery("INSERT INTO repair_plan_items (id, organization_id, scope_type, scope_id, category, title, "
                + "planned_year, estimated_amount, cpi_inflation_basis_year, created_by) "
                + "VALUES (UNHEX(REPLACE(:id, '-', '')), :org, 'TEAM', :team, 'ROOF', '上限試練の修繕項目', 2032, 1000000, 2026, :admin)")
                .setParameter("id", itemId).setParameter("org", fx.parentOrgId).setParameter("team", fx.teamId)
                .setParameter("admin", admin).executeUpdate();
        scenarioId = UUID.randomUUID().toString();
        em.createNativeQuery("INSERT INTO repair_simulation_scenarios (id, organization_id, scope_type, scope_id, name, "
                + "params_json, computed_summary_json, engine_version, content_sha256, baseline_at, created_by) "
                + "VALUES (UNHEX(REPLACE(:id, '-', '')), :org, 'TEAM', :team, '上限試練のシナリオ', '{}', '{}', 'v1', :sha, NOW(), :admin)")
                .setParameter("id", scenarioId).setParameter("org", fx.parentOrgId).setParameter("team", fx.teamId)
                .setParameter("sha", "a".repeat(64)).setParameter("admin", admin).executeUpdate();
        kanbanId = UUID.randomUUID().toString();
        em.createNativeQuery("INSERT INTO repair_quote_kanbans (id, organization_id, scope_type, scope_id, work_package_id, title, created_by) "
                + "VALUES (UNHEX(REPLACE(:id, '-', '')), :org, 'TEAM', :team, 1, '上限試練のカンバン', :admin)")
                .setParameter("id", kanbanId).setParameter("org", fx.parentOrgId).setParameter("team", fx.teamId)
                .setParameter("admin", admin).executeUpdate();
        otherKanbanId = UUID.randomUUID().toString();
        em.createNativeQuery("INSERT INTO repair_quote_kanbans (id, organization_id, scope_type, scope_id, work_package_id, title, created_by) "
                + "VALUES (UNHEX(REPLACE(:id, '-', '')), :org, 'TEAM', :team, 1, '別チームのカンバン', :admin)")
                .setParameter("id", otherKanbanId).setParameter("org", fx.parentOrgId).setParameter("team", fx.otherTeamId)
                .setParameter("admin", admin).executeUpdate();
        packId = UUID.randomUUID().toString();
        em.createNativeQuery("INSERT INTO board_handover_packs (id, organization_id, scope_type, scope_id, term_year, "
                + "period_start, period_end, status, generated_by) "
                + "VALUES (UNHEX(REPLACE(:id, '-', '')), :org, 'TEAM', :team, 2030, '2030-04-01', '2031-03-31', 'GENERATING', :admin)")
                .setParameter("id", packId).setParameter("org", fx.parentOrgId).setParameter("team", fx.teamId)
                .setParameter("admin", admin).executeUpdate();
        termId = UUID.randomUUID().toString();
        em.createNativeQuery("INSERT INTO team_member_terms (id, organization_id, scope_type, scope_id, user_id, role_label, "
                + "term_start, term_end) VALUES (UNHEX(REPLACE(:id, '-', '')), :org, 'TEAM', :team, :member, '理事', "
                + "'2030-04-01', '2031-03-31')")
                .setParameter("id", termId).setParameter("org", fx.parentOrgId).setParameter("team", fx.teamId)
                .setParameter("member", member).executeUpdate();
    }

    @Test
    @DisplayName("修繕計画の全読み取り経路（経路台帳 R-repairplan-1〜12）が Matrix 表に載っている")
    void 表に全読み取り経路が載っている() {
        Set<String> ids = new LinkedHashSet<>();
        for (int i = 1; i <= 12; i++) {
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
        });
    }
}
