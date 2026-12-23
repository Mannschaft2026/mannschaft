package com.mannschaft.app.advertising.campaign.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import com.mannschaft.app.advertising.campaign.entity.AdMessagingCampaign;
import com.mannschaft.app.advertising.campaign.entity.AdMessagingCampaignChannel;
import com.mannschaft.app.advertising.campaign.entity.UserAdPreference;
import com.mannschaft.app.advertising.campaign.enums.AdCampaignStatus;
import com.mannschaft.app.advertising.campaign.enums.AdChannelType;
import com.mannschaft.app.advertising.campaign.enums.AdModerationStatus;
import com.mannschaft.app.advertising.campaign.repository.AdBannerDeliveryRepository;
import com.mannschaft.app.advertising.campaign.repository.AdCampaignDeliveryClaimRepository;
import com.mannschaft.app.advertising.campaign.repository.AdMessagingCampaignChannelRepository;
import com.mannschaft.app.advertising.campaign.repository.AdMessagingCampaignRepository;
import com.mannschaft.app.advertising.campaign.repository.UserAdPreferenceRepository;
import com.mannschaft.app.advertising.service.AdAgeEligibilityService;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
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
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * CMP-261009-0010 D3: 0 配信時の claim / FreqCap 返却を、実MySQL・実Valkey・実Dispatcherで検証する。
 *
 * <p>共有 {@link AbstractMySqlIntegrationTest} は {@link StringRedisTemplate} をモック化するため、この試験は
 * 専用 {@code valkey:8-alpine} に直接接続する。実Dispatcherとその {@code REQUIRES_NEW} claim / banner
 * チャネルを局所 transaction proxy として組み、親contextの実JPA repositoryを渡す。BANNERだけを登録し、
 * ANNOUNCEMENT / EMAIL / PUSH は呼ばれたら失敗するtripwireにするため、外部送信を模擬成功させない。</p>
 *
 * <p>これは worker のキャンペーン例外継続や ShedLock を再検証する試験ではない。BANNER opt-out により
 * 0 配信となった受信者が claim / FreqCap を残さず、別受信者と設定変更後の再試行を
 * 阻害しないことだけを測る。</p>
 */
@DisplayName("CMP-261009-0010 D3 実Dispatcherのclaim/FreqCap返却IT")
@EnabledIf("com.mannschaft.app.advertising.campaign.service.AdCampaignDeliveryDispatcherRollbackIntegrationTest#isDockerAvailable")
class AdCampaignDeliveryDispatcherRollbackIntegrationTest extends AbstractMySqlIntegrationTest {

    private static final DockerImageName VALKEY_IMAGE = DockerImageName.parse("valkey/valkey:8-alpine");
    private static final ZoneId TOKYO = ZoneId.of("Asia/Tokyo");

    @SuppressWarnings("resource")
    private static final GenericContainer<?> VALKEY = new GenericContainer<>(VALKEY_IMAGE)
            .withExposedPorts(6379)
            .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofSeconds(120)));

    private static LettuceConnectionFactory valkeyConnectionFactory;
    private static StringRedisTemplate valkeyTemplate;

    @Autowired private DataSource dataSource;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private UserRepository userRepository;
    @Autowired private UserLocaleCache userLocaleCache;
    @Autowired private EncryptionService encryptionService;
    @Autowired private AdAgeEligibilityService adAgeEligibilityService;
    @Autowired private UserAdPreferenceRepository preferenceRepository;
    @Autowired private AdMessagingCampaignRepository campaignRepository;
    @Autowired private AdMessagingCampaignChannelRepository channelRepository;
    @Autowired private AdCampaignDeliveryClaimRepository claimRepository;
    @Autowired private AdBannerDeliveryRepository bannerDeliveryRepository;

    private AnnotationConfigApplicationContext local;
    private JdbcTemplate jdbc;
    private AdCampaignDeliveryDispatcher dispatcher;
    private AdFrequencyCapService frequencyCapService;
    private AdFrequencyCapConfig frequencyCapConfig;
    private AdMessagingCampaign campaign;
    private Long deniedUserId;
    private Long allowedUserId;
    private UserAdPreference deniedPreference;
    private AdAnnouncementChannelService announcementTripwire;
    private AdEmailChannelService emailTripwire;
    private AdPushChannelService pushTripwire;
    private String bannerInsertFailureTrigger;

    public static boolean isDockerAvailable() {
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        } catch (Exception e) {
            return false;
        }
    }

    @BeforeAll
    static void startValkey() {
        // Docker 不在だけは @EnabledIf でskipする。利用可能と判定後の起動失敗はCI失敗として扱う。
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
        jdbc = new JdbcTemplate(dataSource);
        flushValkey();
        campaign = persistCampaign();
        deniedUserId = insertUser("cmp261009-denied-" + UUID.randomUUID() + "@example.test");
        allowedUserId = insertUser("cmp261009-allowed-" + UUID.randomUUID() + "@example.test");
        deniedPreference = savePreference(deniedUserId, false);
        savePreference(allowedUserId, true);
        channelRepository.saveAndFlush(AdMessagingCampaignChannel.builder()
                .campaignId(campaign.getId()).channelType(AdChannelType.BANNER).locale("ja")
                .bodyMarkdown("D3 banner only").bannerCreativeId(1L).build());
        createDispatcher();
    }

    @AfterEach
    void cleanUp() {
        try {
            removeBannerInsertFailureTrigger();
            if (local != null) local.close();
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                if (campaign != null) {
                    jdbc.update("DELETE FROM ad_campaign_delivery_claims WHERE campaign_id = UUID_TO_BIN(?)", campaign.getId().toString());
                    jdbc.update("DELETE FROM ad_banner_deliveries WHERE campaign_id = UUID_TO_BIN(?)", campaign.getId().toString());
                    channelRepository.deleteByCampaignId(campaign.getId());
                    campaignRepository.deleteById(campaign.getId());
                }
                for (Long userId : new Long[] {deniedUserId, allowedUserId}) {
                    if (userId != null) {
                        preferenceRepository.deleteByUserId(userId);
                        jdbc.update("DELETE FROM users WHERE id = ?", userId);
                    }
                }
            });
        } finally {
            flushValkey();
        }
    }

    private static void flushValkey() {
        if (valkeyConnectionFactory == null) return;
        try (var connection = valkeyConnectionFactory.getConnection()) {
            connection.serverCommands().flushAll();
        }
    }

    @Test
    @DisplayName("BANNER opt-outの0配信はclaim/FreqCapを返却し、別受信者と設定変更後の再試行を継続する")
    void D3_ゼロ配信はclaimとFreqCapを返却して再試行を妨げない() {
        LocalDate weekStart = frequencyCapService.currentWeekStart(TOKYO);

        assertThat(dispatcher.deliverForUser(campaign, deniedUserId)).isEqualTo(AdDeliveryOutcome.SKIPPED);
        assertClaimAbsent(deniedUserId, weekStart);
        assertFrequencyCounters(deniedUserId, weekStart, "0");
        assertThat(countBannerDeliveries(deniedUserId)).isZero();

        assertThat(dispatcher.deliverForUser(campaign, allowedUserId)).isEqualTo(AdDeliveryOutcome.DELIVERED);
        assertClaimPresent(allowedUserId, weekStart);
        assertFrequencyCounters(allowedUserId, weekStart, "1");
        assertThat(countBannerDeliveries(allowedUserId)).isEqualTo(1);

        deniedPreference.setAcceptBannerAds(true);
        preferenceRepository.saveAndFlush(deniedPreference);
        assertThat(dispatcher.deliverForUser(campaign, deniedUserId)).isEqualTo(AdDeliveryOutcome.DELIVERED);
        assertClaimPresent(deniedUserId, weekStart);
        assertFrequencyCounters(deniedUserId, weekStart, "1");
        assertThat(countBannerDeliveries(deniedUserId)).isEqualTo(1);
        assertThat(bannerDeliveryRepository.countByCampaignId(campaign.getId())).isEqualTo(2);

        verify(announcementTripwire, never()).deliver(Mockito.any(), Mockito.any(), Mockito.anyLong());
        verify(emailTripwire, never()).deliver(Mockito.any(), Mockito.any(), Mockito.anyLong());
        verify(pushTripwire, never()).deliver(Mockito.any(), Mockito.any(), Mockito.anyLong());
        verify(pushTripwire, never()).requestDelivery(Mockito.any(), Mockito.any(), Mockito.anyLong());
    }

    @Test
    @DisplayName("D3: BANNER予約のcommit失敗はclaimとFreqCapを返却し、別受信者と再試行を阻害しない")
    void D3_BANNER予約commit失敗は補償して別受信者と再試行を継続する() {
        assertThat(dataSource).isInstanceOf(HikariDataSource.class);
        assertThat(((HikariDataSource) dataSource).getMaximumPoolSize())
                .as("dispatcherとBANNERの入れ子REQUIRES_NEWに必要な接続余裕")
                .isGreaterThanOrEqualTo(2);
        LocalDate weekStart = frequencyCapService.currentWeekStart(TOKYO);
        deniedPreference.setAcceptBannerAds(true);
        preferenceRepository.saveAndFlush(deniedPreference);
        installBannerInsertFailureTrigger(deniedUserId);

        assertThat(dispatcher.deliverForUser(campaign, deniedUserId)).isEqualTo(AdDeliveryOutcome.SKIPPED);
        assertClaimAbsent(deniedUserId, weekStart);
        assertFrequencyCounters(deniedUserId, weekStart, "0");
        assertThat(countBannerDeliveries(deniedUserId)).isZero();

        assertThat(dispatcher.deliverForUser(campaign, allowedUserId)).isEqualTo(AdDeliveryOutcome.DELIVERED);
        assertClaimPresent(allowedUserId, weekStart);
        assertFrequencyCounters(allowedUserId, weekStart, "1");
        assertThat(countBannerDeliveries(allowedUserId)).isEqualTo(1);

        removeBannerInsertFailureTrigger();
        assertThat(dispatcher.deliverForUser(campaign, deniedUserId)).isEqualTo(AdDeliveryOutcome.DELIVERED);
        assertClaimPresent(deniedUserId, weekStart);
        assertFrequencyCounters(deniedUserId, weekStart, "1");
        assertThat(countBannerDeliveries(deniedUserId)).isEqualTo(1);
        assertThat(countBannerDeliveries(allowedUserId)).isEqualTo(1);
    }

    @Test
    @DisplayName("D3: 先行ANNOUNCEMENT成功後のBANNER予約commit失敗はclaimと枠を保持し再送しない")
    void D3_先行成功後のBANNER予約commit失敗は補償対象にしない() {
        LocalDate weekStart = frequencyCapService.currentWeekStart(TOKYO);
        frequencyCapConfig.setWeeklyPerAdvertiser(2);
        deniedPreference.setAcceptBannerAds(true);
        preferenceRepository.saveAndFlush(deniedPreference);
        channelRepository.saveAndFlush(AdMessagingCampaignChannel.builder()
                .campaignId(campaign.getId()).channelType(AdChannelType.ANNOUNCEMENT).locale("ja")
                .bodyMarkdown("D3 announcement tripwire").build());
        installBannerInsertFailureTrigger(deniedUserId);

        assertThat(dispatcher.deliverForUser(campaign, deniedUserId)).isEqualTo(AdDeliveryOutcome.DELIVERED);
        assertClaimPresent(deniedUserId, weekStart);
        assertFrequencyCounters(deniedUserId, weekStart, "1");
        assertThat(countBannerDeliveries(deniedUserId)).isZero();
        verify(announcementTripwire).deliver(Mockito.any(), Mockito.any(), Mockito.eq(deniedUserId));

        assertThat(dispatcher.deliverForUser(campaign, deniedUserId))
                .isEqualTo(AdDeliveryOutcome.SKIPPED_ALREADY_CLAIMED);
        assertFrequencyCounters(deniedUserId, weekStart, "1");
        verify(announcementTripwire, Mockito.times(1))
                .deliver(Mockito.any(), Mockito.any(), Mockito.eq(deniedUserId));
    }

    @Test
    @DisplayName("D3: BANNER予約確定後に親TXがcommit失敗しても予約・claim・FreqCapを部分確定し重複させない")
    void D3_BANNER予約確定後の親TXcommit失敗は部分確定を保持する() {
        LocalDate weekStart = frequencyCapService.currentWeekStart(TOKYO);
        frequencyCapConfig.setWeeklyPerAdvertiser(2);
        deniedPreference.setAcceptBannerAds(true);
        preferenceRepository.saveAndFlush(deniedPreference);
        channelRepository.saveAndFlush(AdMessagingCampaignChannel.builder()
                .campaignId(campaign.getId()).channelType(AdChannelType.ANNOUNCEMENT).locale("ja")
                .bodyMarkdown("D3 outer transaction failure tripwire").build());
        Mockito.doAnswer(invocation -> {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void beforeCommit(boolean readOnly) {
                    throw new IllegalStateException("D3 outer transaction commit failure");
                }
            });
            return null;
        }).when(announcementTripwire).deliver(Mockito.any(), Mockito.any(), Mockito.eq(deniedUserId));

        // BANNER は内側 REQUIRES_NEW で確定済み。親 TX の失敗で claim/FreqCap を返すと同週二重配信になる。
        assertThatThrownBy(() -> dispatcher.deliverForUser(campaign, deniedUserId))
                .isInstanceOf(RuntimeException.class);
        assertClaimPresent(deniedUserId, weekStart);
        assertFrequencyCounters(deniedUserId, weekStart, "1");
        assertThat(countBannerDeliveries(deniedUserId)).isEqualTo(1);

        assertThat(dispatcher.deliverForUser(campaign, deniedUserId))
                .isEqualTo(AdDeliveryOutcome.SKIPPED_ALREADY_CLAIMED);
        assertFrequencyCounters(deniedUserId, weekStart, "1");
        assertThat(countBannerDeliveries(deniedUserId)).isEqualTo(1);
    }

    @Test
    @DisplayName("D3: 同一campaign/userの並行dispatcherはBANNER予約・claim・FreqCapを各1件に保つ")
    void D3_同一受信者の並行dispatcherは重複予約しない() throws Exception {
        LocalDate weekStart = frequencyCapService.currentWeekStart(TOKYO);
        frequencyCapConfig.setWeeklyPerAdvertiser(2);
        deniedPreference.setAcceptBannerAds(true);
        preferenceRepository.saveAndFlush(deniedPreference);
        var start = new CyclicBarrier(2);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return dispatcher.deliverForUser(campaign, deniedUserId);
            });
            var second = executor.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return dispatcher.deliverForUser(campaign, deniedUserId);
            });
            assertThat(List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(AdDeliveryOutcome.DELIVERED, AdDeliveryOutcome.SKIPPED_ALREADY_CLAIMED);
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
        assertClaimPresent(deniedUserId, weekStart);
        assertFrequencyCounters(deniedUserId, weekStart, "1");
        assertThat(countBannerDeliveries(deniedUserId)).isEqualTo(1);
    }

    private void installBannerInsertFailureTrigger(Long userId) {
        bannerInsertFailureTrigger = "cmp_d3_banner_fail_" + UUID.randomUUID().toString().replace("-", "");
        jdbc.execute("CREATE TRIGGER " + bannerInsertFailureTrigger
                + " BEFORE INSERT ON ad_banner_deliveries FOR EACH ROW "
                + "SET NEW.month_key = IF(NEW.campaign_id = UUID_TO_BIN('" + campaign.getId()
                + "') AND NEW.user_id = " + userId + ", NULL, NEW.month_key)");
    }

    private void removeBannerInsertFailureTrigger() {
        if (bannerInsertFailureTrigger != null) {
            jdbc.execute("DROP TRIGGER IF EXISTS " + bannerInsertFailureTrigger);
            bannerInsertFailureTrigger = null;
        }
    }

    private void createDispatcher() {
        announcementTripwire = Mockito.mock(AdAnnouncementChannelService.class);
        emailTripwire = Mockito.mock(AdEmailChannelService.class);
        pushTripwire = Mockito.mock(AdPushChannelService.class);
        local = new AnnotationConfigApplicationContext();
        local.register(TransactionalFixtures.class);
        local.registerBean(PlatformTransactionManager.class, () -> transactionManager);
        local.registerBean(UserAdPreferenceService.class,
                () -> new UserAdPreferenceService(preferenceRepository, objectMapper));
        frequencyCapConfig = new AdFrequencyCapConfig();
        local.registerBean(AdFrequencyCapService.class,
                () -> new AdFrequencyCapService(valkeyTemplate, userRepository, frequencyCapConfig, Clock.systemUTC()));
        local.registerBean(AdCampaignDeliveryClaimService.class,
                () -> new AdCampaignDeliveryClaimService(claimRepository));
        local.registerBean(AdBannerChannelService.class, () -> new AdBannerChannelService(bannerDeliveryRepository));
        local.registerBean(AdCampaignDeliveryDispatcher.class, () -> new AdCampaignDeliveryDispatcher(
                local.getBean(UserAdPreferenceService.class), local.getBean(AdFrequencyCapService.class),
                local.getBean(AdCampaignDeliveryClaimService.class), channelRepository, userLocaleCache,
                announcementTripwire, emailTripwire, pushTripwire, local.getBean(AdBannerChannelService.class),
                adAgeEligibilityService));
        local.refresh();
        dispatcher = local.getBean(AdCampaignDeliveryDispatcher.class);
        frequencyCapService = local.getBean(AdFrequencyCapService.class);
    }

    private AdMessagingCampaign persistCampaign() {
        LocalDateTime now = LocalDateTime.now();
        return campaignRepository.saveAndFlush(AdMessagingCampaign.builder()
                .advertiserAccountId(91001L).scopeType(ScopeType.ORGANIZATION).scopeId(91002L)
                .name("CMP-261009 D3 rollback").status(AdCampaignStatus.DELIVERING)
                .moderationStatus(AdModerationStatus.APPROVED).totalBudgetYen(50_000L).consumedBudgetYen(0L)
                .startsAt(now.minusDays(1)).endsAt(now.plusDays(1)).scheduledTimezone("Asia/Tokyo")
                .createdByUserId(91003L).build());
    }

    private Long insertUser(String email) {
        var emailColumns = MembershipTestHelper.userEmailColumns(jdbc, email);
        jdbc.update("INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, status, is_searchable, "
                        + "handle_searchable, contact_approval_required, online_visibility, dm_receive_from, "
                        + "encryption_key_version, locale, timezone, reporting_restricted, follow_list_visibility, "
                        + "care_notification_enabled, offline_only, birth_year, birth_date, created_at, updated_at) "
                        + "VALUES (?, ?, 'D3', '受信者', 'D3受信者', 'ACTIVE', 1, 1, 1, 'NOBODY', 'ANYONE', 1, "
                        + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, 1990, ?, NOW(), NOW())",
                emailColumns.ciphertext(), emailColumns.lookup(), encryptionService.encrypt("1990-01-01"));
        return jdbc.queryForObject("SELECT id FROM users WHERE email_lookup = ?", Long.class, emailColumns.lookup());
    }

    private UserAdPreference savePreference(Long userId, boolean acceptBanner) {
        return preferenceRepository.saveAndFlush(UserAdPreference.builder().userId(userId)
                .acceptAnnouncementAds(true).acceptEmailAds(true).acceptPushAds(true).acceptBannerAds(acceptBanner)
                .blockedAdvertiserAccountIds("[]").unsubscribeTokenVersion(1).build());
    }

    private void assertClaimAbsent(Long userId, LocalDate weekStart) {
        assertThat(claimRepository.findClaimedUserIds(campaign.getId(), weekStart.minusDays(8), weekStart.plusDays(1)))
                .doesNotContain(userId);
    }

    private void assertClaimPresent(Long userId, LocalDate weekStart) {
        assertThat(claimRepository.findClaimedUserIds(campaign.getId(), weekStart.minusDays(8), weekStart.plusDays(1)))
                .contains(userId);
    }

    private void assertFrequencyCounters(Long userId, LocalDate weekStart, String expected) {
        assertThat(valkeyTemplate.opsForValue().get(AdFrequencyCapService.buildTotalKey(userId, weekStart)))
                .isEqualTo(expected);
        assertThat(valkeyTemplate.opsForValue().get(AdFrequencyCapService.buildPerAdvertiserKey(
                campaign.getAdvertiserAccountId(), userId, weekStart))).isEqualTo(expected);
    }

    private long countBannerDeliveries(Long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM ad_banner_deliveries "
                + "WHERE campaign_id = UUID_TO_BIN(?) AND user_id = ?", Long.class, campaign.getId().toString(), userId);
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableTransactionManagement(proxyTargetClass = true)
    private static class TransactionalFixtures { }
}
