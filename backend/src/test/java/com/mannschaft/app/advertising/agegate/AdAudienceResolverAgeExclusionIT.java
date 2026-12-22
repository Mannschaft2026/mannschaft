package com.mannschaft.app.advertising.agegate;

import com.mannschaft.app.advertising.campaign.entity.AdAudienceSegment;
import com.mannschaft.app.advertising.campaign.entity.AdMessagingCampaign;
import com.mannschaft.app.advertising.campaign.enums.AdCampaignStatus;
import com.mannschaft.app.advertising.campaign.enums.AdModerationStatus;
import com.mannschaft.app.advertising.campaign.enums.AdSegmentInclusionMode;
import com.mannschaft.app.advertising.campaign.enums.AdSegmentType;
import com.mannschaft.app.advertising.campaign.enums.EstimatedReachRange;
import com.mannschaft.app.advertising.campaign.repository.AdAudienceSegmentRepository;
import com.mannschaft.app.advertising.campaign.repository.AdMessagingCampaignRepository;
import com.mannschaft.app.advertising.campaign.service.AdAudienceResolver;
import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * CMP-261216-1823 メッセージ型（F09.17）の対象者解決から未成年・年齢不明を外す受け入れテスト（試練 / red 先行）。
 *
 * <p>実 {@link AdAudienceResolver}・実評価器・実 MySQL で検査する。セグメントは年齢を見ない REGION_CITY
 * （HMAC ブラインドインデックス）で組み、乱数の市区町村コードで他試験の利用者を拾わないようにする。
 * 年齢を見る評価器は AGE_RANGE だけなので、地域指定だけのキャンペーンで未成年が混ざるのが現状の穴である。</p>
 *
 * <p>Resolver は実時刻（{@code ClockConfig#utcClock}）で判定するため、生年月日は利用者 TZ（Asia/Tokyo）の
 * 今日からの相対で組み、境界の直前直後は避けて ±1〜2 日の余裕を取る（TEST_CONVENTION §2.4 の 2。
 * テストと被テスト側の暦日を同じ Asia/Tokyo に揃える）。</p>
 */
@Transactional
@DisplayName("CMP-261216-1823 メッセージ型の対象者解決から未成年・年齢不明を外す（試練）")
class AdAudienceResolverAgeExclusionIT extends AbstractMySqlIntegrationTest {

    private static final ZoneId TOKYO = ZoneId.of("Asia/Tokyo");

    @Autowired private AdAudienceResolver resolver;
    @Autowired private AdMessagingCampaignRepository campaignRepository;
    @Autowired private AdAudienceSegmentRepository segmentRepository;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private EncryptionService encryptionService;

    private AdAgeTestUsers users;
    private LocalDate todayTokyo;

    @BeforeEach
    void setUp() {
        users = new AdAgeTestUsers(jdbc, encryptionService);
        todayTokyo = LocalDate.now(TOKYO);
    }

    @Test
    @DisplayName("AC-1: 地域（REGION_CITY）だけ指定のキャンペーンでも17歳は streamCandidateUserIds に含まれず、成人は含まれる")
    void ac1_地域だけのキャンペーンでも17歳は対象者に含まれない() {
        String city = AdAgeTestUsers.randomCityCode();
        Long adult = users.withBirthDate(adultBirth(), "Asia/Tokyo", city);
        Long minor = users.withBirthDate(age17Birth(), "Asia/Tokyo", city);
        UUID campaign = campaignWithCities(city);

        Set<Long> candidates = stream(campaign);

        assertThat(candidates).as("成人は含まれる").contains(adult);
        assertThat(candidates).as("17歳は含まれない").doesNotContain(minor);
    }

    @Test
    @DisplayName("AC-2: countCandidates（単一 INCLUDE セグメント）は17歳・年齢不明を数えない")
    void ac2_件数_単一セグメントは未成年と年齢不明を数えない() {
        String city = AdAgeTestUsers.randomCityCode();
        users.withBirthDate(adultBirth(), "Asia/Tokyo", city);
        users.withBirthDate(age17Birth(), "Asia/Tokyo", city);
        users.withoutBirthInfo(city);
        users.withBirthYearOnly(1990, city);
        UUID campaign = campaignWithCities(city);

        assertThat(resolver.countCandidates(campaign)).as("成人1人だけ").isEqualTo(1L);
    }

    @Test
    @DisplayName("AC-2: countCandidates（複数セグメント）は17歳・年齢不明を数えない")
    void ac2_件数_複数セグメントは未成年と年齢不明を数えない() {
        String cityA = AdAgeTestUsers.randomCityCode();
        String cityB = otherCity(cityA);
        Long adultA = users.withBirthDate(adultBirth(), "Asia/Tokyo", cityA);
        users.withBirthDate(age17Birth(), "Asia/Tokyo", cityA);
        Long adultB = users.withBirthDate(adultBirth(), "Asia/Tokyo", cityB);
        users.withoutBirthInfo(cityB);
        UUID campaign = campaignWithCities(cityA);
        addSegment(campaign, AdSegmentType.REGION_CITY, cityJson(cityB), AdSegmentInclusionMode.INCLUDE);

        assertThat(resolver.countCandidates(campaign)).as("成人2人だけ").isEqualTo(2L);
        assertThat(stream(campaign)).containsExactlyInAnyOrder(adultA, adultB);
    }

    @Test
    @DisplayName("AC-2: estimateReach は17歳・年齢不明を数えない（成人60人＋未成年45人＋年齢不明5人は100人未満）")
    void ac2_推定リーチは未成年と年齢不明を数えない() {
        String city = AdAgeTestUsers.randomCityCode();
        for (int i = 0; i < 60; i++) {
            users.withBirthDate(adultBirth(), "Asia/Tokyo", city);
        }
        for (int i = 0; i < 45; i++) {
            users.withBirthDate(age17Birth(), "Asia/Tokyo", city);
        }
        for (int i = 0; i < 5; i++) {
            users.withoutBirthInfo(city);
        }
        UUID campaign = campaignWithCities(city);

        assertThat(resolver.estimateReach(campaign).range())
                .as("成人60人だけを数えるので100人未満（未成年を数えると100〜500人に化ける）")
                .isEqualTo(EstimatedReachRange.UNDER_100);
    }

    @Test
    @DisplayName("AC-5: 年齢不明（birth_year NULL／birth_yearのみでbirth_date NULL／birth_date解析不能）は対象者・件数の両方から外れる")
    void ac5_年齢不明は対象者と件数から外れる() {
        String city = AdAgeTestUsers.randomCityCode();
        Long adult = users.withBirthDate(adultBirth(), "Asia/Tokyo", city);
        Long noInfo = users.withoutBirthInfo(city);
        Long yearOnly = users.withBirthYearOnly(1990, city);
        Long unparsable = users.withUnparsableBirthDate(1990, city);
        UUID campaign = campaignWithCities(city);

        assertThat(stream(campaign)).as("対象者は成人だけ")
                .contains(adult).doesNotContain(noInfo, yearOnly, unparsable);
        assertThat(resolver.countCandidates(campaign)).as("件数も成人だけ").isEqualTo(1L);
    }

    @Test
    @DisplayName("AC-9: 18歳の誕生日を迎えた翌日以降の人は対象に入り、2日後に迎える人はまだ外れる")
    void ac9_到達翌日は対象に戻る() {
        String city = AdAgeTestUsers.randomCityCode();
        Long turnedYesterday = users.withBirthDate(todayTokyo.minusYears(18).minusDays(1), "Asia/Tokyo", city);
        Long turnsInTwoDays = users.withBirthDate(todayTokyo.minusYears(18).plusDays(2), "Asia/Tokyo", city);
        UUID campaign = campaignWithCities(city);

        Set<Long> candidates = stream(campaign);

        assertThat(candidates).as("到達翌日以降は対象").contains(turnedYesterday);
        assertThat(candidates).as("到達前は対象外").doesNotContain(turnsInTwoDays);
    }

    @Test
    @DisplayName("AC-10: 全員が未成年・年齢不明のキャンペーンは例外にならず、対象者は空・件数は0（単一・複数セグメントとも）")
    void ac10_全員除外のキャンペーンは空と0() {
        String cityA = AdAgeTestUsers.randomCityCode();
        String cityB = otherCity(cityA);
        users.withBirthDate(age17Birth(), "Asia/Tokyo", cityA);
        users.withoutBirthInfo(cityA);
        users.withBirthYearOnly(1990, cityB);
        UUID single = campaignWithCities(cityA);
        UUID multi = campaignWithCities(cityA);
        addSegment(multi, AdSegmentType.REGION_CITY, cityJson(cityB), AdSegmentInclusionMode.INCLUDE);

        assertThatCode(() -> stream(single)).doesNotThrowAnyException();
        assertThat(stream(single)).as("対象者は空").isEmpty();
        assertThat(resolver.countCandidates(single)).as("単一セグメントは0").isZero();
        assertThat(stream(multi)).isEmpty();
        assertThat(resolver.countCandidates(multi)).as("複数セグメントは0").isZero();
        assertThat(resolver.estimateReach(single).range()).isEqualTo(EstimatedReachRange.UNDER_100);
    }

    @Test
    @DisplayName("AC-13: 復号できない利用者だけが外れ、他は止まらない（対象者解決・件数）")
    void ac13_復号できない利用者だけが外れ対象者解決は止まらない() {
        String city = AdAgeTestUsers.randomCityCode();
        Long adultA = users.withBirthDate(adultBirth(), "Asia/Tokyo", city);
        users.withCorruptedBirthDate(adultBirth().getYear(), city);
        Long adultB = users.withBirthDate(adultBirth(), "Asia/Tokyo", city);
        UUID campaign = campaignWithCities(city);

        assertThat(stream(campaign)).containsExactlyInAnyOrder(adultA, adultB);
        assertThat(resolver.countCandidates(campaign)).isEqualTo(2L);
    }

    // ------------------------------------------------------------------

    private LocalDate adultBirth() {
        return todayTokyo.minusYears(30);
    }

    /** 17歳（18歳の誕生日まで半年以上ある）。 */
    private LocalDate age17Birth() {
        return todayTokyo.minusYears(17).minusDays(10);
    }

    private static String otherCity(String city) {
        String other = AdAgeTestUsers.randomCityCode();
        while (other.equals(city)) {
            other = AdAgeTestUsers.randomCityCode();
        }
        return other;
    }

    private Set<Long> stream(UUID campaignId) {
        try (Stream<Long> s = resolver.streamCandidateUserIds(campaignId)) {
            return s.collect(Collectors.toSet());
        }
    }

    private static String cityJson(String... codes) {
        List<String> quoted = new ArrayList<>();
        for (String c : codes) {
            quoted.add("\"" + c + "\"");
        }
        return "{\"codes\":[" + String.join(",", quoted) + "]}";
    }

    private UUID campaignWithCities(String city) {
        LocalDateTime now = LocalDateTime.now();
        UUID id = campaignRepository.saveAndFlush(AdMessagingCampaign.builder()
                .advertiserAccountId(1L)
                .scopeType(ScopeType.ORGANIZATION)
                .scopeId(1L)
                .name("cmp1823-" + UUID.randomUUID())
                .status(AdCampaignStatus.DRAFT)
                .totalBudgetYen(0L)
                .consumedBudgetYen(0L)
                .startsAt(now)
                .endsAt(now.plusDays(30))
                .scheduledTimezone("Asia/Tokyo")
                .moderationStatus(AdModerationStatus.PENDING)
                .createdByUserId(1L)
                .build()).getId();
        addSegment(id, AdSegmentType.REGION_CITY, cityJson(city), AdSegmentInclusionMode.INCLUDE);
        return id;
    }

    private void addSegment(UUID campaignId, AdSegmentType type, String json, AdSegmentInclusionMode mode) {
        segmentRepository.saveAndFlush(AdAudienceSegment.builder()
                .campaignId(campaignId)
                .segmentType(type)
                .segmentValue(json)
                .inclusionMode(mode)
                .build());
    }
}
