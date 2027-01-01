package com.mannschaft.app.circulation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.circulation.entity.CirculationAttachmentEntity;
import com.mannschaft.app.circulation.entity.CirculationDocumentEntity;
import com.mannschaft.app.circulation.entity.CirculationRecipientEntity;
import com.mannschaft.app.circulation.repository.CirculationAttachmentRepository;
import com.mannschaft.app.circulation.repository.CirculationDocumentRepository;
import com.mannschaft.app.circulation.repository.CirculationRecipientRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.StorageErrorCode;
import com.mannschaft.app.common.storage.StorageProperties;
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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261225-1536 試練: 回覧の添付ファイルのダウンロード URL の HTTP 契約。
 *
 * <p>{@code GET /api/v1/circulations/{documentId}/attachments/{attachmentId}/download-url}。
 * 実 Security フィルタ・実認可・実 MySQL・実 ACL 台帳（{@code StorageAccessService}）を通し、置き換えるのは外部の保存先
 * （{@link R2StorageService} の存在確認と署名）だけ。署名は実物の {@link S3Presigner} を持つ別インスタンスへ委譲し、
 * 通信せずに本物の署名 URL を作る。AC-1b（返った URL の GET で実体が一致）は S3 互換の実サーバが要るので実機で確かめる。</p>
 *
 * <p>{@code @MockitoBean R2StorageService} は {@code ActivityAttachmentContractIT} 等と同じ形にする（構成キーを増やさない）。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261225-1536: 回覧の添付ファイルのダウンロード URL")
class CirculationAttachmentDownloadContractIT extends AbstractMySqlIntegrationTest {

    private static final long MISSING_ID = 999_999_999L;
    private static final String URL = "/api/v1/circulations/{documentId}/attachments/{attachmentId}/download-url";
    private static final String LIST_URL = "/api/v1/circulations/{documentId}/attachments";
    private static final String FILE_NAME = "議事録 第1回.pdf";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private CirculationDocumentRepository documentRepository;
    @Autowired private CirculationRecipientRepository recipientRepository;
    @Autowired private CirculationAttachmentRepository attachmentRepository;
    @Autowired private StorageAclService storageAclService;
    @PersistenceContext private EntityManager em;

    /** 外部の保存先（存在確認・署名）だけを置き換える。認可と ACL 照合は実物。 */
    @MockitoBean
    private R2StorageService r2StorageService;

    private S3Presigner presigner;

    private Long teamId;
    private Long orgId;
    private Long authorId;
    private Long adminId;
    private Long deputyId;
    private Long recipientId;
    private Long nonRecipientId;
    private Long otherTeamAdminId;
    private Long leftMemberId;
    private Long sysAdminId;
    private Long orgAuthorId;
    private Long orgAdminId;
    private Long orgDeputyId;
    private Long orgRecipientId;
    private Long privateSupporterId;
    private Long privateMemberId;

    private Attached active;
    private Attached orgActive;
    private Attached privateActive;

    /** 文書と、その添付1件・ACL の束縛。 */
    private record Attached(Long documentId, Long attachmentId, String fileKey) {
    }

    @BeforeEach
    void setUp() {
        presigner = S3Presigner.builder()
                .region(Region.of("auto"))
                .endpointOverride(URI.create("http://storage.test.invalid"))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build();
        R2StorageService signer = new R2StorageService(mock(S3Client.class), presigner,
                new StorageProperties("test-bucket", 900, 3600));
        given(r2StorageService.objectExists(anyString())).willReturn(true);
        given(r2StorageService.generateDownloadUrl(anyString(), any(Duration.class)))
                .willAnswer(inv -> signer.generateDownloadUrl(inv.<String>getArgument(0), inv.<Duration>getArgument(1)));
        given(r2StorageService.generateDownloadUrl(anyString(), any(Duration.class), nullable(String.class)))
                .willAnswer(inv -> signer.generateDownloadUrl(inv.<String>getArgument(0), inv.<Duration>getArgument(1),
                        inv.<String>getArgument(2)));

        String suffix = UUID.randomUUID().toString().substring(0, 8);
        teamId = insertTeam("cadl-team-" + suffix, "PUBLIC");
        Long otherTeamId = insertTeam("cadl-other-" + suffix, "PUBLIC");
        Long privateTeamId = insertTeam("cadl-private-" + suffix, "MEMBERS_AND_ABOVE");
        orgId = insertOrganization("cadl-org-" + suffix);

        authorId = insertUser("cadl-author-" + suffix);
        adminId = insertUser("cadl-admin-" + suffix);
        deputyId = insertUser("cadl-deputy-" + suffix);
        recipientId = insertUser("cadl-recipient-" + suffix);
        nonRecipientId = insertUser("cadl-nonrecipient-" + suffix);
        otherTeamAdminId = insertUser("cadl-outsider-" + suffix);
        leftMemberId = insertUser("cadl-left-" + suffix);
        sysAdminId = insertUser("cadl-sysadmin-" + suffix);
        orgAuthorId = insertUser("cadl-org-author-" + suffix);
        orgAdminId = insertUser("cadl-org-admin-" + suffix);
        orgDeputyId = insertUser("cadl-org-deputy-" + suffix);
        orgRecipientId = insertUser("cadl-org-recipient-" + suffix);
        privateSupporterId = insertUser("cadl-priv-supporter-" + suffix);
        privateMemberId = insertUser("cadl-priv-member-" + suffix);

        for (Long u : List.of(authorId, adminId, deputyId, recipientId, nonRecipientId, leftMemberId)) {
            MembershipTestHelper.insertMembership(em, u, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
        MembershipTestHelper.insertUserRole(em, deputyId, "DEPUTY_ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, otherTeamAdminId, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, otherTeamAdminId, "ADMIN", otherTeamId, null);
        MembershipTestHelper.insertUserRole(em, sysAdminId, "SYSTEM_ADMIN", null, null);
        for (Long u : List.of(orgAuthorId, orgAdminId, orgDeputyId, orgRecipientId)) {
            MembershipTestHelper.insertMembership(em, u, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertUserRole(em, orgAdminId, "ADMIN", null, orgId);
        MembershipTestHelper.insertUserRole(em, orgDeputyId, "DEPUTY_ADMIN", null, orgId);
        MembershipTestHelper.insertMembership(em, privateSupporterId, ScopeType.TEAM, privateTeamId,
                RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, privateMemberId, ScopeType.TEAM, privateTeamId, RoleKind.MEMBER);

        active = attached("TEAM", teamId, CirculationStatus.ACTIVE, authorId, recipientId, leftMemberId);
        orgActive = attached("ORGANIZATION", orgId, CirculationStatus.ACTIVE, orgAuthorId, orgRecipientId);
        privateActive = attached("TEAM", privateTeamId, CirculationStatus.ACTIVE, privateMemberId,
                privateSupporterId, privateMemberId);
        // 退団は、あて先に登録された後に起きる
        em.createNativeQuery("UPDATE memberships SET left_at = NOW() WHERE user_id = :u")
                .setParameter("u", leftMemberId).executeUpdate();
        em.flush();
        em.clear();
    }

    @AfterEach
    void closePresigner() {
        presigner.close();
    }

    // ───────────────────────── 読める（AC-1a・8・16） ─────────────────────────

    @Test
    @DisplayName("AC-1a: チームのあて先・作成者・ADMIN・DEPUTY_ADMIN は 200")
    void teamReaders() throws Exception {
        for (Long u : List.of(recipientId, authorId, adminId, deputyId)) {
            assertDownloadable(u, active);
        }
    }

    @Test
    @DisplayName("AC-1a: 組織のあて先・作成者・ADMIN・DEPUTY_ADMIN は 200")
    void organizationReaders() throws Exception {
        for (Long u : List.of(orgRecipientId, orgAuthorId, orgAdminId, orgDeputyId)) {
            assertDownloadable(u, orgActive);
        }
    }

    @Test
    @DisplayName("AC-7a/16: 署名 URL は対象の key を指し、保存名（attachment）を含み、X-Amz-Expires と expiresInSeconds が 300 で一致。fileKey は返さない")
    void responseContract() throws Exception {
        MvcResult result = call(recipientId, active);
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);
        JsonNode data = objectMapper.readTree(body(result)).path("data");

        assertThat(data.path("expiresInSeconds").asInt()).isEqualTo(300);
        assertThat(data.has("fileKey")).as("fileKey は返さない").isFalse();
        URI url = URI.create(data.path("downloadUrl").asText());
        assertThat(url.getPath()).endsWith("/" + active.fileKey());
        String query = URLDecoder.decode(url.getRawQuery(), StandardCharsets.UTF_8);
        assertThat(query).contains("X-Amz-Expires=300").contains("response-content-disposition=attachment;");
        assertThat(URLDecoder.decode(query.replace("+", "%2B"), StandardCharsets.UTF_8))
                .as("添付の元の名前が filename* に入る").contains("filename*=UTF-8''").contains(FILE_NAME);
    }

    @ParameterizedTest
    @EnumSource(value = CirculationStatus.class, names = {"COMPLETED", "CANCELLED"})
    @DisplayName("AC-8: 完了・取消済みでも読める者は 200")
    void finishedDocument(CirculationStatus status) throws Exception {
        Attached finished = attached("TEAM", teamId, status, authorId, recipientId);
        em.flush();
        em.clear();
        assertDownloadable(recipientId, finished);
        assertDownloadable(adminId, finished);
    }

    // ───────────────────────── 拒否（AC-2・3・4・5・6） ─────────────────────────

    @Test
    @DisplayName("AC-2: 未ログインは 401（回帰）")
    void anonymous() throws Exception {
        mockMvc.perform(get(URL, active.documentId(), active.attachmentId()))
                .andExpect(r -> assertThat(r.getResponse().getStatus()).isEqualTo(401));
        verifyNeverSigned();
    }

    enum Denied { NON_RECIPIENT, OTHER_TEAM, LEFT_MEMBER, PRIVATE_TEAM_SUPPORTER, SYSTEM_ADMIN_WITHOUT_MEMBERSHIP }

    @ParameterizedTest
    @EnumSource(Denied.class)
    @DisplayName("AC-3: 読めない相手は 404 CIRCULATION_001 で、存在しない文書と本文まで同一")
    void denied(Denied actor) throws Exception {
        Long userId = switch (actor) {
            case NON_RECIPIENT -> nonRecipientId;
            case OTHER_TEAM -> otherTeamAdminId;
            case LEFT_MEMBER -> leftMemberId;
            case PRIVATE_TEAM_SUPPORTER -> privateSupporterId;
            case SYSTEM_ADMIN_WITHOUT_MEMBERSHIP -> sysAdminId;
        };
        Attached target = actor == Denied.PRIVATE_TEAM_SUPPORTER ? privateActive : active;
        // 対照: 同じ添付は、読める相手には 200
        assertDownloadable(actor == Denied.PRIVATE_TEAM_SUPPORTER ? privateMemberId : recipientId, target);
        org.mockito.Mockito.clearInvocations(r2StorageService);

        assertDocumentHidden(userId, target);
    }

    @Test
    @DisplayName("AC-4: 他人の下書きは、管理権限のないあて先・一般メンバーには 404 CIRCULATION_001（不在と同一）")
    void draftHidden() throws Exception {
        Attached draft = attached("TEAM", teamId, CirculationStatus.DRAFT, authorId, recipientId);
        em.flush();
        em.clear();
        assertDocumentHidden(recipientId, draft);
        assertDocumentHidden(nonRecipientId, draft);
    }

    @Test
    @DisplayName("AC-4: 下書きは作成者・管理権限者（ADMIN / DEPUTY_ADMIN）には 200")
    void draftReadable() throws Exception {
        Attached draft = attached("TEAM", teamId, CirculationStatus.DRAFT, authorId, recipientId);
        em.flush();
        em.clear();
        for (Long u : List.of(authorId, adminId, deputyId)) {
            assertDownloadable(u, draft);
        }
    }

    @Test
    @DisplayName("AC-5: 別の文書の添付 ID は 404 CIRCULATION_003 で、存在しない添付と同一")
    void attachmentOfAnotherDocument() throws Exception {
        Attached other = attached("TEAM", teamId, CirculationStatus.ACTIVE, authorId, recipientId);
        em.flush();
        em.clear();
        assertDownloadable(recipientId, other);
        org.mockito.Mockito.clearInvocations(r2StorageService);

        MvcResult absent = call(recipientId, active.documentId(), MISSING_ID);
        MvcResult crossed = call(recipientId, active.documentId(), other.attachmentId());

        assertError(absent, 404, "CIRCULATION_003");
        assertError(crossed, 404, "CIRCULATION_003");
        assertThat(body(crossed)).isEqualTo(body(absent));
        verifyNeverSigned();
    }

    enum BrokenAcl { NO_ROW, PENDING, REVOKED, OTHER_SCOPE, OTHER_PARENT, OTHER_BINDING, OTHER_MODE }

    @ParameterizedTest
    @EnumSource(BrokenAcl.class)
    @DisplayName("AC-6: ACL を正常な状態から1点だけ崩すと 404 CIRCULATION_003 で URL を返さない")
    void brokenAcl(BrokenAcl broken) throws Exception {
        // 対照: 崩す前は 200
        assertDownloadable(recipientId, active);
        org.mockito.Mockito.clearInvocations(r2StorageService);

        switch (broken) {
            case NO_ROW -> updateAcl("DELETE FROM storage_acls WHERE file_key = :k");
            case PENDING -> updateAcl("UPDATE storage_acls SET status = 'PENDING' WHERE file_key = :k");
            case REVOKED -> updateAcl("UPDATE storage_acls SET status = 'REVOKED' WHERE file_key = :k");
            case OTHER_SCOPE -> updateAcl(
                    "UPDATE storage_acls SET scope_key = '" + MISSING_ID + "' WHERE file_key = :k");
            case OTHER_PARENT -> updateAcl("UPDATE storage_acls SET parent_content_reference_key = '"
                    + MISSING_ID + "' WHERE file_key = :k");
            case OTHER_BINDING -> updateAcl("UPDATE storage_acls SET attachment_binding_key = '"
                    + MISSING_ID + "' WHERE file_key = :k");
            case OTHER_MODE -> updateAcl("UPDATE storage_acls SET acl_mode = 'PERSONAL' WHERE file_key = :k");
        }

        MvcResult result = call(recipientId, active);

        assertError(result, 404, "CIRCULATION_003");
        assertThat(body(result)).doesNotContain("downloadUrl").doesNotContain("X-Amz-");
        verifyNeverSigned();
    }

    // ───────────────────────── 保存先の状態（AC-14・15） ─────────────────────────

    @Test
    @DisplayName("AC-14: 実体が無い添付は 404 CIRCULATION_003 で URL を返さない")
    void objectMissing() throws Exception {
        given(r2StorageService.objectExists(active.fileKey())).willReturn(false);

        MvcResult result = call(recipientId, active);

        assertError(result, 404, "CIRCULATION_003");
        assertThat(body(result)).doesNotContain("downloadUrl");
        verifyNeverSigned();
    }

    @Test
    @DisplayName("AC-15: 存在確認の障害は 404 に畳まず 5xx（STORAGE_002）")
    void existenceCheckFailure() throws Exception {
        willThrow(new BusinessException(StorageErrorCode.DOWNLOAD_FAILED))
                .given(r2StorageService).objectExists(anyString());

        assertError(call(recipientId, active), 500, "STORAGE_002");
    }

    @Test
    @DisplayName("AC-15: 署名の失敗は 404 に畳まず 5xx（STORAGE_004）")
    void signingFailure() throws Exception {
        willThrow(new BusinessException(StorageErrorCode.PRESIGNED_URL_FAILED))
                .given(r2StorageService).generateDownloadUrl(anyString(), any(Duration.class), nullable(String.class));

        assertError(call(recipientId, active), 500, "STORAGE_004");
    }

    // ───────────────────────── 一覧（AC-17） ─────────────────────────

    @Test
    @DisplayName("AC-17: 一覧は読める添付だけを返す（ACL が PENDING の添付は出ない・回帰）")
    void listReturnsOnlyReadable() throws Exception {
        Long readableId = active.attachmentId();
        String pendingKey = "circulation/TEAM/" + teamId + "/" + active.documentId() + "/" + UUID.randomUUID();
        Long pendingId = saveAttachment(active.documentId(), pendingKey);
        storageAclService.registerPending(pendingKey, authorId, StorageAclScope.team(teamId), "application/pdf",
                Duration.ofMinutes(15),
                new StorageAclContentReference("CIRCULATION_DOCUMENT", active.documentId().toString()));
        em.flush();
        em.clear();

        List<Long> ids = listIds(recipientId, active.documentId());

        assertThat(ids).containsExactly(readableId).doesNotContain(pendingId);
    }

    @Test
    @DisplayName("AC-17: 一覧の取得では署名の生成を1度も呼ばない")
    void listDoesNotSign() throws Exception {
        assertThat(listIds(recipientId, active.documentId())).containsExactly(active.attachmentId());

        verifyNeverSigned();
    }

    // ───────────────────────── ヘルパー ─────────────────────────

    private static RequestPostProcessor as(Long userId) {
        return user(userId.toString());
    }

    private MvcResult call(Long userId, Attached target) throws Exception {
        return call(userId, target.documentId(), target.attachmentId());
    }

    private MvcResult call(Long userId, Long documentId, Long attachmentId) throws Exception {
        return mockMvc.perform(get(URL, documentId, attachmentId).with(as(userId))).andReturn();
    }

    private String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private void assertDownloadable(Long userId, Attached target) throws Exception {
        MvcResult result = call(userId, target);
        assertThat(result.getResponse().getStatus()).as("userId=%d %s", userId, body(result)).isEqualTo(200);
        assertThat(objectMapper.readTree(body(result)).path("data").path("downloadUrl").asText())
                .contains(target.fileKey());
    }

    private void assertError(MvcResult result, int status, String code) throws Exception {
        String body = body(result);
        assertThat(result.getResponse().getStatus()).as(body).isEqualTo(status);
        assertThat(objectMapper.readTree(body).path("error").path("code").asText()).as(body).isEqualTo(code);
    }

    /**
     * 文書そのものが隠れる応答。存在しない文書への応答と本文全体が同一であること（エラー本文は code・message・fieldErrors
     * だけで、時刻や追跡 ID のような毎回変わる項目は無いので、除外せず丸ごと比べる）。
     */
    private void assertDocumentHidden(Long userId, Attached target) throws Exception {
        MvcResult absent = call(userId, MISSING_ID, target.attachmentId());
        MvcResult actual = call(userId, target);

        assertError(absent, 404, "CIRCULATION_001");
        assertError(actual, 404, "CIRCULATION_001");
        assertThat(body(actual)).isEqualTo(body(absent));
        verifyNeverSigned();
    }

    private void verifyNeverSigned() {
        verify(r2StorageService, never()).generateDownloadUrl(anyString(), any(Duration.class));
        verify(r2StorageService, never())
                .generateDownloadUrl(anyString(), any(Duration.class), nullable(String.class));
    }

    private List<Long> listIds(Long userId, Long documentId) throws Exception {
        MvcResult result = mockMvc.perform(get(LIST_URL, documentId).with(as(userId))).andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);
        List<Long> ids = new ArrayList<>();
        for (JsonNode node : objectMapper.readTree(body(result)).path("data")) {
            ids.add(node.path("id").asLong());
        }
        return ids;
    }

    private void updateAcl(String sql) {
        assertThat(em.createNativeQuery(sql).setParameter("k", active.fileKey()).executeUpdate()).isEqualTo(1);
        em.clear();
    }

    /** 文書・あて先・添付と、本番の発行〜登録と同じ手順で束縛した正常な ACL を作る。 */
    private Attached attached(String scopeType, Long scopeId, CirculationStatus status, Long createdBy,
                              Long... recipients) {
        Long documentId = documentRepository.save(CirculationDocumentEntity.builder()
                .scopeType(scopeType).scopeId(scopeId).createdBy(createdBy)
                .title("CADL 回覧").body("本文").status(status).build()).getId();
        for (Long recipient : recipients) {
            recipientRepository.save(CirculationRecipientEntity.builder()
                    .documentId(documentId).userId(recipient).build());
        }
        String fileKey = "circulation/" + scopeType + "/" + scopeId + "/" + documentId + "/" + UUID.randomUUID();
        Long attachmentId = saveAttachment(documentId, fileKey);
        StorageAclScope scope = "TEAM".equals(scopeType)
                ? StorageAclScope.team(scopeId) : StorageAclScope.organization(scopeId);
        StorageAclContentReference parent =
                new StorageAclContentReference("CIRCULATION_DOCUMENT", documentId.toString());
        storageAclService.registerPending(fileKey, createdBy, scope, "application/pdf", Duration.ofMinutes(15),
                parent);
        em.flush();
        storageAclService.claimPending(fileKey, createdBy, scope, parent,
                new StorageAclAttachmentBinding("CIRCULATION_ATTACHMENT", attachmentId.toString()));
        return new Attached(documentId, attachmentId, fileKey);
    }

    private Long saveAttachment(Long documentId, String fileKey) {
        return attachmentRepository.save(CirculationAttachmentEntity.builder()
                .documentId(documentId).fileKey(fileKey).originalFilename(FILE_NAME)
                .fileSize(10L).mimeType("application/pdf").build()).getId();
    }

    private Long insertUser(String key) {
        String email = key + "@example.com";
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery("INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, "
                        + "display_name, status, is_searchable, handle_searchable, contact_approval_required, "
                        + "online_visibility, dm_receive_from, encryption_key_version, locale, timezone, "
                        + "reporting_restricted, follow_list_visibility, care_notification_enabled, offline_only, "
                        + "created_at, updated_at) "
                        + "VALUES (:email, :lookup, 'CADL', 'テスト', 'CADL テスト', 'ACTIVE', 1, 1, 1, "
                        + "'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("lookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertTeam(String slug, String visibility) {
        em.createNativeQuery("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                        + "created_at, updated_at) VALUES (:slug, :visibility, 1, 0, 0, :slug, NOW(), NOW())")
                .setParameter("slug", slug).setParameter("visibility", visibility).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE slug = :slug")
                .setParameter("slug", slug).getSingleResult()).longValue();
    }

    private Long insertOrganization(String slug) {
        em.createNativeQuery("INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                        + "supporter_enabled, version, slug, created_at, updated_at) "
                        + "VALUES (:slug, 'OTHER', 'PUBLIC', 'NONE', 1, 0, :slug, NOW(), NOW())")
                .setParameter("slug", slug).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE slug = :slug")
                .setParameter("slug", slug).getSingleResult()).longValue();
    }
}
