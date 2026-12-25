package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.dto.BlogMediaUploadUrlRequest;
import com.mannschaft.app.cms.entity.BlogMediaUploadEntity;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.media.BlogBodyMediaResolver;
import com.mannschaft.app.cms.media.BlogMediaScope;
import com.mannschaft.app.cms.repository.BlogMediaUploadRepository;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.storage.StorageErrorCode;
import com.mannschaft.app.common.storage.acl.MultipartContentTarget;
import com.mannschaft.app.common.storage.acl.MultipartContentTargetResolver;
import com.mannschaft.app.common.storage.quota.StorageScopeType;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Objects;
import java.util.Optional;

/** ブログメディアの保存スコープ・親記事認可・記事への一度限りの紐付けを担う。 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class BlogMediaAclService implements MultipartContentTargetResolver {
    private final BlogMediaUploadRepository mediaRepository;
    private final BlogPostRepository postRepository;
    private final AccessControlService accessControlService;
    private final ContentVisibilityChecker contentVisibilityChecker;
    /** チーム公開範囲の閲覧上限（CMP-261124-0159・F00 §20.3）。読み取りは門、書き込みは書き込み用の別名で書き分ける。 */
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final BlogBodyMediaResolver bodyMediaResolver;

    /** 記事があれば保存スコープを正本とし、未保存なら要求スコープの投稿権限を確認する。 */
    public BlogMediaScope resolveUploadScope(Long uploaderId, BlogMediaUploadUrlRequest request) {
        BlogMediaScope requested;
        try {
            requested = new BlogMediaScope(StorageScopeType.valueOf(request.getScopeType().toUpperCase()),
                    request.getScopeId());
        } catch (IllegalArgumentException exception) {
            throw new BusinessException(StorageErrorCode.ACL_INVALID_REQUEST, exception);
        }
        if (request.getBlogPostId() != null) {
            BlogPostEntity post = findPost(request.getBlogPostId());
            BlogPostViewAccessGuard.assertWritableOrHide(contentVisibilityChecker, post, uploaderId,
                    BlogPostViewAccessGuard.canWrite(accessControlService, post, uploaderId),
                    CommonErrorCode.COMMON_002, StorageErrorCode.ACL_NOT_FOUND);
            // 写しには画像を足せない（CMP-261207-0834。書込の門を通った後に封鎖する。写しの画像は承認の複製だけが置く）
            BlogPostViewAccessGuard.assertNotPublicationCopy(post);
            BlogMediaScope actual = scopeOf(post);
            if (!actual.equals(requested)) {
                throw new BusinessException(StorageErrorCode.ACL_NOT_FOUND);
            }
            checkScopeUploadAccess(actual, uploaderId);
            return actual;
        }
        checkScopeUploadAccess(requested, uploaderId);
        return requested;
    }

    @Override
    public Optional<MultipartContentTarget> resolveMultipartTarget(String fileKey, Long uploaderId) {
        if (!fileKey.startsWith("blog/")) {
            return Optional.empty();
        }
        return mediaRepository.findByS3Key(fileKey).map(media -> {
            if (!fileKey.equals(media.getS3Key()) || !Objects.equals(uploaderId, media.getUploaderId())) {
                throw new BusinessException(StorageErrorCode.ACL_NOT_FOUND);
            }
            BlogMediaScope scope = storedScope(media);
            checkScopeUploadAccess(scope, uploaderId);
            if (media.getBlogPostId() != null) {
                BlogPostEntity post = findPost(media.getBlogPostId());
                checkWriteAccess(post, uploaderId);
                if (!scope.equals(scopeOf(post))) {
                    throw new BusinessException(StorageErrorCode.ACL_NOT_FOUND);
                }
            }
            return targetOf(media);
        });
    }

    /**
     * 記事本文のキーを同じスコープの保存台帳へ結び、別記事からの付け替えを拒否する。
     *
     * <p>本文に無いカバー画像も同じ条件で記事に結ぶ（CMP-261207-0834 AC-80。結ばないと 72 時間後の孤立掃除で消える）。
     * ただしカバーは従来どおり作成・更新を拒否する根拠にしない: 結べないカバーのキー（他人の画像・他スコープ・台帳に
     * 無い・別記事の画像・アップロード未完了）は黙って結ばない（既存の応答を変えない）。</p>
     */
    @Transactional
    void bindBodyMedia(BlogPostEntity post, Long actorId) {
        var keys = bodyMediaResolver.extractR2Keys(post.getBody());
        String cover = post.getCoverImageUrl();
        boolean bindCover = cover != null && cover.startsWith("blog/") && !keys.contains(cover);
        if (keys.isEmpty() && !bindCover) {
            return;
        }
        var lookup = new java.util.LinkedHashSet<>(keys);
        if (bindCover) {
            lookup.add(cover);
        }
        var media = mediaRepository.findForPostBinding(lookup);
        var byKey = new java.util.HashMap<String, BlogMediaUploadEntity>();
        for (BlogMediaUploadEntity entry : media) {
            // 台帳の照合順序は大文字小文字を区別しないことがあるので、キーが厳密に一致する行だけを使う
            if (lookup.contains(entry.getS3Key())) {
                byKey.put(entry.getS3Key(), entry);
            }
        }
        for (String key : keys) {
            BlogMediaUploadEntity entry = byKey.get(key);
            if (!bindable(post, actorId, entry)) {
                throw new BusinessException(StorageErrorCode.ACL_NOT_FOUND);
            }
            entry.linkToPost(post.getId());
            mediaRepository.save(entry);
        }
        if (bindCover) {
            BlogMediaUploadEntity entry = byKey.get(cover);
            if (bindable(post, actorId, entry)) {
                entry.linkToPost(post.getId());
                mediaRepository.save(entry);
            }
        }
    }

    /** 記事へ結べる台帳の行か（同じスコープ・アップロード済み・この記事に結び済みか、未紐付けで操作者が上げたもの）。 */
    private boolean bindable(BlogPostEntity post, Long actorId, BlogMediaUploadEntity entry) {
        if (entry == null || entry.getScopeType() == null || entry.getScopeId() == null || entry.getId() == null) {
            return false;
        }
        return scopeOf(post).equals(storedScope(entry))
                && !"UPLOADING".equals(entry.getProcessingStatus())
                && (entry.getBlogPostId() == null
                        ? Objects.equals(actorId, entry.getUploaderId())
                        : post.getId().equals(entry.getBlogPostId()));
    }

    static MultipartContentTarget targetOf(BlogMediaUploadEntity media) {
        return com.mannschaft.app.cms.media.BlogMediaAclTarget.from(media);
    }

    static BlogMediaScope storedScope(BlogMediaUploadEntity media) {
        if (media.getScopeType() == null || media.getScopeId() == null || media.getId() == null) {
            throw new BusinessException(StorageErrorCode.ACL_NOT_FOUND);
        }
        return new BlogMediaScope(StorageScopeType.valueOf(media.getScopeType()), media.getScopeId());
    }

    private BlogMediaScope scopeOf(BlogPostEntity post) {
        BlogMediaScope scope = BlogMediaScope.of(post.getTeamId(), post.getOrganizationId(), post.getUserId());
        if (scope == null) {
            throw new BusinessException(StorageErrorCode.ACL_NOT_FOUND);
        }
        return scope;
    }

    private BlogPostEntity findPost(Long postId) {
        return postRepository.findById(postId)
                .orElseThrow(() -> new BusinessException(StorageErrorCode.ACL_NOT_FOUND));
    }

    /** 記事への書込可否は書込の門と同じ判定（個人記事は作者本人、チーム・組織の記事はスコープ管理者。CMP-261207-0832）。 */
    private void checkWriteAccess(BlogPostEntity post, Long actorId) {
        if (!BlogPostViewAccessGuard.canWrite(accessControlService, post, actorId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        BlogPostViewAccessGuard.assertNotPublicationCopy(post);
    }

    /**
     * 保存スコープへのアップロード権限。個人スコープは本人だけ、チーム・組織のスコープはスコープ管理者（ADMIN、
     * {@code MANAGE_CONTENT} を持つ DEPUTY_ADMIN）だけ（F06.1。直接書けない者の画像をスコープに置かせない。
     * CMP-261207-0832。旧来は所属確認だけだった）。照会は越境読み取り専用の認可境界を経由する（番人 D-3T）。
     */
    private void checkScopeUploadAccess(BlogMediaScope scope, Long actorId) {
        if (scope.scopeType() == StorageScopeType.PERSONAL) {
            if (!Objects.equals(actorId, scope.scopeId())) {
                throw new BusinessException(CommonErrorCode.COMMON_002);
            }
        } else if (scope.scopeType() == StorageScopeType.TEAM
                || scope.scopeType() == StorageScopeType.ORGANIZATION) {
            if (actorId == null || !scopeContentAccessGate.hasScopeAdminOrDelegatedPermission(actorId, scope.scopeId(),
                    scope.scopeType().name(), BlogPostViewAccessGuard.MANAGE_CONTENT)) {
                throw new BusinessException(CommonErrorCode.COMMON_002);
            }
        } else {
            throw new BusinessException(StorageErrorCode.ACL_INVALID_REQUEST);
        }
    }
}
