package com.mannschaft.app.common.paging;

import com.mannschaft.app.errorreport.ErrorReportSeverity;
import com.mannschaft.app.errorreport.service.ErrorReportService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261204-1815 AC-9: ページング引数の 400 は error_reports に記録されない（実 DB・陽性対照付き）。
 *
 * <p>error_reports への記録は {@code @Async} の別スレッドで行われるため、単発の「0 件」アサートは記録が
 * 始まる前に通ってしまい何も検証しない。そこで:</p>
 * <ol>
 *   <li><b>陽性対照</b>: 同じ記録経路（{@link ErrorReportService#recordBackendException}）で固有の pageUrl を記録し、
 *       Awaitility でその行が実 DB に現れることを確かめる（観測手段が生きていることの証明）。</li>
 *   <li>そのうえで対象パスの {@code occurrence_count} 合計が一定時間変わらないことを {@code during} で観測する。</li>
 * </ol>
 * <p>{@code @MockitoSpyBean} は使わない（ApplicationContext が分岐するため）。本クラスは非同期スレッドの
 * コミット済み行を読むので {@code @Transactional} を付けない。作成した利用者行と対照行は後始末で消す。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261204-1815 AC-9 ページング 400 は error_reports に記録しない（陽性対照付き）")
class PagingValidationErrorReportIT extends AbstractMySqlIntegrationTest {

    private static final String MY_AUDIT_LOGS = "/api/v1/users/me/audit-logs";
    private static final String MY_CHARTS = "/api/v1/charts/me";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ErrorReportService errorReportService;

    private String nonce;
    private Long userId;
    private String controlPageUrl;

    @BeforeEach
    void setUp() {
        nonce = UUID.randomUUID().toString().substring(0, 8);
        String email = "paging-errorreport-" + nonce + "@example.com";
        var emailColumns = MembershipTestHelper.userEmailColumns(jdbcTemplate, email);
        jdbcTemplate.update("INSERT INTO users ("
                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                + "is_searchable, handle_searchable, contact_approval_required, "
                + "online_visibility, dm_receive_from, encryption_key_version, "
                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                + "care_notification_enabled, offline_only, created_at, updated_at) "
                + "VALUES (?, ?, '試練', 'ページング', 'ページング 試練', 'ACTIVE', 1, 1, 1, 'NOBODY', 'ANYONE', 1, "
                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())",
                emailColumns.ciphertext(), emailColumns.lookup());
        userId = jdbcTemplate.queryForObject(
                "SELECT id FROM users WHERE email_lookup = ?", Long.class, emailColumns.lookup());
        controlPageUrl = "/paging-guard-control/" + nonce;
    }

    @AfterEach
    void cleanUp() {
        // 本テストが作った行だけを消す（対照の error_reports 行と利用者行）。
        jdbcTemplate.update("DELETE FROM error_reports WHERE page_url = ?", controlPageUrl);
        jdbcTemplate.update("DELETE FROM users WHERE id = ?", userId);
    }

    @Test
    @DisplayName("cursor=abc・limit=0・page=-1・巨大 page の 400 は記録されず、対照の記録は実際に届く")
    void AC9_ページング入力エラーはerror_reportsに記録しない() throws Exception {
        Map<String, Long> before = new LinkedHashMap<>();
        for (String url : new String[]{MY_AUDIT_LOGS, MY_CHARTS}) {
            before.put(url, occurrences(url));
        }

        for (String q : new String[]{"?cursor=abc", "?limit=0", "?limit=-1"}) {
            int status = mockMvc.perform(get(MY_AUDIT_LOGS + q).with(user(userId.toString())))
                    .andReturn().getResponse().getStatus();
            assertThat(status).as(MY_AUDIT_LOGS + q).isEqualTo(400);
        }
        for (String q : new String[]{"?page=-1", "?size=0", "?page=2147483647"}) {
            int status = mockMvc.perform(get(MY_CHARTS + q).with(user(userId.toString())))
                    .andReturn().getResponse().getStatus();
            assertThat(status).as(MY_CHARTS + q).isEqualTo(400);
        }

        // 陽性対照: 同じ記録経路で書いた行は実 DB に現れる（観測手段が生きている）。
        errorReportService.recordBackendException(new IllegalStateException("paging-control-" + nonce),
                controlPageUrl, null, null, null, ErrorReportSeverity.HIGH);
        await().atMost(15, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(occurrences(controlPageUrl)).as("陽性対照の記録が届かない（観測経路が壊れている）")
                        .isPositive());

        // 本題: 対象パスの記録は一定時間増えない。
        await().during(Duration.ofSeconds(2)).atMost(5, TimeUnit.SECONDS).untilAsserted(() -> {
            for (Map.Entry<String, Long> e : before.entrySet()) {
                assertThat(occurrences(e.getKey()))
                        .as("入力検証の 400 が error_reports に記録された: " + e.getKey())
                        .isEqualTo(e.getValue());
            }
        });
    }

    private long occurrences(String pageUrl) {
        Long n = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(occurrence_count), 0) FROM error_reports WHERE page_url = ?", Long.class, pageUrl);
        return n == null ? 0 : n;
    }
}
