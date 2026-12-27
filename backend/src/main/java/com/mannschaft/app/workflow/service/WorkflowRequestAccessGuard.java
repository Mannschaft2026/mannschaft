package com.mannschaft.app.workflow.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.workflow.WorkflowErrorCode;
import com.mannschaft.app.workflow.WorkflowScopes;
import com.mannschaft.app.workflow.entity.WorkflowRequestEntity;
import com.mannschaft.app.workflow.repository.WorkflowRequestApproverRepository;
import com.mannschaft.app.workflow.repository.WorkflowRequestRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 申請を誰に見せるかの判定（F05.6 §5「申請の可視性」）。詳細・コメント・添付・一覧はすべてここを通す。
 *
 * <p>見られるのは次の人だけ。それ以外は、同じスコープの在籍者でも、存在しない番号と同じ 404（REQUEST_NOT_FOUND）にする。</p>
 * <ul>
 *   <li>申請者本人（在籍を失っていても可。システム起票の申請には申請者が居ない）</li>
 *   <li>申請のスコープの ADMIN / DEPUTY_ADMIN</li>
 *   <li>申請のどれかのステップに承認者として登録された人で、今もスコープの中身を見られる在籍者（自分の番の前・判断の後も可）</li>
 * </ul>
 * <p>どれも親チーム上限（非公開チームの中身は正式メンバー以上）を越えては見せない。スコープは URL の値ではなく申請の行の値で判定する。
 * SYSTEM_ADMIN であることは理由にならない（docs/security/03_role_authority_model.md §3.6）。</p>
 */
@Component
@RequiredArgsConstructor
public class WorkflowRequestAccessGuard {

    private final WorkflowRequestRepository requestRepository;
    private final WorkflowRequestApproverRepository approverRepository;
    private final ScopeContentAccessGate scopeContentAccessGate;

    /** 申請を取得し、見られることを確かめて返す。存在しない場合も見られない場合も同じ 404。 */
    public WorkflowRequestEntity findVisibleOrThrow(Long requestId, Long actorUserId) {
        WorkflowRequestEntity request = requestRepository.findById(requestId)
                .orElseThrow(() -> new BusinessException(WorkflowErrorCode.REQUEST_NOT_FOUND));
        checkVisible(request, actorUserId);
        return request;
    }

    /** 取得済みの申請を見られることを確かめる。見られなければ 404（REQUEST_NOT_FOUND）。 */
    public void checkVisible(WorkflowRequestEntity request, Long actorUserId) {
        if (!isVisible(request, actorUserId)) {
            throw new BusinessException(WorkflowErrorCode.REQUEST_NOT_FOUND);
        }
    }

    /**
     * スコープの全申請を見られる管理者か。一覧用で、スコープの中身を見られること（在籍・親チーム上限）を確かめた後に呼ぶ。
     * 偽の人には {@link WorkflowRequestRepository#findRequestedByOrAssignedTo} で本人・承認者の申請だけを返す。
     */
    public boolean canSeeAllInScope(Long actorUserId, String scopeType, Long scopeId) {
        return scopeContentAccessGate.isScopeAdminOrAbove(actorUserId, scopeId, WorkflowScopes.canonical(scopeType));
    }

    private boolean isVisible(WorkflowRequestEntity request, Long actorUserId) {
        if (actorUserId == null) {
            return false;
        }
        Long scopeId = request.getScopeId();
        String scope = WorkflowScopes.canonical(request.getScopeType());
        boolean contentReader = scopeContentAccessGate.canAccessScopeContent(actorUserId, scopeId, scope);
        if (actorUserId.equals(request.getRequestedBy()) || canSeeAllInScope(actorUserId, scope, scopeId)) {
            // 在籍が無くても可。ただし在籍を失った申請者や、ロールだけが残った元管理者に、非公開チームの申請は見せない
            return contentReader || !scopeContentAccessGate.isBeyondTeamContentCap(actorUserId, scopeId, scope);
        }
        return contentReader && approverRepository.existsApproverOfRequest(request.getId(), actorUserId);
    }
}
