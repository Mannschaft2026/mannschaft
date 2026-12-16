package com.mannschaft.app.recruitment;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.entity.FeatureFlagEntity;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.admin.service.FeatureFlagService;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.auth.service.RoleClaimResolver;
import com.mannschaft.app.auth.service.StatusClaimResolver;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeClosureState;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.NotificationType;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.service.NotificationDispatchService;
import com.mannschaft.app.notification.service.NotificationService;
import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.organization.repository.OrganizationRepository;
import com.mannschaft.app.organization.service.OrganizationRestoreService;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.organization.service.OrganizationWaiverScopeLifecycleQuery;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverResponse;
import com.mannschaft.app.recruitment.entity.RecruitmentListingEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentNoShowRecordEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentNoShowWaiverEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentNoShowWaiverRecordEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentParticipantEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentPenaltySettingEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentUserPenaltyEntity;
import com.mannschaft.app.recruitment.event.RecruitmentNoShowWaiverAuditRequestedEvent;
import com.mannschaft.app.recruitment.event.RecruitmentNoShowWaiverCommittedEvent;
import com.mannschaft.app.recruitment.repository.RecruitmentNoShowWaiverRecordRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentNoShowWaiverRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentUserPenaltyRepository;
import com.mannschaft.app.recruitment.service.RecruitmentNoShowWaiverCommand;
import com.mannschaft.app.recruitment.service.RecruitmentNoShowWaiverReasonCleanupService;
import com.mannschaft.app.recruitment.service.RecruitmentNoShowWaiverService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.team.batch.TeamOrgLifecycleCleanupBatch;
import com.mannschaft.app.team.entity.TeamEntity;
import com.mannschaft.app.team.repository.TeamRepository;
import com.mannschaft.app.team.service.TeamRestoreService;
import com.mannschaft.app.team.service.TeamService;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.cache.CacheManager;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 実MySQL・実JWTで、募集原本を削除/復元の所有境界から読み、復元前の消去を検証する。 */
@AutoConfigureMockMvc(print = MockMvcPrint.NONE, addFilters = true)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class RecruitmentNoShowWaiverLifecycleIT extends AbstractMySqlIntegrationTest {

    private static final AtomicLong FIXTURE_IDS = new AtomicLong(9_352_700);
    private static final String INITIAL_REASON = "境界試験専用の旧理由";
    private static final String CONFIRM_REASON = "欠席の確認と免除理由を記録します。".repeat(15);
    private static final String RECRUITMENT_FLAG = "FEATURE_RECRUITMENT_ENABLED";
    private static final String NEW_REASON = "境界試験専用の復元後の理由";
    private static final String TARGET_DETAIL = "/api/v1/notifications/recruitment-waivers/{operationId}";
    private static final String SCOPE_DETAIL = "/api/v1/scopes/{scopeType}/{scopeId}/audit-logs/recruitment-waivers/{operationId}";
    private static final String SYSTEM_DETAIL = "/api/v1/admin/audit-logs/recruitment-waivers/{operationId}";

    @Autowired private TeamRepository teams;
    @Autowired private OrganizationRepository organizations;
    @Autowired private TeamService teamService;
    @Autowired private OrganizationService organizationService;
    @Autowired private TeamRestoreService teamRestoreService;
    @Autowired private OrganizationRestoreService organizationRestoreService;
    @Autowired private TeamWaiverScopeLifecycleQuery teamLifecycle;
    @Autowired private OrganizationWaiverScopeLifecycleQuery organizationLifecycle;
    @Autowired private TeamOrgLifecycleCleanupBatch lifecycleBatch;
    @Autowired private RecruitmentNoShowWaiverRepository waivers;
    @Autowired private RecruitmentNoShowWaiverRecordRepository records;
    @Autowired private RecruitmentNoShowWaiverReasonCleanupService reasonCleanup;
    @Autowired private AuthTokenService authTokens;
    @Autowired private RoleClaimResolver roleClaims;
    @Autowired private StatusClaimResolver statusClaims;
    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ApplicationEventPublisher events;
    @Autowired private AccessControlService accessControl;
    @Autowired private NotificationService notificationService;
    @Autowired private NotificationDispatchService notificationDispatch;
    @Autowired private RecruitmentNoShowWaiverService waiverService;
    @Autowired private RecruitmentUserPenaltyRepository penalties;
    @Autowired private FeatureFlagRepository featureFlags;
    @Autowired private FeatureFlagService featureFlagService;
    @Autowired private CacheManager cacheManager;
    @Autowired private ObjectMapper json;
    @Autowired @Qualifier("event-pool") private ThreadPoolTaskExecutor eventPool;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager entityManager;

    private final List<Fixture> owned = new ArrayList<>();
    private final List<Long> ownedNotificationSources = new ArrayList<>();
    private final List<ConfirmFixture> ownedConfirmations = new ArrayList<>();
    private FlagChange flagChange;

    /**
     * RecruitmentNoShowWaiverDetailController#getTargetDetail の本人・第三者・削除済みスコープ契約。
     */
    @ParameterizedTest(name = "{0} の削除後は理由を隠し、消去成功後にだけ復元する")
    @EnumSource(value = RecruitmentScopeType.class, names = {"TEAM", "ORGANIZATION"})
    void deletionAndRestore(RecruitmentScopeType type) throws Exception {
        setRecruitmentGate(false);
        Fixture fixture = createFixture(type);
        UUID originalId = createWaiver(fixture, 0L, INITIAL_REASON);
        String ownerToken = authorization(fixture.targetId());
        String adminToken = authorization(fixture.actorId());
        String systemToken = authorization(fixture.systemId());
        assertThat(featureFlagService.isEnabled(RECRUITMENT_FLAG)).isFalse();

        mockMvc.perform(get(TARGET_DETAIL, originalId).header(HttpHeaders.AUTHORIZATION, ownerToken))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.data.reason").value(INITIAL_REASON));
        mockMvc.perform(get(TARGET_DETAIL, originalId).header(HttpHeaders.AUTHORIZATION, systemToken))
                .andExpect(status().isNotFound());
        mockMvc.perform(get(SCOPE_DETAIL, type.name(), fixture.scopeId(), originalId)
                        .header(HttpHeaders.AUTHORIZATION, adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reason").value(INITIAL_REASON));
        mockMvc.perform(get(SCOPE_DETAIL, type.name(), fixture.scopeId(), originalId)
                        .header(HttpHeaders.AUTHORIZATION, ownerToken))
                .andExpect(status().isNotFound());
        mockMvc.perform(get(SYSTEM_DETAIL, originalId).header(HttpHeaders.AUTHORIZATION, adminToken))
                .andExpect(status().isForbidden());

        transactions().executeWithoutResult(status -> {
            deleteScope(fixture);
            status.setRollbackOnly();
        });
        assertThat(scopeState(fixture)).isEqualTo(new ScopeClosureState(false, 0L));
        assertThat(persistedReason(originalId)).isEqualTo(INITIAL_REASON);

        // このスコープだけ、募集の消去UPDATEが実MySQLで失敗する状態を作る。
        String checkName = "c09_preserve_reason_" + fixture.actorId();
        jdbc.execute("ALTER TABLE recruitment_no_show_waivers ADD CONSTRAINT " + checkName
                + " CHECK (scope_type <> '" + type.name() + "' OR scope_id <> " + fixture.scopeId()
                + " OR reason IS NOT NULL)");
        try {
            deleteScope(fixture);
            assertThat(scopeState(fixture)).isEqualTo(new ScopeClosureState(true, 1L));
            assertThat(persistedReason(originalId)).isEqualTo(INITIAL_REASON);
            assertThat(featureFlagService.isEnabled(RECRUITMENT_FLAG)).isFalse();
            mockMvc.perform(get(TARGET_DETAIL, originalId).header(HttpHeaders.AUTHORIZATION, ownerToken))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.reason").doesNotExist())
                    .andExpect(jsonPath("$.data.reasonErased").value(true));
            mockMvc.perform(get(SYSTEM_DETAIL, originalId).header(HttpHeaders.AUTHORIZATION, systemToken))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.reason").doesNotExist())
                    .andExpect(jsonPath("$.data.reasonErased").value(true));
            mockMvc.perform(get(SCOPE_DETAIL, type.name(), fixture.scopeId(), originalId)
                            .header(HttpHeaders.AUTHORIZATION, adminToken))
                    .andExpect(status().isNotFound());
            assertThatThrownBy(() -> transactions().executeWithoutResult(status -> restoreScope(fixture)))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> restoreScope(fixture)).isInstanceOf(DataAccessException.class);
            assertThat(scopeState(fixture)).isEqualTo(new ScopeClosureState(true, 1L));
            assertThat(persistedReason(originalId)).isEqualTo(INITIAL_REASON);
        } finally {
            jdbc.execute("ALTER TABLE recruitment_no_show_waivers DROP CHECK " + checkName);
        }

        if (type == RecruitmentScopeType.ORGANIZATION) {
            mockMvc.perform(get("/api/v1/organizations/{slug}", fixture.slug())
                            .header(HttpHeaders.AUTHORIZATION, systemToken))
                    .andExpect(status().isNotFound());
            mockMvc.perform(patch("/api/v1/organizations/{slug}/restore", fixture.slug())
                            .header(HttpHeaders.AUTHORIZATION, adminToken))
                    .andExpect(status().isForbidden());
            assertThat(scopeState(fixture)).isEqualTo(new ScopeClosureState(true, 1L));
            assertThat(persistedReason(originalId)).isEqualTo(INITIAL_REASON);
            mockMvc.perform(patch("/api/v1/organizations/{slug}/restore", fixture.slug())
                            .header(HttpHeaders.AUTHORIZATION, systemToken))
                    .andExpect(status().isNoContent());
        } else {
            restoreScope(fixture);
        }
        assertThat(scopeState(fixture)).isEqualTo(new ScopeClosureState(false, 1L));
        assertThat(persistedReason(originalId)).isNull();
        mockMvc.perform(get(SCOPE_DETAIL, type.name(), fixture.scopeId(), originalId)
                        .header(HttpHeaders.AUTHORIZATION, adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reasonErased").value(true))
                .andExpect(jsonPath("$.data.selectedNoShows.length()").value(1));

        UUID newId = createWaiver(fixture, 1L, NEW_REASON);
        reasonCleanup.eraseBeforeClosureGeneration(type, fixture.scopeId(), 1L);
        assertThat(persistedReason(newId)).isEqualTo(NEW_REASON);
    }

    @Test
    void dailyRecoveryFindsOwnedHistoryWithoutMembershipOrDeleteEvent() {
        setRecruitmentGate(false);
        Fixture team = createFixture(RecruitmentScopeType.TEAM);
        Fixture organization = createFixture(RecruitmentScopeType.ORGANIZATION);
        UUID teamWaiver = createWaiver(team, 0L, INITIAL_REASON);
        UUID organizationWaiver = createWaiver(organization, 0L, INITIAL_REASON);
        // 速報を失ったコミット済み削除状態を、イベントを発行せずに作る。
        jdbc.update("UPDATE teams SET deleted_at = NOW(), closure_generation = 1 WHERE id = ?", team.scopeId());
        jdbc.update("UPDATE organizations SET deleted_at = NOW(), closure_generation = 1 WHERE id = ?",
                organization.scopeId());

        assertThat(persistedReason(teamWaiver)).isEqualTo(INITIAL_REASON);
        assertThat(persistedReason(organizationWaiver)).isEqualTo(INITIAL_REASON);
        lifecycleBatch.cleanUp();

        assertThat(persistedReason(teamWaiver)).isNull();
        assertThat(persistedReason(organizationWaiver)).isNull();
        assertThat(scopeState(team).deleted()).isTrue();
        assertThat(scopeState(organization).deleted()).isTrue();
    }

    @Test
    void committedEventsUseCanonicalSourceAndSafeAuditReference() throws Exception {
        Fixture fixture = createFixture(RecruitmentScopeType.TEAM);
        long sourceId = FIXTURE_IDS.incrementAndGet();
        ownedNotificationSources.add(sourceId);
        Instant occurredAt = Instant.parse("2026-10-30T13:14:15Z");
        UUID operationId = transactions().execute(status -> {
            MembershipTestHelper.insertUserRole(entityManager, fixture.targetId(), "SYSTEM_ADMIN", null, null);
            var outcome = RecruitmentNoShowWaiverOutcome.LIFTED_WITH_REMAINING_RESTRICTION;
            var operation = waivers.saveAndFlush(RecruitmentNoShowWaiverEntity.builder()
                    .scopeType(fixture.type()).scopeId(fixture.scopeId()).scopeClosureGeneration(0L)
                    .actorUserId(fixture.actorId()).targetUserId(fixture.targetId()).createdAt(occurredAt)
                    .reason(INITIAL_REASON).selectedCount(1).outcome(outcome)
                    .actualLift(true).qualifyingRelease(true).repeatAlertRequested(true).priorQualifyingCount(2)
                    .penaltyEvidence(List.of()).build());
            records.saveAndFlush(new RecruitmentNoShowWaiverRecordEntity(operation.getId(), sourceId));
            events.publishEvent(new RecruitmentNoShowWaiverAuditRequestedEvent(operation.getId(),
                    fixture.actorId(), fixture.targetId(), fixture.type(), fixture.scopeId(), occurredAt, 1, outcome));
            events.publishEvent(new RecruitmentNoShowWaiverCommittedEvent(operation.getId(),
                    fixture.targetId(), fixture.type(), fixture.scopeId(), sourceId, "確定時の担当者名", outcome, true));
            assertThat(notifications(sourceId)).isEmpty();
            return operation.getId();
        });

        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            assertThat(notifications(sourceId)).anySatisfy(row -> assertThat(row)
                    .containsEntry("user_id", fixture.targetId())
                    .containsEntry("notification_type", "RECRUITMENT_WAIVER_RESULT")
                    .containsEntry("priority", "NORMAL")
                    .containsEntry("scope_type", "TEAM")
                    .containsEntry("scope_id", fixture.scopeId())
                    .containsEntry("action_url", "/notifications/recruitment-waivers/" + operationId));
            assertThat(notifications(sourceId)).anySatisfy(row -> assertThat(row)
                    .containsEntry("user_id", fixture.systemId())
                    .containsEntry("notification_type", "RECRUITMENT_WAIVER_REPEAT_ALERT")
                    .containsEntry("priority", "HIGH")
                    .containsEntry("scope_type", "SYSTEM")
                    .containsEntry("scope_id", null)
                    .containsEntry("action_url", "/system-admin/waiver-audit/" + operationId));
            assertThat(notifications(sourceId)).anySatisfy(row -> assertThat(row)
                    .containsEntry("user_id", fixture.targetId())
                    .containsEntry("notification_type", "RECRUITMENT_WAIVER_REPEAT_ALERT"));
            assertThat(jdbc.queryForList("""
                    SELECT metadata FROM audit_logs WHERE event_type = 'RECRUITMENT_NO_SHOW_WAIVED'
                    AND user_id = ? AND target_user_id = ? AND team_id = ? AND organization_id IS NULL
                    """, String.class, fixture.actorId(), fixture.targetId(), fixture.scopeId())).singleElement()
                    .satisfies(metadata -> assertThat(metadata)
                            .contains(operationId.toString(), "selectedCount", "LIFTED_WITH_REMAINING_RESTRICTION")
                            .doesNotContain(INITIAL_REASON, "penaltyEvidence", "priorQualifyingCount", "reason"));
        });

        List<Map<String, Object>> sent = notifications(sourceId);
        var recipientRows = sent.stream().filter(row -> fixture.targetId().equals(row.get("user_id"))).toList();
        assertThat(recipientRows).extracting(row -> row.get("notification_type"))
                .containsExactlyInAnyOrder("RECRUITMENT_WAIVER_RESULT", "RECRUITMENT_WAIVER_REPEAT_ALERT");
        assertThat(recipientRows).filteredOn(row -> "RECRUITMENT_WAIVER_RESULT".equals(row.get("notification_type")))
                .singleElement().satisfies(row -> assertThat((String) row.get("body"))
                        .contains("確定時の担当者名", "引き続き適用").doesNotContain(INITIAL_REASON));
        assertThat(sent).allSatisfy(row -> assertThat((String) row.get("body")).doesNotContain(INITIAL_REASON));
        assertThat(jdbc.query("""
                SELECT created_at FROM audit_logs WHERE event_type = 'RECRUITMENT_NO_SHOW_WAIVED' AND user_id = ?
                """, (rs, i) -> rs.getObject("created_at", LocalDateTime.class), fixture.actorId()))
                .containsExactly(LocalDateTime.ofInstant(occurredAt, ZoneOffset.UTC));

        var auditResponse = mockMvc.perform(get("/api/v1/admin/audit-logs")
                        .header(HttpHeaders.AUTHORIZATION, authorization(fixture.systemId()))
                        .param("eventType", "RECRUITMENT_NO_SHOW_WAIVED")
                        .param("userId", fixture.actorId().toString()))
                .andExpect(status().isOk())
                .andReturn().getResponse();
        var auditRows = json.readTree(auditResponse.getContentAsByteArray()).path("data");
        assertThat(auditRows.size()).isEqualTo(1);
        assertThat(OffsetDateTime.parse(auditRows.get(0).path("createdAt").asText()).toInstant())
                .isEqualTo(occurredAt);
    }

    @Test
    void createRejectsMismatchedTypeSourceRecipientScopeAndOperation() {
        Fixture owner = createFixture(RecruitmentScopeType.TEAM);
        NoticeSource source = createNoticeSource(owner, false);
        NoticeSource another = createNoticeSource(owner, false);
        NotificationType result = NotificationType.RECRUITMENT_WAIVER_RESULT;
        String action = "/notifications/recruitment-waivers/" + source.operationId();
        String otherAction = "/notifications/recruitment-waivers/" + another.operationId();

        assertThat(createNotice(result, null, source.id(), owner.targetId(), NotificationScopeType.TEAM,
                owner.scopeId(), action)).isNull();
        assertThat(createNotice(result, "UNKNOWN_WAIVER_SOURCE", source.id(), owner.targetId(),
                NotificationScopeType.TEAM, owner.scopeId(), action)).isNull();
        assertThat(createNotice(result, "RECRUITMENT_WAIVER_REPEAT_ALERT", source.id(), owner.targetId(),
                NotificationScopeType.TEAM, owner.scopeId(), action)).isNull();
        assertThat(createNotice(NotificationType.SYSTEM_NOTICE, result.getSourceType(), source.id(),
                owner.targetId(), NotificationScopeType.TEAM, owner.scopeId(), action)).isNull();
        assertThat(createNotice(result, result.getSourceType(), null, owner.targetId(),
                NotificationScopeType.TEAM, owner.scopeId(), action)).isNull();
        assertThat(createNotice(result, result.getSourceType(), source.id(), owner.systemId(),
                NotificationScopeType.TEAM, owner.scopeId(), action)).isNull();
        assertThat(createNotice(result, result.getSourceType(), source.id(), owner.targetId(),
                NotificationScopeType.ORGANIZATION, owner.scopeId(), action)).isNull();
        assertThat(createNotice(result, result.getSourceType(), source.id(), owner.targetId(),
                NotificationScopeType.TEAM, owner.scopeId() + 1, action)).isNull();
        assertThat(createNotice(result, result.getSourceType(), source.id(), owner.targetId(),
                NotificationScopeType.TEAM, owner.scopeId(), otherAction)).isNull();
        assertThatThrownBy(() -> notificationService.createNotificationPreAuthorized(
                owner.targetId(), result.name(), result.getPriority(), "境界試験の通知", "境界試験の本文",
                result.getSourceType(), source.id(), NotificationScopeType.TEAM, owner.scopeId(), action, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(notifications(source.id())).isEmpty();
    }

    @ParameterizedTest(name = "反復運営通知={0}。配信前にcommitした失効へ追随する")
    @ValueSource(booleans = {false, true})
    void dispatchRechecksCommittedRevocationDespiteCallerSnapshot(boolean repeatAlert) {
        Fixture fixture = createFixture(RecruitmentScopeType.TEAM);
        NoticeSource source = createNoticeSource(fixture, repeatAlert);
        Long recipient = repeatAlert ? fixture.systemId() : fixture.targetId();
        NotificationType type = repeatAlert ? NotificationType.RECRUITMENT_WAIVER_REPEAT_ALERT
                : NotificationType.RECRUITMENT_WAIVER_RESULT;
        NotificationScopeType scope = repeatAlert ? NotificationScopeType.SYSTEM : NotificationScopeType.TEAM;
        Long scopeId = repeatAlert ? null : fixture.scopeId();
        String actionUrl = (repeatAlert ? "/system-admin/waiver-audit/" : "/notifications/recruitment-waivers/")
                + source.operationId();

        TransactionTemplate caller = transactions();
        caller.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        TransactionTemplate revoke = transactions();
        revoke.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        Logger logger = (Logger) LoggerFactory.getLogger(NotificationDispatchService.class);
        Level previousLevel = logger.getLevel();
        ListAppender<ILoggingEvent> guardCalls = new ListAppender<>();
        guardCalls.start();
        logger.addAppender(guardCalls);
        logger.setLevel(Level.WARN);
        try {
            caller.executeWithoutResult(status -> {
                assertThat(isRecipientEligible(recipient, repeatAlert)).isTrue(); // RRスナップショットを確定
                NotificationEntity notification = createNotice(type, type.getSourceType(), source.id(),
                        recipient, scope, scopeId, actionUrl);
                assertThat(notification).isNotNull();
                revoke.executeWithoutResult(inner -> {
                    int changed = repeatAlert
                            ? jdbc.update("DELETE FROM user_roles WHERE user_id = ?", recipient)
                            : jdbc.update("UPDATE users SET deleted_at = NOW() WHERE id = ?", recipient);
                    assertThat(changed).isEqualTo(1);
                });
                assertThat(isRecipientEligible(recipient, repeatAlert)).isTrue(); // 呼出TXの旧ビューは残る

                // 専用プールの CallerRuns と同じスレッドで実dispatch本体を実行する。
                // 内部のPRIMARY照合Beanは実Spring proxyを通り、失効を別TXから読み直す。
                NotificationDispatchService realDispatcher = AopTestUtils.getUltimateTargetObject(notificationDispatch);
                realDispatcher.dispatch(notification);
                assertThat(guardCalls.list).anySatisfy(log -> assertThat(log.getFormattedMessage())
                        .contains("通知配信スキップ (visibility deny)", "sourceId=" + source.id()));
            });
        } finally {
            logger.detachAppender(guardCalls);
            logger.setLevel(previousLevel);
            guardCalls.stop();
        }
        assertThat(isRecipientEligible(recipient, repeatAlert)).isFalse();
    }

    private boolean isRecipientEligible(Long recipient, boolean repeatAlert) {
        return repeatAlert ? accessControl.isSystemAdmin(recipient) : accessControl.isActiveUser(recipient);
    }

    private NotificationEntity createNotice(NotificationType type, String sourceType, Long sourceId,
                                            Long userId, NotificationScopeType scopeType, Long scopeId,
                                            String actionUrl) {
        return notificationService.createNotification(userId, type.name(), type.getPriority(),
                "境界試験の通知", "境界試験の本文", sourceType, sourceId, scopeType, scopeId, actionUrl, null);
    }

    private NoticeSource createNoticeSource(Fixture fixture, boolean repeatAlert) {
        long sourceId = FIXTURE_IDS.incrementAndGet();
        ownedNotificationSources.add(sourceId);
        UUID operationId = transactions().execute(status -> {
            RecruitmentNoShowWaiverEntity operation = waivers.saveAndFlush(RecruitmentNoShowWaiverEntity.builder()
                    .scopeType(fixture.type()).scopeId(fixture.scopeId()).scopeClosureGeneration(0L)
                    .actorUserId(fixture.actorId()).targetUserId(fixture.targetId()).createdAt(Instant.now())
                    .reason(INITIAL_REASON).selectedCount(1).outcome(RecruitmentNoShowWaiverOutcome.LIFTED)
                    .actualLift(true).qualifyingRelease(true).repeatAlertRequested(repeatAlert)
                    .priorQualifyingCount(repeatAlert ? 2 : 0).penaltyEvidence(List.of()).build());
            records.saveAndFlush(new RecruitmentNoShowWaiverRecordEntity(operation.getId(), sourceId));
            return operation.getId();
        });
        return new NoticeSource(sourceId, operationId);
    }

    @Test
    void centralAuditFailureKeepsCommittedWaiverAndTargetDelivery() throws Exception {
        ConfirmFixture fixture = createConfirmFixture(RecruitmentScopeType.TEAM);
        RecruitmentNoShowWaiverCommand command = previewThroughHttp(fixture);
        String checkName = "c09_audit_failure_" + fixture.owner().actorId();
        jdbc.execute("ALTER TABLE audit_logs ADD CONSTRAINT " + checkName
                + " CHECK (event_type <> 'RECRUITMENT_NO_SHOW_WAIVED' OR user_id <> " + fixture.owner().actorId() + ")");

        Logger logger = (Logger) LoggerFactory.getLogger(AuditLogService.class);
        Level previousLevel = logger.getLevel();
        ListAppender<ILoggingEvent> observed = new ListAppender<>();
        observed.list = new CopyOnWriteArrayList<>();
        observed.start();
        logger.addAppender(observed);
        logger.setLevel(Level.ERROR);
        try {
            var response = mockMvc.perform(post(waiverPath(fixture))
                            .header(HttpHeaders.AUTHORIZATION, authorization(fixture.owner().actorId()))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(Map.of("selectedNoShowIds", List.of(fixture.noShowId()),
                                    "reason", command.reason(), "previewFingerprint", command.previewFingerprint()))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.outcome").value("LIFTED"))
                    .andReturn();
            UUID operationId = UUID.fromString(json.readTree(response.getResponse().getContentAsByteArray())
                    .get("data").get("operationId").asText());

            await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
                assertThat(observed.list).anySatisfy(event -> {
                    assertThat(event.getFormattedMessage())
                            .contains("RECRUITMENT_NO_SHOW_WAIVED", "userId=" + fixture.owner().actorId());
                    assertThat(event.getThrowableProxy()).isNotNull();
                    assertThat(ThrowableProxyUtil.asString(event.getThrowableProxy())).contains(checkName);
                });
                assertThat(notifications(fixture.noShowId())).singleElement().satisfies(row -> assertThat(row)
                        .containsEntry("user_id", fixture.owner().targetId())
                        .containsEntry("notification_type", "RECRUITMENT_WAIVER_RESULT")
                        .containsEntry("action_url", "/notifications/recruitment-waivers/" + operationId));
            });
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM audit_logs WHERE event_type = 'RECRUITMENT_NO_SHOW_WAIVED' AND user_id = ?
                    """, Long.class, fixture.owner().actorId())).isZero();
            assertConfirmedFacts(fixture, operationId);
            assertThat(persistedReason(operationId)).isEqualTo(CONFIRM_REASON);
            mockMvc.perform(get(TARGET_DETAIL, operationId)
                            .header(HttpHeaders.AUTHORIZATION, authorization(fixture.owner().targetId())))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.reason").value(CONFIRM_REASON));
        } finally {
            logger.detachAppender(observed);
            logger.setLevel(previousLevel);
            observed.stop();
            jdbc.execute("ALTER TABLE audit_logs DROP CHECK " + checkName);
        }
    }

    @ParameterizedTest(name = "{0} は削除が先着すると共有ロックから不在を返す")
    @EnumSource(value = RecruitmentScopeType.class, names = {"TEAM", "ORGANIZATION"})
    void deletionWinsBeforeConfirmationTakesTheSharedLock(RecruitmentScopeType type) throws Exception {
        ConfirmFixture fixture = createConfirmFixture(type);
        RecruitmentNoShowWaiverCommand command = previewThroughHttp(fixture);
        CompletableFuture<Long> losingConnection = new CompletableFuture<>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var loser = transactions().execute(status -> {
                deleteScope(fixture.owner());
                var task = executor.submit(() -> catchThrowable(() -> writable().executeWithoutResult(candidate -> {
                    losingConnection.complete(currentConnection());
                    waiverService.confirm(command);
                })));
                awaitScopeLockWait(type, losingConnection, "for share", "lock in share mode");
                return task;
            });
            assertThat(loser.get(20, TimeUnit.SECONDS)).isInstanceOfSatisfying(BusinessException.class,
                    failure -> assertThat(failure.getErrorCode()).isEqualTo(RecruitmentErrorCode.NO_SHOW_RECORD_NOT_FOUND));
        }
        assertThat(scopeState(fixture.owner())).isEqualTo(new ScopeClosureState(true, 1L));
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM recruitment_no_show_waivers WHERE target_user_id = ?
                """, Long.class, fixture.owner().targetId())).isZero();
        assertThat(linkCount(fixture.noShowId())).isZero();
        assertThat(penalties.findById(fixture.penaltyId()).orElseThrow().getLiftedAt()).isNull();
        assertThat(notifications(fixture.noShowId())).isEmpty();
    }

    @ParameterizedTest(name = "{0} は免除が先着すると確定事実を保ち、後続削除で理由だけを消す")
    @EnumSource(value = RecruitmentScopeType.class, names = {"TEAM", "ORGANIZATION"})
    void confirmationWinsBeforeDeletionTakesTheExclusiveLock(RecruitmentScopeType type) throws Exception {
        ConfirmFixture fixture = createConfirmFixture(type);
        RecruitmentNoShowWaiverCommand command = previewThroughHttp(fixture);
        CompletableFuture<Long> losingConnection = new CompletableFuture<>();
        AtomicReference<UUID> operationId = new AtomicReference<>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var loser = writable().execute(status -> {
                RecruitmentNoShowWaiverResponse response = waiverService.confirm(command);
                assertThat(response.outcome()).isEqualTo(RecruitmentNoShowWaiverOutcome.LIFTED);
                operationId.set(response.operationId());
                var task = executor.submit(() -> transactions().executeWithoutResult(candidate -> {
                    losingConnection.complete(currentConnection());
                    deleteScope(fixture.owner());
                }));
                awaitScopeLockWait(type, losingConnection, "for update", "for update");
                return task;
            });
            loser.get(20, TimeUnit.SECONDS);
        }

        assertThat(scopeState(fixture.owner())).isEqualTo(new ScopeClosureState(true, 1L));
        assertConfirmedFacts(fixture, operationId.get());
        await().atMost(Duration.ofSeconds(20)).untilAsserted(
                () -> assertThat(persistedReason(operationId.get())).isNull());
    }

    private void awaitScopeLockWait(RecruitmentScopeType type, CompletableFuture<Long> waiting,
                                     String lockClause, String alternateClause) {
        String table = type == RecruitmentScopeType.TEAM ? "teams" : "organizations";
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            Long connection = waiting.getNow(null);
            assertThat(connection).isNotNull();
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM information_schema.processlist
                    WHERE id = ? AND LOWER(info) LIKE ?
                      AND (LOWER(info) LIKE ? OR LOWER(info) LIKE ?)
                    """, Long.class, connection, "%" + table + "%", "%" + lockClause + "%",
                    "%" + alternateClause + "%")).as("別接続が実際に対象スコープ行をロック待ちしている").isEqualTo(1L);
        });
    }

    private Long currentConnection() {
        return jdbc.queryForObject("SELECT CONNECTION_ID()", Long.class);
    }

    private TransactionTemplate writable() {
        TransactionTemplate transaction = transactions();
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return transaction;
    }

    private void assertConfirmedFacts(ConfirmFixture fixture, UUID operationId) {
        assertThat(waivers.findById(operationId)).isPresent();
        assertThat(linkCount(fixture.noShowId())).isEqualTo(1L);
        assertThat(penalties.findById(fixture.penaltyId()).orElseThrow().getLiftReason())
                .isEqualTo(PenaltyLiftReason.NO_SHOW_WAIVER);
        assertThat(jdbc.queryForObject("SELECT confirmed FROM recruitment_no_show_records WHERE id = ?",
                Boolean.class, fixture.noShowId())).isTrue();
    }

    private long linkCount(Long noShowId) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM recruitment_no_show_waiver_records WHERE no_show_record_id = ?
                """, Long.class, noShowId);
    }

    private RecruitmentNoShowWaiverCommand previewThroughHttp(ConfirmFixture fixture) throws Exception {
        setRecruitmentGate(true);
        Fixture owner = fixture.owner();
        var response = mockMvc.perform(post(waiverPath(fixture) + "/preview")
                        .header(HttpHeaders.AUTHORIZATION, authorization(owner.actorId()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("selectedNoShowIds", List.of(fixture.noShowId())))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.outcome").value("LIFTED"))
                .andReturn();
        String fingerprint = json.readTree(response.getResponse().getContentAsByteArray())
                .get("data").get("previewFingerprint").asText();
        return new RecruitmentNoShowWaiverCommand(owner.actorId(), owner.type(), owner.scopeId(), fixture.noShowId(),
                List.of(fixture.noShowId()), CONFIRM_REASON, fingerprint, "境界試験の担当者");
    }

    private String waiverPath(ConfirmFixture fixture) {
        return "/api/v1/scopes/" + fixture.owner().type().name() + "/" + fixture.owner().scopeId()
                + "/no-shows/" + fixture.noShowId() + "/waivers";
    }

    private List<Map<String, Object>> notifications(long sourceId) {
        return jdbc.queryForList("""
                SELECT user_id, notification_type, priority, scope_type, scope_id, action_url, body
                FROM notifications WHERE source_id = ?
                AND source_type IN ('RECRUITMENT_WAIVER_RESULT', 'RECRUITMENT_WAIVER_REPEAT_ALERT')
                """, sourceId);
    }

    @AfterEach
    void removeOwnedFixtures() {
        try {
            // 確定・削除のイベントがfixture解体後に通知や中央監査を書かないよう、既存プールを空にする。
            await().atMost(Duration.ofSeconds(20)).until(() -> eventPool.getActiveCount() == 0
                    && eventPool.getThreadPoolExecutor().getQueue().isEmpty());
        } finally {
            try {
                deleteOwnedRows();
            } finally {
                restoreRecruitmentGate();
            }
        }
    }

    private void deleteOwnedRows() {
        for (long sourceId : ownedNotificationSources) {
            jdbc.update("""
                    DELETE FROM notifications WHERE source_id = ?
                    AND source_type IN ('RECRUITMENT_WAIVER_RESULT', 'RECRUITMENT_WAIVER_REPEAT_ALERT')
                    """, sourceId);
        }
        for (ConfirmFixture fixture : ownedConfirmations) {
            transactions().executeWithoutResult(status -> {
                jdbc.update("DELETE FROM recruitment_user_penalties WHERE id = ?", fixture.penaltyId());
                jdbc.update("DELETE FROM recruitment_penalty_settings WHERE id = ?", fixture.settingId());
                jdbc.update("DELETE FROM recruitment_no_show_records WHERE id = ?", fixture.noShowId());
                jdbc.update("DELETE FROM recruitment_participants WHERE id = ?", fixture.participantId());
                jdbc.update("DELETE FROM recruitment_listings WHERE id = ?", fixture.listingId());
            });
        }
        for (Fixture fixture : owned) {
            transactions().executeWithoutResult(status -> {
                jdbc.update("""
                        DELETE FROM recruitment_no_show_waiver_records
                        WHERE waiver_id IN (SELECT id FROM recruitment_no_show_waivers WHERE actor_user_id = ?)
                        """, fixture.actorId());
                jdbc.update("DELETE FROM recruitment_no_show_waivers WHERE actor_user_id = ?", fixture.actorId());
                jdbc.update("DELETE FROM audit_logs WHERE user_id = ?", fixture.actorId());
                jdbc.update("DELETE FROM user_roles WHERE user_id IN (?, ?, ?)",
                        fixture.actorId(), fixture.targetId(), fixture.systemId());
                if (fixture.type() == RecruitmentScopeType.TEAM) {
                    jdbc.update("DELETE FROM teams WHERE id = ?", fixture.scopeId());
                } else {
                    jdbc.update("DELETE FROM organizations WHERE id = ?", fixture.scopeId());
                }
                jdbc.update("DELETE FROM users WHERE id IN (?, ?, ?)",
                        fixture.actorId(), fixture.targetId(), fixture.systemId());
            });
        }
    }

    private Fixture createFixture(RecruitmentScopeType type) {
        Fixture fixture = transactions().execute(status -> {
            long actor = FIXTURE_IDS.incrementAndGet();
            long target = FIXTURE_IDS.incrementAndGet();
            long system = FIXTURE_IDS.incrementAndGet();
            for (long user : List.of(actor, target, system)) {
                MembershipTestHelper.insertActiveUser(entityManager, user);
            }
            String slug = "c09-reason-" + actor;
            Long id = type == RecruitmentScopeType.TEAM
                    ? teams.saveAndFlush(TeamEntity.builder().slug(slug).name(slug)
                            // 本 IT の主題は免除のライフサイクル。管理者は user_roles のみ（在籍なし）なので、非公開チーム
                            // （MEMBERS_AND_ABOVE）では親チーム上限（CMP-261124-0159 PR-W9）で仕様どおり拒否される。
                            // 上限の確認は Matrix IT（在籍なし・ロール残存）が担うため、ここでは公開側のチームにする。
                            .visibility(TeamEntity.Visibility.SUPPORTERS_AND_ABOVE).supporterEnabled(false).build()).getId()
                    : organizations.saveAndFlush(OrganizationEntity.builder().slug(slug).name(slug)
                            .orgType(OrganizationEntity.OrgType.COMMUNITY).visibility(OrganizationEntity.Visibility.PUBLIC)
                            .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE).supporterEnabled(false)
                            .build()).getId();
            MembershipTestHelper.insertUserRole(entityManager, actor, "ADMIN",
                    type == RecruitmentScopeType.TEAM ? id : null,
                    type == RecruitmentScopeType.ORGANIZATION ? id : null);
            MembershipTestHelper.insertUserRole(entityManager, system, "SYSTEM_ADMIN", null, null);
            return new Fixture(type, id, actor, target, system, slug);
        });
        owned.add(fixture);
        return fixture;
    }

    private ConfirmFixture createConfirmFixture(RecruitmentScopeType type) {
        Fixture owner = createFixture(type);
        ConfirmFixture fixture = transactions().execute(status -> {
            LocalDateTime now = LocalDateTime.now(UserZoneLocalDateTimeParser.SERVER_ZONE);
            LocalDateTime start = now.minusDays(2);
            var listing = RecruitmentListingEntity.builder()
                    .scopeType(type).scopeId(owner.scopeId()).categoryId(1L)
                    .title("欠席免除の境界試験").participationType(RecruitmentParticipationType.INDIVIDUAL)
                    .startAt(start).endAt(start.plusHours(2)).applicationDeadline(start.minusDays(1))
                    .autoCancelAt(start.minusDays(2)).capacity(10).minCapacity(1)
                    .status(RecruitmentListingStatus.OPEN).createdBy(owner.actorId()).build();
            entityManager.persist(listing);
            var participant = RecruitmentParticipantEntity.builder()
                    .listingId(listing.getId()).participantType(RecruitmentParticipantType.USER).userId(owner.targetId())
                    .appliedBy(owner.targetId()).appliedAt(start.minusDays(3)).build();
            participant.markNoShow();
            entityManager.persist(participant);
            var noShow = RecruitmentNoShowRecordEntity.builder()
                    .participantId(participant.getId()).listingId(listing.getId()).userId(owner.targetId())
                    .reason(NoShowReason.ADMIN_MARKED).recordedBy(owner.actorId()).build();
            noShow.confirm();
            entityManager.persist(noShow);
            entityManager.flush();
            jdbc.update("""
                    UPDATE recruitment_no_show_records
                    SET recorded_at = DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 25 HOUR) WHERE id = ?
                    """, noShow.getId());

            var setting = RecruitmentPenaltySettingEntity.builder().scopeType(type).scopeId(owner.scopeId()).build();
            setting.update(true, 1, 180, 30, PenaltyApplyScope.ALL_SCOPES, false, 30);
            entityManager.persist(setting);
            var penalty = RecruitmentUserPenaltyEntity.builder().userId(owner.targetId())
                    .scopeType(RecruitmentScopeType.GLOBAL).triggeredBySettingId(setting.getId())
                    .triggeredNoShowCount(1).startedAt(now.minusDays(1)).expiresAt(now.plusDays(1)).build();
            entityManager.persist(penalty);
            return new ConfirmFixture(owner, noShow.getId(), listing.getId(), participant.getId(), setting.getId(),
                    penalty.getId());
        });
        ownedConfirmations.add(fixture);
        ownedNotificationSources.add(fixture.noShowId());
        return fixture;
    }

    private void setRecruitmentGate(boolean enabled) {
        // 既に目的の状態なら書き換えず、試験が変更した行だけを元に戻す。
        flagChange = transactions().execute(status -> {
            FeatureFlagEntity flag = featureFlags.findByFlagKey(RECRUITMENT_FLAG).orElse(null);
            if (flag == null) {
                if (!enabled) {
                    return null;
                }
                flag = FeatureFlagEntity.builder().flagKey(RECRUITMENT_FLAG).description("募集免除の境界試験").build();
                flag.updateFlag(true, null);
                return new FlagChange(featureFlags.save(flag).getId(), true, false);
            }
            boolean previous = flag.getIsEnabled();
            if (previous == enabled) {
                return null;
            }
            assertThat(jdbc.update("""
                    UPDATE feature_flags SET is_enabled = ?, updated_at = updated_at
                    WHERE id = ? AND flag_key = ? AND is_enabled = ?
                    """, enabled, flag.getId(), RECRUITMENT_FLAG, previous)).isEqualTo(1);
            return new FlagChange(flag.getId(), false, previous);
        });
        evictRecruitmentGate();
        assertThat(featureFlagService.isEnabled(RECRUITMENT_FLAG)).isEqualTo(enabled);
    }

    private void restoreRecruitmentGate() {
        if (flagChange != null) {
            try {
                if (flagChange.inserted()) {
                    assertThat(jdbc.update("DELETE FROM feature_flags WHERE id = ? AND flag_key = ?",
                            flagChange.id(), RECRUITMENT_FLAG)).isEqualTo(1);
                } else {
                    assertThat(jdbc.update("""
                            UPDATE feature_flags SET is_enabled = ?, updated_at = updated_at
                            WHERE id = ? AND flag_key = ? AND is_enabled = ?
                            """, flagChange.previousEnabled(), flagChange.id(), RECRUITMENT_FLAG,
                            !flagChange.previousEnabled())).isEqualTo(1);
                }
            } finally {
                evictRecruitmentGate();
            }
        }
    }

    private void evictRecruitmentGate() {
        var cache = cacheManager.getCache("featureFlags");
        if (cache != null) {
            cache.evict(RECRUITMENT_FLAG);
        }
    }

    private UUID createWaiver(Fixture fixture, long generation, String reason) {
        return transactions().execute(status -> {
            RecruitmentNoShowWaiverEntity operation = waivers.saveAndFlush(RecruitmentNoShowWaiverEntity.builder()
                    .scopeType(fixture.type()).scopeId(fixture.scopeId()).scopeClosureGeneration(generation)
                    .actorUserId(fixture.actorId()).targetUserId(fixture.targetId()).createdAt(Instant.now())
                    .reason(reason).selectedCount(1).outcome(RecruitmentNoShowWaiverOutcome.CONTINUES)
                    .penaltyEvidence(List.of()).build());
            // 元の欠席が消去された後も、保存済みリンクから確定操作の選択記録を参照できる。
            records.saveAndFlush(new RecruitmentNoShowWaiverRecordEntity(
                    operation.getId(), FIXTURE_IDS.incrementAndGet()));
            return operation.getId();
        });
    }

    private String authorization(Long userId) {
        return "Bearer " + authTokens.issueAccessToken(userId,
                roleClaims.resolveRoles(userId), statusClaims.isPendingParentalConsent(userId));
    }

    private ScopeClosureState scopeState(Fixture fixture) {
        return (fixture.type() == RecruitmentScopeType.TEAM
                ? teamLifecycle.readCommittedState(fixture.scopeId())
                : organizationLifecycle.readCommittedState(fixture.scopeId())).orElseThrow();
    }

    private void deleteScope(Fixture fixture) {
        if (fixture.type() == RecruitmentScopeType.TEAM) {
            teamService.deleteTeam(fixture.scopeId(), fixture.actorId());
        } else {
            organizationService.deleteOrganization(fixture.scopeId(), fixture.actorId());
        }
    }

    private void restoreScope(Fixture fixture) {
        if (fixture.type() == RecruitmentScopeType.TEAM) {
            teamRestoreService.restoreTeam(fixture.scopeId(), fixture.systemId());
        } else {
            organizationRestoreService.restoreOrganization(fixture.scopeId());
        }
    }

    private String persistedReason(UUID operationId) {
        return waivers.findById(operationId).orElseThrow().getReason();
    }

    private TransactionTemplate transactions() {
        return new TransactionTemplate(transactionManager);
    }

    private record FlagChange(Long id, boolean inserted, boolean previousEnabled) {
    }

    private record ConfirmFixture(Fixture owner, Long noShowId, Long listingId, Long participantId,
                                  Long settingId, Long penaltyId) {
    }

    private record NoticeSource(Long id, UUID operationId) {
    }

    private record Fixture(RecruitmentScopeType type, Long scopeId, Long actorId, Long targetId, Long systemId,
                           String slug) {
    }
}
