package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.service.entity.ServiceRecordEntity;
import com.mannschaft.app.service.entity.ServiceRecordSettingsEntity;
import com.mannschaft.app.service.entity.ServiceRecordTemplateEntity;
import com.mannschaft.app.service.repository.ServiceRecordRepository;
import com.mannschaft.app.service.repository.ServiceRecordSettingsRepository;
import com.mannschaft.app.service.repository.ServiceRecordTemplateRepository;

import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.ScopeContentMatrixTable.Route;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-W6: サービス履歴（一覧・詳細・メンバー履歴・サマリー・エクスポート・項目・設定・テンプレート）の
 * 親チーム上限 Matrix IT（F00 §20.5.2 service 行）。
 *
 * <p>非公開チーム（{@code MEMBERS_AND_ABOVE}）では ADMIN / DEPUTY_ADMIN / MEMBER だけが読める。在籍サポーター（是正前データ）・
 * ゲスト・部外者・他チーム・他組織・在籍を失って ADMIN ロールだけ残った人は、部外者と同一の 403（COMMON_002）。
 * 詳細系は認可を存在確認より先に行うため、権限なしの区分には対象の有無が漏れない。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W6 service の親チーム上限 Matrix IT")
class ServiceScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    @Autowired private ServiceRecordRepository recordRepository;
    @Autowired private ServiceRecordTemplateRepository templateRepository;
    @Autowired private ServiceRecordSettingsRepository settingsRepository;
    @Autowired private PlatformTransactionManager tm;

    /** 別チームのサービス記録・テンプレート（URL のチームで引いても不在と同一応答であることの検証用）。 */
    private Long otherTeamRecordId;
    private Long otherTeamTemplateId;
    /** 機能設定の行（保存済みの行を読む経路を検証する。行が無いときは getSettings が保存せず初期値を返す）。 */
    private Long settingsId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "service.yaml");
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        otherTeamRecordId = recordRepository.saveAndFlush(ServiceRecordEntity.builder()
                .teamId(fx.otherTeamId)
                .memberUserId(fx.user(Actor.OTHER_TEAM_MEMBER))
                .serviceDate(LocalDate.now())
                .title("他チームの記録")
                .build()).getId();
        otherTeamTemplateId = templateRepository.saveAndFlush(ServiceRecordTemplateEntity.builder()
                .teamId(fx.otherTeamId)
                .name("他チームのテンプレート")
                .createdBy(fx.user(Actor.OTHER_TEAM_MEMBER))
                .build()).getId();
        settingsId = settingsRepository.saveAndFlush(ServiceRecordSettingsEntity.builder()
                .teamId(fx.teamId)
                .build()).getId();
    }

    /** 基底の後始末（フィクスチャ削除）より先に走る。 */
    @AfterEach
    void deleteSeededData() {
        if (fixture == null || otherTeamRecordId == null || otherTeamTemplateId == null || settingsId == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            em.createNativeQuery("DELETE FROM service_records WHERE id = :id")
                    .setParameter("id", otherTeamRecordId).executeUpdate();
            em.createNativeQuery("DELETE FROM service_record_templates WHERE id = :id")
                    .setParameter("id", otherTeamTemplateId).executeUpdate();
            em.createNativeQuery("DELETE FROM service_record_settings WHERE id = :id")
                    .setParameter("id", settingsId).executeUpdate();
        });
    }

    private Long otherTeamTargetId(String name) {
        return name.startsWith("テンプレート") ? otherTeamTemplateId : otherTeamRecordId;
    }

    @TestFactory
    @DisplayName("他チームのサービス記録・テンプレートの ID を URL のチームで引いても、不在の ID と同一応答（IDOR）")
    Stream<DynamicTest> 他チームのIDはURLのチームで引いても不在と同一応答() {
        List<DynamicTest> tests = new ArrayList<>();
        for (String[] target : new String[][]{
                {"記録詳細", "/api/v1/teams/{teamId}/service-records/{targetId}"},
                {"テンプレート詳細", "/api/v1/teams/{teamId}/service-records/templates/{targetId}"}}) {
            for (Actor actor : List.of(Actor.ADMIN, Actor.DEPUTY_ADMIN, Actor.MEMBER)) {
                tests.add(DynamicTest.dynamicTest(target[0] + " " + actor, () -> {
                    Response other = perform(new Route("IDOR", "GET", target[1],
                            Map.of("targetId", String.valueOf(otherTeamTargetId(target[0]))), Map.of()), actor);
                    Response absent = perform(new Route("IDOR", "GET", target[1],
                            Map.of("targetId", "987654321"), Map.of()), actor);
                    assertThat(other.status()).as("%s %s 他チームの ID は不在扱い: %s", target[0], actor, other)
                            .isEqualTo(404);
                    assertThat(sameAsOutsider(other, absent))
                            .as("%s %s 他チームの ID は不在の ID と同一応答: other=%s absent=%s", target[0], actor, other, absent)
                            .isTrue();
                }));
            }
        }
        return tests.stream();
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }

    @TestFactory
    @DisplayName("在籍なし・ADMIN ロールだけ残った人は部外者と同一応答")
    Stream<DynamicTest> 在籍なしのロールだけの管理者は部外者と同一応答() {
        return roleOnlyAdminIsConcealed();
    }
}
