package com.mannschaft.app.safetycheck;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.residencestatus.service.OrgWideSafetyCheckService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 安否確認の通知が、正しい人だけに・実在する画面へのリンク付きで作られることを実 DB で確かめる
 * （CMP-261225-1334 AC-8 / AC-14）。
 *
 * <p>通知は {@code AFTER_COMMIT} で発火する。テストをトランザクションで包むと通知が 1 件も作られず
 * 「届かないこと」の検査が偽の緑になるため、クラスに {@code @Transactional} を付けず実際にコミットする。
 * 作ったデータは自分の安否確認・通知・在籍・ロール・スコープだけを後始末で消す。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("安否確認の通知の宛先・文面・リンク（CMP-261225-1334）")
class SafetyCheckNotificationCommittedIT extends AbstractMySqlIntegrationTest {

    private static final String BASE = "/api/v1/safety-checks";
    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    /** 余分な通知が後から増えないことを見る時間。 */
    private static final Duration SETTLE = Duration.ofSeconds(1);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private OrgWideSafetyCheckService orgWideSafetyCheckService;

    @PersistenceContext
    private EntityManager em;

    private SafetyCheckTestFixtures fixtures;

    @AfterEach
    void tearDown() {
        if (fixtures == null) {
            return;
        }
        String scope = fixtures.scopeType().name();
        Long scopeId = fixtures.scopeId();
        jdbcTemplate.update("DELETE n FROM notifications n JOIN safety_checks c ON n.source_id = c.id "
                + "WHERE n.source_type = 'SAFETY_CHECK' AND c.scope_type = ? AND c.scope_id = ?", scope, scopeId);
        jdbcTemplate.update("DELETE r FROM safety_responses r JOIN safety_checks c ON r.safety_check_id = c.id "
                + "WHERE c.scope_type = ? AND c.scope_id = ?", scope, scopeId);
        jdbcTemplate.update("DELETE FROM org_wide_safety_checks WHERE organization_id = ? AND ? = 'ORGANIZATION'",
                scopeId, scope);
        jdbcTemplate.update("DELETE FROM safety_checks WHERE scope_type = ? AND scope_id = ?", scope, scopeId);
        jdbcTemplate.update("DELETE FROM memberships WHERE scope_type = ? AND scope_id = ?", scope, scopeId);
        boolean team = fixtures.scopeType() == ScopeType.TEAM;
        jdbcTemplate.update("DELETE FROM user_roles WHERE " + (team ? "team_id" : "organization_id") + " = ?", scopeId);
        jdbcTemplate.update("DELETE FROM " + (team ? "teams" : "organizations") + " WHERE id = ?", scopeId);
        for (Long userId : List.of(fixtures.adminId(), fixtures.memberAId(), fixtures.memberBId(),
                fixtures.supporterId(), fixtures.guestId(), fixtures.roleOnlyId(), fixtures.leftMemberId(),
                fixtures.outsiderId())) {
            jdbcTemplate.update("DELETE FROM users WHERE id = ?", userId);
        }
    }

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("AC-14: 発動で対象者全員に緊急通知。受信者の言語の文面で、リンク先は実在の画面")
    void 発動で対象者全員に通知(ScopeType scopeType) throws Exception {
        setUpFixtures(scopeType);

        Long id = trigger(false);

        awaitRecipients(id, "SAFETY_CHECK", fixtures.expectedTargets());
        for (Map<String, Object> row : notifications(id, "SAFETY_CHECK")) {
            assertThat(row.get("priority")).isEqualTo("URGENT");
            assertThat(row.get("action_url")).isEqualTo(fixtures.expectedActionUrl(id));
            assertThat(row.get("scope_type")).isEqualTo(scopeType.name());
            assertThat(((Number) row.get("scope_id")).longValue()).isEqualTo(fixtures.scopeId());
            assertThat((String) row.get("body")).contains("地震発生に伴う安否確認");
        }
        assertThat(titleOf(id, "SAFETY_CHECK", fixtures.memberBId())).isEqualTo("緊急安否確認");
        assertThat(titleOf(id, "SAFETY_CHECK", fixtures.memberAId())).isEqualTo("Emergency safety check");
    }

    @Test
    @DisplayName("AC-3/AC-14: 訓練は件名に各言語の訓練の印が付く（発動・リマインドとも）")
    void 訓練は件名に印が付く() throws Exception {
        setUpFixtures(ScopeType.TEAM);

        Long id = trigger(true);
        awaitRecipients(id, "SAFETY_CHECK", fixtures.expectedTargets());
        remind(id);
        awaitRecipients(id, "SAFETY_CHECK_REMINDER", fixtures.expectedTargets());

        for (String type : List.of("SAFETY_CHECK", "SAFETY_CHECK_REMINDER")) {
            assertThat(titleOf(id, type, fixtures.memberBId())).startsWith("【訓練】");
            assertThat(titleOf(id, type, fixtures.memberAId())).startsWith("[Drill]");
        }
    }

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("AC-8: リマインドは未回答者だけに届く（操作した管理者が回答済みなら本人にも届かない）")
    void リマインドは未回答者だけに届く(ScopeType scopeType) throws Exception {
        setUpFixtures(scopeType);
        Long id = trigger(false);
        respond(fixtures.adminId(), id);
        respond(fixtures.memberAId(), id);

        remind(id);

        awaitRecipients(id, "SAFETY_CHECK_REMINDER", List.of(fixtures.memberBId(), fixtures.supporterId()));
        assertThat(notifications(id, "SAFETY_CHECK_REMINDER")).allSatisfy(row -> {
            assertThat(row.get("priority")).isEqualTo("URGENT");
            assertThat(row.get("action_url")).isEqualTo(fixtures.expectedActionUrl(id));
        });
    }

    @Test
    @DisplayName("AC-8: 未回答者が 0 人なら 204 で成功し、リマインドは 1 件も作られない")
    void 未回答0人ならリマインド0件() throws Exception {
        setUpFixtures(ScopeType.TEAM);
        Long id = trigger(false);
        for (Long target : fixtures.expectedTargets()) {
            respond(target, id);
        }

        remind(id);

        await().during(SETTLE).atMost(TIMEOUT)
                .until(() -> notifications(id, "SAFETY_CHECK_REMINDER").isEmpty());
    }

    @Test
    @DisplayName("居住実態の一斉安否確認も同じ発動を通り、組織の対象者全員に通知が届く")
    void 一斉安否確認でも通知が届く() {
        setUpFixtures(ScopeType.ORGANIZATION);

        Long id = orgWideSafetyCheckService
                .triggerOrgWideSafetyCheck(fixtures.scopeId(), fixtures.adminId(), "地震発生のため")
                .getSafetyCheckId();

        awaitRecipients(id, "SAFETY_CHECK", fixtures.expectedTargets());
        assertThat(notifications(id, "SAFETY_CHECK"))
                .allSatisfy(row -> assertThat(row.get("action_url")).isEqualTo(fixtures.expectedActionUrl(id)));
    }

    // ── 操作 ─────────────────────────────────────────────────────────────

    private void setUpFixtures(ScopeType scopeType) {
        fixtures = transactionTemplate.execute(tx -> SafetyCheckTestFixtures.create(em, scopeType));
    }

    private Long trigger(boolean drill) throws Exception {
        String body = call(fixtures.adminId(), post(BASE), Map.of(
                "title", "地震発生に伴う安否確認", "scopeType", fixtures.scopeType().name(),
                "scopeId", fixtures.scopeId(), "isDrill", drill), 201);
        return objectMapper.readTree(body).path("data").path("id").asLong();
    }

    private void respond(Long userId, Long id) throws Exception {
        call(userId, post(BASE + "/{id}/respond", id), Map.of("status", "SAFE"), 201);
    }

    private void remind(Long id) throws Exception {
        call(fixtures.adminId(), post(BASE + "/{id}/remind", id), Map.of(), 204);
    }

    private String call(Long userId, MockHttpServletRequestBuilder builder, Object body, int expected)
            throws Exception {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
        var response = mockMvc.perform(builder.contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body))).andReturn().getResponse();
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as("応答: %s", text).isEqualTo(expected);
        return text;
    }

    // ── 検査 ─────────────────────────────────────────────────────────────

    /** 宛先がちょうど expected になり、そのまま増えないこと（1 人 1 件・重複なし）。 */
    private void awaitRecipients(Long id, String type, List<Long> expected) {
        List<Long> sorted = expected.stream().sorted().toList();
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(recipients(id, type)).isEqualTo(sorted));
        await().during(SETTLE).atMost(TIMEOUT).until(() -> recipients(id, type).equals(sorted));
    }

    private List<Long> recipients(Long id, String type) {
        return notifications(id, type).stream().map(row -> ((Number) row.get("user_id")).longValue()).toList();
    }

    private String titleOf(Long id, String type, Long userId) {
        return notifications(id, type).stream()
                .filter(row -> ((Number) row.get("user_id")).longValue() == userId)
                .map(row -> (String) row.get("title")).findFirst().orElseThrow();
    }

    private List<Map<String, Object>> notifications(Long id, String type) {
        return jdbcTemplate.queryForList("SELECT user_id, priority, title, body, action_url, scope_type, scope_id "
                + "FROM notifications WHERE source_type = 'SAFETY_CHECK' AND source_id = ? AND notification_type = ? "
                + "ORDER BY user_id, id", id, type);
    }
}
