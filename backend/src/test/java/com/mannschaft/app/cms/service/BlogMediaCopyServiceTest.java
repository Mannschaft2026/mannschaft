package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.entity.BlogMediaUploadEntity;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.media.BlogBodyMediaResolver;
import com.mannschaft.app.cms.repository.BlogMediaUploadRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.StorageErrorCode;
import com.mannschaft.app.common.storage.acl.StorageAccessService;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.common.storage.quota.StorageFeatureType;
import com.mannschaft.app.common.storage.quota.StorageQuotaExceededException;
import com.mannschaft.app.common.storage.quota.StorageQuotaService;
import com.mannschaft.app.common.storage.quota.StorageScopeType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 複製時の独立 ACL と途中失敗の外部オブジェクト補償を検証する。 */
@ExtendWith(MockitoExtension.class)
class BlogMediaCopyServiceTest {
    private static final String KEY = "blog/TEAM/12/source.mp4";
    @Mock private BlogBodyMediaResolver bodyResolver;
    @Mock private BlogMediaUploadRepository mediaRepository;
    @Mock private StorageAccessService accessService;
    @Mock private StorageAclService aclService;
    @Mock private R2StorageService storageService;
    @Mock private StorageQuotaService quotaService;
    @Mock private BlogMediaCopyCleanupService cleanupService;
    @InjectMocks private BlogMediaCopyService service;
    private BlogPostEntity original;
    private BlogPostEntity copy;
    private BlogMediaUploadEntity media;

    @BeforeEach
    void setUp() {
        original = BlogPostEntity.builder().id(100L).teamId(12L).body("<video src=\"" + KEY + "\">").build();
        copy = BlogPostEntity.builder().id(101L).teamId(12L).body(original.getBody()).build();
        media = BlogMediaUploadEntity.builder().id(7L).blogPostId(100L).uploaderId(1L)
                .scopeType("TEAM").scopeId(12L).s3Key(KEY).mediaType("VIDEO")
                .contentType("video/mp4").fileSize(50L).processingStatus("READY").build();
        when(bodyResolver.extractR2Keys(original.getBody())).thenReturn(List.of(KEY));
        when(mediaRepository.findForPostBinding(anyCollection())).thenReturn(List.of(media));
    }

    private void successfulSave() {
        when(mediaRepository.save(any())).thenAnswer(invocation ->
                ((BlogMediaUploadEntity) invocation.getArgument(0)).toBuilder().id(8L).build());
    }

    @Test
    void 複製元とは異なるキーと台帳とbindingを発行する() {
        successfulSave();
        when(bodyResolver.replaceKeys(eq(original.getBody()), anyMap())).thenAnswer(invocation ->
                original.getBody().replace(KEY, ((java.util.Map<String, String>) invocation.getArgument(1)).get(KEY)));
        service.copyMedia(original, copy, 1L);
        ArgumentCaptor<BlogMediaUploadEntity> saved = ArgumentCaptor.forClass(BlogMediaUploadEntity.class);
        verify(mediaRepository).save(saved.capture());
        var destination = saved.getValue();
        assertThat(destination.getS3Key()).startsWith("blog/TEAM/12/").isNotEqualTo(KEY);
        assertThat(destination.getBlogPostId()).isEqualTo(101L);
        assertThat(copy.getBody()).contains(destination.getS3Key()).doesNotContain(KEY);
        verify(storageService).copyObject(KEY, destination.getS3Key());
        var target = BlogMediaAclService.targetOf(destination.toBuilder().id(8L).build());
        verify(aclService).claimPending(destination.getS3Key(), 1L, target.scope(), target.parent(), target.binding());
        verifyNoInteractions(cleanupService);
    }

    @Test
    void 別記事の台帳を複製元に使わせない() {
        when(mediaRepository.findForPostBinding(anyCollection())).thenReturn(List.of(media.toBuilder().blogPostId(99L).build()));
        assertThatThrownBy(() -> service.copyMedia(original, copy, 1L)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(storageService, aclService, quotaService);
    }

    @Test
    void 未claimの複製元は外部コピー前に拒否する() {
        when(accessService.generateDownloadUrl(anyString(), any(), any(), any(), any()))
                .thenThrow(new BusinessException(StorageErrorCode.ACL_NOT_FOUND));
        assertThatThrownBy(() -> service.copyMedia(original, copy, 1L)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(storageService, aclService, quotaService);
    }

    // CMP-261217-0206: 旧「クォータ拒否なら新規台帳を保存しない」は、手本の順（行を保存 → 一括の within-quota → R2 複製）に
    // 合わせて「拒否なら R2 を一度も呼ばない（UT）」と「拒否なら行がコミットされない（実 DB の AC-42a）」に置き換えた。

    @Test
    void コピーの曖昧な失敗でも新しいキーだけを補償削除する() {
        successfulSave();
        doThrow(new IllegalStateException("copy failed")).when(storageService).copyObject(eq(KEY), anyString());
        assertThatThrownBy(() -> service.copyMedia(original, copy, 1L)).isInstanceOf(IllegalStateException.class);
        verify(cleanupService).cleanup(argThat(key -> key.startsWith("blog/TEAM/12/") && !key.equals(KEY)), any());
        verify(aclService, never()).claimPending(anyString(), anyLong(), any(), any(), any());
    }

    @Test
    void 完了後のDBロールバックでも複製先のみを削除する() {
        successfulSave();
        TransactionSynchronizationManager.initSynchronization();
        try {
            service.copyMedia(original, copy, 1L);
            verifyNoInteractions(cleanupService);
            TransactionSynchronizationManager.getSynchronizations().forEach(sync ->
                    sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
            verify(cleanupService).cleanup(argThat(key -> !KEY.equals(key)), any());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    // ==================== CMP-261217-0206 A3 ブログ複製の付け替え ====================

    @Nested
    @DisplayName("CMP-261217-0206 A3 行を保存 → 一括の within-quota を 1 回 → R2 複製の順")
    class WithinQuota0206 {
        private static final String KEY_A = "blog/TEAM/12/a.jpg";
        private static final String KEY_B = "blog/TEAM/12/b.jpg";
        private static final String KEY_C = "blog/TEAM/12/c.jpg";
        private final AtomicLong ids = new AtomicLong(200L);

        private BlogMediaUploadEntity source(long id, String key, long size) {
            return BlogMediaUploadEntity.builder().id(id).blogPostId(100L).uploaderId(1L)
                    .scopeType("TEAM").scopeId(12L).s3Key(key).mediaType("IMAGE")
                    .contentType("image/jpeg").fileSize(size).processingStatus("READY").build();
        }

        /** 本文に 3 件（10・20・30 バイト）を持つ元記事を置き、保存した行に 201・202・203 の ID を振る。 */
        @BeforeEach
        void threeMedia() {
            when(bodyResolver.extractR2Keys(original.getBody())).thenReturn(List.of(KEY_A, KEY_B, KEY_C));
            when(mediaRepository.findForPostBinding(anyCollection())).thenReturn(List.of(
                    source(1L, KEY_A, 10L), source(2L, KEY_B, 20L), source(3L, KEY_C, 30L)));
            when(mediaRepository.save(any())).thenAnswer(invocation ->
                    ((BlogMediaUploadEntity) invocation.getArgument(0)).toBuilder().id(ids.incrementAndGet()).build());
        }

        private List<StorageQuotaService.UploadUsage> expectedUsages() {
            return List.of(new StorageQuotaService.UploadUsage(201L, 10L),
                    new StorageQuotaService.UploadUsage(202L, 20L),
                    new StorageQuotaService.UploadUsage(203L, 30L));
        }

        @Test
        @DisplayName("AC-17u 3 件の複製は、行を 3 件保存 → 一括の within-quota を合計で 1 回 → copyObject 3 回の順")
        void AC17u_行を保存してから一括withinQuotaを1回呼びその後に複製する() {
            when(bodyResolver.replaceKeys(any(), anyMap())).thenReturn(original.getBody());

            service.copyMedia(original, copy, 1L);

            InOrder inOrder = inOrder(mediaRepository, quotaService, storageService);
            inOrder.verify(mediaRepository, times(3)).save(any());
            inOrder.verify(quotaService).recordUploadsWithinQuota(StorageScopeType.TEAM, 12L, expectedUsages(),
                    StorageFeatureType.CMS, BlogMediaService.REFERENCE_TYPE, 1L);
            inOrder.verify(storageService, times(3)).copyObject(anyString(), anyString());
            verify(quotaService, never()).checkQuota(any(), anyLong(), anyLong());
            verify(quotaService, never()).recordUpload(any(), anyLong(), anyLong(), any(), anyString(), any(), any());
            verifyNoMoreInteractions(quotaService);
        }

        @Test
        @DisplayName("AC-17u 容量超過なら StorageQuotaExceededException（STORAGE_QUOTA_001）をそのまま投げ、copyObject を一度も呼ばない")
        void AC17u_容量超過ならcopyObjectを呼ばない() {
            StorageQuotaExceededException exceeded =
                    new StorageQuotaExceededException(StorageScopeType.TEAM, 12L, 60L, 100L, 120L);
            doThrow(exceeded).when(quotaService).recordUploadsWithinQuota(any(), anyLong(), anyList(), any(),
                    anyString(), anyLong());

            assertThatThrownBy(() -> service.copyMedia(original, copy, 1L)).isSameAs(exceeded)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("STORAGE_QUOTA_001"));
            verifyNoInteractions(storageService, cleanupService);
            verify(aclService, never()).claimPending(anyString(), anyLong(), any(), any(), any());
        }

        @Test
        @DisplayName("AC-42b 3 件中 2 件目の R2 複製が失敗すると、補償削除は複製を試みた新しいキー 2 件だけで、元のキーは消さない")
        void AC42b_2件目の複製失敗では試みた新しいキーだけを補償削除する() {
            List<String> newKeys = new ArrayList<>();
            doAnswer(invocation -> {
                newKeys.add(invocation.getArgument(1));
                if (newKeys.size() == 2) {
                    throw new IllegalStateException("copy failed");
                }
                return null;
            }).when(storageService).copyObject(anyString(), anyString());

            assertThatThrownBy(() -> service.copyMedia(original, copy, 1L)).isInstanceOf(IllegalStateException.class);

            ArgumentCaptor<String> cleaned = ArgumentCaptor.forClass(String.class);
            verify(cleanupService, times(2)).cleanup(cleaned.capture(), any());
            assertThat(cleaned.getAllValues()).containsExactlyElementsOf(newKeys)
                    .doesNotContain(KEY_A, KEY_B, KEY_C);
            verify(storageService, times(2)).copyObject(anyString(), anyString());
        }

        @Test
        @DisplayName("AC-42c 複製に成功した後で DB がロールバックしても、新しいキーを 1 回だけ補償削除する（元のキーは消さない）")
        void AC42c_成功後のロールバックでも新しいキーを1回だけ補償削除する() {
            when(bodyResolver.replaceKeys(any(), anyMap())).thenReturn(original.getBody());
            List<String> newKeys = new ArrayList<>();
            doAnswer(invocation -> newKeys.add(invocation.getArgument(1))).when(storageService)
                    .copyObject(anyString(), anyString());
            TransactionSynchronizationManager.initSynchronization();
            try {
                service.copyMedia(original, copy, 1L);
                verifyNoInteractions(cleanupService);
                List<TransactionSynchronization> synchronizations = TransactionSynchronizationManager.getSynchronizations();
                synchronizations.forEach(sync -> sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
                synchronizations.forEach(sync -> sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
                ArgumentCaptor<String> cleaned = ArgumentCaptor.forClass(String.class);
                verify(cleanupService, times(3)).cleanup(cleaned.capture(), any());
                assertThat(cleaned.getAllValues()).containsExactlyInAnyOrderElementsOf(newKeys)
                        .doesNotContain(KEY_A, KEY_B, KEY_C);
            } finally {
                TransactionSynchronizationManager.clearSynchronization();
            }
        }

        @Test
        @DisplayName("AC-32 ブログ複製 N 件の加算は一括の within-quota 1 回だけ（件数分の呼び出しにしない）")
        void AC32_N件の複製でも容量APIは1回() {
            when(bodyResolver.replaceKeys(any(), anyMap())).thenReturn(original.getBody());

            service.copyMedia(original, copy, 1L);

            verify(quotaService, times(1)).recordUploadsWithinQuota(any(), anyLong(), anyList(), any(), anyString(),
                    anyLong());
            verifyNoMoreInteractions(quotaService);
        }
    }
}
