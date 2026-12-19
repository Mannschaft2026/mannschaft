package com.mannschaft.app.role;

import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * 陣 A4-7 T3a・S5e-1（AC-8 (10)・AC-19 の T3a 段階）: 権限グループの更新（team PATCH・org PATCH・admin PUT）で、
 * 取得した内容をそのまま送り返したとき。
 *
 * <table>
 *   <tr><th>操作</th><th>ヘッダなし（T3a 段階）</th><th>取得時の版あり</th></tr>
 *   <tr><td>閉鎖 GET → 開放 PATCH／PUT</td><td>200・範囲外の紐付けは残る</td><td>409 FEATURE_GATE_002・保存値不変</td></tr>
 *   <tr><td>開放 GET → 閉鎖 PATCH／PUT（既存 ID を保持）</td><td>200・範囲外の紐付けは残る</td><td>409 FEATURE_GATE_002・保存値不変</td></tr>
 * </table>
 * <p><b>T3b＋T11 でヘッダなしの期待値を 400 {@code FEATURE_GATE_003} に移す</b>（名前の絞り込みと必須化を同時に有効にする）。</p>
 */
@Transactional
@DisplayName("権限グループの更新の表示版（A4-7 T3a / S5e-1）")
class PermissionGroupScopeViewIT extends AbstractPermissionScopeIT {

    private Long teamId;
    private Long orgId;
    private Long teamAdminId;
    private Long orgAdminId;
    private Long teamGroupId;
    private Long orgGroupId;

    private record Route(String label, Long groupId, Long actor, Supplier<MockHttpServletRequestBuilder> list,
                         Function<String, MockHttpServletRequestBuilder> update) {
    }

    @BeforeEach
    void setUp() {
        teamId = team("a47t3a-pgv-t");
        orgId = organization("a47t3a-pgv-o");
        teamAdminId = admin(926_121_821L, ScopeType.TEAM, teamId);
        orgAdminId = admin(926_121_822L, ScopeType.ORGANIZATION, orgId);
        teamGroupId = group(ScopeType.TEAM, teamId, "A47T3a 表示版 チーム", "DEPUTY_ADMIN", "MANAGE_SCHEDULES", "MANAGE_SHIFTS");
        orgGroupId = group(ScopeType.ORGANIZATION, orgId, "A47T3a 表示版 組織", "DEPUTY_ADMIN", "MANAGE_SCHEDULES", "MANAGE_SHIFTS");
        flushAndClear();
    }

    private List<Route> routes() {
        return List.of(
                new Route("team PATCH", teamGroupId, teamAdminId,
                        () -> get("/api/v1/teams/a47t3a-pgv-t/permission-groups"),
                        body -> patch("/api/v1/teams/a47t3a-pgv-t/permission-groups/" + teamGroupId)
                                .contentType(MediaType.APPLICATION_JSON).content(body)),
                new Route("org PATCH", orgGroupId, orgAdminId,
                        () -> get("/api/v1/organizations/a47t3a-pgv-o/permission-groups"),
                        body -> patch("/api/v1/organizations/a47t3a-pgv-o/permission-groups/" + orgGroupId)
                                .contentType(MediaType.APPLICATION_JSON).content(body)),
                new Route("admin PUT", teamGroupId, teamAdminId,
                        () -> get("/api/v1/admin/permission-groups").param("scopeType", "TEAM")
                                .param("scopeId", teamId.toString()),
                        body -> put("/api/v1/admin/permission-groups/" + teamGroupId)
                                .contentType(MediaType.APPLICATION_JSON).content(body)));
    }

    /** 一覧を GET し、対象グループを「そのまま送り返す本文」と応答の表示版を返す（名前は ID に引き直す＝FE のカタログ引きと同じ）。 */
    private String[] fetch(Route route) throws Exception {
        MvcResult r = mockMvc.perform(route.list().get().with(as(route.actor()))).andReturn();
        assertThat(r.getResponse().getStatus()).as(route.label()).isEqualTo(200);
        List<Map<String, Object>> groups = JsonPath.read(r.getResponse().getContentAsString(),
                "$.data[?(@.id == " + route.groupId() + ")]");
        assertThat(groups).hasSize(1);
        Map<String, Object> g = groups.get(0);
        @SuppressWarnings("unchecked")
        List<String> names = (List<String>) g.get("permissions");
        assertThat(names).as("T3a 段階では GET が範囲外の名前も返す").contains("MANAGE_SHIFTS");
        Long[] ids = names.stream().map(this::permission).toArray(Long[]::new);
        return new String[]{r.getResponse().getHeader(HEADER),
                groupJson(g.get("name").toString(), g.get("targetRole").toString(), ids)};
    }

    private void assertTransition(boolean fetchOpen) throws Exception {
        for (Route route : routes()) {
            setOpen(fetchOpen);
            String[] fetched = fetch(route);
            assertThat(fetched[0]).isEqualTo(fetchOpen ? "OPEN" : "CLOSED");
            setOpen(!fetchOpen);

            MvcResult withView = mockMvc.perform(route.update().apply(fetched[1]).header(HEADER, fetched[0])
                    .with(as(route.actor()))).andReturn();
            assertThat(withView.getResponse().getStatus()).as(route.label() + " 版あり").isEqualTo(409);
            assertThat(errorCode(withView)).isEqualTo("FEATURE_GATE_002");
            em.clear();
            assertThat(groupPermissionNames(route.groupId())).containsExactly("MANAGE_SCHEDULES", "MANAGE_SHIFTS");

            MvcResult noHeader = mockMvc.perform(route.update().apply(fetched[1]).with(as(route.actor()))).andReturn();
            assertThat(noHeader.getResponse().getStatus()).as(route.label() + " ヘッダなし（T3a 段階）")
                    .isEqualTo(200);
            em.clear();
            assertThat(groupPermissionNames(route.groupId())).as(route.label() + " 範囲外の紐付けが残る")
                    .containsExactly("MANAGE_SCHEDULES", "MANAGE_SHIFTS");
        }
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("閉鎖 GET → 開放 PATCH／PUT（3 経路）: 版ありは 409、ヘッダなしは 200 で範囲外の紐付けが残る")
    void 閉鎖で取得して開放で保存() throws Exception {
        assertTransition(false);
    }

    @Test
    @DisplayName("開放 GET → 閉鎖 PATCH／PUT（3 経路）: 版ありは 409、ヘッダなしは 200 で範囲外の紐付けが残る")
    void 開放で取得して閉鎖で保存() throws Exception {
        assertTransition(true);
    }
}
