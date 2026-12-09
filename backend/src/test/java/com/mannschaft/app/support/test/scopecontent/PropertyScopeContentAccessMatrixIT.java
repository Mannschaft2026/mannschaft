package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.property.WorkPackageVisibility;
import com.mannschaft.app.property.WorkType;
import com.mannschaft.app.property.entity.PropertyWorkPackageEntity;
import com.mannschaft.app.property.entity.VendorEntity;
import com.mannschaft.app.property.repository.PropertyWorkPackageRepository;
import com.mannschaft.app.property.repository.VendorRepository;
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
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-W1: 物件（F09.13 修繕履歴・業者）の読み取り経路の親チーム上限 Matrix IT（F00 §20.9 AC-0159-25 への寄与）。
 *
 * <p>表: {@code scope_content_matrix/property.yaml}。経路変数が {@code {scope}/{scopeId}} 形式の経路で、チームは
 * {@code /teams/{teamId}}。非公開チーム（MEMBERS_AND_ABOVE）で、権限あり（ADMIN / DEPUTY_ADMIN / MEMBER）は従来の許可どおり 2xx、
 * 在籍サポーター・GUEST・部外者・他チーム・他組織は部外者と同一応答。別チームの履歴パッケージ ID を引いた応答は不在と同一。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W1 property の親チーム上限 Matrix IT（AC-0159-25）")
class PropertyScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    @Autowired private PlatformTransactionManager tm;
    @Autowired private VendorRepository vendorRepository;
    @Autowired private PropertyWorkPackageRepository packageRepository;

    private Long packageId;
    private Long vendorId;
    private Long otherPackageId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "property.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        return switch (value) {
            case "@package" -> String.valueOf(packageId);
            case "@vendor" -> String.valueOf(vendorId);
            default -> super.resolveParam(name, value);
        };
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        Long admin = fx.user(ScopeContentFixture.Actor.ADMIN);
        // 公開範囲は PUBLIC_MASKED（SUPPORTER も閲覧可・金額マスク）。MEMBERS_ONLY だと、公開チームでも SUPPORTER は
        // 本戦役前からのマスキング規則（PropertyWorkPackageMaskingService §5.5）で PROPERTY_002 になり、上限とは無関係に拒否される
        // 必須列・既定値（@Builder.Default）を満たすため、ネイティブ SQL ではなくエンティティ経由で保存する
        vendorId = vendorRepository.saveAndFlush(VendorEntity.builder().scopeType("TEAM").scopeId(fx.teamId)
                .name("c59 上限試練の業者").createdBy(admin).build()).getId();
        packageId = pkg(fx.teamId, admin, "上限試練の履歴");
        otherPackageId = pkg(fx.otherTeamId, admin, "別チームの履歴");
    }

    private Long pkg(Long team, Long admin, String title) {
        return packageRepository.saveAndFlush(PropertyWorkPackageEntity.builder().scopeType("TEAM").scopeId(team)
                .workType(WorkType.REPAIR).title(title).visibility(WorkPackageVisibility.PUBLIC_MASKED)
                .createdBy(admin).build()).getId();
    }

    @Test
    @DisplayName("物件（修繕履歴・業者）の全読み取り経路（経路台帳 R-property-1〜10）が Matrix 表に載っている")
    void 表に全読み取り経路が載っている() {
        Set<String> ids = new LinkedHashSet<>();
        for (int i = 1; i <= 10; i++) {
            ids.add("R-property-" + i);
        }
        assertThat(ScopeContentMatrixTable.load(matrixFile()).ids()).containsExactlyInAnyOrderElementsOf(ids);
    }

    @Test
    @DisplayName("IDOR: 自チームの URL で別チームの履歴パッケージ ID を引くと不在と同一の応答")
    void 別チームのIDは不在と同一応答() throws Exception {
        for (ScopeContentFixture.Actor actor : new ScopeContentFixture.Actor[]{ScopeContentFixture.Actor.ADMIN,
                ScopeContentFixture.Actor.MEMBER}) {
            assertOtherScopeIdIsConcealed("/api/v1/teams/{teamId}/property-history/{x}", "x",
                    String.valueOf(otherPackageId), actor);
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
            em.createNativeQuery("DELETE FROM property_work_packages WHERE scope_type = 'TEAM' AND scope_id IN (:team, :other)")
                    .setParameter("team", fixture.teamId).setParameter("other", fixture.otherTeamId).executeUpdate();
            em.createNativeQuery("DELETE FROM vendors WHERE scope_type = 'TEAM' AND scope_id IN (:team, :other)")
                    .setParameter("team", fixture.teamId).setParameter("other", fixture.otherTeamId).executeUpdate();
        });
    }
}
