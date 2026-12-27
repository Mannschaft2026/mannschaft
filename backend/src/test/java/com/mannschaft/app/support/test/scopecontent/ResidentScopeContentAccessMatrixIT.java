package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.resident.entity.DwellingUnitEntity;
import com.mannschaft.app.resident.entity.PropertyListingEntity;
import com.mannschaft.app.resident.entity.ResidentRegistryEntity;
import com.mannschaft.app.resident.repository.DwellingUnitRepository;
import com.mannschaft.app.resident.repository.PropertyListingRepository;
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
 * <p>表: {@code scope_content_matrix/resident.yaml}。非公開チーム（MEMBERS_AND_ABOVE）で、権限あり（管理者と、物件掲示の一覧・詳細の MEMBER）は 2xx、在籍サポーター・GUEST・部外者・他チーム・他組織は部外者と同一応答（status・error.code・error.message）。
 * 居住者・書類・問い合わせも URL のチームへの在籍を最初に確かめるので、対象の有無が分からない（CMP-261226-0545）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W1 resident の親チーム上限 Matrix IT（AC-0159-25）")
class ResidentScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    @Autowired private PlatformTransactionManager tm;
    @Autowired private ResidentRegistryRepository residentRepository;
    @Autowired private DwellingUnitRepository dwellingUnitRepository;
    @Autowired private PropertyListingRepository listingRepository;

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
        // 必須列・既定値（@Builder.Default）を満たすため、ネイティブ SQL ではなくエンティティ経由で保存する。
        // 氏名は暗号化コンバータ経由で保存する
        unitId = unit(fx.teamId, "C59-101");
        listingId = listing(unitId, admin, "上限試練の物件");
        residentId = residentRepository.saveAndFlush(ResidentRegistryEntity.builder().dwellingUnitId(unitId)
                .residentType("OWNER").lastName("試練").firstName("太郎").moveInDate(LocalDate.of(2020, 4, 1))
                .isPrimary(true).build()).getId();
        otherUnitId = unit(fx.otherTeamId, "C59-201");
        otherListingId = listing(otherUnitId, admin, "別チームの物件");
    }

    private Long unit(Long team, String number) {
        return dwellingUnitRepository.saveAndFlush(DwellingUnitEntity.builder().scopeType("TEAM").teamId(team)
                .unitNumber(number).build()).getId();
    }

    private Long listing(Long unit, Long listedBy, String title) {
        return listingRepository.saveAndFlush(PropertyListingEntity.builder().dwellingUnitId(unit).listedBy(listedBy)
                .listingType("SALE").title(title).build()).getId();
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
            assertOtherScopeIdIsConcealed("/api/v1/teams/{teamId}/dwelling-units/{x}/residents", "x",
                    String.valueOf(otherUnitId), actor);
            assertOtherScopeIdIsConcealed("/api/v1/teams/{teamId}/property-listings/{x}/inquiries", "x",
                    String.valueOf(otherListingId), actor);
        }
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一（AC-0159-25）")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }

    @TestFactory
    @DisplayName("在籍を失ってロールだけ残った元管理者は、全経路で部外者と同一応答")
    Stream<DynamicTest> 元管理者は部外者と同じ() {
        return roleOnlyAdminIsConcealed();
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
