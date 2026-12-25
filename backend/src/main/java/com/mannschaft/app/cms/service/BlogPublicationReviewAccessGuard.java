package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 掲載申請の審査（承認・却下）の門（CMP-261207-0834。仕様 F06.1「掲載申請フロー」・軍議 AC-24・74・75）。
 *
 * <p>判定は設定の門（{@link BlogScopeSettingsAccessGuard}）と同じ 3 段に、申請の存否と掲載先の状態を重ねる。
 * 審査の判定順は「認可 → version → 状態」で、本部品は最初の「認可」を担う（version と状態は取引の中で照合する）。</p>
 * <ol>
 *   <li>掲載先が削除・アーカイブ済み、または ACTIVE でない → 404 {@link CmsErrorCode#PUBLICATION_REQUEST_NOT_FOUND}
 *       （申請時の掲載先の門と同じ基準。申請は PENDING のまま残り、申請者は取り消せる）。</li>
 *   <li>掲載先のスコープ管理者（ADMIN、または {@code MANAGE_CONTENT} を持つ DEPUTY_ADMIN。SYSTEM_ADMIN は特別扱いしない）
 *       → 通す。自分で申請した記事の自己承認も通す（裁定 Q1=(a)）。</li>
 *   <li>掲載先の中身を見られる所属者（MEMBER・SUPPORTER・{@code MANAGE_CONTENT} の無い DEPUTY_ADMIN。申請者本人を含む）
 *       → 403 {@link CommonErrorCode#COMMON_002}。</li>
 *   <li>それ以外（部外者・他スコープの管理者・SYSTEM_ADMIN 単独）→ 1. と同じ 404（申請の存在を漏らさない）。</li>
 * </ol>
 *
 * <p><b>なぜ {@code @Transactional} を付けず取引の外で呼ぶのか</b>: 審査の取引から team / organization / role の
 * Repository へ推移的に届かないようにするため（D-3T）。判定に使う各 Service はそれぞれの取引で完結する。</p>
 */
@Component
@RequiredArgsConstructor
public class BlogPublicationReviewAccessGuard {

    private final BlogPublicationTargetGuard targetGuard;
    private final AccessControlService accessControlService;
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * 掲載先のスコープ管理者であることを要求する。
     *
     * @param team    掲載先がチームなら true、組織なら false
     * @param scopeId 掲載先のスコープ ID
     * @param userId  操作ユーザー
     * @throws BusinessException 掲載先の削除・部外者は 404 CMS_033、所属者だが管理者でなければ 403 COMMON_002
     */
    public void requireReviewer(boolean team, Long scopeId, Long userId) {
        String scopeType = team ? "TEAM" : "ORGANIZATION";
        boolean active = team ? targetGuard.isActiveTeam(scopeId) : targetGuard.isActiveOrganization(scopeId);
        if (!active) {
            throw new BusinessException(CmsErrorCode.PUBLICATION_REQUEST_NOT_FOUND);
        }
        if (accessControlService.hasAdminOrDelegatedPermissionInScope(userId, scopeId, scopeType,
                BlogPostViewAccessGuard.MANAGE_CONTENT)) {
            return;
        }
        if (scopeContentAccessGate.canAccessScopeContent(userId, scopeId, scopeType)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        throw new BusinessException(CmsErrorCode.PUBLICATION_REQUEST_NOT_FOUND);
    }
}
