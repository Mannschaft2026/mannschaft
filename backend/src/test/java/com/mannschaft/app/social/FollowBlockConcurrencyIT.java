package com.mannschaft.app.social;

import com.mannschaft.app.auth.dto.RequestWithdrawalRequest;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.service.UserRowLockService;
import com.mannschaft.app.auth.service.UserService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.GlobalExceptionHandler;
import com.mannschaft.app.common.visibility.FollowBatchService;
import com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy;
import com.mannschaft.app.social.service.FollowService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.LockDataPageResidency;
import com.mannschaft.app.user.service.UserBlockService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

/**
 * CMP-261008-1704 試練（PR-A / BE①）: フォロー・ブロック・退会申請の直列化（軍議案 §2.3、AC-17 / AC-17d / AC-17e）。
 *
 * <p>すべての書込は {@link UserRowLockService#lockAll} で両端の users 行を ID 昇順にロックしてから行う。
 * 先に users 行のロックを取った側をラッチで保持し、後発が実際にその users 行のロック待ちに入ったことを
 * {@code performance_schema.data_lock_waits} で観測してから先発を解放する（固定時間の待機で順序を仮定しない）。
 * 取引を跨ぐ並行性を見るため、本クラスはテスト取引を張らず、作ったデータを後始末する。</p>
 */
@Isolated
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261008-1704 フォロー・ブロック・退会申請の並行実行（試練）")
class FollowBlockConcurrencyIT extends AbstractMySqlIntegrationTest {

    private static final int REPEAT = 50;

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @Autowired
    private UserRowLockService userRowLockService;
    @Autowired
    private FollowService followService;
    @Autowired
    private UserBlockService userBlockService;
    @Autowired
    private UserService userService;
    @Autowired
    private PlatformAccountAffiliationPolicy platformAccountAffiliationPolicy;
    @Autowired
    private ObjectProvider<FollowBatchService> followBatchService;
    @PersistenceContext
    private EntityManager em;

    private final List<Long> users = new ArrayList<>();
    private final List<String> triggers = new ArrayList<>();
    private ExecutorService pool;
    private Long a;
    private Long f;

    @BeforeEach
    void setUp() {
        pool = Executors.newFixedThreadPool(2);
        a = createUser("author");
        f = createUser("follower");
    }

    @AfterEach
    void tearDown() throws Exception {
        pool.shutdownNow();
        pool.awaitTermination(10, TimeUnit.SECONDS);
        for (String trigger : triggers) {
            executeAsRoot("DROP TRIGGER IF EXISTS " + trigger);
        }
        if (!users.isEmpty()) {
            String ids = users.stream().map(String::valueOf).reduce((x, y) -> x + "," + y).orElseThrow();
            jdbc.update("DELETE FROM follows WHERE (follower_type = 'USER' AND follower_id IN (" + ids + ")) "
                    + "OR (followed_type = 'USER' AND followed_id IN (" + ids + "))");
            jdbc.update("DELETE FROM user_blocks WHERE blocker_id IN (" + ids + ") OR blocked_id IN (" + ids + ")");
            jdbc.update("DELETE FROM contact_request_blocks WHERE user_id IN (" + ids + ") OR blocked_id IN (" + ids + ")");
            jdbc.update("DELETE FROM users WHERE id IN (" + ids + ")");
        }
    }

    /** 先にロックを取る操作と、ブロックの向き。 */
    enum Order {
        /** (a) follow(F→A) が先、block(A→F) が後。 */
        FOLLOW_FIRST_AUTHOR_BLOCKS,
        /** (b) block(A→F) が先、follow(F→A) が後。 */
        BLOCK_FIRST_AUTHOR_BLOCKS,
        /** (c) follow(F→A) が先、block(F→A) が後。 */
        FOLLOW_FIRST_FOLLOWER_BLOCKS,
        /** (c) block(F→A) が先、follow(F→A) が後。 */
        BLOCK_FIRST_FOLLOWER_BLOCKS
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Order.class)
    @DisplayName("AC-17: follow と block を両方の順序で 50 回ずつ並行させても、ブロックとフォローが併存せず、解除後もフォローは戻らず、デッドロックも 500 も起きない")
    void ac17_フォローとブロックの直列化(Order order) throws Exception {
        boolean followFirst = order.name().startsWith("FOLLOW_FIRST");
        Long blocker = order.name().endsWith("AUTHOR_BLOCKS") ? a : f;
        Long blocked = blocker.equals(a) ? f : a;
        for (int i = 0; i < REPEAT; i++) {
            resetRelations();
            Runnable followOp = () -> judgedFollow(f, a);
            Runnable blockOp = () -> userBlockService.block(blocker, blocked);

            Outcome outcome = followFirst
                    ? holdThenRace(() -> userRowLockService.lockAll(f, a), followOp, blockOp)
                    : holdThenRace(() -> userRowLockService.lockAll(blocker, blocked), blockOp, followOp);

            assertThat(outcome.firstError()).as("iteration " + i + " 先発は成功").isNull();
            if (followFirst) {
                assertThat(outcome.secondError()).as("iteration " + i + " 後発の block は成功").isNull();
            } else {
                // 後発の follow は拒否される（自分がブロックした側なら 403、相手にブロックされた側は 404。御裁可2）
                assertThat(outcome.secondError()).as("iteration " + i).isInstanceOf(BusinessException.class);
                int expected = blocker.equals(f) ? 403 : 404;
                assertThat(GlobalExceptionHandler.resolveStatus(
                        ((BusinessException) outcome.secondError()).getErrorCode()).value())
                        .as("iteration " + i).isEqualTo(expected);
            }
            assertThat(countBlocks(blocker, blocked)).as("iteration " + i + " ブロックは成立").isEqualTo(1);
            assertThat(countUserFollows()).as("iteration " + i + " ブロックとフォローは併存しない").isZero();

            userBlockService.unblock(blocker, blocked);
            assertThat(countUserFollows()).as("iteration " + i + " 解除後もフォローは戻らない").isZero();
            assertThat(readable(f, a)).as("iteration " + i + " 解除後も P は見えない").isEmpty();
        }
    }

    @Test
    @DisplayName("AC-17d: block の副作用（申請事前拒否リストの追加）を故障注入で失敗させると取引全体がロールバックされ、ブロックは残らずフォローも消えない。故障を外せばブロックでフォローが消える")
    void ac17d_副作用の失敗でロールバック() throws Exception {
        jdbc.update("INSERT INTO follows (follower_type, follower_id, followed_type, followed_id, created_at) "
                + "VALUES ('USER', ?, 'USER', ?, NOW())", f, a);
        String trigger = "trg_cmp1704_fail_block_" + a;
        triggers.add(trigger);
        executeAsRoot("DROP TRIGGER IF EXISTS " + trigger);
        executeAsRoot("CREATE TRIGGER " + trigger + " BEFORE INSERT ON contact_request_blocks FOR EACH ROW "
                + "BEGIN IF NEW.user_id = " + a + " THEN SIGNAL SQLSTATE '45000' "
                + "SET MESSAGE_TEXT = 'cmp1704 fault injection'; END IF; END");

        assertThatThrownBy(() -> userBlockService.block(a, f)).isNotNull();
        assertThat(countBlocks(a, f)).as("ブロックは残らない").isZero();
        assertThat(countUserFollows()).as("フォローは消えない").isEqualTo(1);

        executeAsRoot("DROP TRIGGER IF EXISTS " + trigger);
        userBlockService.block(a, f);
        assertThat(countBlocks(a, f)).isEqualTo(1);
        assertThat(countUserFollows()).as("故障が無ければ同じ取引でフォローが消える").isZero();
    }

    @Test
    @DisplayName("AC-17e: 退会申請が先なら follow は 404 になり、取消後も P は見えない")
    void ac17e_退会申請が先() throws Exception {
        Outcome outcome = holdThenRace(() -> userRowLockService.lockAll(a),
                () -> userService.requestWithdrawal(a, new RequestWithdrawalRequest(null)),
                () -> judgedFollow(f, a));

        assertThat(outcome.firstError()).isNull();
        assertThat(outcome.secondError()).isInstanceOf(BusinessException.class);
        assertThat(GlobalExceptionHandler.resolveStatus(
                ((BusinessException) outcome.secondError()).getErrorCode()).value()).isEqualTo(404);
        assertThat(countUserFollows()).isZero();
        assertThat(readable(f, a)).isEmpty();

        userService.cancelWithdrawal(a);
        assertThat(readable(f, a)).as("取消後も、フォローしていないので見えない").isEmpty();
    }

    @Test
    @DisplayName("AC-17e: follow が先ならフォロー行は残るが退会申請中は SPI で弾かれ、取消すれば再び読める")
    void ac17e_フォローが先() throws Exception {
        Outcome outcome = holdThenRace(() -> userRowLockService.lockAll(f, a),
                () -> judgedFollow(f, a),
                () -> userService.requestWithdrawal(a, new RequestWithdrawalRequest(null)));

        assertThat(outcome.firstError()).isNull();
        assertThat(outcome.secondError()).isNull();
        assertThat(countUserFollows()).as("フォロー行は残る").isEqualTo(1);
        assertThat(readable(f, a)).as("退会申請中は読めない").isEmpty();

        userService.cancelWithdrawal(a);
        assertThat(readable(f, a)).as("取消後は再フォローなしで読める").containsExactly(a);
    }

    // ---- 並行制御 ----

    private record Outcome(Throwable firstError, Throwable secondError) {
    }

    /**
     * 先発の取引で {@code lock} を取ってから保持し、後発が users 行のロック待ちに入ったことを観測してから
     * 先発の本体 {@code firstBody}（同じ取引）を実行してコミットする。
     */
    private Outcome holdThenRace(Supplier<?> lock, Runnable firstBody, Runnable second) throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Future<?> first = pool.submit(() -> transactionTemplate.executeWithoutResult(tx -> {
            lock.get();
            locked.countDown();
            try {
                if (!release.await(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("解放待ちの時間切れ");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            firstBody.run();
        }));
        if (!locked.await(10, TimeUnit.SECONDS)) {
            first.cancel(true);
            fail("先発がロックを取れなかった");
        }
        Future<?> secondFuture = pool.submit(second);
        try {
            awaitUsersRowWait(secondFuture);
        } finally {
            release.countDown();
        }
        return new Outcome(errorOf(first), errorOf(secondFuture));
    }

    private static Throwable errorOf(Future<?> future) throws InterruptedException {
        try {
            future.get(30, TimeUnit.SECONDS);
            return null;
        } catch (ExecutionException e) {
            return e.getCause();
        } catch (java.util.concurrent.TimeoutException e) {
            future.cancel(true);
            return new AssertionError("30 秒以内に終わらない（デッドロックの疑い）");
        }
    }

    /** 後発が a または f の users 行のロック待ちに入ったことを観測する。入らずに終わったら失敗。 */
    private void awaitUsersRowWait(Future<?> worker) throws Exception {
        String url = MYSQL.getJdbcUrl();
        url += (url.contains("?") ? "&" : "?") + "connectTimeout=1000&socketTimeout=2000&useSSL=false"
                + "&allowPublicKeyRetrieval=true";
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        try (Connection observer = DriverManager.getConnection(url, "root", MYSQL.getPassword());
             var query = observer.prepareStatement("""
                     SELECT COUNT(*)
                     FROM performance_schema.data_lock_waits waits
                     JOIN performance_schema.data_locks requested
                       ON requested.ENGINE = waits.ENGINE
                      AND requested.ENGINE_LOCK_ID = waits.REQUESTING_ENGINE_LOCK_ID
                     WHERE requested.OBJECT_SCHEMA = ? AND requested.OBJECT_NAME = 'users'
                       AND requested.INDEX_NAME = 'PRIMARY' AND requested.LOCK_TYPE = 'RECORD'
                       AND requested.LOCK_DATA IN (?, ?)
                     """)) {
            query.setString(1, MYSQL.getDatabaseName());
            query.setString(2, a.toString());
            query.setString(3, f.toString());
            while (System.nanoTime() < deadline) {
                LockDataPageResidency.touch(observer, "users", a);
                LockDataPageResidency.touch(observer, "users", f);
                try (var rows = query.executeQuery()) {
                    if (rows.next() && rows.getLong(1) > 0) {
                        return;
                    }
                }
                if (worker.isDone()) {
                    throw new AssertionError("後発が users 行のロック待ちに入らずに終わった（lockAll で直列化されていない）: "
                            + describe(worker));
                }
                Thread.sleep(20);
            }
            throw new AssertionError("5 秒以内に後発の users 行ロック待ちを観測できなかった");
        }
    }

    private static String describe(Future<?> worker) {
        try {
            worker.get();
            return "正常終了";
        } catch (ExecutionException e) {
            return e.getCause().getClass().getName();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "中断";
        }
    }

    // ---- 補助 ----

    private void judgedFollow(Long follower, Long followed) {
        PlatformAccountAffiliationPolicy.callJudged(
                platformAccountAffiliationPolicy.judge(List.of(follower)),
                () -> followService.follow("USER", followed, follower));
    }

    private Set<Long> readable(Long viewer, Long author) {
        FollowBatchService spi = followBatchService.getIfAvailable();
        assertThat(spi).as("FollowBatchService の Bean が配線されている（AC-38）").isNotNull();
        return transactionTemplate.execute(tx -> spi.findReadableAuthorIds(viewer, List.of(author)));
    }

    private void resetRelations() {
        jdbc.update("DELETE FROM follows WHERE (follower_type = 'USER' AND follower_id IN (?, ?)) "
                + "OR (followed_type = 'USER' AND followed_id IN (?, ?))", a, f, a, f);
        jdbc.update("DELETE FROM user_blocks WHERE blocker_id IN (?, ?)", a, f);
        jdbc.update("DELETE FROM contact_request_blocks WHERE user_id IN (?, ?)", a, f);
    }

    private long countUserFollows() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM follows WHERE follower_type = 'USER' AND followed_type = 'USER' "
                + "AND ((follower_id = ? AND followed_id = ?) OR (follower_id = ? AND followed_id = ?))",
                Long.class, f, a, a, f);
    }

    private long countBlocks(Long blocker, Long blocked) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM user_blocks WHERE blocker_id = ? AND blocked_id = ?",
                Long.class, blocker, blocked);
    }

    private Long createUser(String role) {
        Long id = transactionTemplate.execute(tx -> {
            UserEntity user = UserEntity.builder()
                    .email("cmp1704-" + role + "-" + UUID.randomUUID() + "@example.com")
                    .lastName("試練").firstName(role).displayName("並行 " + role)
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
