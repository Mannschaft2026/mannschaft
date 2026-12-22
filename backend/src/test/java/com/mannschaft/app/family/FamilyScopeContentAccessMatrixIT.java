package com.mannschaft.app.family;

import com.mannschaft.app.family.entity.ShoppingListEntity;
import com.mannschaft.app.family.entity.UserCareLinkEntity;
import com.mannschaft.app.family.repository.ShoppingListRepository;
import com.mannschaft.app.family.repository.UserCareLinkRepository;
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
 * CMP-261124-0159 PR-W3: 家族（family）の親チーム上限 Matrix IT（AC-0159-25 への寄与）。
 *
 * <p>表: {@code scope_content_matrix/family.yaml}。非公開チーム（MEMBERS_AND_ABOVE）で、権限あり（ADMIN / DEPUTY_ADMIN / MEMBER）は
 * 本戦役前どおり 2xx、在籍サポーター・GUEST・部外者・他チーム・他組織は部外者と同一応答（status・error.code・error.message）。
 * プレゼンス統計は管理者専用で、MEMBER は既存の追加認可どおり 403。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W3 family の親チーム上限 Matrix IT")
class FamilyScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    @Autowired private ShoppingListRepository shoppingListRepository;
    @Autowired private UserCareLinkRepository careLinkRepository;
    @Autowired private PlatformTransactionManager tm;

    private Long listId;
    private Long careLinkId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "family.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        return switch (value) {
            case "@list" -> String.valueOf(listId);
            default -> super.resolveParam(name, value);
        };
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        listId = shoppingListRepository.save(ShoppingListEntity.builder()
                .teamId(fx.teamId).name("上限試練の買い物リスト").isTemplate(false)
                .status(ShoppingListStatus.ACTIVE).createdBy(fx.user(Actor.ADMIN)).build()).getId();
        // ケア対象者=MEMBER、見守り者=部外者（チーム非所属の保護者）。チームの中身ではない当事者本人の設定の確認に使う
        careLinkId = careLinkRepository.save(UserCareLinkEntity.builder()
                .careRecipientUserId(fx.user(Actor.MEMBER)).watcherUserId(fx.user(Actor.OUTSIDER))
                .careCategory(CareCategory.MINOR).relationship(CareRelationship.PARENT)
                .status(CareLinkStatus.ACTIVE).invitedBy(CareLinkInvitedBy.CARE_RECIPIENT)
                .createdBy(fx.user(Actor.MEMBER)).build()).getId();
    }

    @org.junit.jupiter.api.AfterEach
    void deleteSeededRows() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            shoppingListRepository.deleteById(listId);
            careLinkRepository.deleteById(careLinkId);
        });
    }

    @Test
    @DisplayName("family の全読み取り経路（経路台帳 R-family-1〜12・14）が Matrix 表に載っている")
    void 表に全読み取り経路が載っている() {
        assertThat(ScopeContentMatrixTable.load(matrixFile()).ids()).containsExactlyInAnyOrderElementsOf(
                Set.of("R-family-1", "R-family-2", "R-family-3", "R-family-4", "R-family-5", "R-family-6",
                        "R-family-7", "R-family-8", "R-family-9", "R-family-10", "R-family-11", "R-family-12",
                        "R-family-14"));
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }

    @Test
    @DisplayName("在籍なし・ロール残存の元管理者（user_roles の ADMIN だけ）は、管理者専用のプレゼンス統計でも部外者と同一応答")
    void 在籍なしの元管理者はプレゼンス統計を読めない() throws Exception {
        Long roleOnly = new TransactionTemplate(tm).execute(t -> RoleOnlyAdminSupport.create(em, fixture.teamId));
        try {
            String path = "/api/v1/teams/" + fixture.teamId + "/presence/stats";
            Response expectedAdmin = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, fixture.user(Actor.ADMIN));
            Response actual = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, roleOnly);
            Response outsider = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, fixture.user(Actor.OUTSIDER));
            assertThat(expectedAdmin.status()).as("現役の ADMIN は本戦役前どおり読める").isBetween(200, 299);
            assertThat(isRejection(outsider)).isTrue();
            assertThat(sameAsOutsider(actual, outsider)).as("在籍なしの元管理者は部外者と同一応答: actual=%s outsider=%s",
                    actual, outsider).isTrue();
        } finally {
            new TransactionTemplate(tm).executeWithoutResult(t -> RoleOnlyAdminSupport.delete(em, roleOnly));
        }
    }

    @Test
    @DisplayName("R-family-13: ケア通知上書きは当事者本人の設定でありチームの中身ではない。非公開チームでも当事者（非所属の保護者を含む）は読め、当事者以外は全区分が同一応答（FAMILY_030）")
    void ケア通知上書きは当事者本人の設定でチームの上限の対象外() throws Exception {
        String path = "/api/v1/teams/" + fixture.teamId + "/care-overrides/" + careLinkId;
        for (Actor party : List.of(Actor.MEMBER, Actor.OUTSIDER)) {
            Response r = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, fixture.user(party));
            assertThat(r.status()).as("当事者 %s は非公開チームでも自分の設定を読める: %s", party, r).isBetween(200, 299);
        }
        Response nonParty = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, fixture.user(Actor.OTHER_ORG_MEMBER));
        assertThat(nonParty.status()).as("当事者以外は 403: %s", nonParty).isEqualTo(403);
        assertThat(nonParty.code()).isEqualTo("FAMILY_030");
        for (Actor other : List.of(Actor.ADMIN, Actor.DEPUTY_ADMIN, Actor.SUPPORTER, Actor.GUEST,
                Actor.OTHER_TEAM_MEMBER)) {
            Response r = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, fixture.user(other));
            assertThat(sameAsOutsider(r, nonParty)).as("%s（当事者ではない）は当事者以外と同一応答: %s", other, r).isTrue();
        }
    }

    @Test
    @DisplayName("PR-Z: 管理者ロールを兼ねる SYSTEM_ADMIN（在籍なし）は、プレゼンス統計を本戦役前どおり読める（区分 (a)。ロールだけの元管理者は部外者と同一応答のまま）")
    void 管理者ロールを兼ねるSYSTEM_ADMINは本戦役前どおり読める() throws Exception {
        Long sysAdmin = new TransactionTemplate(tm).execute(t -> RoleOnlyAdminSupport.createSystemAdmin(em, fixture.teamId));
        Long roleOnly = new TransactionTemplate(tm).execute(t -> RoleOnlyAdminSupport.create(em, fixture.teamId));
        try {
            for (String path : List.of("/api/v1/teams/" + fixture.teamId + "/presence/stats")) {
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
