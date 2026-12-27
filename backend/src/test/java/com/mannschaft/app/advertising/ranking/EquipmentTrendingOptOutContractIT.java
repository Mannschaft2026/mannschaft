package com.mannschaft.app.advertising.ranking;

import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.advertising.AdPlacement;
import com.mannschaft.app.advertising.AffiliateProvider;
import com.mannschaft.app.advertising.entity.AffiliateConfigEntity;
import com.mannschaft.app.advertising.ranking.entity.EquipmentRankingEntity;
import com.mannschaft.app.advertising.ranking.repository.EquipmentRankingRepository;
import com.mannschaft.app.advertising.repository.AffiliateConfigRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.TeamScopeFixture;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * F09.12 データ提供の停止・再開の画面契約（実 Security・実 MySQL・キャッシュ有効）。
 *
 * <p>テストの CacheManager はメモリ上の実装で実際に効く。同じ取得を停止・再開の前後で繰り返し、
 * 古い {@code optOut} が残らないことまで確かめる。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("F09.12 備品トレンドの画面契約（停止状態・未集計）")
class EquipmentTrendingOptOutContractIT extends AbstractMySqlIntegrationTest {

    private static final String TRENDING = "/api/v1/teams/{teamId}/equipment/trending";
    private static final String TEMPLATE = "soccer_youth";

    @Autowired private MockMvc mockMvc;
    @Autowired private EquipmentRankingRepository rankingRepository;
    @Autowired private AffiliateConfigRepository affiliateConfigRepository;
    @Autowired private FeatureFlagRepository featureFlagRepository;
    @Autowired private CacheManager cacheManager;
    @PersistenceContext private EntityManager em;

    private TeamScopeFixture fx;

    @BeforeEach
    @AfterEach
    void clearCaches() {
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
        Cache trending = cacheManager.getCache("equipment:trending");
        if (trending != null) {
            trending.clear();
        }
    }

    @Test
    @DisplayName("機能フラグが無効でも、停止 → 取得 → 再開 → 取得で optOut が true → false と正しく変わる")
    void featureDisabled() throws Exception {
        fx = new TeamScopeFixture(em, TEMPLATE);
        assertOptOutCycle(null);
    }

    @Test
    @DisplayName("template が未設定でも、停止 → 取得 → 再開 → 取得で optOut が true → false と正しく変わる")
    void templateMissing() throws Exception {
        fx = new TeamScopeFixture(em, null);
        enableFeature();
        assertOptOutCycle(null);
    }

    @Test
    @DisplayName("未集計: エラーにせず 200 で teamTemplate・optOut・空の ranking・calculatedAt=null を返す")
    void rankingNotCalculated() throws Exception {
        fx = new TeamScopeFixture(em, TEMPLATE);
        enableFeature();
        rankingRepository.deleteAllInBatch();
        assertOptOutCycle(TEMPLATE);
    }

    @Test
    @DisplayName("未集計の結果はキャッシュしない: 初回集計の行が入った直後の取得で、ランキングと更新日時が出る")
    void firstCalculationIsVisibleImmediately() throws Exception {
        fx = new TeamScopeFixture(em, TEMPLATE);
        enableFeature();
        rankingRepository.deleteAllInBatch();
        assertTrending(TEMPLATE, false);

        // キャッシュは消さない（日次バッチの集計行だけが入った状態）
        rankingRepository.saveAndFlush(EquipmentRankingEntity.builder().teamTemplate(TEMPLATE).rank((short) 1)
                .itemName("ビブス").normalizedName("ビブス").teamCount(10).totalQuantity(30)
                .score(BigDecimal.TEN).calculatedAt(LocalDateTime.of(2026, 12, 1, 3, 0)).build());

        String body = call(fx.admin, get(TRENDING, fx.teamA), 200);
        assertThat((List<String>) JsonPath.read(body, "$.data.ranking[*].itemName")).containsExactly("ビブス");
        assertThat((Object) JsonPath.read(body, "$.data.calculatedAt")).isNotNull();
        // 全カテゴリ横断の行が DB で持つ番兵値 __ALL__ は、画面に出る API の応答へ漏らさない
        assertThat((Object) JsonPath.read(body, "$.data.ranking[0].category")).isNull();
    }

    @Test
    @DisplayName("有効な AMAZON 設定が掲載枠ごとに複数あっても（V149 の初期データの形）500 にせず、設定済みの tag_id を 1 つ使う")
    void multipleAmazonConfigs() throws Exception {
        fx = new TeamScopeFixture(em, TEMPLATE);
        enableFeature();
        rankingRepository.deleteAllInBatch();
        amazonConfig(AdPlacement.DASHBOARD_TILE, "PLACEHOLDER_AMAZON_TAG");
        amazonConfig(AdPlacement.IN_FEED, "PLACEHOLDER_AMAZON_TAG");
        assertOptOutCycle(TEMPLATE);
        LocalDateTime now = LocalDateTime.of(2026, 12, 1, 3, 0);
        assertThat(affiliateConfigRepository.findActiveAmazonConfig(now)).isEmpty();

        amazonConfig(AdPlacement.IN_FEED, "mannschaft-22");
        assertTrending(TEMPLATE, false);
        assertThat(affiliateConfigRepository.findActiveAmazonConfig(now))
                .get().extracting(AffiliateConfigEntity::getTagId).isEqualTo("mannschaft-22");
    }

    @Test
    @DisplayName("ADMIN 以外（MEMBER・SUPPORTER・他チームの ADMIN・SYSTEM_ADMIN）は取得も停止も 403")
    void nonAdmins_areForbidden() throws Exception {
        fx = new TeamScopeFixture(em, TEMPLATE);
        for (Long actor : List.of(fx.member, fx.supporter, fx.teamBAdmin, fx.systemAdmin, fx.systemAdminMember)) {
            call(actor, get(TRENDING, fx.teamA), 403);
            call(actor, post(TRENDING + "/opt-out", fx.teamA), 403);
            call(actor, delete(TRENDING + "/opt-out", fx.teamA), 403);
        }
    }

    private void assertOptOutCycle(String expectedTemplate) throws Exception {
        assertTrending(expectedTemplate, false);
        call(fx.admin, post(TRENDING + "/opt-out", fx.teamA), 201);
        assertTrending(expectedTemplate, true);
        assertTrending(expectedTemplate, true);
        assertThat((String) JsonPath.read(call(fx.admin, post(TRENDING + "/opt-out", fx.teamA), 409), "$.error.code"))
                .isEqualTo("ERANK_002");
        call(fx.admin, delete(TRENDING + "/opt-out", fx.teamA), 200);
        assertTrending(expectedTemplate, false);
    }

    private void assertTrending(String expectedTemplate, boolean expectedOptOut) throws Exception {
        Map<String, Object> data = JsonPath.read(call(fx.admin, get(TRENDING, fx.teamA), 200), "$.data");
        assertThat(data).containsEntry("optOut", expectedOptOut).containsEntry("teamTemplate", expectedTemplate)
                .containsEntry("calculatedAt", null);
        assertThat((List<?>) data.get("ranking")).isEmpty();
    }

    private void amazonConfig(AdPlacement placement, String tagId) {
        affiliateConfigRepository.saveAndFlush(AffiliateConfigEntity.builder()
                .provider(AffiliateProvider.AMAZON).placement(placement).tagId(tagId).build());
    }

    private void enableFeature() {
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager,
                "FEATURE_V9_ENABLED", "FEATURE_EQUIPMENT_RANKING_ENABLED");
    }

    private String call(Long actor, MockHttpServletRequestBuilder request, int expectedStatus) throws Exception {
        var response = mockMvc.perform(request.with(user(actor.toString()))).andReturn().getResponse();
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as("actor=%s %s", actor, body).isEqualTo(expectedStatus);
        return body;
    }
}
