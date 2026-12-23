package com.mannschaft.app.advertising.campaign.service;

import com.mannschaft.app.advertising.agegate.AdAgeTestUsers;
import com.mannschaft.app.advertising.campaign.entity.AdMessagingCampaign;
import com.mannschaft.app.advertising.campaign.entity.AdMessagingCampaignChannel;
import com.mannschaft.app.advertising.campaign.entity.UserAdPreference;
import com.mannschaft.app.advertising.campaign.enums.AdCampaignStatus;
import com.mannschaft.app.advertising.campaign.enums.AdChannelType;
import com.mannschaft.app.advertising.campaign.enums.AdModerationStatus;
import com.mannschaft.app.advertising.campaign.repository.AdCampaignDeliveryClaimRepository;
import com.mannschaft.app.advertising.campaign.repository.AdMessagingCampaignChannelRepository;
import com.mannschaft.app.advertising.campaign.repository.AdMessagingCampaignRepository;
import com.mannschaft.app.advertising.campaign.repository.UserAdPreferenceRepository;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * CMP-261216-1823 メッセージ型の実配信（{@link AdCampaignDeliveryDispatcher#deliverForUser}）で
 * 未成年・年齢不明に配信せず、claim / FreqCap も消費しないことの受け入れテスト（試練 / red 先行）。
 *
 * <p>金型は {@link AdCampaignDeliveryDispatcherRollbackIntegrationTest}（CMP-261009-0010 D3）。共有基底は
 * {@link StringRedisTemplate} をモック化するため、FreqCap は専用の {@code valkey:8-alpine} に実接続する。
 * Dispatcher は局所 context で組むが、<b>親に共有 context を据え</b>、FreqCap（実 Valkey）と外部送信チャネル
 * （ANNOUNCEMENT / EMAIL / PUSH の tripwire）だけを同名 Bean で上書きする。Dispatcher のそれ以外の協力者
 * （受信設定・claim・BANNER・年齢判定の窓口など）は親の実 Bean をコンストラクタ autowire で受け取るので、
 * 出陣で Dispatcher に窓口が注入されても本試験の組み立ては変わらない。</p>
 *
 * <p>配信は commit を観測するため {@code @Transactional} で包まず、作った行は {@link #cleanUp()} で消す。</p>
 */
@DisplayName("CMP-261216-1823 メッセージ型の実配信から未成年・年齢不明を外す（試練）")
@EnabledIf("com.mannschaft.app.advertising.campaign.service.AdCampaignDeliveryDispatcherAgeExclusionIT#isDockerAvailable")
class AdCampaignDeliveryDispatcherAgeExclusionIT extends AbstractMySqlIntegrationTest {

    private static final DockerImageName VALKEY_IMAGE = DockerImageName.parse("valkey/valkey:8-alpine");
    private static final ZoneId TOKYO = ZoneId.of("Asia/Tokyo");

    @SuppressWarnings("resource")
    private static final GenericContainer<?> VALKEY = new GenericContainer<>(VALKEY_IMAGE)
            .withExposedPorts(6379)
            .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofSeconds(120)));

    private static LettuceConnectionFactory valkeyConnectionFactory;
    private static StringRedisTemplate valkeyTemplate;

    @Autowired private ApplicationContext applicationContext;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private EncryptionService encryptionService;
    @Autowired private UserRepository userRepository;
    @Autowired private UserAdPreferenceRepository preferenceRepository;
    @Autowired private AdMessagingCampaignRepository campaignRepository;
    @Autowired private AdMessagingCampaignChannelRepository channelRepository;
    @Autowired private AdCampaignDeliveryClaimRepository claimRepository;

    private AnnotationConfigApplicationContext local;
    private AdCampaignDeliveryDispatcher dispatcher;
    private AdFrequencyCapService frequencyCapService;
    private AdAnnouncementChannelService announcementTripwire;
    private AdEmailChannelService emailTripwire;
    private AdPushChannelService pushTripwire;
    private AdAgeTestUsers users;
    private AdMessagingCampaign campaign;

    public static boolean isDockerAvailable() {
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        } catch (Exception e) {
            return false;
        }
    }

    @BeforeAll
    static void startValkey() {
        VALKEY.start();
        valkeyConnectionFactory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(VALKEY.getHost(), VALKEY.getFirstMappedPort()));
        valkeyConnectionFactory.afterPropertiesSet();
        valkeyTemplate = new StringRedisTemplate(valkeyConnectionFactory);
    }

    @AfterAll
    static void stopValkey() {
        if (valkeyConnectionFactory != null) valkeyConnectionFactory.destroy();
        if (VALKEY.isRunning()) VALKEY.stop();
    }

    @BeforeEach
    void setUp() {
        flushValkey();
        users = new AdAgeTestUsers(jdbc, encryptionService);
        campaign = persistCampaign();
        for (AdChannelType type : AdChannelType.values()) {
            channelRepository.saveAndFlush(AdMessagingCampaignChannel.builder()
                    .campaignId(campaign.getId()).channelType(type).locale("ja")
                    .bodyMarkdown("CMP-1823 " + type)
                    .bannerCreativeId(type == AdChannelType.BANNER ? 1L : null).build());
        }
        createDispatcher();
    }

    @AfterEach
    void cleanUp() {
        try {
            if (local != null) local.close();
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                if (campaign != null) {
                    jdbc.update("DELETE FROM ad_campaign_delivery_claims WHERE campaign_id = UUID_TO_BIN(?)",
                            campaign.getId().toString());
                    jdbc.update("DELETE FROM ad_banner_deliveries WHERE campaign_id = UUID_TO_BIN(?)",
                            campaign.getId().toString());
                    channelRepository.deleteByCampaignId(campaign.getId());
                    campaignRepository.deleteById(campaign.getId());
                }
                if (users != null) users.cleanUp();
            });
        } finally {
            flushValkey();
        }
    }

    @Test
    @DisplayName("AC-3: deliverForUser は4チャネル登録でも17歳・年齢不明にはどのチャネルも呼ばない。成人には4チャネルとも配信される")
    void ac3_17歳と年齢不明には実配信しない() {
        LocalDate today = LocalDate.now(TOKYO);
        Long minor = users.withBirthDate(today.minusYears(17).minusDays(10), "Asia/Tokyo", null);
        Long noInfo = users.withoutBirthInfo(null);
        Long adult = users.withBirthDate(today.minusYears(30), "Asia/Tokyo", null);
        acceptAll(minor);
        acceptAll(noInfo);
        acceptAll(adult);

        for (Long excluded : new Long[] {minor, noInfo}) {
            assertThat(dispatcher.deliverForUser(campaign, excluded)).as("userId=%d は非配信", excluded)
                    .isNotEqualTo(AdDeliveryOutcome.DELIVERED);
            assertThat(countBannerDeliveries(excluded)).as("BANNER 予約は作られない").isZero();
            verify(announcementTripwire, never()).deliver(Mockito.any(), Mockito.any(), Mockito.eq(excluded));
            verify(emailTripwire, never()).deliver(Mockito.any(), Mockito.any(), Mockito.eq(excluded));
            verify(pushTripwire, never()).deliver(Mockito.any(), Mockito.any(), Mockito.eq(excluded));
            verify(pushTripwire, never()).requestDelivery(Mockito.any(), Mockito.any(), Mockito.eq(excluded));
        }

        assertThat(dispatcher.deliverForUser(campaign, adult)).as("成人は配信される（陽性対照）")
                .isEqualTo(AdDeliveryOutcome.DELIVERED);
        verify(announcementTripwire).deliver(Mockito.any(), Mockito.any(), Mockito.eq(adult));
        verify(emailTripwire).deliver(Mockito.any(), Mockito.any(), Mockito.eq(adult));
        verify(pushTripwire).requestDelivery(Mockito.any(), Mockito.any(), Mockito.eq(adult));
        assertThat(countBannerDeliveries(adult)).isEqualTo(1);
    }

    @Test
    @DisplayName("AC-6: 配信直前で外れた17歳・年齢不明の利用者は claim 行も FreqCap カウンタ（実Valkey）も消費しない")
    void ac6_外れた利用者はclaimとFreqCapを消費しない() {
        LocalDate today = LocalDate.now(TOKYO);
        Long minor = users.withBirthDate(today.minusYears(17).minusDays(10), "Asia/Tokyo", null);
        Long noInfo = users.withoutBirthInfo(null);
        Long yearOnly = users.withBirthYearOnly(1990, null);
        acceptAll(minor);
        acceptAll(noInfo);
        acceptAll(yearOnly);
        LocalDate weekStart = frequencyCapService.currentWeekStart(TOKYO);

        for (Long userId : new Long[] {minor, noInfo, yearOnly}) {
            assertThat(dispatcher.deliverForUser(campaign, userId)).as("userId=%d は非配信", userId)
                    .isNotEqualTo(AdDeliveryOutcome.DELIVERED);
            assertThat(claimRepository.findClaimedUserIds(campaign.getId(), weekStart.minusDays(8), weekStart.plusDays(1)))
                    .as("userId=%d の claim 行は残らない", userId).doesNotContain(userId);
            assertThat(valkeyTemplate.opsForValue().get(AdFrequencyCapService.buildTotalKey(userId, weekStart)))
                    .as("userId=%d の週合計 FreqCap は消費されない", userId).isIn(null, "0");
            assertThat(valkeyTemplate.opsForValue().get(AdFrequencyCapService.buildPerAdvertiserKey(
                    campaign.getAdvertiserAccountId(), userId, weekStart)))
                    .as("userId=%d の広告主別 FreqCap は消費されない", userId).isIn(null, "0");
            assertThat(countBannerDeliveries(userId)).isZero();
        }
    }

    // ------------------------------------------------------------------

    private void createDispatcher() {
        announcementTripwire = Mockito.mock(AdAnnouncementChannelService.class);
        emailTripwire = Mockito.mock(AdEmailChannelService.class);
        pushTripwire = Mockito.mock(AdPushChannelService.class);
        local = new AnnotationConfigApplicationContext();
        local.setParent(applicationContext);
        local.register(TransactionalFixtures.class);
        // 親の同名 Bean を上書きする: FreqCap は実 Valkey、外部送信チャネルは tripwire。
        local.registerBean("adFrequencyCapService", AdFrequencyCapService.class,
                () -> new AdFrequencyCapService(valkeyTemplate, userRepository, new AdFrequencyCapConfig(),
                        Clock.systemUTC()));
        local.registerBean("adAnnouncementChannelService", AdAnnouncementChannelService.class, () -> announcementTripwire);
        local.registerBean("adEmailChannelService", AdEmailChannelService.class, () -> emailTripwire);
        local.registerBean("adPushChannelService", AdPushChannelService.class, () -> pushTripwire);
        // Dispatcher 本体はコンストラクタ autowire（局所 → 親の順に解決）。
        local.registerBean("adCampaignDeliveryDispatcher", AdCampaignDeliveryDispatcher.class);
        local.refresh();
        dispatcher = local.getBean("adCampaignDeliveryDispatcher", AdCampaignDeliveryDispatcher.class);
        frequencyCapService = local.getBean("adFrequencyCapService", AdFrequencyCapService.class);
    }

    private AdMessagingCampaign persistCampaign() {
        LocalDateTime now = LocalDateTime.now();
        return campaignRepository.saveAndFlush(AdMessagingCampaign.builder()
                .advertiserAccountId(91823L).scopeType(ScopeType.ORGANIZATION).scopeId(91824L)
                .name("CMP-1823 age gate " + UUID.randomUUID()).status(AdCampaignStatus.DELIVERING)
                .moderationStatus(AdModerationStatus.APPROVED).totalBudgetYen(50_000L).consumedBudgetYen(0L)
                .startsAt(now.minusDays(1)).endsAt(now.plusDays(1)).scheduledTimezone("Asia/Tokyo")
                .createdByUserId(91825L).build());
    }

    private void acceptAll(Long userId) {
        preferenceRepository.saveAndFlush(UserAdPreference.builder().userId(userId)
                .acceptAnnouncementAds(true).acceptEmailAds(true).acceptPushAds(true).acceptBannerAds(true)
                .blockedAdvertiserAccountIds("[]").unsubscribeTokenVersion(1).build());
    }

    private long countBannerDeliveries(Long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM ad_banner_deliveries "
                + "WHERE campaign_id = UUID_TO_BIN(?) AND user_id = ?", Long.class, campaign.getId().toString(), userId);
    }

    private static void flushValkey() {
        if (valkeyConnectionFactory == null) return;
        try (var connection = valkeyConnectionFactory.getConnection()) {
            connection.serverCommands().flushAll();
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableTransactionManagement(proxyTargetClass = true)
    private static class TransactionalFixtures { }
}
