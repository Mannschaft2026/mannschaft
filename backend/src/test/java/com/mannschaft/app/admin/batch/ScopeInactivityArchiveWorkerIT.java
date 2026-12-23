package com.mannschaft.app.admin.batch;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.organization.OrgErrorCode;
import com.mannschaft.app.payment.PaymentItemType;
import com.mannschaft.app.payment.PaymentMethod;
import com.mannschaft.app.payment.PaymentStatus;
import com.mannschaft.app.payment.entity.MemberPaymentEntity;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.team.TeamErrorCode;
import com.mannschaft.app.team.service.OrgTeamApplicationReviewCommandService;
import com.mannschaft.app.team.service.TeamService;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser.SERVER_ZONE;

@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ScopeInactivityArchiveWorkerIT extends AbstractMySqlIntegrationTest {
    private static final LocalDate PAYMENT_DATE = LocalDate.of(2026, 12, 1);
    private static final LocalDateTime CUTOFF = PAYMENT_DATE.minusYears(1).atTime(3, 0);
    private static final Instant CUTOFF_INSTANT = CUTOFF.atZone(SERVER_ZONE).toInstant();
    private static final LocalDateTime CUTOFF_UTC = LocalDateTime.ofInstant(CUTOFF_INSTANT, ZoneOffset.UTC);

    @Autowired private JdbcTemplate jdbc;
    @Autowired private EntityManager entityManager;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private UserRepository users;
    @Autowired private ScopeInactivityArchiveWorker worker;
    @Autowired private ScopeInactivityArchiveCandidateReader candidates;
    @Autowired private OrgTeamApplicationReviewCommandService affiliations;
    @Autowired private TeamService teamService;
    private Long teamId;
    private Long secondTeamId;
    private Long userId;
    private Long organizationId;
    private Long paymentId;
    private Long paymentItemId;
    private final List<FixtureIndex> installedIndexes = new ArrayList<>();

    @BeforeAll
    void addProductionIndexesMissingFromHibernateSchema() {
        List.of(
                new FixtureIndex("team_org_memberships", "idx_team_org_memberships_org_id_status",
                        "organization_id, status"),
                new FixtureIndex("user_roles", "idx_user_roles_team", "team_id"),
                new FixtureIndex("user_roles", "idx_user_roles_org", "organization_id"),
                new FixtureIndex("memberships", "idx_memberships_scope", "scope_type, scope_id, left_at"),
                new FixtureIndex("payment_items", "idx_pi_organization_id", "organization_id"),
                new FixtureIndex("member_payments", "idx_mp_payment_item", "payment_item_id"))
                .forEach(index -> {
                    Long count = jdbc.queryForObject("""
                            SELECT COUNT(*) FROM information_schema.statistics
                            WHERE table_schema = DATABASE() AND table_name = ? AND index_name = ?
                            """, Long.class, index.table(), index.name());
                    if (count == 0) {
                        jdbc.execute("CREATE INDEX " + index.name() + " ON " + index.table() + " (" + index.columns() + ")");
                        installedIndexes.add(index);
                    }
                });
    }

    @AfterAll
    void restoreSharedSchema() {
        installedIndexes.forEach(index -> jdbc.execute("DROP INDEX " + index.name() + " ON " + index.table()));
    }

    @AfterEach
    void removeOwnFixtures() {
        if (organizationId != null) {
            jdbc.update("DELETE FROM team_notification_outbox WHERE organization_id = ?", organizationId);
            jdbc.update("""
                    DELETE FROM notification_fanout_job_messages WHERE job_id IN
                    (SELECT id FROM notification_fanout_jobs WHERE organization_id = ?)
                    """, organizationId);
            jdbc.update("DELETE FROM notification_fanout_jobs WHERE organization_id = ?", organizationId);
            jdbc.update("DELETE FROM team_org_memberships WHERE organization_id = ?", organizationId);
            jdbc.update("DELETE FROM audit_logs WHERE organization_id = ?", organizationId);
        }
        if (paymentId != null) {
            jdbc.update("DELETE FROM member_payments WHERE id = ?", paymentId);
            jdbc.update("DELETE FROM payment_items WHERE id = ?", paymentItemId);
        }
        if (userId != null) {
            jdbc.update("DELETE FROM notifications WHERE user_id = ?", userId);
            jdbc.update("DELETE FROM memberships WHERE user_id = ?", userId);
            jdbc.update("DELETE FROM users WHERE id = ?", userId);
        }
        if (teamId != null) {
            jdbc.update("DELETE FROM audit_logs WHERE team_id = ?", teamId);
            jdbc.update("DELETE FROM teams WHERE id = ?", teamId);
        }
        if (secondTeamId != null) {
            jdbc.update("DELETE FROM teams WHERE id = ?", secondTeamId);
        }
        if (organizationId != null) {
            jdbc.update("DELETE FROM organizations WHERE id = ?", organizationId);
        }
        userId = null;
        teamId = null;
        secondTeamId = null;
        organizationId = null;
        paymentId = null;
        paymentItemId = null;
    }

    @Test
    void committedSupporterLoginAtCutoffProtectsScopeAndOldLoginArchivesOnlyOnce() {
        insertSupporter();
        long generation = generation();

        setLoginWithHibernate(CUTOFF);
        LocalDateTime storedLogin = jdbc.queryForObject("SELECT last_login_at FROM users WHERE id = ?",
                (rs, row) -> rs.getObject(1, LocalDateTime.class), userId);
        assertThat(storedLogin).isEqualTo(CUTOFF_UTC);
        assertThat(worker.archive(ScopeType.TEAM, teamId, CUTOFF_INSTANT, PAYMENT_DATE))
                .isEqualTo(ScopeInactivityArchiveWorker.Outcome.INELIGIBLE);
        assertThat(generation()).isEqualTo(generation);

        setLoginWithHibernate(CUTOFF.minusSeconds(1));
        assertThat(worker.archive(ScopeType.TEAM, teamId, CUTOFF_INSTANT, PAYMENT_DATE))
                .isEqualTo(ScopeInactivityArchiveWorker.Outcome.ARCHIVED);
        assertThat(worker.archive(ScopeType.TEAM, teamId, CUTOFF_INSTANT, PAYMENT_DATE))
                .isEqualTo(ScopeInactivityArchiveWorker.Outcome.INELIGIBLE);
        assertThat(generation()).isEqualTo(generation + 1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE team_id = ? AND event_type='TEAM_ARCHIVED'"
                        + " AND JSON_UNQUOTE(JSON_EXTRACT(metadata, '$.reason')) = 'AUTO_INACTIVE'",
                Long.class, teamId)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memberships WHERE user_id=? AND scope_id=? AND left_at IS NULL",
                Long.class, userId, teamId)).isEqualTo(1L);
    }

    @Test
    void waitsForLoginRowAndUsesItsCommittedTime() throws Exception {
        insertSupporter();
        var workerThread = Executors.newSingleThreadExecutor();
        var result = new CompletableFuture<ScopeInactivityArchiveWorker.Outcome>();
        try {
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                long writerConnection = jdbc.queryForObject("SELECT CONNECTION_ID()", Long.class);
                jdbc.update("UPDATE users SET last_login_at = ? WHERE id = ?", CUTOFF_UTC.plusSeconds(1), userId);
                workerThread.submit(() -> {
                    try {
                        result.complete(worker.archive(ScopeType.TEAM, teamId, CUTOFF_INSTANT, PAYMENT_DATE));
                    } catch (RuntimeException error) {
                        result.completeExceptionally(error);
                    }
                });
                await().atMost(Duration.ofSeconds(15)).until(() -> blockedConnection("users", writerConnection) != null);
            });
            assertThat(result.get(15, TimeUnit.SECONDS)).isEqualTo(ScopeInactivityArchiveWorker.Outcome.INELIGIBLE);
            assertThat(jdbc.queryForObject("SELECT archived_at IS NULL FROM teams WHERE id=?", Boolean.class, teamId))
                    .isTrue();
        } finally {
            workerThread.shutdownNow();
            assertThat(workerThread.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void archiveHoldingLoginRowCommitsBeforeCompetingLogin() throws Exception {
        insertSupporter();
        long before = generation();
        var threads = Executors.newFixedThreadPool(2);
        var archive = new CompletableFuture<ScopeInactivityArchiveWorker.Outcome>();
        var login = new CompletableFuture<Integer>();
        try {
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                long coordinator = jdbc.queryForObject("SELECT CONNECTION_ID()", Long.class);
                jdbc.queryForObject("SELECT id FROM teams WHERE id = ? FOR UPDATE", Long.class, teamId);
                threads.submit(() -> {
                    try {
                        archive.complete(worker.archive(ScopeType.TEAM, teamId, CUTOFF_INSTANT, PAYMENT_DATE));
                    } catch (RuntimeException error) {
                        archive.completeExceptionally(error);
                    }
                });
                long ownerConnection = await().atMost(Duration.ofSeconds(15))
                        .until(() -> blockedConnection("teams", coordinator), java.util.Objects::nonNull);
                threads.submit(() -> {
                    try {
                        login.complete(jdbc.update("UPDATE users SET last_login_at = ? WHERE id = ?",
                                CUTOFF_UTC.plusSeconds(1), userId));
                    } catch (RuntimeException error) {
                        login.completeExceptionally(error);
                    }
                });
                await().atMost(Duration.ofSeconds(15)).until(() -> blockedConnection("users", ownerConnection) != null);
            });
            assertThat(archive.get(15, TimeUnit.SECONDS)).isEqualTo(ScopeInactivityArchiveWorker.Outcome.ARCHIVED);
            assertThat(login.get(15, TimeUnit.SECONDS)).isEqualTo(1);
            assertThat(generation()).isEqualTo(before + 1);
        } finally {
            threads.shutdownNow();
            assertThat(threads.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void paymentCommitsFirstAndProtectsOrganization() throws Exception {
        insertPendingPayment();
        var archive = runWriterFirst("member_payments", this::completePayment, this::archiveOrganization);
        assertThat(archive.get(15, TimeUnit.SECONDS)).isEqualTo(ScopeInactivityArchiveWorker.Outcome.INELIGIBLE);
        assertThat(organizationOpen()).isTrue();
    }

    @Test
    void archiveCommitsBeforeCompetingPayment() throws Exception {
        insertPendingPayment();
        var payment = runArchiveFirst("ORGANIZATION_ARCHIVED", "organization_id", organizationId,
                "member_payments", this::archiveOrganization, () -> {
                    new TransactionTemplate(transactions).executeWithoutResult(status -> completePayment());
                    return jdbc.queryForObject("SELECT status FROM member_payments WHERE id = ?", String.class, paymentId);
                });
        assertThat(payment.get(15, TimeUnit.SECONDS)).isEqualTo("PAID");
        assertThat(organizationOpen()).isFalse();
    }

    @Test
    void approvalCommitsFirstAndNewActiveTeamProtectsOrganizationOnRetry() throws Exception {
        long affiliationId = insertPendingAffiliation();
        var archive = runWriterFirst("organizations", () -> approve(affiliationId), this::archiveOrganization);
        assertThatThrownBy(() -> archive.get(15, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasRootCauseMessage("休止判定中に在籍または加盟が変わりました");
        assertThat(archiveOrganization()).isEqualTo(ScopeInactivityArchiveWorker.Outcome.INELIGIBLE);
        assertThat(organizationOpen()).isTrue();
        assertThat(jdbc.queryForObject("SELECT status FROM team_org_memberships WHERE id = ?", String.class, affiliationId))
                .isEqualTo("ACTIVE");
    }

    @Test
    void archiveCommitsFirstAndCompetingApprovalCannotMakeAffiliationActive() throws Exception {
        long affiliationId = insertPendingAffiliation();
        var approval = runArchiveFirst("ORGANIZATION_ARCHIVED", "organization_id", organizationId,
                "organizations", this::archiveOrganization, () -> {
                    approve(affiliationId);
                    return true;
                });
        assertThatThrownBy(() -> approval.get(15, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .cause().isInstanceOfSatisfying(BusinessException.class, failure ->
                        assertThat(failure.getErrorCode()).isIn(OrgErrorCode.ORG_003, TeamErrorCode.TEAM_070));
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM team_org_memberships WHERE id = ? AND status = 'ACTIVE'", Long.class, affiliationId))
                .isZero();
        assertThat(organizationOpen()).isFalse();
    }

    @Test
    void manualArchiveCommitsFirstAndWorkerDoesNotArchiveAgain() throws Exception {
        teamId = insertTeam();
        long before = generation();
        var archive = runWriterFirst("teams", () -> teamService.archiveTeam(teamId), this::archiveTeam);
        assertThat(archive.get(15, TimeUnit.SECONDS)).isEqualTo(ScopeInactivityArchiveWorker.Outcome.INELIGIBLE);
        assertThat(generation()).isEqualTo(before + 1);
        assertThat(teamArchiveAuditCount()).isZero();
    }

    @Test
    void workerCommitsFirstAndManualArchiveDoesNotAdvanceGenerationAgain() throws Exception {
        teamId = insertTeam();
        long before = generation();
        var manualArchive = runArchiveFirst("TEAM_ARCHIVED", "team_id", teamId,
                "teams", this::archiveTeam, () -> {
                    teamService.archiveTeam(teamId);
                    return true;
                });
        assertThatThrownBy(() -> manualArchive.get(15, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .cause().isInstanceOfSatisfying(BusinessException.class, failure ->
                        assertThat(failure.getErrorCode()).isEqualTo(TeamErrorCode.TEAM_002));
        assertThat(generation()).isEqualTo(before + 1);
        assertThat(teamArchiveAuditCount()).isEqualTo(1);
    }

    @Test
    void provisionedScopesKeepTheirInitialAdministratorInvitationGeneration() {
        teamId = insertTeam();
        insertOrganization();
        jdbc.update("UPDATE teams SET lifecycle_status = 'PROVISIONED' WHERE id = ?", teamId);
        jdbc.update("UPDATE organizations SET lifecycle_status = 'PROVISIONED' WHERE id = ?", organizationId);

        assertThat(candidates.findAfter(ScopeType.TEAM, teamId - 1, teamId, 1)).isEmpty();
        assertThat(candidates.findAfter(ScopeType.ORGANIZATION, organizationId - 1, organizationId, 1)).isEmpty();
        assertThat(archiveTeam()).isEqualTo(ScopeInactivityArchiveWorker.Outcome.INELIGIBLE);
        assertThat(archiveOrganization()).isEqualTo(ScopeInactivityArchiveWorker.Outcome.INELIGIBLE);
        assertThat(generation()).isZero();
        assertThat(jdbc.queryForObject("SELECT closure_generation FROM organizations WHERE id = ?",
                Long.class, organizationId)).isZero();
    }

    @Test
    void keysetContinuesAfterPriorScopeBecomesIneligible() {
        teamId = insertTeam();
        secondTeamId = insertTeam();
        long upperBound = candidates.upperBound(ScopeType.TEAM);
        assertThat(candidates.findAfter(ScopeType.TEAM, teamId - 1, upperBound, 1)).containsExactly(teamId);

        jdbc.update("UPDATE teams SET archived_at = NOW() WHERE id = ?", teamId);

        assertThat(candidates.findAfter(ScopeType.TEAM, teamId, upperBound, 1)).containsExactly(secondTeamId);
    }

    @Test
    void auditFailureRollsBackScopeAndGenerationAndRetryArchives() {
        teamId = insertTeam();
        long before = generation();
        String trigger = "archive_audit_trial_" + teamId;
        jdbc.execute("CREATE TRIGGER " + trigger + " BEFORE INSERT ON audit_logs FOR EACH ROW "
                + "BEGIN IF NEW.team_id = " + teamId + " AND NEW.event_type = 'TEAM_ARCHIVED' THEN "
                + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = '監査の試練'; END IF; END");
        try {
            assertThatThrownBy(() -> worker.archive(ScopeType.TEAM, teamId, CUTOFF_INSTANT, PAYMENT_DATE))
                    .hasRootCauseMessage("監査の試練");
            assertThat(generation()).isEqualTo(before);
            assertThat(jdbc.queryForObject("SELECT archived_at IS NULL FROM teams WHERE id=?", Boolean.class, teamId))
                    .isTrue();
        } finally {
            jdbc.execute("DROP TRIGGER " + trigger);
        }
        assertThat(worker.archive(ScopeType.TEAM, teamId, CUTOFF_INSTANT, PAYMENT_DATE))
                .isEqualTo(ScopeInactivityArchiveWorker.Outcome.ARCHIVED);
        assertThat(generation()).isEqualTo(before + 1);
    }

    private void insertSupporter() {
        teamId = insertTeam();
        insertUser();
        new TransactionTemplate(transactions).executeWithoutResult(status ->
                MembershipTestHelper.insertMembership(entityManager, userId, ScopeType.TEAM, teamId,
                        RoleKind.SUPPORTER));
    }

    private void insertUser() {
        userId = users.saveAndFlush(UserEntity.builder().email(UUID.randomUUID() + "@example.test")
                .lastName("合成").firstName("試練").displayName("合成試練")
                .status(UserEntity.UserStatus.ACTIVE).locale("ja").timezone("Asia/Tokyo")
                .isSearchable(false).build()).getId();
    }

    private Long insertTeam() {
        return new TransactionTemplate(transactions).execute(status -> {
            String slug = "archive-" + UUID.randomUUID().toString().substring(0, 20);
            return TeamOrgFixtureHelper.insertTeam(entityManager, slug, slug);
        });
    }

    private void insertOrganization() {
        organizationId = new TransactionTemplate(transactions).execute(status -> {
            String slug = "archive-" + UUID.randomUUID().toString().substring(0, 20);
            return TeamOrgFixtureHelper.insertOrganization(entityManager, slug, slug);
        });
    }

    private void insertPendingPayment() {
        insertOrganization();
        insertUser();
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            var item = PaymentItemEntity.builder()
                    .organizationId(organizationId).name("休止試練").type(PaymentItemType.MONTHLY_FEE)
                    .amount(new BigDecimal("100.00")).currency("JPY").build();
            entityManager.persist(item);
            paymentItemId = item.getId();
            var payment = MemberPaymentEntity.builder().userId(userId).paymentItemId(paymentItemId)
                    .amountPaid(new BigDecimal("100.00")).paymentMethod(PaymentMethod.STRIPE)
                    .status(PaymentStatus.PENDING).validFrom(PAYMENT_DATE.minusMonths(1))
                    .validUntil(PAYMENT_DATE).build();
            entityManager.persist(payment);
            paymentId = payment.getId();
        });
    }

    private void completePayment() {
        var payment = entityManager.find(MemberPaymentEntity.class, paymentId);
        payment.markAsPaid("pi_archive_" + UUID.randomUUID(), payment.getAmountPaid(),
                PAYMENT_DATE.minusMonths(1), PAYMENT_DATE, null);
        entityManager.flush();
    }

    private long insertPendingAffiliation() {
        insertOrganization();
        insertSupporter();
        setLoginWithHibernate(CUTOFF);
        jdbc.update("""
                INSERT INTO team_org_memberships
                    (team_id, organization_id, status, direction, invited_at, created_at, invited_by)
                VALUES (?, ?, 'PENDING', 'TEAM_APPLY', UTC_TIMESTAMP(), UTC_TIMESTAMP(), ?)
                """, teamId, organizationId, userId);
        return jdbc.queryForObject("SELECT id FROM team_org_memberships WHERE team_id = ? AND organization_id = ?",
                Long.class, teamId, organizationId);
    }

    private void approve(long affiliationId) {
        affiliations.approve(organizationId, teamId, affiliationId, userId, false, null);
    }

    private ScopeInactivityArchiveWorker.Outcome archiveOrganization() {
        return worker.archive(ScopeType.ORGANIZATION, organizationId, CUTOFF_INSTANT, PAYMENT_DATE);
    }

    private ScopeInactivityArchiveWorker.Outcome archiveTeam() {
        return worker.archive(ScopeType.TEAM, teamId, CUTOFF_INSTANT, PAYMENT_DATE);
    }

    private boolean organizationOpen() {
        return jdbc.queryForObject("SELECT archived_at IS NULL FROM organizations WHERE id = ?",
                Boolean.class, organizationId);
    }

    private long teamArchiveAuditCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE event_type = 'TEAM_ARCHIVED' AND team_id = ?",
                Long.class, teamId);
    }

    private <T> CompletableFuture<T> runWriterFirst(String table, Runnable write, Supplier<T> competitor)
            throws InterruptedException {
        var threads = Executors.newSingleThreadExecutor();
        var result = new CompletableFuture<T>();
        try {
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                long writer = jdbc.queryForObject("SELECT CONNECTION_ID()", Long.class);
                write.run();
                threads.submit(() -> complete(result, competitor));
                waitForBlockedConnection(table, writer);
            });
            return result;
        } finally {
            threads.shutdown();
            assertThat(threads.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
        }
    }

    /** Ensures the worker holds all decision locks before the second transaction starts. */
    private <T> CompletableFuture<T> runArchiveFirst(String auditEvent, String scopeColumn, long scopeId,
            String table, Supplier<ScopeInactivityArchiveWorker.Outcome> archive, Supplier<T> competitor)
            throws Exception {
        secondTeamId = insertTeam();
        String trigger = "archive_order_trial_" + secondTeamId;
        jdbc.execute("CREATE TRIGGER " + trigger + " BEFORE INSERT ON audit_logs FOR EACH ROW "
                + "BEGIN DECLARE locked_id BIGINT; "
                + "IF NEW." + scopeColumn + " = " + scopeId + " AND NEW.event_type = '" + auditEvent + "' THEN "
                + "SELECT id INTO locked_id FROM teams WHERE id = " + secondTeamId + " FOR SHARE; END IF; END");
        var threads = Executors.newFixedThreadPool(2);
        var archived = new CompletableFuture<ScopeInactivityArchiveWorker.Outcome>();
        var result = new CompletableFuture<T>();
        try {
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                long coordinator = jdbc.queryForObject("SELECT CONNECTION_ID()", Long.class);
                jdbc.queryForObject("SELECT id FROM teams WHERE id = ? FOR UPDATE", Long.class, secondTeamId);
                threads.submit(() -> complete(archived, archive));
                long owner = waitForBlockedConnection("teams", coordinator);
                threads.submit(() -> complete(result, competitor));
                waitForBlockedConnection(table, owner);
            });
            assertThat(archived.get(15, TimeUnit.SECONDS)).isEqualTo(ScopeInactivityArchiveWorker.Outcome.ARCHIVED);
            return result;
        } finally {
            threads.shutdown();
            try {
                assertThat(threads.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
            } finally {
                jdbc.execute("DROP TRIGGER " + trigger);
            }
        }
    }

    private <T> void complete(CompletableFuture<T> result, Supplier<T> operation) {
        try {
            result.complete(operation.get());
        } catch (RuntimeException error) {
            result.completeExceptionally(error);
        }
    }

    private long waitForBlockedConnection(String table, long blocker) {
        return await().atMost(Duration.ofSeconds(15))
                .until(() -> blockedConnection(table, blocker), java.util.Objects::nonNull);
    }

    private void setLoginWithHibernate(LocalDateTime login) {
        new TransactionTemplate(transactions).executeWithoutResult(status ->
                ReflectionTestUtils.setField(entityManager.find(UserEntity.class, userId), "lastLoginAt", login));
    }

    private long generation() {
        return jdbc.queryForObject("SELECT closure_generation FROM teams WHERE id = ?", Long.class, teamId);
    }

    private Long blockedConnection(String table, long blockingConnection) {
        return jdbc.queryForObject("""
                SELECT MIN(r.PROCESSLIST_ID)
                FROM performance_schema.data_lock_waits w
                JOIN performance_schema.data_locks l ON l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID
                JOIN performance_schema.threads r ON r.THREAD_ID = w.REQUESTING_THREAD_ID
                JOIN performance_schema.threads b ON b.THREAD_ID = w.BLOCKING_THREAD_ID
                WHERE l.OBJECT_SCHEMA = DATABASE() AND l.OBJECT_NAME = ? AND b.PROCESSLIST_ID = ?
                """, Long.class, table, blockingConnection);
    }

    private record FixtureIndex(String table, String name, String columns) {
    }
}
