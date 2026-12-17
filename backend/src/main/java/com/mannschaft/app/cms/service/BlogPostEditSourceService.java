package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.cms.CmsMapper;
import com.mannschaft.app.cms.dto.BlogPostResponse;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * 編集画面用に記事の生ソースを返す（CMP-261202-1046）。
 *
 * <p>作者本人とチーム/組織記事のスコープ ADMIN/DEPUTY_ADMIN だけが取得できる。書込 API（{@link BlogPostService#updatePost}）と
 * 同じ書込の門（{@link BlogPostViewAccessGuard#assertWritableOrHide}）を通すので、編集画面に届く者と保存できる者が一致する。
 * 作者限定の {@link BlogPostService#getMyPostById} ではスコープ ADMIN が他人の記事の編集画面へ届かなかった。
 * 書込できない者は、閲覧不可なら不存在と同一の 404（CMS_001）、閲覧可なら 403（COMMON_002）。論理削除済みは 404。</p>
 *
 * <p><b>本文メディアの署名 URL 解決を結線してはならない</b>（{@link BlogPostService#getMyPostById} と同じ理由。編集して保存した
 * 瞬間に期限付き署名 URL が {@code blog_posts.body} へ永続保存されるため）。応答の {@code audit.version} は、次の保存（PUT）へ
 * 送る楽観ロック用の値。</p>
 *
 * <p>本クラスは {@code @Transactional} を持たない。書込の門はスコープ管理者の判定のため他ドメイン（role）を引くので、
 * cms の取引の中に入れない（ドメイン境界原則5・D-3T。{@link BlogPostScopeSlugResolver} と同じ扱い）。読み取りは単発のため
 * 取引は不要。</p>
 */
@Service
@RequiredArgsConstructor
public class BlogPostEditSourceService {

    private final BlogPostRepository postRepository;
    private final CmsMapper cmsMapper;
    private final ContentVisibilityChecker contentVisibilityChecker;
    private final AccessControlService accessControlService;

    /**
     * 書込できる者に、記事の生ソースを返す。
     *
     * @param postId 記事 ID
     * @param userId 認証ユーザー ID
     * @return 生の本文・version を含む記事
     * @throws BusinessException 不存在・論理削除済み・閲覧不可（CMS_001、404）／閲覧可で書込不可（COMMON_002、403）
     */
    public BlogPostResponse getEditablePostById(Long postId, Long userId) {
        BlogPostEntity entity = postRepository.findById(postId)
                .orElseThrow(() -> new BusinessException(CmsErrorCode.POST_NOT_FOUND));
        // 読取の経路なので写しの書込封鎖（409 CMS_008）は掛けない（書込の門の判定だけを使う）
        BlogPostViewAccessGuard.assertWritableOrHide(contentVisibilityChecker, entity, userId,
                BlogPostViewAccessGuard.canWrite(accessControlService, entity, userId), CommonErrorCode.COMMON_002);
        return cmsMapper.toBlogPostResponse(entity);
    }
}
