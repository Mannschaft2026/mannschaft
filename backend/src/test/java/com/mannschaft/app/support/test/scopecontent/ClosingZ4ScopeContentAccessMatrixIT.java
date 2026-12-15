package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.skill.entity.MemberSkillEntity;
import com.mannschaft.app.skill.repository.MemberSkillRepository;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-Z4: 締めで残った経路の親チーム上限 Matrix IT（AC-0159-25・F00 §20.5.7）。
 *
 * <p>表: {@code scope_content_matrix/closing_z4.yaml}。管理者・権限の判定が user_roles だけを見ていた読み取り（行動メモ・管理モジュール・
 * 監査ログ・連絡先・ポイントのスタッフ向け・資格の一覧）に上限を AND した。帰省予定は既存の判定（role_kind=MEMBER の在籍必須）で上限の内側。非公開チームでは
 * 正式メンバー以上だけが既存の認可どおり読め、在籍サポーター・ゲスト・部外者・他チーム・他組織・ロールだけ残った元管理者・非在籍の
 * 親組織 ADMIN は部外者と同一応答。Z4 で新しく上限を付けた入口は、docs/security/03 §3.6（#4965）に従い運用管理者（SYSTEM_ADMIN）も免除しない。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-Z4 締めで残った経路の親チーム上限 Matrix IT")
class ClosingZ4ScopeContentAccessMatrixIT extends AbstractW10ScopeContentMatrixIT {

    private static final Set<String> ROUTES = Set.of("R-actionmemo-1", "R-admin-1", "R-auth-1", "R-contact-1",
            "R-loyalty-2", "R-loyalty-3", "R-loyalty-4", "R-loyalty-5", "R-returnstayplan-1", "R-returnstayplan-2",
            "R-skill-1", "R-skill-2", "R-skill-3", "R-skill-4", "R-skill-5", "R-skill-6", "R-skill-7");

    @Autowired private MemberSkillRepository memberSkillRepository;
    @Autowired private PlatformTransactionManager tm;

    private Long skillId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "closing_z4.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        return switch (value) {
            case "@member" -> String.valueOf(fixture.user(Actor.MEMBER));
            case "@skill" -> String.valueOf(skillId);
            default -> super.resolveParam(name, value);
        };
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        // 資格の所有者は MEMBER（本人・管理者が読め、それ以外は秘匿の 404）
        skillId = memberSkillRepository.saveAndFlush(MemberSkillEntity.builder()
                .userId(fx.user(Actor.MEMBER)).scopeType("TEAM").scopeId(fx.teamId).name("上限試練の資格").build())
                .getId();
        seedRoleOnlyAdmin(fx);
    }

    @AfterEach
    void deleteSeededRows() {
        if (skillId != null) {
            new TransactionTemplate(tm).executeWithoutResult(t -> memberSkillRepository.deleteById(skillId));
        }
    }

    @Test
    @DisplayName("PR-Z4 の経路（経路台帳の 17 行）が Matrix 表に載っている")
    void 表に経路が載っている() {
        assertThat(ScopeContentMatrixTable.load(matrixFile()).ids()).containsExactlyInAnyOrderElementsOf(ROUTES);
    }

    @TestFactory
    @DisplayName("ロールだけ残った元管理者・非在籍の親組織 ADMIN は部外者と同一応答")
    Stream<DynamicTest> ロールだけ残った元管理者と親組織ADMINは部外者と同一() {
        return roleOnlyAdminAndParentOrgAdminAreOutsiders(ROUTES);
    }

    @Test
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）でも帰省予定は本戦役前どおり: 正式メンバーは 2xx、在籍サポーターは部外者と同一の拒否（role_kind=MEMBER の在籍が必須の既存判定）")
    void 公開チームの帰省予定は本戦役前どおり() throws Exception {
        setTeamVisibility("SUPPORTERS_AND_ABOVE");
        String member = String.valueOf(fixture.user(Actor.MEMBER));
        for (String path : List.of("/api/v1/teams/" + fixture.teamSlug + "/members/" + member + "/return-stay-plans",
                "/api/v1/teams/" + fixture.teamSlug + "/members/return-stay-plans?memberIds=" + member)) {
            Response ok = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, fixture.user(Actor.MEMBER));
            assertThat(ok.status()).as("%s 公開チームの正式メンバー: %s", path, ok).isBetween(200, 299);
            Response supporter = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, fixture.user(Actor.SUPPORTER));
            Response outsider = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, fixture.user(Actor.OUTSIDER));
            assertThat(isRejection(outsider)).as("%s 部外者は拒否: %s", path, outsider).isTrue();
            assertThat(sameAsOutsider(supporter, outsider)).as("%s 公開チームの在籍サポーターも以前どおり拒否: actual=%s outsider=%s",
                    path, supporter, outsider).isTrue();
        }
    }

    @Test
    @DisplayName("行動メモ: 利用停止（FROZEN）・論理削除の管理者は、有効な JWT と管理者ロールが残っていても公開チーム・非公開チームとも 403 で WORK メモを読めない（有効な管理者は 2xx、非管理職は従来どおり ACTION_MEMO_024）")
    void 行動メモは利用停止と論理削除の管理者を拒否する() throws Exception {
        String path = "/api/v1/teams/" + fixture.teamId + "/members/" + fixture.user(Actor.MEMBER) + "/action-memos";
        Long admin = fixture.user(Actor.ADMIN);
        for (String visibility : List.of("SUPPORTERS_AND_ABOVE", "MEMBERS_AND_ABOVE")) {
            setTeamVisibility(visibility);
            assertThat(RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, admin).status())
                    .as("%s 有効な管理者は 2xx", visibility).isBetween(200, 299);
            Response nonManager = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, fixture.user(Actor.MEMBER));
            assertThat(nonManager.status()).as("%s 非管理職: %s", visibility, nonManager).isEqualTo(403);
            assertThat(nonManager.code()).as(visibility).isEqualTo("ACTION_MEMO_024");
            for (String state : List.of("FROZEN", "DELETED")) {
                new TransactionTemplate(tm).executeWithoutResult(t -> em.createNativeQuery("DELETED".equals(state)
                                ? "UPDATE users SET deleted_at = UTC_TIMESTAMP() WHERE id = :id"
                                : "UPDATE users SET status = 'FROZEN' WHERE id = :id")
                        .setParameter("id", admin).executeUpdate());
                try {
                    Response r = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, admin);
                    assertThat(r.status()).as("%s %s の管理者は拒否: %s", visibility, state, r).isEqualTo(403);
                    assertThat(r.body()).as("%s %s", visibility, state).doesNotContain("\"data\"");
                } finally {
                    new TransactionTemplate(tm).executeWithoutResult(t -> em.createNativeQuery(
                                    "UPDATE users SET status = 'ACTIVE', deleted_at = NULL WHERE id = :id")
                            .setParameter("id", admin).executeUpdate());
                }
            }
        }
    }

    @Test
    @DisplayName("§3.6 に従い運用管理者は業務データを読めない: 管理者ロールを兼ねる在籍なしの SYSTEM_ADMIN は、非公開チームの行動メモ・監査ログ・管理モジュールで部外者と同一応答（docs/security/03 §3.6・#4965）")
    void 運用管理者は業務データを読めない() throws Exception {
        Long sysAdmin = new TransactionTemplate(tm).execute(t -> {
            Long id = RoleOnlyAdminSupport.create(em, fixture.teamId);
            com.mannschaft.app.support.test.MembershipTestHelper.insertUserRole(em, id, "SYSTEM_ADMIN", null, null);
            em.flush();
            return id;
        });
        try {
            String member = String.valueOf(fixture.user(Actor.MEMBER));
            for (String path : List.of("/api/v1/teams/" + fixture.teamId + "/members/" + member + "/action-memos",
                    "/api/v1/teams/" + fixture.teamId + "/audit-logs", "/api/v1/teams/" + fixture.teamId + "/admin/modules")) {
                Response r = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, sysAdmin);
                Response outsider = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, fixture.user(Actor.OUTSIDER));
                assertThat(isRejection(outsider)).as("%s 部外者は拒否: %s", path, outsider).isTrue();
                assertThat(sameAsOutsider(r, outsider)).as("%s 運用管理者は部外者と同一応答: actual=%s outsider=%s",
                        path, r, outsider).isTrue();
            }
        } finally {
            new TransactionTemplate(tm).executeWithoutResult(t -> RoleOnlyAdminSupport.delete(em, sysAdmin));
        }
    }
}
