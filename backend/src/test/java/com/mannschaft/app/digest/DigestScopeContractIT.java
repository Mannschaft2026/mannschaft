package com.mannschaft.app.digest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.digest.entity.TimelineDigestConfigEntity;
import com.mannschaft.app.digest.repository.TimelineDigestConfigRepository;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 認可根治戦役 Wave2 トランシェ2C: digest ドメイン API 契約テスト（試練）。
 *
 * <p>正本: {@code .claude/campaigns/2026-07-10-authz-idor-audit.md}（digest 節。
 * 「Config/Generation 全体が認可なし」）・{@code AccessControlService}
 * （{@code checkMembership}/{@code checkAdminOrAbove}）。
 * 金型: {@code ParkingScopeContractIT}（{@code @AutoConfigureMockMvc(addFilters=false)} + 実 MySQL。
 * 越境 403/404 はアプリ層例外として認可フィルタ無効でも検証できる）。</p>

 * <p>担当スコープ（他は対象外）:</p>
 * <ul>
 *   <li>DigestGenerationService generate/regenerate/publish/discard/edit（変更系）:
 *       checkAdminOrAbove。ID 直指定エンドポイントは entity 由来 scope で検証（BOLA対策）</li>
 *   <li>DigestGenerationService list/getDetail（閲覧系）: checkMembership（詳細の所属外は404）</li>
 *   <li>DigestConfigService getConfig（閲覧系）=checkMembership、
 *       createOrUpdateConfig/deleteConfig（変更系）=ADMIN / DEPUTY_ADMIN</li>
 *   <li>generate と config の変更は、非公開チームの在籍の無いロールだけの元管理者を拒否する（CMP-261229-0332。
 *       {@code isScopeAdminOrAboveWithoutExemption}）</li>
 *   <li>DIGEST_011/DIGEST_014 の 404 マッピング（GlobalExceptionHandler・存在秘匿）</li>
 *   <li>ID 直指定の操作は、所属外には実在 ID でも不在と同じ 404 DIGEST_011（CMP-261226-0124）。
 *       非公開チームのロールだけの元管理者も所属外（F00 §20.2 規則 9）</li>
 *   <li>DigestAdminController(/api/v1/system-admin/**) は SecurityConfig の
 *       hasRole("SYSTEM_ADMIN") 包括ルールが既に適用済みのため本 IT の対象外</li>
 * </ul>
 *
 * <p>ADMIN 役の被験者は {@code checkMembership}（memberships 表）と
 * {@code checkAdminOrAbove}（user_roles 表）の両方を満たすよう二重に seed する
 * （認可根治戦役 Wave0+1 で確立した既知の地雷）。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("digest ドメイン API 契約テスト（認可根治 Wave2 トランシェ2C）")
class DigestScopeContractIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @PersistenceContext
    private EntityManager em;

    @Autowired
    private TimelineDigestConfigRepository configRepository;

    private Long teamAId;
    private Long teamBId;
    private Long adminAId;
    private Long adminBId;
    private Long memberAId;
    private Long outsiderId;

    @BeforeEach
    void setUp() {
        insertRoleIfAbsent("ADMIN", "管理者", 2);

        teamAId = insertTeam("DG認可契約チームA");
        teamBId = insertTeam("DG認可契約チームB");

        adminAId = insertUser("dg-authz-admin-a@example.com");
        adminBId = insertUser("dg-authz-admin-b@example.com");
        memberAId = insertUser("dg-authz-member-a@example.com");
        outsiderId = insertUser("dg-authz-outsider@example.com");

        // ADMIN 役は checkMembership(memberships) と checkAdminOrAbove(user_roles) の両方を満たす必要がある
        MembershipTestHelper.insertUserRole(em, adminAId, "ADMIN", teamAId, null);
        MembershipTestHelper.insertMembership(em, adminAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminBId, "ADMIN", teamBId, null);
        MembershipTestHelper.insertMembership(em, adminBId, ScopeType.TEAM, teamBId, RoleKind.MEMBER);

        // memberA はチームAの一般メンバー（ADMIN権限なし）
        MembershipTestHelper.insertMembership(em, memberAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);

        // outsiderId はどちらのチームにも一切所属しない

        em.flush();
        em.clear();
    }

    // ═════════════════════════════════════════════════════════════════════
    // ダイジェスト生成・一覧・詳細（DigestGenerationService）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("ダイジェスト生成(generate)")
    class Generate {

        @Test
        @DisplayName("非ADMINメンバーの手動生成は403（変更系はcheckAdminOrAbove）")
        void 非ADMINメンバーの手動生成は403() throws Exception {
            setAuthentication(memberAId);

            mockMvc.perform(post("/api/v1/timeline-digest/generate")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(generateBody(teamAId))))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("他チームADMINが request の scopeId にチームAを指定して生成すると403（越境拒否）")
        void 他チームADMINの越境生成は403() throws Exception {
            setAuthentication(adminBId); // チームBのADMINがチームAのダイジェスト生成を試みる

            mockMvc.perform(post("/api/v1/timeline-digest/generate")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(generateBody(teamAId))))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("非メンバーの手動生成は403")
        void 非メンバーの手動生成は403() throws Exception {
            setAuthentication(outsiderId);

            mockMvc.perform(post("/api/v1/timeline-digest/generate")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(generateBody(teamAId))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当ADMINのTEMPLATE手動生成は成功（2xx）")
        void 正当ADMINの手動生成は成功() throws Exception {
            setAuthentication(adminAId);

            mockMvc.perform(post("/api/v1/timeline-digest/generate")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(generateBody(teamAId))))
                    .andExpect(status().is2xxSuccessful())
                    .andExpect(jsonPath("$.data.id").exists());
        }
    }

    @Nested
    @DisplayName("ダイジェスト一覧(list)・詳細(getDetail)")
    class ListAndDetail {

        @Test
        @DisplayName("非メンバーの一覧取得は403（閲覧系はcheckMembership）")
        void 非メンバーの一覧は403() throws Exception {
            setAuthentication(outsiderId);

            mockMvc.perform(get("/api/v1/timeline-digest")
                            .param("scopeType", "TEAM")
                            .param("scopeId", teamAId.toString()))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("他チームADMINの一覧取得は403（越境拒否）")
        void 他チームADMINの一覧は403() throws Exception {
            setAuthentication(adminBId);

            mockMvc.perform(get("/api/v1/timeline-digest")
                            .param("scopeType", "TEAM")
                            .param("scopeId", teamAId.toString()))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("一般メンバーの一覧取得は200")
        void 一般メンバーの一覧は200() throws Exception {
            setAuthentication(memberAId);

            mockMvc.perform(get("/api/v1/timeline-digest")
                            .param("scopeType", "TEAM")
                            .param("scopeId", teamAId.toString()))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("非メンバーの詳細取得は不在と同じ404")
        void 非メンバーの詳細は404() throws Exception {
            Long digestId = insertDigest(teamAId, "GENERATED");

            setAuthentication(outsiderId);
            mockMvc.perform(get("/api/v1/timeline-digest/{id}", digestId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("DIGEST_011"));
        }

        @Test
        @DisplayName("他チームADMINがチームAのダイジェストIDを直指定して閲覧すると404（BOLA: entity由来scopeで検証・実在秘匿）")
        void 他チームADMINの越境詳細は404() throws Exception {
            Long digestId = insertDigest(teamAId, "GENERATED");

            setAuthentication(adminBId);
            mockMvc.perform(get("/api/v1/timeline-digest/{id}", digestId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("DIGEST_011"));
        }

        @Test
        @DisplayName("正当メンバーの詳細取得は200")
        void 正当メンバーの詳細は200() throws Exception {
            Long digestId = insertDigest(teamAId, "GENERATED");

            setAuthentication(memberAId);
            mockMvc.perform(get("/api/v1/timeline-digest/{id}", digestId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.id").value(digestId));
        }

        @Test
        @DisplayName("不在IDの詳細取得は404（DIGEST_011の404マッピング・存在秘匿）")
        void 不在IDの詳細は404() throws Exception {
            setAuthentication(adminAId);

            mockMvc.perform(get("/api/v1/timeline-digest/{id}", 999_999_999L))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("DIGEST_011"));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ダイジェスト変更系（publish / discard / regenerate / edit）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("ダイジェスト変更系(publish/discard/regenerate/edit)")
    class Mutations {

        @Test
        @DisplayName("非ADMINメンバーの公開は403")
        void 非ADMINメンバーの公開は403() throws Exception {
            Long digestId = insertDigest(teamAId, "GENERATED");

            setAuthentication(memberAId);
            mockMvc.perform(post("/api/v1/timeline-digest/{id}/publish", digestId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("他チームADMINがチームAのダイジェストを公開しようとすると404（BOLA・実在秘匿）")
        void 他チームADMINの越境公開は404() throws Exception {
            Long digestId = insertDigest(teamAId, "GENERATED");

            setAuthentication(adminBId);
            mockMvc.perform(post("/api/v1/timeline-digest/{id}/publish", digestId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("DIGEST_011"));
        }

        @Test
        @DisplayName("CMP-261207-0832: ブログへの書き出し（公開）は MANAGE_CONTENT の無い DEPUTY_ADMIN では 403、持つ DEPUTY_ADMIN は 200")
        void ブログ書き出しはDEPUTYにMANAGE_CONTENTを求める() throws Exception {
            Long deputyNoContent = insertUser("dg-authz-deputy-nc@example.com");
            Long deputy = insertUser("dg-authz-deputy@example.com");
            // 片方にだけ権限グループで MANAGE_CONTENT を付ける
            for (Long user : java.util.List.of(deputyNoContent, deputy)) {
                MembershipTestHelper.insertUserRole(em, user, "DEPUTY_ADMIN", teamAId, null);
                MembershipTestHelper.insertMembership(em, user, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
            }
            MembershipTestHelper.grantTeamDeputyPermission(em, deputy, teamAId, "MANAGE_CONTENT");
            Long digestId = insertDigest(teamAId, "GENERATED");
            em.flush();

            setAuthentication(deputyNoContent);
            mockMvc.perform(post("/api/v1/timeline-digest/{id}/publish", digestId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));

            setAuthentication(deputy);
            mockMvc.perform(post("/api/v1/timeline-digest/{id}/publish", digestId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))
                    .andExpect(status().isCreated());
        }

        @Test
        @DisplayName("非ADMINメンバーの破棄は403")
        void 非ADMINメンバーの破棄は403() throws Exception {
            Long digestId = insertDigest(teamAId, "GENERATED");

            setAuthentication(memberAId);
            mockMvc.perform(delete("/api/v1/timeline-digest/{id}", digestId))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("正当ADMINの破棄は200")
        void 正当ADMINの破棄は200() throws Exception {
            Long digestId = insertDigest(teamAId, "GENERATED");

            setAuthentication(adminAId);
            mockMvc.perform(delete("/api/v1/timeline-digest/{id}", digestId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.status").value("DISCARDED"));
        }

        @Test
        @DisplayName("非ADMINメンバーの再生成は403")
        void 非ADMINメンバーの再生成は403() throws Exception {
            Long digestId = insertDigest(teamAId, "GENERATED");

            setAuthentication(memberAId);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("digestStyle", "TEMPLATE");

            mockMvc.perform(post("/api/v1/timeline-digest/{id}/regenerate", digestId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body)))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当ADMINのTEMPLATE再生成は成功（2xx）")
        void 正当ADMINの再生成は成功() throws Exception {
            Long digestId = insertDigest(teamAId, "GENERATED");

            setAuthentication(adminAId);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("digestStyle", "TEMPLATE");

            mockMvc.perform(post("/api/v1/timeline-digest/{id}/regenerate", digestId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body)))
                    .andExpect(status().is2xxSuccessful())
                    .andExpect(jsonPath("$.data.id").exists());
        }

        @Test
        @DisplayName("他チームADMINがチームAのダイジェストを編集しようとすると404（BOLA・実在秘匿）")
        void 他チームADMINの越境編集は404() throws Exception {
            Long digestId = insertDigest(teamAId, "GENERATED");

            setAuthentication(adminBId);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("generatedTitle", "乗っ取りタイトル");

            mockMvc.perform(patch("/api/v1/timeline-digest/{id}", digestId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body)))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("DIGEST_011"));
        }

        @Test
        @DisplayName("非ADMINメンバーの編集は403")
        void 非ADMINメンバーの編集は403() throws Exception {
            Long digestId = insertDigest(teamAId, "GENERATED");

            setAuthentication(memberAId);
            mockMvc.perform(patch("/api/v1/timeline-digest/{id}", digestId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"generatedTitle\":\"書換\"}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("正当ADMINの編集は200")
        void 正当ADMINの編集は200() throws Exception {
            Long digestId = insertDigest(teamAId, "GENERATED");

            setAuthentication(adminAId);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("generatedTitle", "修正後タイトル");

            mockMvc.perform(patch("/api/v1/timeline-digest/{id}", digestId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.generatedTitle").value("修正後タイトル"));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 所属外からの実在秘匿（CMP-261226-0124）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("所属外の利用者には実在IDと不在IDが同じ応答になる(CMP-261226-0124)")
    class Concealment {

        private static final long ABSENT_ID = 999_999_999L;

        @Test
        @DisplayName("詳細取得")
        void 詳細取得は実在と不在が一致() throws Exception {
            assertSameAsAbsent(id -> get("/api/v1/timeline-digest/{id}", id));
        }

        @Test
        @DisplayName("公開")
        void 公開は実在と不在が一致() throws Exception {
            assertSameAsAbsent(id -> post("/api/v1/timeline-digest/{id}/publish", id)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{}"));
        }

        @Test
        @DisplayName("破棄")
        void 破棄は実在と不在が一致() throws Exception {
            assertSameAsAbsent(id -> delete("/api/v1/timeline-digest/{id}", id));
        }

        @Test
        @DisplayName("再生成")
        void 再生成は実在と不在が一致() throws Exception {
            assertSameAsAbsent(id -> post("/api/v1/timeline-digest/{id}/regenerate", id)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"digestStyle\":\"TEMPLATE\"}"));
        }

        @Test
        @DisplayName("編集")
        void 編集は実在と不在が一致() throws Exception {
            assertSameAsAbsent(id -> patch("/api/v1/timeline-digest/{id}", id)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"generatedTitle\":\"書換\"}"));
        }

        @Test
        @DisplayName("非公開チームで在籍行が無くロールだけの元管理者は所属外（詳細・公開・破棄・再生成・編集が不在と一致しDB不変）")
        void 非公開チームのロールだけの元管理者は所属外() throws Exception {
            Long privateTeamId = insertTeam("DG認可契約 非公開チーム", "MEMBERS_AND_ABOVE");
            Long formerAdmin = insertUser("dg-authz-former-admin@example.com");
            MembershipTestHelper.insertUserRole(em, formerAdmin, "ADMIN", privateTeamId, null);
            Long digestId = insertDigest(privateTeamId, "GENERATED");
            em.flush();
            List<Object> before = digestRow(digestId);
            long digestsBefore = digestCount(privateTeamId);

            setAuthentication(formerAdmin);
            for (LongFunction<MockHttpServletRequestBuilder> request : idOperations()) {
                assertConcealed(request, digestId);
            }

            em.flush();
            em.clear();
            assertThat(digestRow(digestId)).isEqualTo(before);
            assertThat(digestCount(privateTeamId)).isEqualTo(digestsBefore);
        }

        @Test
        @DisplayName("非公開チームの在籍ADMINは従来どおり詳細・編集・公開・破棄ができる")
        void 非公開チームの在籍ADMINは成功() throws Exception {
            Long privateTeamId = insertTeam("DG認可契約 非公開チーム", "MEMBERS_AND_ABOVE");
            Long admin = insertUser("dg-authz-private-admin@example.com");
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN", privateTeamId, null);
            MembershipTestHelper.insertMembership(em, admin, ScopeType.TEAM, privateTeamId, RoleKind.MEMBER);
            Long digestId = insertDigest(privateTeamId, "GENERATED");
            em.flush();

            setAuthentication(admin);
            mockMvc.perform(get("/api/v1/timeline-digest/{id}", digestId))
                    .andExpect(status().isOk());
            mockMvc.perform(patch("/api/v1/timeline-digest/{id}", digestId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"generatedTitle\":\"書換\"}"))
                    .andExpect(status().isOk());
            mockMvc.perform(post("/api/v1/timeline-digest/{id}/publish", digestId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))
                    .andExpect(status().isCreated());
            Long discardTargetId = insertDigest(privateTeamId, "GENERATED");
            mockMvc.perform(delete("/api/v1/timeline-digest/{id}", discardTargetId))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("組織スコープでも部外者には実在IDと不在IDが同じ応答になる")
        void 組織スコープの部外者は実在と不在が一致() throws Exception {
            Long digestId = insertDigest("ORGANIZATION", 999_999L, "GENERATED");
            em.flush();
            List<Object> before = digestRow(digestId);

            setAuthentication(outsiderId);
            for (LongFunction<MockHttpServletRequestBuilder> request : idOperations()) {
                assertConcealed(request, digestId);
            }

            em.flush();
            em.clear();
            assertThat(digestRow(digestId)).isEqualTo(before);
        }

        @Test
        @DisplayName("公開チームでは在籍行を持たずロールだけの管理者は所属外扱いにしない（詳細は403のまま・破棄は従来どおり200）")
        void ロールだけの管理者は所属外にしない() throws Exception {
            Long roleOnlyAdmin = insertUser("dg-authz-role-only-admin@example.com");
            MembershipTestHelper.insertUserRole(em, roleOnlyAdmin, "ADMIN", teamAId, null);
            Long digestId = insertDigest(teamAId, "GENERATED");
            em.flush();

            setAuthentication(roleOnlyAdmin);
            mockMvc.perform(get("/api/v1/timeline-digest/{id}", digestId))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
            mockMvc.perform(delete("/api/v1/timeline-digest/{id}", digestId))
                    .andExpect(status().isOk());
        }

        /** ID 直指定の 5 経路。 */
        private List<LongFunction<MockHttpServletRequestBuilder>> idOperations() {
            return List.of(
                    id -> get("/api/v1/timeline-digest/{id}", id),
                    id -> post("/api/v1/timeline-digest/{id}/publish", id)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"),
                    id -> delete("/api/v1/timeline-digest/{id}", id),
                    id -> post("/api/v1/timeline-digest/{id}/regenerate", id)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"digestStyle\":\"TEMPLATE\"}"),
                    id -> patch("/api/v1/timeline-digest/{id}", id)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"generatedTitle\":\"書換\"}"));
        }

        /** 現在の認証利用者に、実在IDが不在IDと同じ 404 DIGEST_011 になる。 */
        private void assertConcealed(LongFunction<MockHttpServletRequestBuilder> request, Long digestId)
                throws Exception {
            List<Object> existing = errorResponse(request.apply(digestId));
            List<Object> absent = errorResponse(request.apply(ABSENT_ID));

            assertThat(absent.get(0)).isEqualTo(404);
            assertThat(absent.get(1)).isEqualTo("DIGEST_011");
            assertThat(existing).isEqualTo(absent);
        }

        /** 公開・破棄・編集で変わる列。 */
        private List<Object> digestRow(Long digestId) {
            Object[] row = (Object[]) em.createNativeQuery(
                            "SELECT status, blog_post_id, generated_title, generated_body "
                                    + "FROM timeline_digests WHERE id = :id")
                    .setParameter("id", digestId)
                    .getSingleResult();
            return java.util.Arrays.asList(row);
        }

        private long digestCount(Long teamId) {
            return ((Number) em.createNativeQuery(
                            "SELECT COUNT(*) FROM timeline_digests WHERE scope_type = 'TEAM' AND scope_id = :id")
                    .setParameter("id", teamId)
                    .getSingleResult()).longValue();
        }

        /** 部外者と他チームADMINで、実在IDと不在IDの status・code・message が一致する。 */
        private void assertSameAsAbsent(LongFunction<MockHttpServletRequestBuilder> request) throws Exception {
            Long digestId = insertDigest(teamAId, "GENERATED");

            for (Long actor : List.of(outsiderId, adminBId)) {
                setAuthentication(actor);
                assertConcealed(request, digestId);
            }
        }

        /** [status, error.code, error.message]。 */
        private List<Object> errorResponse(MockHttpServletRequestBuilder request) throws Exception {
            MockHttpServletResponse response = mockMvc.perform(request).andReturn().getResponse();
            JsonNode error = objectMapper.readTree(response.getContentAsString(StandardCharsets.UTF_8)).path("error");
            return List.of(response.getStatus(), error.path("code").asText(), error.path("message").asText());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 自動生成設定（DigestConfigService）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("自動生成設定(config)")
    class Config {

        @Test
        @DisplayName("非メンバーの設定取得は403（閲覧系はcheckMembership・設定不在の404より優先）")
        void 非メンバーの設定取得は403() throws Exception {
            insertConfig(teamAId, adminAId);

            setAuthentication(outsiderId);
            mockMvc.perform(get("/api/v1/timeline-digest/config")
                            .param("scopeType", "TEAM")
                            .param("scopeId", teamAId.toString()))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("他チームADMINの設定取得は403（越境拒否）")
        void 他チームADMINの設定取得は403() throws Exception {
            insertConfig(teamAId, adminAId);

            setAuthentication(adminBId);
            mockMvc.perform(get("/api/v1/timeline-digest/config")
                            .param("scopeType", "TEAM")
                            .param("scopeId", teamAId.toString()))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("一般メンバーの設定取得は200")
        void 一般メンバーの設定取得は200() throws Exception {
            insertConfig(teamAId, adminAId);

            setAuthentication(memberAId);
            mockMvc.perform(get("/api/v1/timeline-digest/config")
                            .param("scopeType", "TEAM")
                            .param("scopeId", teamAId.toString()))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("設定不在は404（DIGEST_014の404マッピング）")
        void 設定不在は404() throws Exception {
            setAuthentication(memberAId);

            mockMvc.perform(get("/api/v1/timeline-digest/config")
                            .param("scopeType", "TEAM")
                            .param("scopeId", teamAId.toString()))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("DIGEST_014"));
        }

        @Test
        @DisplayName("非ADMINメンバーの設定作成は403（変更系はcheckAdminOrAbove）")
        void 非ADMINメンバーの設定作成は403() throws Exception {
            setAuthentication(memberAId);

            mockMvc.perform(put("/api/v1/timeline-digest/config")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(configBody(teamAId))))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("他チームADMINが request の scopeId にチームAを指定して設定作成すると403（越境拒否）")
        void 他チームADMINの越境設定作成は403() throws Exception {
            setAuthentication(adminBId);

            mockMvc.perform(put("/api/v1/timeline-digest/config")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(configBody(teamAId))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当ADMINの設定新規作成は201")
        void 正当ADMINの設定新規作成は201() throws Exception {
            setAuthentication(adminAId);

            mockMvc.perform(put("/api/v1/timeline-digest/config")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(configBody(teamAId))))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.data").exists());
        }

        @Test
        @DisplayName("非ADMINメンバーの設定削除は403")
        void 非ADMINメンバーの設定削除は403() throws Exception {
            insertConfig(teamAId, adminAId);

            setAuthentication(memberAId);
            mockMvc.perform(delete("/api/v1/timeline-digest/config")
                            .param("scopeType", "TEAM")
                            .param("scopeId", teamAId.toString()))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("正当ADMINの設定削除は204")
        void 正当ADMINの設定削除は204() throws Exception {
            insertConfig(teamAId, adminAId);

            setAuthentication(adminAId);
            mockMvc.perform(delete("/api/v1/timeline-digest/config")
                            .param("scopeType", "TEAM")
                            .param("scopeId", teamAId.toString()))
                    .andExpect(status().isNoContent());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 自動生成の ON/OFF と設定の往復（CMP-261230-2247）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("自動生成設定の保存(CMP-261230-2247)")
    class ConfigPersistence {

        private static final String URL = "/api/v1/timeline-digest/config";

        @ParameterizedTest(name = "現状={0} 送信={1} → {2}")
        @CsvSource({
                "NONE,OMIT,true", "NONE,null,true", "NONE,false,false",
                "false,OMIT,false", "false,null,false", "true,OMIT,true",
                "false,true,true", "true,false,false"})
        @DisplayName("AC-1 isEnabled の遷移（更新は同一 id・deleted_at は null、新規201・更新200）")
        void AC1_isEnabledの遷移(String current, String sent, boolean expected) throws Exception {
            Long existingId = null;
            if (!"NONE".equals(current)) {
                existingId = insertConfig(teamAId, adminAId);
                setEnabled(existingId, Boolean.parseBoolean(current));
            }
            setAuthentication(adminAId);
            Map<String, Object> body = configBody(teamAId);
            if (!"OMIT".equals(sent)) {
                body.put("isEnabled", "null".equals(sent) ? null : Boolean.valueOf(sent));
            }

            mockMvc.perform(putConfig(body))
                    .andExpect(status().is(existingId == null ? 201 : 200))
                    .andExpect(jsonPath("$.data.isEnabled").value(expected));
            flushAndClear();

            List<Object[]> rows = configRows("TEAM", teamAId);
            assertThat(rows).hasSize(1);
            if (existingId != null) {
                assertThat(((Number) rows.get(0)[0]).longValue()).isEqualTo(existingId);
            }
            assertThat(rows.get(0)[1]).isNull();
            assertThat(getConfig("TEAM", teamAId).path("isEnabled").asBoolean()).isEqualTo(expected);
        }

        @Test
        @DisplayName("AC-2 isEnabled=false で更新しても他の全項目は送った値のまま")
        void AC2_OFF更新でも他の項目は保持() throws Exception {
            insertConfig(teamAId, adminAId);
            setAuthentication(adminAId);
            Map<String, Object> body = fullBody(teamAId);
            body.put("isEnabled", false);

            mockMvc.perform(putConfig(body)).andExpect(status().isOk());
            flushAndClear();

            JsonNode data = getConfig("TEAM", teamAId);
            assertThat(data.path("isEnabled").asBoolean()).isFalse();
            assertThat(data.path("scheduleType").asText()).isEqualTo("WEEKLY");
            assertThat(data.path("scheduleTime").asText()).isEqualTo("21:15:00");
            assertThat(data.path("scheduleDayOfWeek").asInt()).isEqualTo(3);
            assertThat(data.path("timezone").asText()).isEqualTo("America/New_York");
            assertThat(data.path("digestStyle").asText()).isEqualTo("NARRATIVE");
            assertThat(data.path("autoPublish").asBoolean()).isTrue();
            assertThat(data.path("includeReactions").asBoolean()).isFalse();
            assertThat(data.path("includePolls").asBoolean()).isFalse();
            assertThat(data.path("includeDiffFromPrevious").asBoolean()).isTrue();
            assertThat(data.path("minPostsThreshold").asInt()).isEqualTo(7);
            assertThat(data.path("maxPostsPerDigest").asInt()).isEqualTo(42);
            assertThat(data.path("contentMaxChars").asInt()).isEqualTo(1234);
            assertThat(data.path("language").asText()).isEqualTo("en");
            assertThat(objectMapper.readTree(data.path("stylePresets").asText()))
                    .isEqualTo(objectMapper.readTree("{\"tone\":\"casual\"}"));
            assertThat(data.path("customPromptSuffix").asText()).isEqualTo("追記してください");
            assertThat(objectMapper.readTree(data.path("autoTagIds").asText()))
                    .isEqualTo(objectMapper.readTree("[1,2]"));
        }

        @Test
        @DisplayName("AC-3 時刻・曜日・タイムゾーンが API と Entity で往復する")
        void AC3_時刻とタイムゾーンの往復() throws Exception {
            setAuthentication(adminAId);

            mockMvc.perform(putConfig(fullBody(teamAId))).andExpect(status().isCreated());
            flushAndClear();

            JsonNode data = getConfig("TEAM", teamAId);
            assertThat(data.path("scheduleTime").asText()).isEqualTo("21:15:00");
            assertThat(data.path("scheduleDayOfWeek").asInt()).isEqualTo(3);
            assertThat(data.path("timezone").asText()).isEqualTo("America/New_York");
            TimelineDigestConfigEntity entity =
                    em.find(TimelineDigestConfigEntity.class, data.path("id").asLong());
            assertThat(entity.getScheduleTime()).isEqualTo(LocalTime.of(21, 15));
        }

        @ParameterizedTest(name = "曜日={0} → {1}")
        @CsvSource({"0,201", "6,201", "-1,400", "7,400"})
        @DisplayName("AC-4 曜日の境界")
        void AC4_曜日の境界(int dayOfWeek, int expectedStatus) throws Exception {
            setAuthentication(adminAId);
            Map<String, Object> body = fullBody(teamAId);
            body.put("scheduleDayOfWeek", dayOfWeek);

            mockMvc.perform(putConfig(body)).andExpect(status().is(expectedStatus));
        }

        @ParameterizedTest(name = "時刻={0}")
        @CsvSource({"00:00", "23:59"})
        @DisplayName("AC-4 時刻の境界は往復で同値")
        void AC4_時刻の境界(String time) throws Exception {
            setAuthentication(adminAId);
            Map<String, Object> body = fullBody(teamAId);
            body.put("scheduleTime", time);

            mockMvc.perform(putConfig(body)).andExpect(status().isCreated());
            flushAndClear();

            assertThat(getConfig("TEAM", teamAId).path("scheduleTime").asText()).isEqualTo(time + ":00");
        }

        @Test
        @DisplayName("AC-4 WEEKLY の曜日省略は DIGEST_016、非 MANUAL の時刻省略は DIGEST_023")
        void AC4_必須項目の欠落() throws Exception {
            setAuthentication(adminAId);
            Map<String, Object> noDay = fullBody(teamAId);
            noDay.remove("scheduleDayOfWeek");
            mockMvc.perform(putConfig(noDay))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("DIGEST_016"));

            Map<String, Object> noTime = fullBody(teamAId);
            noTime.put("scheduleType", "DAILY");
            noTime.remove("scheduleTime");
            mockMvc.perform(putConfig(noTime))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("DIGEST_023"));
        }

        @Test
        @DisplayName("AC-4 MANUAL は時刻 null で保存でき null のまま")
        void AC4_MANUALの時刻null() throws Exception {
            setAuthentication(adminAId);
            Map<String, Object> body = configBody(teamAId);
            body.put("scheduleTime", null);

            mockMvc.perform(putConfig(body)).andExpect(status().isCreated());
            flushAndClear();

            assertThat(getConfig("TEAM", teamAId).path("scheduleTime").isNull()).isTrue();
        }

        @ParameterizedTest(name = "{0}")
        @CsvSource({"MEMBER", "OUTSIDER", "FORMER_ADMIN", "OTHER_TEAM_ADMIN"})
        @DisplayName("AC-5 権限の無い利用者の isEnabled 反転は 403 COMMON_002 で行が変わらない")
        void AC5_権限なしの反転は403(String actor) throws Exception {
            Long teamId = teamAId;
            Long actorId;
            if ("FORMER_ADMIN".equals(actor)) {
                teamId = insertTeam("DG2247 非公開チーム", "MEMBERS_AND_ABOVE");
                actorId = insertUser("dg-2247-former-admin@example.com");
                MembershipTestHelper.insertUserRole(em, actorId, "ADMIN", teamId, null);
            } else {
                actorId = "MEMBER".equals(actor) ? memberAId
                        : "OUTSIDER".equals(actor) ? outsiderId : adminBId;
            }
            insertConfig(teamId, adminAId);
            flushAndClear();
            List<Object[]> before = configRows("TEAM", teamId);
            setAuthentication(actorId);
            Map<String, Object> body = configBody(teamId);
            body.put("isEnabled", false);

            mockMvc.perform(putConfig(body))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
            flushAndClear();

            assertThat(configRows("TEAM", teamId)).usingRecursiveComparison().isEqualTo(before);
        }

        @Test
        @DisplayName("AC-5 他組織の管理者は ORGANIZATION 設定を更新できない")
        void AC5_他組織の管理者は403() throws Exception {
            Long organizationId = 999_224_701L;
            Long ownAdmin = insertOrgAdmin("dg-2247-org-own@example.com", organizationId);
            Long otherAdmin = insertOrgAdmin("dg-2247-org-other@example.com", 999_224_702L);
            setAuthentication(ownAdmin);
            mockMvc.perform(putConfig(orgBody(organizationId, true))).andExpect(status().isCreated());
            flushAndClear();
            List<Object[]> before = configRows("ORGANIZATION", organizationId);

            setAuthentication(otherAdmin);
            mockMvc.perform(putConfig(orgBody(organizationId, false)))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
            flushAndClear();

            assertThat(configRows("ORGANIZATION", organizationId)).usingRecursiveComparison().isEqualTo(before);
        }

        @Test
        @DisplayName("AC-6 チームの DEPUTY_ADMIN は ON/OFF を保存・再取得できる")
        void AC6_副管理者は保存できる() throws Exception {
            Long deputy = insertUser("dg-2247-deputy@example.com");
            MembershipTestHelper.insertUserRole(em, deputy, "DEPUTY_ADMIN", teamAId, null);
            MembershipTestHelper.insertMembership(em, deputy, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
            em.flush();
            setAuthentication(deputy);

            for (boolean enabled : new boolean[] {false, true}) {
                Map<String, Object> body = configBody(teamAId);
                body.put("isEnabled", enabled);
                mockMvc.perform(putConfig(body)).andExpect(status().is2xxSuccessful());
                flushAndClear();
                assertThat(getConfig("TEAM", teamAId).path("isEnabled").asBoolean()).isEqualTo(enabled);
            }
        }

        @Test
        @DisplayName("AC-6 ORGANIZATION の管理者は ON/OFF を保存・再取得できる")
        void AC6_組織の管理者は保存できる() throws Exception {
            Long organizationId = 999_224_703L;
            setAuthentication(insertOrgAdmin("dg-2247-org-admin@example.com", organizationId));

            for (boolean enabled : new boolean[] {false, true}) {
                mockMvc.perform(putConfig(orgBody(organizationId, enabled))).andExpect(status().is2xxSuccessful());
                flushAndClear();
                assertThat(getConfig("ORGANIZATION", organizationId).path("isEnabled").asBoolean())
                        .isEqualTo(enabled);
            }
        }

        @Test
        @DisplayName("AC-7a isEnabled=false でも手動生成は成功し、生成レコードは当該設定を参照する")
        void AC7a_OFFでも手動生成できる() throws Exception {
            Long configId = insertConfig(teamAId, adminAId);
            setEnabled(configId, false);
            setAuthentication(adminAId);

            String content = mockMvc.perform(post("/api/v1/timeline-digest/generate")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(generateBody(teamAId))))
                    .andExpect(status().isCreated())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            flushAndClear();

            Number referenced = (Number) em.createNativeQuery(
                            "SELECT config_id FROM timeline_digests WHERE id = :id")
                    .setParameter("id", objectMapper.readTree(content).path("data").path("id").asLong())
                    .getSingleResult();
            assertThat(referenced.longValue()).isEqualTo(configId);
        }

        @Test
        @DisplayName("AC-7b findScheduledConfigs は isEnabled=false を対象外、true を対象にする")
        void AC7b_スケジュール対象はONのみ() {
            TimelineDigestConfigEntity enabled = scheduledConfig(teamAId, true);
            TimelineDigestConfigEntity disabled = scheduledConfig(teamBId, false);
            em.persist(enabled);
            em.persist(disabled);
            flushAndClear();

            List<Long> ids = configRepository.findScheduledConfigs(
                            ScheduleType.MANUAL, LocalDateTime.of(2026, 7, 1, 0, 0), LocalTime.of(9, 0))
                    .stream().map(TimelineDigestConfigEntity::getId).toList();

            assertThat(ids).contains(enabled.getId()).doesNotContain(disabled.getId());
        }

        private TimelineDigestConfigEntity scheduledConfig(Long teamId, boolean isEnabled) {
            return TimelineDigestConfigEntity.builder()
                    .scopeType(DigestScopeType.TEAM).scopeId(teamId)
                    .scheduleType(ScheduleType.DAILY).scheduleTime(LocalTime.of(9, 0))
                    .digestStyle(DigestStyle.SUMMARY)
                    .autoPublish(false).includeReactions(true).includePolls(true)
                    .includeDiffFromPrevious(false).minPostsThreshold(3).maxPostsPerDigest(100)
                    .timezone("Asia/Tokyo").contentMaxChars(500).language("ja")
                    .isEnabled(isEnabled).createdBy(adminAId)
                    .build();
        }

        /** 全項目を非既定値にした WEEKLY の設定。 */
        private Map<String, Object> fullBody(Long teamId) {
            Map<String, Object> body = configBody(teamId);
            body.put("scheduleType", "WEEKLY");
            body.put("scheduleTime", "21:15");
            body.put("scheduleDayOfWeek", 3);
            body.put("timezone", "America/New_York");
            body.put("digestStyle", "NARRATIVE");
            body.put("autoPublish", true);
            body.put("stylePresets", "{\"tone\":\"casual\"}");
            body.put("includeReactions", false);
            body.put("includePolls", false);
            body.put("includeDiffFromPrevious", true);
            body.put("minPostsThreshold", 7);
            body.put("maxPostsPerDigest", 42);
            body.put("contentMaxChars", 1234);
            body.put("language", "en");
            body.put("customPromptSuffix", "追記してください");
            body.put("autoTagIds", List.of(1, 2));
            return body;
        }

        private Map<String, Object> orgBody(Long organizationId, boolean isEnabled) {
            Map<String, Object> body = configBody(organizationId);
            body.put("scopeType", "ORGANIZATION");
            body.put("isEnabled", isEnabled);
            return body;
        }

        private Long insertOrgAdmin(String email, Long organizationId) {
            Long userId = insertUser(email);
            MembershipTestHelper.insertUserRole(em, userId, "ADMIN", null, organizationId);
            MembershipTestHelper.insertMembership(em, userId, ScopeType.ORGANIZATION, organizationId, RoleKind.MEMBER);
            em.flush();
            return userId;
        }

        private MockHttpServletRequestBuilder putConfig(Map<String, Object> body) throws Exception {
            return put(URL).contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(body));
        }

        private JsonNode getConfig(String scopeType, Long scopeId) throws Exception {
            String content = mockMvc.perform(get(URL)
                            .param("scopeType", scopeType)
                            .param("scopeId", scopeId.toString()))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            return objectMapper.readTree(content).path("data");
        }

        private void setEnabled(Long configId, boolean enabled) {
            em.createNativeQuery("UPDATE timeline_digest_configs SET is_enabled = :e WHERE id = :id")
                    .setParameter("e", enabled ? 1 : 0)
                    .setParameter("id", configId)
                    .executeUpdate();
            flushAndClear();
        }

        @SuppressWarnings("unchecked")
        private List<Object[]> configRows(String scopeType, Long scopeId) {
            return em.createNativeQuery(
                            "SELECT id, deleted_at, is_enabled, schedule_type, digest_style, timezone, updated_at "
                                    + "FROM timeline_digest_configs WHERE scope_type = :t AND scope_id = :id")
                    .setParameter("t", scopeType)
                    .setParameter("id", scopeId)
                    .getResultList();
        }

        private void flushAndClear() {
            em.flush();
            em.clear();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 非公開チームのロールだけの元管理者の書き込み（CMP-261229-0332）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("生成・設定変更は非公開チームのロールだけの元管理者を拒否する(CMP-261229-0332)")
    class RoleOnlyFormerAdminWrites {

        private static final List<Object> FORBIDDEN = List.of(403, "COMMON_002");

        private Long privateTeamId;
        private Long formerAdminId;

        @BeforeEach
        void setUpPrivateTeam() {
            privateTeamId = insertTeam("DG認可契約 非公開チーム", "MEMBERS_AND_ABOVE");
            formerAdminId = insertUser("dg-0332-former-admin@example.com");
            MembershipTestHelper.insertUserRole(em, formerAdminId, "ADMIN", privateTeamId, null);
            em.flush();
        }

        @Test
        @DisplayName("AC-1 generate は 403 COMMON_002 でダイジェスト行が作られない")
        void AC1_元管理者のgenerateは403で行が作られない() throws Exception {
            setAuthentication(formerAdminId);
            Map<String, Object> body = generateBody(privateTeamId);
            body.put("digestStyle", "SUMMARY");

            assertThat(statusAndCode(generate(body))).isEqualTo(FORBIDDEN);

            assertThat(countRows("timeline_digests", privateTeamId)).isZero();
        }

        @Test
        @DisplayName("AC-1 並行生成中・同一期間の生成済みがあっても業務エラーを返さず 403 COMMON_002")
        void AC1_元管理者のgenerateは並行生成や重複の有無を漏らさない() throws Exception {
            for (String existing : List.of("GENERATING", "GENERATED")) {
                Long digestId = insertDigest(privateTeamId, existing);
                em.createNativeQuery("UPDATE timeline_digests SET period_start = '2026-07-01 00:00:00', "
                                + "period_end = '2026-07-07 23:59:59' WHERE id = :id")
                        .setParameter("id", digestId)
                        .executeUpdate();
                setAuthentication(formerAdminId);

                assertThat(statusAndCode(generate(generateBody(privateTeamId)))).isEqualTo(FORBIDDEN);

                assertThat(countRows("timeline_digests", privateTeamId)).isEqualTo(1L);
                em.createNativeQuery("DELETE FROM timeline_digests WHERE id = :id")
                        .setParameter("id", digestId)
                        .executeUpdate();
            }
        }

        @Test
        @DisplayName("AC-2 PUT config は 403 COMMON_002 で設定行が作成されない")
        void AC2_元管理者の設定作成は403で行が作られない() throws Exception {
            setAuthentication(formerAdminId);

            assertThat(statusAndCode(putConfig(configBody(privateTeamId)))).isEqualTo(FORBIDDEN);

            em.flush();
            assertThat(countRows("timeline_digest_configs", privateTeamId)).isZero();
        }

        @Test
        @DisplayName("AC-2 PUT config は 403 COMMON_002 で既存の設定行が更新されない")
        void AC2_元管理者の設定更新は403で行が変わらない() throws Exception {
            insertConfig(privateTeamId, adminAId);
            List<Object> before = configRow(privateTeamId);
            setAuthentication(formerAdminId);
            Map<String, Object> body = configBody(privateTeamId);
            body.put("digestStyle", "TEMPLATE");
            body.put("timezone", "UTC");

            assertThat(statusAndCode(putConfig(body))).isEqualTo(FORBIDDEN);

            em.flush();
            em.clear();
            assertThat(configRow(privateTeamId)).isEqualTo(before);
        }

        @Test
        @DisplayName("AC-3 DELETE config は設定が無くても 403 COMMON_002（DIGEST_014 を返さない）")
        void AC3_元管理者の設定削除は設定が無くても403() throws Exception {
            setAuthentication(formerAdminId);

            assertThat(statusAndCode(deleteConfig("TEAM", privateTeamId))).isEqualTo(FORBIDDEN);
        }

        @Test
        @DisplayName("AC-3 DELETE config は設定が有っても 403 COMMON_002 で設定が残る")
        void AC3_元管理者の設定削除は403で設定が残る() throws Exception {
            insertConfig(privateTeamId, adminAId);
            List<Object> before = configRow(privateTeamId);
            setAuthentication(formerAdminId);

            assertThat(statusAndCode(deleteConfig("TEAM", privateTeamId))).isEqualTo(FORBIDDEN);

            em.flush();
            em.clear();
            assertThat(configRow(privateTeamId)).isEqualTo(before);
        }

        @Test
        @DisplayName("AC-4 3経路の応答は所属外ユーザーの同じ要求と同一（設定の有無の両方）")
        void AC4_元管理者の応答は所属外と同一() throws Exception {
            assertSameAsOutsider(formerAdminId);
            insertConfig(privateTeamId, adminAId);
            assertSameAsOutsider(formerAdminId);
        }

        @Test
        @DisplayName("AC-5 非公開チームの在籍ADMINは generate・PUT(201/200)・DELETE が成功する")
        void AC5_非公開チームの在籍ADMINは成功() throws Exception {
            MembershipTestHelper.insertMembership(em, formerAdminId, ScopeType.TEAM, privateTeamId, RoleKind.MEMBER);
            em.flush();

            assertAllWritesSucceed(formerAdminId, "TEAM", privateTeamId);
        }

        @Test
        @DisplayName("AC-6 公開チームのロールだけの管理者は従来どおり成功する")
        void AC6_公開チームのロールだけの管理者は成功() throws Exception {
            Long roleOnlyAdmin = insertUser("dg-0332-public-role-only@example.com");
            MembershipTestHelper.insertUserRole(em, roleOnlyAdmin, "ADMIN", teamAId, null);
            em.flush();

            assertAllWritesSucceed(roleOnlyAdmin, "TEAM", teamAId);
        }

        @Test
        @DisplayName("AC-7 ORGANIZATION スコープの管理者は従来どおり成功する")
        void AC7_組織の管理者は成功() throws Exception {
            Long organizationId = 999_332L;
            Long orgAdmin = insertUser("dg-0332-org-admin@example.com");
            MembershipTestHelper.insertUserRole(em, orgAdmin, "ADMIN", null, organizationId);
            em.flush();

            assertAllWritesSucceed(orgAdmin, "ORGANIZATION", organizationId);
        }

        @Test
        @DisplayName("AC-8 非公開チームのロールだけの DEPUTY_ADMIN も 3経路とも 403 COMMON_002")
        void AC8_元副管理者も拒否() throws Exception {
            Long formerDeputy = insertUser("dg-0332-former-deputy@example.com");
            MembershipTestHelper.insertUserRole(em, formerDeputy, "DEPUTY_ADMIN", privateTeamId, null);
            em.flush();

            assertAllWritesForbidden(formerDeputy);
        }

        @Test
        @DisplayName("AC-9 非公開チームで ADMIN ロールと SUPPORTER 在籍を持つ人は許可のまま")
        void AC9_ADMINロールとSUPPORTER在籍は許可() throws Exception {
            MembershipTestHelper.insertMembership(em, formerAdminId, ScopeType.TEAM, privateTeamId,
                    RoleKind.SUPPORTER);
            em.flush();

            assertAllWritesSucceed(formerAdminId, "TEAM", privateTeamId);
        }

        @Test
        @DisplayName("AC-10 ロールだけの元管理者は SYSTEM_ADMIN を兼ねていても 3経路とも 403 COMMON_002")
        void AC10_SYSTEM_ADMIN兼務でも拒否() throws Exception {
            MembershipTestHelper.insertUserRole(em, formerAdminId, "SYSTEM_ADMIN", null, null);
            em.flush();

            assertAllWritesForbidden(formerAdminId);
        }

        @Test
        @DisplayName("AC-11 不正入力の応答は元管理者と所属外ユーザーとで同一（generate・PUT は 400）")
        void AC11_不正入力の応答は所属外と同一() throws Exception {
            Map<String, Object> generate = generateBody(privateTeamId);
            generate.put("scopeType", "UNKNOWN");
            Map<String, Object> config = configBody(privateTeamId);
            config.put("scopeType", "UNKNOWN");

            setAuthentication(formerAdminId);
            List<Object> generateByFormer = errorResponse(generate(generate));
            List<Object> putByFormer = errorResponse(putConfig(config));
            setAuthentication(outsiderId);
            List<Object> generateByOutsider = errorResponse(generate(generate));
            List<Object> putByOutsider = errorResponse(putConfig(config));

            assertThat(generateByFormer.get(0)).isEqualTo(400);
            assertThat(putByFormer.get(0)).isEqualTo(400);
            assertThat(generateByFormer).isEqualTo(generateByOutsider);
            assertThat(putByFormer).isEqualTo(putByOutsider);

            // scopeId の欠落（@Valid）も同じ
            generate = generateBody(null);
            config = configBody(null);
            setAuthentication(formerAdminId);
            generateByFormer = errorResponse(generate(generate));
            putByFormer = errorResponse(putConfig(config));
            setAuthentication(outsiderId);
            assertThat(generateByFormer.get(0)).isEqualTo(400);
            assertThat(putByFormer.get(0)).isEqualTo(400);
            assertThat(errorResponse(generate(generate))).isEqualTo(generateByFormer);
            assertThat(errorResponse(putConfig(config))).isEqualTo(putByFormer);
        }

        private void assertAllWritesSucceed(Long actorId, String scopeType, Long scopeId) throws Exception {
            setAuthentication(actorId);
            Map<String, Object> generate = generateBody(scopeId);
            generate.put("scopeType", scopeType);
            Map<String, Object> config = configBody(scopeId);
            config.put("scopeType", scopeType);

            mockMvc.perform(generate(generate)).andExpect(status().isCreated());
            mockMvc.perform(putConfig(config)).andExpect(status().isCreated());
            mockMvc.perform(putConfig(config)).andExpect(status().isOk());
            mockMvc.perform(deleteConfig(scopeType, scopeId)).andExpect(status().isNoContent());
        }

        private void assertAllWritesForbidden(Long actorId) throws Exception {
            setAuthentication(actorId);
            assertThat(statusAndCode(generate(generateBody(privateTeamId)))).isEqualTo(FORBIDDEN);
            assertThat(statusAndCode(putConfig(configBody(privateTeamId)))).isEqualTo(FORBIDDEN);
            assertThat(statusAndCode(deleteConfig("TEAM", privateTeamId))).isEqualTo(FORBIDDEN);
        }

        private void assertSameAsOutsider(Long actorId) throws Exception {
            List<MockHttpServletRequestBuilder> first = writes();
            List<MockHttpServletRequestBuilder> second = writes();
            for (int i = 0; i < first.size(); i++) {
                setAuthentication(outsiderId);
                List<Object> outsider = errorResponse(first.get(i));
                setAuthentication(actorId);
                List<Object> former = errorResponse(second.get(i));

                assertThat(outsider.subList(0, 2)).isEqualTo(FORBIDDEN);
                assertThat(former).isEqualTo(outsider);
            }
        }

        private List<MockHttpServletRequestBuilder> writes() throws Exception {
            return List.of(
                    generate(generateBody(privateTeamId)),
                    putConfig(configBody(privateTeamId)),
                    deleteConfig("TEAM", privateTeamId));
        }

        private MockHttpServletRequestBuilder generate(Map<String, Object> body) throws Exception {
            return post("/api/v1/timeline-digest/generate")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(body));
        }

        private MockHttpServletRequestBuilder putConfig(Map<String, Object> body) throws Exception {
            return put("/api/v1/timeline-digest/config")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(body));
        }

        private MockHttpServletRequestBuilder deleteConfig(String scopeType, Long scopeId) {
            return delete("/api/v1/timeline-digest/config")
                    .param("scopeType", scopeType)
                    .param("scopeId", scopeId.toString());
        }

        /** [status, error.code, error.message]。 */
        private List<Object> errorResponse(MockHttpServletRequestBuilder request) throws Exception {
            MockHttpServletResponse response = mockMvc.perform(request).andReturn().getResponse();
            JsonNode error = objectMapper.readTree(response.getContentAsString(StandardCharsets.UTF_8)).path("error");
            return List.of(response.getStatus(), error.path("code").asText(), error.path("message").asText());
        }

        private List<Object> statusAndCode(MockHttpServletRequestBuilder request) throws Exception {
            MockHttpServletResponse response = mockMvc.perform(request).andReturn().getResponse();
            String content = response.getContentAsString(StandardCharsets.UTF_8);
            String code = content.isEmpty() ? "" : objectMapper.readTree(content).path("error").path("code").asText();
            return List.of(response.getStatus(), code);
        }

        private long countRows(String table, Long teamId) {
            return ((Number) em.createNativeQuery(
                            "SELECT COUNT(*) FROM " + table + " WHERE scope_type = 'TEAM' AND scope_id = :id")
                    .setParameter("id", teamId)
                    .getSingleResult()).longValue();
        }

        private List<Object> configRow(Long teamId) {
            Object[] row = (Object[]) em.createNativeQuery(
                            "SELECT digest_style, timezone, is_enabled, deleted_at, updated_at "
                                    + "FROM timeline_digest_configs WHERE scope_type = 'TEAM' AND scope_id = :id")
                    .setParameter("id", teamId)
                    .getSingleResult();
            return java.util.Arrays.asList(row);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private void setAuthentication(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    /** 生成リクエスト body（TEMPLATE スタイル・過去7日間）。 */
    private Map<String, Object> generateBody(Long scopeId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scopeType", "TEAM");
        body.put("scopeId", scopeId);
        body.put("periodStart", "2026-07-01T00:00:00");
        body.put("periodEnd", "2026-07-07T23:59:59");
        body.put("digestStyle", "TEMPLATE");
        return body;
    }

    /** 設定作成リクエスト body（MANUAL・必須項目のみ。省略可フィールドは明示 null を避けて省略）。 */
    private Map<String, Object> configBody(Long scopeId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scopeType", "TEAM");
        body.put("scopeId", scopeId);
        body.put("scheduleType", "MANUAL");
        body.put("digestStyle", "SUMMARY");
        body.put("timezone", "Asia/Tokyo");
        return body;
    }

    /** roles を name で引く idempotent seed（グローバル参照テーブルのため deleteAll しない）。 */
    private void insertRoleIfAbsent(String name, String displayName, int priority) {
        Number count = (Number) em.createNativeQuery("SELECT COUNT(*) FROM roles WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult();
        if (count.longValue() > 0) {
            return;
        }
        em.createNativeQuery(
                        "INSERT INTO roles (name, display_name, priority, is_system, created_at, updated_at) "
                                + "VALUES (:name, :dn, :priority, 0, NOW(), NOW())")
                .setParameter("name", name)
                .setParameter("dn", displayName)
                .setParameter("priority", priority)
                .executeUpdate();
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
                                + "VALUES (:email, :emailLookup, 'DG契約', 'テスト', 'DG契約テスト', 'ACTIVE', "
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

    private Long insertTeam(String name) {
        return insertTeam(name, "PUBLIC");
    }

    private Long insertTeam(String name, String visibility) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, :visibility, 1, 0, 0, "
                                + "CONCAT('dg-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .setParameter("visibility", visibility)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

    /**
     * timeline_digests へ TEAM スコープのダイジェストを 1 行 INSERT する。
     * NOT NULL 列（scope_type/scope_id/period_start/period_end/digest_style/status/created_at）を
     * すべて明示する（@Builder.Default は DDL デフォルトを生成しないため省略不可）。
     */
    private Long insertDigest(Long teamId, String status) {
        return insertDigest("TEAM", teamId, status);
    }

    private Long insertDigest(String scopeType, Long scopeId, String status) {
        em.createNativeQuery(
                        "INSERT INTO timeline_digests (scope_type, scope_id, period_start, period_end, "
                                + "digest_style, status, generated_title, generated_body, generated_excerpt, "
                                + "triggered_by, created_at) "
                                + "VALUES (:scopeType, :sid, '2026-06-01 00:00:00', '2026-06-07 23:59:59', "
                                + "'TEMPLATE', :status, 'テストダイジェスト', '本文', '抜粋', "
                                + ":triggeredBy, NOW())")
                .setParameter("scopeType", scopeType)
                .setParameter("sid", scopeId)
                .setParameter("status", status)
                .setParameter("triggeredBy", adminAId)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT MAX(id) FROM timeline_digests").getSingleResult()).longValue();
    }

    /**
     * timeline_digest_configs へ TEAM スコープの自動生成設定を 1 行 INSERT する。
     * entity（TimelineDigestConfigEntity）の NOT NULL 列をすべて明示する。
     */
    private Long insertConfig(Long teamId, Long createdBy) {
        em.createNativeQuery(
                        "INSERT INTO timeline_digest_configs (scope_type, scope_id, schedule_type, "
                                + "digest_style, auto_publish, include_reactions, include_polls, "
                                + "include_diff_from_previous, min_posts_threshold, max_posts_per_digest, "
                                + "timezone, content_max_chars, language, is_enabled, created_by, "
                                + "created_at, updated_at) "
                                + "VALUES ('TEAM', :sid, 'MANUAL', "
                                + "'SUMMARY', 0, 1, 1, "
                                + "0, 3, 100, "
                                + "'Asia/Tokyo', 500, 'ja', 1, :createdBy, "
                                + "NOW(), NOW())")
                .setParameter("sid", teamId)
                .setParameter("createdBy", createdBy)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT MAX(id) FROM timeline_digest_configs").getSingleResult()).longValue();
    }
}
