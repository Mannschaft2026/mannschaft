package com.mannschaft.app.common.backgroundgate;

import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.admin.batch.event.BatchFailedEvent;
import com.mannschaft.app.pointcard.batch.PointCardRematchBatchService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.annotation.AnnotationUtils;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 陣 A2b-2: {@code PointCardRematchBatchService#execute} の閉鎖 OFF／ON の実行検証。
 *
 * <p>この Bean は {@code @ConditionalOnProperty(pointcard.rematch-batch.enabled)} で、既定のテストコンテキスト
 * （application-test.yml は false）には存在しない。{@link ExtendedScopeBackgroundClosureIT} の一括試験では実行できないため、
 * プロパティを ON にした別コンテキストで、閉鎖 OFF で止まる／手動実行は 409／ON で RESUMED を確かめる。</p>
 */
@RecordApplicationEvents
@TestPropertySource(properties = "pointcard.rematch-batch.enabled=true")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("PointCardRematch の閉鎖（陣 A2b-2）実コンテキスト試験")
class PointCardRematchClosureIT extends AbstractMySqlIntegrationTest {

    private static final String CLOSURE_KEY = ExtendedScopeClosed.CLOSURE_KEY;
    private static final long SYSTEM_ADMIN_ID = 926_120_751L;
    private static final String JOB_NAME = "pointcard-rematch";

    @Autowired
    private PointCardRematchBatchService batch;
    @Autowired
    private BackgroundFeaturePolicyEvaluator evaluator;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private ApplicationEvents applicationEvents;
    @PersistenceContext
    private EntityManager em;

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

    @Test
    @ExtendedScopeClosed
    @DisplayName("閉鎖OFF: 本体を呼ばず SKIPPED が1行、手動実行は 409 FEATURE_DISABLED、ONに戻すと RESUMED")
    void 閉鎖OFFで止まりONで再開する() throws Exception {
        Method method = PointCardRematchBatchService.class.getDeclaredMethod("execute");
        assertThat(AnnotationUtils.findAnnotation(method, BatchEndpoint.class).name()).isEqualTo(JOB_NAME);
        assertThat(evaluator.manualExecutionRejection(method))
                .hasValueSatisfying(r -> assertThat(r).contains(CLOSURE_KEY));

        long before = maxLogId();
        mockMvc.perform(post("/api/v1/system-admin/batch/" + JOB_NAME + "/trigger")
                        .param("sync", "true").with(systemAdmin()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.data.status").value("FEATURE_DISABLED"))
                .andExpect(jsonPath("$.data.message").value(org.hamcrest.Matchers.containsString(CLOSURE_KEY)));
        assertThat(logsSince(before)).as("拒否した手動実行は本体も記録も走らない").isEmpty();

        applicationEvents.clear();
        batch.execute();
        assertThat(logsSince(before)).extracting(r -> r.get("status")).containsExactly("SKIPPED");
        assertThat(applicationEvents.stream(BatchFailedEvent.class)).isEmpty();

        mockMvc.perform(put("/api/v1/system-admin/feature-flags/" + CLOSURE_KEY)
                        .with(systemAdmin()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"isEnabled\":true}"))
                .andExpect(status().isOk());
        long beforeResume = maxLogId();
        batch.execute();
        List<Object> statuses = logsSince(beforeResume).stream().map(r -> r.get("status")).toList();
        assertThat(statuses).isNotEmpty().first().isEqualTo("RESUMED");
        assertThat(statuses).doesNotContain("SKIPPED", "FAILED");
    }

    private static RequestPostProcessor systemAdmin() {
        return user(Long.toString(SYSTEM_ADMIN_ID)).roles("SYSTEM_ADMIN");
    }

    private long maxLogId() {
        Long max = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM batch_job_logs", Long.class);
        return max == null ? 0L : max;
    }

    private List<Map<String, Object>> logsSince(long afterId) {
        return jdbc.queryForList(
                "SELECT id, status, error_message FROM batch_job_logs WHERE job_name = ? AND id > ? ORDER BY id",
                JOB_NAME, afterId);
    }
}
