package com.mannschaft.app.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.role.service.MembershipGrantService;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import jakarta.persistence.NoResultException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 閉鎖中は新しい応援者（SUPPORTER）を招待経路で作れないことの実 HTTP・実 DB 試験（陣 A3-4 追補・検分 H2）。
 *
 * <p>応援者は範囲外機能（サポーター）。閉鎖中は SUPPORTER ロールの共有招待の発行・承諾、参加申請承認など
 * {@code MembershipGrantService#grantRole} での付与を {@code 403 FEATURE_GATE_001} で拒否する。MEMBER は従来どおり。
 * 開放中は従来どおり SUPPORTER を発行・承諾できる（回帰）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("閉鎖中は招待経路で新しい応援者を作れない（陣 A3-4 追補 H2）")
class SupporterInviteClosureIT extends AbstractGlobalSearchIT {

    private static final String GATE = "FEATURE_GATE_001";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private MembershipGrantService grantService;

    private final List<Long> teamIds = new ArrayList<>();
    private final List<Long> userIds = new ArrayList<>();

    @AfterEach
    void cleanUpFixtures() {
        for (Long teamId : teamIds) {
            jdbc.update("DELETE c FROM invite_token_claims c JOIN invite_tokens t ON t.id = c.token_id WHERE t.team_id = ?",
                    teamId);
            jdbc.update("DELETE FROM invite_tokens WHERE team_id = ?", teamId);
        }
        for (Long userId : userIds) {
            jdbc.update("DELETE FROM audit_logs WHERE user_id = ? OR target_user_id = ?", userId, userId);
            jdbc.update("DELETE i FROM my_scope_folder_items i JOIN my_scope_folders f ON f.id = i.folder_id "
                    + "WHERE f.user_id = ?", userId);
            jdbc.update("DELETE FROM my_scope_folders WHERE user_id = ?", userId);
        }
        teamIds.clear();
        userIds.clear();
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("閉鎖中: SUPPORTER ロールの共有招待の発行は 403 FEATURE_GATE_001（招待行を作らない）")
    void 閉鎖中は応援者招待を発行できない() throws Exception {
        Fixture f = fixture();
        var res = issueRaw(f, "SUPPORTER");
        assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(403);
        assertThat(code(res.getContentAsString())).isEqualTo(GATE);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM invite_tokens WHERE team_id = ?", Long.class, f.teamId))
                .isZero();
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("閉鎖中: MEMBER の共有招待は従来どおり発行・参加できる")
    void 閉鎖中もメンバー招待は使える() throws Exception {
        Fixture f = fixture();
        var res = issueRaw(f, "MEMBER");
        assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(201);
        String token = mapper.readTree(res.getContentAsString()).path("data").path("token").asText();
        Long joiner = joiner("member");
        var join = http(post("/api/v1/invite/" + token + "/join"), joiner).andReturn().getResponse();
        assertThat(join.getStatus()).as(join.getContentAsString()).isEqualTo(200);
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("閉鎖中: 閉鎖前に発行された SUPPORTER 招待の承諾は 403 FEATURE_GATE_001（在籍・使用回数を作らない）")
    void 閉鎖中は発行済みの応援者招待を承諾できない() throws Exception {
        Fixture f = fixture();
        var res = issueRaw(f, "MEMBER");
        assertThat(res.getStatus()).isEqualTo(201);
        String token = mapper.readTree(res.getContentAsString()).path("data").path("token").asText();
        // 閉鎖前に発行された SUPPORTER 招待を再現する（ロールだけ SUPPORTER へ差し替える）。
        jdbc.update("UPDATE invite_tokens SET role_id = ? WHERE team_id = ?", roleId("SUPPORTER"), f.teamId);
        Long joiner = joiner("late-supporter");

        var join = http(post("/api/v1/invite/" + token + "/join"), joiner).andReturn().getResponse();

        assertThat(join.getStatus()).as(join.getContentAsString()).isEqualTo(403);
        assertThat(code(join.getContentAsString())).isEqualTo(GATE);
        assertThat(activeRoleKinds(joiner, f.teamId)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT used_count FROM invite_tokens WHERE team_id = ?", Integer.class, f.teamId))
                .isZero();
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("閉鎖中: 参加申請の承認などロール付与（MembershipGrantService#grantRole）で SUPPORTER は 403 FEATURE_GATE_001")
    void 閉鎖中はロール付与で応援者を作れない() {
        Fixture f = fixture();
        Long target = joiner("grant");
        Long supporterRole = roleId("SUPPORTER");

        assertThatThrownBy(() -> grantService.grantRole("TEAM", f.teamId, target, supporterRole, f.adminId, "JOIN_REQUEST"))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode().getCode()).isEqualTo(GATE));
        assertThat(activeRoleKinds(target, f.teamId)).isEmpty();
    }

    @Test
    @DisplayName("開放中: SUPPORTER の共有招待は従来どおり発行でき、承諾すると SUPPORTER として入会する（回帰）")
    void 開放中は応援者招待を使える() throws Exception {
        Fixture f = fixture();
        var res = issueRaw(f, "SUPPORTER");
        assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(201);
        String token = mapper.readTree(res.getContentAsString()).path("data").path("token").asText();
        Long joiner = joiner("open");

        var join = http(post("/api/v1/invite/" + token + "/join"), joiner).andReturn().getResponse();

        assertThat(join.getStatus()).as(join.getContentAsString()).isEqualTo(200);
        assertThat(activeRoleKinds(joiner, f.teamId)).containsExactly("SUPPORTER");
    }

    // ------------------------------------------------------------------

    private record Fixture(Long teamId, String slug, Long adminId) { }

    private Fixture fixture() {
        Long teamId = publicTeam("応援者招待-" + System.nanoTime());
        teamIds.add(teamId);
        String slug = jdbc.queryForObject("SELECT slug FROM teams WHERE id = ?", String.class, teamId);
        Long adminId = joiner("admin");
        inTx(() -> {
            MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
            MembershipTestHelper.insertMembership(em, adminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            return null;
        });
        return new Fixture(teamId, slug, adminId);
    }

    private Long joiner(String label) {
        Long id = viewer("sup-invite-" + label);
        userIds.add(id);
        return id;
    }

    private MockHttpServletResponse issueRaw(Fixture f, String roleName) throws Exception {
        return http(post("/api/v1/teams/" + f.slug + "/invite-tokens")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"roleId\":" + roleId(roleName) + ",\"expiresIn\":\"7d\",\"maxUses\":null}"), f.adminId)
                .andReturn().getResponse();
    }

    private String code(String body) throws Exception {
        JsonNode n = mapper.readTree(body);
        return n.path("error").path("code").asText();
    }

    private List<String> activeRoleKinds(Long userId, Long teamId) {
        return jdbc.queryForList("SELECT role_kind FROM memberships WHERE user_id = ? AND scope_type = 'TEAM' "
                + "AND scope_id = ? AND left_at IS NULL", String.class, userId, teamId);
    }

    private Long roleId(String name) {
        return inTx(() -> {
            try {
                return ((Number) em.createNativeQuery("SELECT id FROM roles WHERE name = :n").setParameter("n", name)
                        .getSingleResult()).longValue();
            } catch (NoResultException e) {
                RoleSeedSupport.ensureCanonical(em, name);
                return ((Number) em.createNativeQuery("SELECT id FROM roles WHERE name = :n").setParameter("n", name)
                        .getSingleResult()).longValue();
            }
        });
    }
}
