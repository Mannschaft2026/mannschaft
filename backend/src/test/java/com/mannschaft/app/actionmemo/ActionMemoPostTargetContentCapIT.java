package com.mannschaft.app.actionmemo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261124-0159 PR-E2EFIX 試練: 行動メモの投稿先候補と投稿を、書き込みの判定（共通の門の区分 (b)）に揃える。
 *
 * <p>実機 E2E（#5901）の所見③: {@code GET /action-memos/available-teams} は在籍の判定に {@code user_roles ∪ memberships}
 * を使うため、在籍を失って {@code user_roles} の ADMIN だけが残った元管理者に、非公開チーム（{@code MEMBERS_AND_ABOVE}）の名前が
 * 投稿先の候補として出ていた。投稿の経路（{@code publish-to-team} / {@code publish-daily-to-team}）も {@code user_roles} の
 * 有無だけで判定していた。</p>
 *
 * <ul>
 *   <li>非公開チーム: 候補にも投稿にも、正式メンバー以上（在籍 MEMBER）だけが通る。ロールだけの元管理者・在籍サポーターには
 *       候補に出ず、投稿は非所属と同じ 404（{@code ACTION_MEMO_019}）</li>
 *   <li>公開チーム: 本戦役前と同じ（ロールだけの元管理者にも候補に出て、投稿できる）</li>
 * </ul>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-E2EFIX: 行動メモの投稿先候補と投稿は非公開チームで正式メンバー以上だけ")
class ActionMemoPostTargetContentCapIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @PersistenceContext
    private EntityManager em;

    private Long privateTeamId;
    private Long publicTeamId;
    /** 両チームに在籍する正式メンバー。 */
    private Long memberId;
    /** 両チームとも在籍が無く、user_roles の ADMIN だけが残った元管理者。 */
    private Long roleOnlyAdminId;
    /** 非公開チームにサポーター在籍が残っている利用者（是正前データ）。 */
    private Long supporterId;

    @BeforeEach
    void setUp() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        privateTeamId = insertTeam("AM投稿先 非公開 " + suffix, "MEMBERS_AND_ABOVE");
        publicTeamId = insertTeam("AM投稿先 公開 " + suffix, "PUBLIC");

        memberId = insertUser("am-cap-member-" + suffix + "@example.com");
        roleOnlyAdminId = insertUser("am-cap-roleonly-" + suffix + "@example.com");
        supporterId = insertUser("am-cap-supporter-" + suffix + "@example.com");

        MembershipTestHelper.insertMembership(em, memberId, ScopeType.TEAM, privateTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, memberId, ScopeType.TEAM, publicTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, roleOnlyAdminId, "ADMIN", privateTeamId, null);
        MembershipTestHelper.insertUserRole(em, roleOnlyAdminId, "ADMIN", publicTeamId, null);
        MembershipTestHelper.insertMembership(em, supporterId, ScopeType.TEAM, privateTeamId, RoleKind.SUPPORTER);

        em.flush();
        em.clear();
    }

    @Nested
    @DisplayName("GET /action-memos/available-teams")
    class AvailableTeams {

        @Test
        @DisplayName("ロールだけの元管理者には非公開チームが候補に出ない（公開チームは以前どおり出る）")
        void ロールだけの元管理者には非公開チームが出ない() throws Exception {
            List<Long> ids = availableTeamIds(roleOnlyAdminId);

            assertThat(ids).doesNotContain(privateTeamId);
            assertThat(ids).contains(publicTeamId);
        }

        @Test
        @DisplayName("非公開チームに在籍するサポーターにも非公開チームは候補に出ない")
        void サポーターには非公開チームが出ない() throws Exception {
            assertThat(availableTeamIds(supporterId)).doesNotContain(privateTeamId);
        }

        @Test
        @DisplayName("正式メンバーには非公開チームも公開チームも候補に出る（陽性対照）")
        void 正式メンバーには両方出る() throws Exception {
            assertThat(availableTeamIds(memberId)).contains(privateTeamId, publicTeamId);
        }
    }

    @Nested
    @DisplayName("POST /action-memos/{id}/publish-to-team・publish-daily-to-team")
    class Publish {

        @Test
        @DisplayName("ロールだけの元管理者の非公開チームへの投稿は非所属と同じ 404")
        void ロールだけの元管理者の非公開チームへの投稿は404() throws Exception {
            Long memoId = createWorkMemo(roleOnlyAdminId);

            setAuthentication(roleOnlyAdminId);
            mockMvc.perform(post("/api/v1/action-memos/{id}/publish-to-team", memoId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("team_id", privateTeamId))))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("ACTION_MEMO_019"));
            assertThat(countTimelinePosts(privateTeamId)).isZero();
        }

        @Test
        @DisplayName("ロールだけの元管理者の非公開チームへの日次まとめ投稿も 404")
        void ロールだけの元管理者の非公開チームへの日次まとめ投稿は404() throws Exception {
            createWorkMemo(roleOnlyAdminId);

            setAuthentication(roleOnlyAdminId);
            mockMvc.perform(post("/api/v1/action-memos/publish-daily-to-team")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("team_id", privateTeamId))))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("ACTION_MEMO_019"));
            assertThat(countTimelinePosts(privateTeamId)).isZero();
        }

        @Test
        @DisplayName("ロールだけの元管理者でも公開チームへは以前どおり投稿できる")
        void ロールだけの元管理者の公開チームへの投稿は201() throws Exception {
            Long memoId = createWorkMemo(roleOnlyAdminId);

            setAuthentication(roleOnlyAdminId);
            mockMvc.perform(post("/api/v1/action-memos/{id}/publish-to-team", memoId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("team_id", publicTeamId))))
                    .andExpect(status().isCreated());
        }

        @Test
        @DisplayName("正式メンバーは非公開チームへ投稿できる（陽性対照）")
        void 正式メンバーの非公開チームへの投稿は201() throws Exception {
            Long memoId = createWorkMemo(memberId);

            setAuthentication(memberId);
            mockMvc.perform(post("/api/v1/action-memos/{id}/publish-to-team", memoId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("team_id", privateTeamId))))
                    .andExpect(status().isCreated());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private List<Long> availableTeamIds(Long userId) throws Exception {
        setAuthentication(userId);
        String resp = mockMvc.perform(get("/api/v1/action-memos/available-teams"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        List<Long> ids = new ArrayList<>();
        for (JsonNode node : objectMapper.readTree(resp).path("data")) {
            ids.add(node.path("id").asLong());
        }
        return ids;
    }

    private long countTimelinePosts(Long teamId) {
        return ((Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM timeline_posts WHERE scope_type = 'TEAM' AND scope_id = :sid")
                .setParameter("sid", teamId)
                .getSingleResult()).longValue();
    }

    private void setAuthentication(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private String json(Object body) throws Exception {
        return objectMapper.writeValueAsString(body);
    }

    private Long createWorkMemo(Long userId) throws Exception {
        setAuthentication(userId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("content", "仕事メモ");
        body.put("category", "WORK");
        String resp = mockMvc.perform(post("/api/v1/action-memos")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(body)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(resp).path("data").path("id").asLong();
    }

    private Long insertUser(String email) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'AM投稿先', 'テスト', 'AM投稿先テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertTeam(String name, String visibility) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, :visibility, 1, 0, 0, "
                                + "CONCAT('amcap-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .setParameter("visibility", visibility)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }
}
