package com.mannschaft.app.circulation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.circulation.entity.CirculationAttachmentEntity;
import com.mannschaft.app.circulation.entity.CirculationDocumentEntity;
import com.mannschaft.app.circulation.entity.CirculationRecipientEntity;
import com.mannschaft.app.circulation.repository.CirculationAttachmentRepository;
import com.mannschaft.app.circulation.repository.CirculationDocumentRepository;
import com.mannschaft.app.circulation.repository.CirculationRecipientRepository;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261227-0758 の試練（回覧の添付の presign → PUT → 登録 → 削除）の共通の土台。
 *
 * <p>実 MySQL・実 Security フィルタ・実 Controller を通し、外部の保存先だけを {@link InMemoryObjectStorage} に
 * 置き換える。データは本番と同じくコミットして見せる（テスト全体をトランザクションで包むと、保存先への
 * 問い合わせの間にトランザクションが無いこと・別スレッドとの競合を観測できない）。作った行は後始末する。</p>
 */
abstract class AbstractCirculationAttachmentFlowIT extends AbstractMySqlIntegrationTest {

    static final long MB = 1024L * 1024L;
    static final long MAX_FILE_SIZE = 20 * MB;
    static final long MAX_TOTAL_SIZE = 50 * MB;
    static final String PDF = "application/pdf";

    private static final String ATTACHMENTS = "/api/v1/circulations/{documentId}/attachments";
    private static final long PLAN_BYTES = 1024 * MB;

    @Autowired protected MockMvc mockMvc;
    @Autowired protected JdbcTemplate jdbc;
    @Autowired protected PlatformTransactionManager transactionManager;
    @Autowired private CirculationDocumentRepository documentRepository;
    @Autowired private CirculationRecipientRepository recipientRepository;
    @Autowired private CirculationAttachmentRepository attachmentRepository;
    @Autowired private StorageAclService storageAclService;
    @PersistenceContext protected EntityManager em;

    /** 外部の保存先だけを置き換える（フィールド名も含めて既存 IT と同じ構成キー）。 */
    @MockitoBean
    private R2StorageService r2StorageService;

    protected final ObjectMapper json = new ObjectMapper();
    protected InMemoryObjectStorage storage;

    private final List<Long> userIds = new ArrayList<>();
    private final List<Scope> scopes = new ArrayList<>();
    private final List<Long> documentIds = new ArrayList<>();
    private final List<Long> subscriptionIds = new ArrayList<>();
    private final List<Long> planIds = new ArrayList<>();

    /** チームまたは組織と、その登場人物（全員コミット済み）。 */
    record Scope(String type, Long id, Long creator, Long admin, Long deputy, Long recipient, Long member,
                 Long subscriptionId, Long planId) {
        boolean isTeam() {
            return "TEAM".equals(type);
        }
    }

    /** 応答。 */
    record Response(int status, String body) {
    }

    /** アップロード済みで未登録のファイル。 */
    record Pending(String fileKey, String content, long size, String contentType) {
    }

    /** 回覧1件について「増えていない・変わっていない」を比べるための DB の状態。 */
    record DbState(String status, boolean deleted, int attachmentCount, List<Long> attachmentIds,
                   Map<String, String> acls, long usedBytes, int fileCount, long usageLogs) {
    }

    @BeforeEach
    void installStorage() {
        storage = new InMemoryObjectStorage();
        storage.install(r2StorageService);
    }

    @AfterEach
    void cleanUpFlow() {
        for (Long documentId : documentIds) {
            jdbc.update("DELETE FROM storage_acls WHERE parent_content_reference_type = 'CIRCULATION_DOCUMENT' "
                    + "AND parent_content_reference_key = ?", documentId.toString());
            jdbc.update("DELETE FROM circulation_attachments WHERE document_id = ?", documentId);
            jdbc.update("DELETE FROM circulation_recipients WHERE document_id = ?", documentId);
            jdbc.update("DELETE FROM circulation_documents WHERE id = ?", documentId);
        }
        for (Long subscriptionId : subscriptionIds) {
            jdbc.update("DELETE FROM storage_usage_logs WHERE subscription_id = ?", subscriptionId);
            jdbc.update("DELETE FROM storage_subscriptions WHERE id = ?", subscriptionId);
        }
        planIds.forEach(id -> jdbc.update("DELETE FROM storage_plans WHERE id = ?", id));
        for (Long userId : userIds) {
            jdbc.update("DELETE FROM user_roles WHERE user_id = ?", userId);
            jdbc.update("DELETE FROM memberships WHERE user_id = ?", userId);
            jdbc.update("DELETE FROM users WHERE id = ?", userId);
        }
        for (Scope scope : scopes) {
            jdbc.update("DELETE FROM " + (scope.isTeam() ? "teams" : "organizations") + " WHERE id = ?", scope.id());
        }
    }

    // ─── 登場人物・データ ───────────────────────────

    /** チーム（TEAM）または組織（ORGANIZATION）と、作成者・管理者・副管理者・一般メンバー2人・容量の契約を置く。 */
    protected Scope newScope(String type) {
        Scope scope = inTx(() -> {
            String slug = "c0758-" + UUID.randomUUID().toString().substring(0, 12);
            Long id = "TEAM".equals(type)
                    ? insert("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                            + "created_at, updated_at) VALUES ('0758 チーム', 'PUBLIC', 1, 0, 0, '" + slug
                            + "', NOW(), NOW())")
                    : insert("INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                            + "supporter_enabled, version, slug, created_at, updated_at) VALUES ('0758 組織', 'OTHER', "
                            + "'PUBLIC', 'NONE', 1, 0, '" + slug + "', NOW(), NOW())");
            Long planId = insert("INSERT INTO storage_plans (name, scope_level, included_bytes, max_bytes, "
                    + "price_monthly, price_per_extra_gb, is_default, sort_order, created_at, updated_at) VALUES "
                    + "('0758 容量', '" + type + "', " + PLAN_BYTES + ", NULL, 0, NULL, FALSE, 99, NOW(), NOW())");
            planIds.add(planId);
            Long subscriptionId = insert("INSERT INTO storage_subscriptions (scope_type, scope_id, plan_id, "
                    + "used_bytes, file_count, created_at, updated_at) VALUES ('" + type + "', " + id + ", " + planId
                    + ", 100000, 7, NOW(), NOW())");
            subscriptionIds.add(subscriptionId);
            Scope created = new Scope(type, id, newUser(), newUser(), newUser(), newUser(), newUser(),
                    subscriptionId, planId);
            for (Long userId : List.of(created.creator(), created.admin(), created.deputy(), created.recipient(),
                    created.member())) {
                joinScope(created, userId);
            }
            grantRole(created, created.admin(), "ADMIN");
            grantRole(created, created.deputy(), "DEPUTY_ADMIN");
            return created;
        });
        scopes.add(scope);
        return scope;
    }

    protected Long newUser() {
        String email = "c0758-" + UUID.randomUUID() + "@example.com";
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery("INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, "
                        + "display_name, status, is_searchable, handle_searchable, contact_approval_required, "
                        + "online_visibility, dm_receive_from, encryption_key_version, locale, timezone, "
                        + "reporting_restricted, follow_list_visibility, care_notification_enabled, offline_only, "
                        + "created_at, updated_at) VALUES (:email, :lookup, '回覧', 'テスト', '回覧 テスト', 'ACTIVE', "
                        + "1, 1, 1, 'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("lookup", emailColumns.lookup())
                .executeUpdate();
        Long id = MembershipTestHelper.findUserIdByEmail(em, email);
        userIds.add(id);
        return id;
    }

    protected void joinScope(Scope scope, Long userId) {
        MembershipTestHelper.insertMembership(em, userId, ScopeType.valueOf(scope.type()), scope.id(),
                RoleKind.MEMBER);
    }

    protected void grantRole(Scope scope, Long userId, String role) {
        MembershipTestHelper.insertUserRole(em, userId, role, scope.isTeam() ? scope.id() : null,
                scope.isTeam() ? null : scope.id());
    }

    protected void leaveScope(Scope scope, Long userId) {
        jdbc.update("UPDATE memberships SET left_at = NOW() WHERE user_id = ? AND scope_type = ? AND scope_id = ?",
                userId, scope.type(), scope.id());
    }

    /** {@code createdBy} が作り、{@code recipientIds} をあて先に持つ回覧。 */
    protected Long newDocument(Scope scope, CirculationStatus status, Long createdBy, Long... recipientIds) {
        Long documentId = inTx(() -> {
            Long id = documentRepository.save(CirculationDocumentEntity.builder()
                    .scopeType(scope.type()).scopeId(scope.id()).createdBy(createdBy)
                    .title("0758 回覧").body("本文").status(status)
                    .totalRecipientCount(recipientIds.length).build()).getId();
            for (Long recipientId : recipientIds) {
                recipientRepository.save(CirculationRecipientEntity.builder()
                        .documentId(id).userId(recipientId).build());
            }
            return id;
        });
        documentIds.add(documentId);
        return documentId;
    }

    protected Long newDraft(Scope scope) {
        return newDocument(scope, CirculationStatus.DRAFT, scope.creator(), scope.recipient());
    }

    /** 使用量に計上されていない過去の添付（行・束縛済み ACL・実体だけがある）を直接置く。 */
    protected Long seedLegacyAttachment(Scope scope, Long documentId, long size) {
        return inTx(() -> {
            String fileKey = "circulation/" + scope.type() + "/" + scope.id() + "/" + documentId + "/"
                    + UUID.randomUUID();
            Long attachmentId = attachmentRepository.save(CirculationAttachmentEntity.builder()
                    .documentId(documentId).fileKey(fileKey).originalFilename("過去の議事録.pdf")
                    .fileSize(size).mimeType(PDF).build()).getId();
            storageAclService.registerClaimed(List.of(new StorageAclService.ClaimedRegistration(fileKey,
                    scope.creator(), aclScope(scope), PDF, parent(documentId),
                    new StorageAclAttachmentBinding("CIRCULATION_ATTACHMENT", attachmentId.toString()))));
            jdbc.update("UPDATE circulation_documents SET attachment_count = attachment_count + 1 WHERE id = ?",
                    documentId);
            storage.put(fileKey, "過去", size);
            return attachmentId;
        });
    }

    /**
     * presign を済ませて PUT した状態を直接作る（presign 側の検証で止まる値・期限切れなどを登録側で試すため）。
     * 保留 ACL の持ち主・スコープ・親・形式は presign が作るものと同じ。
     */
    protected Pending uploaded(Scope scope, Long documentId, Long ownerId, String contentType, long size) {
        String fileKey = "tmp/circulation/" + scope.type() + "/" + scope.id() + "/" + documentId + "/"
                + UUID.randomUUID();
        inTx(() -> {
            storageAclService.registerPending(fileKey, ownerId, aclScope(scope), contentType, Duration.ofMinutes(15),
                    parent(documentId));
            return null;
        });
        String content = "中身-" + fileKey;
        storage.put(fileKey, content, size);
        return new Pending(fileKey, content, size, contentType);
    }

    private static StorageAclScope aclScope(Scope scope) {
        return scope.isTeam() ? StorageAclScope.team(scope.id()) : StorageAclScope.organization(scope.id());
    }

    private static StorageAclContentReference parent(Long documentId) {
        return new StorageAclContentReference("CIRCULATION_DOCUMENT", documentId.toString());
    }

    /** 確定キーが、この一時キーの {@code tmp/} を除いた下の、試行ごとの UUID であること。 */
    protected static void assertConfirmedKeyOf(String temporaryKey, String confirmedKey) {
        assertThat(temporaryKey).startsWith("tmp/");
        assertThat(confirmedKey).matches(
                Pattern.quote(temporaryKey.substring("tmp/".length()) + "/") + "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    }

    protected void setPlanBytes(Scope scope, long includedBytes) {
        jdbc.update("UPDATE storage_plans SET included_bytes = ? WHERE id = ?", includedBytes, scope.planId());
    }

    protected long usedBytes(Scope scope) {
        return jdbc.queryForObject("SELECT used_bytes FROM storage_subscriptions WHERE id = ?", Long.class,
                scope.subscriptionId());
    }

    protected DbState state(Scope scope, Long documentId) {
        Map<String, String> acls = new TreeMap<>();
        jdbc.query("SELECT file_key, status FROM storage_acls WHERE parent_content_reference_type = "
                        + "'CIRCULATION_DOCUMENT' AND parent_content_reference_key = ?",
                rs -> {
                    acls.put(rs.getString(1), rs.getString(2));
                }, documentId.toString());
        List<Long> ids = jdbc.queryForList("SELECT id FROM circulation_attachments WHERE document_id = ? ORDER BY id",
                Long.class, documentId);
        Long logs = jdbc.queryForObject("SELECT COUNT(*) FROM storage_usage_logs WHERE subscription_id = ?",
                Long.class, scope.subscriptionId());
        Integer files = jdbc.queryForObject("SELECT file_count FROM storage_subscriptions WHERE id = ?",
                Integer.class, scope.subscriptionId());
        return jdbc.queryForObject("SELECT status, deleted_at IS NOT NULL, attachment_count "
                        + "FROM circulation_documents WHERE id = ?",
                (rs, n) -> new DbState(rs.getString(1), rs.getBoolean(2), rs.getInt(3), ids, acls,
                        usedBytes(scope), files, logs), documentId);
    }

    /** 拒否・失敗のあと、行・件数・ACL・使用量・使用量ログと、確定側の実体が前と同じこと。 */
    protected void assertNothingChanged(Scope scope, Long documentId, DbState before, Set<String> confirmedBefore) {
        assertThat(state(scope, documentId)).as("行・attachment_count・ACL・使用量・使用量ログ").isEqualTo(before);
        assertConfirmedObjects(confirmedBefore);
    }

    /** 確定側の実体（コミット後の非同期の削除を待つ）。 */
    protected void assertConfirmedObjects(Set<String> expected) {
        await("確定側の実体が期待どおりになる").atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(50))
                .untilAsserted(() -> assertThat(storage.confirmedKeys()).isEqualTo(expected));
    }

    // ─── API ────────────────────────────────────

    protected Response presign(Long userId, Long documentId, String contentType, Long size) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("fileName", "議事録.pdf");
        body.put("contentType", contentType);
        body.put("fileSize", size);
        return call(userId, post(ATTACHMENTS + "/upload-url", documentId)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    protected Response register(Long userId, Long documentId, Pending file) throws Exception {
        return register(userId, documentId, file.fileKey(), file.contentType(), file.size());
    }

    protected Response register(Long userId, Long documentId, String fileKey, String mimeType, Long size)
            throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("fileKey", fileKey);
        body.put("originalFilename", "議事録.pdf");
        body.put("fileSize", size);
        body.put("mimeType", mimeType);
        return call(userId, post(ATTACHMENTS, documentId)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    protected Response deleteAttachment(Long userId, Long documentId, Long attachmentId) throws Exception {
        return call(userId, delete(ATTACHMENTS + "/{attachmentId}", documentId, attachmentId));
    }

    protected Response downloadUrl(Long userId, Long documentId, Long attachmentId) throws Exception {
        return call(userId, get(ATTACHMENTS + "/{attachmentId}/download-url", documentId, attachmentId));
    }

    protected Response documentAction(Scope scope, Long userId, Long documentId, String action) throws Exception {
        return call(userId, post(documentPath(scope) + "/" + action, scope.id(), documentId));
    }

    protected Response deleteDocument(Scope scope, Long userId, Long documentId) throws Exception {
        return call(userId, delete(documentPath(scope), scope.id(), documentId));
    }

    private static String documentPath(Scope scope) {
        return (scope.isTeam() ? "/api/v1/teams" : "/api/v1/organizations") + "/{scopeId}/circulations/{documentId}";
    }

    /** {@code userId} が null なら未ログイン。 */
    protected Response call(Long userId, MockHttpServletRequestBuilder request) throws Exception {
        MvcResult result = mockMvc.perform(userId == null ? request : request.with(user(userId.toString())))
                .andReturn();
        return new Response(result.getResponse().getStatus(),
                result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    protected JsonNode data(Response response) throws Exception {
        return json.readTree(response.body()).path("data");
    }

    protected void assertError(Response response, int status, String code) throws Exception {
        assertThat(response.status()).as(response.body()).isEqualTo(status);
        assertThat(json.readTree(response.body()).path("error").path("code").asText()).isEqualTo(code);
    }

    protected void assertStatus(Response response, int status) {
        assertThat(response.status()).as(response.body()).isEqualTo(status);
    }

    // ─── DB ─────────────────────────────────────

    protected <T> T inTx(Supplier<T> action) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            T result = action.get();
            em.flush();
            return result;
        });
    }

    private Long insert(String sql) {
        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(c -> c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS), keys);
        return keys.getKey().longValue();
    }
}
