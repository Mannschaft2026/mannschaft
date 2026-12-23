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
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * 陣 A4-7 T3a・S5e-2: 既定権限の更新で、取得した内容をそのまま送り返したとき、開閉をまたぐ保存は保存値を変えない
 * （既定権限の更新は最後まで OPTIONAL。T3b＋T11 でも期待値は変えない）。
 *
 * <table>
 *   <tr><th>操作</th><th>ヘッダなし</th><th>取得時の版あり</th></tr>
 *   <tr><td>閉鎖 GET（2 件）→ 開放 PUT</td><td>400（開放中は 3 件の完全指定）</td><td>409 FEATURE_GATE_002</td></tr>
 *   <tr><td>開放 GET（3 件）→ 閉鎖 PUT</td><td>403 FEATURE_GATE_001（MANAGE_FILES を含む）</td><td>409 FEATURE_GATE_002</td></tr>
 * </table>
 */
@Transactional
@DisplayName("既定権限の更新の表示版（A4-7 T3a / S5e-2）")
class MemberDefaultPermissionScopeViewIT extends AbstractPermissionScopeIT {

    private Long teamId;
    private Long adminId;

    @BeforeEach
    void setUp() {
        teamId = team("a47t3a-mdpv");
        adminId = admin(926_121_811L, ScopeType.TEAM, teamId);
        memberCeiling("MANAGE_SCHEDULES", true);
        memberCeiling("MANAGE_FILES", false);
        memberCeiling("MANAGE_POSTS", false);
        memberDefaultOverride("TEAM", teamId, "MANAGE_FILES", true);
        memberDefaultOverride("TEAM", teamId, "MANAGE_POSTS", true);
        flushAndClear();
    }

    /** GET して、応答の表示版と「そのまま送り返す本文」を得る。 */
    private String[] fetch() throws Exception {
        MvcResult r = mockMvc.perform(get("/api/v1/admin/member-permissions").param("scopeType", "TEAM")
                .param("scopeId", teamId.toString()).with(as(adminId))).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        List<Map<String, Object>> items = JsonPath.read(r.getResponse().getContentAsString(), "$.data.permissions");
        String body = "{\"permissions\":[" + items.stream()
                .map(i -> "{\"name\":\"" + i.get("name") + "\",\"enabled\":" + i.get("enabled") + "}")
                .collect(Collectors.joining(",")) + "]}";
        return new String[]{r.getResponse().getHeader(HEADER), body};
    }

    private MockHttpServletRequestBuilder putReq(String body) {
        return put("/api/v1/admin/member-permissions").param("scopeType", "TEAM").param("scopeId", teamId.toString())
                .contentType(MediaType.APPLICATION_JSON).content(body).with(as(adminId));
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("閉鎖 GET → 開放 PUT: ヘッダなしは 400、取得時の版ありは 409。保存値は不変")
    void 閉鎖で取得して開放で保存() throws Exception {
        String[] fetched = fetch();
        assertThat(fetched[0]).isEqualTo("CLOSED");
        Map<String, String> before = memberDefaultRows("TEAM", teamId);
        setOpen(true);

        MvcResult noHeader = mockMvc.perform(putReq(fetched[1])).andReturn();
        assertThat(noHeader.getResponse().getStatus()).isEqualTo(400);
        MvcResult withView = mockMvc.perform(putReq(fetched[1]).header(HEADER, fetched[0])).andReturn();
        assertThat(withView.getResponse().getStatus()).isEqualTo(409);
        assertThat(errorCode(withView)).isEqualTo("FEATURE_GATE_002");

        em.clear();
        assertThat(memberDefaultRows("TEAM", teamId)).isEqualTo(before);
    }

    @Test
    @DisplayName("開放 GET → 閉鎖 PUT: ヘッダなしは 403 FEATURE_GATE_001、取得時の版ありは 409。保存値は不変")
    void 開放で取得して閉鎖で保存() throws Exception {
        String[] fetched = fetch();
        assertThat(fetched[0]).isEqualTo("OPEN");
        Map<String, String> before = memberDefaultRows("TEAM", teamId);
        setOpen(false);

        MvcResult noHeader = mockMvc.perform(putReq(fetched[1])).andReturn();
        assertThat(noHeader.getResponse().getStatus()).isEqualTo(403);
        assertThat(errorCode(noHeader)).isEqualTo("FEATURE_GATE_001");
        MvcResult withView = mockMvc.perform(putReq(fetched[1]).header(HEADER, fetched[0])).andReturn();
        assertThat(withView.getResponse().getStatus()).isEqualTo(409);
        assertThat(errorCode(withView)).isEqualTo("FEATURE_GATE_002");

        em.clear();
        assertThat(memberDefaultRows("TEAM", teamId)).isEqualTo(before);
    }
}
