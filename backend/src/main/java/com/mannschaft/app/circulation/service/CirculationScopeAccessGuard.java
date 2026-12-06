package com.mannschaft.app.circulation.service;

import com.mannschaft.app.circulation.CirculationErrorCode;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 回覧文書の詳細取得で、URL のスコープに所属しない者（他テナント）を「不在」と同一応答にするガード
 * （CMP-261126-2258 / MC-261201-1917 論点2・AC-5）。
 *
 * <p>受信者 ACL の拒否（{@code VISIBILITY_001} / 403）を返すと、他テナントの文書の存在（実在する ID）が
 * 応答の差から読み取れる。URL のスコープの所属者でない者には、文書の有無を調べる前に
 * {@code DOCUMENT_NOT_FOUND}（{@code CIRCULATION_001} / 404）を返し、存在しない ID と区別できなくする。</p>
 *
 * <p>{@code @Transactional} の外（Controller）から呼ぶ。サービスの TX 内へ入れると、他ドメインの
 * Repository へ TX が越境する（D-3T）。命名の {@code AccessGuard} は認可番人（Controller の認可シグナル検査）が
 * 認可点として認識するための規約（{@code SurveyResultAccessGuard} と同じ）。</p>
 */
@Component
@RequiredArgsConstructor
public class CirculationScopeAccessGuard {

    private final AccessControlService accessControlService;

    /**
     * URL のスコープの所属者（組織は配下ツリー・応援者を含む）または SystemAdmin でなければ、不在と同一応答にする。
     *
     * @param viewerUserId 閲覧者ユーザー ID
     * @param scopeType    スコープ種別（TEAM / ORGANIZATION）
     * @param scopeId      スコープ ID
     * @throws BusinessException 所属者でない場合（{@link CirculationErrorCode#DOCUMENT_NOT_FOUND}・404）
     */
    public void requireScopeMemberOrNotFound(Long viewerUserId, String scopeType, Long scopeId) {
        if (viewerUserId != null
                && (accessControlService.isMemberOrDescendant(viewerUserId, scopeId, scopeType, true)
                || accessControlService.isSystemAdmin(viewerUserId))) {
            return;
        }
        throw new BusinessException(CirculationErrorCode.DOCUMENT_NOT_FOUND);
    }
}
