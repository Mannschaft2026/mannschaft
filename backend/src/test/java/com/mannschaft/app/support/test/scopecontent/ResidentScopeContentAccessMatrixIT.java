package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.resident.entity.ResidentRegistryEntity;
import com.mannschaft.app.resident.repository.ResidentRegistryRepository;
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
import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-W1: 居住者・居室・物件掲示板（resident）の読み取り経路の親チーム上限 Matrix IT（F00 §20.9 AC-0159-25 への寄与）。
 *
 * <p>表: {@code scope_content_matrix/resident.yaml}。非公開チーム（MEMBERS_AND_ABOVE）で、権限あり（ADMIN / DEPUTY_ADMIN / MEMBER）は
 * 従来の許可どおり 2xx、在籍サポーター・GUEST・部外者・他チーム・他組織は部外者と同一応答（status・error.code・error.message）。
 * 居住者・書類・問い合わせは居室由来のスコープで認可する（居室の実在を先に引く既存の順序は変えない）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W1 resident の親チーム上限 Matrix IT（AC-0159-25）")
class ResidentScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    @Autowired private PlatformTransactionManager tm;
    @Autowired private ResidentRegistryRepository residentRepository;

    private Long unitId;
    private Long listingId;
    private Long residentId;
    private Long otherUnitId;
    private Long otherListingId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "resident.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        return switch (value) {
            case "@unit" -> String.valueOf(unitId);
            case "@listing" -> String.valueOf(listingId);
            case "@resident" -> String.valueOf(residentId);
            default -> super.resolveParam(name, value);
        };
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        Long admin = fx.user(ScopeContentFixture.Actor.ADMIN);
        em.createNativeQuery("INSERT INTO dwelling_units (scope_type, team_id, unit_number) VALUES ('TEAM', :team, 'C59-101')")
                .setParameter("team", fx.teamId).executeUpdate();
        unitId = ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()").getSingleResult()).longValue();
        em.createNativeQuery("INSERT INTO property_listings (dwelling_unit_id, listed_by, listing_type, title) "
                + "VALUES (:unit, :admin, 'SALE', '上限試練の物件')")
                .setParameter("unit", unitId).setParameter("admin", admin).executeUpdate();
        listingId = ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()").getSingleResult()).longValue();
        em.createNativeQuery("INSERT INTO dwelling_units (scope_type, team_id, unit_number) VALUES ('TEAM', :team, 'C59-201')")
                .setParameter("team", fx.otherTeamId).executeUpdate();
        otherUnitId = ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()").getSingleResult()).longValue();
        em.createNativeQuery("INSERT INTO property_listings (dwelling_unit_id, listed_by, listing_type, title) "
                + "VALUES (:unit, :admin, 'SALE', '別チームの物件')")
                .setParameter("unit", otherUnitId).setParameter("admin", admin).executeUpdate();
        otherListingId = ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()").getSingleResult()).longValue();
        // 氏名は暗号化コンバータ経由で保存するため、エンティティで作る（native では平文が入って復号に失敗する）
        residentId = residentRepository.saveAndFlush(ResidentRegistryEntity.builder().dwellingUnitId(unitId)
                .residentType("OWNER").lastName("試練").firstName("太郎").moveInDate(LocalDate.of(2020, 4, 1))
                .isPrimary(true).build()).getId();
    }

    @Test
    @DisplayName("居住者・居室・物件掲示板の全読み取り経路（経路台帳 R-resident-1〜7）が Matrix 表に載っている")
    void 表に全読み取り経路が載っている() {
        Set<String> ids = new LinkedHashSet<>();
        for (int i = 1; i <= 7; i++) {
            ids.add("R-resident-" + i);
        }
        assertThat(ScopeContentMatrixTable.load(matrixFile()).ids()).containsExactlyInAnyOrderElementsOf(ids);
    }

    @Test
    @DisplayName("IDOR: 自チームの URL で別チームの居室・物件掲示 ID を引くと不在と同一の応答")
    void 別チームのIDは不在と同一応答() throws Exception {
        for (ScopeContentFixture.Actor actor : new ScopeContentFixture.Actor[]{ScopeContentFixture.Actor.ADMIN,
                ScopeContentFixture.Actor.MEMBER}) {
            assertOtherScopeIdIsConcealed("/api/v1/teams/{teamId}/dwelling-units/{x}", "x", String.valueOf(otherUnitId), actor);
            assertOtherScopeIdIsConcealed("/api/v1/teams/{teamId}/property-listings/{x}", "x",
                    String.valueOf(otherListingId), actor);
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
            String units = "(SELECT id FROM dwelling_units WHERE team_id IN (:team, :other))";
            em.createNativeQuery("DELETE FROM resident_documents WHERE resident_id IN "
                    + "(SELECT id FROM resident_registry WHERE dwelling_unit_id IN " + units + ")")
                    .setParameter("team", fixture.teamId).setParameter("other", fixture.otherTeamId).executeUpdate();
            em.createNativeQuery("DELETE FROM resident_registry WHERE dwelling_unit_id IN " + units)
                    .setParameter("team", fixture.teamId).setParameter("other", fixture.otherTeamId).executeUpdate();
            em.createNativeQuery("DELETE FROM property_listing_inquiries WHERE listing_id IN "
                    + "(SELECT id FROM property_listings WHERE dwelling_unit_id IN " + units + ")")
                    .setParameter("team", fixture.teamId).setParameter("other", fixture.otherTeamId).executeUpdate();
            em.createNativeQuery("DELETE FROM property_listings WHERE dwelling_unit_id IN " + units)
                    .setParameter("team", fixture.teamId).setParameter("other", fixture.otherTeamId).executeUpdate();
            em.createNativeQuery("DELETE FROM dwelling_units WHERE team_id IN (:team, :other)")
                    .setParameter("team", fixture.teamId).setParameter("other", fixture.otherTeamId).executeUpdate();
        });
    }
}
