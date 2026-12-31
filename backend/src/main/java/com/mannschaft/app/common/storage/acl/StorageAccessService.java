package com.mannschaft.app.common.storage.acl;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.storage.StorageErrorCode;
import com.mannschaft.app.common.storage.StorageService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * CONTENT_BOUND ACL を唯一の入口として保護ダウンロード URL を発行するサービス。
 *
 * <p>ドメイン側の閲覧認可を通過した後で、file key・期待スコープ・親コンテンツ参照・
 * attachment binding の全てを台帳と照合する。未知キー、PENDING、別テナントの scope、
 * 親または binding の不一致は同じ {@link StorageErrorCode#ACL_NOT_FOUND} に正規化し、
 * 存在有無を開示しない。</p>
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class StorageAccessService {

    private final StorageAclRepository repository;
    private final StorageService storageService;

    /**
     * 単一 attachment 向けの厳格 API。照合に失敗した場合は必ず 404 相当で失敗する。
     */
    public String generateDownloadUrl(String fileKey, StorageAclScope expectedScope,
                                      StorageAclContentReference expectedParent,
                                      StorageAclAttachmentBinding expectedBinding,
                                      Duration requestedTtl) {
        requireClaimedContentBound(new StorageAclDownloadRequest(
                fileKey, expectedScope, expectedParent, expectedBinding));
        return storageService.generateDownloadUrl(fileKey, requestedTtl);
    }

    /**
     * 単一 attachment 向けの厳格 API の保存名つき版（CMP-261225-1536）。
     *
     * <p>ACL 照合 → 実体の存在確認 → 署名の順に行う。照合に失敗した場合と実体が無い場合は、同じ 404 相当で失敗する。
     * 存在確認の通信障害は呼び出し元へそのまま伝える。</p>
     *
     * <p>存在確認は外部の保存先への通信なので、このメソッドは自分ではトランザクションを開かない
     * （呼び出し側にトランザクションが無ければ、ACL の照会は派生クエリなのでトランザクションなしで実行される）。
     * {@code readOnly = true} は付けない（レプリカへ振り分けられ、登録直後の添付が未反映で 404 になる。一覧と同じくプライマリを読む）。</p>
     *
     * @param downloadFileName 保存名
     * @param objectExists     保存先に実体があるかの確認
     */
    @Transactional(propagation = Propagation.SUPPORTS)
    public String generateDownloadUrl(String fileKey, StorageAclScope expectedScope,
                                      StorageAclContentReference expectedParent,
                                      StorageAclAttachmentBinding expectedBinding,
                                      Duration requestedTtl, String downloadFileName,
                                      Predicate<String> objectExists) {
        requireClaimedContentBound(new StorageAclDownloadRequest(
                fileKey, expectedScope, expectedParent, expectedBinding));
        if (!objectExists.test(fileKey)) {
            throw notFound();
        }
        return storageService.generateDownloadUrl(fileKey, requestedTtl, downloadFileName);
    }

    /**
     * 一覧向けの明示的な寛容 API。
     *
     * <p>ACL 台帳は IN クエリで一度だけ取得する。欠落・未 claim・照合不一致の項目は
     * URL を返さず省略するため、一覧の一件が失効・削除されても他の表示を妨げない。
     * 署名発行自体の失敗は運用障害なので隠蔽せず呼び出し元へ伝播する。</p>
     *
     * <p>同一 file key に異なるスコープ・親参照・binding の要求が混在した場合、その key は
     * URL を一切返さない。Map の値を別行へ誤流用できないよう、曖昧な要求を fail-closed にする。</p>
     */
    public Map<String, String> generateDownloadUrlsForList(
            Collection<StorageAclDownloadRequest> requests, Duration requestedTtl) {
        if (requests == null || requests.isEmpty()) {
            return Map.of();
        }

        Map<String, AccessTuple> tupleByFileKey = new HashMap<>();
        Set<String> ambiguousFileKeys = new HashSet<>();
        for (StorageAclDownloadRequest request : requests) {
            if (!hasFileKey(request)) {
                continue;
            }
            if (!hasCompleteRequest(request)) {
                ambiguousFileKeys.add(request.fileKey());
                continue;
            }
            AccessTuple requestedTuple = AccessTuple.from(request);
            AccessTuple previousTuple = tupleByFileKey.putIfAbsent(request.fileKey(), requestedTuple);
            if (previousTuple != null && !previousTuple.equals(requestedTuple)) {
                ambiguousFileKeys.add(request.fileKey());
            }
        }
        Set<String> fileKeys = new LinkedHashSet<>(tupleByFileKey.keySet());
        fileKeys.removeAll(ambiguousFileKeys);
        if (fileKeys.isEmpty()) {
            return Map.of();
        }

        Map<String, StorageAclEntity> aclByFileKey = new HashMap<>();
        for (StorageAclEntity acl : repository.findByFileKeyIn(fileKeys)) {
            if (acl != null && acl.getFileKey() != null) {
                aclByFileKey.put(acl.getFileKey(), acl);
            }
        }

        Map<String, String> urls = new LinkedHashMap<>();
        for (StorageAclDownloadRequest request : requests) {
            if (!hasCompleteRequest(request) || ambiguousFileKeys.contains(request.fileKey())
                    || urls.containsKey(request.fileKey())) {
                continue;
            }
            StorageAclEntity acl = aclByFileKey.get(request.fileKey());
            if (matchesClaimedContentBoundAcl(acl, request)) {
                urls.put(request.fileKey(), storageService.generateDownloadUrl(
                        request.fileKey(), requestedTtl));
            }
        }
        return urls;
    }

    /**
     * 複数の file key を一括で照合し、CLAIMED・CONTENT_BOUND で期待スコープ・親参照・binding がすべて一致する key だけを返す
     * （署名 URL は発行しない。CMP-261207-0834 の掲載申請の画像の固定・複製元の確認用）。
     *
     * <p>ACL 台帳は IN クエリで一度だけ読む（key の数に比例しない）。照合の条件は {@link #generateDownloadUrl} と同じで、
     * 欠落・未 claim・失効・親や binding の不一致は結果に含めない。同じ key に異なる要求が混在すると曖昧なので、
     * その key は含めない（fail-closed）。</p>
     *
     * @param requests 照合する要求
     * @return 照合に通った file key（要求の順）
     */
    public Set<String> filterClaimedContentBound(Collection<StorageAclDownloadRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            return Set.of();
        }
        Map<String, AccessTuple> tupleByFileKey = new LinkedHashMap<>();
        Set<String> ambiguousFileKeys = new HashSet<>();
        for (StorageAclDownloadRequest request : requests) {
            if (!hasFileKey(request)) {
                continue;
            }
            if (!hasCompleteRequest(request)) {
                ambiguousFileKeys.add(request.fileKey());
                continue;
            }
            AccessTuple previous = tupleByFileKey.putIfAbsent(request.fileKey(), AccessTuple.from(request));
            if (previous != null && !previous.equals(AccessTuple.from(request))) {
                ambiguousFileKeys.add(request.fileKey());
            }
        }
        tupleByFileKey.keySet().removeAll(ambiguousFileKeys);
        if (tupleByFileKey.isEmpty()) {
            return Set.of();
        }
        Map<String, StorageAclEntity> aclByFileKey = new HashMap<>();
        for (StorageAclEntity acl : repository.findByFileKeyIn(tupleByFileKey.keySet())) {
            if (acl != null && acl.getFileKey() != null) {
                aclByFileKey.put(acl.getFileKey(), acl);
            }
        }
        Set<String> matched = new LinkedHashSet<>();
        for (Map.Entry<String, AccessTuple> entry : tupleByFileKey.entrySet()) {
            AccessTuple tuple = entry.getValue();
            StorageAclDownloadRequest request = new StorageAclDownloadRequest(entry.getKey(), tuple.scope(),
                    tuple.parent(), tuple.binding());
            // 台帳の照合順序は大文字小文字を区別しないことがあるので、Java 側で key を厳密に一致させる
            if (matchesClaimedContentBoundAcl(aclByFileKey.get(entry.getKey()), request)) {
                matched.add(entry.getKey());
            }
        }
        return matched;
    }

    /**
     * 要求を1件ずつ照合し、通った要求だけを返す（署名 URL は発行しない）。台帳は IN クエリで一度だけ読む。
     *
     * <p>{@link #filterClaimedContentBound} と違い、同じ key を指す別の要求が混ざっても、台帳の binding と
     * 一致する要求は残す（後から同じ key を指した行のせいで、正規の行まで除外しない）。key は厳密に一致させる。</p>
     *
     * @param requests 照合する要求
     * @return 照合に通った要求（要求の順）
     */
    public List<StorageAclDownloadRequest> filterClaimedContentBoundRequests(
            Collection<StorageAclDownloadRequest> requests) {
        if (requests == null) {
            return List.of();
        }
        List<StorageAclDownloadRequest> complete = requests.stream().filter(this::hasCompleteRequest).toList();
        if (complete.isEmpty()) {
            return List.of();
        }
        Map<String, StorageAclEntity> aclByFileKey = new HashMap<>();
        for (StorageAclEntity acl : repository.findByFileKeyIn(
                complete.stream().map(StorageAclDownloadRequest::fileKey).distinct().toList())) {
            aclByFileKey.put(acl.getFileKey(), acl);
        }
        return complete.stream()
                .filter(request -> matchesClaimedContentBoundAcl(aclByFileKey.get(request.fileKey()), request))
                .toList();
    }

    private void requireClaimedContentBound(StorageAclDownloadRequest request) {
        if (!hasCompleteRequest(request)) {
            throw notFound();
        }
        StorageAclEntity acl = repository.findByFileKey(request.fileKey()).orElseThrow(this::notFound);
        if (!matchesClaimedContentBoundAcl(acl, request)) {
            throw notFound();
        }
    }

    private boolean matchesClaimedContentBoundAcl(StorageAclEntity acl, StorageAclDownloadRequest request) {
        return hasCompleteRequest(request)
                && acl != null
                && acl.getStatus() == StorageAclStatus.CLAIMED
                && acl.getAclMode() == StorageAclMode.CONTENT_BOUND
                && request.scope().type() == acl.getScopeType()
                && request.scope().scopeKey().equals(acl.getScopeKey())
                && request.parentContentReference().type().equals(acl.getParentContentReferenceType())
                && request.parentContentReference().key().equals(acl.getParentContentReferenceKey())
                && request.attachmentBinding().type().equals(acl.getAttachmentBindingType())
                && request.attachmentBinding().key().equals(acl.getAttachmentBindingKey());
    }

    private boolean hasFileKey(StorageAclDownloadRequest request) {
        return request != null && request.fileKey() != null && !request.fileKey().isBlank();
    }

    private boolean hasCompleteRequest(StorageAclDownloadRequest request) {
        return hasFileKey(request)
                && request.scope() != null
                && request.parentContentReference() != null
                && request.attachmentBinding() != null;
    }

    private BusinessException notFound() {
        return new BusinessException(StorageErrorCode.ACL_NOT_FOUND);
    }

    /** 同一 file key の batch 要求が同一コンテンツを指すことを保証する照合 tuple。 */
    private record AccessTuple(StorageAclScope scope, StorageAclContentReference parent,
                               StorageAclAttachmentBinding binding) {
        private static AccessTuple from(StorageAclDownloadRequest request) {
            return new AccessTuple(request.scope(), request.parentContentReference(), request.attachmentBinding());
        }
    }
}
