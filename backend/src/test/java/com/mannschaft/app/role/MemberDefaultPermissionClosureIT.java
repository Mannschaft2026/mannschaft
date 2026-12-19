package com.mannschaft.app.role;

import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * 陣 A4-7 T3a・S5b（AC-7）: MEMBER の既定権限。閉鎖中は 2 件（{@code MANAGE_SCHEDULES}・{@code MANAGE_POSTS}）で表示・保存し、
 * 範囲外の {@code MANAGE_FILES} の保存値は変えない（行があっても無くても触らない）。{@code MANAGE_FILES} を含む保存は 403。
 * 開放中は 3 件の完全指定。構造の誤りは 400。表示版の不一致は 409。
 */
@Transactional
@DisplayName("MEMBER 既定権限の閉鎖（A4-7 T3a / S5b・AC-7）")
class MemberDefaultPermissionClosureIT extends AbstractPermissionScopeIT {

    private static final String TWO = "{\"permissions\":[{\"name\":\"MANAGE_SCHEDULES\",\"enabled\":true},"
            + "{\"name\":\"MANAGE_POSTS\",\"enabled\":true}]}";
    private static final String THREE = "{\"permissions\":[{\"name\":\"MANAGE_SCHEDULES\",\"enabled\":true},"
            + "{\"name\":\"MANAGE_FILES\",\"enabled\":false},{\"name\":\"MANAGE_POSTS\",\"enabled\":true}]}";

    private Long teamId;
    private Long adminId;
    private Long deputyId;
    private Long otherAdminId;

    @BeforeEach
    void setUp() {
        teamId = team("a47t3a-mdp-a");
        Long otherTeam = team("a47t3a-mdp-b");
        adminId = admin(926_121_801L, ScopeType.TEAM, teamId);
        deputyId = deputy(926_121_802L, ScopeType.TEAM, teamId);
        otherAdminId = admin(926_121_803L, ScopeType.TEAM, otherTeam);
        memberCeiling("MANAGE_SCHEDULES", true);
        memberCeiling("MANAGE_FILES", false);
        memberCeiling("MANAGE_POSTS", false);
        flushAndClear();
    }

    private MockHttpServletRequestBuilder putReq(String body) {
        return put("/api/v1/admin/member-permissions").param("scopeType", "TEAM").param("scopeId", teamId.toString())
                .contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private MvcResult perform(MockHttpServletRequestBuilder builder, Long userId) throws Exception {
        return mockMvc.perform(builder.with(as(userId))).andReturn();
    }

    @Nested
    @ExtendedScopeClosed
    @DisplayName("閉鎖中")
    class Closed {

        @Test
        @DisplayName("GET は 2 件（MANAGE_FILES を返さない）。保存値は変えない")
        void GETは2件() throws Exception {
            memberDefaultOverride("TEAM", teamId, "MANAGE_FILES", true);
            flushAndClear();
            MvcResult r = perform(get("/api/v1/admin/member-permissions").param("scopeType", "TEAM")
                    .param("scopeId", teamId.toString()), adminId);
            assertThat(r.getResponse().getStatus()).isEqualTo(200);
            List<String> names = JsonPath.read(r.getResponse().getContentAsString(), "$.data.permissions[*].name");
            assertThat(names).containsExactly("MANAGE_SCHEDULES", "MANAGE_POSTS");
            assertThat(r.getResponse().getHeader(HEADER)).isEqualTo("CLOSED");
            assertThat(memberDefaultRows("TEAM", teamId)).containsKey("MANAGE_FILES");
        }

        @Test
        @DisplayName("2 件の PUT は 200。MANAGE_FILES の既存の行（有効）は変わらない")
        void 二件のPUTは成功しMANAGE_FILESの行は不変() throws Exception {
            memberDefaultOverride("TEAM", teamId, "MANAGE_FILES", true);
            flushAndClear();
            String before = memberDefaultRows("TEAM", teamId).get("MANAGE_FILES");

            MvcResult r = perform(putReq(TWO), adminId);

            assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(200);
            List<String> names = JsonPath.read(r.getResponse().getContentAsString(), "$.data.permissions[*].name");
            assertThat(names).containsExactly("MANAGE_SCHEDULES", "MANAGE_POSTS");
            em.clear();
            Map<String, String> after = memberDefaultRows("TEAM", teamId);
            assertThat(after.get("MANAGE_FILES")).as("MANAGE_FILES の行は作り直しも更新もしない").isEqualTo(before);
            assertThat(after.get("MANAGE_POSTS")).startsWith("true/");
            assertThat(after.get("MANAGE_SCHEDULES")).startsWith("true/");
        }

        @Test
        @DisplayName("MANAGE_FILES の行が無いスコープで 2 件を保存しても、MANAGE_FILES の行は作られない")
        void 行が無ければ作らない() throws Exception {
            MvcResult r = perform(putReq(TWO), adminId);
            assertThat(r.getResponse().getStatus()).isEqualTo(200);
            em.clear();
            assertThat(memberDefaultRows("TEAM", teamId)).containsOnlyKeys("MANAGE_SCHEDULES", "MANAGE_POSTS");
        }

        @Test
        @DisplayName("MANAGE_FILES を含む PUT（3 件・2 件とも）は 403 FEATURE_GATE_001・更新 0")
        void MANAGE_FILESを含むと403() throws Exception {
            memberDefaultOverride("TEAM", teamId, "MANAGE_POSTS", false);
            flushAndClear();
            Map<String, String> before = memberDefaultRows("TEAM", teamId);
            for (String body : List.of(THREE,
                    "{\"permissions\":[{\"name\":\"MANAGE_SCHEDULES\",\"enabled\":true},{\"name\":\"MANAGE_FILES\",\"enabled\":true}]}")) {
                MvcResult r = perform(putReq(body), adminId);
                assertThat(r.getResponse().getStatus()).as(body).isEqualTo(403);
                assertThat(errorCode(r)).isEqualTo("FEATURE_GATE_001");
            }
            em.clear();
            assertThat(memberDefaultRows("TEAM", teamId)).isEqualTo(before);
        }

        @Test
        @DisplayName("構造の誤り（重複・null・未知・欠落）は 400、1 件・4 件は Bean Validation の 400。いずれも更新 0")
        void 構造の誤りは400() throws Exception {
            List<String> bodies = List.of(
                    "{\"permissions\":[{\"name\":\"MANAGE_SCHEDULES\",\"enabled\":true},{\"name\":\"MANAGE_SCHEDULES\",\"enabled\":true}]}",
                    "{\"permissions\":[{\"name\":\"MANAGE_SCHEDULES\",\"enabled\":true},{\"name\":\"MANAGE_POSTS\",\"enabled\":null}]}",
                    "{\"permissions\":[{\"name\":\"MANAGE_SCHEDULES\",\"enabled\":true},{\"name\":\"UNKNOWN\",\"enabled\":true}]}",
                    "{\"permissions\":[{\"name\":\"MANAGE_SCHEDULES\",\"enabled\":true}]}",
                    "{\"permissions\":[{\"name\":\"MANAGE_SCHEDULES\",\"enabled\":true},{\"name\":\"MANAGE_POSTS\",\"enabled\":true},"
                            + "{\"name\":\"MANAGE_FILES\",\"enabled\":true},{\"name\":\"MANAGE_CONTENT\",\"enabled\":true}]}",
                    "{\"permissions\":null}");
            for (String body : bodies) {
                MvcResult r = perform(putReq(body), adminId);
                assertThat(r.getResponse().getStatus()).as(body).isEqualTo(400);
            }
            em.clear();
            assertThat(memberDefaultRows("TEAM", teamId)).isEmpty();
        }

        @Test
        @DisplayName("表示版の不一致（OPEN を添えた）は 409 FEATURE_GATE_002・更新 0。不正な値は 400 FEATURE_GATE_003")
        void 表示版の照合() throws Exception {
            MvcResult mismatch = perform(putReq(TWO).header(HEADER, "OPEN"), adminId);
            assertThat(mismatch.getResponse().getStatus()).isEqualTo(409);
            assertThat(errorCode(mismatch)).isEqualTo("FEATURE_GATE_002");
            MvcResult invalid = perform(putReq(TWO).header(HEADER, "closed"), adminId);
            assertThat(invalid.getResponse().getStatus()).isEqualTo(400);
            assertThat(errorCode(invalid)).isEqualTo("FEATURE_GATE_003");
            MvcResult match = perform(putReq(TWO).header(HEADER, "CLOSED"), adminId);
            assertThat(match.getResponse().getStatus()).isEqualTo(200);
        }

        @Test
        @DisplayName("認可が先: DEPUTY_ADMIN・他チームの ADMIN は MANAGE_FILES を含めても 403 COMMON_002（閉鎖の 403 より先）")
        void 認可が閉鎖より先() throws Exception {
            for (Long actor : List.of(deputyId, otherAdminId)) {
                MvcResult r = perform(putReq(THREE).header(HEADER, "OPEN"), actor);
                assertThat(r.getResponse().getStatus()).isEqualTo(403);
                assertThat(errorCode(r)).isEqualTo("COMMON_002");
            }
        }
    }

    @Nested
    @DisplayName("開放中")
    class Open {

        @Test
        @DisplayName("GET は 3 件。3 件の PUT は 200、2 件は 400")
        void 開放中は3件() throws Exception {
            MvcResult g = perform(get("/api/v1/admin/member-permissions").param("scopeType", "TEAM")
                    .param("scopeId", teamId.toString()), adminId);
            List<String> names = JsonPath.read(g.getResponse().getContentAsString(), "$.data.permissions[*].name");
            assertThat(names).containsExactly("MANAGE_SCHEDULES", "MANAGE_FILES", "MANAGE_POSTS");

            MvcResult two = perform(putReq(TWO), adminId);
            assertThat(two.getResponse().getStatus()).isEqualTo(400);
            em.clear();
            assertThat(memberDefaultRows("TEAM", teamId)).isEmpty();

            MvcResult three = perform(putReq(THREE), adminId);
            assertThat(three.getResponse().getStatus()).isEqualTo(200);
            em.clear();
            assertThat(memberDefaultRows("TEAM", teamId)).containsOnlyKeys("MANAGE_SCHEDULES", "MANAGE_FILES", "MANAGE_POSTS");
        }
    }
}
