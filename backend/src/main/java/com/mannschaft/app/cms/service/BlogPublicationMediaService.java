package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.entity.BlogMediaUploadEntity;
import com.mannschaft.app.cms.entity.BlogPostPublicationRequestMediaEntity;
import com.mannschaft.app.cms.media.BlogBodyMediaResolver;
import com.mannschaft.app.cms.media.BlogMediaAclTarget;
import com.mannschaft.app.cms.media.BlogMediaScope;
import com.mannschaft.app.cms.repository.BlogMediaUploadRepository;
import com.mannschaft.app.cms.repository.BlogPostPublicationRequestMediaRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.StorageErrorCode;
import com.mannschaft.app.common.storage.acl.MultipartContentTarget;
import com.mannschaft.app.common.storage.acl.StorageAccessService;
import com.mannschaft.app.common.storage.acl.StorageAclDownloadRequest;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.common.storage.quota.StorageFeatureType;
import com.mannschaft.app.common.storage.quota.StorageQuotaService;
import com.mannschaft.app.common.storage.quota.StorageScopeType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 掲載申請の画像（CMP-261207-0834。仕様 F06.1「掲載申請フロー」の画像の固定・複製・解放、軍議 AC-48a〜55・77〜85）。
 *
 * <ul>
 *   <li><b>固定</b>（申請時）: スナップショットの本文・カバーが参照する個人スコープの r2Key のうち、台帳に実在し、
 *       {@code UPLOADING} でなく、ACL が CLAIMED で親・binding が一致し、かつ「掲載元の記事に紐づく」か（カバーに限り）
 *       「申請者が上げた未紐付けの画像」であるものだけを固定表へ記録する。</li>
 *   <li><b>複製</b>（承認・即掲載）: 固定中のキーを掲載先スコープ（{@code blog/{TEAM|ORGANIZATION}/{id}/}）へ複製し、写しの
 *       本文・カバーを新しいキーに書き換え、新しいキーを写しの台帳・ACL に登録して掲載先の容量に 1 枚 1 回加算する。
 *       固定した後に複製元が使えなくなっていれば承認を失敗させる（AC-50c）。</li>
 *   <li><b>解放</b>: 再申請の承認で新しい本文・カバーに無い旧版の複製キー、取り下げ・連動で写しの複製キーの紐付けを外し、
 *       既存の孤立掃除で回収させる（容量はそこで 1 回だけ減る。AC-54・77）。</li>
 * </ul>
 *
 * <p>台帳・ACL・容量の照会は画像の枚数に比例させない（台帳 1 回・ACL 1 回・容量の契約の取得とロック 1 回。AC-64a〜64c）。
 * 容量の契約行のロックは写し行の後に取る（ロック順「掲載元 → 申請 → 写し → 容量」）。R2 の複製の後で取引が
 * ロールバックしたら、複製したオブジェクトを補償削除する（{@link BlogMediaCopyCleanupService}。AC-52・83・84）。</p>
 *
 * <p>呼び出し側（{@link BlogPublicationRequestTxService}）の取引に必ず参加する。cms の Repository と共有基盤
 * （common.storage）だけを触る。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BlogPublicationMediaService {

    private final BlogBodyMediaResolver bodyResolver;
    private final BlogMediaUploadRepository mediaRepository;
    private final BlogPostPublicationRequestMediaRepository pinRepository;
    private final StorageAccessService accessService;
    private final StorageAclService aclService;
    private final StorageQuotaService quotaService;
    private final R2StorageService storageService;
    private final BlogMediaCopyCleanupService cleanupService;

    // ═════════════════════════════════════════════════════════════════════
    // 固定
    // ═════════════════════════════════════════════════════════════════════

    /**
     * 申請のスナップショットが参照する適格な個人画像を固定する（AC-48a・50a・50b・79）。
     *
     * @param requestId    申請
     * @param sourcePostId 掲載元の個人記事
     * @param applicantId  申請者
     * @param body         スナップショットの本文
     * @param cover        スナップショットのカバー画像
     * @return 固定したキー（本文 → カバーの出現順）
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public List<String> pin(UUID requestId, Long sourcePostId, Long applicantId, String body, String cover) {
        Set<String> keys = referencedKeys(body, cover);
        if (keys.isEmpty() || applicantId == null) {
            return List.of();
        }
        BlogMediaScope personal = new BlogMediaScope(StorageScopeType.PERSONAL, applicantId);
        // 台帳の行をロックしてから適格性を判定する。孤立掃除（deleteOrphanById）は同じ行を DELETE で確保するので、
        // 判定と固定行の INSERT の間に未紐付けのカバーが消され、消えたキーを固定する競合を防ぐ（検分 P2）。
        // 掃除が先に行を確保していれば、その commit を待ってから読み直し、消えた行は固定しない
        Map<String, BlogMediaUploadEntity> ledger = exactLedger(mediaRepository.findForPostBinding(keys), keys);
        Map<String, BlogMediaUploadEntity> candidates = new LinkedHashMap<>();
        for (String key : keys) {
            BlogMediaUploadEntity media = ledger.get(key);
            if (media == null || !personal.equals(scopeOrNull(media)) || isUploading(media)) {
                continue;
            }
            boolean linkedToSource = Objects.equals(sourcePostId, media.getBlogPostId());
            boolean ownUnlinkedCover = key.equals(cover) && media.getBlogPostId() == null
                    && Objects.equals(applicantId, media.getUploaderId());
            if (linkedToSource || ownUnlinkedCover) {
                candidates.put(key, media);
            }
        }
        Set<String> claimed = claimedKeys(candidates.values());
        List<BlogPostPublicationRequestMediaEntity> pins = new ArrayList<>();
        for (String key : candidates.keySet()) {
            if (claimed.contains(key)) {
                pins.add(BlogPostPublicationRequestMediaEntity.builder()
                        .publicationRequestId(requestId).s3Key(key).build());
            }
        }
        if (!pins.isEmpty()) {
            pinRepository.saveAll(pins);
        }
        return pins.stream().map(BlogPostPublicationRequestMediaEntity::getS3Key).toList();
    }

    /** 申請の固定中のキー。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public List<String> pinnedKeys(UUID requestId) {
        return pinRepository.findByPublicationRequestId(requestId).stream()
                .map(BlogPostPublicationRequestMediaEntity::getS3Key)
                .toList();
    }

    /** 申請の固定を解く（ほかの申請の固定は残す。AC-53・85）。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public void unpin(UUID requestId) {
        pinRepository.deleteByPublicationRequestIdIn(List.of(requestId));
    }

    // ═════════════════════════════════════════════════════════════════════
    // 複製
    // ═════════════════════════════════════════════════════════════════════

    /**
     * 複製の計画を立てる（複製元を確かめ、新しいキーを決め、写しに入れる本文・カバーを書き換える）。外部への書き込みはしない。
     * 固定中のキーの複製元が使えなくなっていれば（台帳に無い・申請者の個人スコープでない・UPLOADING・ACL の失効など）
     * 承認を失敗させる（AC-50c）。
     *
     * @param pinnedKeys     固定中のキー
     * @param applicantId    申請者（複製元の持ち主）
     * @param body           スナップショットの本文
     * @param cover          スナップショットのカバー画像
     * @param teamId         掲載先チーム（組織なら NULL）
     * @param organizationId 掲載先組織（チームなら NULL）
     * @return 複製の計画
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public CopyPlan planCopy(List<String> pinnedKeys, Long applicantId, String body, String cover, Long teamId,
                             Long organizationId) {
        BlogMediaScope target = teamId != null
                ? new BlogMediaScope(StorageScopeType.TEAM, teamId)
                : new BlogMediaScope(StorageScopeType.ORGANIZATION, organizationId);
        if (pinnedKeys == null || pinnedKeys.isEmpty()) {
            return new CopyPlan(body, cover, List.of(), target, applicantId);
        }
        if (applicantId == null) {
            throw new BusinessException(StorageErrorCode.ACL_NOT_FOUND);
        }
        BlogMediaScope personal = new BlogMediaScope(StorageScopeType.PERSONAL, applicantId);
        Set<String> keys = new LinkedHashSet<>(pinnedKeys);
        Map<String, BlogMediaUploadEntity> ledger = exactLedger(mediaRepository.findByS3KeyIn(keys), keys);
        List<BlogMediaUploadEntity> sources = new ArrayList<>();
        for (String key : keys) {
            BlogMediaUploadEntity media = ledger.get(key);
            if (media == null || !personal.equals(scopeOrNull(media)) || isUploading(media)) {
                throw new BusinessException(StorageErrorCode.ACL_NOT_FOUND);
            }
            sources.add(media);
        }
        if (!claimedKeys(sources).containsAll(keys)) {
            // 固定した後に複製元の ACL が失効・付け替えられた。他人のメディアを掲載先へ写さない
            throw new BusinessException(StorageErrorCode.ACL_NOT_FOUND);
        }
        List<CopyItem> items = new ArrayList<>();
        Map<String, String> replacements = new LinkedHashMap<>();
        for (BlogMediaUploadEntity source : sources) {
            String newKey = "blog/" + target.scopeType().name() + "/" + target.scopeId() + "/" + UUID.randomUUID()
                    + extensionOf(source.getS3Key());
            items.add(new CopyItem(source, newKey));
            replacements.put(source.getS3Key(), newKey);
        }
        String newBody = body == null ? null : bodyResolver.replaceKeys(body, replacements);
        String newCover = cover == null ? null : replacements.getOrDefault(cover, cover);
        return new CopyPlan(newBody, newCover, items, target, applicantId);
    }

    /**
     * 計画どおりに複製する。写しの行（保存・ロック済み）の後に、掲載先の容量の契約行をロックして判定・加算する。
     *
     * @param plan      {@link #planCopy} の計画（写しの本文・カバーは計画の値で保存済みであること）
     * @param copyId    保存済みの写しの ID
     * @param replacing 既存の写しの中身を差し替えたか（旧版の複製キーの紐付けを外す。AC-54）
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void executeCopy(CopyPlan plan, Long copyId, boolean replacing) {
        if (replacing) {
            Set<String> keep = referencedKeys(plan.body(), plan.cover());
            int unlinked = keep.isEmpty()
                    ? mediaRepository.unlinkFromPosts(List.of(copyId))
                    : mediaRepository.unlinkFromPostExcept(copyId, keep);
            if (unlinked > 0) {
                log.info("再申請の承認で旧版の複製画像の紐付けを外した: copyPostId={}, count={}", copyId, unlinked);
            }
        }
        if (plan.items().isEmpty()) {
            return;
        }
        BlogMediaScope target = plan.target();
        Long owner = plan.ownerId();
        List<BlogMediaUploadEntity> rows = new ArrayList<>();
        for (CopyItem item : plan.items()) {
            BlogMediaUploadEntity source = item.source();
            rows.add(BlogMediaUploadEntity.builder()
                    .blogPostId(copyId).uploaderId(owner)
                    .scopeType(target.scopeType().name()).scopeId(target.scopeId())
                    .s3Key(item.newKey()).mediaType(source.getMediaType())
                    .contentType(source.getContentType()).fileSize(source.getFileSize())
                    .processingStatus(source.getProcessingStatus()).build());
        }
        List<BlogMediaUploadEntity> saved = mediaRepository.saveAll(rows);
        // 容量（ロック順の 4 番目）: 契約行をロックしてから判定し、まとめて加算する。超えれば R2 へは何も複製しない
        quotaService.recordUploadsWithinQuota(target.scopeType(), target.scopeId(),
                saved.stream().map(m -> new StorageQuotaService.UploadUsage(m.getId(), m.getFileSize())).toList(),
                StorageFeatureType.CMS, BlogMediaService.REFERENCE_TYPE, owner);
        List<StorageAclService.ClaimedRegistration> acls = new ArrayList<>();
        for (BlogMediaUploadEntity media : saved) {
            MultipartContentTarget acl = BlogMediaAclTarget.from(media);
            acls.add(new StorageAclService.ClaimedRegistration(media.getS3Key(), owner, acl.scope(),
                    media.getContentType(), acl.parent(), acl.binding()));
        }
        aclService.registerClaimed(acls);

        List<String> copiedKeys = new ArrayList<>();
        registerCompensation(copiedKeys, target);
        for (CopyItem item : plan.items()) {
            copiedKeys.add(item.newKey());
            storageService.copyObject(item.source().getS3Key(), item.newKey());
        }
        log.info("掲載の画像を複製した: copyPostId={}, scope={}/{}, count={}", copyId, target.scopeType(),
                target.scopeId(), copiedKeys.size());
    }

    // ═════════════════════════════════════════════════════════════════════
    // 解放
    // ═════════════════════════════════════════════════════════════════════

    /**
     * 取り下げた写しの複製画像の紐付けを外す（AC-77。写しの件数に比例しない 1 本の UPDATE）。
     *
     * @param copyPostIds 取り下げた写し
     * @return 紐付けを外した行数
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public int unlinkCopies(Collection<Long> copyPostIds) {
        if (copyPostIds == null || copyPostIds.isEmpty()) {
            return 0;
        }
        return mediaRepository.unlinkFromPosts(copyPostIds);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 内部
    // ═════════════════════════════════════════════════════════════════════

    /** 取引が確定しなかったら、R2 へ複製したオブジェクトを補償削除する（R2 の操作は取り消せないため）。 */
    private void registerCompensation(List<String> copiedKeys, BlogMediaScope scope) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == STATUS_COMMITTED) {
                    return;
                }
                for (String key : copiedKeys) {
                    try {
                        cleanupService.cleanup(key, scope);
                    } catch (RuntimeException failure) {
                        log.error("掲載の画像複製の補償削除を記録できませんでした: key={}", key, failure);
                    }
                }
            }
        });
    }

    /** 本文の画像キーとカバー画像（{@code blog/} で始まるもの）を出現順・重複なしで。 */
    private Set<String> referencedKeys(String body, String cover) {
        Set<String> keys = new LinkedHashSet<>(bodyResolver.extractR2Keys(body));
        if (cover != null && cover.startsWith("blog/")) {
            keys.add(cover);
        }
        return keys;
    }

    /**
     * 1 回で引いた台帳の行から、キーが厳密に一致する行だけを返す（台帳の照合順序は大文字小文字を区別しないことがあるため、
     * 別の利用者の大文字小文字違いのキーを拾わない）。
     */
    private static Map<String, BlogMediaUploadEntity> exactLedger(Collection<BlogMediaUploadEntity> rows,
                                                                  Collection<String> keys) {
        Map<String, BlogMediaUploadEntity> byKey = new HashMap<>();
        for (BlogMediaUploadEntity media : rows) {
            if (media.getS3Key() != null && keys.contains(media.getS3Key())) {
                byKey.put(media.getS3Key(), media);
            }
        }
        return byKey;
    }

    /** ACL を 1 回で照合し、CLAIMED で親・binding が台帳の行と一致するキーを返す。 */
    private Set<String> claimedKeys(Collection<BlogMediaUploadEntity> media) {
        if (media.isEmpty()) {
            return Set.of();
        }
        List<StorageAclDownloadRequest> requests = new ArrayList<>();
        for (BlogMediaUploadEntity entry : media) {
            MultipartContentTarget target = BlogMediaAclTarget.from(entry);
            requests.add(new StorageAclDownloadRequest(entry.getS3Key(), target.scope(), target.parent(),
                    target.binding()));
        }
        return accessService.filterClaimedContentBound(requests);
    }

    private static BlogMediaScope scopeOrNull(BlogMediaUploadEntity media) {
        if (media.getScopeType() == null || media.getScopeId() == null || media.getId() == null) {
            return null;
        }
        try {
            return new BlogMediaScope(StorageScopeType.valueOf(media.getScopeType()), media.getScopeId());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static boolean isUploading(BlogMediaUploadEntity media) {
        return "UPLOADING".equals(media.getProcessingStatus());
    }

    /** 元のキーの拡張子（{@code .png} など。無ければ空）。 */
    private static String extensionOf(String key) {
        String name = key.substring(key.lastIndexOf('/') + 1);
        int dot = name.lastIndexOf('.');
        if (dot <= 0 || dot == name.length() - 1) {
            return "";
        }
        String ext = name.substring(dot);
        return ext.matches("\\.[A-Za-z0-9]{1,8}") ? ext : "";
    }

    /** 複製の 1 枚分（複製元の台帳の行と新しいキー）。サービスの外へ台帳のエンティティを出さないよう非公開にする。 */
    record CopyItem(BlogMediaUploadEntity source, String newKey) {
    }

    /**
     * 複製の計画。
     *
     * @param body    写しに入れる本文（固定中のキーを新しいキーに書き換えた後）
     * @param cover   写しに入れるカバー画像（同上）
     * @param items   複製する画像
     * @param target  掲載先のスコープ
     * @param ownerId 複製した画像の台帳・ACL の持ち主（申請者）
     */
    public record CopyPlan(String body, String cover, List<CopyItem> items, BlogMediaScope target, Long ownerId) {
    }
}
