package com.mannschaft.app.bulletin;

import com.mannschaft.app.bulletin.entity.BulletinAttachmentEntity;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.repository.BulletinAttachmentRepository;
import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import com.mannschaft.app.bulletin.service.BulletinAttachmentService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.storage.StorageService;
import com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.common.storage.quota.StorageQuotaService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * AC-31（CMP-261216-0925）: コミット前のストレージ連携・使用量記録が失敗したら、添付行と使用量が元に戻り、
 * コミット後の実体削除が走らない。実コミット／ロールバックを観測するためテスト側は取引を持たない。
 */
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("掲示板 添付削除の途中失敗（AC-31）")
class BulletinAttachmentDeleteRollbackIT extends AbstractMySqlIntegrationTest {

    @Autowired private BulletinAttachmentService service;
    @Autowired private BulletinThreadRepository threadRepository;
    @Autowired private BulletinAttachmentRepository attachmentRepository;
    @Autowired private StorageAclService storageAclService;
    @Autowired private JdbcTemplate jdbc;
    @MockitoSpyBean private StorageQuotaService storageQuotaService;
    @MockitoSpyBean private StorageService storageService;

    private final long ownerId = 9_200_000_000L + (System.nanoTime() % 1_000_000L);
    private final List<Long> threadIds = new ArrayList<>();
    private final List<Long> attachmentIds = new ArrayList<>();
    private Long threadId;

    @BeforeEach
    void setUp() {
        threadId = threadRepository.save(BulletinThreadEntity.builder()
                .scopeType(ScopeType.PERSONAL).scopeId(ownerId).authorId(ownerId)
                .title("AC31").body("AC31").priority(Priority.INFO)
                .readTrackingMode(ReadTrackingMode.COUNT_ONLY).build()).getId();
        threadIds.add(threadId);
        BulletinAttachmentQuotaSeed.ensureSubscription(jdbc, "PERSONAL", ownerId);
        doNothing().when(storageService).deleteAll(anyList());
    }

    @AfterEach
    void cleanUp() {
        attachmentIds.forEach(id -> jdbc.update("DELETE FROM bulletin_attachments WHERE id = ?", id));
        threadIds.forEach(id -> jdbc.update("DELETE FROM bulletin_threads WHERE id = ?", id));
        jdbc.update("DELETE FROM storage_acls WHERE owner_id = ?", ownerId);
        jdbc.update("DELETE FROM storage_usage_logs WHERE actor_id = ?", ownerId);
        jdbc.update("DELETE FROM storage_subscriptions WHERE scope_type = 'PERSONAL' AND scope_id = ?", ownerId);
    }

    @Test
    @DisplayName("AC-31: ストレージ連携（claim 解放）が失敗すると添付行が残り、実体削除は走らない")
    void ac31_claim解放の失敗はロールバックする() {
        Long id = attachment(false);

        assertThatThrownBy(() -> service.deleteAttachment(id, ownerId)).isInstanceOf(BusinessException.class);

        assertThat(rowCount(id)).isEqualTo(1);
        assertThat(usageLogCount()).isZero();
        verify(storageService, never()).deleteAll(anyList());
        verify(storageService, never()).delete(anyString());
    }

    @Test
    @DisplayName("AC-31: 使用量記録の後で失敗すると添付行・claim・使用量が元に戻り、実体削除は走らない")
    void ac31_使用量記録の失敗はロールバックする() {
        Long id = attachment(true);
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw new IllegalStateException("AC-31 注入");
        }).when(storageQuotaService).recordDeletion(any(), any(), org.mockito.ArgumentMatchers.anyLong(),
                any(), any(), any(), any());

        assertThatThrownBy(() -> service.deleteAttachment(id, ownerId)).isInstanceOf(IllegalStateException.class);

        assertThat(rowCount(id)).isEqualTo(1);
        assertThat(usageLogCount()).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM storage_acls WHERE owner_id = ? AND status = 'CLAIMED'",
                Long.class, ownerId)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT used_bytes FROM storage_subscriptions "
                + "WHERE scope_type = 'PERSONAL' AND scope_id = ?", Long.class, ownerId)).isEqualTo(1048576L);
        verify(storageService, never()).deleteAll(anyList());
        verify(storageService, never()).delete(anyString());
    }

    private Long attachment(boolean claimed) {
        String fileKey = "bulletin/ac31/" + UUID.randomUUID() + ".png";
        Long id = attachmentRepository.save(BulletinAttachmentEntity.builder()
                .targetType(TargetType.THREAD).targetId(threadId).fileKey(fileKey)
                .originalFilename("ac31.png").fileSize(128L).contentType("image/png")
                .createdBy(ownerId).build()).getId();
        attachmentIds.add(id);
        if (claimed) {
            StorageAclScope scope = StorageAclScope.personal(ownerId);
            StorageAclContentReference parent = new StorageAclContentReference("BULLETIN_THREAD",
                    String.valueOf(threadId));
            storageAclService.registerPending(fileKey, ownerId, scope, "image/png", Duration.ofMinutes(5), parent);
            storageAclService.claimPending(fileKey, ownerId, scope, parent,
                    new StorageAclAttachmentBinding("BULLETIN_ATTACHMENT", String.valueOf(id)));
        }
        return id;
    }

    private long rowCount(Long id) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM bulletin_attachments WHERE id = ?", Long.class, id);
    }

    private long usageLogCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM storage_usage_logs WHERE actor_id = ?", Long.class, ownerId);
    }
}
