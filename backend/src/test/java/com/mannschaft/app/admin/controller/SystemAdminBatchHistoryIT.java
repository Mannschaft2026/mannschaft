package com.mannschaft.app.admin.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.BatchJobStatus;
import com.mannschaft.app.admin.entity.BatchJobLogEntity;
import com.mannschaft.app.admin.repository.BatchJobLogRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-260910-1608 — バッチ実行履歴 API（{@code GET /api/v1/system-admin/batch/{name}/history}）の実 DB・実 Security 検証。
 *
 * <p>AC4: SYSTEM_ADMIN は 200（新しい順・ページング・0 件は空配列・size 境界）、未認証 401、
 * 一般ユーザー・テナント ADMIN は 403、未登録ジョブ名は 404（既存 status と同じ）。
 * 性能: 履歴クエリを賄う索引 {@code idx_bjl_job_started_id (job_name, started_at DESC, id DESC)}（V189）の定義を確認する。</p>
 */
@DisplayName("バッチ実行履歴 API（実DB・実Security）")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@Transactional
class SystemAdminBatchHistoryIT extends AbstractMySqlIntegrationTest {

    /** 実在登録のバッチ名（BatchEndpointRegistry が解決できるもの）。 */
    private static final String JOB = "systemlog-ssr-error-flush";
    private static final String EMPTY_JOB = "systemlog-slow-query-upload-daily";
    private static final String URL = "/api/v1/system-admin/batch/{name}/history";
    private static final LocalDateTime BASE = LocalDateTime.of(2026, 12, 1, 3, 0, 0);

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private BatchJobLogRepository repository;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void clean() {
        jdbc.update("DELETE FROM batch_job_logs WHERE job_name IN (?, ?)", JOB, EMPTY_JOB);
    }

    private void seed(int count) {
        for (int i = 0; i < count; i++) {
            BatchJobStatus st = i % 3 == 0 ? BatchJobStatus.FAILED : BatchJobStatus.SUCCESS;
            repository.save(BatchJobLogEntity.builder().jobName(JOB).status(st)
                    .startedAt(BASE.plusMinutes(i)).processedCount(i).build());
        }
        repository.flush();
    }

    private JsonNode call(String query) throws Exception {
        String body = mvc.perform(get(URL + query, JOB).with(user("1").roles("SYSTEM_ADMIN")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return mapper.readTree(body);
    }

    @Test
    @DisplayName("SYSTEM_ADMIN は成功・失敗を含む履歴を開始日時の新しい順に、ページングして取得できる")
    void 新しい順でページングできる() throws Exception {
        seed(25);

        JsonNode p0 = call("?page=0&size=20");
        JsonNode p1 = call("?page=1&size=20");

        assertThat(p0.get("data")).hasSize(20);
        assertThat(p1.get("data")).hasSize(5);
        assertThat(p0.get("meta").get("total").asLong()).isEqualTo(25);
        assertThat(p0.get("meta").get("totalPages").asInt()).isEqualTo(2);
        assertThat(p0.get("data").get(0).get("processedCount").asInt()).as("最新が先頭").isEqualTo(24);
        assertThat(p1.get("data").get(4).get("processedCount").asInt()).as("最古が末尾").isEqualTo(0);
        List<String> statuses = new java.util.ArrayList<>();
        p0.get("data").forEach(n -> statuses.add(n.get("status").asText()));
        assertThat(statuses).as("成功も失敗も履歴に出る").contains("SUCCESS", "FAILED");
        assertThat(call("").get("data")).as("既定 size=20").hasSize(20);
    }

    @Test
    @DisplayName("履歴が 0 件なら空配列で 200")
    void 履歴0件は空配列() throws Exception {
        String body = mvc.perform(get(URL, EMPTY_JOB).with(user("1").roles("SYSTEM_ADMIN")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        JsonNode json = mapper.readTree(body);
        assertThat(json.get("data")).isEmpty();
        assertThat(json.get("meta").get("total").asLong()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"?size=0", "?size=101", "?page=-1", "?size=-5", "?page=100001", "?page=2147483647&size=100"})
    @DisplayName("size / page が範囲外なら 400（丸めない）")
    void 範囲外は400(String query) throws Exception {
        mvc.perform(get(URL + query, JOB).with(user("1").roles("SYSTEM_ADMIN")))
                .andExpect(status().isBadRequest());
    }

    @ParameterizedTest
    @ValueSource(strings = {"?size=1", "?size=100"})
    @DisplayName("size の境界（1 と 100）は 200")
    void size境界は200(String query) throws Exception {
        seed(3);
        assertThat(call(query).get("data")).isNotEmpty();
    }

    @Test
    @DisplayName("未登録のジョブ名は 404（既存 status と同じ扱い）")
    void 未登録は404() throws Exception {
        mvc.perform(get(URL, "no-such-batch").with(user("1").roles("SYSTEM_ADMIN")))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("未認証は 401")
    void 未認証は401() throws Exception {
        mvc.perform(get(URL, JOB)).andExpect(status().isUnauthorized());
    }

    @ParameterizedTest
    @ValueSource(strings = {"MEMBER", "ADMIN", "DEPUTY_ADMIN", "ORGANIZATION_ADMIN"})
    @DisplayName("一般ユーザー・テナント管理者は 403")
    void 一般とテナント管理者は403(String role) throws Exception {
        mvc.perform(get(URL, JOB).with(user("2").roles(role))).andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("性能: 履歴クエリを賄う索引 idx_bjl_job_started_id (job_name, started_at DESC, id DESC) が Flyway で定義されている")
    void 履歴用の索引がマイグレーションで定義されている() throws Exception {
        // テスト DB は JPA のスキーマ生成のため Flyway の索引は存在しない。索引の定義そのものを正本の SQL で確認する。
        Path migration = Paths.get("src/main/resources/db/migration/V189.20260822010800__add_batch_job_logs_total_order_index.sql");
        String sql = Files.readString(migration);
        assertThat(sql).contains("idx_bjl_job_started_id");
        assertThat(sql.replaceAll("\\s+", " ")).contains("ON batch_job_logs (job_name, started_at DESC, id DESC)");
    }
}
