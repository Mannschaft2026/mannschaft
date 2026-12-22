package com.mannschaft.app.social;

import com.mannschaft.app.auth.dto.RequestWithdrawalRequest;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.service.UserService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.GlobalExceptionHandler;
import com.mannschaft.app.common.visibility.FollowBatchService;
import com.mannschaft.app.gdpr.dto.RetryResultResponse;
import com.mannschaft.app.gdpr.service.AccountPurgeService;
import com.mannschaft.app.gdpr.service.GdprPurgeRetryFacade;
import com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy;
import com.mannschaft.app.social.service.FollowService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;

/**
 * CMP-261008-1704 試練（PR-A / BE①）: 退会確定（30 日後の物理削除）と休眠経路の即時匿名化で、フォロー行が片付き、
 * 片付く前でも FOLLOWERS_ONLY が読めないこと（軍議案 §1.2 / §2.3 高1、AC-20a / AC-20b、殿の補正 高1 の AC-20c）。
 *
 * <p>物理削除は {@link AccountPurgeService#purgeExpiredAccounts()} を直接起動する。完了ステータスは {@code SUCCESS}
 * （殿の補正 中1）。social ドメインは {@code purgeTargetDomains} に {@code "social"} として登録され、
 * {@code SocialAnonymizationEventListener#onAccountPurged} が両方向のフォローを削除する。</p>
 */
@Isolated
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261008-1704 退会確定・即時匿名化とフォロー行（試練）")
class FollowAccountPurgeIT extends AbstractMySqlIntegrationTest {

    private static final String DOMAIN = "social";

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @Autowired
    private UserService userService;
    @Autowired
    private AccountPurgeService accountPurgeService;
    @Autowired
    private GdprPurgeRetryFacade retryFacade;
    @Autowired
    private FollowService followService;
    @Autowired
    private PlatformAccountAffiliationPolicy platformAccountAffiliationPolicy;
    @Autowired
    private ObjectProvider<FollowBatchService> followBatchService;
    @Autowired
    @Qualifier("purge-pool")
    private Executor purgeExecutor;
    @PersistenceContext
    private EntityManager em;

    private final List<Long> users = new ArrayList<>();
    private final List<String> triggers = new ArrayList<>();
    private Long a;
    private Long f;
    private Long bystander;

    @BeforeEach
    void setUp() {
        awaitIdle(purgeExecutor);
        a = createUser("author");
        f = createUser("follower");
        bystander = createUser("bystander");
        insertFollow(f, a);
        insertFollow(a, f);
        insertFollow(bystander, f); // 無関係のフォローは残る
        assertThat(readable(f, a)).as("前提: 退会前は読める").containsExactly(a);
    }

    @AfterEach
    void tearDown() throws Exception {
        awaitIdle(purgeExecutor);
        for (String trigger : triggers) {
            executeAsRoot("DROP TRIGGER IF EXISTS " + trigger);
        }
        String ids = users.stream().map(String::valueOf).reduce((x, y) -> x + "," + y).orElseThrow();
        jdbc.update("DELETE FROM follows WHERE (follower_type = 'USER' AND follower_id IN (" + ids + ")) "
                + "OR (followed_type = 'USER' AND followed_id IN (" + ids + "))");
        jdbc.update("DELETE FROM account_purge_completion_status WHERE user_id IN (" + ids + ")");
        jdbc.update("DELETE FROM users WHERE id IN (" + ids + ")");
    }

    @Test
    @DisplayName("AC-20a: 物理削除の直後から P は F に見えず follow(A) は 404。リスナーが終わればフォロー行は両方向とも無く、social の完了は SUCCESS")
    void ac20a_退会確定() {
        expireWithdrawal(a);

        accountPurgeService.purgeExpiredAccounts();

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE id = ?", Long.class, a))
                .as("前提: users は物理削除済み").isZero();
        assertThat(readable(f, a)).as("削除直後（リスナー前）でも読めない").isEmpty();
        assertFollow404(f, a);
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            assertThat(countFollowsOf(a)).as("A に関わるフォロー行は両方向とも無い").isZero();
            assertThat(countDomain(a, "SUCCESS")).as("social の完了記録").isEqualTo(1);
        });
        assertThat(countFollow(bystander, f)).as("無関係のフォローは残る").isEqualTo(1);
    }

    @Test
    @DisplayName("AC-20a / AC-20c: リスナーの削除が失敗しても P は見えず PENDING が残り、再試行で SUCCESS になってフォロー行が両方向とも消える")
    void ac20c_削除失敗と再試行() throws Exception {
        String trigger = "trg_cmp1704_fail_follow_purge_" + a;
        triggers.add(trigger);
        executeAsRoot("DROP TRIGGER IF EXISTS " + trigger);
        executeAsRoot("CREATE TRIGGER " + trigger + " BEFORE DELETE ON follows FOR EACH ROW "
                + "BEGIN IF OLD.followed_id = " + a + " OR OLD.follower_id = " + a + " THEN "
                + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'cmp1704 purge fault'; END IF; END");
        expireWithdrawal(a);

        accountPurgeService.purgeExpiredAccounts();
        awaitIdle(purgeExecutor);

        assertThat(countDomain(a, "PENDING")).as("social の PENDING 行が作られ、失敗で残る").isEqualTo(1);
        assertThat(countFollowsOf(a)).as("削除に失敗して行が残る").isEqualTo(2);
        assertThat(readable(f, a)).as("行が残っても読めない").isEmpty();
        assertFollow404(f, a);

        executeAsRoot("DROP TRIGGER IF EXISTS " + trigger);
        RetryResultResponse result = retryFacade.retryDomainPurge(a, DOMAIN);

        assertThat(result.succeeded()).isTrue();
        assertThat(result.newStatus()).isEqualTo("SUCCESS");
        assertThat(countDomain(a, "SUCCESS")).isEqualTo(1);
        assertThat(countFollowsOf(a)).isZero();
    }

    @Test
    @DisplayName("AC-20b: 休眠経路（withdrawUser を直接呼ぶ）でも、匿名化の直後から P は見えず、リスナーが終わればフォロー行は両方向とも無い")
    void ac20b_即時匿名化() {
        userService.withdrawUser(a);

        assertThat(readable(f, a)).as("匿名化直後（リスナー前）でも読めない").isEmpty();
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(countFollowsOf(a)).isZero());
        assertThat(countFollow(bystander, f)).isEqualTo(1);
    }

    // ---- 補助 ----

    private void expireWithdrawal(Long userId) {
        userService.requestWithdrawal(userId, new RequestWithdrawalRequest(null));
        jdbc.update("UPDATE users SET deleted_at = DATE_SUB(NOW(), INTERVAL 31 DAY) WHERE id = ?", userId);
    }

    private void assertFollow404(Long follower, Long followed) {
        Throwable thrown = catchThrowable(() -> PlatformAccountAffiliationPolicy.callJudged(
                platformAccountAffiliationPolicy.judge(List.of(follower)),
                () -> followService.follow("USER", followed, follower)));
        assertThat(thrown).isInstanceOf(BusinessException.class);
        assertThat(GlobalExceptionHandler.resolveStatus(((BusinessException) thrown).getErrorCode()).value())
                .isEqualTo(404);
        assertThat(countFollow(follower, followed)).isLessThanOrEqualTo(1);
    }

    private Set<Long> readable(Long viewer, Long author) {
        FollowBatchService spi = followBatchService.getIfAvailable();
        assertThat(spi).as("FollowBatchService の Bean が配線されている（AC-38）").isNotNull();
        return transactionTemplate.execute(tx -> spi.findReadableAuthorIds(viewer, List.of(author)));
    }

    private long countFollowsOf(Long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM follows WHERE (follower_type = 'USER' AND follower_id = ?) "
                + "OR (followed_type = 'USER' AND followed_id = ?)", Long.class, userId, userId);
    }

    private long countFollow(Long follower, Long followed) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM follows WHERE follower_type = 'USER' AND follower_id = ? "
                + "AND followed_type = 'USER' AND followed_id = ?", Long.class, follower, followed);
    }

    private long countDomain(Long userId, String status) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM account_purge_completion_status WHERE user_id = ? "
                + "AND domain_name = ? AND status = ?", Long.class, userId, DOMAIN, status);
    }

    private void insertFollow(Long follower, Long followed) {
        jdbc.update("INSERT INTO follows (follower_type, follower_id, followed_type, followed_id, created_at) "
                + "VALUES ('USER', ?, 'USER', ?, NOW())", follower, followed);
    }

    private static void awaitIdle(Executor executor) {
        ThreadPoolTaskExecutor pool = (ThreadPoolTaskExecutor) executor;
        await().atMost(Duration.ofSeconds(15)).until(() ->
                pool.getActiveCount() == 0 && pool.getThreadPoolExecutor().getQueue().isEmpty());
    }

    private Long createUser(String role) {
        Long id = transactionTemplate.execute(tx -> {
            UserEntity user = UserEntity.builder()
                    .email("cmp1704-purge-" + role + "-" + UUID.randomUUID() + "@example.com")
                    .lastName("試練").firstName(role).displayName("退会 " + role)
                    .status(UserEntity.UserStatus.ACTIVE).locale("ja").timezone("Asia/Tokyo")
                    .isSearchable(true).build();
            em.persist(user);
            em.flush();
            return user.getId();
        });
        users.add(id);
        return id;
    }

    private static void executeAsRoot(String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
