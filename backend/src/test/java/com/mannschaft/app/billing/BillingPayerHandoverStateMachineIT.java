package com.mannschaft.app.billing;

import com.mannschaft.app.admin.entity.FeatureFlagEntity;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.UserOperationErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.auth.service.PaymentApprovalStore.Binding;
import com.mannschaft.app.auth.service.UserRowLockService;
import com.mannschaft.app.support.test.RoleSeedSupport;
import com.mannschaft.app.billing.BillingPaymentGateway.CheckoutSessionInfo;
import com.mannschaft.app.billing.BillingPaymentGateway.SubscriptionSnapshot;
import com.mannschaft.app.billing.BillingPayerHandoverService.HandoverAcceptResult;
import com.mannschaft.app.billing.BillingPayerHandoverService.HandoverRequestResult;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.service.PaymentMethodService.SavedPaymentIdentity;
import com.mannschaft.app.role.entity.UserRoleEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.PaymentApprovalValkeyFixture;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/**
 * 柱③-B 請求担当引継（CMP-260901-1538・PR-2）: 引継状態機械を<b>実 MySQL</b>で検証する統合テスト。
 *
 * <p>本 IT が担うのは「モックでは嘘をつける DB 状態機械の遷移」だけである。Stripe の挙動そのもの・
 * 冪等キー文字列・List 全ページ走査は {@code BillingPayerHandoverServiceTest}（UT）が実測済みであり、
 * ここでは重複させない。{@link BillingPaymentGateway} は {@code @MockitoBean} で差し替え、
 * 返り値は設計書どおりの実値（{@code trial_end}＝旧 {@code current_period_end} 等）を用いる。</p>
 *
 * <h2>検証範囲（設計書 {@code docs/architecture/billing_payer_handover_design.md}）</h2>
 * <ul>
 *   <li>AC-27: 切替TXで旧 pointer 削除と新 pointer 作成が同一 tx で確定する（{@code active_contract_pointers} 実測）</li>
 *   <li>§3.1 P0-4: 承諾直後の {@code PENDING_HANDOVER} 契約は pointer を持たない（{@code uk_acp_slot} と衝突しない）</li>
 *   <li>§4.2: 同一契約への非終端要求は1件のみ／終端化後は再要求が通る</li>
 *   <li>AC-12: 複数 ADMIN 同時承諾の直列化（実 MySQL の行ロック）</li>
 *   <li>AC-32: FAILED 経路で {@code old_cancel_scheduled_at} が NULL へ戻る</li>
 *   <li>{@code findSwitchDueHandoverIds} が期末到達行だけを返す</li>
 * </ul>
 *
 * <p><b>生成列 {@code open_old_contract_id} + UNIQUE そのもの</b>（DDL 側の物理防衛）は、test profile が
 * {@code ddl-auto: create}＋{@code flyway.enabled: false} で Entity 由来のスキーマを作るため本 IT の
 * スキーマには存在しない。DDL 実物は
 * {@code com.mannschaft.app.billing.migration.BillingPayerHandoverFoundationFlywayIT} が Flyway を実適用して
 * 検証済みであり、本 IT はその上位にあたる<b>アプリ層の排他とその終端解除</b>を実 MySQL で押さえる。</p>
 *
 * <p><b>第一次キャッシュの罠回避</b>: クラスに {@code @Transactional} を付けず、フィクスチャ投入も検証も
 * {@link TransactionTemplate} で明示的に tx を区切り、読み出し前に {@link EntityManager#clear()} して
 * DB の実値を読む。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("柱③-B 請求担当引継: 実 MySQL 状態機械")
class BillingPayerHandoverStateMachineIT extends AbstractMySqlIntegrationTest {

    private static final long TEAM_ID = 771_204L;
    private static final long TIMEOUT_SECONDS = 20L;
    private static final String OLD_SUBSCRIPTION_REF = "sub_handover_old_it";
    private static final String NEW_SUBSCRIPTION_REF = "sub_handover_new_it";
    private static final int PRICE_JPY = 4_800;

    @Autowired private BillingPayerHandoverService handoverService;
    @Autowired private BillingPayerHandoverBatchService handoverBatchService;
    @Autowired private FeatureFlagRepository featureFlagRepository;
    @Autowired private CacheManager cacheManager;
    /** PR-4 5巡目 P1-4: 状態遷移そのものを実 DB で検証するため実 Bean を使う（モックでは何も保証されない）。 */
    @Autowired private BillingPayerHandoverTxService handoverTxService;
    @Autowired private BillingPayerHandoverActorOperations actorOperations;
    @Autowired private BillingAccessRepository billingAccessRepository;
    @Autowired private UserRowLockService userRowLockService;
    @Autowired private BillingContractRepository billingContractRepository;
    @Autowired private BillingPayerHandoverRequestRepository handoverRequestRepository;
    @Autowired private ActiveContractPointerRepository activeContractPointerRepository;
    @Autowired private TransactionTemplate transactionTemplate;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private Clock clock;
    @PersistenceContext private EntityManager entityManager;

    @MockitoBean private BillingPaymentGateway billingPaymentGateway;
    @Autowired private PaymentApprovalService paymentApprovals;
    @Autowired private PaymentApprovalStore approvalStore;

    private Long oldPayerUserId;
    private Long adminAUserId;
    private Long adminBUserId;
    private UUID oldContractId;
    private LocalDateTime oldPeriodEnd;

    @BeforeEach
    void setUp() {
        Mockito.reset(billingPaymentGateway);
        transactionTemplate.executeWithoutResult(tx -> {
            oldPayerUserId = insertUser("old-payer");
            adminAUserId = insertUser("admin-a");
            adminBUserId = insertUser("admin-b");
            grantTeamAdminRole(oldPayerUserId);
            grantTeamAdminRole(adminAUserId);
            grantTeamAdminRole(adminBUserId);

            // 秒未満を切り捨てる: MySQL の DATETIME は本フィクスチャの精度をそのまま保持しないため、
            // 切り捨てずに投入すると DB 往復で値が変わり、AC-5 の trial_end 一致検証
            // （stubGatewayForHappyPath の eq(oldEnd)）が実物と突合できなくなる。
            oldPeriodEnd = LocalDateTime.now(clock).plusDays(30).truncatedTo(ChronoUnit.SECONDS);
            oldContractId = insertOldContract(ContractStatus.ACTIVE, oldPeriodEnd, OLD_SUBSCRIPTION_REF);
            insertPointerFor(oldContractId);
            // 実装が読むのは DB に入った実値であるため、フィクスチャ側も DB 往復後の値へ揃える
            // （一次キャッシュを通すと投入前の値が返るので flush/clear してから読み直す）。
            entityManager.flush();
            entityManager.clear();
            oldPeriodEnd = billingContractRepository.findByIdAndDeletedAtIsNull(oldContractId)
                    .orElseThrow().getCurrentPeriodEnd();
        });
        stubGatewayForHappyPath();
    }

    @AfterEach
    void tearDown() {
        transactionTemplate.executeWithoutResult(tx -> {
            entityManager.createNativeQuery(
                            "DELETE FROM billing_payer_handover_requests WHERE scope_id = :scopeId")
                    .setParameter("scopeId", TEAM_ID).executeUpdate();
            entityManager.createNativeQuery(
                            "DELETE FROM active_contract_pointers WHERE scope_id = :scopeId")
                    .setParameter("scopeId", TEAM_ID).executeUpdate();
            entityManager.createNativeQuery("DELETE FROM billing_contracts WHERE scope_id = :scopeId")
                    .setParameter("scopeId", TEAM_ID).executeUpdate();
            entityManager.createNativeQuery("DELETE FROM user_roles WHERE team_id = :teamId")
                    .setParameter("teamId", TEAM_ID).executeUpdate();
            jdbc.update("DELETE FROM stripe_customers WHERE user_id = ?", adminAUserId);
            entityManager.createNativeQuery("DELETE FROM users WHERE id IN (:a, :b, :c)")
                    .setParameter("a", oldPayerUserId)
                    .setParameter("b", adminAUserId)
                    .setParameter("c", adminBUserId)
                    .executeUpdate();
        });
    }

    // ============================================================
    // AC-27: entitlement 空白ゼロ（切替TXの原子性を実テーブルで実測）
    // ============================================================

    @Test
    @DisplayName("AC-27: 切替TX後のpointerは当該スロットに1件だけ残り新契約を指す（旧CANCELLED・新ACTIVE・handover COMPLETED）")
    void executeSwitch_pointerMovesToNewContractAtomically() {
        UUID handoverId = requestAndAcceptAndComplete(adminAUserId);

        handoverService.executeSwitch(handoverId);

        BillingPayerHandoverRequestEntity handover = reloadHandover(handoverId);
        UUID newContractId = handover.getNewContractId();

        assertThat(handover.getStatus()).as("引継は COMPLETED で終端").isEqualTo(PayerHandoverStatus.COMPLETED);
        assertThat(handover.getCompletedAt()).isNotNull();
        assertThat(reloadContract(oldContractId).getStatus())
                .as("旧契約は CANCELLED").isEqualTo(ContractStatus.CANCELLED);
        assertThat(reloadContract(oldContractId).getCancelledAt()).isNotNull();
        assertThat(reloadContract(newContractId).getStatus())
                .as("新契約は PENDING_HANDOVER → ACTIVE").isEqualTo(ContractStatus.ACTIVE);
        assertThat(reloadContract(newContractId).getPspSubscriptionRef())
                .as("新契約に新サブスク参照が確定").isEqualTo(NEW_SUBSCRIPTION_REF);

        assertThat(planPointerCount())
                .as("AC-27: スロットの pointer はちょうど1件（空白ゼロ・二重付与ゼロ）").isEqualTo(1L);
        assertThat(planPointerContractId())
                .as("AC-27: 残った pointer は新契約を指す").isEqualTo(newContractId);
    }

    // ============================================================
    // §3.1 P0-4: 承諾直後は新契約が pointer を持たない（uk_acp_slot と衝突しない）
    // ============================================================

    @Test
    @DisplayName("§3.1 P0-4: 承諾直後のPENDING_HANDOVER新契約はpointerを持たず旧pointerが無傷で残る")
    void acceptHandover_doesNotCreatePointerForPendingHandoverContract() {
        HandoverRequestResult requested = handoverService.requestHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, oldContractId, oldPayerUserId);
        HandoverAcceptResult accepted = handoverService.acceptHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, requested.handoverRequestId(), adminAUserId);

        assertThat(accepted.status()).isEqualTo(PayerHandoverStatus.ACCEPTED);
        assertThat(reloadContract(accepted.newContractId()).getStatus())
                .as("新契約は PENDING_HANDOVER で先行作成される")
                .isEqualTo(ContractStatus.PENDING_HANDOVER);

        assertThat(planPointerCount())
                .as("スロットの pointer は1件のまま（新契約ぶんを張ると uk_acp_slot 違反になる）").isEqualTo(1L);
        assertThat(planPointerContractId())
                .as("旧契約の pointer が無傷で残る").isEqualTo(oldContractId);
    }

    // ============================================================
    // 承諾者の認可境界（設計書 §5.6「対象スコープの他 ADMIN」・Codex検分1巡目 P1-2）
    // ============================================================

    @Test
    @DisplayName("P1-2: 旧payer本人は自己承諾できない（requireCanManageは通るが他ADMINではないため403）")
    void acceptHandover_oldPayerCannotAcceptOwnRequest() {
        HandoverRequestResult requested = handoverService.requestHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, oldContractId, oldPayerUserId);

        // oldPayerUserId は TEAM の ADMIN ロールを持つため requireCanManage は通過する。
        // それでも「引継先候補（他 ADMIN）」ではないので承諾は拒否されなければならない
        // （自己承諾を許すと支払担当が変わらないまま SWITCHING まで進んでしまう）。
        assertThatThrownBy(() -> handoverService.acceptHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, requested.handoverRequestId(), oldPayerUserId))
                .isInstanceOf(BusinessException.class);

        BillingPayerHandoverRequestEntity handover = reloadHandover(requested.handoverRequestId());
        assertThat(handover.getStatus())
                .as("状態は REQUESTED のまま（他 ADMIN の承諾を待ち続ける）")
                .isEqualTo(PayerHandoverStatus.REQUESTED);
        assertThat(handover.getNewPayerUserId()).as("承諾者は記録されない").isNull();
        assertThat(handover.getNewContractId()).as("新契約も作られない").isNull();
        assertThat(planPointerContractId()).as("旧 pointer は無傷").isEqualTo(oldContractId);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void Billing確定トランザクションは利用者と保存カードが他の接続で保護されたまま完了する(
            boolean cardExists) throws Exception {
        String customerId = "cus_handover_lock_" + adminAUserId;
        if (cardExists) {
            jdbc.update("INSERT INTO stripe_customers (user_id, stripe_customer_id, default_payment_method, created_at) VALUES (?, ?, ?, CURRENT_TIMESTAMP)",
                    adminAUserId, customerId, "pm_before");
        }
        UUID handoverId = handoverService.requestHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, oldContractId, oldPayerUserId).handoverRequestId();
        var terms = actorOperations.validateAcceptable(EntitlementScopeKind.TEAM, TEAM_ID, handoverId, adminAUserId)
                .requireQuotedTerms();
        var binding = new Binding(adminAUserId.toString(), "session", "handover", "TEAM:" + TEAM_ID,
                handoverId.toString(), terms.monthlyJpy(), "JPY", "terms", "method");
        var observedConsumptions = new AtomicInteger();

        try (var valkey = PaymentApprovalValkeyFixture.start();
             var competingWriter = Executors.newSingleThreadExecutor()) {
            valkey.installOn(redisTemplate, () -> {
                observedConsumptions.incrementAndGet();
                Future<?> waiting = competingWriter.submit(() -> jdbc.execute((ConnectionCallback<Void>) connection -> {
                    int priorTimeout;
                    try (var query = connection.createStatement();
                         var variables = query.executeQuery("SELECT @@SESSION.innodb_lock_wait_timeout")) {
                        variables.next();
                        priorTimeout = variables.getInt(1);
                    }
                    boolean autoCommit = connection.getAutoCommit();
                    connection.setAutoCommit(false);
                    try (var settings = connection.createStatement()) {
                        settings.execute("SET SESSION innodb_lock_wait_timeout = 1");
                        try {
                            try (var actor = connection.prepareStatement(
                                    "SELECT id FROM users WHERE id = ? FOR UPDATE NOWAIT")) {
                                actor.setLong(1, adminAUserId);
                                assertThatThrownBy(() -> actor.executeQuery().close())
                                        .isInstanceOfSatisfying(SQLException.class,
                                                error -> assertThat(error.getErrorCode()).isEqualTo(3572));
                            }
                            String sql = cardExists
                                    ? "UPDATE stripe_customers SET default_payment_method = 'pm_after' WHERE user_id = ?"
                                    : """
                                      INSERT INTO stripe_customers (user_id, stripe_customer_id, created_at)
                                      VALUES (?, ?, CURRENT_TIMESTAMP)
                                      """;
                            try (var card = connection.prepareStatement(sql)) {
                                card.setLong(1, adminAUserId);
                                if (!cardExists) card.setString(2, customerId);
                                assertThatThrownBy(card::executeUpdate).isInstanceOfSatisfying(SQLException.class,
                                        error -> assertThat(error.getErrorCode()).isEqualTo(1205));
                            }
                        } finally {
                            connection.rollback();
                            settings.execute("SET SESSION innodb_lock_wait_timeout = " + priorTimeout);
                        }
                    } finally {
                        connection.setAutoCommit(autoCommit);
                    }
                    return null;
                }));
                waiting.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            });

            UUID approvalId = paymentApprovals.prepare(binding);
            assertThat(approvalStore.verify(approvalId.toString(), binding)).isTrue();
            var approval = new BillingPayerHandoverTxService.ApprovedAcceptance(approvalId, binding, terms,
                    cardExists ? new SavedPaymentIdentity(customerId, "pm_before") : null);

            if (cardExists) {
                actorOperations.transitionToAccepted(EntitlementScopeKind.TEAM, TEAM_ID, handoverId, adminAUserId, approval);
            } else {
                actorOperations.transitionToRequiresPaymentMethod(
                        EntitlementScopeKind.TEAM, TEAM_ID, handoverId, adminAUserId, approval);
            }
            assertThat(approvalStore.isConsumed(approvalId.toString(), binding)).isTrue();
        }

        assertThat(observedConsumptions).as("実承認の単回消費直前に利用者行とカード行のロックを観測する")
                .hasValue(1);
        var expected = cardExists ? PayerHandoverStatus.ACCEPTED : PayerHandoverStatus.REQUIRES_PAYMENT_METHOD;
        assertThat(reloadHandover(handoverId).getStatus()).isEqualTo(expected);
    }

    @Test
    void 承諾は古いAdminを読んだ取引でも降格後の現在権限で拒否する() {
        transactionTemplate.executeWithoutResult(tx -> RoleSeedSupport.ensureCanonical(entityManager, "DEPUTY_ADMIN"));
        UUID handoverId = handoverService.requestHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, oldContractId, oldPayerUserId).handoverRequestId();
        Mockito.clearInvocations(billingPaymentGateway);
        var acceptance = new TransactionTemplate(transactionTemplate.getTransactionManager());
        acceptance.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        var demotion = new TransactionTemplate(transactionTemplate.getTransactionManager());
        demotion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        assertThatThrownBy(() -> acceptance.executeWithoutResult(tx -> {
            assertThat(billingAccessRepository.existsAdmin(adminAUserId, EntitlementScopeKind.TEAM, TEAM_ID)).isTrue();
            demotion.executeWithoutResult(roleTx -> {
                assertThat(userRowLockService.lock(adminAUserId)).isEqualTo(UserRowLockService.UserState.ACTIVE);
                int updated = entityManager.createNativeQuery("""
                        UPDATE user_roles SET role_id = (SELECT id FROM roles WHERE name = 'DEPUTY_ADMIN')
                        WHERE user_id = :userId AND team_id = :teamId AND organization_id IS NULL
                        """).setParameter("userId", adminAUserId).setParameter("teamId", TEAM_ID).executeUpdate();
                assertThat(updated).isEqualTo(1);
            });
            assertThat(billingAccessRepository.existsAdmin(adminAUserId, EntitlementScopeKind.TEAM, TEAM_ID)).isTrue();
            actorOperations.transitionToAccepted(EntitlementScopeKind.TEAM, TEAM_ID, handoverId, adminAUserId);
        })).isInstanceOfSatisfying(BusinessException.class, failure -> assertThat(failure.getErrorCode())
                .isEqualTo(UserOperationErrorCode.UNAVAILABLE));

        assertThatThrownBy(() -> actorOperations.transitionToAccepted(
                EntitlementScopeKind.TEAM, TEAM_ID, handoverId, adminAUserId))
                .isInstanceOfSatisfying(BusinessException.class, failure -> assertThat(failure.getErrorCode())
                        .isEqualTo(EntitlementErrorCode.HANDOVER_NOT_ELIGIBLE_ACCEPTOR));
        assertThatThrownBy(() -> actorOperations.transitionToRequiresPaymentMethod(
                EntitlementScopeKind.TEAM, TEAM_ID, handoverId, adminAUserId))
                .isInstanceOfSatisfying(BusinessException.class, failure -> assertThat(failure.getErrorCode())
                        .isEqualTo(EntitlementErrorCode.HANDOVER_NOT_ELIGIBLE_ACCEPTOR));
        var handover = reloadHandover(handoverId);
        assertThat(handover.getStatus()).isEqualTo(PayerHandoverStatus.REQUESTED);
        assertThat(handover.getNewContractId()).isNull();
        assertThat(handover.getCheckoutApprovalId()).isNull();
        Mockito.verifyNoInteractions(billingPaymentGateway);
    }

    // ============================================================
    // 承諾の巻き戻しからの回復（Checkout 失敗・放棄／Codex検分1巡目 P1-3）
    // ============================================================

    @Test
    @DisplayName("P1-3: 承諾を巻き戻すと新契約はCANCELLEDされREQUESTEDへ戻り、別ADMINが再承諾できる")
    void rollbackAcceptance_allowsAnotherAdminToAcceptAgain() {
        HandoverRequestResult requested = handoverService.requestHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, oldContractId, oldPayerUserId);
        HandoverAcceptResult firstAccept = handoverService.acceptHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, requested.handoverRequestId(), adminAUserId);
        UUID abandonedContractId = firstAccept.newContractId();

        // checkout.session.expired が届いたのと同じ経路（webhook サービスが呼ぶ入口）で巻き戻す。
        handoverService.onHandoverCheckoutExpired(requested.handoverRequestId(), abandonedContractId);

        BillingPayerHandoverRequestEntity rolledBack = reloadHandover(requested.handoverRequestId());
        assertThat(rolledBack.getStatus())
                .as("再承諾の入口（REQUESTED）へ戻る").isEqualTo(PayerHandoverStatus.REQUESTED);
        assertThat(rolledBack.getNewPayerUserId()).as("承諾者の紐付けは外れる").isNull();
        assertThat(rolledBack.getNewContractId()).as("新契約の紐付けも外れる").isNull();
        assertThat(reloadContract(abandonedContractId).getStatus())
                .as("先行作成した PENDING_HANDOVER 契約は CANCELLED で破棄される")
                .isEqualTo(ContractStatus.CANCELLED);
        assertThat(planPointerCount())
                .as("旧契約の pointer は巻き添えで消えない（スロット単位 DELETE を通さないこと）")
                .isEqualTo(1L);
        assertThat(planPointerContractId())
                .as("pointer は旧契約を指したまま").isEqualTo(oldContractId);

        // 別の ADMIN が改めて承諾でき、新契約が新しい payer で作り直される。
        HandoverAcceptResult secondAccept = handoverService.acceptHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, requested.handoverRequestId(), adminBUserId);

        assertThat(secondAccept.status()).isEqualTo(PayerHandoverStatus.ACCEPTED);
        assertThat(secondAccept.newContractId())
                .as("破棄した契約を使い回さず作り直す").isNotEqualTo(abandonedContractId);
        assertThat(reloadContract(secondAccept.newContractId()).getPayerUserId())
                .as("新契約の payer は再承諾した ADMIN").isEqualTo(adminBUserId);
        assertThat(reloadHandover(requested.handoverRequestId()).getNewPayerUserId())
                .isEqualTo(adminBUserId);
    }

    @Test
    @DisplayName("P1(3巡目): Checkout作成失敗（照会は成功し不在確定）なら巻き戻り、別ADMINが承諾して自分のCustomerで照会できる")
    void checkoutFailureRollsBackAndAnotherAdminCanAcceptWithOwnCustomerLookup() {
        HandoverRequestResult requested = handoverService.requestHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, oldContractId, oldPayerUserId);

        // A の承諾: List 照会は成功して「不在」を確定させたうえで、Checkout 作成だけが失敗する。
        // 照会が成功している＝Stripe 上に何も無いことが確定しているため、巻き戻しても回収漏れは起きない。
        Mockito.when(billingPaymentGateway.createHandoverSubscriptionCheckout(
                        anyLong(), anyInt(), anyString(), any(UUID.class), any(UUID.class), any(UUID.class),
                        any(), anyString(), anyString()))
                .thenThrow(new IllegalStateException("stripe checkout failed"));
        assertThatThrownBy(() -> handoverService.acceptHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, requested.handoverRequestId(), adminAUserId))
                .isInstanceOf(IllegalStateException.class);

        BillingPayerHandoverRequestEntity rolledBack = reloadHandover(requested.handoverRequestId());
        assertThat(rolledBack.getStatus())
                .as("不在が確定しているので REQUESTED へ巻き戻す").isEqualTo(PayerHandoverStatus.REQUESTED);
        assertThat(rolledBack.getNewPayerUserId()).isNull();

        // 別 ADMIN B が承諾できる。B の回復照会は B 自身の Customer に対して行われる。
        Mockito.reset(billingPaymentGateway);
        stubGatewayForHappyPath();
        HandoverAcceptResult accepted = handoverService.acceptHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, requested.handoverRequestId(), adminBUserId);

        assertThat(accepted.status()).isEqualTo(PayerHandoverStatus.ACCEPTED);
        assertThat(accepted.checkoutUrl()).as("Bのために新しい Checkout が発行される").isNotNull();
        assertThat(reloadContract(accepted.newContractId()).getPayerUserId()).isEqualTo(adminBUserId);
        // 回復照会が B の Customer を対象に走ったことを実測する（A の Customer ではない）。
        Mockito.verify(billingPaymentGateway)
                .findHandoverSubscriptionRef(adminBUserId, requested.handoverRequestId());
        assertThat(planPointerContractId()).as("旧 pointer は終始無傷").isEqualTo(oldContractId);
    }

    // ============================================================
    // Stripe 作成有無が曖昧なまま残った承諾（Codex検分3巡目 P1）
    // ============================================================

    @Test
    @DisplayName("P1(3巡目): List照会失敗で曖昧に残ったACCEPTEDは、承諾者本人だけが再試行でき別ADMINは承諾できない")
    void ambiguousAcceptedIsRetryableOnlyByTheSameAcceptor() {
        HandoverRequestResult requested = handoverService.requestHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, oldContractId, oldPayerUserId);

        // A の承諾中に List 照会が落ちる（Stripe に作られたかどうか不明な状態で ACCEPTED が残る）。
        Mockito.when(billingPaymentGateway.findHandoverSubscriptionRef(eq(adminAUserId), any(UUID.class)))
                .thenThrow(new IllegalStateException("stripe list failed"));
        assertThatThrownBy(() -> handoverService.acceptHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, requested.handoverRequestId(), adminAUserId))
                .isInstanceOf(IllegalStateException.class);

        BillingPayerHandoverRequestEntity ambiguous = reloadHandover(requested.handoverRequestId());
        assertThat(ambiguous.getStatus())
                .as("曖昧な間は REQUESTED へ戻さない（戻すと別ADMINが承諾でき二重サブスクの窓が開く）")
                .isEqualTo(PayerHandoverStatus.ACCEPTED);
        assertThat(ambiguous.getNewPayerUserId()).as("承諾者はAに固定される").isEqualTo(adminAUserId);
        UUID contractOfA = ambiguous.getNewContractId();
        assertThat(contractOfA).isNotNull();

        // 別 ADMIN B は承諾できない（B の Customer 限定の照会では A のサブスクを発見できないため）。
        assertThatThrownBy(() -> handoverService.acceptHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, requested.handoverRequestId(), adminBUserId))
                .isInstanceOf(BusinessException.class);
        assertThat(reloadHandover(requested.handoverRequestId()).getNewPayerUserId())
                .as("Bの試行で承諾者が奪われない").isEqualTo(adminAUserId);

        // A 本人は再試行でき、同じ Customer を照会して回収できる。今度は照会が成功する。
        Mockito.reset(billingPaymentGateway);
        stubGatewayForHappyPath();
        HandoverAcceptResult retry = handoverService.acceptHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, requested.handoverRequestId(), adminAUserId);

        assertThat(retry.status()).isEqualTo(PayerHandoverStatus.ACCEPTED);
        assertThat(retry.newContractId())
                .as("新契約は作り直さず再利用する（冪等）").isEqualTo(contractOfA);
        assertThat(planPointerContractId()).as("旧 pointer は終始無傷").isEqualTo(oldContractId);
    }

    @Test
    @DisplayName("P1(4巡目): Aが戻らず期限超過した曖昧ACCEPTEDは、Stripe不在確定ならEXPIREDで終端化され再要求が通る")
    void expiredAmbiguousAcceptanceIsTerminatedWhenSubscriptionAbsent() {
        UUID handoverId = createAmbiguousAcceptance();

        // 承諾者 A は戻らないまま猶予期限（14日）を越える。
        expireHandoverRow(handoverId);

        assertThat(handoverService.findExpiredUnresolvedAcceptanceIds(clock.instant()))
                .as("期限超過の未解決承諾として検出される").contains(handoverId);

        // 照合は成功し「不在」が確定する（stubGatewayForHappyPath は Optional.empty を返す）。
        Mockito.reset(billingPaymentGateway);
        stubGatewayForHappyPath();
        boolean continued = handoverService.reconcileExpiredAcceptance(handoverId);

        assertThat(continued).as("回収するものが無いので続行しない").isFalse();
        BillingPayerHandoverRequestEntity handover = reloadHandover(handoverId);
        assertThat(handover.getStatus())
                .as("EXPIRED で終端化される").isEqualTo(PayerHandoverStatus.EXPIRED);
        assertThat(reloadContract(handover.getNewContractId()).getStatus())
                .as("先行作成した PENDING_HANDOVER 契約は破棄される")
                .isEqualTo(ContractStatus.CANCELLED);
        assertThat(planPointerContractId())
                .as("旧 pointer は無傷（旧契約の entitlement を巻き添えにしない）").isEqualTo(oldContractId);

        // 終端化により生成列のブロックが解け、同一旧契約への再要求が通る（＝課金を止める道が戻る）。
        HandoverRequestResult reRequested = handoverService.requestHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, oldContractId, oldPayerUserId);
        assertThat(reRequested.status()).isEqualTo(PayerHandoverStatus.REQUESTED);
    }

    @Test
    @DisplayName("P1(4巡目): 期限超過でもStripeに新サブスクが実在すれば回収して続行し、EXPIREDにしない")
    void expiredAmbiguousAcceptanceRecoversWhenSubscriptionExists() {
        UUID handoverId = createAmbiguousAcceptance();
        expireHandoverRow(handoverId);

        // 照合すると A の Customer に新サブスクが実在した（照会だけが落ちていたケース）。
        Mockito.reset(billingPaymentGateway);
        stubGatewayForHappyPath();
        Mockito.when(billingPaymentGateway.findHandoverSubscriptionRef(eq(adminAUserId), eq(handoverId)))
                .thenReturn(Optional.of(NEW_SUBSCRIPTION_REF));

        boolean continued = handoverService.reconcileExpiredAcceptance(handoverId);

        assertThat(continued).as("実在するので回収して続行する").isTrue();
        BillingPayerHandoverRequestEntity handover = reloadHandover(handoverId);
        assertThat(handover.getStatus())
                .as("課金される新サブスクを孤児にしないため EXPIRED にしない")
                .isEqualTo(PayerHandoverStatus.ACCEPTED);
        assertThat(handover.getPspNewSubscriptionRef())
                .as("新サブスク参照を回収して確定させる").isEqualTo(NEW_SUBSCRIPTION_REF);
        assertThat(reloadContract(handover.getNewContractId()).getStatus())
                .as("引継先契約は破棄しない").isEqualTo(ContractStatus.PENDING_HANDOVER);
    }

    @Test
    @DisplayName("P2(5巡目): 期限超過の照合でList照会自体が失敗したら状態を一切変えない（曖昧なまま終端化しない）")
    void reconcileLeavesStateUntouchedWhenLookupFails() {
        UUID handoverId = createAmbiguousAcceptance();
        expireHandoverRow(handoverId);
        UUID newContractId = reloadHandover(handoverId).getNewContractId();

        Mockito.reset(billingPaymentGateway);
        stubGatewayForHappyPath();
        Mockito.when(billingPaymentGateway.findHandoverSubscriptionRef(eq(adminAUserId), eq(handoverId)))
                .thenThrow(new IllegalStateException("stripe list failed again"));

        assertThatThrownBy(() -> handoverService.reconcileExpiredAcceptance(handoverId))
                .isInstanceOf(IllegalStateException.class);

        BillingPayerHandoverRequestEntity handover = reloadHandover(handoverId);
        assertThat(handover.getStatus())
                .as("不在を確認できていないので終端化しない").isEqualTo(PayerHandoverStatus.ACCEPTED);
        assertThat(handover.getPspNewSubscriptionRef()).as("参照も確定させない").isNull();
        assertThat(handover.getNewContractId()).as("新契約の紐付けも維持").isEqualTo(newContractId);
        assertThat(reloadContract(newContractId).getStatus())
                .as("新契約を破棄しない（次回の照合で再試行する）")
                .isEqualTo(ContractStatus.PENDING_HANDOVER);
    }

    @Test
    @DisplayName("P1(5巡目): EXPIRED確定後にcompleted webhookが遅着したら、孤児サブスクを即時取消して課金を止める")
    void lateCompletedAfterExpiryCancelsOrphanSubscription() {
        UUID handoverId = createAmbiguousAcceptance();
        expireHandoverRow(handoverId);

        // 照合時点では不在 → EXPIRED で終端化される。
        Mockito.reset(billingPaymentGateway);
        stubGatewayForHappyPath();
        handoverService.reconcileExpiredAcceptance(handoverId);
        assertThat(reloadHandover(handoverId).getStatus()).isEqualTo(PayerHandoverStatus.EXPIRED);

        // 照会と終端化の隙間で利用者が Checkout を完了しており、webhook が遅れて届く。
        handoverService.onHandoverCheckoutCompleted(handoverId, NEW_SUBSCRIPTION_REF);

        // 記録も解約もされない孤児として課金され続けるのを防ぐ（trial 中のため即時取消で無課金）。
        Mockito.verify(billingPaymentGateway)
                .cancelHandoverNewSubscription(NEW_SUBSCRIPTION_REF, handoverId);
        // 終端化済みの引継を復活させない。旧サブスクへ期末解約を予約してもいけない。
        assertThat(reloadHandover(handoverId).getStatus())
                .as("EXPIRED のまま").isEqualTo(PayerHandoverStatus.EXPIRED);
        Mockito.verify(billingPaymentGateway, Mockito.never())
                .scheduleCancelAtPeriodEndForHandover(anyString(), any(UUID.class));
        assertThat(planPointerContractId()).as("旧 pointer は無傷").isEqualTo(oldContractId);
    }

    @Test
    @DisplayName("P1(5巡目): 正常にSWITCHINGへ進んだ引継では孤児取消を行わない")
    void normalCompletionDoesNotCancelNewSubscription() {
        UUID handoverId = requestAndAcceptAndComplete(adminAUserId);

        assertThat(reloadHandover(handoverId).getStatus()).isEqualTo(PayerHandoverStatus.SWITCHING);
        Mockito.verify(billingPaymentGateway, Mockito.never())
                .cancelHandoverNewSubscription(anyString(), any(UUID.class));
    }

    @Test
    @DisplayName("P1-3(2巡目): 過去の承諾試行のexpiredが遅着しても、その後に成立した別ADMINの承諾を壊さない")
    void staleExpiredDoesNotRollBackTheCurrentAcceptance() {
        HandoverRequestResult requested = handoverService.requestHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, oldContractId, oldPayerUserId);
        HandoverAcceptResult firstAccept = handoverService.acceptHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, requested.handoverRequestId(), adminAUserId);
        UUID staleContractId = firstAccept.newContractId();

        // 承諾 A が巻き戻り、別 ADMIN の承諾 B が成立する。
        handoverService.onHandoverCheckoutExpired(requested.handoverRequestId(), staleContractId);
        HandoverAcceptResult secondAccept = handoverService.acceptHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, requested.handoverRequestId(), adminBUserId);

        // ここで承諾 A の Checkout の expired が遅れて届く（イベント元は破棄済みの staleContractId）。
        handoverService.onHandoverCheckoutExpired(requested.handoverRequestId(), staleContractId);

        BillingPayerHandoverRequestEntity handover = reloadHandover(requested.handoverRequestId());
        assertThat(handover.getStatus())
                .as("進行中の承諾Bは巻き戻らない").isEqualTo(PayerHandoverStatus.ACCEPTED);
        assertThat(handover.getNewPayerUserId())
                .as("承諾者はBのまま").isEqualTo(adminBUserId);
        assertThat(handover.getNewContractId())
                .as("Bの新契約の紐付けが維持される").isEqualTo(secondAccept.newContractId());
        assertThat(reloadContract(secondAccept.newContractId()).getStatus())
                .as("Bの新契約は PENDING_HANDOVER のまま")
                .isEqualTo(ContractStatus.PENDING_HANDOVER);
    }

    @Test
    @DisplayName("P1-3: webhook逆順（completed後にexpiredが遅着）でも確定済みのSWITCHINGは巻き戻さない")
    void rollbackAcceptance_isNoOpAfterCheckoutCompleted() {
        UUID handoverId = requestAndAcceptAndComplete(adminAUserId);
        UUID newContractId = reloadHandover(handoverId).getNewContractId();

        // checkout.session.completed が先に処理された後に expired が遅れて届いたケース。
        handoverService.onHandoverCheckoutExpired(handoverId, newContractId);

        BillingPayerHandoverRequestEntity handover = reloadHandover(handoverId);
        assertThat(handover.getStatus())
                .as("確定済みの引継は巻き戻さない").isEqualTo(PayerHandoverStatus.SWITCHING);
        assertThat(handover.getNewContractId())
                .as("新契約の紐付けは維持される").isEqualTo(newContractId);
        assertThat(reloadContract(newContractId).getStatus())
                .as("新契約は PENDING_HANDOVER のまま（CANCELLED にしない）")
                .isEqualTo(ContractStatus.PENDING_HANDOVER);
    }

    // ============================================================
    // §4.2: 非終端の要求は同一契約に1件・終端化すると再要求が通る
    // ============================================================

    @Test
    @DisplayName("§4.2: 非終端の要求がある間は再要求が拒否され、終端(COMPLETED)化すると再要求が通る")
    void requestHandover_blockedWhileOpenThenAllowedAfterTerminalStatus() {
        HandoverRequestResult first = handoverService.requestHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, oldContractId, oldPayerUserId);

        assertThatThrownBy(() -> handoverService.requestHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, oldContractId, oldPayerUserId))
                .as("非終端の要求が残っている間は HANDOVER_ALREADY_IN_PROGRESS")
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(EntitlementErrorCode.HANDOVER_ALREADY_IN_PROGRESS);

        // 状態機械を経由せず DB 側で終端へ倒す（生成列 open_old_contract_id が NULL 化される状態を作る）。
        forceStatus(first.handoverRequestId(), PayerHandoverStatus.COMPLETED);

        HandoverRequestResult second = handoverService.requestHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, oldContractId, oldPayerUserId);

        assertThat(second.handoverRequestId()).isNotEqualTo(first.handoverRequestId());
        assertThat(reloadHandover(second.handoverRequestId()).getStatus())
                .as("終端化後の再要求は REQUESTED で成立する").isEqualTo(PayerHandoverStatus.REQUESTED);
        assertThat(openRequestCount(oldContractId))
                .as("非終端の要求は常に1件だけ").isEqualTo(1L);
    }

    // ============================================================
    // AC-12: 複数 ADMIN 同時承諾の直列化（実 MySQL 行ロック）
    // ============================================================

    @Test
    @DisplayName("AC-12: 2人のADMINが同時に承諾しても成功は1回だけで状態は二重遷移しない")
    void acceptHandover_concurrentAdminsSerializeToSingleSuccess() throws Exception {
        HandoverRequestResult requested = handoverService.requestHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, oldContractId, oldPayerUserId);
        UUID handoverId = requested.handoverRequestId();

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<HandoverAcceptResult> a = executor.submit(() -> {
                start.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                return handoverService.acceptHandover(
                        EntitlementScopeKind.TEAM, TEAM_ID, handoverId, adminAUserId);
            });
            Future<HandoverAcceptResult> b = executor.submit(() -> {
                start.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                return handoverService.acceptHandover(
                        EntitlementScopeKind.TEAM, TEAM_ID, handoverId, adminBUserId);
            });
            start.countDown();

            List<HandoverAcceptResult> succeeded = new ArrayList<>();
            List<Throwable> failed = new ArrayList<>();
            for (Future<HandoverAcceptResult> future : List.of(a, b)) {
                try {
                    succeeded.add(future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
                } catch (java.util.concurrent.ExecutionException e) {
                    failed.add(e.getCause());
                }
            }

            assertThat(succeeded).as("AC-12: 承諾の成功はちょうど1回").hasSize(1);
            assertThat(failed).as("もう一方は業務例外で弾かれる").hasSize(1);
            assertThat(failed.get(0)).isInstanceOf(BusinessException.class);

            BillingPayerHandoverRequestEntity handover = reloadHandover(handoverId);
            assertThat(handover.getStatus()).isEqualTo(PayerHandoverStatus.ACCEPTED);
            assertThat(handover.getNewPayerUserId())
                    .as("新 payer は勝者1名に確定する")
                    .isIn(adminAUserId, adminBUserId);
            assertThat(handover.getNewContractId())
                    .as("新契約は1本だけ作られる（勝者の結果と一致）")
                    .isEqualTo(succeeded.get(0).newContractId());
            assertThat(contractCountByHandoverRequestId(handoverId))
                    .as("PENDING_HANDOVER 契約が二重に作られていない").isEqualTo(1L);
            assertThat(planPointerCount()).as("承諾段階では pointer は旧のまま1件").isEqualTo(1L);
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    @DisplayName("checkout完了と夜間照合が重なっても旧予約と引継状態が整合する")
    void checkoutCompletionAndNightlyReconcileOverlap() throws Exception {
        HandoverRequestResult requested = handoverService.requestHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, oldContractId, oldPayerUserId);
        UUID handoverId = requested.handoverRequestId();
        HandoverAcceptResult accepted = handoverService.acceptHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, handoverId, adminAUserId);
        assertThat(reloadHandover(handoverId).getStatus()).isEqualTo(PayerHandoverStatus.ACCEPTED);

        CountDownLatch eventAtGateway = new CountDownLatch(1);
        CountDownLatch releaseEvent = new CountDownLatch(1);
        CountDownLatch batchAtGateway = new CountDownLatch(1);
        AtomicReference<Thread> eventThread = new AtomicReference<>();
        AtomicBoolean cancelScheduled = new AtomicBoolean(false);
        Instant oldEnd = oldPeriodEndInstant();
        Mockito.doAnswer(invocation -> {
            if (Thread.currentThread() == eventThread.get()) {
                eventAtGateway.countDown();
                if (!releaseEvent.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("イベント側の待機解除がタイムアウトしました");
                }
            }
            cancelScheduled.set(true);
            return oldEnd;
        }).when(billingPaymentGateway).scheduleCancelAtPeriodEndForHandover(
                eq(OLD_SUBSCRIPTION_REF), eq(handoverId));
        Mockito.doAnswer(invocation -> {
            batchAtGateway.countDown();
            return new SubscriptionSnapshot(OLD_SUBSCRIPTION_REF, "active", cancelScheduled.get(),
                    oldEnd.minusSeconds(30L * 86_400L), oldEnd, null);
        }).when(billingPaymentGateway).retrieveSubscription(OLD_SUBSCRIPTION_REF);

        String paymentFlag = "FEATURE_BILLING_PAYMENT_ENABLED";
        Optional<FeatureFlagEntity> originalFlag = featureFlagRepository.findByFlagKey(paymentFlag);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, paymentFlag);
            Future<?> event = executor.submit(() -> {
                eventThread.set(Thread.currentThread());
                handoverService.onHandoverCheckoutCompleted(handoverId, NEW_SUBSCRIPTION_REF);
            });
            assertThat(eventAtGateway.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    .as("イベントが旧予約の直前まで進む").isTrue();
            BillingPayerHandoverRequestEntity pending = reloadHandover(handoverId);
            assertThat(pending.getStatus()).isEqualTo(PayerHandoverStatus.SWITCHING);
            assertThat(pending.getPspNewSubscriptionRef()).isEqualTo(NEW_SUBSCRIPTION_REF);
            assertThat(pending.getOldCancelScheduledAt()).isNull();
            assertThat(handoverService.findOldCancelScheduleUnconfirmedIds()).contains(handoverId);

            Future<?> batch = executor.submit(handoverBatchService::runPayerHandoverNightlyReconcile);
            assertThat(batchAtGateway.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    .as("夜間バッチが旧サブスク照合に到達する").isTrue();
            batch.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertThat(reloadHandover(handoverId).getOldCancelScheduledAt())
                    .as("イベント待機中に夜間照合が予約を記録する").isNotNull();
            assertThat(cancelScheduled.get()).isTrue();
            assertThat(event.isDone()).as("夜間照合の間イベントは待機中").isFalse();

            releaseEvent.countDown();
            event.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

            BillingPayerHandoverRequestEntity result = reloadHandover(handoverId);
            assertThat(result.getStatus()).isEqualTo(PayerHandoverStatus.SWITCHING);
            assertThat(result.getPspNewSubscriptionRef()).isEqualTo(NEW_SUBSCRIPTION_REF);
            assertThat(result.getOldCancelScheduledAt()).isNotNull();
            assertThat(reloadContract(oldContractId).getStatus()).isEqualTo(ContractStatus.ACTIVE);
            assertThat(reloadContract(accepted.newContractId()).getStatus()).isEqualTo(ContractStatus.PENDING_HANDOVER);
            assertThat(planPointerCount()).isEqualTo(1L);
            assertThat(planPointerContractId()).isEqualTo(oldContractId);

            handoverService.onHandoverCheckoutCompleted(handoverId, NEW_SUBSCRIPTION_REF);
            handoverService.reconcileOldCancelSchedule(handoverId);
            assertThat(reloadHandover(handoverId).getStatus()).isEqualTo(PayerHandoverStatus.SWITCHING);
            assertThat(planPointerCount()).isEqualTo(1L);
            assertThat(planPointerContractId()).isEqualTo(oldContractId);
            Mockito.verify(billingPaymentGateway, Mockito.times(2))
                    .scheduleCancelAtPeriodEndForHandover(OLD_SUBSCRIPTION_REF, handoverId);
        } finally {
            releaseEvent.countDown();
            executor.shutdownNow();
            try {
                assertThat(executor.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                        .as("並行処理が終了する").isTrue();
            } finally {
                originalFlag.ifPresentOrElse(featureFlagRepository::save,
                        () -> featureFlagRepository.findByFlagKey(paymentFlag).ifPresent(featureFlagRepository::delete));
                FeatureFlagTestSupport.clearFlagCaches(cacheManager);
            }
        }
    }

    // ============================================================
    // AC-32: FAILED 経路の後始末（old_cancel_scheduled_at の NULL 復帰）
    // ============================================================

    @Test
    @DisplayName("AC-32: pending_setup_intent未解決の切替はFAILED確定しold_cancel_scheduled_atがNULLへ戻る")
    void executeSwitch_failedPathClearsOldCancelScheduledAt() {
        UUID handoverId = requestAndAcceptAndComplete(adminAUserId);

        assertThat(reloadHandover(handoverId).getOldCancelScheduledAt())
                .as("承諾確定時点では旧サブスクの期末解約予約時刻が入っている").isNotNull();

        // 旧期末到達時点でも SCA/3DS が未解決のまま、という Stripe 実物の状態にする。
        Mockito.when(billingPaymentGateway.retrieveSubscription(NEW_SUBSCRIPTION_REF))
                .thenReturn(new SubscriptionSnapshot(NEW_SUBSCRIPTION_REF, "trialing", false,
                        clock.instant(), oldPeriodEndInstant(), "seti_unresolved_it"));

        handoverService.executeSwitch(handoverId);

        BillingPayerHandoverRequestEntity handover = reloadHandover(handoverId);
        assertThat(handover.getStatus()).as("引継は FAILED で終端").isEqualTo(PayerHandoverStatus.FAILED);
        assertThat(handover.getOldCancelScheduledAt())
                .as("AC-32: 旧サブスクの差し戻しと対で NULL クリアされる").isNull();
        assertThat(reloadContract(handover.getNewContractId()).getStatus())
                .as("新契約（PENDING_HANDOVER）は無効化される").isEqualTo(ContractStatus.CANCELLED);
        assertThat(reloadContract(oldContractId).getStatus())
                .as("旧契約は無傷で継続").isEqualTo(ContractStatus.ACTIVE);
        assertThat(planPointerContractId())
                .as("pointer は旧契約のまま（利用者影響ゼロ）").isEqualTo(oldContractId);
    }

    // ============================================================
    // findSwitchDueHandoverIds
    // ============================================================

    @Test
    @DisplayName("findSwitchDueHandoverIds: SWITCHINGかつ旧期末到達済みの行だけを返す")
    void findSwitchDueHandoverIds_returnsOnlyPeriodEndReachedRows() {
        UUID dueHandoverId = requestAndAcceptAndComplete(adminAUserId);

        // 期末未到達の SWITCHING 行（別契約）を隣に置く。
        UUID futureContractId = transactionTemplate.execute(tx ->
                insertOldContract(ContractStatus.ACTIVE, LocalDateTime.now(clock).plusDays(45),
                        OLD_SUBSCRIPTION_REF + "_future"));
        UUID notDueHandoverId = transactionTemplate.execute(tx ->
                handoverRequestRepository.save(BillingPayerHandoverRequestEntity.builder()
                        .oldContractId(futureContractId)
                        .scopeKind(EntitlementScopeKind.TEAM)
                        .scopeId(TEAM_ID)
                        .oldPayerUserId(oldPayerUserId)
                        .newPayerUserId(adminBUserId)
                        .status(PayerHandoverStatus.SWITCHING)
                        .requestedAt(clock.instant())
                        .expiresAt(clock.instant().plusSeconds(86_400L))
                        .build()).getId());

        // 旧期末に到達させる（切替の発火条件は「旧 current_period_end に到達したか」のみ・AC-27/R2-P1-2）。
        transactionTemplate.executeWithoutResult(tx -> {
            entityManager.clear();
            BillingContractEntity contract = billingContractRepository
                    .findByIdAndDeletedAtIsNull(oldContractId).orElseThrow();
            contract.setCurrentPeriodEnd(LocalDateTime.now(clock).minusMinutes(1));
            billingContractRepository.save(contract);
        });

        List<UUID> due = handoverService.findSwitchDueHandoverIds(clock.instant());

        assertThat(due).as("期末到達済みの SWITCHING 行は抽出される").contains(dueHandoverId);
        assertThat(due).as("期末未到達の SWITCHING 行は抽出されない").doesNotContain(notDueHandoverId);
    }

    // ============================================================
    // PR-4 Codex検分5巡目 P1-4: 失敗確定の後始末を【本番メソッドを通し実 DB の状態で】固定する
    //
    // 5巡連続で「モックした呼出順の検証は状態遷移の正しさを何一つ保証しない」と指摘された箇所である。
    // ここでは Tx 層の実 Bean を呼び、遷移後の行・契約・要求件数を DB から読み直して検証する
    // （SQL 直叩きで状態を作らない＝本番経路の欠陥を隠さない）。
    // ============================================================

    @Test
    @DisplayName("P1-4: 後始末が未了（finalizeFailure 未到達）の間は FAILING_CLEANUP が維持され、"
            + "夜次の回収対象に入り、同一契約への新規要求も塞がれ続ける")
    void failingCleanupIsRetainedUntilCleanupSucceeds() {
        UUID handoverRequestId = requestAndAcceptAndComplete(adminAUserId);

        // 失敗確定の権利だけを取る（Stripe 後始末が落ちた直後と同じ実状態）。
        // 外側で TX を張らない（本番メソッド自身の境界を測るため。上の同名の理由と同じ）。
        boolean claimed = handoverTxService.markFailedPendingCleanup(
                handoverRequestId, BillingPayerHandoverService.SWITCH_TARGET_STATUSES, true, true);
        assertThat(claimed).isTrue();

        assertThat(reloadHandover(handoverRequestId).getStatus())
                .as("後始末が終わるまで終端化しないこと")
                .isEqualTo(PayerHandoverStatus.FAILING_CLEANUP);
        assertThat(handoverService.findFailureCleanupBacklogIds())
                .as("FAILING_CLEANUP は状態だけを根拠に夜次へ拾われること（5巡目 P1-1）")
                .contains(handoverRequestId);
        assertThat(openRequestCount(oldContractId))
                .as("非終端として数えられ、同一契約への新規要求を塞ぎ続けること")
                .isEqualTo(1L);
        assertThatThrownBy(() -> handoverService.requestHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, oldContractId, oldPayerUserId))
                .as("後始末未了の間は通常の作成入口からも新規要求を作れないこと")
                .isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("P1-4: finalizeFailure は【FAILED 化・新契約の CANCELLED 化・AC-20 再要求の作成】を"
            + "1つの TX でまとめて確定する")
    void finalizeFailureAtomicallyTerminatesAndCreatesRenewal() {
        UUID handoverRequestId = requestAndAcceptAndComplete(adminAUserId);
        UUID newContractId = reloadHandover(handoverRequestId).getNewContractId();
        assertThat(newContractId).isNotNull();

        // ★【外側で TX を張らずに本番メソッドを呼ぶ】。
        //   TransactionTemplate で包むと、テストが自分自身のトランザクションを測ってしまい、
        //   finalizeFailure から @Transactional が消えても緑のままになる（本リポジトリの既知の罠）。
        //   境界そのものを測る以上、TX は本番メソッド側にだけ張らせる。
        handoverTxService.markFailedPendingCleanup(
                handoverRequestId, BillingPayerHandoverService.SWITCH_TARGET_STATUSES, true, true);
        boolean finalized = handoverTxService.finalizeFailure(handoverRequestId, true);

        assertThat(finalized).isTrue();
        BillingPayerHandoverRequestEntity finalizedRow = reloadHandover(handoverRequestId);
        assertThat(finalizedRow.getStatus())
                .as("後始末の成功を確認して初めて FAILED へ終端化すること")
                .isEqualTo(PayerHandoverStatus.FAILED);
        assertThat(finalizedRow.getOldCancelScheduledAt())
                .as("AC-32: 差し戻しと対で old_cancel_scheduled_at を NULL クリアすること")
                .isNull();
        assertThat(reloadContract(newContractId).getStatus())
                .as("先行作成した PENDING_HANDOVER 契約が無効化されること")
                .isEqualTo(ContractStatus.CANCELLED);

        // ★AC-20: 死んだ要求 ID へ誘導しないため、承諾可能な【新しい要求】が同じ TX で作られている。
        List<BillingPayerHandoverRequestEntity> open = transactionTemplate.execute(tx -> {
            entityManager.clear();
            return handoverRequestRepository.findByOldContractIdAndStatusNotIn(
                    oldContractId, BillingPayerHandoverTxService.TERMINAL_STATUSES);
        });
        assertThat(open).as("再要求がちょうど1件作られること").hasSize(1);
        assertThat(open.get(0).getId())
                .as("元要求とは別の、新しい要求であること").isNotEqualTo(handoverRequestId);
        assertThat(open.get(0).getStatus())
                .as("再要求は承諾可能な REQUESTED であること")
                .isEqualTo(PayerHandoverStatus.REQUESTED);
    }

    @Test
    @DisplayName("P1-4: 要求後に旧期末が迫った場合、承諾は拒否され新契約も作られない（猶予不足の確定拒否）")
    void acceptanceIsRejectedWhenPeriodEndHeadroomIsInsufficient() {
        HandoverRequestResult requested = handoverService.requestHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, oldContractId, oldPayerUserId);

        // 要求は14日間有効なので、その間に旧期末が近づく（承諾時に猶予が失われる）ことは実際に起こる。
        transactionTemplate.executeWithoutResult(tx -> {
            entityManager.clear();
            BillingContractEntity contract = billingContractRepository
                    .findByIdAndDeletedAtIsNull(oldContractId).orElseThrow();
            contract.setCurrentPeriodEnd(LocalDateTime.now(clock).plusHours(2));
            billingContractRepository.save(contract);
        });

        assertThatThrownBy(() -> handoverService.acceptHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, requested.handoverRequestId(), adminAUserId))
                .as("猶予不足の承諾は拒否されること")
                .isInstanceOf(BusinessException.class);

        assertThat(reloadHandover(requested.handoverRequestId()).getStatus())
                .as("拒否された承諾は ACCEPTED にならないこと")
                .isEqualTo(PayerHandoverStatus.REQUESTED);
        assertThat(contractCountByHandoverRequestId(requested.handoverRequestId()))
                .as("新契約（PENDING_HANDOVER）も作られないこと")
                .isZero();
    }

    // ============================================================
    // フロー・フィクスチャのヘルパ
    // ============================================================

    /** 要求 → 承諾 → {@code checkout.session.completed} まで進め、{@code SWITCHING} 状態の引継 ID を返す。 */
    private UUID requestAndAcceptAndComplete(Long newPayerUserId) {
        HandoverRequestResult requested = handoverService.requestHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, oldContractId, oldPayerUserId);
        handoverService.acceptHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, requested.handoverRequestId(), newPayerUserId);
        handoverService.onHandoverCheckoutCompleted(requested.handoverRequestId(), NEW_SUBSCRIPTION_REF);
        assertThat(reloadHandover(requested.handoverRequestId()).getStatus())
                .as("承諾確定で SWITCHING へ進む").isEqualTo(PayerHandoverStatus.SWITCHING);
        return requested.handoverRequestId();
    }

    /**
     * Stripe ポートの返り値を設計書どおりの実値で固定する。
     *
     * <p>新サブスクは {@code trial_end}＝旧 {@code current_period_end} の {@code trialing}、
     * 旧サブスクは承諾確定時に {@code cancel_at_period_end=true} が設定済み、という正常系の実物を表す。</p>
     */
    private void stubGatewayForHappyPath() {
        Instant oldEnd = oldPeriodEndInstant();
        Mockito.when(billingPaymentGateway.hasUsablePaymentMethod(anyLong())).thenReturn(true);
        Mockito.when(billingPaymentGateway.findHandoverSubscriptionRef(anyLong(), any(UUID.class)))
                .thenReturn(Optional.empty());
        Mockito.when(billingPaymentGateway.createHandoverSubscriptionCheckout(
                        anyLong(), anyInt(), anyString(), any(UUID.class), any(UUID.class), any(UUID.class),
                        eq(oldEnd), anyString(), anyString()))
                .thenReturn(new CheckoutSessionInfo(
                        "cs_test_handover_it", "https://checkout.stripe.test/cs_test_handover_it"));
        Mockito.when(billingPaymentGateway.scheduleCancelAtPeriodEndForHandover(
                eq(OLD_SUBSCRIPTION_REF), any(UUID.class))).thenReturn(oldEnd);
        // 新サブスク: trial 中・SCA 解決済み（pending_setup_intent なし）。
        Mockito.when(billingPaymentGateway.retrieveSubscription(NEW_SUBSCRIPTION_REF))
                .thenReturn(new SubscriptionSnapshot(NEW_SUBSCRIPTION_REF, "trialing", false,
                        clock.instant(), oldEnd, null));
        // 旧サブスク: 期末解約予約済み・現サイクルは旧期末で終わる（期末境界越えなし）。
        Mockito.when(billingPaymentGateway.retrieveSubscription(OLD_SUBSCRIPTION_REF))
                .thenReturn(new SubscriptionSnapshot(OLD_SUBSCRIPTION_REF, "active", true,
                        oldEnd.minusSeconds(30L * 86_400L), oldEnd, null));
    }

    /**
     * 「A が承諾したが List 照会に失敗し、Stripe 上の作成有無が曖昧なまま ACCEPTED が残った」状態を作る。
     */
    private UUID createAmbiguousAcceptance() {
        HandoverRequestResult requested = handoverService.requestHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, oldContractId, oldPayerUserId);
        Mockito.when(billingPaymentGateway.findHandoverSubscriptionRef(eq(adminAUserId), any(UUID.class)))
                .thenThrow(new IllegalStateException("stripe list failed"));
        assertThatThrownBy(() -> handoverService.acceptHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, requested.handoverRequestId(), adminAUserId))
                .isInstanceOf(IllegalStateException.class);
        assertThat(reloadHandover(requested.handoverRequestId()).getStatus())
                .isEqualTo(PayerHandoverStatus.ACCEPTED);
        return requested.handoverRequestId();
    }

    @Test
    @DisplayName("CMP-260909-0304: 期限切れの承諾試行は HANDOVER_EXPIRED を返しつつ、EXPIRED への確定がコミットされる")
    void expiredAcceptAttemptCommitsExpiredStatus() {
        stubGatewayForHappyPath();
        HandoverRequestResult requested = handoverService.requestHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, oldContractId, oldPayerUserId);
        expireHandoverRow(requested.handoverRequestId());

        assertThatThrownBy(() -> handoverService.acceptHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, requested.handoverRequestId(), adminAUserId))
                .isInstanceOfSatisfying(BusinessException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo(EntitlementErrorCode.HANDOVER_EXPIRED));

        // コミット後の行を実 DB から読み直す（一次キャッシュを捨てる）。
        assertThat(reloadHandover(requested.handoverRequestId()).getStatus())
                .as("EXPIRED が巻き戻らず永続化される").isEqualTo(PayerHandoverStatus.EXPIRED);

        // 終端化により同一契約への再要求が塞がれない。
        HandoverRequestResult again = handoverService.requestHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, oldContractId, oldPayerUserId);
        assertThat(again.handoverRequestId()).isNotEqualTo(requested.handoverRequestId());
    }

    @Test
    @DisplayName("CMP-260909-0304 P1: 期限超過でもACCEPTED以降の承諾試行はEXPIREDに確定せず、Stripe照合の経路へ委ねる")
    void expiredAcceptAttemptDoesNotExpireAcceptedRow() {
        UUID handoverId = createAmbiguousAcceptance();
        expireHandoverRow(handoverId);

        // 本人の再試行は状態検証を通り（期限切れで EXPIRED に化けない）、Stripe 照会の失敗がそのまま出る。
        assertThatThrownBy(() -> handoverService.acceptHandover(
                EntitlementScopeKind.TEAM, TEAM_ID, handoverId, adminAUserId))
                .isInstanceOf(IllegalStateException.class);

        assertThat(reloadHandover(handoverId).getStatus())
                .as("Stripe に新サブスクがありうる ACCEPTED を EXPIRED に確定しない")
                .isEqualTo(PayerHandoverStatus.ACCEPTED);
    }

    /** 猶予期限を過去にずらし「承諾者が戻らないまま期限を越えた」状況を作る。 */
    private void expireHandoverRow(UUID handoverRequestId) {
        transactionTemplate.executeWithoutResult(tx -> {
            entityManager.clear();
            BillingPayerHandoverRequestEntity handover =
                    handoverRequestRepository.findById(handoverRequestId).orElseThrow();
            handover.setExpiresAt(clock.instant().minusSeconds(60));
            handoverRequestRepository.save(handover);
        });
    }

    private Instant oldPeriodEndInstant() {
        return oldPeriodEnd.atZone(clock.getZone()).toInstant();
    }

    private Long insertUser(String suffix) {
        UserEntity user = UserEntity.builder()
                .email("payer-handover-" + suffix + "-" + System.nanoTime() + "@example.com")
                .lastName("引継").firstName(suffix).displayName("引継 " + suffix)
                .status(UserEntity.UserStatus.ACTIVE).locale("ja").timezone("Asia/Tokyo")
                .isSearchable(true).build();
        entityManager.persist(user);
        entityManager.flush();
        return user.getId();
    }

    private void grantTeamAdminRole(Long userId) {
        RoleSeedSupport.ensureCanonical(entityManager, "ADMIN");
        entityManager.flush();
        Number roleId = (Number) entityManager
                .createNativeQuery("SELECT id FROM roles WHERE name = 'ADMIN'").getSingleResult();
        entityManager.persist(UserRoleEntity.builder()
                .userId(userId).roleId(roleId.longValue()).teamId(TEAM_ID).build());
        entityManager.flush();
    }

    private UUID insertOldContract(
            ContractStatus status, LocalDateTime currentPeriodEnd, String subscriptionRef) {
        return billingContractRepository.save(BillingContractEntity.builder()
                .scopeKind(EntitlementScopeKind.TEAM)
                .scopeId(TEAM_ID)
                .contractKind(ContractKind.PLAN)
                .planKey("FULL")
                .status(status)
                .priceJpySnapshot(PRICE_JPY)
                .contractedAt(LocalDateTime.now(clock).minusDays(30))
                .currentPeriodEnd(currentPeriodEnd)
                .createdBy(oldPayerUserId)
                .payerUserId(oldPayerUserId)
                .pspSubscriptionRef(subscriptionRef)
                .build()).getId();
    }

    private void insertPointerFor(UUID contractId) {
        activeContractPointerRepository.saveAndFlush(ActiveContractPointerEntity.builder()
                .scopeKind(EntitlementScopeKind.TEAM)
                .scopeId(TEAM_ID)
                .contractKind(ContractKind.PLAN)
                .addonFeatureKey("")
                .contractId(contractId)
                .build());
    }

    // ============================================================
    // DB 実値の読み出し（第一次キャッシュを避けて必ず DB から読む）
    // ============================================================

    private BillingPayerHandoverRequestEntity reloadHandover(UUID handoverRequestId) {
        return transactionTemplate.execute(tx -> {
            entityManager.clear();
            return handoverRequestRepository.findById(handoverRequestId).orElseThrow();
        });
    }

    private BillingContractEntity reloadContract(UUID contractId) {
        return transactionTemplate.execute(tx -> {
            entityManager.clear();
            return billingContractRepository.findByIdAndDeletedAtIsNull(contractId).orElseThrow();
        });
    }

    private long planPointerCount() {
        return transactionTemplate.execute(tx -> {
            entityManager.clear();
            Number count = (Number) entityManager.createNativeQuery("""
                            SELECT COUNT(*) FROM active_contract_pointers
                             WHERE scope_kind = 'TEAM' AND scope_id = :scopeId
                               AND contract_kind = 'PLAN' AND addon_feature_key = ''
                            """)
                    .setParameter("scopeId", TEAM_ID).getSingleResult();
            return count.longValue();
        });
    }

    private UUID planPointerContractId() {
        return transactionTemplate.execute(tx -> {
            entityManager.clear();
            return activeContractPointerRepository
                    .findByScopeKindAndScopeIdAndContractKindAndAddonFeatureKey(
                            EntitlementScopeKind.TEAM, TEAM_ID, ContractKind.PLAN, "")
                    .orElseThrow().getContractId();
        });
    }

    private long openRequestCount(UUID contractId) {
        return transactionTemplate.execute(tx -> {
            entityManager.clear();
            return (long) handoverRequestRepository.findByOldContractIdAndStatusNotIn(
                    contractId, BillingPayerHandoverTxService.TERMINAL_STATUSES).size();
        });
    }

    private long contractCountByHandoverRequestId(UUID handoverRequestId) {
        return transactionTemplate.execute(tx -> {
            entityManager.clear();
            Number count = (Number) entityManager.createNativeQuery("""
                            SELECT COUNT(*) FROM billing_contracts
                             WHERE handover_request_id = UNHEX(:hex)
                            """)
                    .setParameter("hex", hex(handoverRequestId)).getSingleResult();
            return count.longValue();
        });
    }

    /** 状態機械を経由せず DB 側で status を書き換える（終端化による生成列 NULL 化の再現）。 */
    private void forceStatus(UUID handoverRequestId, PayerHandoverStatus status) {
        transactionTemplate.executeWithoutResult(tx ->
                entityManager.createNativeQuery("""
                                UPDATE billing_payer_handover_requests
                                   SET status = :status, updated_at = NOW(6)
                                 WHERE id = UNHEX(:hex)
                                """)
                        .setParameter("status", status.name())
                        .setParameter("hex", hex(handoverRequestId))
                        .executeUpdate());
    }

    private static String hex(UUID id) {
        return id.toString().replace("-", "").toUpperCase(java.util.Locale.ROOT);
    }
}
