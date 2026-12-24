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
import com.mannschaft.app.common.storage.S3ObjectDeleteEvent;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationEvent;
import org.springframework.context.PayloadApplicationEvent;
import org.springframework.context.support.AbstractApplicationContext;
import org.springframework.transaction.event.TransactionalApplicationListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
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
    @Autowired private ApplicationContext applicationContext;

    /** 実体削除のリスナーへ配送されたイベントのキー（配送の直前に呼び出し元のスレッドで記録する）。 */
    private final List<String> dispatchedKeys = new CopyOnWriteArrayList<>();
    private final TransactionalApplicationListener.SynchronizationCallback dispatchRecorder =
            new TransactionalApplicationListener.SynchronizationCallback() {
                @Override
                public void preProcessEvent(ApplicationEvent event) {
                    if (event instanceof PayloadApplicationEvent<?> payload
                            && payload.getPayload() instanceof S3ObjectDeleteEvent deleteEvent) {
                        dispatchedKeys.addAll(deleteEvent.s3Keys());
                    }
                }
            };
    private String lastKey;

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
        deleteListenerAdapter().addCallback(dispatchRecorder);
    }

    @AfterEach
    void cleanUp() {
        ReflectionTestUtils.setField(listenerTarget(), "storageService", realStorageService);
        // 共有コンテキストのリスナーに記録用の callback を残さない（追加はできるが削除の API が無い）
        Object callbacks = ReflectionTestUtils.getField(deleteListenerAdapter(), "callbacks");
        ((List<?>) callbacks).remove(dispatchRecorder);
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
        assertDeletionNeverDispatched(lastKey);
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
        assertDeletionNeverDispatched(lastKey);
    }

    @Test
    @DisplayName("AC-31 対照: 成功した削除ではコミット後に実体削除が走る")
    void ac31_成功時は実体削除が走る() {
        Long id = attachment(true);

        service.deleteAttachment(id, ownerId);

        assertThat(rowCount(id)).isZero();
        // 配送はコミットの完了処理で同期的に決まり、実体削除は event-pool で後から走る。キーまで一致させる
        assertThat(dispatchedKeys).as("コミットした取引のイベントはリスナーへ配送される").contains(lastKey);
        verify(storageService, timeout(5000)).deleteAll(List.of(lastKey));
    }

    /**
     * 対象のイベント（この試験の添付のキー）について、実体削除のリスナーが<b>一度も呼び出されなかった</b>ことを確かめる。
     *
     * <p>{@code S3ObjectDeleteEventListener} は {@code @TransactionalEventListener(AFTER_COMMIT)} ＋ {@code @Async("event-pool")}。
     * コミットした取引の完了処理で、呼び出し元のスレッドがリスナーの非同期プロキシを呼び、そこで初めて {@code event-pool} へ投入される。
     * その直前に同じスレッドで {@link TransactionalApplicationListener.SynchronizationCallback#preProcessEvent} が呼ばれるので、
     * {@code deleteAttachment} が戻った（例外を投げた）時点で、対象のイベントが配送されたかどうかは確定している。
     * プールの空きを待つ方式（実行中 0 と待ち行列 0 は不可分に読めない）と違い、イベント単位で決定的に判定できる。
     * あわせて、実体削除の呼び出しにこのキーが渡っていないことも確かめる。</p>
     */
    private void assertDeletionNeverDispatched(String key) {
        assertThat(dispatchedKeys).as("ロールバックした取引のイベントはリスナーへ配送されない").doesNotContain(key);
        verify(storageService, never()).deleteAll(argThat(keys -> keys != null && keys.contains(key)));
        verify(storageService, never()).delete(key);
    }

    /** 実体削除のリスナー（AFTER_COMMIT の配送口）を、コンテキストに登録されたリスナーから引く。 */
    private TransactionalApplicationListener<?> deleteListenerAdapter() {
        List<TransactionalApplicationListener<?>> found = ((AbstractApplicationContext) applicationContext)
                .getApplicationListeners().stream()
                .filter(TransactionalApplicationListener.class::isInstance)
                .<TransactionalApplicationListener<?>>map(listener -> (TransactionalApplicationListener<?>) listener)
                .filter(listener -> listener.getListenerId().contains(
                        S3ObjectDeleteEventListener.class.getName() + ".handleS3Delete"))
                .toList();
        assertThat(found).as("実体削除のリスナーがちょうど 1 つ登録されている").hasSize(1);
        return found.get(0);
    }

    private S3ObjectDeleteEventListener listenerTarget() {
        return AopTestUtils.getUltimateTargetObject(deleteListener);
    }

    private BulletinAttachmentService serviceTarget() {
        return AopTestUtils.getUltimateTargetObject(service);
    }

    private Long attachment(boolean claimed) {
        String storedPath = "bulletin/ac31/" + UUID.randomUUID() + ".png";
        lastKey = storedPath;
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
