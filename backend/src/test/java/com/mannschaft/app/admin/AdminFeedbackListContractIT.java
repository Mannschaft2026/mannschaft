package com.mannschaft.app.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.entity.FeedbackSubmissionEntity;
import com.mannschaft.app.admin.repository.FeedbackSubmissionRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 管理画面 /admin/feedbacks が使う一覧・状態変更 API の契約テスト（実 Security フィルタ・実 MySQL）。
 *
 * <p>画面は未対応の状態を {@code NEW} と取り違えていた。正しい値 {@code OPEN} での絞り込み・変更と、
 * 画面のページングが前提とする並びの安定を固定する。認可の区分は
 * {@link AdminScopeControllersAuthzContractIT} が検査する。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("フィードバック 管理一覧・状態変更 API 契約テスト")
class AdminFeedbackListContractIT extends AbstractMySqlIntegrationTest {

    private static final String LIST_PATH = "/api/v1/admin/feedbacks";
    private static final Long TEAM_ADMIN = 922314101L;
    private static final Long SUBMITTER = 922314102L;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private FeedbackSubmissionRepository feedbackRepository;
    @PersistenceContext private EntityManager em;

    private Long teamId;

    @BeforeEach
    void setUp() {
        MembershipTestHelper.insertActiveUser(em, TEAM_ADMIN);
        MembershipTestHelper.insertActiveUser(em, SUBMITTER);
        String nonce = Long.toUnsignedString(System.nanoTime(), Character.MAX_RADIX);
        teamId = TeamOrgFixtureHelper.insertTeam(em, "目安箱一覧" + nonce, "feedback-" + nonce);
        MembershipTestHelper.insertMembership(em, TEAM_ADMIN, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, TEAM_ADMIN, "ADMIN", teamId, null);
    }

    @Test
    @DisplayName("status=OPEN で 200 になり、OPEN の行だけが返る")
    void OPENで絞り込める() throws Exception {
        Long open = saveFeedback(FeedbackStatus.OPEN);
        saveFeedback(FeedbackStatus.RESPONDED);
        saveFeedback(FeedbackStatus.IN_PROGRESS);
        saveFeedback(FeedbackStatus.CLOSED);

        JsonNode body = perform(listRequest().param("status", "OPEN"));

        assertThat(ids(body)).containsExactly(open);
        assertThat(body.at("/data/0/status").asText()).isEqualTo("OPEN");
        assertThat(body.at("/meta/total").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("対応中の行を OPEN へ戻せる")
    void OPENへ変更できる() throws Exception {
        Long id = saveFeedback(FeedbackStatus.IN_PROGRESS);

        JsonNode body = perform(patch(LIST_PATH + "/" + id + "/status")
                .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"OPEN\"}"));
        em.flush();
        em.clear();

        assertThat(body.at("/data/status").asText()).isEqualTo("OPEN");
        assertThat(feedbackRepository.findById(id).orElseThrow().getStatus()).isEqualTo(FeedbackStatus.OPEN);
    }

    @Test
    @DisplayName("作成日時が同じ行がページをまたいでも重複・欠落せず、id の降順で並ぶ（全件・状態絞り込みの両方）")
    void 同時刻の行がページ境界で重複も欠落もしない() throws Exception {
        List<Long> expected = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            expected.add(saveFeedback(FeedbackStatus.OPEN));
        }
        em.createNativeQuery("UPDATE feedback_submissions SET created_at = '2026-04-02 10:00:00' "
                + "WHERE scope_type = 'TEAM' AND scope_id = :id").setParameter("id", teamId).executeUpdate();
        em.clear();
        expected.sort(Collections.reverseOrder());

        for (String filter : new String[]{"", "OPEN"}) {
            JsonNode first = perform(listRequest().param("status", filter).param("page", "0").param("size", "20"));
            JsonNode second = perform(listRequest().param("status", filter).param("page", "1").param("size", "20"));

            assertThat(ids(first)).as("1ページ目 status=" + filter).isEqualTo(expected.subList(0, 20));
            assertThat(ids(second)).as("2ページ目 status=" + filter).isEqualTo(expected.subList(20, 25));
            assertThat(second.at("/meta/total").asInt()).isEqualTo(25);
            assertThat(second.at("/meta/totalPages").asInt()).isEqualTo(2);
        }
    }

    // ── helpers ──

    private Long saveFeedback(FeedbackStatus status) {
        Long id = feedbackRepository.saveAndFlush(FeedbackSubmissionEntity.builder()
                .scopeType("TEAM").scopeId(teamId).category("REQUEST").title("要望").body("本文")
                .submittedBy(SUBMITTER).status(status).build()).getId();
        em.clear();
        return id;
    }

    private MockHttpServletRequestBuilder listRequest() {
        return get(LIST_PATH).param("scopeType", "TEAM").param("scopeId", teamId.toString());
    }

    private JsonNode perform(MockHttpServletRequestBuilder request) throws Exception {
        String json = mockMvc.perform(request.with(authentication(
                        new UsernamePasswordAuthenticationToken(TEAM_ADMIN.toString(), null, List.of()))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(json);
    }

    private static List<Long> ids(JsonNode body) {
        List<Long> ids = new ArrayList<>();
        body.at("/data").forEach(row -> ids.add(row.get("id").asLong()));
        return ids;
    }
}
