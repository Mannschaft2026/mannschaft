package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.promotion.entity.CouponEntity;
import com.mannschaft.app.promotion.entity.PromotionEntity;
import com.mannschaft.app.promotion.entity.SavedSegmentPresetEntity;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.ScopeContentMatrixTable.Route;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-W7: プロモーション・クーポン・セグメントプリセット（チーム）の親チーム上限の回帰 IT
 * （F00 §20.9 AC-0159-25）。権限あり（ADMIN・DEPUTY_ADMIN・MEMBER）は本戦役前どおり、権限なしは部外者と同一応答。
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W7 promotion の親チーム上限 回帰 IT（AC-0159-25）")
class PromotionScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    @Autowired private PlatformTransactionManager tm;

    private Long promotionId;
    private Long otherTeamPromotionId;
    private Long couponId;
    private Long otherTeamCouponId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "promotion.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        return switch (value) {
            case "@promotion" -> String.valueOf(promotionId);
            case "@otherTeamPromotion" -> String.valueOf(otherTeamPromotionId);
            case "@coupon" -> String.valueOf(couponId);
            case "@otherTeamCoupon" -> String.valueOf(otherTeamCouponId);
            case "@absent" -> "999999999";
            default -> super.resolveParam(name, value);
        };
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        Long admin = fx.user(Actor.ADMIN);
        promotionId = persistPromotion(fx.teamId, admin, "上限試練のプロモーション");
        otherTeamPromotionId = persistPromotion(fx.otherTeamId, admin, "他チームのプロモーション");
        couponId = persistCoupon(fx.teamId, admin, "上限試練のクーポン");
        otherTeamCouponId = persistCoupon(fx.otherTeamId, admin, "他チームのクーポン");
        em.persist(SavedSegmentPresetEntity.builder().scopeType("TEAM").scopeId(fx.teamId).name("上限試練のプリセット")
                .conditions("[]").createdBy(admin).build());
        em.flush();
    }

    private Long persistPromotion(Long teamId, Long admin, String title) {
        PromotionEntity promotion = PromotionEntity.builder().scopeType("TEAM").scopeId(teamId).createdBy(admin)
                .title(title).body("本文").build();
        em.persist(promotion);
        return promotion.getId();
    }

    private Long persistCoupon(Long teamId, Long admin, String title) {
        CouponEntity coupon = CouponEntity.builder().scopeType("TEAM").scopeId(teamId).createdBy(admin).title(title)
                .couponType("PERCENT").discountValue(BigDecimal.TEN).validFrom(LocalDateTime.now().minusDays(1))
                .validUntil(LocalDateTime.now().plusDays(30)).build();
        em.persist(coupon);
        return coupon.getId();
    }

    /** 作成したテストデータだけを消す（フィクスチャ本体の後始末は基底クラス）。 */
    @AfterEach
    void deleteSeededRows() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            List<Long> teams = List.of(fixture.teamId, fixture.otherTeamId);
            em.createQuery("DELETE FROM PromotionEntity p WHERE p.scopeType = 'TEAM' AND p.scopeId IN (:ids)")
                    .setParameter("ids", teams).executeUpdate();
            em.createQuery("DELETE FROM CouponEntity c WHERE c.scopeType = 'TEAM' AND c.scopeId IN (:ids)")
                    .setParameter("ids", teams).executeUpdate();
            em.createQuery("DELETE FROM SavedSegmentPresetEntity s WHERE s.scopeType = 'TEAM' AND s.scopeId IN (:ids)")
                    .setParameter("ids", teams).executeUpdate();
        });
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一（AC-0159-25 回帰）")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }

    @Test
    @DisplayName("AC-0159-25: Matrix 表に promotion の全読み取り経路が載っている")
    void 表に全読み取り経路が載っている() {
        assertThat(ScopeContentMatrixTable.load(matrixFile()).ids())
                .containsExactlyInAnyOrder("R-promotion-1", "R-promotion-2", "R-promotion-3", "R-promotion-4",
                        "R-promotion-5", "R-promotion-6");
    }

    @Test
    @DisplayName("AC-0159-25: 別チームのプロモーション・クーポン ID を自チームの URL で引いても、不在 ID と同一応答（IDOR にならない）")
    void 別チームのIDは不在IDと同一応答() throws Exception {
        Map<String, String> paths = Map.of(
                "/api/v1/teams/{teamId}/promotions/{rid}", "@otherTeamPromotion",
                "/api/v1/teams/{teamId}/promotions/{rid}/stats", "@otherTeamPromotion",
                "/api/v1/teams/{teamId}/coupons/{rid}", "@otherTeamCoupon");
        for (Map.Entry<String, String> entry : paths.entrySet()) {
            Response other = perform(new Route("R-promotion-x", "GET", entry.getKey(),
                    Map.of("rid", entry.getValue()), Map.of()), Actor.ADMIN);
            Response absent = perform(new Route("R-promotion-x", "GET", entry.getKey(),
                    Map.of("rid", "@absent"), Map.of()), Actor.ADMIN);
            assertThat(isRejection(other)).as("%s 別チームの ID は拒否: %s", entry.getKey(), other).isTrue();
            assertThat(sameAsOutsider(other, absent)).as("%s 別チームの ID は不在 ID と同一: other=%s absent=%s",
                    entry.getKey(), other, absent).isTrue();
            assertThat(other.body()).doesNotContain("他チームの");
        }
    }

    @Test
    @DisplayName("AC-0159-25: 配信対象見積（読み取り用 POST）は権限あり 2xx、権限なしは部外者と同一応答")
    void 読み取り用POSTの配信対象見積は権限なしに部外者と同一応答() throws Exception {
        String path = "/api/v1/teams/" + fixture.teamId + "/promotions/estimate-audience";
        String json = "{\"segments\":[]}";
        Response outsider = ScopeContentRoleOnlyAdmin.post(mvc, objectMapper, path, json, fixture.user(Actor.OUTSIDER));
        assertThat(isRejection(outsider)).as("部外者は拒否: %s", outsider).isTrue();
        for (Actor actor : List.of(Actor.ADMIN, Actor.DEPUTY_ADMIN, Actor.MEMBER)) {
            Response r = ScopeContentRoleOnlyAdmin.post(mvc, objectMapper, path, json, fixture.user(actor));
            assertThat(r.status()).as("権限あり %s: %s", actor, r).isBetween(200, 299);
        }
        for (Actor actor : List.of(Actor.SUPPORTER, Actor.GUEST, Actor.OTHER_TEAM_MEMBER, Actor.OTHER_ORG_MEMBER)) {
            Response r = ScopeContentRoleOnlyAdmin.post(mvc, objectMapper, path, json, fixture.user(actor));
            assertThat(sameAsOutsider(r, outsider)).as("権限なし %s は部外者と同一応答: %s / %s", actor, r, outsider).isTrue();
        }
    }
}
