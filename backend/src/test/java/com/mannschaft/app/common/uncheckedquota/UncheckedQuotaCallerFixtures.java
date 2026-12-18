package com.mannschaft.app.common.uncheckedquota;

import com.mannschaft.app.common.storage.quota.StorageFeatureType;
import com.mannschaft.app.common.storage.quota.StorageQuotaService;
import com.mannschaft.app.common.storage.quota.StorageScopeType;
import com.mannschaft.app.filesharing.entity.SharedFolderEntity;
import com.mannschaft.app.filesharing.service.SharedFileQuotaService;

import java.util.List;
import java.util.UUID;

/**
 * CMP-261217-0206 AC-46b 番人の対照試験用の呼び出し元（実行しない。ArchUnit で取り込むだけ）。
 *
 * <p>Spring の Bean にしない（{@code @Service} 等を付けない）。陽性（許可リストに無いクラスからの上限判定の無い加算）と
 * 陰性（within-quota・減算・目安の判定）を並べる。</p>
 */
public final class UncheckedQuotaCallerFixtures {

    private UncheckedQuotaCallerFixtures() {
    }

    /** 陽性: 許可リストに無いクラスが recordUpload を直接呼ぶ。 */
    public static final class UnlistedDirectCaller {
        private final StorageQuotaService quotaService;

        public UnlistedDirectCaller(StorageQuotaService quotaService) {
            this.quotaService = quotaService;
        }

        public void confirm(Long scopeId, long bytes) {
            quotaService.recordUpload(StorageScopeType.TEAM, scopeId, bytes, StorageFeatureType.CMS, "x", 1L, null);
        }
    }

    /** 陽性: ラムダの中で recordUuidUpload を呼ぶ（外側のクラスに寄せて検出する）。 */
    public static final class UnlistedLambdaCaller {
        private final StorageQuotaService quotaService;

        public UnlistedLambdaCaller(StorageQuotaService quotaService) {
            this.quotaService = quotaService;
        }

        public Runnable later(Long scopeId, long bytes) {
            return () -> quotaService.recordUuidUpload(StorageScopeType.TEAM, scopeId, bytes,
                    StorageFeatureType.SCHEDULE_MEDIA, "x", UUID.randomUUID(), null);
        }
    }

    /** 陽性: 匿名クラスの中で recordUpload を呼ぶ。 */
    public static final class UnlistedAnonymousCaller {
        private final StorageQuotaService quotaService;

        public UnlistedAnonymousCaller(StorageQuotaService quotaService) {
            this.quotaService = quotaService;
        }

        public Runnable later(Long scopeId, long bytes) {
            return new Runnable() {
                @Override
                public void run() {
                    quotaService.recordUpload(StorageScopeType.TEAM, scopeId, bytes, StorageFeatureType.CMS, "x", 1L,
                            null);
                }
            };
        }
    }

    /** 陽性: 共有ファイルの窓口の、上限判定の無い旧 API を呼ぶ。 */
    public static final class SharedFileLegacyCaller {
        private final SharedFileQuotaService sharedFileQuotaService;

        public SharedFileLegacyCaller(SharedFileQuotaService sharedFileQuotaService) {
            this.sharedFileQuotaService = sharedFileQuotaService;
        }

        public void confirm(SharedFolderEntity folder, long bytes) {
            sharedFileQuotaService.recordFileUpload(folder, 1L, bytes, null);
            sharedFileQuotaService.recordVersionUpload(folder, 2L, bytes, null);
        }
    }

    /** 陰性: within-quota・減算・目安の判定だけを呼ぶ。 */
    public static final class WithinQuotaCaller {
        private final StorageQuotaService quotaService;
        private final SharedFileQuotaService sharedFileQuotaService;

        public WithinQuotaCaller(StorageQuotaService quotaService, SharedFileQuotaService sharedFileQuotaService) {
            this.quotaService = quotaService;
            this.sharedFileQuotaService = sharedFileQuotaService;
        }

        public void confirm(Long scopeId, SharedFolderEntity folder, long bytes) {
            quotaService.checkQuota(StorageScopeType.TEAM, scopeId, bytes);
            quotaService.recordUploadWithinQuota(StorageScopeType.TEAM, scopeId, bytes, StorageFeatureType.CMS, "x",
                    1L, null);
            quotaService.recordUuidUploadWithinQuota(StorageScopeType.TEAM, scopeId, bytes,
                    StorageFeatureType.SCHEDULE_MEDIA, "x", UUID.randomUUID(), null);
            quotaService.recordUploadsWithinQuota(StorageScopeType.TEAM, scopeId,
                    List.of(new StorageQuotaService.UploadUsage(1L, bytes)), StorageFeatureType.CMS, "x", null);
            quotaService.recordDeletion(StorageScopeType.TEAM, scopeId, bytes, StorageFeatureType.CMS, "x", 1L, null);
            quotaService.recordUuidDeletion(StorageScopeType.TEAM, scopeId, bytes, StorageFeatureType.SCHEDULE_MEDIA,
                    "x", UUID.randomUUID(), null);
            sharedFileQuotaService.recordFileUploadWithinQuota(folder, 1L, bytes, null);
            sharedFileQuotaService.recordVersionUploadWithinQuota(folder, 2L, bytes, null);
            sharedFileQuotaService.recordFileDeletion(folder, 1L, bytes, null);
        }
    }

    /** 陰性（許可リストに載せた場合）: 上限判定の無い加算を呼ぶが、試験で許可リストに足す。 */
    public static final class AllowlistedCaller {
        private final StorageQuotaService quotaService;

        public AllowlistedCaller(StorageQuotaService quotaService) {
            this.quotaService = quotaService;
        }

        public void confirm(Long scopeId, long bytes) {
            quotaService.recordUpload(StorageScopeType.TEAM, scopeId, bytes, StorageFeatureType.GALLERY, "x", 1L, null);
        }
    }
}
