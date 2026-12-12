package com.mannschaft.app.membership;

import com.mannschaft.app.membership.entity.CheckinLocationEntity;
import com.mannschaft.app.membership.repository.CheckinLocationRepository;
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
 * CMP-261124-0159 PR-W3: 会員証・チェックイン（membership）の親チーム上限 Matrix IT（AC-0159-25 への寄与）。
 *
 * <p>表: {@code scope_content_matrix/membership.yaml}。非公開チームで、権限あり（ADMIN / DEPUTY_ADMIN。拠点一覧は MEMBER も）は
 * 本戦役前どおり 2xx、在籍サポーター・GUEST・部外者・他チーム・他組織は部外者と同一応答。管理者専用の経路は MEMBER が
 * 既存の追加認可どおり 403。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W3 membership の親チーム上限 Matrix IT")
class MembershipScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    @Autowired private CheckinLocationRepository locationRepository;
    @Autowired private PlatformTransactionManager tm;

    private Long locationId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "membership.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        return switch (value) {
            case "@location" -> String.valueOf(locationId);
            default -> super.resolveParam(name, value);
        };
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        locationId = locationRepository.save(CheckinLocationEntity.builder()
                .scopeType(ScopeType.TEAM).scopeId(fx.teamId).name("上限試練の拠点")
                .locationCode("c59-loc-" + System.nanoTime()).locationSecret("c59-secret")
                .isActive(true).autoCompleteReservation(true).createdBy(fx.user(Actor.ADMIN)).build()).getId();
    }

    @org.junit.jupiter.api.AfterEach
    void deleteSeededRows() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> locationRepository.deleteById(locationId));
    }

    @Test
    @DisplayName("membership の全読み取り経路（経路台帳 R-membership-1〜5）が Matrix 表に載っている")
    void 表に全読み取り経路が載っている() {
        assertThat(ScopeContentMatrixTable.load(matrixFile()).ids()).containsExactlyInAnyOrderElementsOf(
                Set.of("R-membership-1", "R-membership-2", "R-membership-3", "R-membership-4", "R-membership-5"));
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }

    @Test
    @DisplayName("在籍なし・ロール残存の元管理者（user_roles の ADMIN だけ）は、拠点 QR・会員証一覧・チェックイン履歴でも部外者と同一応答")
    void 在籍なしの元管理者は管理者専用の読み取りができない() throws Exception {
        Long roleOnly = new TransactionTemplate(tm).execute(t -> RoleOnlyAdminSupport.create(em, fixture.teamId));
        try {
            for (String suffix : List.of("/checkin-locations/" + locationId + "/qr", "/member-cards", "/checkins")) {
                String path = "/api/v1/teams/" + fixture.teamId + suffix;
                Response admin = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, fixture.user(Actor.ADMIN));
                Response actual = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, roleOnly);
                Response outsider = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, fixture.user(Actor.OUTSIDER));
                assertThat(admin.status()).as("%s 現役の ADMIN は本戦役前どおり読める", suffix).isBetween(200, 299);
                assertThat(isRejection(outsider)).as(suffix).isTrue();
                assertThat(sameAsOutsider(actual, outsider)).as("%s 在籍なしの元管理者は部外者と同一応答: actual=%s outsider=%s",
                        suffix, actual, outsider).isTrue();
            }
        } finally {
            new TransactionTemplate(tm).executeWithoutResult(t -> RoleOnlyAdminSupport.delete(em, roleOnly));
        }
    }

    @Test
    @DisplayName("PR-Z: 管理者ロールを兼ねる SYSTEM_ADMIN（在籍なし）は、拠点 QR・会員証一覧・チェックイン履歴を本戦役前どおり読める（区分 (a)。ロールだけの元管理者は部外者と同一応答のまま）")
    void 管理者ロールを兼ねるSYSTEM_ADMINは本戦役前どおり読める() throws Exception {
        Long sysAdmin = new TransactionTemplate(tm).execute(t -> RoleOnlyAdminSupport.createSystemAdmin(em, fixture.teamId));
        Long roleOnly = new TransactionTemplate(tm).execute(t -> RoleOnlyAdminSupport.create(em, fixture.teamId));
        try {
            for (String path : List.of("/checkin-locations/" + locationId + "/qr", "/member-cards", "/checkins").stream().map(s -> "/api/v1/teams/" + fixture.teamId + s).toList()) {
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
