package com.mannschaft.app.memberinfo;

import com.mannschaft.app.support.test.scopecontent.AbstractScopeContentAccessMatrixIT;
import com.mannschaft.app.support.test.scopecontent.RoleOnlyAdminSupport;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.ScopeContentMatrixTable;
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
 * CMP-261124-0159 PR-W3: メンバー情報（memberinfo）の親チーム上限 Matrix IT（AC-0159-25 への寄与）。
 *
 * <p>表: {@code scope_content_matrix/memberinfo.yaml}。非公開チームで、権限あり（ADMIN / DEPUTY_ADMIN / MEMBER）は本戦役前どおり 2xx、
 * 在籍サポーター・GUEST・部外者・他チーム・他組織は部外者と同一応答。回答状況（管理者専用）は MEMBER が既存の追加認可どおり 403。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W3 memberinfo の親チーム上限 Matrix IT")
class MemberinfoScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    @Autowired private PlatformTransactionManager tm;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "memberinfo.yaml");
    }

    @Test
    @DisplayName("memberinfo の全読み取り経路（経路台帳 R-memberinfo-1〜3）が Matrix 表に載っている")
    void 表に全読み取り経路が載っている() {
        assertThat(ScopeContentMatrixTable.load(matrixFile()).ids()).containsExactlyInAnyOrderElementsOf(
                Set.of("R-memberinfo-1", "R-memberinfo-2", "R-memberinfo-3"));
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }

    @Test
    @DisplayName("在籍なし・ロール残存の元管理者（user_roles の ADMIN だけ）は、管理者専用の回答状況でも部外者と同一応答")
    void 在籍なしの元管理者は回答状況を読めない() throws Exception {
        Long roleOnly = new TransactionTemplate(tm).execute(t -> RoleOnlyAdminSupport.create(em, fixture.teamId));
        try {
            String path = "/api/v1/teams/" + fixture.teamId + "/member-info/responses/status";
            Response admin = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, fixture.user(Actor.ADMIN));
            Response actual = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, roleOnly);
            Response outsider = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, fixture.user(Actor.OUTSIDER));
            assertThat(admin.status()).as("現役の ADMIN は本戦役前どおり読める").isBetween(200, 299);
            assertThat(isRejection(outsider)).isTrue();
            assertThat(sameAsOutsider(actual, outsider)).as("在籍なしの元管理者は部外者と同一応答: actual=%s outsider=%s",
                    actual, outsider).isTrue();
        } finally {
            new TransactionTemplate(tm).executeWithoutResult(t -> RoleOnlyAdminSupport.delete(em, roleOnly));
        }
    }

    @Test
    @DisplayName("PR-Z: 管理者ロールを兼ねる SYSTEM_ADMIN（在籍なし）は、回答状況を本戦役前どおり読める（区分 (a)。ロールだけの元管理者は部外者と同一応答のまま）")
    void 管理者ロールを兼ねるSYSTEM_ADMINは本戦役前どおり読める() throws Exception {
        Long sysAdmin = new TransactionTemplate(tm).execute(t -> RoleOnlyAdminSupport.createSystemAdmin(em, fixture.teamId));
        Long roleOnly = new TransactionTemplate(tm).execute(t -> RoleOnlyAdminSupport.create(em, fixture.teamId));
        try {
            for (String path : List.of("/api/v1/teams/" + fixture.teamId + "/member-info/responses/status")) {
                Response actual = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, sysAdmin);
                assertThat(actual.status()).as("%s SYSTEM_ADMIN は本戦役前どおり読める: %s", path, actual).isBetween(200, 299);
                Response stale = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, roleOnly);
                Response outsider = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, fixture.user(Actor.OUTSIDER));
                assertThat(sameAsOutsider(stale, outsider)).as("%s ロールだけの元管理者は部外者と同一応答: actual=%s outsider=%s",
                        path, stale, outsider).isTrue();
            }
        } finally {
            new TransactionTemplate(tm).executeWithoutResult(t -> {
                RoleOnlyAdminSupport.delete(em, sysAdmin);
                RoleOnlyAdminSupport.delete(em, roleOnly);
            });
        }
    }
}
