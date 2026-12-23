package com.mannschaft.app.advertising.spotlight;

import com.mannschaft.app.advertising.agegate.AdAgeTestUsers;
import com.mannschaft.app.advertising.dto.SpotlightItem;
import com.mannschaft.app.advertising.service.SpotlightServingService;
import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.role.authorization.RolePriority;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261216-1823 運用型（F09.19）表示 {@link SpotlightServingService#serveContent} から未成年・年齢不明を外す
 * 受け入れテスト（試練 / red 先行）。
 *
 * <p>実 Service・実 MySQL で検査する（Valkey は {@link AbstractSpotlightIT} の in-memory フェイク）。
 * 予約バナー（STEP 1）と運用型（STEP 2）は対象者指定が無く全認証ユーザーへ出るのが現状の穴で、未成年・年齢不明には
 * どちらも返してはならない。アフィリエイト fallback（STEP 3）は返ってよい。</p>
 *
 * <p>Service は実時刻で判定するので、生年月日は利用者 TZ（Asia/Tokyo）の今日からの相対で組む。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261216-1823 運用型の表示から未成年・年齢不明を外す（試練）")
class SpotlightAgeExclusionIT extends AbstractSpotlightIT {

    private static final String TILE = "DASHBOARD_TILE";
    private static final BigDecimal UNIT_PRICE = new BigDecimal("500.0000");
    private static final ZoneId TOKYO = ZoneId.of("Asia/Tokyo");

    @Autowired private SpotlightServingService servingService;
    @Autowired private EncryptionService encryptionService;

    private Long reservationAdvOrg;
    private Long reservationAdvAccount;
    private Long operationalAdvOrg;
    private Long operationalAdvAccount;
    private Long creatorId;
    private LocalDate todayTokyo;

    @BeforeEach
    void setUp() {
        setUpCommon();
        insertRole("MEMBER", "メンバー", RolePriority.priority("MEMBER"), false);
        todayTokyo = LocalDate.now(TOKYO);
        creatorId = insertUser("cmp1823-adv-owner-" + System.nanoTime() + "@example.com");
        reservationAdvOrg = insertOrganization("CMP1823 予約広告主組織 " + System.nanoTime());
        reservationAdvAccount = insertAdvertiserAccount(reservationAdvOrg, "CMP1823 予約広告主 " + System.nanoTime());
        operationalAdvOrg = insertOrganization("CMP1823 運用型広告主組織 " + System.nanoTime());
        operationalAdvAccount = insertAdvertiserAccount(operationalAdvOrg, "CMP1823 運用型広告主 " + System.nanoTime());
    }

    @Test
    @DisplayName("AC-7: 17歳の serveContent には予約バナーも運用型広告も返らない（アフィリエイト fallback は返ってよい）")
    void ac7_17歳には予約バナーも運用型も返らない() {
        Long minor = viewerWithBirthDate(todayTokyo.minusYears(17).minusDays(10));
        arrangeAllSources(minor);

        List<SpotlightItem> items = serve(minor);

        assertThat(items).as("HOUSE（予約バナー・運用型）は1件も返らない")
                .noneMatch(i -> "HOUSE".equals(i.source()));
        assertThat(items).as("アフィリエイト fallback は返る（候補として用意済み）")
                .isNotEmpty()
                .allMatch(i -> "AFFILIATE".equals(i.source()));
    }

    @Test
    @DisplayName("AC-5: 年齢不明（birth_year NULL／birth_yearのみでbirth_date NULL）の serveContent には予約バナーも運用型も返らない")
    void ac5_年齢不明には予約バナーも運用型も返らない() {
        Long noInfo = insertUser("cmp1823-noinfo-" + System.nanoTime() + "@example.com");
        Long yearOnly = insertUser("cmp1823-yearonly-" + System.nanoTime() + "@example.com");
        em.createNativeQuery("UPDATE users SET birth_year = 1990, birth_date = NULL WHERE id = :id")
                .setParameter("id", yearOnly).executeUpdate();
        em.flush();

        for (Long viewer : List.of(noInfo, yearOnly)) {
            insertUserAdPreferences(viewer, true, "[]");
            arrangeAllSources(viewer);
            List<SpotlightItem> items = serve(viewer);
            assertThat(items).as("userId=%d にはアフィリエイト fallback だけが返る", viewer)
                    .isNotEmpty()
                    .allMatch(i -> "AFFILIATE".equals(i.source()));
        }
    }

    @Test
    @DisplayName("AC-8: 18歳以上には従来どおり予約バナーと運用型が返る（回帰防止）")
    void ac8_成人には予約バナーと運用型が返る() {
        Long adult = viewerWithBirthDate(todayTokyo.minusYears(30));
        arrangeAllSources(adult);

        List<SpotlightItem> items = serve(adult);

        assertThat(items).hasSize(2);
        assertThat(items).allMatch(i -> "HOUSE".equals(i.source()));
        assertThat(items.get(0).house().deliveryId()).as("予約バナーが先頭").isEqualTo(reservation.deliveryId());
        assertThat(items.get(1).house().deliveryId()).as("2件目は運用型（予約ではない）").isNull();
        assertThat(items.get(1).house().campaignId()).as("運用型キャンペーン").isNotNull();
    }

    @Test
    @DisplayName("AC-13: 復号できない利用者だけが外れ、他は止まらない（serveContent は例外にせず fallback を返す）")
    void ac13_復号できない利用者にはアフィリエイトだけが返る() {
        Long viewer = viewerWithBirthDate(todayTokyo.minusYears(30));
        String broken = AdAgeTestUsers.corrupt(
                AdAgeTestUsers.encryptedBirthDate(encryptionService, todayTokyo.minusYears(30)));
        em.createNativeQuery("UPDATE users SET birth_date = :d WHERE id = :id")
                .setParameter("d", broken).setParameter("id", viewer).executeUpdate();
        arrangeAllSources(viewer);
        em.clear();

        List<SpotlightItem> items = serve(viewer);

        assertThat(items).isNotEmpty().allMatch(i -> "AFFILIATE".equals(i.source()));
    }

    // ------------------------------------------------------------------

    private ReservationFixture reservation;

    private Long viewerWithBirthDate(LocalDate birthDate) {
        Long viewer = insertUser("cmp1823-viewer-" + System.nanoTime() + "@example.com");
        em.createNativeQuery("UPDATE users SET birth_year = :y, birth_date = :d WHERE id = :id")
                .setParameter("y", birthDate.getYear())
                .setParameter("d", AdAgeTestUsers.encryptedBirthDate(encryptionService, birthDate))
                .setParameter("id", viewer)
                .executeUpdate();
        insertUserAdPreferences(viewer, true, "[]");
        em.flush();
        return viewer;
    }

    /** 予約バナー（STEP 1）・運用型（STEP 2）・アフィリエイト（STEP 3）を揃える。 */
    private void arrangeAllSources(Long viewer) {
        reservation = insertReservationBanner(reservationAdvOrg, reservationAdvAccount, viewer, TILE, creatorId);
        insertServableHouseCandidate(operationalAdvOrg, operationalAdvAccount, TILE, UNIT_PRICE,
                "CMP1823 運用型 " + System.nanoTime());
        insertAffiliateConfig("AMAZON", "cmp1823-tag-" + System.nanoTime(), TILE, 0);
        em.flush();
    }

    private List<SpotlightItem> serve(Long viewer) {
        setAuthentication(viewer);
        return servingService.serveContent(viewer, TILE, 2, "PERSONAL", null, null, null, "ja").items();
    }
}
