package com.mannschaft.app.common.backgroundgate;

import com.mannschaft.app.admin.batch.BatchEndpointDescriptor;
import com.mannschaft.app.admin.batch.BatchEndpointRegistry;
import com.mannschaft.app.admin.batch.event.BatchFailedEvent;
import com.mannschaft.app.admin.entity.FeatureFlagEntity;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.billing.BillingPurgeEventListener;
import com.mannschaft.app.chart.batch.ChartPurgeBackfillBatchService;
import com.mannschaft.app.gdpr.entity.AccountPurgeCompletionStatusEntity;
import com.mannschaft.app.gdpr.event.AccountPurgedEvent;
import com.mannschaft.app.gdpr.repository.AccountPurgeCompletionStatusRepository;
import com.mannschaft.app.recruitment.service.RecruitmentPenaltyLiftBatch;
import com.mannschaft.app.reservation.entity.ReservationPendingExpireScanStateEntity;
import com.mannschaft.app.reservation.repository.ReservationPendingExpireScanStateRepository;
import com.mannschaft.app.skill.service.SkillExpiryReminderBatchService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.sync.job.OfflineSyncConflictCleanupJob;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.annotation.AnnotationUtils;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 範囲外の背景処理の閉鎖（陣 A2）の実コンテキスト試験。受け入れ条件 AC1〜AC5。
 *
 * <h2>何を固めるか</h2>
 * <ul>
 *   <li>AC1: 範囲外の {@code SKIP_WHEN_DISABLED} な {@code @Scheduled} は<b>全件</b>（{@link BatchEndpointRegistry} から列挙。
 *       41 件以上）が gateKeys に閉鎖キーを含み、機能別キーを開けても閉鎖キーが閉じていれば実評価器が止める。
 *       代表 3 件は実 Bean をプロキシ越しに呼び、本体を呼ばず既定値で戻ること（例外なし・{@link BatchFailedEvent} なし・
 *       batch_job_logs に SUCCESS/RUNNING/FAILED を書かない）、SKIPPED は状態変化時の 1 行だけであることを確かめる。</li>
 *   <li>AC2: 管理 API（{@code PUT /api/v1/system-admin/feature-flags/{key}}、キャッシュ evict 経由）で閉鎖キーを ON に戻すと、
 *       次の呼び出しで RESUMED が 1 行書かれ、本体が動く（SUCCESS 行）。</li>
 *   <li>AC3: 閉鎖 OFF で SKIP バッチを手動実行（{@code POST /api/v1/system-admin/batch/{name}/trigger}）すると 409
 *       {@code FEATURE_DISABLED}、文言が閉鎖キーを名指しし、本体は走らない。</li>
 *   <li>AC4（バッチの側）: 閉鎖 OFF でも keep-running の代表（{@code ChartPurgeBackfillBatchService#backfill}、K1）は動く。
 *       メール配送の側は {@code MfaEmailOutboxUnderClosureIT}。</li>
 *   <li>AC5: 閉鎖 OFF でも範囲内の {@link AccountPurgedEvent} を受ける範囲外の消去リスナー
 *       （{@link BillingPurgeEventListener}）は従来どおり走り、完了報告（SUCCESS）まで至る。</li>
 * </ul>
 *
 * <h2>構成キーを増やさない</h2>
 * <p>{@code @MockitoBean} 等は置かず基底の共有コンテキストに乗る。機能別キーは本試験で開けた分だけ
 * {@link AfterEach} で元へ戻す（他試験の「行なし＝閉」の前提を壊さない）。閉鎖キーは全体リスナーが各テスト前に
 * 札（{@link ExtendedScopeClosed}）どおりに戻す。</p>
 */
@RecordApplicationEvents
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("範囲外の背景処理の閉鎖（陣 A2）実コンテキスト試験")
class ExtendedScopeBackgroundClosureIT extends AbstractMySqlIntegrationTest {

    private static final String CLOSURE_KEY = ExtendedScopeClosed.CLOSURE_KEY;
    private static final long SYSTEM_ADMIN_ID = 926_120_701L;
    /**
     * 範囲外 SKIP は 62 件（A2 の 41 件＋A2b-2 の 21 件）。うち shiftbudget の 2 件（{@code MonthlyShiftBudgetCloseBatchJob}・
     * {@code ShiftBudgetRetryBatchJob}）は {@code @ConditionalOnProperty} でテストコンテキストに Bean が無く、
     * {@code PointCardRematchBatchService#execute} は {@code @BatchEndpoint(name="pointcard-rematch")} を持つが
     * {@code @ConditionalOnProperty}（application-test.yml で {@code pointcard.rematch-batch.enabled: false}）で Bean が無く、
     * いずれも {@link BatchEndpointRegistry} に載らない（PointCard の実行検証は {@code SelfInvocationRequiresNewTransactionIT}）。ここでは 59 件以上を求める（62 件全件の宣言は番人
     * {@code EarlyReleaseBackgroundClosureGuardTest} (a) がリフレクションで見る）。
     */
    private static final int MIN_OUT_OF_SCOPE_SKIP = 59;
    /** 陣 A2b-2 で keep-running（F 区分）から SKIP＋閉鎖キーへ切り替えた 21 件（S 13 ＋ D 8）。 */
    static final List<String> A2B2_SWITCHED = List.of(
            "com.mannschaft.app.corkboard.service.CorkboardBatchService#autoArchiveCards",
            "com.mannschaft.app.corkboard.service.CorkboardBatchService#detectDeadReferences",
            "com.mannschaft.app.pointcard.batch.PointCardRematchBatchService#execute",
            "com.mannschaft.app.reservation.service.EmergencyClosureReminderBatchService#processUnconfirmedReminders",
            "com.mannschaft.app.reservation.service.ReservationSlotGenerationBatchService#generateDailyHorizon",
            "com.mannschaft.app.reservation.service.ReservationWaitlistCleanupBatchService#cleanupExpiredWaiting",
            "com.mannschaft.app.residencestatus.batch.AnnualReviewDeadlineCloseBatch#autoClose",
            "com.mannschaft.app.ticket.service.TicketExpiryBatchService#cleanupPendingBooks",
            "com.mannschaft.app.ticket.service.TicketExpiryBatchService#sendExpiryNotifications",
            "com.mannschaft.app.village.batch.VillageEventUpcomingNoticeBatchService#runBatch",
            "com.mannschaft.app.village.batch.VillageHeadmanSuccessionBatchScheduler#runBatch",
            "com.mannschaft.app.village.batch.VillageLobbyDailyThreadBatchService#runBatch",
            "com.mannschaft.app.village.batch.VillagePilgrimageBatchService#runBatch",
            "com.mannschaft.app.onboarding.service.OnboardingReminderBatchService#processReminders",
            "com.mannschaft.app.reflection.service.ReflectionSpacedReminderBatchService#runBatch",
            "com.mannschaft.app.reservation.service.ReservationPendingExpireBatchService#expirePendingReservations",
            "com.mannschaft.app.reservation.service.ReservationReminderDispatchBatchService#dispatchDueReminders",
            "com.mannschaft.app.ticket.service.TicketExpiryBatchService#expireTickets",
            "com.mannschaft.app.village.batch.VillageFestivalStateTransitionBatchService#runBatch",
            "com.mannschaft.app.village.batch.VillageNewsletterAggregateBatchService#runDailyAggregate",
            "com.mannschaft.app.village.batch.VillageNewsletterDispatchBatchService#runDailyDispatch");
    private static final Path SCOPE_IN = Paths.get("docs/features/early_release/scope-in.txt");

    @Autowired
    private ApplicationContext applicationContext;
    @Autowired
    private BatchEndpointRegistry batchEndpointRegistry;
    @Autowired
    private BackgroundFeaturePolicyEvaluator evaluator;
    @Autowired
    private FeatureFlagRepository featureFlagRepository;
    @Autowired
    private CacheManager cacheManager;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private ApplicationEventPublisher eventPublisher;
    @Autowired
    private AccountPurgeCompletionStatusRepository completionStatusRepository;
    @Autowired
    private ApplicationEvents applicationEvents;
    @Autowired
    private ReservationPendingExpireScanStateRepository pendingExpireScanStateRepository;
    @PersistenceContext
    private EntityManager em;

    /** 本試験が開けた機能別キー → 開ける前の状態（行なしは null）。 */
    private final Map<String, Boolean> touchedFlags = new LinkedHashMap<>();

    @BeforeEach
    void ensureSystemAdmin() {
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            MembershipTestHelper.insertActiveUser(em, SYSTEM_ADMIN_ID);
            Number n = (Number) em.createNativeQuery(
                            "SELECT COUNT(*) FROM user_roles ur JOIN roles r ON r.id = ur.role_id "
                                    + "WHERE ur.user_id = :uid AND r.name = 'SYSTEM_ADMIN'")
                    .setParameter("uid", SYSTEM_ADMIN_ID)
                    .getSingleResult();
            if (n.longValue() == 0) {
                MembershipTestHelper.insertUserRole(em, SYSTEM_ADMIN_ID, "SYSTEM_ADMIN", null, null);
            }
        });
    }

    @AfterEach
    void restoreFeatureFlags() {
        touchedFlags.forEach((key, before) -> featureFlagRepository.findByFlagKey(key).ifPresent(entity -> {
            if (before == null) {
                featureFlagRepository.delete(entity);
            } else {
                entity.updateFlag(before, null);
                featureFlagRepository.save(entity);
            }
        }));
        touchedFlags.clear();
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    // =====================================================================
    // AC1: 範囲外 SKIP 全件（リフレクション＋実評価器）
    // =====================================================================

    @Test
    @ExtendedScopeClosed
    @DisplayName("(AC1) 範囲外の SKIP @Scheduled 全件（Bean のある39件以上）が閉鎖キーを含み、機能別キーONでも閉鎖OFFなら実評価器が止める")
    void 範囲外SKIP全件が閉鎖キーで止まる() {
        List<Method> skips = outOfScopeSkipMethods();
        assertThat(skips).as("範囲外の SKIP_WHEN_DISABLED な @Scheduled（BatchEndpointRegistry から列挙）")
                .hasSizeGreaterThanOrEqualTo(MIN_OUT_OF_SCOPE_SKIP);

        List<String> missingKey = new ArrayList<>();
        List<String> notRejected = new ArrayList<>();
        for (Method m : skips) {
            BackgroundFeaturePolicy policy = AnnotationUtils.findAnnotation(m, BackgroundFeaturePolicy.class);
            List<String> keys = Arrays.asList(policy.gateKeys());
            if (!keys.contains(CLOSURE_KEY)) {
                missingKey.add(label(m) + " gateKeys=" + keys);
            }
            enableFeatures(keys.stream().filter(k -> !CLOSURE_KEY.equals(k)).toArray(String[]::new));
            Optional<String> rejection = evaluator.manualExecutionRejection(m);
            if (rejection.isEmpty() || !rejection.get().contains(CLOSURE_KEY)) {
                notRejected.add(label(m) + " → " + rejection.orElse("（拒否なし）"));
            }
        }

        assertThat(missingKey).as("gateKeys に閉鎖キー %s を含まない範囲外 SKIP", CLOSURE_KEY).isEmpty();
        assertThat(notRejected).as("機能別キーON・閉鎖OFFで閉鎖キーを名指しして止まらない範囲外 SKIP").isEmpty();
    }

    // =====================================================================
    // AC1 / AC2: 代表の実呼び（SKIPPED は状態変化時1行・ON で RESUMED と本体実行）
    // =====================================================================

    enum Representative {
        OFFLINE_SYNC_CLEANUP("sync-offline-conflict-cleanup-daily", "FEATURE_WEBHOOK_SYNC_ENABLED",
                ctx -> ctx.getBean(OfflineSyncConflictCleanupJob.class).cleanupResolvedConflicts()),
        RECRUITMENT_PENALTY_LIFT("recruitment-penalty-lift-daily", "FEATURE_RECRUITMENT_ENABLED",
                ctx -> ctx.getBean(RecruitmentPenaltyLiftBatch.class).liftExpiredPenalties()),
        SKILL_EXPIRY_REMINDER("skill-expiry-reminder-daily", "FEATURE_SKILL_RESUME_ENABLED",
                ctx -> ctx.getBean(SkillExpiryReminderBatchService.class).runReminder());

        final String jobName;
        final String featureKey;
        final Consumer<ApplicationContext> invoke;

        Representative(String jobName, String featureKey, Consumer<ApplicationContext> invoke) {
            this.jobName = jobName;
            this.featureKey = featureKey;
            this.invoke = invoke;
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Representative.class)
    @DisplayName("(AC1/AC2) 代表: 閉鎖OFFで本体を呼ばず SKIPPED を状態変化時1行、管理APIでONに戻すと RESUMED→本体実行")
    void 代表の実呼びで止まり管理APIで再開する(Representative rep) throws Exception {
        enableFeatures(rep.featureKey);

        // 前提: 閉鎖ON（既定）・機能ONで本体が動く状態にしておく（直近行を「動いていた」にする）
        rep.invoke.accept(applicationContext);
        assertThat(latestStatus(rep.jobName)).as("前提: 閉鎖ONでは本体が動き SUCCESS が直近行").isEqualTo("SUCCESS");

        switchClosureViaAdminApi(false);
        long before = maxLogId();
        applicationEvents.clear();

        assertThatCode(() -> rep.invoke.accept(applicationContext))
                .as("閉鎖OFFのスキップは例外を投げない").doesNotThrowAnyException();
        List<Map<String, Object>> afterFirst = logsSince(rep.jobName, before);
        assertThat(afterFirst).as("閉鎖OFFの1回目: SKIPPED がちょうど1行（本体の SUCCESS/RUNNING/FAILED は書かない）")
                .extracting(r -> r.get("status")).containsExactly("SKIPPED");
        assertThat(String.valueOf(afterFirst.get(0).get("error_message")))
                .as("SKIPPED の理由が閉鎖キーを名指しする").contains(CLOSURE_KEY);
        assertThat(applicationEvents.stream(BatchFailedEvent.class)).as("スキップは BatchFailedEvent を飛ばさない").isEmpty();

        long afterFirstId = maxLogId();
        rep.invoke.accept(applicationContext);
        assertThat(logsSince(rep.jobName, afterFirstId)).as("閉鎖OFFの2回目: 状態が変わらないので1行も書かない").isEmpty();

        switchClosureViaAdminApi(true);
        long beforeResume = maxLogId();
        rep.invoke.accept(applicationContext);
        assertThat(logsSince(rep.jobName, beforeResume))
                .as("管理APIでONに戻した次の呼び出し: RESUMED の後に本体が動いて SUCCESS")
                .extracting(r -> r.get("status")).containsExactly("RESUMED", "SUCCESS");
    }

    // =====================================================================
    // AC3: 手動実行は 409 FEATURE_DISABLED（閉鎖キーを名指し）
    // =====================================================================

    @ParameterizedTest(name = "sync={0}")
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    @ExtendedScopeClosed
    @DisplayName("(AC3) 閉鎖OFF: 範囲外 SKIP バッチの手動実行は機能別キーONでも 409 FEATURE_DISABLED・閉鎖キーを名指し・本体は走らない")
    void 閉鎖OFFで手動実行は409(boolean sync) throws Exception {
        Representative rep = Representative.OFFLINE_SYNC_CLEANUP;
        enableFeatures(rep.featureKey);
        long before = maxLogId();

        mockMvc.perform(post("/api/v1/system-admin/batch/" + rep.jobName + "/trigger")
                        .param("sync", String.valueOf(sync))
                        .with(systemAdmin()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.data.status").value("FEATURE_DISABLED"))
                .andExpect(jsonPath("$.data.message").value(org.hamcrest.Matchers.containsString(CLOSURE_KEY)));

        assertThat(logsSince(rep.jobName, before)).as("拒否した手動実行は本体も記録も走らない").isEmpty();
    }

    // =====================================================================
    // A2b-2: F 区分から切り替えた 21 件（S 13 ＋ D 8）の全件
    // =====================================================================

    /** PointCardRematch は条件付き Bean のため {@code SelfInvocationRequiresNewTransactionIT}（プロパティ ON の別コンテキスト）で検証する。 */
    static Stream<String> a2b2Switched() {
        return A2B2_SWITCHED.stream().filter(id -> !id.contains("PointCardRematchBatchService"));
    }

    @Test
    @DisplayName("(A2b-2/AC5) 切替対象は 21 件で重複がなく、全件が SKIP_WHEN_DISABLED かつ gateKeys が閉鎖キー単独")
    void 切替21件は閉鎖キー単独のSKIPである() throws Exception {
        assertThat(A2B2_SWITCHED).hasSize(21).doesNotHaveDuplicates();
        List<String> bad = new ArrayList<>();
        for (String id : A2B2_SWITCHED) {
            BackgroundFeaturePolicy policy = AnnotationUtils.findAnnotation(resolveMethod(id), BackgroundFeaturePolicy.class);
            if (policy == null || policy.mode() != BackgroundFeatureMode.SKIP_WHEN_DISABLED
                    || !Arrays.equals(policy.gateKeys(), new String[] {CLOSURE_KEY})
                    || policy.reason().isBlank()) {
                bad.add(id + " → " + (policy == null ? "（宣言なし）" : policy.mode() + " " + Arrays.toString(policy.gateKeys())));
            }
        }
        assertThat(bad).as("SKIP_WHEN_DISABLED・gateKeys={閉鎖キー} でない切替対象").isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("a2b2Switched")
    @ExtendedScopeClosed
    @DisplayName("(A2b-2/AC5) 閉鎖OFF: 本体を呼ばず SKIPPED が1行・BatchFailedEvent なし、手動実行は 409、ONに戻すと RESUMED")
    void 切替21件は閉鎖OFFで止まりONで再開する(String id) throws Exception {
        Method method = resolveMethod(id);
        Object bean = beanOrSkip(method);
        String jobName = jobNameOf(method);
        com.mannschaft.app.admin.batch.BatchEndpoint endpoint =
                AnnotationUtils.findAnnotation(method, com.mannschaft.app.admin.batch.BatchEndpoint.class);

        // 閉鎖OFF: 手動実行の拒否判定（評価器）と、@BatchEndpoint があれば管理 API の 409
        assertThat(evaluator.manualExecutionRejection(method)).as("手動実行の拒否理由").hasValueSatisfying(
                reason -> assertThat(reason).contains(CLOSURE_KEY));
        long before = maxLogId();
        if (endpoint != null) {
            mockMvc.perform(post("/api/v1/system-admin/batch/" + endpoint.name() + "/trigger")
                            .param("sync", "true")
                            .with(systemAdmin()))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.data.status").value("FEATURE_DISABLED"))
                    .andExpect(jsonPath("$.data.message").value(org.hamcrest.Matchers.containsString(CLOSURE_KEY)));
            assertThat(logsSince(jobName, before)).as("拒否した手動実行は本体も記録も走らない").isEmpty();
        }

        applicationEvents.clear();
        assertThatCode(() -> method.invoke(bean)).as("閉鎖OFFのスキップは例外を投げない").doesNotThrowAnyException();
        List<Map<String, Object>> skipped = logsSince(jobName, before);
        assertThat(skipped).as("閉鎖OFF: SKIPPED がちょうど1行（本体の SUCCESS/RUNNING/FAILED は書かない）")
                .extracting(r -> r.get("status")).containsExactly("SKIPPED");
        assertThat(String.valueOf(skipped.get(0).get("error_message"))).contains(CLOSURE_KEY);
        assertThat(applicationEvents.stream(BatchFailedEvent.class)).isEmpty();

        // ON に戻す: 次の呼び出しで RESUMED が書かれ、SKIPPED は増えない（本体の結果行は SUCCESS 等が続いてよい）
        switchClosureViaAdminApi(true);
        long beforeResume = maxLogId();
        // 本体は実データに対して動く。Flyway の seed が走らないテスト DB で本体が前提とする単一行だけを補う。
        boolean seededScanState = id.endsWith("ReservationPendingExpireBatchService#expirePendingReservations")
                && pendingExpireScanStateRepository.count() == 0;
        if (seededScanState) {
            pendingExpireScanStateRepository.saveAndFlush(
                    ReservationPendingExpireScanStateEntity.initial(java.time.Instant.now()));
        }
        try {
            method.invoke(bean);
        } finally {
            if (seededScanState) {
                pendingExpireScanStateRepository.deleteAll();
            }
        }
        List<Object> statuses = logsSince(jobName, beforeResume).stream().map(r -> r.get("status")).toList();
        assertThat(statuses).as("ONに戻した次の呼び出し: 先頭が RESUMED、SKIPPED/FAILED なし")
                .isNotEmpty().first().isEqualTo("RESUMED");
        assertThat(statuses).doesNotContain("SKIPPED", "FAILED");
    }

    private static Method resolveMethod(String id) throws ClassNotFoundException, NoSuchMethodException {
        String[] parts = id.split("#");
        return Class.forName(parts[0]).getDeclaredMethod(parts[1]);
    }

    private Object beanOrSkip(Method method) {
        Class<?> type = method.getDeclaringClass();
        Object bean = applicationContext.getBeanProvider(type).getIfAvailable();
        assertThat(bean).as(type.getSimpleName() + " の Bean（PointCard 以外は常にある）").isNotNull();
        return bean;
    }

    private static String jobNameOf(Method method) {
        com.mannschaft.app.admin.batch.BatchEndpoint endpoint =
                AnnotationUtils.findAnnotation(method, com.mannschaft.app.admin.batch.BatchEndpoint.class);
        return endpoint != null && !endpoint.name().isBlank()
                ? endpoint.name() : method.getDeclaringClass().getName() + "#" + method.getName();
    }

    // =====================================================================
    // AC4: keep-running の代表は閉鎖OFFでも動く
    // =====================================================================

    @Test
    @ExtendedScopeClosed
    @DisplayName("(AC4) 閉鎖OFFでも keep-running 代表（ChartPurgeBackfillBatchService#backfill, K1）は動き SUCCESS を書く")
    void 閉鎖OFFでもkeep代表は動く() {
        String jobName = AnnotationUtils.findAnnotation(backfillMethod(),
                com.mannschaft.app.admin.batch.BatchEndpoint.class).name();
        long before = maxLogId();

        assertThatCode(() -> applicationContext.getBean(ChartPurgeBackfillBatchService.class).backfill())
                .doesNotThrowAnyException();

        assertThat(logsSince(jobName, before)).as("閉鎖OFFでも本体が動き SUCCESS（SKIPPED ではない）")
                .extracting(r -> r.get("status")).containsExactly("SUCCESS");
    }

    // =====================================================================
    // AC5: 範囲外の消去リスナーは閉鎖OFFでも従来どおり
    // =====================================================================

    @Test
    @ExtendedScopeClosed
    @DisplayName("(AC5) 閉鎖OFFでも AccountPurgedEvent を受ける範囲外の BillingPurgeEventListener が走り billing の完了報告が SUCCESS")
    void 閉鎖OFFでも消去リスナーは走る() {
        long userId = 926_120_702L + (System.nanoTime() % 1_000_000L);
        AccountPurgeCompletionStatusEntity pending = new AccountPurgeCompletionStatusEntity();
        pending.setUserId(userId);
        pending.setEmailHash("a2".repeat(32));
        pending.setDomainName("billing");
        pending.setStatus("PENDING");
        pending.setAttemptedAt(LocalDateTime.now());
        completionStatusRepository.saveAndFlush(pending);

        try {
            new TransactionTemplate(transactionManager).executeWithoutResult(
                    tx -> eventPublisher.publishEvent(new AccountPurgedEvent(userId, "a2".repeat(32))));

            Awaitility.await("billing の完了報告が SUCCESS になる")
                    .atMost(Duration.ofSeconds(20))
                    .untilAsserted(() -> assertThat(completionStatusRepository
                            .findByUserIdAndDomainName(userId, "billing").orElseThrow().getStatus())
                            .isEqualTo("SUCCESS"));
        } finally {
            jdbc.update("DELETE FROM account_purge_completion_status WHERE user_id = ?", userId);
        }
    }

    // =====================================================================
    // 補助
    // =====================================================================

    private List<Method> outOfScopeSkipMethods() {
        Set<String> scopeIn = readScopeInPackages();
        List<Method> result = new ArrayList<>();
        for (BatchEndpointDescriptor d : batchEndpointRegistry.listAll()) {
            Method m = d.method();
            BackgroundFeaturePolicy policy = AnnotationUtils.findAnnotation(m, BackgroundFeaturePolicy.class);
            if (policy == null || policy.mode() != BackgroundFeatureMode.SKIP_WHEN_DISABLED) {
                continue;
            }
            if (!scopeIn.contains(topLevelPackage(m.getDeclaringClass().getName()))) {
                result.add(m);
            }
        }
        return result;
    }

    private static String topLevelPackage(String fqcn) {
        String rest = fqcn.substring("com.mannschaft.app.".length());
        return rest.substring(0, rest.indexOf('.'));
    }

    private static Set<String> readScopeInPackages() {
        Path path = null;
        for (Path base : List.of(Paths.get(".."), Paths.get("."))) {
            Path candidate = base.resolve(SCOPE_IN).normalize();
            if (Files.exists(candidate)) {
                path = candidate;
                break;
            }
        }
        assertThat(path).as("scope-in.txt が見つかる").isNotNull();
        Set<String> packages = new LinkedHashSet<>();
        try {
            for (String raw : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                int hash = raw.indexOf('#');
                String line = (hash >= 0 ? raw.substring(0, hash) : raw).strip();
                if (!line.isEmpty() && !line.contains("/")) {
                    packages.add(line);
                }
            }
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return packages;
    }

    private static String label(Method m) {
        return m.getDeclaringClass().getName() + "#" + m.getName();
    }

    private static Method backfillMethod() {
        try {
            return ChartPurgeBackfillBatchService.class.getDeclaredMethod("backfill");
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(e);
        }
    }

    private void enableFeatures(String... keys) {
        for (String key : keys) {
            if (!touchedFlags.containsKey(key)) {
                touchedFlags.put(key, featureFlagRepository.findByFlagKey(key).map(FeatureFlagEntity::getIsEnabled)
                        .orElse(null));
            }
        }
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, keys);
    }

    private void switchClosureViaAdminApi(boolean enabled) throws Exception {
        mockMvc.perform(put("/api/v1/system-admin/feature-flags/" + CLOSURE_KEY)
                        .with(systemAdmin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"isEnabled\":" + enabled + "}"))
                .andExpect(status().isOk());
    }

    private static RequestPostProcessor systemAdmin() {
        return user(Long.toString(SYSTEM_ADMIN_ID)).roles("SYSTEM_ADMIN");
    }

    private long maxLogId() {
        Long max = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM batch_job_logs", Long.class);
        return max == null ? 0L : max;
    }

    private String latestStatus(String jobName) {
        List<String> rows = jdbc.queryForList(
                "SELECT status FROM batch_job_logs WHERE job_name = ? ORDER BY id DESC LIMIT 1", String.class, jobName);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private List<Map<String, Object>> logsSince(String jobName, long afterId) {
        return jdbc.queryForList(
                "SELECT id, status, error_message FROM batch_job_logs WHERE job_name = ? AND id > ? ORDER BY id",
                jobName, afterId);
    }
}
