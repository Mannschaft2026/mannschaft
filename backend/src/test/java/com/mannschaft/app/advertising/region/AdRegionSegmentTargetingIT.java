package com.mannschaft.app.advertising.region;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.advertising.campaign.entity.AdAudienceSegment;
import com.mannschaft.app.advertising.campaign.entity.AdMessagingCampaign;
import com.mannschaft.app.advertising.campaign.enums.AdCampaignStatus;
import com.mannschaft.app.advertising.campaign.enums.AdModerationStatus;
import com.mannschaft.app.advertising.campaign.enums.AdSegmentInclusionMode;
import com.mannschaft.app.advertising.campaign.enums.AdSegmentType;
import com.mannschaft.app.advertising.campaign.repository.AdAudienceSegmentRepository;
import com.mannschaft.app.advertising.campaign.repository.AdMessagingCampaignRepository;
import com.mannschaft.app.advertising.campaign.service.AdAudienceResolver;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.region.RegionTestFixture;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261216-1824 広告の地域セグメント（REGION_PREFECTURE / REGION_CITY）が実データで対象者を返すことの
 * 受け入れテスト（試練 / red 先行）。
 *
 * <p>利用者は郵便番号なしで作り、{@code PUT /api/v1/users/me}（実 Security フィルタ）で郵便番号を入れて、
 * 本番の書き込み経路（AFTER_COMMIT リスナー）で地域4列を得る。そのため利用者の投入はコミットされる
 * （クラス {@code @Transactional} なし、後始末あり）。対象者解決は実 {@link AdAudienceResolver}・実評価器で、
 * キャンペーンとセグメントはロールバックするトランザクション内で作る。成人の生年は
 * {@code AdAudienceResolverAgeExclusionIT} と同じく Asia/Tokyo の今日から30年前、未成年は17歳（誕生日まで半年以上）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261216-1824 広告の地域セグメントが実データで対象者を返す（試練）")
class AdRegionSegmentTargetingIT extends AbstractMySqlIntegrationTest {

    private static final ZoneId TOKYO = ZoneId.of("Asia/Tokyo");
    private static final Duration WAIT = Duration.ofSeconds(5);

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository userRepository;
    @Autowired private EncryptionService encryptionService;
    @Autowired private UserLocaleCache userLocaleCache;
    @Autowired private AdAudienceResolver resolver;
    @Autowired private AdMessagingCampaignRepository campaignRepository;
    @Autowired private AdAudienceSegmentRepository segmentRepository;
    @Autowired private TransactionTemplate transactionTemplate;

    private RegionTestFixture fx;

    @BeforeEach
    void setUp() {
        userLocaleCache.clear();
        fx = new RegionTestFixture(jdbc, userRepository, encryptionService);
        fx.seedMaster();
    }

    @AfterEach
    void tearDown() {
        fx.cleanUp();
    }

    @Test
    @DisplayName("AC-8: REGION_PREFECTURE（14）で、郵便番号から地域を保存した成人が対象者として返る（件数にも入る）")
    void ac8_都道府県指定で成人が対象者に入る() throws Exception {
        Long adult = adultWithPostal("231-0023");

        Result r = resolve(AdSegmentType.REGION_PREFECTURE, "14");

        assertThat(r.candidates()).as("横浜市中区の成人は神奈川県指定の対象者").contains(adult);
        assertThat(r.count()).as("件数にも入る").isGreaterThanOrEqualTo(1L);
    }

    @Test
    @DisplayName("AC-8: REGION_CITY（13104）で、郵便番号から地域を保存した成人が対象者として返る（件数にも入る）")
    void ac8_市区町村指定で成人が対象者に入る() throws Exception {
        Long adult = adultWithPostal("160-0022");

        Result r = resolve(AdSegmentType.REGION_CITY, "13104");

        assertThat(r.candidates()).as("新宿区の成人は新宿区指定の対象者").contains(adult);
        assertThat(r.count()).isGreaterThanOrEqualTo(1L);
    }

    @Test
    @DisplayName("AC-7: 横浜市鶴見区の成人は、REGION_CITY の区コード（14101）指定でも市コード（14100 横浜市）指定でも対象者に入る")
    void ac7_区の利用者は区コードでも市コードでも対象者に入る() {
        // 書き込み経路（AC-1〜AC-8）と切り離し、評価器の展開だけを検査するため地域4列は直接入れる。
        Long tsurumi = fx.user(null, "ja", RegionTestFixture.TSURUMI_POSTAL, "14", "14101",
                LocalDate.now(TOKYO).minusYears(30)).getId();

        Result byWard = resolve(AdSegmentType.REGION_CITY, "14101");
        Result byCity = resolve(AdSegmentType.REGION_CITY, "14100");

        assertThat(byWard.candidates()).as("区コード指定").contains(tsurumi);
        assertThat(byCity.candidates()).as("政令市の市コード指定は区へ展開される").contains(tsurumi);
        assertThat(byCity.count()).as("件数も展開後で数える").isGreaterThanOrEqualTo(1L);
    }

    @Test
    @DisplayName("AC-12: 未成年（17歳）は地域コードを保存されても REGION_PREFECTURE / REGION_CITY の対象者に入らない")
    void ac12_未成年は地域コードがあっても対象者に入らない() throws Exception {
        Long adult = adultWithPostal("160-0022");
        Long minor = withPostal(LocalDate.now(TOKYO).minusYears(17).minusDays(10), "160-0022");
        assertThat(fx.region(minor)).as("前提: 未成年にも地域は保存される")
                .isEqualTo(fx.expected("13", "13104"));

        Result byPref = resolve(AdSegmentType.REGION_PREFECTURE, "13");
        Result byCity = resolve(AdSegmentType.REGION_CITY, "13104");

        assertThat(byPref.candidates()).contains(adult).doesNotContain(minor);
        assertThat(byCity.candidates()).contains(adult).doesNotContain(minor);
    }

    // ------------------------------------------------------------------

    private Long adultWithPostal(String postal) throws Exception {
        return withPostal(LocalDate.now(TOKYO).minusYears(30), postal);
    }

    /** 郵便番号なしの利用者を作り、PUT /users/me で郵便番号を入れて、地域4列が書かれるまで待つ。 */
    private Long withPostal(LocalDate birthDate, String postal) throws Exception {
        UserEntity user = fx.user(null, "ja", null, null, null, birthDate);
        int status = mockMvc.perform(put("/api/v1/users/me")
                        .with(authentication(new UsernamePasswordAuthenticationToken(
                                String.valueOf(user.getId()), null, List.of())))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("postalCode", postal, "timezone", "Asia/Tokyo"))))
                .andReturn().getResponse().getStatus();
        assertThat(status).as("PUT /users/me").isEqualTo(200);
        String normalized = postal.replace("-", "");
        Map<String, String[]> expected = Map.of(
                "2310023", new String[] {"14", "14104"},
                "1600022", new String[] {"13", "13104"},
                "2300051", new String[] {"14", "14101"});
        String[] codes = expected.get(normalized);
        await().atMost(WAIT).untilAsserted(() ->
                assertThat(fx.region(user.getId())).as("地域4列が書かれる（前提）")
                        .isEqualTo(fx.expected(codes[0], codes[1])));
        return user.getId();
    }

    private record Result(Set<Long> candidates, long count) {
    }

    /** キャンペーン・セグメントを作って対象者と件数を解決し、ロールバックする。 */
    private Result resolve(AdSegmentType type, String code) {
        return transactionTemplate.execute(status -> {
            status.setRollbackOnly();
            LocalDateTime now = LocalDateTime.now();
            UUID campaignId = campaignRepository.saveAndFlush(AdMessagingCampaign.builder()
                    .advertiserAccountId(1L)
                    .scopeType(ScopeType.ORGANIZATION)
                    .scopeId(1L)
                    .name("cmp1824-" + UUID.randomUUID())
                    .status(AdCampaignStatus.DRAFT)
                    .totalBudgetYen(0L)
                    .consumedBudgetYen(0L)
                    .startsAt(now)
                    .endsAt(now.plusDays(30))
                    .scheduledTimezone("Asia/Tokyo")
                    .moderationStatus(AdModerationStatus.PENDING)
                    .createdByUserId(1L)
                    .build()).getId();
            segmentRepository.saveAndFlush(AdAudienceSegment.builder()
                    .campaignId(campaignId)
                    .segmentType(type)
                    .segmentValue("{\"codes\":[\"" + code + "\"]}")
                    .inclusionMode(AdSegmentInclusionMode.INCLUDE)
                    .build());
            Set<Long> candidates;
            try (Stream<Long> s = resolver.streamCandidateUserIds(campaignId)) {
                candidates = s.collect(Collectors.toSet());
            }
            return new Result(candidates, resolver.countCandidates(campaignId));
        });
    }
}
