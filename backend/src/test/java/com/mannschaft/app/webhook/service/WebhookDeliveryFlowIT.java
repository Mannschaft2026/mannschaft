package com.mannschaft.app.webhook.service;

import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.event.ReliableEvent;
import com.mannschaft.app.common.ratelimit.ValkeyRateLimiter;
import com.mannschaft.app.event.EventScopeType;
import com.mannschaft.app.event.EventStatus;
import com.mannschaft.app.event.entity.EventVisibility;
import com.mannschaft.app.event.entity.EventEntity;
import com.mannschaft.app.event.event.EventPublishedReliableEvent;
import com.mannschaft.app.event.repository.EventRepository;
import com.mannschaft.app.membership.event.MemberJoinedReliableEvent;
import com.mannschaft.app.membership.event.MemberLeftReliableEvent;
import com.mannschaft.app.schedule.EventType;
import com.mannschaft.app.schedule.MinViewRole;
import com.mannschaft.app.schedule.ScheduleStatus;
import com.mannschaft.app.schedule.ScheduleVisibility;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import com.mannschaft.app.schedule.event.ScheduleContentUpdatedReliableEvent;
import com.mannschaft.app.schedule.repository.ScheduleRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.CommittedEventRecorder;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.webhook.WebhookDeliveryFormat;
import com.mannschaft.app.webhook.WebhookErrorCode;
import com.mannschaft.app.webhook.WebhookEventType;
import com.mannschaft.app.webhook.batch.WebhookDeliveryBatch;
import com.mannschaft.app.webhook.entity.WebhookEndpointEntity;
import com.mannschaft.app.webhook.entity.WebhookEventSubscriptionEntity;
import com.mannschaft.app.webhook.event.WebhookEndpointAutoDisabledReliableEvent;
import com.mannschaft.app.webhook.listener.WebhookDomainEventListener;
import com.mannschaft.app.webhook.repository.WebhookDeliveryLogQueryRepository;
import com.mannschaft.app.webhook.repository.WebhookDeliveryLogRepository;
import com.mannschaft.app.webhook.repository.WebhookDeliveryQueueRepository;
import com.mannschaft.app.webhook.repository.WebhookEndpointRepository;
import com.mannschaft.app.webhook.repository.WebhookEventSubscriptionRepository;
import com.mannschaft.app.webhook.service.WebhookTestSendService.WebhookTestSendResponse;
import com.mannschaft.app.webhook.util.HmacSignatureUtil;
import com.mannschaft.app.webhook.util.SsrfGuard;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.InetAddress;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 出来事の発行 → 配信記録 → 送信 → 結果の反映を、実 MySQL・実 commit で通しで確かめる（CMP-261225-1649）。
 *
 * <p>送信だけを記録用のものに差し替え、外部へは送らない（HTTPS の送信は {@link WebhookHttpSenderTest}）。送信待ちの検索は表全体が
 * 対象なので、時計を 2001 年に置き、他のテストの行（予定が現在時刻）が条件に入らないようにしている。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("送信 Webhook の記録から送信まで（実 MySQL）")
class WebhookDeliveryFlowIT extends AbstractMySqlIntegrationTest {

    private static final Instant NOW = Instant.parse("2001-02-03T04:05:06.123456Z");
    private static final Instant OCCURRED_AT = Instant.parse("2001-02-03T04:05:00Z");
    private static final String SYNC_KEY = "FEATURE_WEBHOOK_SYNC_ENABLED";
    private static final WebhookSendResult OK = new WebhookSendResult(200, null);
    private static final WebhookSendResult ERROR = new WebhookSendResult(500, WebhookDeliveryFailure.HTTP_STATUS);

    @Autowired private WebhookDeliveryLogRepository logRepository;
    @Autowired private WebhookDeliveryQueueRepository queueRepository;
    @Autowired private WebhookDeliveryLogQueryRepository logQueryRepository;
    @Autowired private WebhookEndpointRepository endpointRepository;
    @Autowired private WebhookEventSubscriptionRepository subscriptionRepository;
    @Autowired private WebhookSubjectResolver subjectResolver;
    @Autowired private WebhookPayloadFactory payloadFactory;
    @Autowired private WebhookDeliveryDispatcher dispatcher;
    @Autowired private NameResolverService nameResolverService;
    @Autowired private WebhookDeliveryGate gate;
    @Autowired private EventRepository eventRepository;
    @Autowired private ScheduleRepository scheduleRepository;
    @Autowired private ApplicationEventPublisher eventPublisher;
    @Autowired private ApplicationContext context;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private EntityManager entityManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private WebhookDeliveryBatch batch;
    @Autowired private FeatureFlagRepository featureFlagRepository;
    @Autowired private CacheManager cacheManager;
    @Autowired private ValkeyRateLimiter rateLimiter;

    private final MutableClock clock = new MutableClock(NOW);
    private final RecordingSender sender = new RecordingSender();
    private final List<Long> endpointIds = new ArrayList<>();
    private final List<Long> eventIds = new ArrayList<>();
    private final List<Long> scheduleIds = new ArrayList<>();

    private WebhookDeliveryStore store;
    private WebhookDeliveryWorker worker;
    private WebhookDomainEventListener listener;
    private Long teamId;
    private Long organizationId;
    private String slug;
    private boolean syncFlagExisted;

    @BeforeEach
    void setUp() {
        // テスト用 DB には機能別のキーの行が無く、無いキーは閉鎖とみなされる
        syncFlagExisted = featureFlagRepository.findByFlagKey(SYNC_KEY).isPresent();
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, SYNC_KEY);
        store = new WebhookDeliveryStore(queueRepository, endpointRepository, eventPublisher, transactionManager);
        worker = new WebhookDeliveryWorker(store, subjectResolver, sender, gate, clock);
        listener = new WebhookDomainEventListener(new WebhookDeliveryEnqueueService(endpointRepository, subjectResolver,
                nameResolverService, payloadFactory, store, dispatcher, clock), gate);
        slug = "whk-" + UUID.randomUUID().toString().substring(0, 18);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        teamId = tx.execute(s -> TeamOrgFixtureHelper.insertTeam(entityManager, "配信チーム", slug));
        organizationId = tx.execute(s -> TeamOrgFixtureHelper.insertOrganization(entityManager, "配信組織", slug));
    }

    @AfterEach
    void cleanUp() {
        for (Long id : endpointIds) {
            jdbc.update("DELETE m FROM notification_fanout_job_messages m JOIN notification_fanout_jobs j "
                    + "ON j.id = m.job_id WHERE j.source_type = 'WEBHOOK_ENDPOINT' AND j.source_id = ?", id);
            jdbc.update("DELETE FROM notification_fanout_jobs WHERE source_type = 'WEBHOOK_ENDPOINT' "
                    + "AND source_id = ?", id);
            jdbc.update("DELETE FROM webhook_delivery_logs WHERE endpoint_id = ?", id);
            jdbc.update("DELETE FROM webhook_event_subscriptions WHERE endpoint_id = ?", id);
            jdbc.update("DELETE FROM webhook_endpoints WHERE id = ?", id);
        }
        eventIds.forEach(id -> jdbc.update("DELETE FROM events WHERE id = ?", id));
        scheduleIds.forEach(id -> jdbc.update("DELETE FROM schedules WHERE id = ?", id));
        jdbc.update("DELETE FROM teams WHERE id = ?", teamId);
        jdbc.update("DELETE FROM organizations WHERE id = ?", organizationId);
        if (!syncFlagExisted) {
            jdbc.update("DELETE FROM feature_flags WHERE flag_key = ?", SYNC_KEY);
        }
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    // 記録 ------------------------------------------------------------------

    @Test
    @DisplayName("4種類の出来事を commit すると、購読中の宛先に決まった形の本文で1件ずつ記録される")
    void 四種類の出来事が記録される() {
        Long team = endpoint("TEAM", teamId);
        Long organization = endpoint("ORGANIZATION", organizationId);
        Long event = event(EventVisibility.MEMBERS_ONLY);
        Long schedule = schedule(MinViewRole.MEMBER_PLUS);
        long membershipId = 7_777_777_777L;
        UUID joined = UUID.randomUUID();
        UUID left = UUID.randomUUID();
        UUID published = UUID.randomUUID();
        UUID updated = UUID.randomUUID();

        publish(new MemberJoinedReliableEvent(joined, membershipId, teamId, null, OCCURRED_AT));
        publish(new MemberLeftReliableEvent(left, membershipId, null, organizationId, OCCURRED_AT));
        publish(new EventPublishedReliableEvent(published, event, teamId, null, OCCURRED_AT));
        publish(new ScheduleContentUpdatedReliableEvent(updated, schedule, teamId, null, OCCURRED_AT));
        await(() -> rows(team).size() == 3 && rows(organization).size() == 1);

        String base = baseUrl();
        assertThat(payloads(team)).containsExactlyInAnyOrder(
                body(joined, "team.member.joined", "TEAM", "配信チーム", "null", base + "/teams/" + slug + "/members"),
                body(published, "team.event.created", "TEAM", "配信チーム", "{\"title\":\"夏祭り\"}",
                        base + "/teams/" + slug + "/events/" + event),
                body(updated, "team.schedule.updated", "TEAM", "配信チーム", "{\"title\":\"練習\"}",
                        base + "/teams/" + slug + "/schedule?eventId=" + schedule));
        assertThat(payloads(organization)).containsExactly(body(left, "organization.member.left", "ORGANIZATION",
                "配信組織", "null", base + "/organizations/" + slug + "/members"));
        assertThat(rows(team)).allSatisfy(row -> {
            assertThat(row.get("delivery_status")).isEqualTo("PENDING");
            assertThat((String) row.get("request_payload"))
                    .doesNotContain("userId", "scopeId", "teamId", "organizationId", "membershipId",
                            String.valueOf(membershipId), "email", "amount");
        });
    }

    @Test
    @DisplayName("同じ出来事を何度受けても、宛先ごとに1件だけ記録される")
    void 重複受信は1件() {
        Long endpoint = endpoint("TEAM", teamId);
        MemberJoinedReliableEvent event = joined();
        listener.onMemberJoined(event);
        listener.onMemberJoined(event);
        assertThat(rows(endpoint)).singleElement()
                .satisfies(row -> assertThat(row.get("event_id")).isEqualTo(event.eventId().toString()));
    }

    @Test
    @DisplayName("管理者限定・下書き・削除済み・別のチームのイベントと、管理者限定の予定は記録しない")
    void 送ってはいけないものは記録しない() {
        Long endpoint = endpoint("TEAM", teamId);
        Long draft = event(EventVisibility.MEMBERS_ONLY);
        jdbc.update("UPDATE events SET status = 'DRAFT' WHERE id = ?", draft);
        Long deleted = event(EventVisibility.MEMBERS_ONLY);
        jdbc.update("UPDATE events SET deleted_at = NOW() WHERE id = ?", deleted);
        Long otherTeam = event(EventVisibility.MEMBERS_ONLY);
        jdbc.update("UPDATE events SET scope_id = ? WHERE id = ?", teamId + 1, otherTeam);

        for (Long id : List.of(event(EventVisibility.ADMINS_AND_ABOVE), draft, deleted, otherTeam)) {
            listener.onEventPublished(new EventPublishedReliableEvent(UUID.randomUUID(), id, teamId, null, OCCURRED_AT));
        }
        listener.onScheduleContentUpdated(new ScheduleContentUpdatedReliableEvent(UUID.randomUUID(),
                schedule(MinViewRole.ADMIN_ONLY), teamId, null, OCCURRED_AT));

        assertThat(rows(endpoint)).isEmpty();
    }

    // 送信 ------------------------------------------------------------------

    @Test
    @DisplayName("トランザクションの外で、記録した本文をそのまま1回送り、成功を残して失敗回数を消す")
    void 成功() {
        Long endpoint = endpoint("TEAM", teamId);
        jdbc.update("UPDATE webhook_endpoints SET consecutive_failure_count = 9, last_failure_at = ? WHERE id = ?",
                utc(NOW), endpoint);
        listener.onMemberJoined(joined());

        drain();
        drain();

        assertThat(sender.sent).singleElement().satisfies(sent -> {
            assertThat(sent.payload()).isEqualTo(payloads(endpoint).get(0));
            assertThat(sent.url()).isEqualTo("https://203.0.113.10/hook-secret");
        });
        assertThat(sender.sawTransaction).as("送信中にトランザクションを持たない").isFalse();
        assertThat(row(endpoint)).containsEntry("delivery_status", "SUCCESS").containsEntry("response_status", 200)
                .containsEntry("error_message", null);
        assertThat(failureCount(endpoint)).isZero();
    }

    @Test
    @DisplayName("失敗すると1分・5分・30分後に同じ event_id と本文で送り直し、4回目で終わる。数えるのは最後の1回だけ")
    void 再送し尽くすまで() {
        Long endpoint = endpoint("TEAM", teamId);
        listener.onMemberJoined(joined());
        sender.result = delivery -> ERROR;

        drain();
        for (Duration wait : List.of(Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(30))) {
            assertThat(row(endpoint)).containsEntry("delivery_status", "RETRYING");
            assertThat(failureCount(endpoint)).as("途中の失敗は数えない").isZero();
            clock.now = clock.now.plus(wait).minusMillis(1);
            int before = sender.sent.size();
            drain();
            assertThat(sender.sent).as("予定の時刻より前には送らない").hasSize(before);
            clock.now = clock.now.plusMillis(1);
            drain();
            assertThat(sender.sent).hasSize(before + 1);
        }

        assertThat(sender.sent).hasSize(4);
        assertThat(sender.sent).extracting(ClaimedWebhookDelivery::eventId).containsOnly(sender.sent.get(0).eventId());
        assertThat(sender.sent).extracting(ClaimedWebhookDelivery::payload).containsOnly(sender.sent.get(0).payload());
        assertThat(row(endpoint)).containsEntry("delivery_status", "FAILED").containsEntry("response_status", 500)
                .containsEntry("error_message", WebhookDeliveryFailure.HTTP_STATUS.name());
        assertThat(failureCount(endpoint)).isEqualTo(1);
    }

    @Test
    @DisplayName("複数の worker が同時に送っても、各行は1回ずつしか送られない")
    void 並行しても各1回() throws Exception {
        Long endpoint = endpoint("TEAM", teamId);
        for (int i = 0; i < 40; i++) {
            listener.onMemberJoined(joined());
        }
        ExecutorService pool = Executors.newFixedThreadPool(6);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    drain();
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(sender.sent).extracting(ClaimedWebhookDelivery::logId).hasSize(40).doesNotHaveDuplicates();
        assertThat(rows(endpoint)).extracting(row -> row.get("delivery_status")).containsOnly("SUCCESS");
    }

    // 送る直前の再照会 -----------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"初回", "自動再送", "手動再送"})
    @DisplayName("記録した後に管理者限定へ変えると、初回・自動再送・手動再送のどれでも送信0件で FAILED になり、数えない")
    void 記録後に管理者限定へ変えたら送らない(String timing) {
        Long endpoint = endpoint("TEAM", teamId);
        Long event = event(EventVisibility.MEMBERS_ONLY);
        Long schedule = schedule(MinViewRole.MEMBER_PLUS);
        listener.onEventPublished(new EventPublishedReliableEvent(UUID.randomUUID(), event, teamId, null, OCCURRED_AT));
        listener.onScheduleContentUpdated(new ScheduleContentUpdatedReliableEvent(UUID.randomUUID(), schedule, teamId,
                null, OCCURRED_AT));
        advanceTo(timing, endpoint, 2);
        int countBefore = failureCount(endpoint);

        jdbc.update("UPDATE events SET visibility = 'ADMINS_AND_ABOVE' WHERE id = ?", event);
        jdbc.update("UPDATE schedules SET min_view_role = 'ADMIN_ONLY' WHERE id = ?", schedule);
        drain();

        assertThat(sender.sent).isEmpty();
        assertThat(rows(endpoint)).hasSize(2).allSatisfy(row -> assertThat(row)
                .containsEntry("delivery_status", "FAILED")
                .containsEntry("error_message", WebhookDeliveryFailure.NO_LONGER_DELIVERABLE.name()));
        assertThat(failureCount(endpoint)).isEqualTo(countBefore);
    }

    @ParameterizedTest
    @CsvSource({"TEAM,初回", "TEAM,自動再送", "TEAM,手動再送",
            "ORGANIZATION,初回", "ORGANIZATION,自動再送", "ORGANIZATION,手動再送"})
    @DisplayName("記録した後にチーム・組織が削除されると、どの種別も、初回・自動再送・手動再送とも送信0件で FAILED になり、数えない")
    void 記録後にscopeが削除されたら送らない(String scopeType, String timing) {
        boolean team = "TEAM".equals(scopeType);
        Long teamRef = team ? teamId : null;
        Long organizationRef = team ? null : organizationId;
        Long endpoint = endpoint(scopeType, team ? teamId : organizationId);
        Long event = event(EventVisibility.MEMBERS_ONLY);
        Long schedule = schedule(MinViewRole.MEMBER_PLUS);
        if (!team) {
            jdbc.update("UPDATE events SET scope_type = 'ORGANIZATION', scope_id = ? WHERE id = ?", organizationId, event);
            jdbc.update("UPDATE schedules SET team_id = NULL, organization_id = ? WHERE id = ?", organizationId, schedule);
        }
        listener.onMemberJoined(new MemberJoinedReliableEvent(UUID.randomUUID(), 1L, teamRef, organizationRef, OCCURRED_AT));
        listener.onMemberLeft(new MemberLeftReliableEvent(UUID.randomUUID(), 1L, teamRef, organizationRef, OCCURRED_AT));
        listener.onEventPublished(new EventPublishedReliableEvent(UUID.randomUUID(), event, teamRef, organizationRef,
                OCCURRED_AT));
        listener.onScheduleContentUpdated(new ScheduleContentUpdatedReliableEvent(UUID.randomUUID(), schedule, teamRef,
                organizationRef, OCCURRED_AT));
        assertThat(rows(endpoint)).hasSize(4);
        advanceTo(timing, endpoint, 4);
        int countBefore = failureCount(endpoint);

        jdbc.update("UPDATE " + (team ? "teams" : "organizations") + " SET deleted_at = UTC_TIMESTAMP() WHERE id = ?",
                team ? teamId : organizationId);
        drain();

        assertThat(sender.sent).isEmpty();
        assertThat(rows(endpoint)).hasSize(4).allSatisfy(row -> assertThat(row)
                .containsEntry("delivery_status", "FAILED")
                .containsEntry("error_message", WebhookDeliveryFailure.NO_LONGER_DELIVERABLE.name()));
        assertThat(failureCount(endpoint)).isEqualTo(countBefore);
    }

    @Test
    @DisplayName("送らずに終える行が続いても、claim の時刻は取った時点のものになる（回収が早まらない）")
    void claimの時刻は取り直す() {
        Long endpoint = endpoint("TEAM", teamId);
        for (int i = 0; i < 3; i++) {
            pending(endpoint, "team.member.joined", "{}", NOW.minus(Duration.ofHours(25)));
        }
        Long live = pending(endpoint, "team.member.joined", "{}", NOW);
        // 時刻を見るたびに1分進む時計（1件片づけるのに1分かかった場合を表す）
        Clock ticking = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                clock.now = clock.now.plus(Duration.ofMinutes(1));
                return clock.now;
            }
        };

        ClaimedWebhookDelivery delivery = store.claimNext(ticking).orElseThrow();

        assertThat(delivery.logId()).isEqualTo(live);
        assertThat(rowById(live).get("claimed_at")).isEqualTo(utc(NOW.plus(Duration.ofMinutes(4))));
    }

    @Test
    @DisplayName("対象を読み取れない本文の行は、送らない側に倒す")
    void 読めない本文は送らない() {
        Long endpoint = endpoint("TEAM", teamId);
        pending(endpoint, "team.event.created", "{}", NOW);
        drain();
        assertThat(sender.sent).isEmpty();
        assertThat(row(endpoint)).containsEntry("delivery_status", "FAILED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"team", "Team"})
    @DisplayName("保存済みの scopeType が完全一致しない宛先には、出来事が起きても送らない")
    void 完全一致しないscopeTypeの宛先には送らない(String stored) {
        Long endpoint = endpoint("TEAM", teamId);
        jdbc.update("UPDATE webhook_endpoints SET scope_type = ? WHERE id = ?", stored, endpoint);
        listener.onMemberJoined(joined());
        drain();
        assertThat(sender.sent).isEmpty();
    }

    // 送らずに終える -------------------------------------------------------------

    @Test
    @DisplayName("送信予定から24時間ちょうどまでは送り、過ぎた行は送らずに FAILED にして数えない")
    void 期限切れ() {
        Long endpoint = endpoint("TEAM", teamId);
        Long expired = pending(endpoint, "team.member.joined", "{}", NOW.minus(Duration.ofHours(24)).minusMillis(1));
        Long edge = pending(endpoint, "team.member.joined", "{}", NOW.minus(Duration.ofHours(24)));

        drain();

        assertThat(sender.sent).extracting(ClaimedWebhookDelivery::logId).containsExactly(edge);
        assertThat(rowById(expired)).containsEntry("delivery_status", "FAILED")
                .containsEntry("error_message", WebhookDeliveryFailure.EXPIRED.name());
        assertThat(failureCount(endpoint)).isZero();
    }

    @Test
    @DisplayName("送信中に何度も落ちた行も、最初の予定から24時間を過ぎれば送らずに終わる")
    void 繰り返し落ちる行も期限で終わる() {
        Long endpoint = endpoint("TEAM", teamId);
        Long id = pending(endpoint, "team.member.joined", "{}", NOW);
        // claim → 落ちる → 回収 を繰り返す（結果は一度も書かれない）
        for (int i = 0; i < 3; i++) {
            assertThat(store.claimNext(clock)).isPresent();
            clock.now = clock.now.plus(Duration.ofHours(9));
            assertThat(store.releaseExpiredClaims(clock.now)).isEqualTo(1);
        }
        drain();
        assertThat(sender.sent).isEmpty();
        assertThat(rowById(id)).containsEntry("delivery_status", "FAILED")
                .containsEntry("error_message", WebhookDeliveryFailure.EXPIRED.name());
    }

    @ParameterizedTest
    @ValueSource(strings = {"is_active = 0", "deleted_at = UTC_TIMESTAMP()"})
    @DisplayName("停止・削除済みの宛先の待ち行は、送らずに FAILED にして数えない")
    void 停止と削除の宛先(String change) {
        Long endpoint = endpoint("TEAM", teamId);
        listener.onMemberJoined(joined());
        jdbc.update("UPDATE webhook_endpoints SET " + change + " WHERE id = ?", endpoint);

        drain();

        assertThat(sender.sent).isEmpty();
        assertThat(row(endpoint)).containsEntry("delivery_status", "FAILED")
                .containsEntry("error_message", WebhookDeliveryFailure.ENDPOINT_STOPPED.name());
        assertThat(failureCount(endpoint)).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"is_active = 0", "deleted_at = UTC_TIMESTAMP()"})
    @DisplayName("送っている間に宛先が停止・削除されたら、失敗しても再送を予定せず、数えない")
    void 送信中の停止(String change) {
        Long endpoint = endpoint("TEAM", teamId);
        listener.onMemberJoined(joined());
        sender.result = delivery -> {
            jdbc.update("UPDATE webhook_endpoints SET " + change + " WHERE id = ?", endpoint);
            return ERROR;
        };

        drain();

        assertThat(row(endpoint)).containsEntry("delivery_status", "FAILED").containsEntry("next_attempt_at", null);
        assertThat(failureCount(endpoint)).isZero();
    }

    // 自動停止 ----------------------------------------------------------------

    @Test
    @DisplayName("最終失敗が10回続くと止まり、待ち行は FAILED、ADMIN 宛ての通知が1件だけ登録される")
    void 十回で自動停止() throws Exception {
        Long endpoint = endpoint("TEAM", teamId);
        Long other = endpoint("TEAM", teamId);
        jdbc.update("UPDATE webhook_endpoints SET consecutive_failure_count = 8, last_failure_at = ? WHERE id = ?",
                utc(NOW.minusSeconds(60)), endpoint);
        Long ninth = lastAttempt(endpoint, NOW.minusSeconds(4));
        Long tenth = lastAttempt(endpoint, NOW.minusSeconds(3));
        Long waiting = pending(endpoint, "team.member.joined", "{}", NOW.minusSeconds(2));
        Long retrying = lastAttempt(endpoint, NOW.plusSeconds(600));
        Long otherWaiting = pending(other, "team.member.joined", "{}", NOW.plusSeconds(600));
        sender.result = delivery -> ERROR;

        try (var disabled = new CommittedEventRecorder<>(context, WebhookEndpointAutoDisabledReliableEvent.class,
                event -> endpoint.equals(event.endpointId()))) {
            drain();

            assertThat(sender.sent).extracting(ClaimedWebhookDelivery::logId).containsExactly(ninth, tenth);
            assertThat(disabled.events()).singleElement().satisfies(event -> {
                assertThat(event.teamId()).isEqualTo(teamId);
                assertThat(event.organizationId()).isNull();
            });
        }
        assertThat(failureCount(endpoint)).isEqualTo(10);
        assertThat(jdbc.queryForObject("SELECT is_active = 0 AND auto_disabled_at IS NOT NULL FROM webhook_endpoints "
                + "WHERE id = ?", Boolean.class, endpoint)).isTrue();
        for (Long id : List.of(waiting, retrying)) {
            assertThat(rowById(id)).containsEntry("delivery_status", "FAILED").containsEntry("next_attempt_at", null)
                    .containsEntry("error_message", WebhookDeliveryFailure.ENDPOINT_STOPPED.name());
        }
        assertThat(rowById(otherWaiting)).as("ほかの宛先は変えない").containsEntry("delivery_status", "PENDING");

        await(() -> !fanoutJobs(endpoint).isEmpty());
        assertThat(fanoutJobs(endpoint)).singleElement().satisfies(job -> {
            assertThat(job).containsEntry("scope_type", "TEAM_ADMINS").containsEntry("scope_ref", teamId.toString())
                    .containsEntry("notification_type", "WEBHOOK_ENDPOINT_DISABLED")
                    .containsEntry("action_url", "/teams/" + slug + "/webhooks");
        });
    }

    @Test
    @DisplayName("組織の宛先の自動停止は、組織の ADMIN 宛てに登録される")
    void 組織の自動停止() {
        Long endpoint = endpoint("ORGANIZATION", organizationId);
        publish(WebhookEndpointAutoDisabledReliableEvent.of(endpoint, null, organizationId, OCCURRED_AT));
        await(() -> !fanoutJobs(endpoint).isEmpty());
        assertThat(fanoutJobs(endpoint)).singleElement().satisfies(job -> assertThat(job)
                .containsEntry("scope_type", "ORGANIZATION_ADMINS")
                .containsEntry("action_url", "/organizations/" + slug + "/webhooks"));
    }

    @Test
    @DisplayName("別々の行の最終失敗が同時に起きても、数え漏らさない")
    void 同時の最終失敗を数え漏らさない() throws Exception {
        Long endpoint = endpoint("TEAM", teamId);
        List<ClaimedWebhookDelivery> claimed = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            lastAttempt(endpoint, NOW);
            claimed.add(store.claimNext(at(NOW)).orElseThrow());
        }
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<Boolean>> futures = claimed.stream()
                    .map(delivery -> pool.submit(() -> store.recordResult(delivery, ERROR, NOW))).toList();
            for (Future<Boolean> future : futures) {
                assertThat(future.get(60, TimeUnit.SECONDS)).isTrue();
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(failureCount(endpoint)).isEqualTo(8);
    }

    // 回収と結果の反映の競合 ---------------------------------------------------------

    @Test
    @DisplayName("回収された後に届いた古い結果は書かれず、新しい送信の結果だけが残る")
    void 回収後の古い結果は書かない() {
        Long endpoint = endpoint("TEAM", teamId);
        lastAttempt(endpoint, NOW);
        ClaimedWebhookDelivery old = store.claimNext(at(NOW)).orElseThrow();
        Instant edge = NOW.plus(WebhookDeliveryStore.CLAIM_TIMEOUT);
        assertThat(store.releaseExpiredClaims(edge)).as("2分ちょうどはまだ送信中とみなす").isZero();
        Instant later = edge.plusMillis(1);
        assertThat(store.releaseExpiredClaims(later)).isEqualTo(1);
        ClaimedWebhookDelivery current = store.claimNext(at(later)).orElseThrow();

        assertThat(store.recordResult(old, ERROR, later)).isFalse();
        assertThat(store.discard(old, WebhookDeliveryFailure.NO_LONGER_DELIVERABLE)).isFalse();
        assertThat(failureCount(endpoint)).as("書かなかった失敗は数えない").isZero();
        assertThat(store.recordResult(current, OK, later)).isTrue();
        assertThat(row(endpoint)).containsEntry("delivery_status", "SUCCESS");
    }

    @Test
    @DisplayName("ロックの順が逆の相手とデッドロックして巻き戻されても、結果の反映をやり直して残す")
    void デッドロックしても結果が残る() throws Exception {
        Long endpoint = endpoint("TEAM", teamId);
        Long id = pending(endpoint, "team.member.joined", "{}", NOW);
        ClaimedWebhookDelivery delivery = store.claimNext(at(NOW)).orElseThrow();
        AtomicInteger rollbacks = new AtomicInteger();
        WebhookDeliveryStore counting = new WebhookDeliveryStore(queueRepository, endpointRepository, eventPublisher,
                countingRollbacks(rollbacks));

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection rival = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             Statement statement = rival.createStatement()) {
            rival.setAutoCommit(false);
            // InnoDB は変更の少ない側を犠牲にするので、相手の変更を多くして、結果の反映の側を必ず巻き戻させる
            for (int i = 0; i < 50; i++) {
                statement.executeUpdate("INSERT INTO webhook_delivery_logs (endpoint_id, event_type, event_id,"
                        + " delivery_status, retry_count, created_at, updated_at) VALUES (" + endpointForRival(teamId)
                        + ", 'x', UUID(), 'SUCCESS', 0, '2001-01-01', '2001-01-01')");
            }
            // 相手は、配信ログ → 宛先 の順に取る
            statement.executeQuery("SELECT id FROM webhook_delivery_logs WHERE id = " + id + " FOR UPDATE").close();
            Future<Boolean> recorded = pool.submit(() -> counting.recordResult(delivery, OK, NOW));
            awaitLockWait(statement);
            statement.executeQuery("SELECT id FROM webhook_endpoints WHERE id = " + endpoint + " FOR UPDATE").close();
            rival.rollback();

            assertThat(recorded.get(30, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }
        assertThat(rollbacks).as("実際に一度巻き戻された").hasValueGreaterThanOrEqualTo(1);
        assertThat(rowById(id)).containsEntry("delivery_status", "SUCCESS");
    }

    @Test
    @DisplayName("回収と結果の反映を2接続で同時に走らせても、どちらか一方だけが効き、例外にならない")
    void 回収と結果の反映の競争() throws Exception {
        Long endpoint = endpoint("TEAM", teamId);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 30; i++) {
                Long id = pending(endpoint, "team.member.joined", "{}", NOW);
                ClaimedWebhookDelivery delivery = store.claimNext(at(NOW)).orElseThrow();
                Instant later = NOW.plus(Duration.ofMinutes(3));
                CountDownLatch start = new CountDownLatch(1);
                Future<Boolean> recorded = pool.submit(() -> {
                    start.await();
                    return store.recordResult(delivery, OK, later);
                });
                Future<Integer> released = pool.submit(() -> {
                    start.await();
                    return store.releaseExpiredClaims(later);
                });
                start.countDown();

                boolean won = recorded.get(30, TimeUnit.SECONDS);
                assertThat(released.get(30, TimeUnit.SECONDS)).isEqualTo(won ? 0 : 1);
                assertThat(rowById(id)).containsEntry("delivery_status", won ? "SUCCESS" : "PENDING");
                jdbc.update("DELETE FROM webhook_delivery_logs WHERE id = ?", id);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // 本文の形式 ---------------------------------------------------------------

    @Test
    @DisplayName("SLACK の宛先へは Slack 形式を送り、署名は実際に送った本文と一致する。記録は共通形式のまま")
    void Slack形式で送る(@TempDir Path directory) throws Exception {
        LocalHttpsReceiver.Tls tls = LocalHttpsReceiver.Tls.create(directory);
        try (LocalHttpsReceiver receiver = new LocalHttpsReceiver(tls)) {
            Long endpoint = endpoint("TEAM", teamId);
            pointTo(endpoint, receiver.url("/slack"), "SLACK");
            Long event = event(EventVisibility.MEMBERS_ONLY);
            UUID eventId = UUID.randomUUID();
            listener.onEventPublished(new EventPublishedReliableEvent(eventId, event, teamId, null, OCCURRED_AT));

            drainTo(tls);

            String url = baseUrl() + "/teams/" + slug + "/events/" + event;
            assertThat(receiver.received).singleElement().satisfies(request -> {
                assertThat(request.body()).isEqualTo(slackEvent(url));
                assertSigned(request);
                assertThat(request.headers().getFirst("X-Mannschaft-Event-Id")).isEqualTo(eventId.toString());
                assertThat(request.headers().getFirst("X-Mannschaft-Event-Type")).isEqualTo("team.event.created");
            });
            assertThat(row(endpoint)).containsEntry("delivery_status", "SUCCESS").containsEntry("request_payload",
                    body(eventId, "team.event.created", "TEAM", "配信チーム", "{\"title\":\"夏祭り\"}", url));
        }
    }

    @Test
    @DisplayName("失敗の後に形式を変えると、同じ event_id の再送から新しい形式になる（元の形式へ戻しても同じ）")
    void 形式を変えた後の再送は新しい形式(@TempDir Path directory) throws Exception {
        LocalHttpsReceiver.Tls tls = LocalHttpsReceiver.Tls.create(directory);
        try (LocalHttpsReceiver receiver = new LocalHttpsReceiver(tls)) {
            receiver.handler = exchange -> exchange.sendResponseHeaders(500, -1);
            Long endpoint = endpoint("TEAM", teamId);
            Long event = event(EventVisibility.MEMBERS_ONLY);
            listener.onEventPublished(new EventPublishedReliableEvent(UUID.randomUUID(), event, teamId, null,
                    OCCURRED_AT));
            String generic = payloads(endpoint).get(0);

            pointTo(endpoint, receiver.url("/hook"), "GENERIC");
            drainTo(tls);
            pointTo(endpoint, receiver.url("/hook"), "SLACK");
            clock.now = clock.now.plus(Duration.ofMinutes(1));
            drainTo(tls);
            pointTo(endpoint, receiver.url("/hook"), "GENERIC");
            clock.now = clock.now.plus(Duration.ofMinutes(5));
            drainTo(tls);

            assertThat(receiver.received).extracting(LocalHttpsReceiver.Received::body).containsExactly(
                    generic, slackEvent(baseUrl() + "/teams/" + slug + "/events/" + event), generic);
            assertThat(receiver.received).allSatisfy(WebhookDeliveryFlowIT::assertSigned);
            assertThat(receiver.received).extracting(r -> r.headers().getFirst("X-Mannschaft-Event-Id"))
                    .containsOnly((String) row(endpoint).get("event_id"));
        }
    }

    // テスト送信 ---------------------------------------------------------------

    @ParameterizedTest
    @CsvSource({"1,GENERIC", "0,SLACK"})
    @DisplayName("テスト送信は、停止中でもその場で1回だけ送って結果を返し、記録・失敗回数・宛先の状態を変えない")
    void テスト送信は何も変えない(int active, String format) {
        Long endpoint = endpoint("TEAM", teamId);
        jdbc.update("UPDATE webhook_endpoints SET is_active = ?, delivery_format = ?, consecutive_failure_count = 9, "
                + "last_failure_at = ?, auto_disabled_at = ? WHERE id = ?", active, format, utc(NOW),
                active == 1 ? null : utc(NOW), endpoint);
        Map<String, Object> before = endpointRow(endpoint);

        assertThat(testSender().send(1L, endpoint)).isEqualTo(new WebhookTestSendResponse(
                true, 200, null, WebhookDeliveryFormat.valueOf(format)));
        sender.result = delivery -> ERROR;
        assertThat(testSender().send(1L, endpoint)).isEqualTo(new WebhookTestSendResponse(
                false, 500, WebhookDeliveryFailure.HTTP_STATUS, WebhookDeliveryFormat.valueOf(format)));

        assertThat(sender.sent).hasSize(2).allSatisfy(sent -> {
            assertThat(sent.eventType()).isEqualTo("TEST");
            assertThat(sent.deliveryFormat().name()).isEqualTo(format);
            assertThat(sent.url()).isEqualTo("https://203.0.113.10/hook-secret");
            assertThat(sent.signingSecret()).isEqualTo("signing-secret");
            assertThat(sent.payload()).isEqualTo("{\"eventId\":\"" + sent.eventId() + "\",\"eventType\":\"TEST\","
                    + "\"occurredAt\":\"" + NOW + "\",\"scope\":{\"type\":\"TEAM\",\"name\":\"配信チーム\"},"
                    + "\"subject\":null,\"url\":\"" + baseUrl() + "/teams/" + slug + "\"}");
        });
        assertThat(sender.sent).extracting(ClaimedWebhookDelivery::eventId).doesNotHaveDuplicates();
        assertThat(sender.sawTransaction).as("送信中にトランザクションを持たない").isFalse();
        assertThat(rows(endpoint)).isEmpty();
        assertThat(endpointRow(endpoint)).isEqualTo(before);
    }

    @Test
    @DisplayName("削除済みのチームの宛先へは、テスト送信もしない（404 と同じ扱い）")
    void 削除済みのscopeへはテスト送信しない() {
        Long endpoint = endpoint("TEAM", teamId);
        jdbc.update("UPDATE teams SET deleted_at = UTC_TIMESTAMP() WHERE id = ?", teamId);
        assertThatThrownBy(() -> testSender().send(1L, endpoint)).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(WebhookErrorCode.WEBHOOK_001));
        assertThat(sender.sent).isEmpty();
    }

    // 秘密と閉鎖と掃除 -------------------------------------------------------------

    @Test
    @DisplayName("許可できないアドレスへの送信は拒否され、記録に URL も鍵も残らない")
    void 記録に秘密を残さない() {
        Long endpoint = endpoint("TEAM", teamId);
        jdbc.update("UPDATE webhook_endpoints SET url = 'https://127.0.0.1:1/url-secret' WHERE id = ?", endpoint);
        listener.onMemberJoined(joined());
        new WebhookDeliveryWorker(store, subjectResolver, new WebhookHttpSender(new HmacSignatureUtil(), clock,
                InetAddress::getAllByName, SsrfGuard::isBlocked, WebhookHttpSender.jvmTrustedContext()), gate, clock)
                .drain(() -> { });

        assertThat(row(endpoint)).containsEntry("delivery_status", "RETRYING")
                .containsEntry("error_message", WebhookDeliveryFailure.BLOCKED_ADDRESS.name());
        assertThat(row(endpoint).toString()).doesNotContain("url-secret", "127.0.0.1", "signing-secret");
    }

    @ParameterizedTest
    @ValueSource(strings = {SYNC_KEY, ExtendedScopeClosed.CLOSURE_KEY})
    @DisplayName("2つの閉鎖キーのどちらか一方でも閉じている間は、記録も送信も回収もしない（待ち行は残る）")
    void 片方でも閉じていれば動かない(String closedKey) {
        Long endpoint = endpoint("TEAM", teamId);
        Long waiting = pending(endpoint, "team.member.joined", "{}", NOW);
        Long stuck = pending(endpoint, "team.member.joined", "{}", NOW);
        jdbc.update("UPDATE webhook_delivery_logs SET delivery_status = 'SENDING', claim_token = UUID_TO_BIN(UUID()), "
                + "claimed_at = ? WHERE id = ?", utc(NOW), stuck);
        assertThat(jdbc.update("UPDATE feature_flags SET is_enabled = 0 WHERE flag_key = ?", closedKey)).isEqualTo(1);
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);

        listener.onMemberJoined(joined());
        drain();
        batch.recoverStuck();

        assertThat(rows(endpoint)).extracting(row -> row.get("id")).as("記録0件").containsExactly(waiting, stuck);
        assertThat(sender.sent).isEmpty();
        assertThat(rowById(waiting)).containsEntry("delivery_status", "PENDING");
        assertThat(rowById(stuck)).as("回収も動かない").containsEntry("delivery_status", "SENDING");
    }

    @Test
    @DisplayName("3つの定期処理は、どれも2つの閉鎖キーのどちらでも止まる")
    void 定期処理の閉鎖キー() {
        assertThat(java.util.Arrays.stream(WebhookDeliveryBatch.class.getDeclaredMethods())
                .filter(method -> method.isAnnotationPresent(Scheduled.class))
                .map(method -> method.getAnnotation(BackgroundFeaturePolicy.class)))
                .hasSize(3)
                .allSatisfy(policy -> {
                    assertThat(policy.mode()).isEqualTo(BackgroundFeatureMode.SKIP_WHEN_DISABLED);
                    assertThat(policy.gateKeys()).containsExactlyInAnyOrder(SYNC_KEY, ExtendedScopeClosed.CLOSURE_KEY);
                });
    }

    @Test
    @DisplayName("掃除は、30日を過ぎた記録を1,000件を超えても最後まで消し、新しい記録を残す")
    void 掃除() {
        Long endpoint = endpoint("TEAM", teamId);
        List<Object[]> old = new ArrayList<>();
        for (int i = 0; i < 1001; i++) {
            old.add(new Object[] {endpoint, UUID.randomUUID().toString(), utc(NOW.minus(Duration.ofDays(31)))});
        }
        jdbc.batchUpdate("INSERT INTO webhook_delivery_logs (endpoint_id, event_type, event_id, delivery_status,"
                + " retry_count, created_at, updated_at) VALUES (?, 'x', ?, 'SUCCESS', 0, ?, '2001-01-01')", old);
        Long kept = pending(endpoint, "team.member.joined", "{}", NOW.minus(Duration.ofDays(29)));

        int purged = new WebhookDeliveryBatch(dispatcher, store, logQueryRepository, clock).purgeOldLogs();

        assertThat(purged).isEqualTo(1001);
        assertThat(rows(endpoint)).extracting(row -> row.get("id")).containsExactly(kept);
    }

    // 補助 ------------------------------------------------------------------

    /** 認可は {@code WebhookAuthzContractIT} が確かめるので、ここでは通す。 */
    private WebhookTestSendService testSender() {
        return new WebhookTestSendService(endpointRepository, Mockito.mock(AccessControlService.class),
                nameResolverService, payloadFactory, sender, rateLimiter, clock);
    }

    /** 本物の送信部品で、手元の受信サーバーへ送る。 */
    private void drainTo(LocalHttpsReceiver.Tls tls) {
        new WebhookDeliveryWorker(store, subjectResolver, LocalHttpsReceiver.sender(tls, clock,
                host -> new InetAddress[] {InetAddress.getLoopbackAddress()}), gate, clock).drain(() -> { });
    }

    private void pointTo(Long endpointId, String url, String format) {
        jdbc.update("UPDATE webhook_endpoints SET url = ?, delivery_format = ? WHERE id = ?", url, format, endpointId);
    }

    private static String slackEvent(String url) {
        return "{\"text\":\"[配信チーム] イベントの公開「夏祭り」\\n発生日時: 2001-02-03 13:05（日本時間）\\n<" + url + ">\"}";
    }

    private static void assertSigned(LocalHttpsReceiver.Received request) throws Exception {
        assertThat(request.headers().getFirst("X-Mannschaft-Signature")).isEqualTo(LocalHttpsReceiver.signature(
                "signing-secret", request.headers().getFirst("X-Mannschaft-Timestamp"), request.body()));
    }

    private Map<String, Object> endpointRow(Long endpointId) {
        return jdbc.queryForMap("SELECT * FROM webhook_endpoints WHERE id = ?", endpointId);
    }

    /** 送った内容と、送信中にトランザクションがあったかを残す送信役。 */
    private static final class RecordingSender implements WebhookSender {

        private final List<ClaimedWebhookDelivery> sent = new CopyOnWriteArrayList<>();
        private volatile Function<ClaimedWebhookDelivery, WebhookSendResult> result = delivery -> OK;
        private volatile boolean sawTransaction;

        @Override
        public WebhookSendResult send(ClaimedWebhookDelivery delivery) {
            sawTransaction |= TransactionSynchronizationManager.isActualTransactionActive();
            sent.add(delivery);
            return result.apply(delivery);
        }
    }

    private static final class MutableClock extends Clock {

        private volatile Instant now;

        private MutableClock(Instant now) {
            this.now = now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private PlatformTransactionManager countingRollbacks(AtomicInteger rollbacks) {
        return new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
                return transactionManager.getTransaction(definition);
            }

            @Override
            public void commit(TransactionStatus status) {
                transactionManager.commit(status);
            }

            @Override
            public void rollback(TransactionStatus status) {
                rollbacks.incrementAndGet();
                transactionManager.rollback(status);
            }
        };
    }

    private final AtomicReference<Long> rivalEndpoint = new AtomicReference<>();

    /** 相手のトランザクションが行を足す先。確かめる宛先の行には触らせない（外部キーで共有ロックが付くため）。 */
    private Long endpointForRival(Long scopeId) {
        if (rivalEndpoint.get() == null) {
            rivalEndpoint.set(endpoint("TEAM", scopeId));
        }
        return rivalEndpoint.get();
    }

    private static void awaitLockWait(Statement statement) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            try (ResultSet waits = statement.executeQuery("SELECT COUNT(*) FROM performance_schema.data_lock_waits")) {
                waits.next();
                if (waits.getInt(1) > 0) {
                    return;
                }
            }
            Thread.sleep(20);
        }
        throw new AssertionError("結果の反映がロック待ちにならなかった");
    }

    private static void await(java.util.function.BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("20秒以内に条件を満たす").isLessThan(deadline);
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** 記録済みの行を、指定した送信の直前まで進める。以降の送信は成功させ、送った記録は空にする。 */
    private void advanceTo(String timing, Long endpoint, int rowCount) {
        sender.result = delivery -> ERROR;
        if (!"初回".equals(timing)) {
            drain();
            assertThat(sender.sent).hasSize(rowCount);
            clock.now = clock.now.plus(Duration.ofMinutes(1));
        }
        if ("手動再送".equals(timing)) {
            for (Duration wait : List.of(Duration.ofMinutes(5), Duration.ofMinutes(30), Duration.ZERO)) {
                drain();
                clock.now = clock.now.plus(wait);
            }
            assertThat(rows(endpoint)).extracting(row -> row.get("delivery_status")).containsOnly("FAILED");
            new TransactionTemplate(transactionManager).executeWithoutResult(s ->
                    rows(endpoint).forEach(row -> logRepository.findByIdForUpdate((Long) row.get("id")).orElseThrow()
                            .requeueManually(clock.now)));
        }
        sender.sent.clear();
        sender.result = delivery -> OK;
    }

    private void drain() {
        worker.drain(() -> { });
    }

    private void publish(ReliableEvent event) {
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> eventPublisher.publishEvent(event));
    }

    private MemberJoinedReliableEvent joined() {
        return new MemberJoinedReliableEvent(UUID.randomUUID(), 1L, teamId, null, OCCURRED_AT);
    }

    private String baseUrl() {
        return context.getEnvironment().getRequiredProperty("app.base-url");
    }

    private static String body(UUID eventId, String type, String scopeType, String scopeName, String subject,
                               String url) {
        return "{\"eventId\":\"" + eventId + "\",\"eventType\":\"" + type + "\",\"occurredAt\":\"2001-02-03T04:05:00Z\","
                + "\"scope\":{\"type\":\"" + scopeType + "\",\"name\":\"" + scopeName + "\"},\"subject\":" + subject
                + ",\"url\":\"" + url + "\"}";
    }

    /** 4種類すべてを購読する宛先。 */
    private Long endpoint(String scopeType, Long scopeId) {
        Long id = endpointRepository.saveAndFlush(WebhookEndpointEntity.builder()
                .scopeType(scopeType).scopeId(scopeId).name("宛先").url("https://203.0.113.10/hook-secret")
                .signingSecret("signing-secret").createdBy(1L).build()).getId();
        endpointIds.add(id);
        for (WebhookEventType type : WebhookEventType.values()) {
            subscriptionRepository.saveAndFlush(WebhookEventSubscriptionEntity.builder()
                    .endpointId(id).eventType(type.keyFor(scopeType)).build());
        }
        return id;
    }

    private Long event(EventVisibility visibility) {
        Long id = eventRepository.saveAndFlush(EventEntity.builder().scopeType(EventScopeType.TEAM).scopeId(teamId)
                .slug("e-" + UUID.randomUUID().toString().substring(0, 12)).subtitle("夏祭り")
                .status(EventStatus.PUBLISHED).visibility(visibility).createdBy(1L).build()).getId();
        eventIds.add(id);
        return id;
    }

    private Long schedule(MinViewRole minViewRole) {
        LocalDateTime start = LocalDateTime.of(2001, 3, 1, 10, 0);
        Long id = scheduleRepository.saveAndFlush(ScheduleEntity.builder().teamId(teamId).title("練習").startAt(start)
                .endAt(start.plusHours(1)).allDay(false).eventType(EventType.PRACTICE)
                .visibility(ScheduleVisibility.MEMBERS_ONLY).minViewRole(minViewRole)
                .status(ScheduleStatus.SCHEDULED).createdBy(1L).build()).getId();
        scheduleIds.add(id);
        return id;
    }

    /** {@code at} から送れる PENDING の行。 */
    private Long pending(Long endpointId, String eventType, String payload, Instant at) {
        String eventId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO webhook_delivery_logs (endpoint_id, event_type, event_id, request_payload,"
                + " delivery_status, retry_count, next_attempt_at, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, 'PENDING', 0, ?, ?, ?)", endpointId, eventType, eventId, payload,
                utc(at), utc(at), utc(at));
        return jdbc.queryForObject("SELECT id FROM webhook_delivery_logs WHERE event_id = ?", Long.class, eventId);
    }

    /** 次に失敗すると最終失敗になる行。 */
    private Long lastAttempt(Long endpointId, Instant at) {
        Long id = pending(endpointId, "team.member.joined", "{}", at);
        jdbc.update("UPDATE webhook_delivery_logs SET delivery_status = 'RETRYING', retry_count = 3 WHERE id = ?", id);
        return id;
    }

    private static Clock at(Instant instant) {
        return Clock.fixed(instant, ZoneOffset.UTC);
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private List<Map<String, Object>> rows(Long endpointId) {
        return jdbc.queryForList("SELECT * FROM webhook_delivery_logs WHERE endpoint_id = ? ORDER BY id", endpointId);
    }

    private Map<String, Object> row(Long endpointId) {
        List<Map<String, Object>> rows = rows(endpointId);
        assertThat(rows).hasSize(1);
        return rows.get(0);
    }

    private Map<String, Object> rowById(Long id) {
        return jdbc.queryForMap("SELECT * FROM webhook_delivery_logs WHERE id = ?", id);
    }

    private List<String> payloads(Long endpointId) {
        return rows(endpointId).stream().map(row -> (String) row.get("request_payload")).toList();
    }

    private List<Map<String, Object>> fanoutJobs(Long endpointId) {
        return jdbc.queryForList("SELECT * FROM notification_fanout_jobs WHERE source_type = 'WEBHOOK_ENDPOINT' "
                + "AND source_id = ?", endpointId);
    }

    private int failureCount(Long endpointId) {
        return jdbc.queryForObject("SELECT consecutive_failure_count FROM webhook_endpoints WHERE id = ?",
                Integer.class, endpointId);
    }
}
