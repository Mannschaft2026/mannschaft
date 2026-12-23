package com.mannschaft.app.auth.region;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mannschaft.app.auth.dto.RegisterRequest;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.event.UserRegionCodeEventListener;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.auth.service.AuthRegistrationService;
import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.common.DomainEventPublisher;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.weather.event.UserPostalCodeUpdatedEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261216-1824 利用者の地域4列（prefecture_code / city_code とその hash）の書き込み経路の受け入れテスト
 * （試練 / red 先行）。
 *
 * <p>書き込みは {@link UserPostalCodeUpdatedEvent} の AFTER_COMMIT＋REQUIRES_NEW リスナーで起きるため、
 * 本クラスはクラス {@code @Transactional} を付けず、実コミットを通す（付けるとリスナーが走らない）。
 * 投入行は {@link RegionTestFixture#cleanUp()} で消す。モックは Valkey（外部境界）だけ。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261216-1824 地域コードの書き込み経路（試練）")
class UserRegionCodeWriteIT extends AbstractMySqlIntegrationTest {

    private static final String ME = "/api/v1/users/me";
    private static final Duration WAIT = Duration.ofSeconds(5);

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository userRepository;
    @Autowired private EncryptionService encryptionService;
    @Autowired private AuthRegistrationService registration;
    @Autowired private DomainEventPublisher eventPublisher;
    @Autowired private TransactionTemplate transactionTemplate;
    @Autowired private UserLocaleCache userLocaleCache;

    private RegionTestFixture fx;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(ops);
        when(ops.increment(anyString())).thenReturn(1L);
        userLocaleCache.clear();
        fx = new RegionTestFixture(jdbc, userRepository, encryptionService);
        fx.seedMaster();
    }

    @AfterEach
    void tearDown() {
        fx.cleanUp();
    }

    @Test
    @DisplayName("AC-1: メール登録で JP の郵便番号（100-0001）の利用者に、都道府県・市区町村コードと両 hash が保存される")
    void ac1_メール登録で地域4列が保存される() {
        String email = "cmp1824-reg-" + UUID.randomUUID() + "@example.com";
        RegisterRequest req = new RegisterRequest(email, "Passw0rd!Passw0rd", "試練", "登録", "地域登録", "100-0001",
                "ja", "Asia/Tokyo", null, LocalDate.now().minusYears(30).toString(), true, "2026-01-01");

        registration.register(req, "198.51.100." + (int) (Math.random() * 200));
        Long userId = jdbc.queryForObject("SELECT id FROM users WHERE email_lookup = ?", Long.class,
                MembershipTestHelper.userEmailColumns(jdbc, email).lookup());
        fx.track(userId);

        awaitRegion(userId, fx.expected("13", "13101"));
    }

    @Test
    @DisplayName("AC-2: PUT /api/v1/users/me で郵便番号を 100-0001→160-0022 に変えると新しいコード（13 / 13104）に更新される")
    void ac2_プロフィール更新で新しいコードになる() throws Exception {
        UserEntity user = fx.user(null, "ja", RegionTestFixture.CHIYODA_POSTAL, "13", "13101");

        MvcResult result = doPut(user, body().put("postalCode", "160-0022"));

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        awaitRegion(user.getId(), fx.expected("13", "13104"));
    }

    @Test
    @DisplayName("AC-3: 国を JP→US に変えると地域4列が NULL になる")
    void ac3_国をJPからUSに変えると4列NULL() throws Exception {
        UserEntity user = fx.user("JP", "ja", RegionTestFixture.CHIYODA_POSTAL, "13", "13101");

        MvcResult result = doPut(user, body().put("countryCode", "US"));

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        awaitRegion(user.getId(), RegionTestFixture.Region.NONE);
    }

    @Test
    @DisplayName("AC-3: countryCode NULL の利用者が locale を ja→en に変えて実効国が JP でなくなると地域4列が NULL になる")
    void ac3_locale変更で実効国がJPでなくなると4列NULL() throws Exception {
        UserEntity user = fx.user(null, "ja", RegionTestFixture.CHIYODA_POSTAL, "13", "13101");

        MvcResult result = doPut(user, body().put("locale", "en"));

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        awaitRegion(user.getId(), RegionTestFixture.Region.NONE);
    }

    /**
     * JP の利用者は PUT で郵便番号を空にできない（AUTH_071）。そのため「郵便番号が無い」状態は列を直接消して作り、
     * 書き込み経路の入口であるイベントをコミット付きで発行して、リスナーが4列を NULL に揃えることを検査する。
     */
    @Test
    @DisplayName("AC-4: 郵便番号が消去された利用者のイベントを処理すると地域4列が NULL になる")
    void ac4_郵便番号消去で4列NULL() {
        UserEntity user = fx.user("JP", "ja", RegionTestFixture.CHIYODA_POSTAL, "13", "13101");

        transactionTemplate.executeWithoutResult(status -> {
            jdbc.update("UPDATE users SET postal_code = NULL WHERE id = ?", user.getId());
            eventPublisher.publish(new UserPostalCodeUpdatedEvent(user.getId()));
        });

        awaitRegion(user.getId(), RegionTestFixture.Region.NONE);
    }

    @Test
    @DisplayName("AC-5: マスタに無い郵便番号（000-0099）に変えると地域4列が NULL になる（以前の値を残さない）")
    void ac5_マスタ未収録の郵便番号は4列NULL() throws Exception {
        UserEntity user = fx.user(null, "ja", RegionTestFixture.CHIYODA_POSTAL, "13", "13101");

        MvcResult result = doPut(user, body().put("postalCode", "000-0099"));

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        awaitRegion(user.getId(), RegionTestFixture.Region.NONE);
    }

    /** 6桁を0埋めすると 0100000（秋田市）に当たる。郵便番号を省いた据置の更新は形式検査を通らないので起こり得る。 */
    @Test
    @DisplayName("AC-5: 6桁の番号は0埋めせず未収録扱い（4列 NULL）")
    void ac5_6桁の番号は0埋めしない() throws Exception {
        jdbc.update("INSERT IGNORE INTO postal_code_regions (postal_code, prefecture_code, city_code) "
                + "VALUES ('0100000', '05', '05201')");
        UserEntity user = fx.user(null, "zh", "100000", "13", "13101");

        MvcResult result = doPut(user, body().put("locale", "ja"));

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        awaitRegion(user.getId(), RegionTestFixture.Region.NONE);
    }

    @Test
    @DisplayName("AC-5: 8桁の番号は未収録扱い（4列 NULL）")
    void ac5_8桁の番号は4列NULL() throws Exception {
        UserEntity user = fx.user(null, "zh", "10000011", "13", "13101");

        MvcResult result = doPut(user, body().put("locale", "ja"));

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        awaitRegion(user.getId(), RegionTestFixture.Region.NONE);
    }

    @Test
    @DisplayName("AC-6: 同一県内で複数市区町村にまたがる郵便番号は県のみ（13）保存し、市区町村コードと hash は NULL")
    void ac6_同一県内またがりは県のみ() throws Exception {
        UserEntity user = fx.user(null, "ja", RegionTestFixture.TSURUMI_POSTAL, "14", "14101");

        MvcResult result = doPut(user, body().put("postalCode", "000-0011"));

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        awaitRegion(user.getId(), fx.expected("13", null));
    }

    @Test
    @DisplayName("AC-6: 県をまたぐ郵便番号は都道府県・市区町村とも NULL")
    void ac6_県またがりは両方NULL() throws Exception {
        UserEntity user = fx.user(null, "ja", RegionTestFixture.CHIYODA_POSTAL, "13", "13101");

        MvcResult result = doPut(user, body().put("postalCode", "000-0012"));

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        awaitRegion(user.getId(), RegionTestFixture.Region.NONE);
    }

    /**
     * 書き込みの失敗は、マスタ表を一時的に改名して実物の SQL 失敗として起こす（自分の Bean はモックしない）。
     * 改名は finally で必ず戻す。
     */
    @Test
    @DisplayName("AC-10: 地域の書き込み（リスナー）が失敗してもプロフィール更新は 200 で確定し、失敗は WARN 以上でログに残る")
    void ac10_リスナー失敗でもプロフィール更新は成功しログに残る() throws Exception {
        UserEntity user = fx.user(null, "ja", RegionTestFixture.CHIYODA_POSTAL, "13", "13101");
        Logger logger = (Logger) LoggerFactory.getLogger(UserRegionCodeEventListener.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        MvcResult result;
        jdbc.execute("RENAME TABLE postal_code_regions TO postal_code_regions_cmp1824_off");
        try {
            result = doPut(user, body().put("postalCode", "160-0022"));
        } finally {
            jdbc.execute("RENAME TABLE postal_code_regions_cmp1824_off TO postal_code_regions");
            logger.detachAppender(appender);
        }

        assertThat(result.getResponse().getStatus()).as("プロフィール更新は成功のまま").isEqualTo(200);
        assertThat(userRepository.findById(user.getId()).orElseThrow().getPostalCode())
                .as("郵便番号の更新はコミットされている").isEqualTo("160-0022");
        List<ILoggingEvent> failures = appender.list.stream()
                .filter(e -> e.getLevel().isGreaterOrEqual(Level.WARN))
                .filter(e -> e.getFormattedMessage().contains(String.valueOf(user.getId())))
                .toList();
        assertThat(failures).as("リスナーの失敗が userId 付きで WARN 以上に記録される").isNotEmpty();
    }

    @Test
    @DisplayName("AC-11: 退会（匿名化）で地域4列が NULL になる（回帰防止）")
    void ac11_退会で4列NULL() {
        UserEntity user = fx.user(null, "ja", RegionTestFixture.CHIYODA_POSTAL, "13", "13101");

        transactionTemplate.executeWithoutResult(status -> {
            UserEntity managed = userRepository.findById(user.getId()).orElseThrow();
            managed.anonymize();
            userRepository.save(managed);
        });

        assertThat(fx.region(user.getId())).isEqualTo(RegionTestFixture.Region.NONE);
    }

    // ------------------------------------------------------------------

    private void awaitRegion(Long userId, RegionTestFixture.Region expected) {
        await().atMost(WAIT).untilAsserted(() -> assertThat(fx.region(userId)).isEqualTo(expected));
    }

    private ObjectNode body() {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("timezone", "Asia/Tokyo");
        return node;
    }

    private MvcResult doPut(UserEntity user, ObjectNode json) throws Exception {
        return mockMvc.perform(put(ME)
                        .with(authentication(new UsernamePasswordAuthenticationToken(
                                String.valueOf(user.getId()), null, List.of())))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(json)))
                .andReturn();
    }
}
