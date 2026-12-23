package com.mannschaft.app.admin;

import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.role.AbstractPermissionScopeIT;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

/**
 * 陣 A4-7 T3a・S5f（AC-18）: 管理用の単件割当・解除（{@code PATCH /api/v1/admin/permission-groups/{id}/assign|unassign/{userId}}）を
 * 差分操作にする。これまでは全件置換に {@code List.of(id)}・{@code List.of()} を渡していたため、ほかの割当が消えていた
 * （開閉に関係なく存在した既存の欠陥）。
 *
 * <ul>
 *   <li>既存の A に B を単件で割り当てると A・B が残る。A・B から B を単件で解除すると A が残る。残した行の
 *       {@code assignedBy}・{@code createdAt} は変わらない（変わる行だけを INSERT・DELETE）。</li>
 *   <li>他スコープ・存在しないグループは、割当・解除とも 404 {@code ROLE_006}・DB 不変（差分の前に検証）。</li>
 *   <li>割り当てていないグループの解除は 200・DB 不変。割当済みの再割当は 200・DB 不変（重複行を作らない。閉鎖中の範囲外でも）。</li>
 *   <li>閉鎖中に範囲外を含むグループを新規に追加すると 403 {@code FEATURE_GATE_001}。範囲外を含むグループの解除は 200。</li>
 *   <li>同じ利用者への別々のグループの並行割当は両方残る（{@link AdminPermissionGroupSingleAssignConcurrencyIT}）。</li>
 * </ul>
 */
@Transactional
@DisplayName("管理用の単件割当・解除の差分化（A4-7 T3a / S5f・AC-18）")
class AdminPermissionGroupSingleAssignIT extends AbstractPermissionScopeIT {

    private static final long MISSING_GROUP_ID = 987_654_321L;

    private Long teamId;
    private Long adminId;
    private Long targetId;
    private Long otherAdminId;
    private Long memberId;
    private Long groupA;
    private Long groupB;
    private Long groupOut;
    private Long groupOut2;
    private Long otherScopeGroup;

    @BeforeEach
    void setUp() {
        teamId = team("a47t3a-single-t");
        Long otherTeam = team("a47t3a-single-x");
        adminId = admin(926_121_851L, ScopeType.TEAM, teamId);
        targetId = deputy(926_121_852L, ScopeType.TEAM, teamId);
        otherAdminId = admin(926_121_853L, ScopeType.TEAM, otherTeam);
        memberId = member(926_121_854L, ScopeType.TEAM, teamId);
        groupA = group(ScopeType.TEAM, teamId, "単件A", "DEPUTY_ADMIN", "MANAGE_SCHEDULES");
        groupB = group(ScopeType.TEAM, teamId, "単件B", "DEPUTY_ADMIN", "MANAGE_POSTS");
        groupOut = group(ScopeType.TEAM, teamId, "単件範囲外", "DEPUTY_ADMIN", "MANAGE_SCHEDULES", "MANAGE_SHIFTS");
        groupOut2 = group(ScopeType.TEAM, teamId, "単件範囲外2", "DEPUTY_ADMIN", "MANAGE_FILES");
        otherScopeGroup = group(ScopeType.TEAM, otherTeam, "他チーム", "DEPUTY_ADMIN", "MANAGE_SCHEDULES");
        flushAndClear();
    }

    private MvcResult single(String op, Long groupId, Long userId, Long actor, Long scopeId) throws Exception {
        return mockMvc.perform(patch("/api/v1/admin/permission-groups/" + groupId + "/" + op + "/" + userId)
                .param("scopeType", "TEAM").param("scopeId", scopeId.toString()).with(as(actor))).andReturn();
    }

    private MvcResult single(String op, Long groupId) throws Exception {
        return single(op, groupId, targetId, adminId, teamId);
    }

    private List<String> rows() {
        em.clear();
        return assignmentRows(targetId);
    }

    @Test
    @DisplayName("A がある利用者に B を単件で割り当てると A・B が残り、A の行（assignedBy・createdAt）は変わらない")
    void 単件割当で他の割当が残る() throws Exception {
        assign(targetId, groupA, adminId);
        flushAndClear();
        String rowA = rows().get(0);

        MvcResult r = single("assign", groupB);

        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(assignedGroupIds(targetId)).containsExactly(groupA, groupB);
        assertThat(rows()).contains(rowA);
    }

    @Test
    @DisplayName("A・B から B を単件で解除すると A が残り、A の行は変わらない")
    void 単件解除で他の割当が残る() throws Exception {
        assign(targetId, groupA, adminId);
        assign(targetId, groupB, adminId);
        flushAndClear();
        String rowA = rows().get(0);

        MvcResult r = single("unassign", groupB);

        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        assertThat(rows()).containsExactly(rowA);
    }

    @Test
    @DisplayName("他スコープ・存在しないグループは、割当・解除とも 404 ROLE_006・DB 不変")
    void 他スコープと不存在は404() throws Exception {
        assign(targetId, groupA, adminId);
        flushAndClear();
        List<String> before = rows();
        for (String op : List.of("assign", "unassign")) {
            for (Long gid : List.of(otherScopeGroup, MISSING_GROUP_ID)) {
                MvcResult r = single(op, gid);
                assertThat(r.getResponse().getStatus()).as(op + " " + gid).isEqualTo(404);
                assertThat(errorCode(r)).isEqualTo("ROLE_006");
            }
        }
        assertThat(rows()).isEqualTo(before);
    }

    @Test
    @DisplayName("割り当てていないグループの解除は 200・DB 不変。割当済みの再割当は 200・DB 不変（重複行なし）")
    void 冪等() throws Exception {
        assign(targetId, groupA, adminId);
        flushAndClear();
        List<String> before = rows();
        assertThat(single("unassign", groupB).getResponse().getStatus()).isEqualTo(200);
        assertThat(rows()).isEqualTo(before);
        assertThat(single("assign", groupA).getResponse().getStatus()).isEqualTo(200);
        assertThat(rows()).isEqualTo(before);
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("閉鎖中: 範囲外を含む B の新規割当は 403・DB 不変。範囲外を含む既存の割当は、範囲内 B の割当・解除の後も残る")
    void 閉鎖中の新規割当() throws Exception {
        assign(targetId, groupOut, adminId);
        flushAndClear();
        String rowOut = rows().get(0);

        MvcResult denied = single("assign", groupOut2);
        assertThat(denied.getResponse().getStatus()).isEqualTo(403);
        assertThat(errorCode(denied)).isEqualTo("FEATURE_GATE_001");
        assertThat(rows()).containsExactly(rowOut);

        assertThat(single("assign", groupB).getResponse().getStatus()).isEqualTo(200);
        assertThat(assignedGroupIds(targetId)).containsExactlyInAnyOrder(groupOut, groupB);
        assertThat(single("unassign", groupB).getResponse().getStatus()).isEqualTo(200);
        assertThat(rows()).containsExactly(rowOut);
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("閉鎖中: 割当済みの範囲外を含むグループを再び割り当てると 200・DB 不変。解除は 200")
    void 閉鎖中の再割当と解除() throws Exception {
        assign(targetId, groupOut, adminId);
        flushAndClear();
        List<String> before = rows();
        assertThat(single("assign", groupOut).getResponse().getStatus()).isEqualTo(200);
        assertThat(rows()).isEqualTo(before);
        assertThat(single("unassign", groupOut).getResponse().getStatus()).isEqualTo(200);
        assertThat(rows()).isEmpty();
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("閉鎖中: 取得時の版（OPEN）を添えると 409（再割当でも照合する）")
    void 表示版の照合() throws Exception {
        assign(targetId, groupOut, adminId);
        flushAndClear();
        List<String> before = rows();
        for (Long gid : List.of(groupOut, groupB)) {
            MvcResult r = mockMvc.perform(patch("/api/v1/admin/permission-groups/" + gid + "/assign/" + targetId)
                    .param("scopeType", "TEAM").param("scopeId", teamId.toString())
                    .header(HEADER, "OPEN").with(as(adminId))).andReturn();
            assertThat(r.getResponse().getStatus()).isEqualTo(409);
        }
        assertThat(rows()).isEqualTo(before);
    }

    @Test
    @DisplayName("認可: 他チームの ADMIN（自チームの scopeId）は 404、一般メンバーは 403。いずれも DB 不変")
    void 認可() throws Exception {
        assign(targetId, groupA, adminId);
        flushAndClear();
        List<String> before = rows();
        MvcResult cross = single("unassign", groupA, targetId, otherAdminId,
                ((Number) em.createNativeQuery("SELECT team_id FROM permission_groups WHERE id = :g")
                        .setParameter("g", otherScopeGroup).getSingleResult()).longValue());
        assertThat(cross.getResponse().getStatus()).isEqualTo(404);
        MvcResult outsider = single("unassign", groupA, targetId, otherAdminId, teamId);
        assertThat(outsider.getResponse().getStatus()).isEqualTo(403);
        MvcResult member = single("assign", groupB, targetId, memberId, teamId);
        assertThat(member.getResponse().getStatus()).isEqualTo(403);
        assertThat(rows()).isEqualTo(before);
    }
}
