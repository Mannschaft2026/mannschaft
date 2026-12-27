package com.mannschaft.app.admin;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.mannschaft.app.admin.entity.FeedbackSubmissionEntity;
import com.mannschaft.app.admin.repository.FeedbackSubmissionRepository;
import com.mannschaft.app.admin.service.FeedbackService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 目安箱への同じ人の同時投票が、201 と 409 に1つずつ分かれることの契約テスト（CMP-261225-1452。実 MySQL・2スレッド）。
 *
 * <p>コミットしていない同じ票を別接続で先に置くと、重複の判定では見えず、保存だけが一意制約で待たされる。
 * これで「2件とも判定を終えるまで保存が進まない」状態を作り、両方がロック待ちに入ったのを観測してから解放する
 * （待ち時間で順序を仮定しない）。実際にコミットするため、テスト全体のロールバックは使わず自分の行だけを消す。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("目安箱の同時投票の契約テスト（CMP-261225-1452）")
class FeedbackVoteConcurrencyIT extends AbstractMySqlIntegrationTest {

    /** 応答・ログに紛れない桁の固定値。 */
    private static final Long VOTER_ID = 926_122_611L;

    @Autowired private MockMvc mockMvc;
    @Autowired private FeedbackSubmissionRepository feedbackRepository;
    @Autowired private JdbcTemplate jdbc;

    private final Logger rootLogger = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
    private final Logger serviceLogger = (Logger) LoggerFactory.getLogger(FeedbackService.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private Level originalServiceLevel;
    private Long feedbackId;

    @BeforeEach
    void setUp() {
        feedbackId = feedbackRepository.saveAndFlush(FeedbackSubmissionEntity.builder()
                .scopeType(FeedbackSubmissionEntity.GENERAL_SCOPE_TYPE).category("IDEA").title("題").body("本文")
                .isAnonymous(true).submittedBy(VOTER_ID).build()).getId();
        originalServiceLevel = serviceLogger.getLevel();
        serviceLogger.setLevel(Level.INFO);
        logs.start();
        rootLogger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        rootLogger.detachAppender(logs);
        serviceLogger.setLevel(originalServiceLevel);
        jdbc.update("DELETE FROM feedback_votes WHERE feedback_id = ?", feedbackId);
        jdbc.update("DELETE FROM feedback_submissions WHERE id = ?", feedbackId);
    }

    @Test
    @DisplayName("同じ人の同時投票は 201 と 409 が1つずつ。票は1件で、ログに利用者 ID が出ない")
    void 同時投票は片方だけ成功する() throws Exception {
        assertThat(jdbc.queryForObject("SELECT @@transaction_isolation", String.class)).isEqualTo("REPEATABLE-READ");

        List<MockHttpServletResponse> responses = new ArrayList<>();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try (Connection holder = DriverManager.getConnection(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
             Statement statement = holder.createStatement()) {
            holder.setAutoCommit(false);
            statement.executeUpdate("INSERT INTO feedback_votes (feedback_id, user_id, created_at) VALUES ("
                    + feedbackId + ", " + VOTER_ID + ", NOW())");

            List<Future<MockHttpServletResponse>> votes = List.of(executor.submit(this::vote), executor.submit(this::vote));
            await().atMost(Duration.ofSeconds(30)).until(() -> waitingTransactions() == 2);
            holder.rollback();

            for (Future<MockHttpServletResponse> vote : votes) {
                responses.add(vote.get(60, TimeUnit.SECONDS));
            }
        } finally {
            executor.shutdownNow();
        }

        assertThat(responses).extracting(MockHttpServletResponse::getStatus).containsExactlyInAnyOrder(201, 409);
        for (MockHttpServletResponse response : responses) {
            if (response.getStatus() == 409) {
                assertThat(response.getContentAsString()).contains("ADMIN_FB_005");
            }
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM feedback_votes WHERE feedback_id = ?",
                Long.class, feedbackId)).isEqualTo(1L);
        String logged = List.copyOf(logs.list).stream()
                .map(event -> event.getFormattedMessage() + ThrowableProxyUtil.asString(event.getThrowableProxy()))
                .collect(Collectors.joining("\n"));
        assertThat(logged).contains("フィードバック投票: feedbackId=" + feedbackId)
                .doesNotContain(VOTER_ID.toString());
    }

    private MockHttpServletResponse vote() throws Exception {
        return mockMvc.perform(post("/api/v1/feedbacks/" + feedbackId + "/votes").with(authentication(
                        new UsernamePasswordAuthenticationToken(VOTER_ID.toString(), null, List.of()))))
                .andReturn().getResponse();
    }

    /** 目安箱の表でロック待ちに入っている取引の数。 */
    private int waitingTransactions() {
        Integer count = jdbc.queryForObject("SELECT COUNT(DISTINCT w.REQUESTING_ENGINE_TRANSACTION_ID) "
                + "FROM performance_schema.data_lock_waits w JOIN performance_schema.data_locks l "
                + "ON l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID "
                + "WHERE l.OBJECT_NAME IN ('feedback_votes', 'feedback_submissions')", Integer.class);
        return count == null ? 0 : count;
    }
}
