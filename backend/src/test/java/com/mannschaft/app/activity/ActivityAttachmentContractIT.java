package com.mannschaft.app.activity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.activity.entity.ActivityResultEntity;
import com.mannschaft.app.activity.entity.ActivityTemplateEntity;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.filesharing.FileScopeType;
import com.mannschaft.app.filesharing.FileVisibilityRole;
import com.mannschaft.app.filesharing.entity.SharedFileEntity;
import com.mannschaft.app.filesharing.entity.SharedFileVersionEntity;
import com.mannschaft.app.filesharing.entity.SharedFolderEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.organization.repository.OrganizationRepository;
import com.mannschaft.app.schedule.EventType;
import com.mannschaft.app.schedule.MinViewRole;
import com.mannschaft.app.schedule.ScheduleStatus;
import com.mannschaft.app.schedule.ScheduleVisibility;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.BoundSqlCapture;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.team.entity.TeamEntity;
import com.mannschaft.app.team.repository.TeamRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * 戦役 CMP-261201-2347 陣 A4-5 T7: 活動記録の添付を、活動記録の専用の口（{@code /activities/{id}/attachments}）で
 * 閲覧できることの契約試練。実 Security Filter・実 F00・実 MySQL を通し、外部ストレージの署名だけを模擬する。
 *
 * <p>認可は「活動記録の正準認可（{@code requireActualForAutomatic} 相当）AND 記録の {@code attachments.file_ids} に含まれる
 * AND 記録とファイルのフォルダのスコープ（種別＋ID）が一致 AND ファイル共有の ACL（最低可視ロール・DL 禁止）」。
 * 汎用の {@code /files/*} は閉鎖中は閉じたまま（AC-4c）。</p>
 */
@AutoConfigureMockMvc
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("A4-5 T7 活動記録の添付の専用の口（AC-4・AC-0b）")
class ActivityAttachmentContractIT extends AbstractMySqlIntegrationTest {
    private static final long ADMIN = 961217001L;
    private static final long MEMBER = 961217002L;
    private static final long AUTHOR = 961217003L;
    private static final long SUPPORTER = 961217004L;
    private static final long OUTSIDER = 961217005L;
    private static final long OTHER_ORG_MEMBER = 961217006L;
    private static final long DUAL = 961217007L;

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private TeamRepository teams;
    @Autowired private OrganizationRepository organizations;
    @Autowired private StorageAclService storageAclService;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager em;

    /** 外部ストレージ（R2）の署名だけを模擬する（認可・ACL 照合は実物）。 */
    @MockitoBean
    private R2StorageService r2StorageService;

    private TransactionTemplate tx;
    private String suffix;
    private Long teamId;
    private Long otherTeamId;
    private Long otherOrgId;
    private Long teamFolder;
    private Long otherTeamFolder;
    private Long collidingOrgFolder;
    private Long authorPersonalFolder;
    private Long templateId;

    @BeforeEach
    void setup() {
        tx = new TransactionTemplate(transactionManager);
        suffix = UUID.randomUUID().toString().substring(0, 12);
        given(r2StorageService.generateDownloadUrl(anyString(), any(Duration.class)))
                .willAnswer(inv -> "https://storage.test.invalid/signed/" + inv.getArgument(0));
        tx.executeWithoutResult(t -> {
            for (long id : new long[]{ADMIN, MEMBER, AUTHOR, SUPPORTER, OUTSIDER, OTHER_ORG_MEMBER, DUAL}) {
                MembershipTestHelper.insertActiveUser(em, id);
            }
            teamId = team("att-team-" + suffix);
            otherTeamId = team("att-team2-" + suffix);
            otherOrgId = organizations.saveAndFlush(OrganizationEntity.builder().name("添付試練の他組織")
                    .slug("att-org-" + suffix).orgType(OrganizationEntity.OrgType.OTHER)
                    .visibility(OrganizationEntity.Visibility.PUBLIC)
                    .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE)
                    .supporterEnabled(true).build()).getId();
            MembershipTestHelper.insertMembership(em, ADMIN, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, ADMIN, "ADMIN", teamId, null);
            MembershipTestHelper.insertMembership(em, MEMBER, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, AUTHOR, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, SUPPORTER, ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
            MembershipTestHelper.insertMembership(em, OTHER_ORG_MEMBER, ScopeType.ORGANIZATION, otherOrgId, RoleKind.MEMBER);
            // 両チームに所属し、双方のファイルを見られる利用者（AC-4k）。数値 ID の衝突する組織にも所属させる（AC-4l）。
            MembershipTestHelper.insertMembership(em, DUAL, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, DUAL, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, DUAL, ScopeType.ORGANIZATION, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, AUTHOR, ScopeType.ORGANIZATION, teamId, RoleKind.MEMBER);
            teamFolder = folder(FileScopeType.TEAM, teamId, null, null, false);
            otherTeamFolder = folder(FileScopeType.TEAM, otherTeamId, null, null, false);
            // TEAM の teamId と同じ数値を organizationId に持つ ORGANIZATION フォルダ（AC-4l）
            collidingOrgFolder = folder(FileScopeType.ORGANIZATION, null, teamId, null, false);
            authorPersonalFolder = folder(FileScopeType.PERSONAL, null, null, AUTHOR, false);
            ActivityTemplateEntity template = ActivityTemplateEntity.builder().scopeType(ActivityScopeType.TEAM)
                    .scopeId(teamId).name("添付試練").isParticipantRequired(false).createdBy(ADMIN).build();
            em.persist(template);
            em.flush();
            templateId = template.getId();
        });
        clearInvocations(r2StorageService);
    }

    @AfterEach
    void cleanup() {
        if (teamId == null) return;
        tx.executeWithoutResult(t -> {
            em.createNativeQuery("DELETE FROM activity_participants WHERE activity_result_id IN "
                    + "(SELECT id FROM activity_results WHERE scope_type IN ('TEAM','COMMITTEE') AND scope_id=:id)")
                    .setParameter("id", teamId).executeUpdate();
            em.createNativeQuery("DELETE FROM activity_results WHERE scope_type IN ('TEAM','COMMITTEE') AND scope_id=:id")
                    .setParameter("id", teamId).executeUpdate();
            em.createNativeQuery("DELETE FROM activity_templates WHERE id=:id").setParameter("id", templateId).executeUpdate();
            List<Long> folders = List.of(teamFolder, otherTeamFolder, collidingOrgFolder, authorPersonalFolder);
            em.createNativeQuery("DELETE FROM shared_file_versions WHERE file_id IN (SELECT id FROM shared_files WHERE folder_id IN :f)")
                    .setParameter("f", folders).executeUpdate();
            em.createNativeQuery("DELETE FROM shared_files WHERE folder_id IN :f").setParameter("f", folders).executeUpdate();
            em.createNativeQuery("DELETE FROM shared_folders WHERE id IN :f").setParameter("f", folders).executeUpdate();
            em.createNativeQuery("DELETE FROM schedules WHERE team_id=:id").setParameter("id", teamId).executeUpdate();
            for (Long scope : List.of(teamId, otherTeamId)) {
                em.createNativeQuery("DELETE FROM memberships WHERE scope_id=:id").setParameter("id", scope).executeUpdate();
                em.createNativeQuery("DELETE FROM user_roles WHERE team_id=:id").setParameter("id", scope).executeUpdate();
            }
            em.createNativeQuery("DELETE FROM memberships WHERE scope_type='ORGANIZATION' AND scope_id=:id")
                    .setParameter("id", otherOrgId).executeUpdate();
            teams.deleteById(teamId);
            teams.deleteById(otherTeamId);
            organizations.deleteById(otherOrgId);
        });
    }

    // ───────────────────────── 閉鎖中（AC-4a・4b・4c） ─────────────────────────

    @Test
    @ExtendedScopeClosed
    @DisplayName("AC-4a/4b: 閉鎖中も、閲覧できる活動記録の添付は一括メタ 200（名前・保存順）で、download-url も 200 で署名 URL を返す")
    void 閉鎖中も添付のメタとDL_URLが返る() throws Exception {
        long a = file(teamFolder, "議事録.pdf", null, false);
        long b = file(teamFolder, "写真.jpg", null, false);
        long id = activity(ActivityStatus.PUBLISHED, ActivityVisibility.MEMBERS_ONLY, ADMIN, List.of(b, a), false, null);

        JsonNode list = data(perform(get(attachments(id)), MEMBER, 200));
        assertThat(list).hasSize(2);
        assertThat(list.get(0).path("fileId").asLong()).isEqualTo(b);
        assertThat(list.get(0).path("available").asBoolean()).isTrue();
        assertThat(list.get(0).path("name").asText()).isEqualTo("写真.jpg");
        assertThat(list.get(1).path("name").asText()).isEqualTo("議事録.pdf");

        JsonNode url = data(perform(get(attachments(id) + "/" + a + "/download-url"), MEMBER, 200));
        assertThat(url.path("downloadUrl").asText()).startsWith("https://storage.test.invalid/signed/");
        assertThat(url.path("expiresInSeconds").asLong()).isPositive();
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("AC-4c（境界）: 閉鎖中、汎用の /files/{id}・/files/{id}/download-url・/files・presign-upload は 403 FEATURE_GATE_001 のまま")
    void 閉鎖中も汎用のファイル共有APIは閉じたまま() throws Exception {
        long a = file(teamFolder, "議事録.pdf", null, false);
        for (MockHttpServletRequestBuilder request : List.of(
                get("/api/v1/files/" + a),
                get("/api/v1/files/" + a + "/download-url"),
                get("/api/v1/files").param("folderId", teamFolder.toString()),
                post("/api/v1/files/presign-upload").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"folderId\":" + teamFolder + ",\"fileName\":\"x.pdf\",\"contentType\":\"application/pdf\",\"fileSize\":1}"))) {
            MvcResult result = mvc.perform(request.with(user(Long.toString(MEMBER)))).andReturn();
            assertThat(result.getResponse().getStatus()).as(result.getRequest().getRequestURI()).isEqualTo(403);
            assertThat(errorCode(result)).isEqualTo("FEATURE_GATE_001");
        }
    }

    @Test
    @DisplayName("AC-4j: 開放中も同じ口で同じ結果（メタ・DL URL）")
    void 開放中も同じ結果() throws Exception {
        long a = file(teamFolder, "議事録.pdf", null, false);
        long id = activity(ActivityStatus.PUBLISHED, ActivityVisibility.MEMBERS_ONLY, ADMIN, List.of(a), false, null);
        JsonNode list = data(perform(get(attachments(id)), MEMBER, 200));
        assertThat(list).hasSize(1);
        assertThat(list.get(0).path("name").asText()).isEqualTo("議事録.pdf");
        assertThat(data(perform(get(attachments(id) + "/" + a + "/download-url"), MEMBER, 200))
                .path("downloadUrl").asText()).isNotBlank();
    }

    // ───────────────────────── 添付外・記録の認可（AC-4d・4e） ─────────────────────────

    @Test
    @DisplayName("AC-4d: 記録の file_ids に無い fileId は、ファイル共有で見られる管理者でも 404 ACTIVITY_027 で URL を発行しない")
    void 添付外のfileIdは404() throws Exception {
        long attached = file(teamFolder, "添付.pdf", null, false);
        long notAttached = file(teamFolder, "無関係.pdf", null, false);
        long id = activity(ActivityStatus.PUBLISHED, ActivityVisibility.MEMBERS_ONLY, ADMIN, List.of(attached), false, null);
        MvcResult result = perform(get(attachments(id) + "/" + notAttached + "/download-url"), ADMIN, 404);
        assertThat(errorCode(result)).isEqualTo("ACTIVITY_027");
        assertThat(body(result)).doesNotContain("downloadUrl");
        verify(r2StorageService, never()).generateDownloadUrl(anyString(), any(Duration.class));
    }

    @ParameterizedTest(name = "AC-4e-{0}")
    @ValueSource(strings = {"outsider", "otherTenant", "supporterMembersOnly", "nonAuthorDraft", "metadataOnly"})
    @DisplayName("AC-4e: 記録を読めない人には、詳細と同じ status・error.code で拒否し、ファイル照会も署名 URL 発行もしない")
    void 記録を読めない人は詳細と同じ拒否(String kind) throws Exception {
        long a = file(teamFolder, "秘密の添付.pdf", null, false);
        long viewer;
        long id;
        switch (kind) {
            case "outsider" -> { viewer = OUTSIDER; id = activity(ActivityStatus.PUBLISHED, ActivityVisibility.MEMBERS_ONLY, ADMIN, List.of(a), false, null); }
            case "otherTenant" -> { viewer = OTHER_ORG_MEMBER; id = activity(ActivityStatus.PUBLISHED, ActivityVisibility.MEMBERS_ONLY, ADMIN, List.of(a), false, null); }
            case "supporterMembersOnly" -> { viewer = SUPPORTER; id = activity(ActivityStatus.PUBLISHED, ActivityVisibility.MEMBERS_ONLY, ADMIN, List.of(a), false, null); }
            case "nonAuthorDraft" -> { viewer = MEMBER; id = activity(ActivityStatus.DRAFT, ActivityVisibility.MEMBERS_ONLY, AUTHOR, List.of(a), false, null); }
            case "metadataOnly" -> {
                viewer = MEMBER;
                id = activity(ActivityStatus.DRAFT, ActivityVisibility.MEMBERS_ONLY, ADMIN, List.of(a), true, schedule(MinViewRole.SUPPORTER_PLUS));
                assertThat(data(perform(get("/api/v1/activities/" + id), MEMBER, 200)).path("metadataOnly").asBoolean())
                        .as("前提: MEMBER には metadata だけの詳細").isTrue();
            }
            default -> throw new IllegalArgumentException(kind);
        }
        MvcResult detail = mvc.perform(get("/api/v1/activities/" + id).with(user(Long.toString(viewer)))).andReturn();
        int expectedStatus = "metadataOnly".equals(kind) ? 404 : detail.getResponse().getStatus();
        String expectedCode = "metadataOnly".equals(kind) ? "ACTIVITY_001" : errorCode(detail);
        assertThat(expectedStatus).as("前提: 詳細も拒否").isIn(403, 404);

        for (String path : List.of(attachments(id), attachments(id) + "/" + a + "/download-url")) {
            Captured captured = capture(get(path), viewer);
            assertThat(captured.result().getResponse().getStatus()).as(path).isEqualTo(expectedStatus);
            assertThat(errorCode(captured.result())).as(path).isEqualTo(expectedCode);
            assertThat(body(captured.result())).doesNotContain("秘密の添付").doesNotContain("downloadUrl");
            assertThat(captured.touching("shared_files")).as("認可失敗時はファイル照会をしない: %s", path).isZero();
        }
        verify(r2StorageService, never()).generateDownloadUrl(anyString(), any(Duration.class));
    }

    @ParameterizedTest(name = "AC-4e-allowed-{0}")
    @ValueSource(strings = {"draftAuthor", "draftAdmin", "automaticEditor"})
    @DisplayName("AC-4e: DRAFT の作成者・正規の管理者、自動生成記録の編集者は、ファイル ACL を満たせば閲覧できる")
    void 下書きの作成者と管理者と自動生成の編集者は閲覧できる(String kind) throws Exception {
        long a = file(teamFolder, "下書き添付.pdf", null, false);
        long viewer;
        long id;
        switch (kind) {
            case "draftAuthor" -> { viewer = AUTHOR; id = activity(ActivityStatus.DRAFT, ActivityVisibility.MEMBERS_ONLY, AUTHOR, List.of(a), false, null); }
            case "draftAdmin" -> { viewer = ADMIN; id = activity(ActivityStatus.DRAFT, ActivityVisibility.MEMBERS_ONLY, AUTHOR, List.of(a), false, null); }
            case "automaticEditor" -> { viewer = ADMIN; id = activity(ActivityStatus.DRAFT, ActivityVisibility.MEMBERS_ONLY, ADMIN, List.of(a), true, schedule(MinViewRole.SUPPORTER_PLUS)); }
            default -> throw new IllegalArgumentException(kind);
        }
        JsonNode list = data(perform(get(attachments(id)), viewer, 200));
        assertThat(list.get(0).path("name").asText()).isEqualTo("下書き添付.pdf");
        perform(get(attachments(id) + "/" + a + "/download-url"), viewer, 200);
    }

    // ───────────────────────── ファイル ACL の AND（AC-4f）・空（AC-4g）・不在（AC-4i） ─────────────────────────

    @Test
    @DisplayName("AC-4f: 最低可視ロール不足は available:false（名前なし）で download-url は 403。管理者には見える。DL 禁止は download-url だけ 403")
    void ファイルACLを重ねる() throws Exception {
        long adminsOnly = file(teamFolder, "幹部だけ.pdf", FileVisibilityRole.ADMINS_AND_ABOVE, false);
        long locked = file(teamFolder, "DL禁止.pdf", null, true);
        long id = activity(ActivityStatus.PUBLISHED, ActivityVisibility.MEMBERS_ONLY, ADMIN, List.of(adminsOnly, locked), false, null);

        MvcResult memberList = perform(get(attachments(id)), MEMBER, 200);
        JsonNode list = data(memberList);
        assertThat(list.get(0).path("available").asBoolean()).isFalse();
        assertThat(list.get(0).path("name").isNull()).isTrue();
        assertThat(body(memberList)).doesNotContain("幹部だけ");
        assertThat(list.get(1).path("available").asBoolean()).isTrue();
        assertThat(list.get(1).path("downloadDisabled").asBoolean()).isTrue();
        assertThat(errorCode(perform(get(attachments(id) + "/" + adminsOnly + "/download-url"), MEMBER, 403))).isEqualTo("COMMON_002");
        assertThat(errorCode(perform(get(attachments(id) + "/" + locked + "/download-url"), MEMBER, 403))).isEqualTo("FILE_SHARING_017");

        assertThat(data(perform(get(attachments(id)), ADMIN, 200)).get(0).path("name").asText()).isEqualTo("幹部だけ.pdf");
        perform(get(attachments(id) + "/" + adminsOnly + "/download-url"), ADMIN, 200);
    }

    @Test
    @DisplayName("AC-4g: 添付が null の記録は [] で 200")
    void 添付なしは空配列() throws Exception {
        long id = activity(ActivityStatus.PUBLISHED, ActivityVisibility.MEMBERS_ONLY, ADMIN, null, false, null);
        assertThat(data(perform(get(attachments(id)), MEMBER, 200))).isEmpty();
    }

    @Test
    @DisplayName("AC-4i: 1 件だけ削除済みなら、その行だけ available:false で、ほかは表示される")
    void 削除済みの1件だけ不可() throws Exception {
        long a = file(teamFolder, "残る.pdf", null, false);
        long b = file(teamFolder, "消える.pdf", null, false);
        long id = activity(ActivityStatus.PUBLISHED, ActivityVisibility.MEMBERS_ONLY, ADMIN, List.of(a, b), false, null);
        tx.executeWithoutResult(t -> em.createNativeQuery("UPDATE shared_files SET deleted_at = NOW() WHERE id=:id")
                .setParameter("id", b).executeUpdate());
        JsonNode list = data(perform(get(attachments(id)), MEMBER, 200));
        assertThat(list.get(0).path("available").asBoolean()).isTrue();
        assertThat(list.get(1).path("available").asBoolean()).isFalse();
        assertThat(list.get(1).path("name").isNull()).isTrue();
        assertThat(errorCode(perform(get(attachments(id) + "/" + b + "/download-url"), MEMBER, 404))).isEqualTo("FILE_SHARING_002");
    }

    // ───────────────────────── スコープ一致（AC-4k・4l・4m） ─────────────────────────

    @Test
    @DisplayName("AC-4k/4l/4m: 別チーム・数値 ID の衝突する組織・本人の PERSONAL のファイルは、双方を見られる人でも非開示で DL 拒否")
    void スコープ不一致は非開示() throws Exception {
        long otherTeam = file(otherTeamFolder, "別チーム.pdf", null, false);
        long colliding = file(collidingOrgFolder, "衝突組織.pdf", null, false);
        long personal = file(authorPersonalFolder, "個人.pdf", null, false);
        long own = file(teamFolder, "自チーム.pdf", null, false);
        // 既存の不整合データ（作成・更新の検査が入る前に保存されたもの）を直接置く
        long id = activity(ActivityStatus.PUBLISHED, ActivityVisibility.MEMBERS_ONLY, AUTHOR,
                List.of(otherTeam, colliding, personal, own), false, null);
        for (long viewer : new long[]{DUAL, AUTHOR}) {
            MvcResult result = perform(get(attachments(id)), viewer, 200);
            JsonNode list = data(result);
            for (int i = 0; i < 3; i++) {
                assertThat(list.get(i).path("available").asBoolean()).as("viewer=%s i=%s", viewer, i).isFalse();
                assertThat(list.get(i).path("name").isNull()).isTrue();
            }
            assertThat(list.get(3).path("name").asText()).isEqualTo("自チーム.pdf");
            assertThat(body(result)).doesNotContain("別チーム").doesNotContain("衝突組織").doesNotContain("個人.pdf");
        }
        for (long fileId : new long[]{otherTeam, colliding, personal}) {
            long viewer = fileId == personal ? AUTHOR : DUAL;
            MvcResult denied = perform(get(attachments(id) + "/" + fileId + "/download-url"), viewer, 404);
            assertThat(errorCode(denied)).isEqualTo("FILE_SHARING_002");
        }
        verify(r2StorageService, never()).generateDownloadUrl(anyString(), any(Duration.class));
    }

    // ───────────────────────── 作成・更新の検査（AC-4n・P1-4） ─────────────────────────

    @Test
    @DisplayName("AC-4n: 作成時に別チーム・PERSONAL・不在のファイルを添付すると 403 ACTIVITY_026 で保存しない")
    void 作成時の他スコープ添付は403() throws Exception {
        long otherTeam = file(otherTeamFolder, "別チーム.pdf", null, false);
        long personal = file(authorPersonalFolder, "個人.pdf", null, false);
        for (long fileId : new long[]{otherTeam, personal, 9_999_999_991L}) {
            long viewer = fileId == personal ? AUTHOR : DUAL;
            MvcResult result = create(viewer, "[" + fileId + "]");
            assertThat(result.getResponse().getStatus()).as("fileId=%s", fileId).isEqualTo(403);
            assertThat(errorCode(result)).isEqualTo("ACTIVITY_026");
        }
        assertThat(countActivities()).isZero();
    }

    @Test
    @DisplayName("AC-4n: 更新時に PERSONAL のファイルを添付すると 403 ACTIVITY_026 で、既存の添付は変わらない")
    void 更新時の他スコープ添付は403() throws Exception {
        long own = file(teamFolder, "自チーム.pdf", null, false);
        long personal = file(authorPersonalFolder, "個人.pdf", null, false);
        long id = activity(ActivityStatus.PUBLISHED, ActivityVisibility.MEMBERS_ONLY, AUTHOR, List.of(own), false, null);
        MvcResult result = update(id, AUTHOR, "[" + own + "," + personal + "]");
        assertThat(result.getResponse().getStatus()).isEqualTo(403);
        assertThat(errorCode(result)).isEqualTo("ACTIVITY_026");
        assertThat(storedAttachments(id)).contains("\"file_ids\":[" + own + "]");
    }

    @Test
    @DisplayName("COMMITTEE 作成: 添付を指定しても添付の検証より先にスコープ認可で 403 COMMON_002（500 にしない・保存しない）")
    void 委員会スコープの作成は添付ありでも403() throws Exception {
        long own = file(teamFolder, "自チーム.pdf", null, false);
        String content = "{\"templateId\":" + templateId + ",\"title\":\"作成試練-" + suffix
                + "\",\"activityDate\":\"2026-12-01\",\"fileIds\":[" + own + "]}";
        MvcResult result = mvc.perform(post("/api/v1/activities").param("scope_type", "COMMITTEE")
                .param("scope_id", teamId.toString()).contentType(MediaType.APPLICATION_JSON).content(content)
                .with(user(Long.toString(AUTHOR)))).andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(403);
        assertThat(errorCode(result)).isEqualTo("COMMON_002");
        long committeeRecords = ((Number) tx.execute(t -> em.createNativeQuery(
                "SELECT COUNT(*) FROM activity_results WHERE scope_type='COMMITTEE' AND scope_id=:id")
                .setParameter("id", teamId).getSingleResult())).longValue();
        assertThat(committeeRecords).isZero();
    }

    @Test
    @DisplayName("COMMITTEE 既存記録: 添付つき更新は 403 COMMON_002、一覧・DL も 500 にせず添付を見せない")
    void 委員会スコープの既存記録は500にしない() throws Exception {
        long own = file(teamFolder, "自チーム.pdf", null, false);
        long id = activity(ActivityStatus.PUBLISHED, ActivityVisibility.MEMBERS_ONLY, AUTHOR, List.of(own), false, null);
        tx.executeWithoutResult(t -> em.createNativeQuery("UPDATE activity_results SET scope_type='COMMITTEE' WHERE id=:id")
                .setParameter("id", id).executeUpdate());

        MvcResult updated = update(id, AUTHOR, "[" + own + "]");
        assertThat(updated.getResponse().getStatus()).as(body(updated)).isEqualTo(403);
        assertThat(errorCode(updated)).isEqualTo("COMMON_002");

        MvcResult listed = mvc.perform(get("/api/v1/activities/" + id + "/attachments")
                .with(user(Long.toString(AUTHOR)))).andReturn();
        assertThat(listed.getResponse().getStatus()).as(body(listed)).isLessThan(500);
        if (listed.getResponse().getStatus() == 200) {
            assertThat(data(listed)).allSatisfy(node -> {
                assertThat(node.get("available").asBoolean()).isFalse();
                assertThat(node.get("name").isNull()).isTrue();
            });
        }
        MvcResult url = mvc.perform(get("/api/v1/activities/" + id + "/attachments/" + own + "/download-url")
                .with(user(Long.toString(AUTHOR)))).andReturn();
        assertThat(url.getResponse().getStatus()).as(body(url)).isIn(403, 404);
        verify(r2StorageService, never()).generateDownloadUrl(anyString(), any(Duration.class));
    }

    @Test
    @DisplayName("P1-4: 作成は 10 件まで成功し、11 件は 400 で保存しない")
    void 作成は10件まで() throws Exception {
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < 11; i++) ids.add(file(teamFolder, "f" + i + ".pdf", null, false));
        MvcResult eleven = create(MEMBER, ids.toString());
        assertThat(eleven.getResponse().getStatus()).isEqualTo(400);
        assertThat(countActivities()).isZero();
        MvcResult ten = create(MEMBER, ids.subList(0, 10).toString());
        assertThat(ten.getResponse().getStatus()).as(body(ten)).isEqualTo(201);
        assertThat(countActivities()).isEqualTo(1);
    }

    @Test
    @DisplayName("P1-4: 更新の fileIds は省略・null で保持、[] で解除、11 件は 400 で変わらない")
    void 更新の省略とnullと空配列() throws Exception {
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < 11; i++) ids.add(file(teamFolder, "u" + i + ".pdf", null, false));
        long id = activity(ActivityStatus.PUBLISHED, ActivityVisibility.MEMBERS_ONLY, AUTHOR, List.of(ids.get(0)), false, null);
        String kept = storedAttachments(id);
        assertThat(update(id, AUTHOR, null).getResponse().getStatus()).isEqualTo(200);
        assertThat(storedAttachments(id)).isEqualTo(kept);
        assertThat(update(id, AUTHOR, "null").getResponse().getStatus()).isEqualTo(200);
        assertThat(storedAttachments(id)).isEqualTo(kept);
        assertThat(update(id, AUTHOR, ids.toString()).getResponse().getStatus()).isEqualTo(400);
        assertThat(storedAttachments(id)).isEqualTo(kept);
        assertThat(update(id, AUTHOR, ids.subList(0, 10).toString()).getResponse().getStatus()).isEqualTo(200);
        assertThat(update(id, AUTHOR, "[]").getResponse().getStatus()).isEqualTo(200);
        assertThat(storedAttachments(id)).isNull();
    }

    @Test
    @DisplayName("P1-4: null 要素・0 以下の ID は 400、重複 ID は 400 ACTIVITY_028 で保存しない")
    void 不正要素と重複は400() throws Exception {
        long a = file(teamFolder, "a.pdf", null, false);
        for (String fileIds : List.of("[" + a + ",null]", "[0]", "[-1]")) {
            MvcResult result = create(MEMBER, fileIds);
            assertThat(result.getResponse().getStatus()).as(fileIds).isEqualTo(400);
        }
        MvcResult duplicated = create(MEMBER, "[" + a + "," + a + "]");
        assertThat(duplicated.getResponse().getStatus()).isEqualTo(400);
        assertThat(errorCode(duplicated)).isEqualTo("ACTIVITY_028");
        assertThat(countActivities()).isZero();
    }

    @Test
    @DisplayName("P1-4: 既存の 11 件以上の保存データは、先頭 10 件（重複・不正要素を除く）だけを一覧と DL の対象にする")
    void 既存の超過データは先頭10件だけ() throws Exception {
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < 12; i++) ids.add(file(teamFolder, "legacy" + i + ".pdf", null, false));
        long id = activity(ActivityStatus.PUBLISHED, ActivityVisibility.MEMBERS_ONLY, ADMIN, null, false, null);
        String raw = "{\"file_ids\":[" + ids.get(0) + "," + ids.get(0) + ",null,-5,"
                + ids.stream().skip(1).map(String::valueOf).collect(Collectors.joining(",")) + "]}";
        tx.executeWithoutResult(t -> em.createNativeQuery("UPDATE activity_results SET attachments=:a WHERE id=:id")
                .setParameter("a", raw).setParameter("id", id).executeUpdate());
        Captured captured = capture(get(attachments(id)), MEMBER);
        JsonNode list = data(captured.result());
        assertThat(list).hasSize(10);
        assertThat(list.get(0).path("fileId").asLong()).isEqualTo(ids.get(0));
        assertThat(list.get(9).path("fileId").asLong()).isEqualTo(ids.get(9));
        assertThat(captured.touching("shared_files")).isLessThanOrEqualTo(1);
        perform(get(attachments(id) + "/" + ids.get(9) + "/download-url"), MEMBER, 200);
        assertThat(errorCode(perform(get(attachments(id) + "/" + ids.get(10) + "/download-url"), MEMBER, 404)))
                .isEqualTo("ACTIVITY_027");
    }

    @Test
    @DisplayName("P2-3: 一覧取得後に添付を解除したら、DL 時に再認可して 404")
    void 解除後のDLは再認可で拒否() throws Exception {
        long a = file(teamFolder, "a.pdf", null, false);
        long id = activity(ActivityStatus.PUBLISHED, ActivityVisibility.MEMBERS_ONLY, AUTHOR, List.of(a), false, null);
        perform(get(attachments(id)), MEMBER, 200);
        assertThat(update(id, AUTHOR, "[]").getResponse().getStatus()).isEqualTo(200);
        assertThat(errorCode(perform(get(attachments(id) + "/" + a + "/download-url"), MEMBER, 404))).isEqualTo("ACTIVITY_027");
    }

    // ───────────────────────── N+1（AC-4h-2・4h-3） ─────────────────────────

    @Test
    @DisplayName("AC-4h-2/4h-3: 同一フォルダの 1 件と 10 件で SQL 数・認可照会（memberships・user_roles）の数が同じで、shared_files の照会は 1 回")
    void 件数に比例しない() throws Exception {
        long single = file(teamFolder, "s.pdf", null, false);
        List<Long> ten = new ArrayList<>();
        for (int i = 0; i < 10; i++) ten.add(file(teamFolder, "t" + i + ".pdf", FileVisibilityRole.MEMBERS_AND_ABOVE, false));
        long one = activity(ActivityStatus.PUBLISHED, ActivityVisibility.MEMBERS_ONLY, ADMIN, List.of(single), false, null);
        long many = activity(ActivityStatus.PUBLISHED, ActivityVisibility.MEMBERS_ONLY, ADMIN, ten, false, null);
        tx.executeWithoutResult(t -> em.createNativeQuery("UPDATE shared_files SET min_visible_role='MEMBERS_AND_ABOVE' WHERE id=:id")
                .setParameter("id", single).executeUpdate());
        capture(get(attachments(one)), MEMBER); // 暖機（初回だけの照会を除く）
        Captured c1 = capture(get(attachments(one)), MEMBER);
        Captured c10 = capture(get(attachments(many)), MEMBER);
        assertThat(data(c10.result())).hasSize(10);
        assertThat(c10.touching("shared_files")).isEqualTo(1);
        assertThat(c10.touching("shared_folders")).isLessThanOrEqualTo(1);
        assertThat(c10.authz()).as("認可照会の回数は件数に比例しない").isEqualTo(c1.authz());
        assertThat(c10.statements().size()).as("SQL 数: 1件=%s 10件=%s", c1.statements().size(), c10.statements().size())
                .isEqualTo(c1.statements().size());
        assertThat(c10.touching("activity_results")).isEqualTo(c1.touching("activity_results"));
    }

    // ───────────────────────── helpers ─────────────────────────

    private record Captured(MvcResult result, List<String> statements) {
        long touching(String table) {
            String needle = table.toLowerCase(Locale.ROOT);
            return statements.stream().map(s -> s.toLowerCase(Locale.ROOT))
                    .filter(s -> s.matches("(?s).*\\b(from|join|update|into)\\s+`?" + needle + "\\b.*")).count();
        }

        long authz() {
            return touching("memberships") + touching("user_roles") + touching("roles");
        }
    }

    private Captured capture(MockHttpServletRequestBuilder request, long viewer) throws Exception {
        try (BoundSqlCapture.Window window = BoundSqlCapture.open()) {
            MvcResult result = mvc.perform(request.with(user(Long.toString(viewer)))).andReturn();
            return new Captured(result, window.statements());
        }
    }

    private MvcResult perform(MockHttpServletRequestBuilder request, long viewer, int expectedStatus) throws Exception {
        MvcResult result = mvc.perform(request.with(user(Long.toString(viewer)))).andReturn();
        assertThat(result.getResponse().getStatus()).as("%s %s", result.getRequest().getRequestURI(), body(result))
                .isEqualTo(expectedStatus);
        return result;
    }

    private MvcResult create(long viewer, String fileIds) throws Exception {
        String content = "{\"templateId\":" + templateId + ",\"title\":\"作成試練-" + suffix
                + "\",\"activityDate\":\"2026-12-01\",\"fileIds\":" + fileIds + "}";
        return mvc.perform(post("/api/v1/activities").param("scope_type", "TEAM").param("scope_id", teamId.toString())
                .contentType(MediaType.APPLICATION_JSON).content(content).with(user(Long.toString(viewer)))).andReturn();
    }

    private MvcResult update(long id, long viewer, String fileIds) throws Exception {
        long version = ((Number) tx.execute(t -> em.createNativeQuery("SELECT version FROM activity_results WHERE id=:id")
                .setParameter("id", id).getSingleResult())).longValue();
        String content = "{\"title\":\"更新試練-" + suffix + "\",\"activityDate\":\"2026-12-01\",\"version\":" + version
                + (fileIds == null ? "" : ",\"fileIds\":" + fileIds) + "}";
        return mvc.perform(put("/api/v1/activities/" + id).contentType(MediaType.APPLICATION_JSON).content(content)
                .with(user(Long.toString(viewer)))).andReturn();
    }

    private long countActivities() {
        return ((Number) tx.execute(t -> em.createNativeQuery(
                "SELECT COUNT(*) FROM activity_results WHERE scope_type='TEAM' AND scope_id=:id")
                .setParameter("id", teamId).getSingleResult())).longValue();
    }

    private String storedAttachments(long id) {
        Object value = tx.execute(t -> em.createNativeQuery("SELECT attachments FROM activity_results WHERE id=:id")
                .setParameter("id", id).getSingleResult());
        return value == null ? null : value.toString().replace(" ", "");
    }

    private static String attachments(long id) {
        return "/api/v1/activities/" + id + "/attachments";
    }

    private String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private JsonNode data(MvcResult result) throws Exception {
        return json.readTree(body(result)).path("data");
    }

    private String errorCode(MvcResult result) throws Exception {
        return json.readTree(body(result)).path("error").path("code").asText();
    }

    private Long team(String slug) {
        return teams.saveAndFlush(TeamEntity.builder().name("添付試練").slug(slug)
                .visibility(TeamEntity.Visibility.PUBLIC).supporterEnabled(true).build()).getId();
    }

    private Long folder(FileScopeType type, Long teamIdValue, Long orgIdValue, Long userIdValue, boolean downloadDisabled) {
        SharedFolderEntity folder = SharedFolderEntity.builder().scopeType(type).teamId(teamIdValue)
                .organizationId(orgIdValue).userId(userIdValue).name("添付試練-" + type + "-" + suffix)
                .downloadDisabled(downloadDisabled).createdBy(ADMIN).build();
        em.persist(folder);
        em.flush();
        return folder.getId();
    }

    /** ファイル・現行バージョン・保存 ACL を用意する（許可側で実際に URL が発行される状態）。 */
    private long file(Long folderId, String name, FileVisibilityRole minRole, boolean downloadDisabled) {
        return tx.execute(t -> {
            SharedFolderEntity folder = em.find(SharedFolderEntity.class, folderId);
            String fileKey = "a45t7/" + folderId + "/" + UUID.randomUUID() + ".pdf";
            SharedFileEntity file = SharedFileEntity.builder().folderId(folderId).name(name).fileKey(fileKey)
                    .fileSize(10L).contentType("application/pdf").minVisibleRole(minRole)
                    .downloadDisabled(downloadDisabled).createdBy(ADMIN).build();
            em.persist(file);
            em.flush();
            SharedFileVersionEntity version = SharedFileVersionEntity.builder().fileId(file.getId()).versionNumber(1)
                    .fileKey(fileKey).fileSize(10L).contentType("application/pdf").uploadedBy(ADMIN).build();
            em.persist(version);
            em.flush();
            StorageAclScope scope = switch (folder.getScopeType()) {
                case TEAM -> StorageAclScope.team(folder.getTeamId());
                case ORGANIZATION -> StorageAclScope.organization(folder.getOrganizationId());
                case PERSONAL -> StorageAclScope.personal(folder.getUserId());
                default -> throw new IllegalStateException();
            };
            StorageAclContentReference parent = new StorageAclContentReference("SHARED_FOLDER", folderId.toString());
            // PERSONAL の保存 ACL は所有者本人のアップロードとして登録する
            long uploader = folder.getScopeType() == FileScopeType.PERSONAL ? folder.getUserId() : ADMIN;
            storageAclService.registerPending(fileKey, uploader, scope, "application/pdf", Duration.ofMinutes(15), parent);
            storageAclService.claimPending(fileKey, uploader, scope, parent,
                    new StorageAclAttachmentBinding("SHARED_FILE_VERSION", version.getId().toString()));
            return file.getId();
        });
    }

    private long activity(ActivityStatus status, ActivityVisibility visibility, long author, List<Long> fileIds,
                          boolean automatic, Long scheduleId) {
        return tx.execute(t -> {
            String attachments = fileIds == null ? null : "{\"file_ids\":" + fileIds.toString().replace(" ", "") + "}";
            ActivityResultEntity entity = ActivityResultEntity.builder().scopeType(ActivityScopeType.TEAM).scopeId(teamId)
                    .createdBy(author).title("添付の記録-" + suffix).activityDate(LocalDate.of(2026, 12, 1))
                    .visibility(visibility).status(status).scheduleId(scheduleId).attachments(attachments)
                    .autoGeneratedFromSchedule(automatic).build();
            em.persist(entity);
            em.flush();
            return entity.getId();
        });
    }

    private long schedule(MinViewRole minViewRole) {
        return tx.execute(t -> {
            ScheduleEntity schedule = ScheduleEntity.builder().title("元予定").teamId(teamId).createdBy(ADMIN)
                    .status(ScheduleStatus.SCHEDULED).eventType(EventType.PRACTICE)
                    .visibility(ScheduleVisibility.MEMBERS_ONLY).minViewRole(minViewRole)
                    .startAt(LocalDateTime.of(2026, 12, 1, 12, 0)).endAt(LocalDateTime.of(2026, 12, 1, 13, 0))
                    .build();
            em.persist(schedule);
            em.flush();
            return schedule.getId();
        });
    }
}
