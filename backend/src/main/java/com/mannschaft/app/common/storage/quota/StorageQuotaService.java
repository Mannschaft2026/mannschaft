package com.mannschaft.app.common.storage.quota;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.storage.quota.entity.StoragePlanEntity;
import com.mannschaft.app.common.storage.quota.entity.StorageSubscriptionEntity;
import com.mannschaft.app.common.storage.quota.entity.StorageUsageLogEntity;
import com.mannschaft.app.common.storage.quota.repository.StoragePlanRepository;
import com.mannschaft.app.common.storage.quota.repository.StorageSubscriptionRepository;
import com.mannschaft.app.common.storage.quota.repository.StorageUsageLogRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * F13 統合ストレージクォータサービス。
 *
 * <p>各機能（F03.15 個人時間割メモ添付・F04.2 チャット・F03.14 スケジュールメディア・F04.1 タイムライン・
 * F06.1 CMS・F06.2 ギャラリー・F05.5 ファイル共有 等）の R2 アップロード経路は、本サービスを通じて
 * 容量チェック・使用量計上・削除時の減算を行う。</p>
 *
 * <p>API シグネチャは設計書 §4「クォータチェック共通フロー」に準拠する。</p>
 *
 * @see <a href="../../../../../../../docs/cross-cutting/storage_quota.md">設計書</a>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class StorageQuotaService {

    private final StoragePlanRepository planRepository;
    private final StorageSubscriptionRepository subscriptionRepository;
    private final StorageUsageLogRepository usageLogRepository;
    private final StorageSubscriptionProvisioningService subscriptionProvisioningService;

    /**
     * アップロード前のクォータチェック。
     *
     * <p>容量超過時は {@link StorageQuotaExceededException} をスローする。
     * 呼び出し元の機能サービスは、これをキャッチしてユーザー向けの固有エラーコードに
     * 変換してから再スローしてもよい。</p>
     *
     * <p>サブスクリプションが未作成の場合は、デフォルトプランで自動作成する（{@code REQUIRES_NEW}
     * トランザクションで分離して作成する）。</p>
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープ ID（organizations.id / teams.id / users.id）
     * @param fileSizeBytes 追加しようとしているファイルサイズ（バイト）
     */
    public void checkQuota(StorageScopeType scopeType, Long scopeId, long fileSizeBytes) {
        if (fileSizeBytes < 0) {
            throw new IllegalArgumentException("fileSizeBytes must be >= 0");
        }
        StorageSubscriptionEntity subscription = ensureSubscription(scopeType, scopeId);
        assertWithinQuota(scopeType, scopeId, subscription, fileSizeBytes);
    }

    /**
     * 契約行をロックしてから容量を判定し、複数ファイルの使用量をまとめて加算する（CMP-261207-0834 の掲載申請の画像複製）。
     *
     * <p>判定と加算を同じ行ロックの中で行うので、並行する加算と合わせて上限を超えることがない（判定と加算が分かれた
     * {@link #checkQuota} → {@link #recordUpload} の間に割り込まれない）。契約の取得とロックはファイルの件数によらず
     * 1 回で、使用量ログだけをファイルごとに 1 行書く。上限の判定は {@link #checkQuota} と同じ（基本容量内は可、
     * 超過は超過課金なしなら不可、ありなら {@code max_bytes} まで可）。超えれば {@link StorageQuotaExceededException}。</p>
     *
     * @param scopeType     スコープ種別
     * @param scopeId       スコープ ID
     * @param uploads       加算するファイル（参照 ID とサイズ）
     * @param featureType   機能種別
     * @param referenceType 使用量ログの参照テーブル名
     * @param actorId       操作者
     */
    @Transactional
    public void recordUploadsWithinQuota(StorageScopeType scopeType, Long scopeId, List<UploadUsage> uploads,
                                         StorageFeatureType featureType, String referenceType, Long actorId) {
        if (uploads == null || uploads.isEmpty()) {
            return;
        }
        long total = 0L;
        for (UploadUsage upload : uploads) {
            if (upload.fileSizeBytes() < 0) {
                throw new IllegalArgumentException("fileSizeBytes must be >= 0");
            }
            total = Math.addExact(total, upload.fileSizeBytes());
        }
        // 契約の存在を先に保証してから悲観ロックを取る。未作成のまま FOR UPDATE すると、REPEATABLE READ では一意索引の
        // 隙間にロックが掛かり、REQUIRES_NEW の自動作成（同じキーの INSERT）がこの取引のロック解放を待って
        // タイムアウトする（CMP-261207-0834 検分 P1。存在確認はロックの無い読み取りなので隙間ロックを取らない）。
        // 存在確認は exists で行い、契約の Entity をこの取引の永続化コンテキストへ載せない。載せてしまうと後続の
        // findForUpdate はロックを取っても管理中の同じインスタンス（ロック前に読んだ古い使用量）を返し、待機中に
        // 他の取引がコミットした加算を上書きで失う（契約に @Version は無い。再検分 P1）。自動作成は別 Bean の
        // REQUIRES_NEW（別の永続化コンテキスト）で行うので、作った Entity もこの取引の永続化コンテキストには載らない
        if (!subscriptionRepository.existsByScopeTypeAndScopeId(scopeType.name(), scopeId)) {
            subscriptionProvisioningService.getOrCreateDefault(scopeType, scopeId);
        }
        StorageSubscriptionEntity locked = subscriptionRepository.findForUpdate(scopeType.name(), scopeId)
                .orElseThrow(() -> new BusinessException(StorageQuotaErrorCode.SUBSCRIPTION_NOT_FOUND));
        assertWithinQuota(scopeType, scopeId, locked, total);
        long running = locked.getUsedBytes() != null ? locked.getUsedBytes() : 0L;
        locked.applyDelta(total, uploads.size());
        StorageSubscriptionEntity saved = subscriptionRepository.save(locked);
        List<StorageUsageLogEntity> logs = new ArrayList<>();
        for (UploadUsage upload : uploads) {
            running += upload.fileSizeBytes();
            logs.add(StorageUsageLogEntity.builder()
                    .subscriptionId(saved.getId())
                    .deltaBytes(upload.fileSizeBytes())
                    .afterBytes(running)
                    .featureType(featureType.name())
                    .referenceType(referenceType)
                    .referenceId(upload.referenceId())
                    .action(StorageActionType.UPLOAD.name())
                    .actorId(actorId)
                    .build());
        }
        usageLogRepository.saveAll(logs);
        log.info("F13 ストレージ使用量を一括更新: scope={}/{}, files={}, delta={}, after={}, feature={}",
                scopeType, scopeId, uploads.size(), total, saved.getUsedBytes(), featureType);
    }

    /** {@link #recordUploadsWithinQuota} の 1 ファイル分。 */
    public record UploadUsage(Long referenceId, long fileSizeBytes) {
    }

    /** 契約の使用量にファイルを足しても上限内か（超えれば {@link StorageQuotaExceededException}）。 */
    private void assertWithinQuota(StorageScopeType scopeType, Long scopeId, StorageSubscriptionEntity subscription,
                                   long fileSizeBytes) {
        StoragePlanEntity plan = planRepository.findById(subscription.getPlanId())
                .orElseThrow(() -> new BusinessException(StorageQuotaErrorCode.SUBSCRIPTION_NOT_FOUND));

        long used = subscription.getUsedBytes() != null ? subscription.getUsedBytes() : 0L;
        long included = plan.getIncludedBytes() != null ? plan.getIncludedBytes() : 0L;
        long projected = used + fileSizeBytes;

        // included_bytes 内なら必ず許可
        if (projected <= included) {
            return;
        }
        // included_bytes 超過 → 超過課金が NULL の場合はハードブロック
        if (plan.getPricePerExtraGb() == null) {
            throw new StorageQuotaExceededException(scopeType, scopeId, fileSizeBytes, used, included);
        }
        // max_bytes が設定されていれば追加判定
        Long maxBytes = plan.getMaxBytes();
        if (maxBytes != null && projected > maxBytes) {
            throw new StorageQuotaExceededException(scopeType, scopeId, fileSizeBytes, used, maxBytes);
        }
        // 超過課金あり、max_bytes 内 → 許可（Phase 8 で実課金）
    }

    /**
     * アップロード完了後の使用量加算。
     *
     * <p>同一トランザクション内で {@code storage_subscriptions.used_bytes} と
     * {@code storage_usage_logs} を更新する。</p>
     */
    @Transactional
    public void recordUpload(StorageScopeType scopeType, Long scopeId,
                              long fileSizeBytes, StorageFeatureType featureType,
                              String referenceType, Long referenceId, Long actorId) {
        applyDelta(scopeType, scopeId, fileSizeBytes, +1, featureType,
                referenceType, referenceId, null, actorId, StorageActionType.UPLOAD);
    }

    /**
     * 契約行をロックしてから、ロック後の使用量で容量を判定し、1 ファイル分の使用量を加算する（CMP-261217-0206 S-4）。
     *
     * <p><b>スタブ（CMP-261217-0206 第 1 陣・試練のために置いた）</b>。試練（テスト先行）をコンパイルできるようにシグネチャだけを
     * 置いている。本体は第 3 陣で実装する（設計: 判定は {@link #checkQuota} と同じ式をロック後の値で行い、超過・桁あふれは
     * {@link StorageQuotaExceededException}、負のサイズは {@link IllegalArgumentException}）。</p>
     */
    @Transactional
    public void recordUploadWithinQuota(StorageScopeType scopeType, Long scopeId,
                                        long fileSizeBytes, StorageFeatureType featureType,
                                        String referenceType, Long referenceId, Long actorId) {
        throw new UnsupportedOperationException("CMP-261217-0206 第 3 陣で実装する（試練のためのスタブ）");
    }

    /**
     * {@link #recordUploadWithinQuota} の UUID 主キー版（CMP-261217-0206 S-4）。
     *
     * <p><b>スタブ（CMP-261217-0206 第 1 陣・試練のために置いた）</b>。本体は第 3 陣で実装する。</p>
     */
    @Transactional
    public void recordUuidUploadWithinQuota(StorageScopeType scopeType, Long scopeId,
                                            long fileSizeBytes, StorageFeatureType featureType,
                                            String referenceType, UUID referenceUuid, Long actorId) {
        throw new UnsupportedOperationException("CMP-261217-0206 第 3 陣で実装する（試練のためのスタブ）");
    }

    /** UUID主キーを持つコンテンツのアップロード使用量を記録する。 */
    @Transactional
    public void recordUuidUpload(StorageScopeType scopeType, Long scopeId,
                                 long fileSizeBytes, StorageFeatureType featureType,
                                 String referenceType, UUID referenceUuid, Long actorId) {
        applyDelta(scopeType, scopeId, fileSizeBytes, +1, featureType,
                referenceType, null, referenceUuid, actorId, StorageActionType.UPLOAD);
    }

    /**
     * ファイル削除後の使用量減算。
     */
    @Transactional
    public void recordDeletion(StorageScopeType scopeType, Long scopeId,
                                long fileSizeBytes, StorageFeatureType featureType,
                                String referenceType, Long referenceId, Long actorId) {
        applyDelta(scopeType, scopeId, -fileSizeBytes, -1, featureType,
                referenceType, referenceId, null, actorId, StorageActionType.DELETE);
    }

    /** UUID主キーを持つコンテンツの削除使用量を記録する。 */
    @Transactional
    public void recordUuidDeletion(StorageScopeType scopeType, Long scopeId,
                                   long fileSizeBytes, StorageFeatureType featureType,
                                   String referenceType, UUID referenceUuid, Long actorId) {
        applyDelta(scopeType, scopeId, -fileSizeBytes, -1, featureType,
                referenceType, null, referenceUuid, actorId, StorageActionType.DELETE);
    }

    // ---- Internal ----

    private void applyDelta(StorageScopeType scopeType, Long scopeId,
                            long deltaBytes, int deltaCount,
                            StorageFeatureType featureType,
                            String referenceType, Long referenceId, UUID referenceUuid, Long actorId,
                            StorageActionType action) {
        StorageSubscriptionEntity subscription = ensureSubscription(scopeType, scopeId);
        // 悲観ロックで取り直す（lost update 防止）
        StorageSubscriptionEntity locked = subscriptionRepository
                .findForUpdate(scopeType.name(), scopeId)
                .orElse(subscription);
        locked.applyDelta(deltaBytes, deltaCount);
        StorageSubscriptionEntity saved = subscriptionRepository.save(locked);

        StorageUsageLogEntity logEntity = StorageUsageLogEntity.builder()
                .subscriptionId(saved.getId())
                .deltaBytes(deltaBytes)
                .afterBytes(saved.getUsedBytes())
                .featureType(featureType.name())
                .referenceType(referenceType)
                .referenceId(referenceId)
                .referenceUuid(referenceUuid)
                .action(action.name())
                .actorId(actorId)
                .build();
        usageLogRepository.save(logEntity);

        log.info("F13 ストレージ使用量を更新: scope={}/{}, delta={}, after={}, feature={}, action={}",
                scopeType, scopeId, deltaBytes, saved.getUsedBytes(), featureType, action);
    }

    /**
     * サブスクリプションを取得し、未存在ならデフォルトプランで自動作成する。
     *
     * <p>存在確認（読み取り）は本メソッド内で行い、<b>未存在時の作成は
     * {@link StorageSubscriptionProvisioningService#getOrCreateDefault} に委譲する</b>。
     * 作成は別 Bean の {@code REQUIRES_NEW} トランザクションで実行されるため、
     * 外側が {@code readOnly = true}（レプリカ）でも INSERT は必ずプライマリで行われる
     * （自己呼び出しによる {@code REQUIRES_NEW} 無効化と read-only コネクションでの INSERT を根治）。</p>
     */
    private StorageSubscriptionEntity ensureSubscription(StorageScopeType scopeType, Long scopeId) {
        return subscriptionRepository.findByScopeTypeAndScopeId(scopeType.name(), scopeId)
                .orElseGet(() -> subscriptionProvisioningService.getOrCreateDefault(scopeType, scopeId));
    }
}
