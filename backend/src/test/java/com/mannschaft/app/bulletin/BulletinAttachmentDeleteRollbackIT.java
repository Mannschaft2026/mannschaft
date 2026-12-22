package com.mannschaft.app.bulletin;

import com.mannschaft.app.bulletin.entity.BulletinAttachmentEntity;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.repository.BulletinAttachmentRepository;
import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import com.mannschaft.app.bulletin.service.BulletinAttachmentService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.storage.S3ObjectDeleteEventListener;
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
import org.awaitility.Awaitility;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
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
    @Autowired private StorageQuotaService storageQuotaService;
    @Autowired private StorageService realStorageService;
    @Autowired private S3ObjectDeleteEventListener deleteListener;
    @Autowired @Qualifier("event-pool") private Executor eventPool;

    // 構成キーを増やさないため（番人 CMP-261111-0508）MockitoSpyBean を使わず、実 Bean の中の協力者を差し替える
    private final StorageService storageService = mock(StorageService.class);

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
        ReflectionTestUtils.setField(listenerTarget(), "storageService", storageService);
    }

    @AfterEach
    void cleanUp() {
        ReflectionTestUtils.setField(listenerTarget(), "storageService", realStorageService);
        ReflectionTestUtils.setField(serviceTarget(), "storageQuotaService", storageQuotaService);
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
        assertNoDeletionAfterAsyncPoolDrained();
    }

    @Test
    @DisplayName("AC-31: 使用量記録の後で失敗すると添付行・claim・使用量が元に戻り、実体削除は走らない")
    void ac31_使用量記録の失敗はロールバックする() {
        Long id = attachment(true);
        StorageQuotaService failing = mock(StorageQuotaService.class);
        doAnswer(invocation -> {
            // 使用量を実際に記録してから失敗させ、記録もロールバックされることを確かめる
            storageQuotaService.recordDeletion(invocation.getArgument(0), invocation.getArgument(1),
                    invocation.getArgument(2), invocation.getArgument(3), invocation.getArgument(4),
                    invocation.getArgument(5), invocation.getArgument(6));
            throw new IllegalStateException("AC-31 注入");
        }).when(failing).recordDeletion(any(), any(), org.mockito.ArgumentMatchers.anyLong(),
                any(), any(), any(), any());
        ReflectionTestUtils.setField(serviceTarget(), "storageQuotaService", failing);

        assertThatThrownBy(() -> service.deleteAttachment(id, ownerId)).isInstanceOf(IllegalStateException.class);

        assertThat(rowCount(id)).isEqualTo(1);
        assertThat(usageLogCount()).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM storage_acls WHERE owner_id = ? AND status = 'CLAIMED'",
                Long.class, ownerId)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT used_bytes FROM storage_subscriptions "
                + "WHERE scope_type = 'PERSONAL' AND scope_id = ?", Long.class, ownerId)).isEqualTo(1048576L);
        assertNoDeletionAfterAsyncPoolDrained();
    }

    @Test
    @DisplayName("AC-31 対照: 成功した削除ではコミット後に実体削除が走る")
    void ac31_成功時は実体削除が走る() {
        Long id = attachment(true);

        service.deleteAttachment(id, ownerId);

        assertThat(rowCount(id)).isZero();
        verify(storageService, timeout(5000)).deleteAll(anyList());
    }

    /**
     * 実体削除（{@code S3ObjectDeleteEventListener}）は {@code AFTER_COMMIT} で {@code event-pool} へ投入される非同期処理なので、
     * 呼び出し直後の {@code never()} では後から走る分を捉えられない。投入は呼び出し元のスレッドでコミット時に行われ、
     * {@code deleteAttachment} が戻る（例外を投げる）前に済んでいるので、戻った後に {@code event-pool} が空になる
     * （実行中 0・待ち行列 0）まで待ってから、実体削除が一度も呼ばれていないことを確かめる。
     */
    private void assertNoDeletionAfterAsyncPoolDrained() {
        ThreadPoolTaskExecutor pool = (ThreadPoolTaskExecutor) eventPool;
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> pool.getActiveCount() == 0
                && pool.getThreadPoolExecutor().getQueue().isEmpty());
        verify(storageService, never()).deleteAll(anyList());
        verify(storageService, never()).delete(anyString());
    }

    private S3ObjectDeleteEventListener listenerTarget() {
        return AopTestUtils.getUltimateTargetObject(deleteListener);
    }

    private BulletinAttachmentService serviceTarget() {
        return AopTestUtils.getUltimateTargetObject(service);
    }

    private Long attachment(boolean claimed) {
        String storedPath = "bulletin/ac31/" + UUID.randomUUID() + ".png";
        Long id = attachmentRepository.save(BulletinAttachmentEntity.builder()
                .targetType(TargetType.THREAD).targetId(threadId).fileKey(storedPath)
                .originalFilename("ac31.png").fileSize(128L).contentType("image/png")
                .createdBy(ownerId).build()).getId();
        attachmentIds.add(id);
        if (claimed) {
            StorageAclScope scope = StorageAclScope.personal(ownerId);
            StorageAclContentReference parent = new StorageAclContentReference("BULLETIN_THREAD",
                    String.valueOf(threadId));
            storageAclService.registerPending(storedPath, ownerId, scope, "image/png", Duration.ofMinutes(5), parent);
            storageAclService.claimPending(storedPath, ownerId, scope, parent,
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
