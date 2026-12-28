package com.mannschaft.app.circulation;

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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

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
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261225-1536: 添付のダウンロード URL 発行を、外側のトランザクションを持たずに（本番と同じ条件で）通す。
 *
 * <p>{@link CirculationAttachmentDownloadContractIT} はテスト全体が {@code @Transactional} で、サービスの
 * {@code SUPPORTS} がそれに参加する。ここではコミット済みのデータを読ませ、保存先の存在確認が呼ばれる時点で実
 * トランザクションが無いことを確かめる。作った行は自分の ID だけを後始末する。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261225-1536: 添付のダウンロード URL（外側のトランザクションなし）")
class CirculationAttachmentDownloadNoTxIT extends AbstractMySqlIntegrationTest {

    private static final String URL = "/api/v1/circulations/{documentId}/attachments/{attachmentId}/download-url";
    private static final String SIGNED_URL = "https://storage.test.invalid/signed";

    @Autowired private MockMvc mockMvc;
    @Autowired private CirculationDocumentRepository documentRepository;
    @Autowired private CirculationRecipientRepository recipientRepository;
    @Autowired private CirculationAttachmentRepository attachmentRepository;
    @Autowired private StorageAclService storageAclService;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager em;

    /** 外部の保存先だけを置き換える（構成キーは契約 IT と同じ）。 */
    @MockitoBean
    private R2StorageService r2StorageService;

    private final List<Long> userIds = new ArrayList<>();
    private Long teamId;
    private Long documentId;
    private Long attachmentId;
    private String fileKey;
    private Long recipientId;
    private Long outsiderId;

    /** 存在確認が呼ばれるたびの「実トランザクションの有無」。 */
    private final List<Boolean> transactionActiveAtExistenceCheck = new ArrayList<>();

    @BeforeEach
    void setUp() {
        given(r2StorageService.objectExists(anyString())).willAnswer(inv -> {
            transactionActiveAtExistenceCheck.add(TransactionSynchronizationManager.isActualTransactionActive());
            return true;
        });
        given(r2StorageService.generateDownloadUrl(anyString(), any(Duration.class), nullable(String.class)))
                .willReturn(SIGNED_URL);

        String suffix = UUID.randomUUID().toString().substring(0, 8);
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            teamId = insertTeam("cadn-team-" + suffix);
            Long authorId = insertUser("cadn-author-" + suffix);
            recipientId = insertUser("cadn-recipient-" + suffix);
            outsiderId = insertUser("cadn-outsider-" + suffix);
            for (Long u : List.of(authorId, recipientId, outsiderId)) {
                MembershipTestHelper.insertMembership(em, u, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            }

            documentId = documentRepository.save(CirculationDocumentEntity.builder()
                    .scopeType("TEAM").scopeId(teamId).createdBy(authorId)
                    .title("CADN 回覧").body("本文").status(CirculationStatus.ACTIVE).build()).getId();
            recipientRepository.save(CirculationRecipientEntity.builder()
                    .documentId(documentId).userId(recipientId).build());
            fileKey = "circulation/TEAM/" + teamId + "/" + documentId + "/" + UUID.randomUUID();
            attachmentId = attachmentRepository.save(CirculationAttachmentEntity.builder()
                    .documentId(documentId).fileKey(fileKey).originalFilename("議事録.pdf")
                    .fileSize(10L).mimeType("application/pdf").build()).getId();
            StorageAclScope scope = StorageAclScope.team(teamId);
            StorageAclContentReference parent =
                    new StorageAclContentReference("CIRCULATION_DOCUMENT", documentId.toString());
            storageAclService.registerPending(fileKey, authorId, scope, "application/pdf", Duration.ofMinutes(15),
                    parent);
            em.flush();
            storageAclService.claimPending(fileKey, authorId, scope, parent,
                    new StorageAclAttachmentBinding("CIRCULATION_ATTACHMENT", attachmentId.toString()));
        });
    }

    @AfterEach
    void cleanUp() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            delete("DELETE FROM storage_acls WHERE file_key = :v", fileKey);
            delete("DELETE FROM circulation_attachments WHERE document_id = :v", documentId);
            delete("DELETE FROM circulation_recipients WHERE document_id = :v", documentId);
            delete("DELETE FROM circulation_documents WHERE id = :v", documentId);
            for (Long u : userIds) {
                delete("DELETE FROM memberships WHERE user_id = :v", u);
                delete("DELETE FROM users WHERE id = :v", u);
            }
            delete("DELETE FROM teams WHERE id = :v", teamId);
        });
    }

    @Test
    @DisplayName("コミット済みのデータから 200 を返し、存在確認の時点で実トランザクションが無い")
    void issuesUrlWithoutSurroundingTransaction() throws Exception {
        assertThat(TransactionSynchronizationManager.isActualTransactionActive())
                .as("このテスト自体は外側のトランザクションを持たない").isFalse();

        MvcResult result = call(recipientId);

        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result.getResponse().getStatus()).as(body).isEqualTo(200);
        assertThat(body).contains(SIGNED_URL);
        assertThat(transactionActiveAtExistenceCheck).containsExactly(false);
    }

    @Test
    @DisplayName("読めない相手（あて先でない一般メンバー）は 404 CIRCULATION_001 のままで、保存先を呼ばない")
    void unreadableStaysHidden() throws Exception {
        MvcResult result = call(outsiderId);

        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result.getResponse().getStatus()).as(body).isEqualTo(404);
        assertThat(body).contains("CIRCULATION_001").doesNotContain("downloadUrl");
        assertThat(transactionActiveAtExistenceCheck).isEmpty();
    }

    private MvcResult call(Long userId) throws Exception {
        return mockMvc.perform(get(URL, documentId, attachmentId).with(user(userId.toString()))).andReturn();
    }

    private void delete(String sql, Object value) {
        em.createNativeQuery(sql).setParameter("v", value).executeUpdate();
    }

    private Long insertUser(String key) {
        String email = key + "@example.com";
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery("INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, "
                        + "display_name, status, is_searchable, handle_searchable, contact_approval_required, "
                        + "online_visibility, dm_receive_from, encryption_key_version, locale, timezone, "
                        + "reporting_restricted, follow_list_visibility, care_notification_enabled, offline_only, "
                        + "created_at, updated_at) "
                        + "VALUES (:email, :lookup, 'CADN', 'テスト', 'CADN テスト', 'ACTIVE', 1, 1, 1, "
                        + "'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("lookup", emailColumns.lookup())
                .executeUpdate();
        Long id = MembershipTestHelper.findUserIdByEmail(em, email);
        userIds.add(id);
        return id;
    }

    private Long insertTeam(String slug) {
        em.createNativeQuery("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                        + "created_at, updated_at) VALUES (:slug, 'PUBLIC', 1, 0, 0, :slug, NOW(), NOW())")
                .setParameter("slug", slug).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE slug = :slug")
                .setParameter("slug", slug).getSingleResult()).longValue();
    }
}
