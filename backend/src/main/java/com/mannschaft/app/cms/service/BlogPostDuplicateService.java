package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.cms.dto.BlogPostResponse;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.social.service.SocialProfileService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * ブログ記事の複製の入口（CMP-261206-2114）。名義（ソーシャルプロフィール）の検証をしてから
 * {@link BlogPostService#duplicatePost} へ委ねる。
 *
 * <p>複製は名義（{@code social_profile_id}）を引き継ぐ。匿名名義の記事を実名に落とすと匿名性が破れるため、
 * 名義を引き継げないときは実名へ倒さず 403（COMMON_002）で拒否する。引き継げる条件は
 * 「複製者が元記事の持ち主（{@code user_id}）であり、名義のプロフィールが複製者のもので、かつ有効」。</p>
 *
 * <p><b>トランザクションを持たない理由</b>: 名義の検証は social ドメインの {@link SocialProfileService} に問い合わせる。
 * cms の {@code @Transactional} 入口（{@link BlogPostService} はクラス単位で readOnly 宣言）からこれを呼ぶと、
 * 入口が他ドメインの Repository へ推移的に届き D-3T の凍結行が増える。本クラスは {@code @Transactional} を付けず、
 * 検証（social 自身のトランザクション）→ 複製（cms のトランザクション）の順に呼ぶ。
 * {@code social_profile_id} は記事の作成時にしか書かれないので、検証と複製の間で名義が入れ替わることはない。</p>
 *
 * <p>検証の前に書込の門（{@link BlogPostViewAccessGuard#assertWritableOrHide}）を通す。閲覧できない記事への
 * 名義の判定結果（403）で記事の存在を漏らさないため（閲覧できない記事は従来どおり不存在と同一の 404）。</p>
 */
@Service
@RequiredArgsConstructor
public class BlogPostDuplicateService {

    private final BlogPostRepository postRepository;
    private final ContentVisibilityChecker contentVisibilityChecker;
    private final AccessControlService accessControlService;
    private final SocialProfileService socialProfileService;
    private final BlogPostService postService;

    /**
     * 記事を複製する（名義の検証つき）。
     *
     * @param id     複製元の記事 ID
     * @param userId 複製する利用者
     * @return 複製した記事（DRAFT）
     */
    public BlogPostResponse duplicate(Long id, Long userId) {
        BlogPostEntity original = postRepository.findById(id)
                .orElseThrow(() -> new BusinessException(CmsErrorCode.POST_NOT_FOUND));
        BlogPostViewAccessGuard.assertWritableOrHide(contentVisibilityChecker, accessControlService, original, userId);
        Long socialProfileId = original.getSocialProfileId();
        if (socialProfileId != null) {
            if (!userId.equals(original.getUserId())
                    || !socialProfileService.isActiveProfileOf(socialProfileId, userId)) {
                throw new BusinessException(CommonErrorCode.COMMON_002);
            }
        }
        return postService.duplicatePost(id, userId);
    }
}
