package com.mannschaft.app.admin.service;

import com.mannschaft.app.admin.AdminFeedbackErrorCode;
import com.mannschaft.app.admin.entity.FeedbackSubmissionEntity;
import com.mannschaft.app.admin.repository.FeedbackSubmissionRepository;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.membership.domain.ScopeType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Arrays;

/**
 * フィードバック（目安箱）への投票の入口。その意見を見られる人だけに投票させる（CMP-261225-1452）。
 *
 * <p>権限・在籍の確認は role / membership ドメインを読むため、本クラスにはトランザクションを付けず、
 * 書き込みは {@link FeedbackService#vote} に任せる（BACKEND_CODING_CONVENTION の「他ドメインの権限確認を読む Service」）。</p>
 */
@Service
@RequiredArgsConstructor
public class FeedbackVoteService {

    private final FeedbackSubmissionRepository feedbackRepository;
    private final FeedbackService feedbackService;
    private final AccessControlService accessControlService;
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final GeneralFeedbackOperatorAccess generalFeedbackOperatorAccess;

    /**
     * フィードバックに投票する。
     *
     * <p>可視性を重複投票より先に判定する。逆順だと、見られなくなった意見の実在が 409 で分かるため。
     * 見られない意見と存在しない番号は同じ応答にする。</p>
     *
     * @param feedbackId フィードバックID
     * @param userId     ユーザーID
     * @throws BusinessException {@code ADMIN_FB_003}: 存在しない、または見られない /
     *                           {@code ADMIN_FB_005}: 投票済み
     */
    public void vote(Long feedbackId, Long userId) {
        feedbackRepository.findById(feedbackId)
                .filter(entity -> canView(entity, userId))
                .orElseThrow(() -> new BusinessException(AdminFeedbackErrorCode.FEEDBACK_NOT_FOUND));
        feedbackService.vote(feedbackId, userId);
    }

    /**
     * 利用者がこの意見を見られるか。
     *
     * <ul>
     *   <li>GENERAL: 投稿者本人・SYSTEM_ADMIN・公開回答付きなら全員</li>
     *   <li>TEAM / ORGANIZATION: 投稿者本人・そのスコープの ADMIN / DEPUTY_ADMIN・公開回答付きなら在籍メンバー
     *       （投稿の宛先検証と同じ memberships 判定）。SYSTEM_ADMIN は部外者と同じ
     *       （docs/security/03_role_authority_model.md §3.6）</li>
     *   <li>宛先が壊れた行（未知の種別・scopeId の過不足）は誰にも見せない。
     *       {@code AccessControlService} は未知の種別で例外（500）になるため、渡す前に弾く</li>
     * </ul>
     */
    private boolean canView(FeedbackSubmissionEntity entity, Long userId) {
        boolean isSubmitter = userId.equals(entity.getSubmittedBy());
        if (entity.isGeneral()) {
            return isSubmitter || entity.hasPublicResponse() || generalFeedbackOperatorAccess.isOperator(userId);
        }
        Long scopeId = entity.getScopeId();
        String scopeType = entity.getScopeType();
        boolean tenantScope = scopeId != null
                && Arrays.stream(ScopeType.values()).anyMatch(type -> type.name().equals(scopeType));
        if (!tenantScope) {
            return false;
        }
        return isSubmitter
                || accessControlService.isAdminOrAbove(userId, scopeId, scopeType)
                || (entity.hasPublicResponse()
                        && scopeContentAccessGate.isMemberForWrite(userId, scopeId, scopeType));
    }
}
