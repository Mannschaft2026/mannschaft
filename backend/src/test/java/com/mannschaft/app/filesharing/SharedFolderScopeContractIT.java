package com.mannschaft.app.filesharing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.filesharing.entity.SharedFolderEntity;
import com.mannschaft.app.filesharing.repository.SharedFolderRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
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
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 認可根治戦役 Wave7 — filesharing ドメイン（共有フォルダ {@code SharedFolderService} 系）認可契約テスト。
 *
 * <p><b>検証範囲:</b> {@code SharedFolderService} が {@code AccessControlService} を用いて
 * TEAM / ORGANIZATION / PERSONAL の各スコープで per-scope 認可（メンバー / 管理者）を
 * 実効的に強制していることを、ルート一覧・子一覧・詳細・作成・更新・削除の全経路で検証する。</p>
 *
 * <p>是正の手本は同一ドメインで既に根治済みのファイル側
 * （{@code SharedFileService#listFiles} → {@code SharedFolderQueryService#authorizeFolderViewById}）。</p>
 *
 * <p><b>象限</b>: 非メンバー（outsider）/ 別 scope ADMIN（BOLA）/ 非 ADMIN メンバー / 正当 ADMIN、
 * および <b>TEAM と ORGANIZATION の両系統</b>を網羅する。加えて
 * {@code parentId} による<b>接ぎ木</b>（他スコープ配下へのぶら下げ）が封鎖されていることを検証する。</p>
 *
 * <p><b>応答の区別（CMP-261222-1959）</b>: フォルダ ID 起点の経路（詳細・子一覧・更新・削除）で中身を見られない者
 * （非メンバー・別 scope の ADMIN）は、不在フォルダと同一の 404 {@code FILE_SHARING_001}。中身を見られるが権限の無い
 * 非 ADMIN メンバーの管理操作は 403 {@code COMMON_002} のまま。スコープ ID 起点（一覧・作成）は 403 のまま
 * （チーム ID の実在は機密でない）。</p>
 *
 * <p>金型: {@code EquipmentScopeContractIT}。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("filesharing ドメイン（共有フォルダ）認可契約テスト")
class SharedFolderScopeContractIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private SharedFolderRepository folderRepository;

    @PersistenceContext
    private EntityManager em;

    @Autowired private PlatformTransactionManager transactionManager;
    private final List<CommittedScope> committedScopes = new java.util.ArrayList<>();

    private Long teamAId;
    private Long teamBId;
    private Long orgAId;
    private Long orgBId;

    private Long adminTeamAId;   // TEAM A の ADMIN（正当）
    private Long adminTeamBId;   // TEAM B の ADMIN（別 scope の越境攻撃者）
    private Long memberTeamAId;  // TEAM A の非 ADMIN メンバー
    private Long adminOrgAId;    // ORG A の ADMIN（正当）
    private Long adminOrgBId;    // ORG B の ADMIN（別 scope の越境攻撃者）
    private Long memberOrgAId;   // ORG A の非 ADMIN メンバー
    private Long ownerId;        // 個人フォルダの所有者
    private Long outsiderId;     // どこにも所属しない非メンバー

    private Long folderTeamAId;
    private Long folderTeamBId;
    private Long folderOrgAId;
    private Long folderPersonalId;

    @BeforeEach
    void setUp() {
        teamAId = insertTeam("W7FS チームA");
        teamBId = insertTeam("W7FS チームB");
        orgAId = insertOrganization("W7FS 組織A");
        orgBId = insertOrganization("W7FS 組織B");

        adminTeamAId = insertUser("w7fs-admin-team-a@example.com");
        adminTeamBId = insertUser("w7fs-admin-team-b@example.com");
        memberTeamAId = insertUser("w7fs-member-team-a@example.com");
        adminOrgAId = insertUser("w7fs-admin-org-a@example.com");
        adminOrgBId = insertUser("w7fs-admin-org-b@example.com");
        memberOrgAId = insertUser("w7fs-member-org-a@example.com");
        ownerId = insertUser("w7fs-owner@example.com");
        outsiderId = insertUser("w7fs-outsider@example.com");

        // checkAdminOrAbove（user_roles）と checkMembership（memberships）は別系統のため
        // ADMIN ユーザーにも memberships 行を張る。
        MembershipTestHelper.insertMembership(em, adminTeamAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminTeamAId, "ADMIN", teamAId, null);
        MembershipTestHelper.insertMembership(em, adminTeamBId, ScopeType.TEAM, teamBId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminTeamBId, "ADMIN", teamBId, null);
        MembershipTestHelper.insertMembership(em, memberTeamAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);

        MembershipTestHelper.insertMembership(em, adminOrgAId, ScopeType.ORGANIZATION, orgAId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminOrgAId, "ADMIN", null, orgAId);
        MembershipTestHelper.insertMembership(em, adminOrgBId, ScopeType.ORGANIZATION, orgBId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminOrgBId, "ADMIN", null, orgBId);
        MembershipTestHelper.insertMembership(em, memberOrgAId, ScopeType.ORGANIZATION, orgAId, RoleKind.MEMBER);
        // ownerId / outsiderId はどこにも所属させない。

        folderTeamAId = folderRepository.save(SharedFolderEntity.builder()
                .scopeType(FileScopeType.TEAM).teamId(teamAId)
                .name("W7FS チームAの資料").description("説明").createdBy(adminTeamAId)
                .build()).getId();
        folderTeamBId = folderRepository.save(SharedFolderEntity.builder()
                .scopeType(FileScopeType.TEAM).teamId(teamBId)
                .name("W7FS チームBの資料").createdBy(adminTeamBId)
                .build()).getId();
        folderOrgAId = folderRepository.save(SharedFolderEntity.builder()
                .scopeType(FileScopeType.ORGANIZATION).organizationId(orgAId)
                .name("W7FS 組織Aの資料").createdBy(adminOrgAId)
                .build()).getId();
        folderPersonalId = folderRepository.save(SharedFolderEntity.builder()
                .scopeType(FileScopeType.PERSONAL).userId(ownerId)
                .name("W7FS 個人フォルダ").createdBy(ownerId)
                .build()).getId();

        em.flush();
        em.clear();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 1. GET /teams/{teamId}/folders（ルート一覧の認可契約）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("1. GET /teams/{teamId}/folders（チームルート一覧）")
    class ListTeamRootFolders {

        @Test
        @DisplayName("非メンバーは403")
        void 非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/folders", teamAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMIN（teamBのADMIN）は403（BOLA）")
        void 別scopeADMINは403() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/folders", teamAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("非ADMINメンバーは200（閲覧はメンバー粒度）")
        void 非ADMINメンバーは200() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/folders", teamAId))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("正当ADMINは200（機能非回帰）")
        void 正当ADMINは200() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/folders", teamAId))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 2. POST /teams/{teamId}/folders（作成・接ぎ木封鎖）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("2. POST /teams/{teamId}/folders（チームフォルダ作成）")
    class CreateTeamFolder {

        @Test
        @DisplayName("非メンバーは403")
        void 非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/folders", teamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createBody("TEAM", null, "侵入フォルダ"))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMINは403（BOLA）")
        void 別scopeADMINは403() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/folders", teamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createBody("TEAM", null, "越境フォルダ"))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当メンバーは201（機能非回帰）")
        void 正当メンバーは201() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/folders", teamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createBody("TEAM", null, "新規フォルダ"))))
                    .andExpect(status().isCreated());
        }

        @Test
        @DisplayName("★接ぎ木封鎖★ 他チームのfolderIdをparentIdに指定すると404")
        void 他チーム配下への接ぎ木は404() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/folders", teamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    createBody("TEAM", folderTeamBId, "接ぎ木フォルダ"))))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("自チームのfolderIdをparentIdに指定すれば201（正常な階層作成）")
        void 自チーム配下への作成は201() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/folders", teamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    createBody("TEAM", folderTeamAId, "子フォルダ"))))
                    .andExpect(status().isCreated());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 3. GET /teams/{teamId}/folders/{folderId}・/children（詳細・子一覧: 実体由来 scope）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("3. GET /teams/{teamId}/folders/{folderId}（詳細・子一覧）")
    class GetTeamFolder {

        @Test
        @DisplayName("非メンバーは詳細404 FILE_SHARING_001（不在と同一。CMP-261222-1959）")
        void 非メンバーは詳細404() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/folders/{folderId}", teamAId, folderTeamAId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("FILE_SHARING_001"))
                    .andExpect(jsonPath("$.error.message").value("フォルダが見つかりません"));
        }

        @Test
        @DisplayName("★BOLA★ teamBのADMINが自チームURLに他チームfolderIdを混ぜても404 FILE_SHARING_001（実体由来scope・不在と同一。CMP-261222-1959）")
        void パスのteamIdを詐称しても404() throws Exception {
            setAuth(adminTeamBId);
            // パスは自分が ADMIN の teamB。folderId だけ teamA のものを混ぜる。
            mockMvc.perform(get("/api/v1/teams/{teamId}/folders/{folderId}", teamBId, folderTeamAId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("FILE_SHARING_001"))
                    .andExpect(jsonPath("$.error.message").value("フォルダが見つかりません"));
        }

        @Test
        @DisplayName("非ADMINメンバーは詳細200")
        void 非ADMINメンバーは詳細200() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/folders/{folderId}", teamAId, folderTeamAId))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("非メンバーは子フォルダ一覧404 FILE_SHARING_001（不在と同一。CMP-261222-1959）")
        void 非メンバーは子一覧404() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/folders/{folderId}/children", teamAId, folderTeamAId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("FILE_SHARING_001"))
                    .andExpect(jsonPath("$.error.message").value("フォルダが見つかりません"));
        }

        @Test
        @DisplayName("非ADMINメンバーは子フォルダ一覧200")
        void 非ADMINメンバーは子一覧200() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/folders/{folderId}/children", teamAId, folderTeamAId))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("他人の個人フォルダは404（存在秘匿）")
        void 他人の個人フォルダは404() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/folders/{folderId}", teamAId, folderPersonalId))
                    .andExpect(status().isNotFound());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 4. PATCH/DELETE /teams/{teamId}/folders/{folderId}（管理操作: ADMIN 粒度）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("4. PATCH/DELETE /teams/{teamId}/folders/{folderId}")
    class UpdateDeleteTeamFolder {

        @Test
        @DisplayName("非ADMINメンバーは更新403 COMMON_002（可視性設定の書換は管理者限定。在籍者の権限不足は 403 のまま）")
        void 非ADMINメンバーは更新403() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(patch("/api/v1/teams/{teamId}/folders/{folderId}", teamAId, folderTeamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(updateBody("更新後"))))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("別scope ADMINは更新404 FILE_SHARING_001（BOLA・不在と同一。CMP-261222-1959）")
        void 別scopeADMINは更新404() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(patch("/api/v1/teams/{teamId}/folders/{folderId}", teamAId, folderTeamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(updateBody("乗っ取り更新"))))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("FILE_SHARING_001"))
                    .andExpect(jsonPath("$.error.message").value("フォルダが見つかりません"));
        }

        @Test
        @DisplayName("正当ADMINは更新200（機能非回帰）")
        void 正当ADMINは更新200() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(patch("/api/v1/teams/{teamId}/folders/{folderId}", teamAId, folderTeamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(updateBody("更新後"))))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("★接ぎ木封鎖★ 他チーム配下へのparentId移動は404")
        void 他チーム配下への移動は404() throws Exception {
            setAuth(adminTeamAId);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("parentId", folderTeamBId);
            mockMvc.perform(patch("/api/v1/teams/{teamId}/folders/{folderId}", teamAId, folderTeamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body)))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("非ADMINメンバーは削除403 COMMON_002（在籍者の権限不足は 403 のまま）")
        void 非ADMINメンバーは削除403() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(delete("/api/v1/teams/{teamId}/folders/{folderId}", teamAId, folderTeamAId))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("別scope ADMINは削除404 FILE_SHARING_001（BOLA・不在と同一。CMP-261222-1959）")
        void 別scopeADMINは削除404() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(delete("/api/v1/teams/{teamId}/folders/{folderId}", teamAId, folderTeamAId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("FILE_SHARING_001"))
                    .andExpect(jsonPath("$.error.message").value("フォルダが見つかりません"));
        }

        @Test
        @DisplayName("正当ADMINは削除204（機能非回帰）")
        void 正当ADMINは削除204() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(delete("/api/v1/teams/{teamId}/folders/{folderId}", teamAId, folderTeamAId))
                    .andExpect(status().isNoContent());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 5. 組織スコープ（/organizations/{organizationId}/folders）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("5. 組織スコープ /organizations/{organizationId}/folders")
    class OrganizationScope {

        @Test
        @DisplayName("非メンバーは一覧403")
        void 非メンバーは一覧403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get("/api/v1/organizations/{orgId}/folders", orgAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMIN（orgBのADMIN）は一覧403（BOLA）")
        void 別scopeADMINは一覧403() throws Exception {
            setAuth(adminOrgBId);
            mockMvc.perform(get("/api/v1/organizations/{orgId}/folders", orgAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("チームADMINは組織一覧403（スコープ系統違いのBOLA）")
        void 別系統ADMINは一覧403() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(get("/api/v1/organizations/{orgId}/folders", orgAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("非ADMINメンバーは一覧200")
        void 非ADMINメンバーは一覧200() throws Exception {
            setAuth(memberOrgAId);
            mockMvc.perform(get("/api/v1/organizations/{orgId}/folders", orgAId))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("正当ADMINは一覧200（機能非回帰）")
        void 正当ADMINは一覧200() throws Exception {
            setAuth(adminOrgAId);
            mockMvc.perform(get("/api/v1/organizations/{orgId}/folders", orgAId))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("非メンバーは作成403")
        void 非メンバーは作成403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(post("/api/v1/organizations/{orgId}/folders", orgAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    createBody("ORGANIZATION", null, "侵入組織フォルダ"))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMINは作成403（BOLA）")
        void 別scopeADMINは作成403() throws Exception {
            setAuth(adminOrgBId);
            mockMvc.perform(post("/api/v1/organizations/{orgId}/folders", orgAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    createBody("ORGANIZATION", null, "越境組織フォルダ"))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当メンバーは作成201（機能非回帰）")
        void 正当メンバーは作成201() throws Exception {
            setAuth(memberOrgAId);
            mockMvc.perform(post("/api/v1/organizations/{orgId}/folders", orgAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    createBody("ORGANIZATION", null, "新規組織フォルダ"))))
                    .andExpect(status().isCreated());
        }

        @Test
        @DisplayName("★接ぎ木封鎖★ チームのfolderIdをparentIdに指定すると404")
        void チーム配下への接ぎ木は404() throws Exception {
            setAuth(adminOrgAId);
            mockMvc.perform(post("/api/v1/organizations/{orgId}/folders", orgAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    createBody("ORGANIZATION", folderTeamAId, "接ぎ木組織フォルダ"))))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("自組織のfolderIdをparentIdに指定すれば201")
        void 自組織配下への作成は201() throws Exception {
            setAuth(adminOrgAId);
            mockMvc.perform(post("/api/v1/organizations/{orgId}/folders", orgAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    createBody("ORGANIZATION", folderOrgAId, "組織子フォルダ"))))
                    .andExpect(status().isCreated());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 6. 個人スコープ（/me/folders）— parentId 接ぎ木の封鎖
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("6. 個人スコープ /me/folders")
    class PersonalScope {

        @Test
        @DisplayName("★接ぎ木封鎖★ 他チームのfolderIdをparentIdに指定すると404")
        void チーム配下への個人フォルダ接ぎ木は404() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(post("/api/v1/me/folders")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    createBody("PERSONAL", folderTeamAId, "接ぎ木個人フォルダ"))))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("★接ぎ木封鎖★ 他人の個人フォルダをparentIdに指定すると404")
        void 他人の個人フォルダ配下への接ぎ木は404() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(post("/api/v1/me/folders")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    createBody("PERSONAL", folderPersonalId, "他人配下フォルダ"))))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("自分の個人フォルダ配下なら201（機能非回帰）")
        void 自分の個人フォルダ配下は201() throws Exception {
            setAuth(ownerId);
            mockMvc.perform(post("/api/v1/me/folders")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    createBody("PERSONAL", folderPersonalId, "個人子フォルダ"))))
                    .andExpect(status().isCreated());
        }

        @Test
        @DisplayName("ルート直下の個人フォルダ作成は201（機能非回帰）")
        void ルート直下の個人フォルダ作成は201() throws Exception {
            setAuth(ownerId);
            mockMvc.perform(post("/api/v1/me/folders")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    createBody("PERSONAL", null, "個人ルートフォルダ"))))
                    .andExpect(status().isCreated());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 7. CMP-261224-1829 ルート直下の同名判定（試練）
    // ═════════════════════════════════════════════════════════════════════

    /**
     * CMP-261224-1829 ルート直下（parent_id なし）のフォルダ名の重複判定を、作成先のスコープの中に限る受け入れテスト（試練）。
     *
     * <p><b>red の根拠（origin/main）</b>: {@code SharedFolderService#validateFolderNameUnique} と
     * {@code SharedFolderQueryService#validateFolderNameUnique}（写し）は {@code existsByParentIdAndName(null, name)} を呼び、
     * Spring Data が {@code parent_id IS NULL AND name = ?} にするため、全チーム・全組織・全個人・全大会のルートを横断する。
     * 別スコープの同名で 409 になり（AC-1・3・4・22）、部外者が個人フォルダの作成で他スコープのルート名の実在を確かめられる
     * （AC-5）。照会の WHERE にスコープ列が無い（AC-12・20）。</p>
     *
     * <p>人物: 非公開サッカー部＝チーム A（部長＝adminTeamA、鈴木さん＝memberTeamA〔ファイル管理権限なし〕）、
     * 野球部＝チーム B（部長＝adminTeamB）、部外者の佐藤さん＝outsider、組織 A・B の ADMIN、個人フォルダの持ち主＝owner。
     * 名前は他 IT が commit した行と衝突させないよう、テストごとの接尾辞を付ける。</p>
     */
    @Nested
    @DisplayName("7. CMP-261224-1829 ルート直下の同名判定はスコープ内に限る")
    class RootNameScope {

        private static final String DUP_CODE = "FILE_SHARING_013";
        private static final String DUP_MESSAGE = "同名のフォルダが既に存在します";

        /** テストごとの名前の接尾辞。 */
        private String s;

        @BeforeEach
        void サッカー部を非公開にする() {
            s = UUID.randomUUID().toString().substring(0, 8);
            em.createNativeQuery("UPDATE teams SET visibility = 'MEMBERS_AND_ABOVE' WHERE id = :id")
                    .setParameter("id", teamAId)
                    .executeUpdate();
            em.flush();
            em.clear();
        }

        private String n(String label) {
            return "1829 " + label + " " + s;
        }

        // ── AC-1 TEAM・別スコープ（red） ───────────────────────────────

        @Test
        @DisplayName("AC-1 P1: 非公開サッカー部にルート「合宿資料」があっても、野球部の部長は野球部に同名を作れる（201・1 行増える）")
        void ac1_P1_別チームの同名ルートは201() throws Exception {
            String name = n("合宿資料 P1");
            seedRoot(FileScopeType.TEAM, teamAId, name, adminTeamAId);
            assertThat(countRoots("TEAM", "team_id", teamBId, name)).isZero();

            MvcResult r = postTeam(adminTeamBId, teamBId, createBody("TEAM", null, name));

            assertCreated(r, name);
            assertThat(countRoots("TEAM", "team_id", teamBId, name)).isEqualTo(1);
        }

        @Test
        @DisplayName("AC-1 P4: POST /files/folders（TEAM）でも、非公開サッカー部の同名ルートは野球部の作成を妨げない（201・1 行増える）")
        void ac1_P4_別チームの同名ルートは201() throws Exception {
            String name = n("合宿資料 P4");
            seedRoot(FileScopeType.TEAM, teamAId, name, adminTeamAId);
            assertThat(countRoots("TEAM", "team_id", teamBId, name)).isZero();

            MvcResult r = postFiles(adminTeamBId, filesBody("TEAM", teamBId.toString(), null, name));

            assertCreated(r, name);
            assertThat(countRoots("TEAM", "team_id", teamBId, name)).isEqualTo(1);
        }

        // ── AC-2 TEAM・同スコープ（green 固定） ────────────────────────

        @Test
        @DisplayName("AC-2 P1・P4: サッカー部で部長・鈴木さんが既存ルートと同名（英字の大小だけ違う名前も）を作ると 409 FILE_SHARING_013")
        void ac2_同じチームの同名ルートは409() throws Exception {
            String name = n("Gasshuku");
            seedRoot(FileScopeType.TEAM, teamAId, name, adminTeamAId);
            String upper = name.toUpperCase(Locale.ROOT);

            for (Long actor : List.of(adminTeamAId, memberTeamAId)) {
                assertDuplicate(postTeam(actor, teamAId, createBody("TEAM", null, name)));
                assertDuplicate(postTeam(actor, teamAId, createBody("TEAM", null, upper)));
                assertDuplicate(postFiles(actor, filesBody("TEAM", teamAId.toString(), null, name)));
                assertDuplicate(postFiles(actor, filesBody("TEAM", teamAId.toString(), null, upper)));
            }
        }

        // ── AC-3 ORGANIZATION ──────────────────────────────────────────

        @Test
        @DisplayName("AC-3 P2・P4: 組織 A に「総会」があっても、組織 B の「総会」は 201（red）")
        void ac3_別組織の同名ルートは201() throws Exception {
            String p2 = n("総会 P2");
            String p4 = n("総会 P4");
            seedRoot(FileScopeType.ORGANIZATION, orgAId, p2, adminOrgAId);
            seedRoot(FileScopeType.ORGANIZATION, orgAId, p4, adminOrgAId);

            assertCreated(postOrg(adminOrgBId, orgBId, createBody("ORGANIZATION", null, p2)), p2);
            assertCreated(postFiles(adminOrgBId, filesBody("ORGANIZATION", orgBId.toString(), null, p4)), p4);
            assertThat(countRoots("ORGANIZATION", "organization_id", orgBId, p2)).isEqualTo(1);
            assertThat(countRoots("ORGANIZATION", "organization_id", orgBId, p4)).isEqualTo(1);
        }

        @Test
        @DisplayName("AC-3 P2・P4: 組織 A の「総会」と同名を組織 A に作ると 409（green 固定）")
        void ac3_同じ組織の同名ルートは409() throws Exception {
            String name = n("総会");
            seedRoot(FileScopeType.ORGANIZATION, orgAId, name, adminOrgAId);

            assertDuplicate(postOrg(adminOrgAId, orgAId, createBody("ORGANIZATION", null, name)));
            assertDuplicate(postFiles(adminOrgAId, filesBody("ORGANIZATION", orgAId.toString(), null, name)));
        }

        @Test
        @DisplayName("AC-3: 同じ数値 ID のチームと組織で、同名のルートは互いに妨げない（ID は採番任せにせず明示。red）")
        void ac3_数値IDが同じチームと組織の同名ルートは互いに妨げない() throws Exception {
            long sameId = commitScopesWithSameId();
            Long teamAdmin = insertUser("1829-same-id-team-" + s + "@example.com");
            Long orgAdmin = insertUser("1829-same-id-org-" + s + "@example.com");
            MembershipTestHelper.insertMembership(em, teamAdmin, ScopeType.TEAM, sameId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, teamAdmin, "ADMIN", sameId, null);
            MembershipTestHelper.insertMembership(em, orgAdmin, ScopeType.ORGANIZATION, sameId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, orgAdmin, "ADMIN", null, sameId);
            String teamFirst = n("同一ID チームが先");
            String orgFirst = n("同一ID 組織が先");
            seedRoot(FileScopeType.TEAM, sameId, teamFirst, teamAdmin);
            seedRoot(FileScopeType.ORGANIZATION, sameId, orgFirst, orgAdmin);

            assertCreated(postOrg(orgAdmin, sameId, createBody("ORGANIZATION", null, teamFirst)), teamFirst);
            assertCreated(postTeam(teamAdmin, sameId, createBody("TEAM", null, orgFirst)), orgFirst);
        }

        // ── AC-4 PERSONAL ──────────────────────────────────────────────

        @Test
        @DisplayName("AC-4 P3・P4: 佐藤さんは非公開サッカー部のルートと同名の個人フォルダを作れる。鈴木さんの個人フォルダも同名で 201（red）")
        void ac4_他スコープと同名の個人フォルダは201() throws Exception {
            String p3 = n("合宿資料 個人 P3");
            String p4 = n("合宿資料 個人 P4");
            seedRoot(FileScopeType.TEAM, teamAId, p3, adminTeamAId);
            seedRoot(FileScopeType.TEAM, teamAId, p4, adminTeamAId);

            assertCreated(postMe(outsiderId, createBody("PERSONAL", null, p3)), p3);
            assertCreated(postFiles(outsiderId, filesBody("PERSONAL", outsiderId.toString(), null, p4)), p4);
            // 鈴木さん（サッカー部員）の個人フォルダも、チームのルートと同名で作れる。
            assertCreated(postMe(memberTeamAId, createBody("PERSONAL", null, p3)), p3);
            assertCreated(postFiles(memberTeamAId, filesBody("PERSONAL", memberTeamAId.toString(), null, p4)), p4);
        }

        @Test
        @DisplayName("AC-4 P3・P4: 自分の個人フォルダと同名を 2 回目に作ると 409（green 固定）")
        void ac4_自分の個人フォルダの同名は409() throws Exception {
            String name = n("個人の同名");
            seedRoot(FileScopeType.PERSONAL, outsiderId, name, outsiderId);

            assertDuplicate(postMe(outsiderId, createBody("PERSONAL", null, name)));
            assertDuplicate(postFiles(outsiderId, filesBody("PERSONAL", outsiderId.toString(), null, name)));
        }

        // ── AC-5 存在オラクルの解消（red） ─────────────────────────────

        @Test
        @DisplayName("AC-5 P3: 佐藤さんの個人フォルダ作成は、同名のルートが非公開チーム・他組織・他人の個人・大会にあっても無くても同じ 201・同じ本文")
        void ac5_P3_他スコープの同名の有無で応答が変わらない() throws Exception {
            String present = n("オラクル P3 有");
            String absent = n("オラクル P3 無");
            seedNameInEveryOtherScope(present);

            MvcResult withName = postMe(outsiderId, createBody("PERSONAL", null, present));
            MvcResult withoutName = postMe(outsiderId, createBody("PERSONAL", null, absent));

            assertSameCreation(withName, present, withoutName, absent);
        }

        @Test
        @DisplayName("AC-5 P4: POST /files/folders（PERSONAL）でも、他スコープの同名の有無で同じ 201・同じ本文")
        void ac5_P4_他スコープの同名の有無で応答が変わらない() throws Exception {
            String present = n("オラクル P4 有");
            String absent = n("オラクル P4 無");
            seedNameInEveryOtherScope(present);

            MvcResult withName = postFiles(outsiderId, filesBody("PERSONAL", outsiderId.toString(), null, present));
            MvcResult withoutName = postFiles(outsiderId, filesBody("PERSONAL", outsiderId.toString(), null, absent));

            assertSameCreation(withName, present, withoutName, absent);
        }

        // ── AC-8a 配下の重複判定は不変（green 固定） ───────────────────

        @Test
        @DisplayName("AC-8a P1〜P4: 同じ親に同名の子は 409、別の親なら 201（TEAM・ORG・PERSONAL）")
        void ac8a_配下は同じ親の中だけで判定() throws Exception {
            String child = n("配下の同名");
            Long otherTeamParent = seedRoot(FileScopeType.TEAM, teamAId, n("チームの別の親"), adminTeamAId);
            seedChild(FileScopeType.TEAM, teamAId, folderTeamAId, child, adminTeamAId);
            assertDuplicate(postTeam(adminTeamAId, teamAId, createBody("TEAM", folderTeamAId, child)));
            assertDuplicate(postFiles(adminTeamAId, filesBody("TEAM", teamAId.toString(), folderTeamAId, child)));
            assertCreated(postTeam(adminTeamAId, teamAId, createBody("TEAM", otherTeamParent, child)), child);

            Long otherOrgParent = seedRoot(FileScopeType.ORGANIZATION, orgAId, n("組織の別の親"), adminOrgAId);
            seedChild(FileScopeType.ORGANIZATION, orgAId, folderOrgAId, child, adminOrgAId);
            assertDuplicate(postOrg(adminOrgAId, orgAId, createBody("ORGANIZATION", folderOrgAId, child)));
            assertCreated(postFiles(adminOrgAId,
                    filesBody("ORGANIZATION", orgAId.toString(), otherOrgParent, child)), child);

            Long otherPersonalParent = seedRoot(FileScopeType.PERSONAL, ownerId, n("個人の別の親"), ownerId);
            seedChild(FileScopeType.PERSONAL, ownerId, folderPersonalId, child, ownerId);
            assertDuplicate(postMe(ownerId, createBody("PERSONAL", folderPersonalId, child)));
            assertDuplicate(postFiles(ownerId,
                    filesBody("PERSONAL", ownerId.toString(), folderPersonalId, child)));
            assertCreated(postMe(ownerId, createBody("PERSONAL", otherPersonalParent, child)), child);
        }

        // ── AC-8b 他スコープ・不在・論理削除済みの親は 404 で同じ（green 固定） ──

        @Test
        @DisplayName("AC-8b P1〜P4: 他スコープの親は、その下に同名があっても無くても、不在・論理削除済みの親と同じ 404 FILE_SHARING_001")
        void ac8b_他スコープの親は同名の有無によらず404() throws Exception {
            String child = n("他スコープの子");
            seedChild(FileScopeType.TEAM, teamBId, folderTeamBId, child, adminTeamBId);
            Long deletedParent = seedRoot(FileScopeType.TEAM, teamAId, n("削除済みの親"), adminTeamAId);
            softDelete(deletedParent);
            long absentParent = Long.MAX_VALUE - 1829;
            String other = n("他スコープの子 無");

            // P1: サッカー部の部長が野球部のフォルダを親に指定
            List<MvcResult> p1 = List.of(
                    postTeam(adminTeamAId, teamAId, createBody("TEAM", folderTeamBId, child)),
                    postTeam(adminTeamAId, teamAId, createBody("TEAM", folderTeamBId, other)),
                    postTeam(adminTeamAId, teamAId, createBody("TEAM", absentParent, child)),
                    postTeam(adminTeamAId, teamAId, createBody("TEAM", deletedParent, child)));
            // P2: 組織 A の ADMIN が野球部のフォルダを親に指定
            List<MvcResult> p2 = List.of(
                    postOrg(adminOrgAId, orgAId, createBody("ORGANIZATION", folderTeamBId, child)),
                    postOrg(adminOrgAId, orgAId, createBody("ORGANIZATION", folderTeamBId, other)),
                    postOrg(adminOrgAId, orgAId, createBody("ORGANIZATION", absentParent, child)));
            // P3: 佐藤さんが野球部のフォルダを親に指定
            List<MvcResult> p3 = List.of(
                    postMe(outsiderId, createBody("PERSONAL", folderTeamBId, child)),
                    postMe(outsiderId, createBody("PERSONAL", folderTeamBId, other)),
                    postMe(outsiderId, createBody("PERSONAL", absentParent, child)),
                    postMe(outsiderId, createBody("PERSONAL", deletedParent, child)));
            // P4: サッカー部の部長が汎用 EP で野球部のフォルダを親に指定
            List<MvcResult> p4 = List.of(
                    postFiles(adminTeamAId, filesBody("TEAM", teamAId.toString(), folderTeamBId, child)),
                    postFiles(adminTeamAId, filesBody("TEAM", teamAId.toString(), folderTeamBId, other)),
                    postFiles(adminTeamAId, filesBody("TEAM", teamAId.toString(), absentParent, child)),
                    postFiles(adminTeamAId, filesBody("TEAM", teamAId.toString(), deletedParent, child)));

            for (List<MvcResult> group : List.of(p1, p2, p3, p4)) {
                JsonNode first = json(group.get(0));
                for (MvcResult r : group) {
                    assertThat(r.getResponse().getStatus()).as(body(r)).isEqualTo(404);
                    assertThat(json(r).path("error").path("code").asText()).as(body(r)).isEqualTo("FILE_SHARING_001");
                    assertThat(json(r)).as("本文全体が同じ " + body(r)).isEqualTo(first);
                }
            }
        }

        // ── AC-9 論理削除済みは数えない（green 固定・Q1=A） ────────────

        @Test
        @DisplayName("AC-9: 同じスコープに論理削除済みの同名ルート・同じ親に論理削除済みの同名の子があっても 201（TEAM・ORG・PERSONAL）")
        void ac9_論理削除済みの同名は数えない() throws Exception {
            // スコープごとに別の名前にする（同じ名前だと、今の全スコープ横断の判定で先に作った行に当たってしまう）。
            for (FileScopeType type : List.of(FileScopeType.TEAM, FileScopeType.ORGANIZATION, FileScopeType.PERSONAL)) {
                Long scopeId = switch (type) {
                    case TEAM -> teamAId;
                    case ORGANIZATION -> orgAId;
                    default -> ownerId;
                };
                Long parent = switch (type) {
                    case TEAM -> folderTeamAId;
                    case ORGANIZATION -> folderOrgAId;
                    default -> folderPersonalId;
                };
                Long actor = switch (type) {
                    case TEAM -> adminTeamAId;
                    case ORGANIZATION -> adminOrgAId;
                    default -> ownerId;
                };
                String root = n("ゴミ箱のルート " + type);
                String child = n("ゴミ箱の子 " + type);
                softDelete(seedRoot(type, scopeId, root, actor));
                softDelete(seedChild(type, scopeId, parent, child, actor));

                assertCreated(postInScope(type, actor, scopeId, null, root), root);
                assertCreated(postInScope(type, actor, scopeId, parent, child), child);
            }
        }

        // ── AC-10 409 のとき DB 不変（green 固定） ─────────────────────

        @Test
        @DisplayName("AC-10: 409 のとき shared_folders の総件数（論理削除行を含む）と、そのスコープの行（name・parent_id・deleted_at）が変わらない")
        void ac10_409ではDBが変わらない() throws Exception {
            String name = n("DB 不変");
            Long target = seedRoot(FileScopeType.TEAM, teamAId, name, adminTeamAId);
            softDelete(seedRoot(FileScopeType.TEAM, teamAId, n("DB 不変 削除済み"), adminTeamAId));
            long totalBefore = countAll();
            List<?> rowsBefore = scopeRows("team_id", teamAId);

            assertDuplicate(postTeam(adminTeamAId, teamAId, createBody("TEAM", null, name)));
            assertDuplicate(postFiles(memberTeamAId, filesBody("TEAM", teamAId.toString(), null, name)));

            assertThat(countAll()).isEqualTo(totalBefore);
            assertThat(scopeRows("team_id", teamAId)).usingRecursiveComparison().isEqualTo(rowsBefore);
            assertThat(folderRepository.findById(target)).isPresent();
        }

        // ── AC-11 認可が名前判定より先（チーム側・green 固定） ─────────

        @Test
        @DisplayName("AC-11 P1・P4: 佐藤さんが非公開サッカー部に同名・別名で作ると、どちらも同じ 403 COMMON_002（本文も同じ）")
        void ac11_部外者は同名でも別名でも同じ403() throws Exception {
            String name = n("非公開の同名");
            seedRoot(FileScopeType.TEAM, teamAId, name, adminTeamAId);
            String other = n("非公開の別名");

            MvcResult p1Same = postTeam(outsiderId, teamAId, createBody("TEAM", null, name));
            MvcResult p1Other = postTeam(outsiderId, teamAId, createBody("TEAM", null, other));
            MvcResult p4Same = postFiles(outsiderId, filesBody("TEAM", teamAId.toString(), null, name));
            MvcResult p4Other = postFiles(outsiderId, filesBody("TEAM", teamAId.toString(), null, other));

            for (MvcResult r : List.of(p1Same, p1Other, p4Same, p4Other)) {
                assertThat(r.getResponse().getStatus()).as(body(r)).isEqualTo(403);
                assertThat(json(r).path("error").path("code").asText()).as(body(r)).isEqualTo("COMMON_002");
            }
            assertThat(json(p1Same)).isEqualTo(json(p1Other));
            assertThat(json(p4Same)).isEqualTo(json(p4Other));
        }

        // ── AC-12 照会回数とスコープ条件 ───────────────────────────────

        @Test
        @DisplayName("AC-12 P1: チームのルート作成の名前判定は SELECT 1 本で WHERE にスコープ（scope_type・team_id）を含み、他スコープのルート 0 件と 30 件で SQL 本数が同じ")
        void ac12_P1_名前判定はスコープ内の1本() throws Exception {
            assertQueryShape(name -> postTeam(adminTeamBId, teamBId, createBody("TEAM", null, name)), "team_id", true);
        }

        @Test
        @DisplayName("AC-12 P2: 組織のルート作成の名前判定は SELECT 1 本で WHERE に scope_type・organization_id を含み、SQL 本数は他スコープの件数によらない")
        void ac12_P2_名前判定はスコープ内の1本() throws Exception {
            assertQueryShape(name -> postOrg(adminOrgBId, orgBId, createBody("ORGANIZATION", null, name)),
                    "organization_id", true);
        }

        @Test
        @DisplayName("AC-12 P3: 個人のルート作成の名前判定は SELECT 1 本で WHERE に scope_type・user_id を含み、SQL 本数は他スコープの件数によらない")
        void ac12_P3_名前判定はスコープ内の1本() throws Exception {
            assertQueryShape(name -> postMe(outsiderId, createBody("PERSONAL", null, name)), "user_id", true);
        }

        @Test
        @DisplayName("AC-12 P4: 汎用 EP（TEAM）の名前判定も SELECT 1 本で WHERE に scope_type・team_id を含む（保存後の表示名解決があるので総数は比べない）")
        void ac12_P4_名前判定はスコープ内の1本() throws Exception {
            assertQueryShape(name -> postFiles(adminTeamBId, filesBody("TEAM", teamBId.toString(), null, name)),
                    "team_id", false);
        }

        // ── AC-15 名前変更・移動は不変（green 固定） ──────────────────

        @Test
        @DisplayName("AC-15: PATCH で兄弟と同名への名前変更は 200、同名の子がいる親への移動も 200、parentId=null は移動しない")
        void ac15_名前変更と移動は今のまま() throws Exception {
            String taken = n("既存の名前");
            seedRoot(FileScopeType.TEAM, teamAId, taken, adminTeamAId);
            Long renamed = seedRoot(FileScopeType.TEAM, teamAId, n("変更前"), adminTeamAId);
            setAuth(adminTeamAId);
            mockMvc.perform(patch("/api/v1/teams/{teamId}/folders/{folderId}", teamAId, renamed)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(updateBody(taken))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.name").value(taken));

            String childName = n("移動の同名");
            seedChild(FileScopeType.TEAM, teamAId, folderTeamAId, childName, adminTeamAId);
            Long otherParent = seedRoot(FileScopeType.TEAM, teamAId, n("移動元の親"), adminTeamAId);
            Long moving = seedChild(FileScopeType.TEAM, teamAId, otherParent, childName, adminTeamAId);
            Map<String, Object> move = new LinkedHashMap<>();
            move.put("parentId", folderTeamAId);
            setAuth(adminTeamAId);
            mockMvc.perform(patch("/api/v1/teams/{teamId}/folders/{folderId}", teamAId, moving)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(move)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.parentId").value(folderTeamAId));

            Map<String, Object> nullParent = new LinkedHashMap<>();
            nullParent.put("parentId", null);
            nullParent.put("description", "移動しない");
            setAuth(adminTeamAId);
            mockMvc.perform(patch("/api/v1/teams/{teamId}/folders/{folderId}", teamAId, moving)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(nullParent)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.parentId").value(folderTeamAId));
        }

        // ── AC-17 名前の境界値（green 固定） ──────────────────────────

        @Test
        @DisplayName("AC-17: 1 文字・255 文字の未使用名は 201、同じスコープでの再作成は 409。parentId の省略と明示的な null は同じルート扱い")
        void ac17_名前の境界値と親IDの省略() throws Exception {
            String one = String.valueOf((char) (0x4E00 + new java.util.Random().nextInt(0x5000)));
            String longest = (n("長い名前") + "あ".repeat(255)).substring(0, 255);
            assertThat(longest).hasSize(255);

            assertCreated(postTeam(adminTeamBId, teamBId, createBody("TEAM", null, longest)), longest);
            assertDuplicate(postTeam(adminTeamBId, teamBId, createBody("TEAM", null, longest)));

            Map<String, Object> explicitNull = createBody("TEAM", null, longest);
            explicitNull.put("parentId", null);
            assertDuplicate(postTeam(adminTeamBId, teamBId, explicitNull));
            assertDuplicate(postFiles(adminTeamBId, filesBodyWithNullParent("TEAM", teamBId.toString(), longest)));

            // 1 文字は個人スコープ（毎テスト新規の利用者）で確かめる。
            Long fresh = insertUser("1829-one-char-" + s + "@example.com");
            assertCreated(postMe(fresh, createBody("PERSONAL", null, one)), one);
            assertDuplicate(postMe(fresh, createBody("PERSONAL", null, one)));
        }

        @Test
        @DisplayName("AC-17: 256 文字・空文字・空白のみ・null の名前は 400 で、名前の照会も保存も 0 回")
        void ac17_不正な名前は400で照会も保存もしない() throws Exception {
            String tooLong = (n("長すぎる") + "あ".repeat(256)).substring(0, 256);
            List<Map<String, Object>> bodies = new ArrayList<>();
            bodies.add(createBody("TEAM", null, tooLong));
            bodies.add(createBody("TEAM", null, ""));
            bodies.add(createBody("TEAM", null, "   "));
            Map<String, Object> nullName = createBody("TEAM", null, null);
            bodies.add(nullName);

            for (Map<String, Object> b : bodies) {
                Captured c = captured(() -> postTeam(adminTeamBId, teamBId, b));
                assertThat(c.result().getResponse().getStatus()).as(b + " " + body(c.result())).isEqualTo(400);
                assertThat(nameLookups(c.sqls())).as("名前の照会 " + b).isEmpty();
                assertThat(inserts(c.sqls())).as("保存 " + b).isEmpty();
            }
        }

        // ── AC-18 ルートと配下の名前空間の分離（green 固定） ──────────

        @Test
        @DisplayName("AC-18: 配下にしか無い名前でルートを作ると 201、ルートにしか無い名前で配下を作ると 201、同じ親で再作成は 409")
        void ac18_ルートと配下の名前空間は別() throws Exception {
            String childOnly = n("配下だけの名前");
            String rootOnly = n("ルートだけの名前");
            seedChild(FileScopeType.TEAM, teamAId, folderTeamAId, childOnly, adminTeamAId);
            seedRoot(FileScopeType.TEAM, teamAId, rootOnly, adminTeamAId);

            assertCreated(postTeam(adminTeamAId, teamAId, createBody("TEAM", null, childOnly)), childOnly);
            assertCreated(postTeam(adminTeamAId, teamAId, createBody("TEAM", folderTeamAId, rootOnly)), rootOnly);
            assertDuplicate(postTeam(adminTeamAId, teamAId, createBody("TEAM", folderTeamAId, rootOnly)));
            assertDuplicate(postFiles(adminTeamAId, filesBody("TEAM", teamAId.toString(), null, childOnly)));
        }

        // ── AC-20 スコープ種別の衝突（Repository の実 DB・red） ───────

        @Test
        @DisplayName("AC-20: 同じ organization_id・scope_ref_id・名前で scope_type だけ違う行は、ルートの名前判定を分ける（大会とディビジョン）")
        void ac20_scope_typeだけ違う行は判定を分ける() {
            long orgId = orgAId;
            long refId = Long.MAX_VALUE - 18290L;
            String name = n("種別違い");
            saveRaw(FileScopeType.TOURNAMENT_DIVISION, null, orgId, null, refId, null, name);

            assertThat(rootNameTakenInScope(FileScopeType.TOURNAMENT_DIVISION, null, orgId, null, refId, name))
                    .as("同じ種別は当たる").isTrue();
            assertThat(rootNameTakenInScope(FileScopeType.TOURNAMENT, null, orgId, null, refId, name))
                    .as("scope_type だけ違う TOURNAMENT は当たらない").isFalse();
        }

        @Test
        @DisplayName("AC-20: 組織 A のルート（scope_ref_id なし）と、組織 A が主催する大会のルートは、同じ organization_id でも判定を分ける（Q4=A）")
        void ac20_組織と主催大会は判定を分ける() {
            long orgId = orgAId;
            long refId = Long.MAX_VALUE - 18291L;
            String orgName = n("組織にだけある");
            String tourName = n("大会にだけある");
            saveRaw(FileScopeType.ORGANIZATION, null, orgId, null, null, null, orgName);
            saveRaw(FileScopeType.TOURNAMENT, null, orgId, null, refId, null, tourName);

            assertThat(rootNameTakenInScope(FileScopeType.TOURNAMENT, null, orgId, null, refId, orgName)).isFalse();
            assertThat(rootNameTakenInScope(FileScopeType.ORGANIZATION, null, orgId, null, null, tourName)).isFalse();
            assertThat(rootNameTakenInScope(FileScopeType.ORGANIZATION, null, orgId, null, null, orgName)).isTrue();
            assertThat(rootNameTakenInScope(FileScopeType.TOURNAMENT, null, orgId, null, refId, tourName)).isTrue();
        }

        @Test
        @DisplayName("AC-20/AC-9: 論理削除済みの行は、4 種の作成先スコープのどれでもルートの名前判定に当たらない")
        void ac20_論理削除済みはどのスコープの判定にも当たらない() {
            long refId = Long.MAX_VALUE - 18292L;
            String name = n("削除済みだけ");
            softDelete(saveRaw(FileScopeType.TEAM, teamAId, null, null, null, null, name));
            softDelete(saveRaw(FileScopeType.ORGANIZATION, null, orgAId, null, null, null, name));
            softDelete(saveRaw(FileScopeType.PERSONAL, null, null, ownerId, null, null, name));
            softDelete(saveRaw(FileScopeType.TOURNAMENT, null, orgAId, null, refId, null, name));

            assertThat(rootNameTakenInScope(FileScopeType.TEAM, teamAId, null, null, null, name)).isFalse();
            assertThat(rootNameTakenInScope(FileScopeType.ORGANIZATION, null, orgAId, null, null, name)).isFalse();
            assertThat(rootNameTakenInScope(FileScopeType.PERSONAL, null, null, ownerId, null, name)).isFalse();
            assertThat(rootNameTakenInScope(FileScopeType.TOURNAMENT, null, orgAId, null, refId, name)).isFalse();
        }

        // ── AC-21 認可拒否時の照会抑止（green 固定） ──────────────────

        @Test
        @DisplayName("AC-21 P1〜P4: 認可・親の検証で拒否するとき、名前の照会も保存も 0 回で、DB も変わらない")
        void ac21_認可拒否では名前を照会しない() throws Exception {
            String name = n("拒否時の照会");
            seedRoot(FileScopeType.TEAM, teamAId, name, adminTeamAId);
            long before = countAll();

            record Case(String label, int status, String code, Call call) { }
            List<Case> cases = List.of(
                    new Case("P1 部外者→非公開チーム", 403, "COMMON_002",
                            () -> postTeam(outsiderId, teamAId, createBody("TEAM", null, name))),
                    new Case("P2 他組織 ADMIN→組織 A", 403, "COMMON_002",
                            () -> postOrg(adminOrgBId, orgAId, createBody("ORGANIZATION", null, name))),
                    new Case("P3 他人の個人フォルダを親に", 404, "FILE_SHARING_001",
                            () -> postMe(outsiderId, createBody("PERSONAL", folderPersonalId, name))),
                    new Case("P4 TEAM 部外者", 403, "COMMON_002",
                            () -> postFiles(outsiderId, filesBody("TEAM", teamAId.toString(), null, name))),
                    new Case("P4 PERSONAL 他人の scopeId", 404, "FILE_SHARING_001",
                            () -> postFiles(outsiderId, filesBody("PERSONAL", ownerId.toString(), null, name))),
                    new Case("P4 TOURNAMENT は汎用 EP の対象外", 404, "FILE_SHARING_001",
                            () -> postFiles(adminOrgAId, filesBody("TOURNAMENT", "1", null, name))),
                    new Case("P4 TOURNAMENT_DIVISION は汎用 EP の対象外", 404, "FILE_SHARING_001",
                            () -> postFiles(adminOrgAId, filesBody("TOURNAMENT_DIVISION", "1", null, name))));

            for (Case c : cases) {
                Captured cap = captured(c.call());
                MvcResult r = cap.result();
                assertThat(r.getResponse().getStatus()).as(c.label() + " " + body(r)).isEqualTo(c.status());
                assertThat(json(r).path("error").path("code").asText()).as(c.label()).isEqualTo(c.code());
                assertThat(nameLookups(cap.sqls())).as(c.label() + " 名前の照会").isEmpty();
                assertThat(inserts(cap.sqls())).as(c.label() + " 保存").isEmpty();
            }
            JsonNode fsMessage = json(postFiles(outsiderId, filesBody("PERSONAL", ownerId.toString(), null, name)))
                    .path("error").path("message");
            assertThat(fsMessage.asText()).isEqualTo("フォルダが見つかりません");
            assertThat(countAll()).isEqualTo(before);
        }

        // ── AC-22 照合順序（同スコープ green 固定・別スコープ red） ────

        @Test
        @DisplayName("AC-22: Report/report・Cafe/Café は同じスコープでは 409（照合順序 utf8mb4_0900_ai_ci のまま）")
        void ac22_同じスコープでは照合順序で同名() throws Exception {
            String report = n("Report");
            String cafe = n("Cafe");
            seedRoot(FileScopeType.TEAM, teamAId, report, adminTeamAId);
            seedRoot(FileScopeType.TEAM, teamAId, cafe, adminTeamAId);

            assertDuplicate(postTeam(adminTeamAId, teamAId, createBody("TEAM", null, report.toLowerCase(Locale.ROOT))));
            assertDuplicate(postTeam(adminTeamAId, teamAId, createBody("TEAM", null, cafe.replace("Cafe", "Café"))));
        }

        @Test
        @DisplayName("AC-22: Report/report・Cafe/Café は別のスコープなら 201（red）")
        void ac22_別スコープでは照合順序で同名でも201() throws Exception {
            String report = n("Report");
            String cafe = n("Cafe");
            seedRoot(FileScopeType.TEAM, teamAId, report, adminTeamAId);
            seedRoot(FileScopeType.TEAM, teamAId, cafe, adminTeamAId);
            String lower = report.toLowerCase(Locale.ROOT);
            String accent = cafe.replace("Cafe", "Café");

            assertCreated(postTeam(adminTeamBId, teamBId, createBody("TEAM", null, lower)), lower);
            assertCreated(postTeam(adminTeamBId, teamBId, createBody("TEAM", null, accent)), accent);
        }

        // ── ヘルパー（1829） ──────────────────────────────────────────

        /**
         * 作成先スコープの中で、ルート直下に同名（未削除）があるか。
         *
         * <p>{@code SharedFolderNameValidator} が使うスコープ別の exists（TEAM: scope_type・team_id、ORGANIZATION:
         * scope_type・organization_id・scope_ref_id IS NULL、PERSONAL: scope_type・user_id、大会系: scope_type・
         * organization_id・scope_ref_id）を実 DB で呼ぶ（試練では全スコープ横断の {@code existsByParentIdAndName(null, name)}
         * を呼んで赤だった）。</p>
         */
        private boolean rootNameTakenInScope(FileScopeType type, Long teamId, Long orgId, Long userId, Long refId,
                                             String name) {
            em.flush();
            em.clear();
            return switch (type) {
                case TEAM -> folderRepository.existsByScopeTypeAndTeamIdAndParentIdIsNullAndName(type, teamId, name);
                case ORGANIZATION -> folderRepository
                        .existsByScopeTypeAndOrganizationIdAndScopeRefIdIsNullAndParentIdIsNullAndName(type, orgId, name);
                case PERSONAL -> folderRepository.existsByScopeTypeAndUserIdAndParentIdIsNullAndName(type, userId, name);
                case TOURNAMENT, TOURNAMENT_DIVISION -> folderRepository
                        .existsByScopeTypeAndOrganizationIdAndScopeRefIdAndParentIdIsNullAndName(type, orgId, refId, name);
            };
        }

        private void assertQueryShape(NamedCall call, String scopeColumn, boolean compareTotals) throws Exception {
            // 準備（計測外）: 初回だけ走るキャッシュの読み込みを済ませる。
            assertCreated(call.run(n("予熱")), n("予熱"));

            Captured zero = captured(() -> call.run(n("照会 0 件")));
            seedThirtyOtherScopeRoots();
            Captured thirty = captured(() -> call.run(n("照会 30 件")));

            assertCreated(zero.result(), n("照会 0 件"));
            assertCreated(thirty.result(), n("照会 30 件"));
            // 基準値の記録（出陣の比較用）: 総本数と名前判定の本数。
            System.out.printf("[1829 AC-12] %s total0=%d total30=%d lookups0=%d lookups30=%d%n", scopeColumn,
                    zero.sqls().size(), thirty.sqls().size(), nameLookups(zero.sqls()).size(),
                    nameLookups(thirty.sqls()).size());
            for (Captured c : List.of(zero, thirty)) {
                assertThat(nameLookups(c.sqls())).as("名前判定の SELECT は 1 本: " + c.sqls()).hasSize(1);
            }
            if (compareTotals) {
                assertThat(thirty.sqls()).as("SQL 本数は他スコープの件数によらない").hasSameSizeAs(zero.sqls());
            }
            // 今（origin/main）はここで赤: WHERE にスコープ条件が無い（全スコープ横断）。
            for (Captured c : List.of(zero, thirty)) {
                String lookup = nameLookups(c.sqls()).get(0);
                String where = whereClause(lookup);
                assertThat(where).as("WHERE に scope_type: " + lookup).contains("scope_type");
                assertThat(where).as("WHERE に " + scopeColumn + ": " + lookup).contains(scopeColumn);
            }
        }

        private void seedThirtyOtherScopeRoots() {
            for (int i = 0; i < 10; i++) {
                seedRoot(FileScopeType.TEAM, teamAId, n("他スコープ T" + i), adminTeamAId);
                seedRoot(FileScopeType.ORGANIZATION, orgAId, n("他スコープ O" + i), adminOrgAId);
            }
            for (int i = 0; i < 5; i++) {
                seedRoot(FileScopeType.PERSONAL, ownerId, n("他スコープ P" + i), ownerId);
                saveRaw(FileScopeType.TOURNAMENT, null, orgAId, null, Long.MAX_VALUE - 18300L - i, null,
                        n("他スコープ 大会" + i));
            }
            em.flush();
            em.clear();
        }

        private void seedNameInEveryOtherScope(String name) {
            seedRoot(FileScopeType.TEAM, teamAId, name, adminTeamAId);          // 非公開サッカー部
            seedRoot(FileScopeType.ORGANIZATION, orgBId, name, adminOrgBId);    // 他組織
            seedRoot(FileScopeType.PERSONAL, ownerId, name, ownerId);           // 他人の個人
            saveRaw(FileScopeType.TOURNAMENT, null, orgAId, null, Long.MAX_VALUE - 18293L, null, name); // 大会
            em.flush();
            em.clear();
        }

        private void assertSameCreation(MvcResult withName, String present, MvcResult withoutName, String absent)
                throws Exception {
            assertThat(withName.getResponse().getStatus()).as("同名あり " + body(withName)).isEqualTo(201);
            assertThat(withoutName.getResponse().getStatus()).as("同名なし " + body(withoutName)).isEqualTo(201);
            JsonNode a = json(withName).deepCopy();
            JsonNode b = json(withoutName).deepCopy();
            assertThat(a.path("data").path("name").asText()).isEqualTo(present);
            assertThat(b.path("data").path("name").asText()).isEqualTo(absent);
            for (JsonNode node : List.of(a, b)) {
                ObjectNode data = (ObjectNode) node.path("data");
                data.remove(List.of("id", "createdAt", "updatedAt"));
                data.put("name", "<入力値>");
            }
            assertThat(a).as("id・作成更新日時・名前（入力値）以外の本文が同じ").isEqualTo(b);
        }

        private void assertCreated(MvcResult r, String name) throws Exception {
            assertThat(r.getResponse().getStatus()).as("201 を期待: " + name + " → " + body(r)).isEqualTo(201);
            assertThat(json(r).path("data").path("name").asText()).isEqualTo(name);
        }

        private void assertDuplicate(MvcResult r) throws Exception {
            assertThat(r.getResponse().getStatus()).as("409 を期待: " + body(r)).isEqualTo(409);
            assertThat(json(r).path("error").path("code").asText()).isEqualTo(DUP_CODE);
            assertThat(json(r).path("error").path("message").asText()).isEqualTo(DUP_MESSAGE);
        }

        private Long seedRoot(FileScopeType type, Long scopeId, String name, Long createdBy) {
            return seedChild(type, scopeId, null, name, createdBy);
        }

        private Long seedChild(FileScopeType type, Long scopeId, Long parentId, String name, Long createdBy) {
            var b = SharedFolderEntity.builder()
                    .scopeType(type).parentId(parentId).name(name).createdBy(createdBy);
            switch (type) {
                case TEAM -> b.teamId(scopeId);
                case ORGANIZATION -> b.organizationId(scopeId);
                case PERSONAL -> b.userId(scopeId);
                default -> throw new IllegalArgumentException(type.name());
            }
            Long id = folderRepository.save(b.build()).getId();
            em.flush();
            em.clear();
            return id;
        }

        private Long saveRaw(FileScopeType type, Long teamId, Long orgId, Long userId, Long refId, Long parentId,
                             String name) {
            Long id = folderRepository.save(SharedFolderEntity.builder()
                    .scopeType(type).teamId(teamId).organizationId(orgId).userId(userId).scopeRefId(refId)
                    .parentId(parentId).name(name).createdBy(adminOrgAId).build()).getId();
            em.flush();
            em.clear();
            return id;
        }

        private Long softDelete(Long folderId) {
            em.createNativeQuery("UPDATE shared_folders SET deleted_at = NOW() WHERE id = :id")
                    .setParameter("id", folderId)
                    .executeUpdate();
            em.flush();
            em.clear();
            return folderId;
        }

        private long countRoots(String scopeType, String scopeColumn, Long scopeId, String name) {
            em.flush();
            return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM shared_folders WHERE scope_type = :st AND "
                            + scopeColumn + " = :sid AND parent_id IS NULL AND deleted_at IS NULL AND name = :name")
                    .setParameter("st", scopeType)
                    .setParameter("sid", scopeId)
                    .setParameter("name", name)
                    .getSingleResult()).longValue();
        }

        private long countAll() {
            em.flush();
            return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM shared_folders").getSingleResult()).longValue();
        }

        private List<?> scopeRows(String scopeColumn, Long scopeId) {
            em.flush();
            return em.createNativeQuery("SELECT id, name, parent_id, CAST(deleted_at AS CHAR) FROM shared_folders WHERE "
                            + scopeColumn + " = :sid ORDER BY id")
                    .setParameter("sid", scopeId)
                    .getResultList();
        }

        private long commitScopesWithSameId() {
            String slug = "folder-fixture-same-" + s;
            var transaction = new TransactionTemplate(transactionManager);
            transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            long id = transaction.execute(status -> {
                long availableId = nextFreeIdForTeamAndOrganization();
                insertTeamWithId(availableId, "1829 同一ID チーム " + s, slug);
                insertOrganizationWithId(availableId, "1829 同一ID 組織 " + s, slug);
                return availableId;
            });
            committedScopes.add(new CommittedScope("TEAM", id, slug));
            committedScopes.add(new CommittedScope("ORGANIZATION", id, slug));
            return id;
        }

        private long nextFreeIdForTeamAndOrganization() {
            long maxTeam = ((Number) em.createNativeQuery("SELECT COALESCE(MAX(id), 0) FROM teams")
                    .getSingleResult()).longValue();
            long maxOrg = ((Number) em.createNativeQuery("SELECT COALESCE(MAX(id), 0) FROM organizations")
                    .getSingleResult()).longValue();
            return Math.max(maxTeam, maxOrg) + 1000;
        }

        private void insertTeamWithId(long id, String name, String slug) {
            em.createNativeQuery("INSERT INTO teams (id, name, visibility, supporter_enabled, version, member_count, "
                            + "slug, created_at, updated_at) VALUES (:id, :name, 'PUBLIC', 1, 0, 0, "
                            + ":slug, NOW(), NOW())")
                    .setParameter("id", id)
                    .setParameter("name", name)
                    .setParameter("slug", slug)
                    .executeUpdate();
        }

        private void insertOrganizationWithId(long id, String name, String slug) {
            em.createNativeQuery("INSERT INTO organizations (id, name, org_type, visibility, hierarchy_visibility, "
                            + "supporter_enabled, version, slug, created_at, updated_at) "
                            + "VALUES (:id, :name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, "
                            + ":slug, NOW(), NOW())")
                    .setParameter("id", id)
                    .setParameter("name", name)
                    .setParameter("slug", slug)
                    .executeUpdate();
        }

        private Map<String, Object> filesBody(String scopeType, String scopeId, Long parentId, String name) {
            Map<String, Object> body = createBody(scopeType, parentId, name);
            body.put("scopeId", scopeId);
            return body;
        }

        private Map<String, Object> filesBodyWithNullParent(String scopeType, String scopeId, String name) {
            Map<String, Object> body = filesBody(scopeType, scopeId, null, name);
            body.put("parentId", null);
            return body;
        }

        private MvcResult postInScope(FileScopeType type, Long actor, Long scopeId, Long parentId, String name)
                throws Exception {
            return switch (type) {
                case TEAM -> postTeam(actor, scopeId, createBody("TEAM", parentId, name));
                case ORGANIZATION -> postOrg(actor, scopeId, createBody("ORGANIZATION", parentId, name));
                case PERSONAL -> postMe(actor, createBody("PERSONAL", parentId, name));
                default -> throw new IllegalArgumentException(type.name());
            };
        }

        private MvcResult postTeam(Long actor, Long teamId, Map<String, Object> body) throws Exception {
            return postJson(actor, "/api/v1/teams/" + teamId + "/folders", body);
        }

        private MvcResult postOrg(Long actor, Long orgId, Map<String, Object> body) throws Exception {
            return postJson(actor, "/api/v1/organizations/" + orgId + "/folders", body);
        }

        private MvcResult postMe(Long actor, Map<String, Object> body) throws Exception {
            return postJson(actor, "/api/v1/me/folders", body);
        }

        private MvcResult postFiles(Long actor, Map<String, Object> body) throws Exception {
            return postJson(actor, "/api/v1/files/folders", body);
        }

        private MvcResult postJson(Long actor, String url, Map<String, Object> body) throws Exception {
            setAuth(actor);
            MvcResult r = mockMvc.perform(post(url)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body)))
                    .andReturn();
            em.flush();
            em.clear();
            return r;
        }

        private JsonNode json(MvcResult r) throws Exception {
            String text = body(r);
            return text.isBlank() ? objectMapper.createObjectNode() : objectMapper.readTree(text);
        }

        private String body(MvcResult r) throws Exception {
            return r.getResponse().getContentAsString(StandardCharsets.UTF_8);
        }
    }

    // ── 1829 の SQL 計測（SqlIntentCounter.captureCurrentThread。fixture・認証の準備は計測外） ──

    @FunctionalInterface
    private interface Call {
        MvcResult run() throws Exception;
    }

    @FunctionalInterface
    private interface NamedCall {
        MvcResult run(String name) throws Exception;
    }

    private record Captured(MvcResult result, List<String> sqls) { }

    private static final Pattern NAME_EQ = Pattern.compile("\\bname\\s*=\\s*\\?");

    private Captured captured(Call call) throws Exception {
        em.flush();
        em.clear();
        try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
            MvcResult r = call.run();
            return new Captured(r, capture.capturedSqls());
        }
    }

    /** shared_folders を名前の等号で引く SELECT（ルート・配下の名前判定）。エイリアス・全文には依存しない。 */
    private static List<String> nameLookups(List<String> sqls) {
        return sqls.stream()
                .filter(q -> {
                    String l = q.toLowerCase(Locale.ROOT).trim();
                    return l.startsWith("select") && l.contains("from shared_folders")
                            && NAME_EQ.matcher(whereClause(l)).find();
                })
                .toList();
    }

    private static List<String> inserts(List<String> sqls) {
        return sqls.stream()
                .filter(q -> q.toLowerCase(Locale.ROOT).trim().startsWith("insert into shared_folders"))
                .toList();
    }

    private static String whereClause(String sql) {
        String l = sql.toLowerCase(Locale.ROOT);
        int i = l.indexOf(" where ");
        return i < 0 ? "" : l.substring(i);
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private Map<String, Object> createBody(String scopeType, Long parentId, String name) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("scopeType", scopeType);
        if (parentId != null) {
            body.put("parentId", parentId);
        }
        return body;
    }

    private Map<String, Object> updateBody(String name) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        return body;
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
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
                                + "VALUES (:email, :emailLookup, 'W7FS', 'テスト', 'W7FS テスト', 'ACTIVE', "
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
        return commitScope("TEAM", name);
    }

    private Long insertOrganization(String name) {
        return commitScope("ORGANIZATION", name);
    }

    private Long commitScope(String kind, String name) {
        String slug = "folder-fixture-" + java.util.UUID.randomUUID().toString().substring(0, 8);
        var tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        Long id = tx.execute(status -> "TEAM".equals(kind) ? TeamOrgFixtureHelper.insertTeam(em, name, slug)
                : TeamOrgFixtureHelper.insertOrganization(em, name, slug));
        committedScopes.add(new CommittedScope(kind, id, slug));
        return id;
    }

    @AfterEach
    void removeCommittedScopes() {
        if (TestTransaction.isActive()) {
            TestTransaction.flagForRollback();
            TestTransaction.end();
        }
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            for (CommittedScope scope : committedScopes) {
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, scope.kind(), scope.id());
                String table = "TEAM".equals(scope.kind()) ? "teams" : "organizations";
                em.createNativeQuery("DELETE FROM " + table + " WHERE id = :id AND slug = :slug")
                        .setParameter("id", scope.id()).setParameter("slug", scope.slug()).executeUpdate();
            }
        });
    }

    private record CommittedScope(String kind, Long id, String slug) {}

}
