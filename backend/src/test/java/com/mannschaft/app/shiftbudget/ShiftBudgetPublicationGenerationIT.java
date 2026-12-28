package com.mannschaft.app.shiftbudget;

import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.shift.ShiftArchivePolicy;
import com.mannschaft.app.shift.api.ShiftBudgetPublicationRequestedEvent;
import com.mannschaft.app.shift.event.ShiftArchivedEvent;
import com.mannschaft.app.shift.event.ShiftScheduleClosedEvent;
import com.mannschaft.app.shift.event.ShiftScheduleCloseReason;
import com.mannschaft.app.shift.repository.ShiftHourlyRateRepository;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.shift.service.ShiftPublicationBudgetContext;
import com.mannschaft.app.shift.service.ShiftPublicationBudgetContextPort;
import com.mannschaft.app.shift.service.ShiftScheduleService;
import com.mannschaft.app.shift.service.ShiftSlotService;
import com.mannschaft.app.shiftbudget.batch.ShiftBudgetConsumptionReconcileBatchService;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetConsumptionEntity;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService;
import com.mannschaft.app.shiftbudget.listener.ShiftBudgetConsumptionCancelListener;
import com.mannschaft.app.shiftbudget.listener.ShiftBudgetPublicationListener;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.LockDataPageResidency;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIf;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.Advisor;
import org.springframework.aop.framework.Advised;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.task.TaskExecutor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;

/**
 * CMP-261021-0718: 実公開イベントの逆順配送と、同じ割当の取消履歴保全を検査する。
 *
 * <p>テスト全体をTransactionalで包まず、fixtureと公開状態遷移を実際にcommitする。
 * 実listenerの一時advisorは配送の開始・完了を観測し、最初のcloseだけDB操作より前で待たせる。
 * 戻り値・SQL結果・業務処理は置換せず、proceedで実Beanと実MySQLを通す。</p>
 * <p>AからBへ割当を変更するため、旧CANCELLEDの一意制約衝突が新消化を偶然保護する
 * 偽の緑を避ける。Bの記録を確認してからcloseを解放し、実配送完了後に状態と実額を検査する。
 * コンパイル・起動・fixture・同期点の失敗は業務assertionのredとは区別する。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("0718 公開世代・取消履歴の受け入れ試練（実DB）")
class ShiftBudgetPublicationGenerationIT extends AbstractMySqlIntegrationTest {
    @Autowired private ShiftBudgetProperties shiftBudgetProperties;
    private static final BigDecimal FIRST_RATE = new BigDecimal("1250.00");
    private static final BigDecimal SECOND_RATE = new BigDecimal("2000.00");
    private static final BigDecimal FIRST_AMOUNT = new BigDecimal("10000.00");
    private static final BigDecimal SECOND_AMOUNT = new BigDecimal("16000.00");
    private static final Duration LIMIT = Duration.ofSeconds(30);
    private static final String PUBLICATION_LISTENER = "shiftbudget-publication-request";
    private static final String OWNED_DELIVERY = """
            p.listener_id = ? AND JSON_UNQUOTE(JSON_EXTRACT(p.serialized_event, '$.scheduleId')) = ?
            """;

    @Autowired private TransactionTemplate transactionTemplate;
    @Autowired private ApplicationContext applicationContext;
    @Autowired private com.mannschaft.app.common.DomainEventPublisher eventPublisher;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private DataSource dataSource;
    @Autowired private UserRepository users;
    @Autowired private ShiftScheduleRepository schedules;
    @Autowired private ShiftSlotRepository slots;
    @Autowired private ShiftHourlyRateRepository rates;
    @Autowired private ShiftBudgetAllocationRepository allocations;
    @Autowired private ShiftScheduleService scheduleService;
    @Autowired private ShiftPublicationBudgetContextPort publicationBudgetContextPort;
    @Autowired private ShiftSlotService slotService;
    @Autowired private ShiftBudgetConsumptionReconcileBatchService reconcileBatch;
    @Autowired @Qualifier("event-pool") private ThreadPoolTaskExecutor eventExecutor;
    @Autowired @Qualifier("module-event-pool") private ThreadPoolTaskExecutor moduleEventExecutor;
    @PersistenceContext private EntityManager em;

    @Autowired private ShiftBudgetPublicationListener publicationListener;
    @Autowired private ShiftBudgetConsumptionCancelListener cancelListener;
/**
     * 消化サービスは記録・取消の TX を {@code TransactionTemplate} で持ち {@code @Transactional} を付けないため、本来は
     * Spring AOP proxy にならない（CMP-260909-2152 α の統合）。試験では共通 customizer {@code ObservableBeanProxies} が
     * 委譲だけの proxy で包む（構成キーを増やさない）ので、他の実 Bean と同じく advisor を一時追加して観測する。
     */
    @Autowired private ShiftBudgetConsumptionService consumptionService;
    private final AtomicInteger recordInvocations = new AtomicInteger();
    private final List<Runnable> removeObservers = new ArrayList<>();

    private final BlockingQueue<ShiftBudgetPublicationRequestedEvent> completedPublications = new LinkedBlockingQueue<>();
    private final BlockingQueue<ShiftScheduleClosedEvent> enteredCloses = new LinkedBlockingQueue<>();
    private final BlockingQueue<ShiftScheduleClosedEvent> completedCloses = new LinkedBlockingQueue<>();
    private final BlockingQueue<ShiftArchivedEvent> completedArchives = new LinkedBlockingQueue<>();
    private final AtomicBoolean holdNextClose = new AtomicBoolean();
    private final AtomicBoolean holdNextPublication = new AtomicBoolean();
    private final BlockingQueue<ShiftBudgetPublicationRequestedEvent> enteredPublications = new LinkedBlockingQueue<>();
    private final CountDownLatch releasePublication = new CountDownLatch(1);
    private final AtomicBoolean holdNextBatchCancellation = new AtomicBoolean();
    private final CountDownLatch batchCandidateSelected = new CountDownLatch(1);
    private final CountDownLatch releaseBatchCancellation = new CountDownLatch(1);
    private final AtomicLong batchGeneration = new AtomicLong(-1L);
    private final CountDownLatch releaseClose = new CountDownLatch(1);
    private final AtomicReference<Throwable> deliveryFailure = new AtomicReference<>();
    private final AtomicReference<String> closeThread = new AtomicReference<>();
    private final AtomicBoolean holdNextDeletedClose = new AtomicBoolean();
    private final CountDownLatch releaseDeletedClose = new CountDownLatch(1);

    private Long organizationId;
    private Long teamId;
    private Long firstUserId;
    private Long secondUserId;
    private Long scheduleId;
    private Long slotId;
    private Long allocationId;

    @BeforeEach
    void setUp() {
        assertThat(shiftBudgetProperties.isEnabled())
                .as("シフト予算機能は test プロファイルで有効")
                .isTrue();
        // 待機中のcloseとは別の実workerで再公開が進む構成を前提として検査する。
        assertThat(eventExecutor.getCorePoolSize()).as("実event-poolの並行worker数").isGreaterThanOrEqualTo(2);
        assertThat(applicationContext.getBean(TaskExecutor.class)).as("無指定Asyncも同じ実event-poolを使う前提")
                .isSameAs(eventExecutor);
        assertThat(moduleEventExecutor).as("確実配信はcloseと別の実executor").isNotSameAs(eventExecutor);
        installPublicationSchema();
        String nonce = UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        transactionTemplate.executeWithoutResult(tx -> {
            organizationId = TeamOrgFixtureHelper.insertOrganization(em, "0718組織", "o-" + nonce);
            teamId = TeamOrgFixtureHelper.insertTeam(em, "0718チーム", "t-" + nonce);
            TeamOrgFixtureHelper.insertTeamOrgMembership(em, teamId, organizationId, "ACTIVE",
                    LocalDateTime.of(2026, 6, 1, 0, 0));
            firstUserId = users.save(ShiftBudgetPublicationGenerationTestFixture.user(nonce, "A")).getId();
            secondUserId = users.save(ShiftBudgetPublicationGenerationTestFixture.user(nonce, "B")).getId();
            MembershipTestHelper.insertMembership(em, firstUserId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, secondUserId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, firstUserId, "ADMIN", teamId, null);
            scheduleId = schedules.save(ShiftBudgetPublicationGenerationTestFixture.schedule(teamId, firstUserId)).getId();
            slotId = slots.save(ShiftBudgetPublicationGenerationTestFixture.slot(scheduleId, firstUserId)).getId();
            allocationId = allocations.save(ShiftBudgetPublicationGenerationTestFixture
                    .allocation(organizationId, teamId, firstUserId)).getId();
            rates.save(ShiftBudgetPublicationGenerationTestFixture.rate(teamId, firstUserId, FIRST_RATE));
            rates.save(ShiftBudgetPublicationGenerationTestFixture.rate(teamId, secondUserId, SECOND_RATE));
        });
        observeRealDeliveries();
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                firstUserId.toString(), null, List.of()));
    }

    private void installPublicationSchema() {
        int reservationConstraint = jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.table_constraints
                 WHERE constraint_schema = DATABASE() AND table_name = 'shift_publication_reservations'
                   AND constraint_name = 'uq_shift_publication_reservations_active_schedule_id'
                """, Integer.class);
        if (reservationConstraint == 0) {
            if (tableExists("shift_publication_reservations")) {
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM shift_publication_reservations", Long.class)).isZero();
                jdbc.execute("DROP TABLE shift_publication_reservations");
            }
            apply("db/migration/V290.20261208044200__create_shift_publication_reservations.sql");
        }
        if (!tableExists("shift_budget_publication_audit_receipts")) {
            apply("db/migration/V291.20261208040000__create_shift_budget_publication_audit_receipts.sql");
        }
    }

    private boolean tableExists(String table) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = ?
                """, Integer.class, table) != 0;
    }

    private void apply(String migration) {
        new ResourceDatabasePopulator(new ClassPathResource(migration)).execute(dataSource);
    }

    /** 実proxyの内側に一時advisorを追加し、実処理と非同期配送を維持する。 */
    private void observeRealDeliveries() {
        addObserver(consumptionService, invocation -> {
            String method = invocation.getMethod().getName();
            Object[] args = invocation.getArguments();
            if (method.equals("recordReservedSlotInCurrentTransaction") && scheduleId.equals(args[1])) {
                recordInvocations.incrementAndGet();
            } else if (method.equals("cancelOrphansForShift") && args.length == 2 && scheduleId.equals(args[0])
                    && holdNextBatchCancellation.compareAndSet(true, false)) {
                // 孤児整合バッチの取消入口（CMP-260909-2152 r18 P2-1 で cancelAllForShift から切替）。候補 SELECT の後・
                // 取消 TX（親の FOR UPDATE と取消 SQL）の前で止め、候補選択時の公開世代を上限として渡していることを観測する
                batchGeneration.set((Long) args[1]);
                batchCandidateSelected.countDown();
                assertThat(releaseBatchCancellation.await(LIMIT.toSeconds(), TimeUnit.SECONDS))
                        .as("候補選択済み・DB取消前のbatch解放待ち").isTrue();
            }
            return invocation.proceed();
        });
        addObserver(publicationListener, invocation -> {
            if (!invocation.getMethod().getName().equals("receive")) {
                return invocation.proceed();
            }
            var event = (ShiftBudgetPublicationRequestedEvent) invocation.getArguments()[0];
            if (!scheduleId.equals(event.scheduleId())) return invocation.proceed();
            try {
                assertThat(Thread.currentThread().getName()).startsWith("module-event-");
                enteredPublications.add(event);
                if (holdNextPublication.compareAndSet(true, false)) {
                    assertThat(releasePublication.await(LIMIT.toSeconds(), TimeUnit.SECONDS))
                            .as("DB操作前で保留した旧publishの有限解放待ち").isTrue();
                }
                return invocation.proceed();
            } catch (Throwable failure) {
                deliveryFailure.compareAndSet(null, failure);
                throw failure;
            } finally {
                completedPublications.add(event);
            }
        });
        addObserver(cancelListener, invocation -> {
            String method = invocation.getMethod().getName();
            if (method.equals("onShiftScheduleClosed")) {
                ShiftScheduleClosedEvent event = (ShiftScheduleClosedEvent) invocation.getArguments()[0];
                if (!scheduleId.equals(event.getScheduleId())) return invocation.proceed();
                try {
                    closeThread.set(Thread.currentThread().getName());
                    enteredCloses.add(event);
                    if (holdNextClose.compareAndSet(true, false)) {
                        assertThat(releaseClose.await(LIMIT.toSeconds(), TimeUnit.SECONDS))
                                .as("DB操作前で保留した旧closeの有限解放待ち").isTrue();
                    }
                    if (event.getReason() == ShiftScheduleCloseReason.DELETED
                            && holdNextDeletedClose.compareAndSet(true, false)) {
                        assertThat(releaseDeletedClose.await(LIMIT.toSeconds(), TimeUnit.SECONDS))
                                .as("DB操作前で保留した削除closeの有限解放待ち").isTrue();
                    }
                    return invocation.proceed();
                } catch (Throwable failure) {
                    deliveryFailure.compareAndSet(null, failure);
                    throw failure;
                } finally {
                    completedCloses.add(event);
                }
            }
            if (method.equals("onShiftArchived")) {
                ShiftArchivedEvent event = (ShiftArchivedEvent) invocation.getArguments()[0];
                if (!scheduleId.equals(event.getScheduleId())) return invocation.proceed();
                try {
                    return invocation.proceed();
                } finally {
                    completedArchives.add(event);
                }
            }
            return invocation.proceed();
        });
    }

    private void addObserver(Object bean, MethodInterceptor interceptor) {
        assertThat(bean).as("実Spring AOP proxy").isInstanceOf(Advised.class);
        Advised proxy = (Advised) bean;
        Advisor advisor = new DefaultPointcutAdvisor(interceptor);
        proxy.addAdvisor(advisor);
        removeObservers.add(() -> assertThat(proxy.removeAdvisor(advisor)).isTrue());
    }

    @AfterEach
    void cleanup() {
        releaseClose.countDown();
        releaseDeletedClose.countDown();
        releasePublication.countDown();
        releaseBatchCancellation.countDown();
        try {
            awaitEventsFinished();
        } finally {
            removeObservers.forEach(Runnable::run);
            removeObservers.clear();
        }
        SecurityContextHolder.clearContext();
        // 自分で採番したスケジュール・組織・チーム・利用者に属する行だけを撤去する。
        if (scheduleId == null) return;
        jdbc.update("DELETE a FROM event_publication_attempts a JOIN event_publication p "
                + "ON p.id = a.publication_id WHERE " + OWNED_DELIVERY, PUBLICATION_LISTENER, scheduleId.toString());
        jdbc.update("DELETE p FROM event_publication p WHERE " + OWNED_DELIVERY,
                PUBLICATION_LISTENER, scheduleId.toString());
        jdbc.update("DELETE FROM shift_budget_publication_audit_receipts WHERE shift_schedule_id = ?", scheduleId);
        jdbc.update("DELETE FROM shift_budget_publication_operations WHERE shift_schedule_id = ?", scheduleId);
        jdbc.update("DELETE FROM shift_budget_publication_executions WHERE shift_schedule_id = ?", scheduleId);
        jdbc.update("DELETE FROM shift_publication_reservations WHERE shift_schedule_id = ?", scheduleId);
        jdbc.update("DELETE FROM notification_fanout_job_messages WHERE job_id IN "
                + "(SELECT id FROM notification_fanout_jobs WHERE scope_type = 'TEAM' AND scope_ref = ?)", teamId.toString());
        jdbc.update("DELETE FROM notification_fanout_jobs WHERE scope_type = 'TEAM' AND scope_ref = ?", teamId.toString());
        jdbc.update("DELETE FROM todos WHERE linked_schedule_id = ?", scheduleId);
        jdbc.update("DELETE FROM audit_logs WHERE team_id = ? OR organization_id = ?", teamId, organizationId);
        jdbc.update("DELETE FROM shift_budget_failed_events WHERE organization_id = ?", organizationId);
        jdbc.update("DELETE FROM shift_budget_consumptions WHERE shift_id = ?", scheduleId);
        jdbc.update("DELETE FROM shift_budget_allocations WHERE id = ?", allocationId);
        jdbc.update("DELETE FROM shift_hourly_rates WHERE team_id = ?", teamId);
        jdbc.update("DELETE FROM shift_slots WHERE schedule_id = ?", scheduleId);
        jdbc.update("DELETE FROM shift_schedules WHERE id = ?", scheduleId);
        jdbc.update("DELETE FROM memberships WHERE scope_type = 'TEAM' AND scope_id = ?", teamId);
        jdbc.update("DELETE FROM user_roles WHERE team_id = ?", teamId);
        jdbc.update("DELETE FROM team_org_memberships WHERE team_id = ?", teamId);
        jdbc.update("DELETE FROM scope_lifecycle_locks WHERE scope_kind = 'TEAM' AND scope_id = ?", teamId);
        jdbc.update("DELETE FROM teams WHERE id = ?", teamId);
        jdbc.update("DELETE FROM organizations WHERE id = ?", organizationId);
        jdbc.update("DELETE FROM users WHERE id IN (?, ?)", firstUserId, secondUserId);
    }

    @Test
    @Timeout(120)
    @DisplayName("AC02/05 旧closeを再公開後に配送しても、新しい担当BのPLANNEDと16000円を維持する")
    void 担当変更して再公開した後の旧取消は新消化を取り消さない() throws Exception {
        publishAndAwait();
        assertThat(consumedAmount()).isEqualByComparingTo(FIRST_AMOUNT);
        assertThat(plannedCount(firstUserId)).isEqualTo(1);

        holdNextClose.set(true);
        historicalClose();
        ShiftScheduleClosedEvent held = required(enteredCloses, "旧closeが実listenerへ到達");
        assertThat(closeThread.get()).startsWith("event-");
        assertThat(completedCloses).isEmpty();

        transactionTemplate.executeWithoutResult(tx -> slots.findById(slotId).orElseThrow()
                .updateAssignedUserIds("[" + secondUserId + "]"));
        publishAndAwait();
        assertThat(secondUserId).isNotEqualTo(firstUserId);
        assertThat(plannedCount(secondUserId)).as("旧slot/userとは異なる新Bの実PLANNED").isEqualTo(1);
        assertThat(plannedAmount(secondUserId)).as("旧close解放より先に新Bの実額が記録済み").isEqualByComparingTo(SECOND_AMOUNT);
        assertThat(cancelledCount(secondUserId)).as("既存CANCELLEDとの衝突による偶然の保護を除く").isZero();
        assertThat(cancelledCount(firstUserId)).as("旧close解放前に再公開の掃除だけで旧Aが取消済み").isEqualTo(1);
        assertThat(plannedCount(firstUserId)).as("取り外した旧担当AのPLANNEDを掃除").isZero();
        assertThat(consumedAmount()).as("旧close解放前もBだけの16000円").isEqualByComparingTo(SECOND_AMOUNT);

        releaseClose.countDown();
        assertThat(required(completedCloses, "保留した旧closeの実処理完了")).isSameAs(held);
        assertThat(deliveryFailure.get()).as("配送同期点の失敗は業務redと区別する").isNull();
        awaitEventsFinished();

        assertAll(
                () -> assertThat(plannedCount(secondUserId)).as("旧close配送後も新BがPLANNED").isEqualTo(1),
                () -> assertThat(consumedAmount()).as("旧close配送後も新Bの16000円を維持").isEqualByComparingTo(SECOND_AMOUNT),
                () -> assertThat(cancelledCount(firstUserId)).as("旧Aの消化は収束済み").isEqualTo(1));
    }

    @Test
    @Timeout(120)
    @DisplayName("AC06 同じslot/userの公開と取消を2周しても、取消履歴2件・PLANNED0件・実額0円になる")
    void 同じ担当の公開取消を繰り返しても取消履歴を全件保全する() throws Exception {
        publishAndAwait();
        closeAndAwait();
        assertThat(plannedCount(firstUserId)).as("1周目の取消が実際に完了").isZero();
        assertThat(cancelledCount(firstUserId)).isEqualTo(1);
        assertThat(consumedAmount()).isEqualByComparingTo(BigDecimal.ZERO);

        publishAndAwait();
        assertThat(plannedCount(firstUserId)).as("同じslot/userの2周目が記録済み").isEqualTo(1);
        assertThat(consumedAmount()).isEqualByComparingTo(FIRST_AMOUNT);
        closeAndAwait();

        assertAll(
                () -> assertThat(plannedCount(firstUserId)).as("2周目の取消後にPLANNEDを残さない").isZero(),
                () -> assertThat(consumedAmount()).as("2周目も実消化額を0円へ戻す").isEqualByComparingTo(BigDecimal.ZERO),
                () -> assertThat(cancelledCount(firstUserId)).as("同一slot/userの取消履歴を2件保持").isEqualTo(2));
    }

    @Test
    @Timeout(120)
    @DisplayName("AC03 公開取消後に遅延publishを配送しても消化と成功監査を作らない")
    void 公開取消後の旧公開は記録しない() throws Exception {
        stalePublicationAfter("ADJUSTING");
    }

    @Test
    @Timeout(120)
    @DisplayName("AC03 アーカイブ後に遅延publishを配送しても消化を作らない")
    void アーカイブ後の旧公開は記録しない() throws Exception {
        stalePublicationAfter("ARCHIVED");
    }

    @Test
    @Timeout(120)
    @DisplayName("AC03 論理削除後に遅延publishを配送しても消化を作らない")
    void 論理削除後の旧公開は記録しない() throws Exception {
        stalePublicationAfter("DELETE");
    }

    private void stalePublicationAfter(String status) throws Exception {
        holdNextPublication.set(true);
        scheduleService.transitionStatus(scheduleId, "PUBLISHED", firstUserId, publicationBudgetContext(), teamId, 0L);
        ShiftBudgetPublicationRequestedEvent held = required(enteredPublications, "旧publishの実配送入口");
        assertThat(held.publicationGenerationId()).isEqualTo(1L);
        if ("DELETE".equals(status)) {
            scheduleService.deleteSchedule(scheduleId, firstUserId, teamId, 0L);
        } else if ("ADJUSTING".equals(status)) {
            historicalClose();
        } else {
            scheduleService.transitionStatus(scheduleId, status, firstUserId, teamId, 0L);
        }
        if ("ARCHIVED".equals(status)) {
            assertThat(required(completedArchives, "失効archiveの実処理完了").getPublicationGeneration())
                    .isEqualTo(held.publicationGenerationId());
        } else {
            assertThat(required(completedCloses, "失効closeの実処理完了").getPublicationGeneration())
                    .isEqualTo(held.publicationGenerationId());
        }
        releasePublication.countDown();
        assertThat(required(completedPublications, "失効後の旧publish完了")).isEqualTo(held);
        awaitEventsFinished();
        assertThat(deliveryFailure.get()).isNull();
        assertAll(
                () -> assertThat(plannedCount(firstUserId)).isZero(),
                () -> assertThat(consumedAmount()).isEqualByComparingTo(BigDecimal.ZERO),
                () -> assertThat(recordedAuditCount()).as("不受理を記録成功として監査しない").isZero());
    }

    @Test
    @Timeout(120)
    @DisplayName("AC04/14 同世代publish再配送は履歴・実額・成功監査を増やさない")
    void 同じ公開の再配送は記録成功を増やさない() throws Exception {
        ShiftBudgetPublicationRequestedEvent original = publishAndAwait();
        awaitEventsFinished();
        await().atMost(LIMIT).untilAsserted(() -> assertThat(recordedAuditCount()).isEqualTo(1));
        int audits = recordedAuditCount();
        transactionTemplate.executeWithoutResult(tx -> eventPublisher.publish(original));
        assertThat(required(completedPublications, "同世代の再配送完了")).isEqualTo(original);
        awaitEventsFinished();
        assertAll(
                () -> assertThat(plannedCount(firstUserId)).isEqualTo(1),
                () -> assertThat(cancelledCount(firstUserId)).isZero(),
                () -> assertThat(consumedAmount()).isEqualByComparingTo(FIRST_AMOUNT),
                () -> assertThat(recordedAuditCount()).isEqualTo(audits));
    }

    @Test
    @Timeout(120)
    @DisplayName("AC04 新世代公開後の旧publishは新担当の記録と実額を維持する")
    void 新世代公開後の旧公開は何も記録しない() throws Exception {
        ShiftBudgetPublicationRequestedEvent oldPublication = publishAndAwait();
        closeAndAwait();
        transactionTemplate.executeWithoutResult(tx -> slots.findById(slotId).orElseThrow()
                .updateAssignedUserIds("[" + secondUserId + "]"));
        ShiftBudgetPublicationRequestedEvent current = publishAndAwait();
        assertThat(current.publicationGenerationId()).isEqualTo(oldPublication.publicationGenerationId() + 1);
        awaitEventsFinished();
        await().atMost(LIMIT).untilAsserted(() -> assertThat(recordedAuditCount()).isEqualTo(2));
        int audits = recordedAuditCount();
        transactionTemplate.executeWithoutResult(tx -> eventPublisher.publish(oldPublication));
        assertThat(required(completedPublications, "旧世代の再配送完了")).isEqualTo(oldPublication);
        awaitEventsFinished();
        assertAll(
                () -> assertThat(plannedCount(firstUserId)).isZero(),
                () -> assertThat(plannedCount(secondUserId)).isEqualTo(1),
                () -> assertThat(consumedAmount()).isEqualByComparingTo(SECOND_AMOUNT),
                () -> assertThat(recordedAuditCount()).isEqualTo(audits));
    }

    @Test
    @Timeout(120)
    @DisplayName("AC05 削除した旧slotのPLANNEDも再公開時に掃除し、新slotだけの実額にする")
    void 削除済み旧枠の消化を再公開で回収する() throws Exception {
        publishAndAwait();
        holdNextClose.set(true);
        historicalClose();
        ShiftScheduleClosedEvent held = required(enteredCloses, "旧closeを保留");
        Long oldSlotId = slotId;
        slotService.deleteSlot(oldSlotId, teamId, 0L);
        transactionTemplate.executeWithoutResult(tx -> slotId = slots.save(
                ShiftBudgetPublicationGenerationTestFixture.slot(scheduleId, secondUserId)).getId());
        publishAndAwait();
        assertAll(
                () -> assertThat(jdbc.queryForObject("SELECT status FROM shift_budget_consumptions "
                        + "WHERE shift_id = ? AND slot_id = ?", String.class, scheduleId, oldSlotId))
                        .as("旧closeを解放する前に、削除済みslotの旧消化を回収").isEqualTo("CANCELLED"),
                () -> assertThat(plannedCount(secondUserId)).isEqualTo(1),
                () -> assertThat(consumedAmount()).isEqualByComparingTo(SECOND_AMOUNT));
        releaseClose.countDown();
        assertThat(required(completedCloses, "旧close完了")).isSameAs(held);
        awaitEventsFinished();
        assertThat(consumedAmount()).isEqualByComparingTo(SECOND_AMOUNT);
    }

    @Test
    @Timeout(120)
    @DisplayName("AC05/14 旧世代掃除の実DB減算失敗時、新しい単一記録を開始しない")
    void 旧消化掃除が失敗したら新消化を開始しない() throws Exception {
        publishAndAwait();
        assertThat(recordInvocations.get()).as("初回の実recordを観測済み").isEqualTo(1);
        holdNextClose.set(true);
        historicalClose();
        ShiftScheduleClosedEvent held = required(enteredCloses, "旧closeを保留");
        transactionTemplate.executeWithoutResult(tx -> slots.findById(slotId).orElseThrow()
                .updateAssignedUserIds("[" + secondUserId + "]"));
        String trigger = "cmp0718_cleanup_" + allocationId;
        jdbc.execute("CREATE TRIGGER " + trigger + " BEFORE UPDATE ON shift_budget_allocations FOR EACH ROW "
                + "BEGIN IF OLD.id = " + allocationId + " AND NEW.consumed_amount < OLD.consumed_amount "
                + "THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = '0718 cleanup rejected'; END IF; END");
        try {
            scheduleService.transitionStatus(scheduleId, "PUBLISHED", firstUserId, publicationBudgetContext(), teamId, 0L);
            var failed = required(completedPublications, "DB掃除失敗後の公開購読");
            assertThat(deliveryFailure.getAndSet(null)).hasStackTraceContaining("0718 cleanup rejected");
            await().atMost(LIMIT).untilAsserted(() -> assertThat(jdbc.queryForList("""
                    SELECT a.status FROM event_publication_attempts a JOIN event_publication p ON p.id = a.publication_id
                    WHERE p.listener_id = ? AND JSON_UNQUOTE(JSON_EXTRACT(p.serialized_event, '$.executionId')) = ?
                    """, String.class, PUBLICATION_LISTENER, failed.executionId().toString()))
                    .containsExactly("PENDING"));
            assertAll(
                    () -> assertThat(recordInvocations.get()).as("掃除失敗後はrecord入口へ進まない").isEqualTo(1),
                    () -> assertThat(plannedCount(firstUserId)).as("claimも同時rollback").isEqualTo(1),
                    () -> assertThat(plannedCount(secondUserId)).isZero(),
                    () -> assertThat(cancelledCount(firstUserId)).isZero(),
                    () -> assertThat(consumedAmount()).isEqualByComparingTo(FIRST_AMOUNT),
                    () -> assertThat(jdbc.queryForObject("SELECT status FROM shift_schedules WHERE id = ?",
                            String.class, scheduleId)).as("hook失敗は公開業務commitを戻さない").isEqualTo("PUBLISHED"),
                    () -> assertThat(jdbc.queryForObject("SELECT publication_generation FROM shift_schedules WHERE id = ?",
                            Long.class, scheduleId)).isEqualTo(2L),
                    () -> assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM shift_budget_failed_events "
                            + "WHERE organization_id = ? AND event_type = 'CONSUMPTION_RECORD' AND source_id = ?",
                            Integer.class, organizationId, scheduleId)).isZero());
        } finally {
            jdbc.execute("DROP TRIGGER " + trigger);
            releaseClose.countDown();
        }
        assertThat(required(completedCloses, "旧closeを正常に収束")).isSameAs(held);
        awaitEventsFinished();
        assertThat(consumedAmount()).isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    @Timeout(120)
    @DisplayName("AC11 移行前の世代0は実listenerで記録・取消でき、最初の再公開は世代1になる")
    void 既存世代0の取消と初回再公開を対応付ける() throws Exception {
        transactionTemplate.executeWithoutResult(tx -> {
            var legacy = schedules.findById(scheduleId).orElseThrow();
            legacy.publish(firstUserId);
            eventPublisher.publish(legacyPublicationRequest(legacy.getPublishedAt()));
        });
        assertThat(required(completedPublications, "既存世代0の実配送完了").publicationGenerationId()).isZero();
        assertThat(jdbc.queryForObject("SELECT publication_generation FROM shift_budget_consumptions "
                + "WHERE shift_id = ? AND status = 'PLANNED'", Long.class, scheduleId)).isZero();
        ShiftScheduleClosedEvent closed = closeAndAwait();
        assertThat(closed.getPublicationGeneration()).isZero();
        assertThat(consumedAmount()).isEqualByComparingTo(BigDecimal.ZERO);
        ShiftBudgetPublicationRequestedEvent fresh = publishAndAwait();
        assertThat(fresh.publicationGenerationId()).isEqualTo(1L);
        assertAll(
                () -> assertThat(jdbc.queryForList("SELECT publication_generation FROM shift_budget_consumptions "
                        + "WHERE shift_id = ? ORDER BY id", Long.class, scheduleId)).containsExactly(0L, 1L),
                () -> assertThat(cancelledCount(firstUserId)).isEqualTo(1),
                () -> assertThat(plannedCount(firstUserId)).isEqualTo(1),
                () -> assertThat(consumedAmount()).isEqualByComparingTo(FIRST_AMOUNT));
    }

    @Test
    @Timeout(120)
    @DisplayName("AC04/14 同じcloseの再配送では減算・履歴・取消成功監査を増やさない")
    void 同じ取消の再配送は成功件数を増やさない() throws Exception {
        publishAndAwait();
        ShiftScheduleClosedEvent closed = closeAndAwait();
        await().atMost(LIMIT).untilAsserted(() -> assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_logs WHERE team_id = ? "
                        + "AND event_type = 'SHIFT_BUDGET_CONSUMPTION_CANCELLED'", Integer.class, teamId)).isEqualTo(1));
        int audits = jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE team_id = ? "
                + "AND event_type = 'SHIFT_BUDGET_CONSUMPTION_CANCELLED'", Integer.class, teamId);
        transactionTemplate.executeWithoutResult(tx -> eventPublisher.publish(closed));
        assertThat(required(completedCloses, "同じcloseの実再配送完了")).isSameAs(closed);
        awaitEventsFinished();
        assertAll(
                () -> assertThat(cancelledCount(firstUserId)).isEqualTo(1),
                () -> assertThat(consumedAmount()).isEqualByComparingTo(BigDecimal.ZERO),
                () -> assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE team_id = ? "
                        + "AND event_type = 'SHIFT_BUDGET_CONSUMPTION_CANCELLED'", Integer.class, teamId))
                        .isEqualTo(audits));
    }

    @Test
    @Timeout(120)
    @DisplayName("AC12/14 batchが旧孤児を選択後に再公開されても新世代を取り消さず成功監査も増やさない")
    void 古いbatch候補の取消上限は選択時点で固定する() throws Exception {
        ShiftBudgetPublicationRequestedEvent oldPublication = publishAndAwait();
        // 配送失敗で孤児が残った既存状態を、JPA fixtureでcommitする。
        transactionTemplate.executeWithoutResult(tx -> schedules.findByIdForUpdate(scheduleId).orElseThrow().archive());
        holdNextBatchCancellation.set(true);
        var worker = Executors.newSingleThreadExecutor();
        try {
            var batch = worker.submit(() -> reconcileBatch.reconcileOrphanConsumptions());
            assertThat(batchCandidateSelected.await(LIMIT.toSeconds(), TimeUnit.SECONDS))
                    .as("実候補SELECT後・実取消SQL前の同期点").isTrue();
            assertThat(batchGeneration.get()).isEqualTo(oldPublication.publicationGenerationId());
            transactionTemplate.executeWithoutResult(tx -> {
                // 旧状態を再現し、現行APIで合法な ADJUSTING → PUBLISHED から再開する。
                // ARCHIVED → ADJUSTING は遷移表（CMP-260910-1812）で不可なので、エンティティの遷移メソッドを
                // 通さず親ロック下の SQL で歴史データを再現する。
                var schedule = schedules.findByIdForUpdate(scheduleId).orElseThrow();
                assertThat(schedule.getStatus()).isEqualTo(com.mannschaft.app.shift.ShiftScheduleStatus.ARCHIVED);
                em.createNativeQuery("UPDATE shift_schedules SET status = 'ADJUSTING' WHERE id = :id")
                        .setParameter("id", scheduleId).executeUpdate();
                slots.findById(slotId).orElseThrow().updateAssignedUserIds("[" + secondUserId + "]");
            });
            ShiftBudgetPublicationRequestedEvent current = publishAndAwait();
            assertThat(current.publicationGenerationId()).isEqualTo(batchGeneration.get() + 1);
            assertThat(consumedAmount()).as("batchを止めたまま新世代Bだけが記録済み")
                    .isEqualByComparingTo(SECOND_AMOUNT);
            await().atMost(LIMIT).untilAsserted(() -> assertThat(jdbc.queryForObject(
                    "SELECT COUNT(*) FROM audit_logs WHERE team_id = ? "
                            + "AND event_type = 'SHIFT_BUDGET_CONSUMPTION_CANCELLED'", Integer.class, teamId)).isEqualTo(1));
            int audits = jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE team_id = ? "
                    + "AND event_type = 'SHIFT_BUDGET_CONSUMPTION_CANCELLED'", Integer.class, teamId);
            releaseBatchCancellation.countDown();
            assertThat(batch.get(LIMIT.toSeconds(), TimeUnit.SECONDS)).isGreaterThanOrEqualTo(0);
            awaitEventsFinished();
            assertAll(
                    () -> assertThat(plannedCount(secondUserId)).isEqualTo(1),
                    () -> assertThat(consumedAmount()).isEqualByComparingTo(SECOND_AMOUNT),
                    () -> assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE team_id = ? "
                            + "AND event_type = 'SHIFT_BUDGET_CONSUMPTION_CANCELLED'", Integer.class, teamId))
                            .as("stale snapshotを取消成功件数へ付け替えない").isEqualTo(audits));
        } finally {
            releaseBatchCancellation.countDown();
            worker.shutdown();
            assertThat(worker.awaitTermination(LIMIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    @Timeout(120)
    @DisplayName("AC07 公開TXのrollbackは世代・状態を戻しAFTER_COMMIT消化を発生させない")
    void 公開のrollbackでは世代も消化も進めない() {
        var context = publicationBudgetContext();
        transactionTemplate.executeWithoutResult(tx -> {
            scheduleService.transitionStatus(scheduleId, "PUBLISHED", firstUserId, context, teamId, 0L);
            tx.setRollbackOnly();
        });
        awaitEventsFinished();
        assertAll(
                () -> assertThat(jdbc.queryForObject("SELECT publication_generation FROM shift_schedules WHERE id = ?",
                        Long.class, scheduleId)).isZero(),
                () -> assertThat(jdbc.queryForObject("SELECT status FROM shift_schedules WHERE id = ?",
                        String.class, scheduleId)).isEqualTo("ADJUSTING"),
                () -> assertThat(completedPublications).isEmpty(),
                () -> assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM event_publication p WHERE " + OWNED_DELIVERY,
                        Long.class, PUBLICATION_LISTENER, scheduleId.toString())).isZero(),
                () -> assertThat(recordInvocations.get()).isZero(),
                () -> assertThat(consumedAmount()).isEqualByComparingTo(BigDecimal.ZERO));
    }

    @Test
    @Timeout(120)
    @DisplayName("AC07 手動archiveは公開と同じ世代を運び実消化を取り消す")
    void 手動アーカイブは現在公開世代を取り消す() throws Exception {
        ShiftBudgetPublicationRequestedEvent publication = publishAndAwait();
        scheduleService.transitionStatus(scheduleId, "ARCHIVED", firstUserId, teamId, 0L);
        assertThat(required(completedArchives, "archive実配送完了").getPublicationGeneration())
                .isEqualTo(publication.publicationGenerationId());
        awaitEventsFinished();
        assertAll(
                () -> assertThat(plannedCount(firstUserId)).isZero(),
                () -> assertThat(cancelledCount(firstUserId)).isEqualTo(1),
                () -> assertThat(consumedAmount()).isEqualByComparingTo(BigDecimal.ZERO));
    }

    @Test
    @Timeout(120)
    @DisplayName("AC13 親変更TX先行でrecordが実SQL待機し、commit後の非公開状態を見て記録しない")
    void 親変更を待った記録は最新状態を再判定する() throws Exception {
        ShiftBudgetPublicationRequestedEvent publication = publishAndAwait();
        CountDownLatch parentChanged = new CountDownLatch(1);
        CountDownLatch releaseParent = new CountDownLatch(1);
        var worker = Executors.newFixedThreadPool(2);
        try (Connection observer = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword())) {
            var parent = worker.submit(() -> transactionTemplate.executeWithoutResult(tx -> {
                historicalCloseInTransaction();
                em.flush();
                parentChanged.countDown();
                try {
                    assertThat(releaseParent.await(LIMIT.toSeconds(), TimeUnit.SECONDS))
                            .as("親変更の実TXをcommitする有限解放待ち").isTrue();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("親変更待機が中断", interrupted);
                }
            }));
            assertThat(parentChanged.await(LIMIT.toSeconds(), TimeUnit.SECONDS))
                    .as("公開取消を実DBへflush済み・親lock保持中").isTrue();
            var contender = new ShiftBudgetPublicationRequestedEvent(UUID.randomUUID(), scheduleId, teamId,
                    publication.publicationGenerationId(), firstUserId, publication.occurredAtInstant());
            transactionTemplate.executeWithoutResult(tx -> eventPublisher.publish(contender));
            assertThat(required(enteredPublications, "親ロックを待つ公開購読")).isEqualTo(publication);
            assertThat(required(enteredPublications, "親ロックを待つ別の公開実行")).isEqualTo(contender);
            await().atMost(LIMIT).pollInterval(Duration.ofMillis(50)).untilAsserted(() -> {
                // LOCK_DATA はページがバッファプールに無いと NULL になり、続いている待機を数えられない
                // （CMP-261212-0237）。観測の直前に親行を読み、ページを載せ直す。
                LockDataPageResidency.touch(observer, "shift_schedules", scheduleId);
                try (var query = observer.prepareStatement("SELECT COUNT(*) FROM performance_schema.data_lock_waits w "
                        + "JOIN performance_schema.data_locks l ON l.ENGINE = w.ENGINE "
                        + "AND l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID "
                        + "WHERE l.OBJECT_SCHEMA = ? AND l.OBJECT_NAME = 'shift_schedules' "
                        + "AND l.INDEX_NAME = 'PRIMARY' AND l.LOCK_TYPE = 'RECORD' AND l.LOCK_DATA = ?")) {
                    query.setString(1, MYSQL.getDatabaseName());
                    query.setString(2, scheduleId.toString());
                    try (var rows = query.executeQuery()) {
                        assertThat(rows.next()).isTrue();
                        assertThat(rows.getLong(1)).as("自用親PKの実DB lock wait").isPositive();
                    }
                }
            });
            assertThat(completedPublications).isEmpty();
            releaseParent.countDown();
            parent.get(LIMIT.toSeconds(), TimeUnit.SECONDS);
            assertThat(required(completedPublications, "親変更commit後の公開購読")).isEqualTo(contender);
            assertThat(deliveryFailure.get()).isNull();
            assertThat(jdbc.queryForObject("""
                    SELECT terminal_outcome FROM shift_budget_publication_executions WHERE execution_id = UUID_TO_BIN(?)
                    """, String.class, contender.executionId().toString())).isEqualTo("STALE");
            required(completedCloses, "親変更commit後の実close配送完了");
            awaitEventsFinished();
            assertAll(
                    () -> assertThat(plannedCount(secondUserId)).isZero(),
                    () -> assertThat(cancelledCount(firstUserId)).isEqualTo(1),
                    () -> assertThat(consumedAmount()).isEqualByComparingTo(BigDecimal.ZERO));
        } finally {
            releaseParent.countDown();
            worker.shutdown();
            assertThat(worker.awaitTermination(LIMIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    @Timeout(120)
    @DisplayName("AC08 既存0円のPLANNEDは一度だけ取り消し、正数時給の再公開で新しい消化を作る")
    void 既存0円消化の取消と正数時給の再公開を分離する() throws Exception {
        transactionTemplate.executeWithoutResult(tx -> {
            var legacy = schedules.findById(scheduleId).orElseThrow();
            legacy.publish(firstUserId);
            em.persist(ShiftBudgetConsumptionEntity.builder()
                    .allocationId(allocationId).shiftId(scheduleId).slotId(slotId).userId(firstUserId)
                    .publicationGeneration(0L).hourlyRateSnapshot(BigDecimal.ZERO).hours(new BigDecimal("8.00"))
                    .amount(BigDecimal.ZERO).currency("JPY").status(ShiftBudgetConsumptionStatus.PLANNED)
                    .workDate(slots.findById(slotId).orElseThrow().getSlotDate())
                    .recordedAt(legacy.getPublishedAt()).build());
        });
        assertThat(plannedCount(firstUserId)).isEqualTo(1);
        assertThat(plannedAmount(firstUserId)).isEqualByComparingTo(BigDecimal.ZERO);

        ShiftScheduleClosedEvent close = closeAndAwait();
        assertThat(close.getPublicationGeneration()).isZero();
        assertThat(plannedCount(firstUserId)).isZero();
        assertThat(cancelledCount(firstUserId)).isEqualTo(1);
        assertThat(consumedAmount()).isEqualByComparingTo(BigDecimal.ZERO);
        repeatCloseAndAssertUnchanged(close);

        assertThat(publishAndAwait().publicationGenerationId()).isEqualTo(1L);
        assertThat(cancelledCount(firstUserId)).isEqualTo(1);
        assertThat(plannedCount(firstUserId)).isEqualTo(1);
        assertThat(plannedAmount(firstUserId)).isEqualByComparingTo(FIRST_AMOUNT);
        assertThat(consumedAmount()).isEqualByComparingTo(FIRST_AMOUNT);
    }

    @Test
    @Timeout(120)
    @DisplayName("AC02 世代0のcloseを世代1と2の再公開後に配送しても最新消化を保つ")
    void 世代0の旧取消は二回の再公開後も最新消化を取り消さない() throws Exception {
        assertThat(legacyPublicationAndAwait().publicationGenerationId()).isZero();
        holdNextClose.set(true);
        historicalClose();
        ShiftScheduleClosedEvent held = required(enteredCloses, "世代0のcloseをDB操作前で保持");
        assertThat(held.getPublicationGeneration()).isZero();
        transactionTemplate.executeWithoutResult(tx -> slots.findById(slotId).orElseThrow()
                .updateAssignedUserIds("[" + secondUserId + "]"));
        assertThat(publishAndAwait().publicationGenerationId()).isEqualTo(1L);
        assertThat(cancelledCount(firstUserId)).isEqualTo(1);
        assertThat(plannedCount(secondUserId)).isEqualTo(1);
        assertThat(consumedAmount()).isEqualByComparingTo(SECOND_AMOUNT);
        historicalClose();
        assertThat(required(completedCloses, "世代0を保持したまま世代1のcloseを実配送").getPublicationGeneration())
                .isEqualTo(1L);
        assertThat(publishAndAwait().publicationGenerationId()).isEqualTo(2L);
        assertThat(plannedCount(secondUserId)).isEqualTo(1);
        assertThat(plannedAmount(secondUserId)).isEqualByComparingTo(SECOND_AMOUNT);
        assertThat(cancelledCount(secondUserId)).isEqualTo(1);
        await().atMost(LIMIT).untilAsserted(() -> assertThat(cancelledAuditCount()).isEqualTo(2));
        var rowsBefore = jdbc.queryForList("SELECT * FROM shift_budget_consumptions WHERE shift_id = ? ORDER BY id", scheduleId);

        releaseClose.countDown();
        assertThat(required(completedCloses, "世代0の実close配送完了")).isSameAs(held);
        awaitEventsFinished();

        assertThat(deliveryFailure.get()).isNull();
        assertThat(jdbc.queryForList("SELECT * FROM shift_budget_consumptions WHERE shift_id = ? ORDER BY id", scheduleId))
                .as("遅延close0は取消履歴と最新PLANNEDの全列を変えない").isEqualTo(rowsBefore);
        assertThat(consumedAmount()).isEqualByComparingTo(SECOND_AMOUNT);
        assertThat(cancelledAuditCount()).isEqualTo(2);
    }

    @Test
    @Timeout(180)
    @DisplayName("AC04 世代0と2それぞれのpublishとclose再配送は履歴・実額・監査を変えない")
    void 世代0と2の公開取消再配送は全列と実額を変えない() throws Exception {
        ShiftBudgetPublicationRequestedEvent legacy = legacyPublicationAndAwait();
        assertThat(legacy.publicationGenerationId()).isZero();
        assertThat(plannedCount(firstUserId)).isEqualTo(1);
        assertThat(consumedAmount()).isEqualByComparingTo(FIRST_AMOUNT);
        await().atMost(LIMIT).untilAsserted(() -> assertThat(recordedAuditCount()).isEqualTo(1));
        repeatPublicationAndAssertUnchanged(legacy);
        ShiftScheduleClosedEvent close0 = closeAndAwait();
        assertThat(close0.getPublicationGeneration()).isZero();
        assertThat(plannedCount(firstUserId)).isZero();
        assertThat(cancelledCount(firstUserId)).isEqualTo(1);
        assertThat(consumedAmount()).isEqualByComparingTo(BigDecimal.ZERO);
        repeatCloseAndAssertUnchanged(close0);

        assertThat(publishAndAwait().publicationGenerationId()).isEqualTo(1L);
        closeAndAwait();
        ShiftBudgetPublicationRequestedEvent latest = publishAndAwait();
        assertThat(latest.publicationGenerationId()).isEqualTo(2L);
        assertThat(plannedCount(firstUserId)).isEqualTo(1);
        assertThat(consumedAmount()).isEqualByComparingTo(FIRST_AMOUNT);
        await().atMost(LIMIT).untilAsserted(() -> assertThat(recordedAuditCount()).isEqualTo(3));
        repeatPublicationAndAssertUnchanged(latest);
        ShiftScheduleClosedEvent close2 = closeAndAwait();
        assertThat(close2.getPublicationGeneration()).isEqualTo(2L);
        assertThat(plannedCount(firstUserId)).isZero();
        assertThat(cancelledCount(firstUserId)).isEqualTo(3);
        assertThat(consumedAmount()).isEqualByComparingTo(BigDecimal.ZERO);
        repeatCloseAndAssertUnchanged(close2);
    }

    @Test
    @Timeout(120)
    @DisplayName("AC08 論理削除で親port不在でも純取消は既存消化を一度だけ取り消す")
    void 親port不在でも対象消化を取り消し不存在親には記録しない() throws Exception {
        ShiftBudgetPublicationRequestedEvent publication = publishAndAwait();
        awaitEventsFinished();
        holdNextClose.set(true);
        scheduleService.deleteSchedule(scheduleId, firstUserId, teamId, 0L);
        ShiftScheduleClosedEvent held = required(enteredCloses, "削除closeをDB操作前で保持");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM shift_schedules WHERE id = ? AND deleted_at IS NOT NULL",
                Integer.class, scheduleId)).isEqualTo(1);
        var afterDelete = new ShiftBudgetPublicationRequestedEvent(UUID.randomUUID(), scheduleId, teamId,
                publication.publicationGenerationId(), firstUserId, publication.occurredAtInstant());
        transactionTemplate.executeWithoutResult(tx -> eventPublisher.publish(afterDelete));
        assertThat(required(completedPublications, "論理削除後の公開購読")).isEqualTo(afterDelete);
        assertThat(deliveryFailure.get()).isNull();
        assertThat(jdbc.queryForObject("""
                SELECT terminal_outcome FROM shift_budget_publication_executions WHERE execution_id = UUID_TO_BIN(?)
                """, String.class, afterDelete.executionId().toString())).isEqualTo("STALE");
        assertThat(plannedCount(firstUserId)).isEqualTo(1);
        assertThat(plannedCount(secondUserId)).isZero();
        assertThat(consumedAmount()).isEqualByComparingTo(FIRST_AMOUNT);

        assertThat(consumptionService.cancelAllForShift(scheduleId, publication.publicationGenerationId()).cancelled())
                .isEqualTo(1);
        assertThat(consumptionService.cancelAllForShift(scheduleId, publication.publicationGenerationId()).cancelled())
                .isZero();
        assertThat(consumptionService.cancelAllForShift(Long.MIN_VALUE, 0L).cancelled()).isZero();
        assertThat(cancelledCount(firstUserId)).isEqualTo(1);
        assertThat(consumedAmount()).isEqualByComparingTo(BigDecimal.ZERO);
        var rowsBefore = jdbc.queryForList("SELECT * FROM shift_budget_consumptions WHERE shift_id = ? ORDER BY id", scheduleId);
        releaseClose.countDown();
        assertThat(required(completedCloses, "削除closeの実配送完了")).isSameAs(held);
        awaitEventsFinished();
        assertThat(jdbc.queryForList("SELECT * FROM shift_budget_consumptions WHERE shift_id = ? ORDER BY id", scheduleId))
                .isEqualTo(rowsBefore);
        assertThat(recordedAuditCount()).isEqualTo(1);
        assertThat(deliveryFailure.get()).isNull();
    }

    @Test
    @Timeout(120)
    @DisplayName("CMP-261021-0654 AC-14 公開取消のイベントを処理する前に論理削除されたら、取消理由は SHIFT_DELETED")
    void 公開取消の処理前に削除されたら削除の理由() throws Exception {
        publishAndAwait();
        holdNextClose.set(true);
        historicalClose();
        ShiftScheduleClosedEvent held = required(enteredCloses, "公開取消の実listener入口");
        assertThat(held.getReason()).isEqualTo(ShiftScheduleCloseReason.UNPUBLISHED);
        // 削除が発行する close も止め、取消を成立させるのが保留中の公開取消だけになるようにする。
        holdNextDeletedClose.set(true);
        scheduleService.deleteSchedule(scheduleId, firstUserId, teamId, 0L);
        assertThat(plannedCount(firstUserId)).as("どちらのcloseもまだ取り消していない").isEqualTo(1);

        releaseClose.countDown();
        assertThat(required(completedCloses, "保留した公開取消の完了")).isSameAs(held);
        assertThat(releaseDeletedClose.getCount()).as("削除closeは保留したまま").isEqualTo(1);
        assertThat(cancelledCount(firstUserId)).as("公開取消の処理が取消を成立させた").isEqualTo(1);
        assertThat(cancelReasons()).containsExactly("SHIFT_DELETED");
        assertThat(consumedAmount()).isEqualByComparingTo(BigDecimal.ZERO);

        releaseDeletedClose.countDown();
        ShiftScheduleClosedEvent deleted = required(completedCloses, "削除closeの完了");
        assertThat(deleted.getReason()).isEqualTo(ShiftScheduleCloseReason.DELETED);
        awaitEventsFinished();
        assertThat(deliveryFailure.get()).isNull();
        assertThat(cancelReasons()).containsExactly("SHIFT_DELETED");
        assertThat(consumedAmount()).isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    @Timeout(120)
    @DisplayName("CMP-261021-0654 AC-9 公開→アーカイブ→解除→公開取消で、解除前の行はアーカイブのまま、解除後の新世代の行だけ公開取消になる")
    void アーカイブ解除後の公開取消は解除前の理由を書き換えない() throws Exception {
        ShiftBudgetPublicationRequestedEvent first = publishAndAwait();
        scheduleService.transitionStatus(scheduleId, "ARCHIVED", firstUserId, teamId, 0L);
        required(completedArchives, "archive実配送完了");
        awaitEventsFinished();
        assertThat(cancelReasons()).containsExactly("SHIFT_ARCHIVED");

        // 解除は期間終了から7日以内だけ許される。勤務枠と割当はそのままに、期間の終了日だけを期限内にする。
        jdbc.update("UPDATE shift_schedules SET end_date = ? WHERE id = ?",
                java.time.LocalDate.now(ShiftArchivePolicy.ZONE).plusDays(1), scheduleId);
        scheduleService.unarchiveSchedule(scheduleId, firstUserId, publicationBudgetContext(), teamId, 0L);
        ShiftBudgetPublicationRequestedEvent republished = required(completedPublications, "解除後の実記録listener完了");
        assertThat(deliveryFailure.get()).isNull();
        assertThat(republished.publicationGenerationId()).isGreaterThan(first.publicationGenerationId());
        awaitEventsFinished();
        assertThat(jdbc.queryForList("SELECT publication_generation FROM shift_budget_consumptions "
                + "WHERE shift_id = ? AND status = 'PLANNED' AND deleted_at IS NULL", Long.class, scheduleId))
                .as("解除後に新しい世代のPLANNEDが作られる").containsExactly(republished.publicationGenerationId());
        assertThat(consumedAmount()).isEqualByComparingTo(FIRST_AMOUNT);

        scheduleService.transitionStatus(scheduleId, "ADJUSTING", firstUserId, teamId, 0L);
        assertThat(required(completedCloses, "公開取消の実listener完了").getReason())
                .isEqualTo(ShiftScheduleCloseReason.UNPUBLISHED);
        awaitEventsFinished();

        assertThat(deliveryFailure.get()).isNull();
        assertThat(cancelReasons()).containsExactly("SHIFT_ARCHIVED", "SHIFT_UNPUBLISHED");
        assertThat(plannedCount(firstUserId)).isZero();
        assertThat(consumedAmount()).isEqualByComparingTo(BigDecimal.ZERO);
    }

    private List<String> cancelReasons() {
        return jdbc.queryForList("SELECT cancel_reason FROM shift_budget_consumptions WHERE shift_id = ? ORDER BY id",
                String.class, scheduleId);
    }

    private ShiftBudgetPublicationRequestedEvent legacyPublicationAndAwait() throws InterruptedException {
        // V257以前からある公開を世代0として実listenerへ配送する。
        transactionTemplate.executeWithoutResult(tx -> {
            var legacy = schedules.findById(scheduleId).orElseThrow();
            legacy.publish(firstUserId);
            eventPublisher.publish(legacyPublicationRequest(legacy.getPublishedAt()));
        });
        ShiftBudgetPublicationRequestedEvent event = required(completedPublications, "既存世代0の実publish完了");
        assertThat(deliveryFailure.get()).isNull();
        return event;
    }

    private ShiftBudgetPublicationRequestedEvent legacyPublicationRequest(LocalDateTime publishedAt) {
        return new ShiftBudgetPublicationRequestedEvent(UUID.randomUUID(), scheduleId, teamId, 0L, firstUserId,
                publishedAt.atZone(ShiftArchivePolicy.ZONE).toInstant());
    }

    private void repeatPublicationAndAssertUnchanged(ShiftBudgetPublicationRequestedEvent event) throws InterruptedException {
        awaitEventsFinished();
        var before = jdbc.queryForList("SELECT * FROM shift_budget_consumptions WHERE shift_id = ? ORDER BY id", scheduleId);
        BigDecimal amount = consumedAmount();
        int audits = budgetAuditCount();
        int failures = budgetFailureCount();
        transactionTemplate.executeWithoutResult(tx -> eventPublisher.publish(event));
        assertThat(required(completedPublications, "publishの実再配送完了")).isEqualTo(event);
        awaitEventsFinished();
        assertThat(jdbc.queryForList("SELECT * FROM shift_budget_consumptions WHERE shift_id = ? ORDER BY id", scheduleId))
                .isEqualTo(before);
        assertThat(consumedAmount()).isEqualByComparingTo(amount);
        assertThat(budgetAuditCount()).isEqualTo(audits);
        assertThat(budgetFailureCount()).isEqualTo(failures);
        assertThat(deliveryFailure.get()).isNull();
    }

    private void repeatCloseAndAssertUnchanged(ShiftScheduleClosedEvent event) throws InterruptedException {
        awaitEventsFinished();
        var before = jdbc.queryForList("SELECT * FROM shift_budget_consumptions WHERE shift_id = ? ORDER BY id", scheduleId);
        BigDecimal amount = consumedAmount();
        int audits = budgetAuditCount();
        int failures = budgetFailureCount();
        transactionTemplate.executeWithoutResult(tx -> eventPublisher.publish(event));
        assertThat(required(completedCloses, "closeの実再配送完了")).isSameAs(event);
        awaitEventsFinished();
        assertThat(jdbc.queryForList("SELECT * FROM shift_budget_consumptions WHERE shift_id = ? ORDER BY id", scheduleId))
                .isEqualTo(before);
        assertThat(consumedAmount()).isEqualByComparingTo(amount);
        assertThat(budgetAuditCount()).isEqualTo(audits);
        assertThat(budgetFailureCount()).isEqualTo(failures);
        assertThat(deliveryFailure.get()).isNull();
    }

    private int budgetAuditCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE team_id = ? "
                + "AND event_type LIKE 'SHIFT_BUDGET_CONSUMPTION_%'", Integer.class, teamId);
    }

    private int budgetFailureCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM shift_budget_failed_events WHERE organization_id = ?",
                Integer.class, organizationId);
    }

    private int cancelledAuditCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE team_id = ? "
                + "AND event_type = 'SHIFT_BUDGET_CONSUMPTION_CANCELLED'", Integer.class, teamId);
    }

    private int recordedAuditCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE team_id = ? "
                + "AND event_type = 'SHIFT_BUDGET_CONSUMPTION_RECORDED'", Integer.class, teamId);
    }

    private ShiftPublicationBudgetContext publicationBudgetContext() {
        var range = scheduleService.findSlotDateRange(scheduleId);
        return range.isEmpty() ? ShiftPublicationBudgetContext.noSlots()
                : publicationBudgetContextPort.load(teamId, range.from(), range.to());
    }

    private ShiftBudgetPublicationRequestedEvent publishAndAwait() throws InterruptedException {
        scheduleService.transitionStatus(scheduleId, "PUBLISHED", firstUserId, publicationBudgetContext(), teamId, 0L);
        ShiftBudgetPublicationRequestedEvent event = required(completedPublications, "公開イベントの実記録listener完了");
        assertThat(event.scheduleId()).isEqualTo(scheduleId);
        assertThat(deliveryFailure.get()).isNull();
        return event;
    }

    // 公開取消（PUBLISHED → ADJUSTING）と配送遅延を実DB上で再現する（取消イベントは旧世代を明示して発行する）。
    private void historicalClose() {
        transactionTemplate.executeWithoutResult(tx -> historicalCloseInTransaction());
    }

    private void historicalCloseInTransaction() {
        var schedule = schedules.findByIdForUpdate(scheduleId).orElseThrow();
        assertThat(schedule.getStatus()).isEqualTo(com.mannschaft.app.shift.ShiftScheduleStatus.PUBLISHED);
        schedule.startAdjusting();
        eventPublisher.publish(new ShiftScheduleClosedEvent(scheduleId, teamId, firstUserId,
                ShiftScheduleCloseReason.UNPUBLISHED, schedule.getPublicationGeneration()));
    }

    private ShiftScheduleClosedEvent closeAndAwait() throws InterruptedException {
        historicalClose();
        ShiftScheduleClosedEvent event = required(completedCloses, "公開取消イベントの実listener完了");
        assertThat(event.getScheduleId()).isEqualTo(scheduleId);
        assertThat(deliveryFailure.get()).isNull();
        awaitEventsFinished();
        return event;
    }

    private <T> T required(BlockingQueue<T> queue, String point) throws InterruptedException {
        T event = queue.poll(LIMIT.toSeconds(), TimeUnit.SECONDS);
        assertThat(event).as(point).isNotNull();
        return event;
    }

    private int plannedCount(Long userId) {
        return count(userId, "PLANNED");
    }

    private int cancelledCount(Long userId) {
        return count(userId, "CANCELLED");
    }

    private int count(Long userId, String status) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM shift_budget_consumptions "
                + "WHERE shift_id = ? AND slot_id = ? AND user_id = ? AND status = ? AND deleted_at IS NULL",
                Integer.class, scheduleId, slotId, userId, status);
    }

    private BigDecimal plannedAmount(Long userId) {
        return jdbc.queryForObject("SELECT amount FROM shift_budget_consumptions "
                + "WHERE shift_id = ? AND slot_id = ? AND user_id = ? AND status = 'PLANNED' AND deleted_at IS NULL",
                BigDecimal.class, scheduleId, slotId, userId);
    }

    private BigDecimal consumedAmount() {
        return jdbc.queryForObject("SELECT consumed_amount FROM shift_budget_allocations WHERE id = ?",
                BigDecimal.class, allocationId);
    }

    private void awaitEventsFinished() {
        await().atMost(LIMIT).until(() -> idle(eventExecutor) && idle(moduleEventExecutor));
    }

    private static boolean idle(ThreadPoolTaskExecutor executor) {
        return executor.getActiveCount() == 0 && executor.getThreadPoolExecutor().getQueue().isEmpty();
    }
}
