package com.mannschaft.app.bulletin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.bulletin.entity.BulletinAttachmentEntity;
import com.mannschaft.app.bulletin.entity.BulletinReplyEntity;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.repository.BulletinAttachmentRepository;
import com.mannschaft.app.bulletin.repository.BulletinReplyRepository;
import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.bulletin.service.BulletinAccessGuard;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.mannschaft.app.village.entity.VillageEntity;
import com.mannschaft.app.village.entity.VillageMembershipEntity;
import com.mannschaft.app.village.entity.enums.VillageBulletinVisibility;
import com.mannschaft.app.village.entity.enums.VillageJoinPolicy;
import com.mannschaft.app.village.entity.enums.VillageRole;
import com.mannschaft.app.village.entity.enums.VillageSubjectType;
import com.mannschaft.app.village.entity.enums.VillageType;
import com.mannschaft.app.village.entity.enums.VillageVisibility;
import com.mannschaft.app.village.repository.VillageMembershipRepository;
import com.mannschaft.app.village.repository.VillageRepository;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.test.context.transaction.BeforeTransaction;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261216-0925（添付削除の門）/ CMP-261216-0926（未知 scopeType・不正 priority の 500）/
 * AC-19（一般メンバーが既定カテゴリに投稿できる）の受け入れテスト。
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("掲示板 添付削除の認可と入力 400 化（CMP-261216-0925 / 0926）")
class BulletinAttachmentDeleteAuthorizationIT extends AbstractMySqlIntegrationTest {

    private static final long MISSING_ATTACHMENT_ID = Long.MAX_VALUE - 21;
    private static final long MISSING_TARGET_ID = Long.MAX_VALUE - 22;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private BulletinThreadRepository threadRepository;
    @Autowired private BulletinReplyRepository replyRepository;
    @Autowired private BulletinAttachmentRepository attachmentRepository;
    @Autowired private StorageAclService storageAclService;
    @Autowired private VillageRepository villageRepository;
    @Autowired private VillageMembershipRepository villageMembershipRepository;
    @Autowired private JdbcTemplate jdbc;
    @PersistenceContext private EntityManager em;

    private Long teamId;
    private Long otherTeamId;
    private Long orgId;
    private Long admin;
    private Long deputyWithPermission;
    private Long deputyWithoutPermission;
    private Long author;
    private Long member;
    private Long supporter;
    private Long guest;
    private Long foreignAdmin;
    private Long orgAdmin;
    private Long orgDeputyWithPermission;
    private Long orgDeputyWithoutPermission;
    private Long orgMember;

    private Long threadId;
    private Long replyId;

    @Autowired private PlatformTransactionManager transactionManager;

    @BeforeTransaction
    void createCommittedParents() {
        // 書込み前の PRIMARY 照会でも親を参照できるよう、チーム・組織だけ先に確定する。
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            teamId = team("ATTDEL チーム");
            otherTeamId = team("ATTDEL 他チーム");
            orgId = organization("ATTDEL 組織");
        });
    }

    @AfterTransaction
    void deleteCommittedParents() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            deleteCommittedParent("TEAM", "teams", teamId);
            deleteCommittedParent("TEAM", "teams", otherTeamId);
            deleteCommittedParent("ORGANIZATION", "organizations", orgId);
        });
    }

    private void deleteCommittedParent(String kind, String table, Long id) {
        if (id != null) {
            ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, kind, id);
            em.createNativeQuery("DELETE FROM " + table + " WHERE id = :id").setParameter("id", id).executeUpdate();
        }
    }

    @BeforeEach
    void setUp() {
        admin = teamUser("admin", teamId, "ADMIN", RoleKind.MEMBER);
        deputyWithPermission = teamUser("deputy-mc", teamId, "DEPUTY_ADMIN", RoleKind.MEMBER);
        MembershipTestHelper.grantTeamDeputyPermission(em, deputyWithPermission, teamId, "MANAGE_CONTENT");
        deputyWithoutPermission = teamUser("deputy", teamId, "DEPUTY_ADMIN", RoleKind.MEMBER);
        author = teamUser("author", teamId, null, RoleKind.MEMBER);
        member = teamUser("member", teamId, null, RoleKind.MEMBER);
        supporter = teamUser("supporter", teamId, null, RoleKind.SUPPORTER);
        guest = user("guest");
        MembershipTestHelper.insertUserRole(em, guest, "GUEST", teamId, null);
        foreignAdmin = teamUser("foreign", otherTeamId, "ADMIN", RoleKind.MEMBER);

        orgAdmin = orgUser("org-admin", "ADMIN");
        orgDeputyWithPermission = orgUser("org-deputy-mc", "DEPUTY_ADMIN");
        MembershipTestHelper.grantOrganizationDeputyPermission(em, orgDeputyWithPermission, orgId, "MANAGE_CONTENT");
        orgDeputyWithoutPermission = orgUser("org-deputy", "DEPUTY_ADMIN");
        orgMember = orgUser("org-member", null);

        threadId = thread(ScopeType.TEAM, teamId, null, admin);
        replyId = reply(threadId, admin);
        em.flush();
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    // ───────────── AC-15 本人 ─────────────

    @ParameterizedTest
    @ValueSource(strings = {"THREAD", "REPLY"})
    @DisplayName("AC-15: 本人は所属中に自分の添付を削除でき、使用量が記録される")
    void ac15_本人は所属中に削除できる(String type) throws Exception {
        Long id = attachmentOn(TargetType.valueOf(type), author);

        assertDeleted(author, id);
        assertThat(usageLogCount(id)).isEqualTo(1);
    }

    @Test
    @DisplayName("AC-15: 本人は除名・脱退後も自分の添付を削除できる")
    void ac15_本人は脱退後も削除できる() throws Exception {
        Long id = attachmentOn(TargetType.THREAD, author);
        leave(author);

        assertDeleted(author, id);
    }

    @Test
    @DisplayName("AC-15: 本人は親スレッドが削除済みでも自分の添付（スレッド・返信）を削除できる")
    void ac15_本人は親削除済みでも削除できる() throws Exception {
        Long onThread = attachmentOn(TargetType.THREAD, author);
        Long onReply = attachmentOn(TargetType.REPLY, author);
        softDelete("bulletin_threads", threadId);

        assertDeleted(author, onThread);
        assertDeleted(author, onReply);
    }

    @Test
    @DisplayName("AC-15: 本人は返信が削除済みでも返信の添付を削除できる")
    void ac15_本人は返信削除済みでも削除できる() throws Exception {
        Long id = attachmentOn(TargetType.REPLY, author);
        softDelete("bulletin_replies", replyId);

        assertDeleted(author, id);
    }

    @ParameterizedTest
    @ValueSource(strings = {"THREAD", "REPLY"})
    @DisplayName("AC-15: 本人は親が物理的に不在でも自分の添付を削除できる")
    void ac15_本人は親不在でも削除できる(String type) throws Exception {
        Long id = attachment(TargetType.valueOf(type), MISSING_TARGET_ID, author, StorageAclScope.team(teamId),
                "bulletin/TEAM/" + teamId + "/" + type + "/" + MISSING_TARGET_ID + "/" + UUID.randomUUID());
        leave(author);

        assertDeleted(author, id);
        assertThat(usageLogCount(id)).as("fileKey からスコープを解決して使用量を戻す").isEqualTo(1);
    }

    // ───────────── AC-16 他人（TEAM / ORGANIZATION） ─────────────

    @Test
    @DisplayName("AC-16: TEAM の他人の添付は ADMIN と MANAGE_CONTENT を持つ DEPUTY だけが削除できる")
    void ac16_チームの管理者は削除できる() throws Exception {
        assertDeleted(admin, attachmentOn(TargetType.THREAD, author));
        assertDeleted(deputyWithPermission, attachmentOn(TargetType.REPLY, author));
    }

    @Test
    @DisplayName("AC-16: MANAGE_CONTENT の無い DEPUTY・MEMBER・SUPPORTER は他人の添付を削除できない（403）")
    void ac16_権限なしは403() throws Exception {
        Long id = attachmentOn(TargetType.THREAD, author);
        for (Long actor : List.of(deputyWithoutPermission, member, supporter)) {
            MvcResult result = perform(actor, delete("/api/v1/bulletin/attachments/" + id));
            assertThat(result.getResponse().getStatus()).as("actor=%d", actor).isEqualTo(403);
            assertThat(code(result)).isEqualTo("COMMON_002");
        }
        assertThat(exists(id)).isTrue();
    }

    @Test
    @DisplayName("AC-16（D4）: 本番 seed 相当の既定権限 DEPUTY_ADMIN×MANAGE_CONTENT（is_default=1）があっても、"
            + "権限グループの無い DEPUTY は TEAM・ORG とも他人の添付を削除できない（403）。スレッド削除と同じ判定")
    void ac16_既定権限だけのDEPUTYは403() throws Exception {
        // 試験用 DB は flyway 無効（ddl-auto create）で role_permissions が空のため、本番 V70.017 の既定行を入れて再現する。
        // テストのトランザクションごと巻き戻るので、ほかの IT へ漏れない。
        grantDefaultRolePermission("DEPUTY_ADMIN", BulletinAccessGuard.MANAGE_CONTENT);
        Long teamAttachment = attachmentOn(TargetType.THREAD, author);
        Long orgThread = thread(ScopeType.ORGANIZATION, orgId, null, orgAdmin);
        Long orgAttachment = attachment(TargetType.THREAD, orgThread, orgMember, StorageAclScope.organization(orgId));

        for (Long[] actorAndAttachment : List.of(
                new Long[] {deputyWithoutPermission, teamAttachment},
                new Long[] {orgDeputyWithoutPermission, orgAttachment})) {
            MvcResult result = perform(actorAndAttachment[0],
                    delete("/api/v1/bulletin/attachments/" + actorAndAttachment[1]));
            assertThat(result.getResponse().getStatus()).as("actor=%d", actorAndAttachment[0]).isEqualTo(403);
            assertThat(code(result)).isEqualTo("COMMON_002");
            assertThat(exists(actorAndAttachment[1])).isTrue();
        }
        // 権限グループで明示的に付与された DEPUTY は従来どおり削除できる
        assertDeleted(deputyWithPermission, teamAttachment);
        assertDeleted(orgDeputyWithPermission, orgAttachment);
    }

    @Test
    @DisplayName("AC-16: GUEST（所属なし）は他人の添付を削除できず、不在と同じ 404")
    void ac16_ゲストは拒否() throws Exception {
        Long id = attachmentOn(TargetType.THREAD, author);

        assertSameAsMissing(guest, id);
    }

    @Test
    @DisplayName("AC-16: ORG も ADMIN・MANAGE_CONTENT を持つ DEPUTY だけが他人の添付を削除できる")
    void ac16_組織() throws Exception {
        Long orgThread = thread(ScopeType.ORGANIZATION, orgId, null, orgAdmin);
        Long byMember1 = attachment(TargetType.THREAD, orgThread, orgMember, StorageAclScope.organization(orgId));
        for (Long actor : List.of(orgDeputyWithoutPermission, orgUser("org-other", null))) {
            MvcResult result = perform(actor, delete("/api/v1/bulletin/attachments/" + byMember1));
            assertThat(result.getResponse().getStatus()).isEqualTo(403);
        }
        assertDeleted(orgAdmin, byMember1);
        assertDeleted(orgDeputyWithPermission,
                attachment(TargetType.THREAD, orgThread, orgMember, StorageAclScope.organization(orgId)));
    }

    // ───────────── AC-17 本人以外の不在同一性 ─────────────

    @ParameterizedTest
    @ValueSource(strings = {"THREAD", "REPLY"})
    @DisplayName("AC-17: 他テナントの ADMIN には実在する添付も不在と同じ 404 BULLETIN_007")
    void ac17_他テナントは不在と同一(String type) throws Exception {
        assertSameAsMissing(foreignAdmin, attachmentOn(TargetType.valueOf(type), author));
    }

    @Test
    @DisplayName("AC-17: 脱退した管理者でない第三者には不在と同じ 404")
    void ac17_脱退した第三者は不在と同一() throws Exception {
        Long id = attachmentOn(TargetType.THREAD, author);
        leave(member);

        assertSameAsMissing(member, id);
    }

    @ParameterizedTest
    @ValueSource(strings = {"THREAD", "REPLY"})
    @DisplayName("AC-17: 親スレッドが削除済みなら ADMIN でも他人の添付は不在と同じ 404")
    void ac17_親削除済みは不在と同一(String type) throws Exception {
        Long id = attachmentOn(TargetType.valueOf(type), author);
        softDelete("bulletin_threads", threadId);

        assertSameAsMissing(admin, id);
    }

    @Test
    @DisplayName("AC-17: 返信が削除済みなら ADMIN でも返信の添付は不在と同じ 404")
    void ac17_返信削除済みは不在と同一() throws Exception {
        Long id = attachmentOn(TargetType.REPLY, author);
        softDelete("bulletin_replies", replyId);

        assertSameAsMissing(admin, id);
    }

    @ParameterizedTest
    @ValueSource(strings = {"THREAD", "REPLY"})
    @DisplayName("AC-17: 親が不在（対象なし）なら不在と同じ 404（BULLETIN_025 を出さない）")
    void ac17_親不在は不在と同一(String type) throws Exception {
        Long id = attachment(TargetType.valueOf(type), MISSING_TARGET_ID, author, StorageAclScope.team(teamId));

        assertSameAsMissing(admin, id);
    }

    // ───────────── AC-18 PERSONAL / VILLAGE（固有資格の回帰） ─────────────

    @Test
    @DisplayName("AC-18: PERSONAL は掲示板の所有者が他人の添付を削除でき、第三者は不在と同じ 404、作成者は自分の添付を削除できる")
    void ac18_個人() throws Exception {
        Long owner = user("personal-owner");
        Long writer = user("personal-writer");
        Long stranger = user("personal-stranger");
        Long personalThread = thread(ScopeType.PERSONAL, owner, null, owner);
        Long byWriter = attachment(TargetType.THREAD, personalThread, writer, StorageAclScope.personal(writer));
        Long byWriter2 = attachment(TargetType.THREAD, personalThread, writer, StorageAclScope.personal(writer));

        assertSameAsMissing(stranger, byWriter);
        assertDeleted(owner, byWriter);
        assertDeleted(writer, byWriter2);
    }

    @Test
    @DisplayName("AC-18: VILLAGE は村モデレーターが他人の添付を削除でき、村人は 403、非村人は不在と同じ 404、退村した本人は削除できる")
    void ac18_村() throws Exception {
        Long headman = user("headman");
        Long villager = user("villager");
        Long writer = user("writer");
        Long outsider = user("outsider");
        VillageEntity village = villageRepository.save(VillageEntity.builder()
                .slug("attdel-" + UUID.randomUUID().toString().substring(0, 8))
                .name("ATTDEL 村")
                .type(VillageType.COMMUNITY)
                .joinPolicy(VillageJoinPolicy.FREE)
                .visibility(VillageVisibility.PUBLIC)
                .bulletinVisibility(VillageBulletinVisibility.MEMBERS_ONLY)
                .build());
        villageMember(village, headman, VillageRole.HEADMAN);
        villageMember(village, villager, VillageRole.VILLAGER);
        Long villageThread = threadRepository.save(BulletinThreadEntity.builder()
                .scopeType(ScopeType.VILLAGE).scopeId(0L).scopeVillageId(village.getId())
                .authorId(headman).title("村").body("村本文")
                .priority(Priority.INFO).readTrackingMode(ReadTrackingMode.COUNT_ONLY).build()).getId();
        Long first = attachment(TargetType.THREAD, villageThread, writer, StorageAclScope.village(village.getId()));
        Long second = attachment(TargetType.THREAD, villageThread, writer, StorageAclScope.village(village.getId()));

        MvcResult forbidden = perform(villager, delete("/api/v1/bulletin/attachments/" + first));
        assertThat(forbidden.getResponse().getStatus()).isEqualTo(403);
        assertSameAsMissing(outsider, first);
        assertDeleted(headman, first);
        // writer は村人ではない（退村済み相当）が自分の添付は消せる
        assertDeleted(writer, second);
    }

    // ───────────── AC-19 一般メンバーの投稿 ─────────────

    @ParameterizedTest
    @ValueSource(strings = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-19: 既定のカテゴリ設定なら MANAGE 系権限の無い MEMBER がスレッドと返信を投稿できる")
    void ac19_一般メンバーは投稿できる(String scope) throws Exception {
        boolean team = "TEAM".equals(scope);
        String base = "/api/v1/" + (team ? "teams/" + teamId : "organizations/" + orgId) + "/bulletin";
        Long manager = team ? admin : orgAdmin;
        Long poster = team ? author : orgMember;

        MvcResult category = perform(manager, json(post(base + "/categories"), Map.of("name", "既定カテゴリ")));
        assertThat(category.getResponse().getStatus()).isEqualTo(201);
        long categoryId = body(category).path("data").path("id").asLong();
        assertThat(body(category).path("data").path("postMinRole").asText()).isEqualTo("MEMBER");

        MvcResult thread = perform(poster, json(post(base + "/threads"),
                Map.of("categoryId", categoryId, "title", "一般の投稿", "body", "本文")));
        assertThat(thread.getResponse().getStatus()).as(thread.getResponse().getContentAsString()).isEqualTo(201);
        long newThread = body(thread).path("data").path("id").asLong();

        MvcResult reply = perform(poster, json(post(base + "/threads/" + newThread + "/replies"),
                Map.of("body", "返信")));
        assertThat(reply.getResponse().getStatus()).as(reply.getResponse().getContentAsString()).isEqualTo(201);
    }

    // ───────────── AC-20 500 の 400 化 ─────────────

    @ParameterizedTest
    @ValueSource(strings = {"threads", "categories", "archive/folders", "archive/threads"})
    @DisplayName("AC-20: スコープ付き API の未知 scopeType は 400 COMMON_001（500 にしない）")
    void ac20_未知scopeTypeは400(String path) throws Exception {
        MvcResult result = perform(admin, get("/api/v1/unknown/" + teamId + "/bulletin/" + path));

        assertThat(result.getResponse().getStatus()).isEqualTo(400);
        assertThat(code(result)).isEqualTo("COMMON_001");
    }

    @Test
    @DisplayName("AC-20: 未知 scopeType は返信一覧・既読化でも 400 COMMON_001")
    void ac20_返信と既読も400() throws Exception {
        for (MockHttpServletRequestBuilder request : List.of(
                get("/api/v1/unknown/" + teamId + "/bulletin/threads/" + threadId + "/replies"),
                post("/api/v1/unknown/" + teamId + "/bulletin/threads/" + threadId + "/read-status"))) {
            MvcResult result = perform(admin, request);
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(code(result)).isEqualTo("COMMON_001");
        }
    }

    @Test
    @DisplayName("AC-20: 単数形・複数形の scopeType は現行どおり受理する（PERSONAL は単数形のみ）")
    void ac20_有効なscopeTypeの回帰() throws Exception {
        for (String path : List.of("teams/" + teamId, "team/" + teamId)) {
            assertThat(perform(admin, get("/api/v1/" + path + "/bulletin/threads")).getResponse().getStatus())
                    .as(path).isEqualTo(200);
        }
        for (String path : List.of("organizations/" + orgId, "organization/" + orgId)) {
            assertThat(perform(orgAdmin, get("/api/v1/" + path + "/bulletin/threads")).getResponse().getStatus())
                    .as(path).isEqualTo(200);
        }
        assertThat(perform(admin, get("/api/v1/personal/" + admin + "/bulletin/threads")).getResponse().getStatus())
                .isEqualTo(200);
        assertThat(perform(admin, get("/api/v1/personals/" + admin + "/bulletin/threads")).getResponse().getStatus())
                .isEqualTo(400);
    }

    @Test
    @DisplayName("AC-20: グローバル Controller の既存の 400 応答は維持する")
    void ac20_グローバルの既存400() throws Exception {
        for (String path : List.of("categories", "threads")) {
            MvcResult result = perform(admin, get("/api/v1/bulletin/" + path)
                    .param("scope_type", "unknown").param("scope_id", String.valueOf(teamId)));
            assertThat(result.getResponse().getStatus()).as(path).isEqualTo(400);
            assertThat(code(result)).isEqualTo("COMMON_001");
        }
    }

    @Test
    @DisplayName("AC-20: priority の null・空文字・空白・21文字は DTO 検証で 400")
    void ac20_priorityのDTO検証() throws Exception {
        Map<String, Object> nullBody = new LinkedHashMap<>();
        nullBody.put("priority", null);
        for (Map<String, Object> body : List.of(nullBody, Map.<String, Object>of("priority", ""),
                Map.<String, Object>of("priority", "   "), Map.<String, Object>of("priority", "A".repeat(21)))) {
            MvcResult result = changePriority(admin, body);
            assertThat(result.getResponse().getStatus()).as("body=%s", body).isEqualTo(400);
        }
    }

    @Test
    @DisplayName("AC-20: 20文字の未知 enum は管理資格ありなら 400 COMMON_001")
    void ac20_未知enumは400() throws Exception {
        MvcResult result = changePriority(admin, Map.of("priority", "A".repeat(20)));

        assertThat(result.getResponse().getStatus()).isEqualTo(400);
        assertThat(code(result)).isEqualTo("COMMON_001");
    }

    @Test
    @DisplayName("AC-20: 正常な enum は管理資格ありなら 200 で更新する")
    void ac20_正常enumは200() throws Exception {
        MvcResult result = changePriority(admin, Map.of("priority", "IMPORTANT"));

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(result).path("data").path("priority").asText()).isEqualTo("IMPORTANT");
    }

    @Test
    @DisplayName("AC-20: 未知 enum でも管理資格が無ければ既存の管理資格判定（403）のまま")
    void ac20_権限なしは403() throws Exception {
        MvcResult result = changePriority(member, Map.of("priority", "A".repeat(20)));

        assertThat(result.getResponse().getStatus()).isEqualTo(403);
        assertThat(code(result)).isEqualTo("COMMON_002");
    }

    // ───────────── 補助 ─────────────

    private MvcResult changePriority(Long actor, Map<String, Object> body) throws Exception {
        return perform(actor, json(patch("/api/v1/bulletin/threads/" + threadId + "/priority"), body));
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder builder, Object body) throws Exception {
        return builder.contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body));
    }

    private MvcResult perform(Long actor, MockHttpServletRequestBuilder request) throws Exception {
        em.flush();
        em.clear();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(String.valueOf(actor), null, List.of()));
        return mockMvc.perform(request).andReturn();
    }

    private JsonNode body(MvcResult result) throws Exception {
        String text = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        return text.isBlank() ? mapper.createObjectNode() : mapper.readTree(text);
    }

    private String code(MvcResult result) throws Exception {
        return body(result).path("error").path("code").asText();
    }

    private void assertDeleted(Long actor, Long attachmentId) throws Exception {
        MvcResult result = perform(actor, delete("/api/v1/bulletin/attachments/" + attachmentId));
        assertThat(result.getResponse().getStatus())
                .as(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(204);
        assertThat(exists(attachmentId)).isFalse();
    }

    /** 実在添付への応答が、不在添付 ID への応答とステータス・コード・メッセージまで一致し、行が残ること。 */
    private void assertSameAsMissing(Long actor, Long attachmentId) throws Exception {
        MvcResult real = perform(actor, delete("/api/v1/bulletin/attachments/" + attachmentId));
        MvcResult missing = perform(actor, delete("/api/v1/bulletin/attachments/" + MISSING_ATTACHMENT_ID));
        assertThat(real.getResponse().getStatus()).isEqualTo(404);
        assertThat(missing.getResponse().getStatus()).isEqualTo(404);
        assertThat(code(real)).isEqualTo("BULLETIN_007").isEqualTo(code(missing));
        assertThat(body(real).path("error").path("message").asText())
                .isEqualTo(body(missing).path("error").path("message").asText());
        assertThat(exists(attachmentId)).isTrue();
    }

    private boolean exists(Long attachmentId) {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM bulletin_attachments WHERE id = :id")
                .setParameter("id", attachmentId).getSingleResult()).longValue() == 1;
    }

    private long usageLogCount(Long attachmentId) {
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM storage_usage_logs "
                        + "WHERE reference_type = 'bulletin_attachments' AND reference_id = :id AND action = 'DELETE'")
                .setParameter("id", attachmentId).getSingleResult()).longValue();
    }

    /**
     * 本番 seed（V70.017）と同じ「ロールの既定権限」行を入れる。test スキーマには本番の UNIQUE (role_id, permission_id)
     * が無いので、無いときだけ入れ、既定フラグは UPDATE で揃える（AdminScopeControllersAuthzContractIT と同じ作法）。
     */
    private void grantDefaultRolePermission(String roleName, String permissionName) {
        com.mannschaft.app.support.test.RoleSeedSupport.ensureCanonical(em, roleName);
        Long roleId = ((Number) em.createNativeQuery("SELECT id FROM roles WHERE name = :n")
                .setParameter("n", roleName).getSingleResult()).longValue();
        em.createNativeQuery("INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                        + "SELECT :n, :n, 'TEAM', NOW(6), NOW(6) FROM DUAL "
                        + "WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = :n)")
                .setParameter("n", permissionName).executeUpdate();
        Long permissionId = ((Number) em.createNativeQuery("SELECT id FROM permissions WHERE name = :n")
                .setParameter("n", permissionName).getSingleResult()).longValue();
        em.createNativeQuery("INSERT INTO role_permissions (role_id, permission_id, is_default, created_at) "
                        + "SELECT :r, :p, 1, NOW(6) FROM DUAL WHERE NOT EXISTS "
                        + "(SELECT 1 FROM role_permissions WHERE role_id = :r AND permission_id = :p)")
                .setParameter("r", roleId).setParameter("p", permissionId).executeUpdate();
        em.createNativeQuery("UPDATE role_permissions SET is_default = 1 WHERE role_id = :r AND permission_id = :p")
                .setParameter("r", roleId).setParameter("p", permissionId).executeUpdate();
    }

    private void leave(Long userId) {
        em.flush();
        em.createNativeQuery("UPDATE memberships SET left_at = NOW(), leave_reason = 'SELF' WHERE user_id = :uid")
                .setParameter("uid", userId).executeUpdate();
    }

    private void softDelete(String table, Long id) {
        em.flush();
        em.createNativeQuery("UPDATE " + table + " SET deleted_at = NOW() WHERE id = :id")
                .setParameter("id", id).executeUpdate();
        em.clear();
    }

    private Long attachmentOn(TargetType type, Long createdBy) {
        return attachment(type, type == TargetType.THREAD ? threadId : replyId, createdBy,
                StorageAclScope.team(teamId));
    }

    private Long attachment(TargetType type, Long targetId, Long createdBy, StorageAclScope scope) {
        return attachment(type, targetId, createdBy, scope,
                "bulletin/attdel/" + UUID.randomUUID() + ".png");
    }

    private Long attachment(TargetType type, Long targetId, Long createdBy, StorageAclScope scope, String fileKey) {
        Long id = attachmentRepository.save(BulletinAttachmentEntity.builder()
                .targetType(type).targetId(targetId).fileKey(fileKey)
                .originalFilename("attdel.png").fileSize(128L).contentType("image/png")
                .createdBy(createdBy).build()).getId();
        StorageAclContentReference parent = new StorageAclContentReference("BULLETIN_THREAD",
                String.valueOf(targetId));
        String quotaType = scope.type().name();
        boolean byScope = "TEAM".equals(quotaType) || "ORGANIZATION".equals(quotaType);
        BulletinAttachmentQuotaSeed.ensureSubscription(jdbc, byScope ? quotaType : "PERSONAL",
                byScope ? Long.valueOf(scope.scopeKey()) : createdBy);
        // PERSONAL 掲示板は所有者のスコープから使用量を引く
        if ("PERSONAL".equals(quotaType)) {
            BulletinThreadEntity target = threadRepository.findById(targetId).orElseThrow();
            BulletinAttachmentQuotaSeed.ensureSubscription(jdbc, "PERSONAL", target.getScopeId());
        }
        storageAclService.registerPending(fileKey, createdBy, scope, "image/png", Duration.ofMinutes(5), parent);
        storageAclService.claimPending(fileKey, createdBy, scope, parent,
                new StorageAclAttachmentBinding("BULLETIN_ATTACHMENT", String.valueOf(id)));
        return id;
    }

    private Long thread(ScopeType scopeType, Long scopeId, Long categoryId, Long authorId) {
        return threadRepository.save(BulletinThreadEntity.builder()
                .categoryId(categoryId).scopeType(scopeType).scopeId(scopeId).authorId(authorId)
                .title("ATTDEL").body("ATTDEL 本文")
                .priority(Priority.INFO).readTrackingMode(ReadTrackingMode.COUNT_ONLY).build()).getId();
    }

    private Long reply(Long thread, Long authorId) {
        return replyRepository.save(BulletinReplyEntity.builder()
                .threadId(thread).authorId(authorId).body("返信").build()).getId();
    }

    private void villageMember(VillageEntity village, Long userId, VillageRole role) {
        villageMembershipRepository.save(VillageMembershipEntity.builder()
                .villageId(village.getId())
                .subjectType(VillageSubjectType.USER)
                .subjectId(userId)
                .role(role)
                .joinedAt(java.time.LocalDateTime.now())
                .build());
    }

    private Long teamUser(String label, Long team, String role, RoleKind kind) {
        Long id = user(label);
        MembershipTestHelper.insertMembership(em, id, com.mannschaft.app.membership.domain.ScopeType.TEAM, team, kind);
        if (role != null) {
            MembershipTestHelper.insertUserRole(em, id, role, team, null);
        }
        return id;
    }

    private Long orgUser(String label, String role) {
        Long id = user(label);
        MembershipTestHelper.insertMembership(em, id,
                com.mannschaft.app.membership.domain.ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        if (role != null) {
            MembershipTestHelper.insertUserRole(em, id, role, null, orgId);
        }
        return id;
    }

    private Long user(String label) {
        String email = "attdel-" + label + "-" + UUID.randomUUID() + "@example.com";
        var columns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, "
                                + "status, is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, locale, timezone, "
                                + "reporting_restricted, follow_list_visibility, care_notification_enabled, "
                                + "offline_only, created_at, updated_at) VALUES (:e, :l, 'ATTDEL', 'テスト', "
                                + "'ATTDEL', 'ACTIVE', 1, 1, 1, 'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, "
                                + "'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("e", columns.ciphertext())
                .setParameter("l", columns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long team(String name) {
        String unique = name + " " + UUID.randomUUID().toString().substring(0, 8);
        em.createNativeQuery("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                        + "created_at, updated_at) VALUES (:name, 'PUBLIC', 1, 0, 0, "
                        + "CONCAT('att-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", unique).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", unique).getSingleResult()).longValue();
    }

    private Long organization(String name) {
        String unique = name + " " + UUID.randomUUID().toString().substring(0, 8);
        em.createNativeQuery("INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                        + "supporter_enabled, version, slug, created_at, updated_at) VALUES (:name, 'OTHER', 'PUBLIC', "
                        + "'NONE', 1, 0, CONCAT('atto-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", unique).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE name = :name")
                .setParameter("name", unique).getSingleResult()).longValue();
    }
}
