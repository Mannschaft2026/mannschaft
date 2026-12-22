package com.mannschaft.app.support.test.scopecontent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.LockDataPageResidency;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Scope;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

/**
 * CMP-261010-1127 の結合試験の共通土台（実 MySQL・MockMvc）。
 *
 * <p>{@link AbstractMySqlIntegrationTest} の構成をそのまま継承する（アノテーションを再宣言しない。TestContext を分けない）。
 * 本クラスに {@code @Transactional} は付けない（各要求・各スレッドが自前の取引でコミットし、その結果を観測するため）。
 * 作った行は {@link #tearDownFixture()} で消す。</p>
 *
 * <p>並行試験の順序づけは、固定時間の待機ではなく、ラッチ（取引を開いたまま止める）と
 * {@code performance_schema.data_lock_waits}（相手が対象行のロック待ちに入ったことの観測）で行う
 * （{@code ReceiptApproveConcurrencyIT} と同じ方式）。</p>
 */
public abstract class AbstractSupporterScopeIT extends AbstractMySqlIntegrationTest {

    @Autowired protected MockMvc mockMvc;
    @Autowired protected ObjectMapper objectMapper;
    @Autowired protected JdbcTemplate jdbc;
    @Autowired protected PlatformTransactionManager transactionManager;
    @Autowired @Qualifier("event-pool") private ThreadPoolTaskExecutor eventPool;
    @PersistenceContext protected EntityManager em;

    protected TransactionTemplate tx;
    protected SupporterScopeFixture fixture;
    private ExecutorService executor;

    @BeforeEach
    void setUpSupporterScopeFixture() {
        tx = new TransactionTemplate(transactionManager);
        fixture = tx.execute(t -> SupporterScopeFixture.create(em));
        executor = Executors.newFixedThreadPool(4);
    }

    @AfterEach
    void tearDownFixture() throws InterruptedException {
        executor.shutdownNow();
        executor.awaitTermination(30, TimeUnit.SECONDS);
        awaitEventPoolIdle();
        tx.executeWithoutResult(t -> fixture.delete(em));
    }

    // ───────── HTTP ─────────

    /** 応答の要点（ステータス・エラーコード・本文）。 */
    protected record Resp(int status, String code, JsonNode json) {
        public JsonNode data() {
            return json == null ? null : json.path("data");
        }
    }

    protected Resp perform(MockHttpServletRequestBuilder builder, Scope scope, Actor actor) throws Exception {
        return performAs(builder, fixture.user(scope, actor));
    }

    protected Resp performAs(MockHttpServletRequestBuilder builder, Long userId) throws Exception {
        MockHttpServletRequestBuilder b = userId == null ? builder : builder.with(user(String.valueOf(userId)));
        MvcResult result = mockMvc.perform(b).andReturn();
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode json = body.isBlank() ? null : objectMapper.readTree(body);
        String code = null;
        if (json != null && json.path("error").path("code").isTextual()) {
            code = json.path("error").path("code").asText();
        }
        return new Resp(result.getResponse().getStatus(), code, json);
    }

    protected MockHttpServletRequestBuilder patchJson(Scope scope, String slug, Map<String, Object> body)
            throws Exception {
        return patch("/api/v1/{path}/{slug}", scope.path(), slug).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body));
    }

    /** 本文を組み立てる（null の値も「null として送る」。省きたい項目は渡さない）。 */
    protected static Map<String, Object> body(Object... keyValues) {
        Map<String, Object> body = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            body.put((String) keyValues[i], keyValues[i + 1]);
        }
        return body;
    }

    // ───────── DB の観測 ─────────

    protected String table(Scope scope) {
        return scope == Scope.TEAM ? "teams" : "organizations";
    }

    protected long version(Scope scope) {
        return jdbc.queryForObject("SELECT version FROM " + table(scope) + " WHERE id = ?", Long.class,
                fixture.scopeId(scope));
    }

    protected String visibility(Scope scope) {
        return jdbc.queryForObject("SELECT visibility FROM " + table(scope) + " WHERE id = ?", String.class,
                fixture.scopeId(scope));
    }

    protected boolean supporterEnabled(Scope scope) {
        return jdbc.queryForObject("SELECT supporter_enabled FROM " + table(scope) + " WHERE id = ?", Boolean.class,
                fixture.scopeId(scope));
    }

    protected String name(Scope scope) {
        return jdbc.queryForObject("SELECT name FROM " + table(scope) + " WHERE id = ?", String.class,
                fixture.scopeId(scope));
    }

    /** スコープの行を直接書き換える（試練の前提を作る。アプリの更新経路は通さない）。 */
    protected void setColumn(Scope scope, String column, Object value) {
        jdbc.update("UPDATE " + table(scope) + " SET " + column + " = ? WHERE id = ?", value, fixture.scopeId(scope));
    }

    protected long activeSupporters(Scope scope) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM memberships WHERE scope_type = ? AND scope_id = ? "
                + "AND role_kind = 'SUPPORTER' AND left_at IS NULL", Long.class, scope.name(), fixture.scopeId(scope));
    }

    protected long activeMemberships(Scope scope, Long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM memberships WHERE scope_type = ? AND scope_id = ? "
                + "AND user_id = ? AND left_at IS NULL", Long.class, scope.name(), fixture.scopeId(scope), userId);
    }

    protected long applications(Scope scope, Long userId, String status) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM supporter_applications WHERE scope_type = ? AND scope_id = ? "
                + "AND user_id = ? AND status = ?", Long.class, scope.name(), fixture.scopeId(scope), userId, status);
    }

    protected long allApplications(Scope scope, Long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM supporter_applications WHERE scope_type = ? AND scope_id = ? "
                + "AND user_id = ?", Long.class, scope.name(), fixture.scopeId(scope), userId);
    }

    protected long pendingApplications(Scope scope) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM supporter_applications WHERE scope_type = ? AND scope_id = ? "
                + "AND status = 'PENDING'", Long.class, scope.name(), fixture.scopeId(scope));
    }

    /** 自動承認の設定を置く（supporter_settings を直接 upsert。管理 API は別の試練が見る）。 */
    protected void setAutoApprove(Scope scope, boolean autoApprove) {
        jdbc.update("DELETE FROM supporter_settings WHERE scope_type = ? AND scope_id = ?", scope.name(),
                fixture.scopeId(scope));
        jdbc.update("INSERT INTO supporter_settings (scope_type, scope_id, auto_approve) VALUES (?, ?, ?)", scope.name(), fixture.scopeId(scope), autoApprove);
    }

    protected Long newUser() {
        return tx.execute(t -> fixture.newUser(em));
    }

    /** PENDING の申請を直接置く（是正前データ・既存の申請を模したフィクスチャ）。 */
    protected Long insertPending(Scope scope, Long userId) {
        jdbc.update("INSERT INTO supporter_applications (scope_type, scope_id, user_id, status, created_at, updated_at) "
                + "VALUES (?, ?, ?, 'PENDING', NOW(), NOW())", scope.name(), fixture.scopeId(scope), userId);
        return jdbc.queryForObject("SELECT MAX(id) FROM supporter_applications WHERE scope_type = ? AND scope_id = ? "
                + "AND user_id = ?", Long.class, scope.name(), fixture.scopeId(scope), userId);
    }

    // ───────── 並行 ─────────

    protected <T> Future<T> async(Callable<T> work) {
        return executor.submit(work);
    }

    /**
     * 取引を開いたまま {@code work} を実行し、{@code held} を数え下げてから {@code release} を待ってコミットする。
     * {@code work} の中の {@code @Transactional} は外側の取引に参加するので、取ったロックはコミットまで保たれる。
     */
    protected <T> Future<T> holdInTransaction(Callable<T> work, CountDownLatch held, CountDownLatch release) {
        return async(() -> tx.execute(t -> {
            T result;
            try {
                result = work.call();
            } catch (RuntimeException e) {
                held.countDown();
                throw e;
            } catch (Exception e) {
                held.countDown();
                throw new IllegalStateException(e);
            }
            held.countDown();
            try {
                assertThat(release.await(60, TimeUnit.SECONDS)).as("試練が取引を解放する").isTrue();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            return result;
        }));
    }

    /**
     * 対象スコープの行（teams／organizations）のロックを待つ取引が 1 本以上になるまで待つ（固定時間の待機で順序を仮定しない）。
     * 待つ側が観測前に終わったら（競合を再現できていない＝ロックで直列化されていない）その時点で失敗させる。
     */
    protected void awaitScopeRowLockWait(Scope scope, Future<?> contender) throws Exception {
        String sql = "SELECT COUNT(DISTINCT w.REQUESTING_ENGINE_TRANSACTION_ID) FROM performance_schema.data_lock_waits w "
                + "JOIN performance_schema.data_locks l "
                + "ON l.ENGINE = w.ENGINE AND l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID "
                + "WHERE l.OBJECT_SCHEMA = DATABASE() AND l.LOCK_TYPE = 'RECORD' AND l.OBJECT_NAME = ? "
                + "AND (l.LOCK_DATA = ? OR l.LOCK_DATA LIKE CONCAT('%, ', ?))";
        String id = String.valueOf(fixture.scopeId(scope));
        try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             PreparedStatement statement = root.prepareStatement(sql)) {
            statement.setString(1, table(scope));
            statement.setString(2, id);
            statement.setString(3, id);
            await(table(scope) + " の行のロック待ちに入る")
                    .atMost(Duration.ofSeconds(30))
                    .pollInterval(Duration.ofMillis(20))
                    .failFast("ロック待ちに入る前に処理が終わった（スコープ行のロックで直列化されていない）",
                            contender::isDone)
                    .until(() -> {
                        LockDataPageResidency.touch(root, table(scope), fixture.scopeId(scope));
                        try (ResultSet rs = statement.executeQuery()) {
                            return rs.next() && rs.getInt(1) >= 1;
                        }
                    });
        }
    }

    /** 非同期の結果を取り出す。業務例外ならエラーコードを、成功なら null を返す。 */
    protected static String errorCodeOf(Future<?> future) throws Exception {
        try {
            future.get(60, TimeUnit.SECONDS);
            return null;
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause();
            while (cause != null && !(cause instanceof BusinessException)) {
                cause = cause.getCause();
            }
            if (cause == null) {
                throw e;
            }
            return ((BusinessException) cause).getErrorCode().getCode();
        }
    }

    protected void awaitEventPoolIdle() {
        await("非同期リスナーが終わる").atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(50))
                .until(() -> eventPool.getActiveCount() == 0 && eventPool.getThreadPoolExecutor().getQueue().isEmpty());
    }

    protected static List<Actor> actors(Actor... actors) {
        return List.of(actors);
    }
}
