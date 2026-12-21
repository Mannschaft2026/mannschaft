package com.mannschaft.app.member;

import com.mannschaft.app.member.entity.TeamPageEntity;
import com.mannschaft.app.member.repository.TeamPageRepository;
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
 * CMP-261124-0159 PR-W3: メンバー紹介ページ・プロフィール項目の定義（member。/api/v1/team/**）の親チーム上限 Matrix IT
 * （AC-0159-25 への寄与）。
 *
 * <p>表: {@code scope_content_matrix/_member.yaml}（経路台帳の対象外のパス）。非公開チームで、権限あり（ADMIN / DEPUTY_ADMIN / MEMBER）は
 * 本戦役前どおり 2xx、在籍サポーター・GUEST・部外者・他チーム・他組織は部外者と同一応答。ページ詳細・セクションは
 * 存在秘匿の 404（PAGE_NOT_FOUND）、一覧・項目定義は 403（COMMON_002）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W3 member の親チーム上限 Matrix IT")
class MemberScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    @Autowired private TeamPageRepository pageRepository;
    @Autowired private PlatformTransactionManager tm;

    private Long pageId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "_member.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        return switch (value) {
            case "@page" -> String.valueOf(pageId);
            default -> super.resolveParam(name, value);
        };
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        pageId = pageRepository.save(TeamPageEntity.builder().teamId(fx.teamId).title("上限試練のページ")
                .slug("c59-page-" + System.nanoTime()).pageType(PageType.MAIN).build()).getId();
    }

    @org.junit.jupiter.api.AfterEach
    void deleteSeededRows() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> pageRepository.deleteById(pageId));
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }

    @Test
    @DisplayName("在籍なし・ロール残存の元管理者（user_roles の ADMIN だけ）は、ページ詳細・セクション一覧でも部外者と同一応答（管理者の高速パスにも上限を AND）")
    void 在籍なしの元管理者はページを読めない() throws Exception {
        Long roleOnly = new TransactionTemplate(tm).execute(t -> RoleOnlyAdminSupport.create(em, fixture.teamId));
        try {
            for (String path : List.of("/api/v1/team/pages/" + pageId, "/api/v1/team/pages/" + pageId + "/sections")) {
                Response admin = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, fixture.user(Actor.ADMIN));
                Response actual = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, roleOnly);
                Response outsider = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, fixture.user(Actor.OUTSIDER));
                assertThat(admin.status()).as("%s 現役の ADMIN は本戦役前どおり読める", path).isBetween(200, 299);
                assertThat(isRejection(outsider)).as(path).isTrue();
                assertThat(sameAsOutsider(actual, outsider)).as("%s 在籍なしの元管理者は部外者と同一応答: actual=%s outsider=%s",
                        path, actual, outsider).isTrue();
            }
        } finally {
            new TransactionTemplate(tm).executeWithoutResult(t -> RoleOnlyAdminSupport.delete(em, roleOnly));
        }
    }
}
