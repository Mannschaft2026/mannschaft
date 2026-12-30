package com.mannschaft.app.circulation.service;

import com.mannschaft.app.circulation.CirculationErrorCode;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * 回覧文書の閲覧で、<b>スコープの中身を読めるか</b>（{@link CirculationReadAccess#canReadScope}）を
 * 一覧・詳細・付随 API の入口で検査するガード（CMP-261126-2258 / CMP-261206-0222）。
 *
 * <p>読めない相手（他テナント・退団者・非公開チームの MEMBER 未満）には、一覧は 403（{@code COMMON_002}。従来の
 * 非所属拒否と同一）、詳細・付随 API は文書の有無を調べる前に、その EP の「存在しない ID」と同一の応答を返す。
 * 文書単位の判定（{@link CirculationReadAccess#canRead}）はサービス側で行い、両方を満たすものだけが読める。</p>
 *
 * <p>{@code @Transactional} の外（Controller）から呼ぶ。サービスの TX 内へ入れると、他ドメインの
 * Repository へ TX が越境する（D-3T）。命名の {@code AccessGuard} は認可番人（Controller の認可シグナル検査）が
 * 認可点として認識するための規約（{@code SurveyResultAccessGuard} と同じ）。</p>
 */
@Component
@RequiredArgsConstructor
public class CirculationScopeAccessGuard {

    private final AccessControlService accessControlService;
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * 詳細取得の入口。URL のスコープの中身を読めなければ、不在と同一の {@code DOCUMENT_NOT_FOUND}（404）。
     */
    public void requireScopeMemberOrNotFound(Long viewerUserId, String scopeType, Long scopeId) {
        if (!canReadScope(viewerUserId, scopeType, scopeId)) {
            throw new BusinessException(CirculationErrorCode.DOCUMENT_NOT_FOUND);
        }
    }

    /**
     * 一覧の入口。URL のスコープの中身を読めなければ 403（{@code COMMON_002}。従来の非所属拒否と同一）。
     * 一覧の結果は、文書単位の定義（{@link CirculationReadAccess#canRead}）を SQL に写した条件で絞る。
     */
    public void requireReadableScopeForList(Long viewerUserId, String scopeType, Long scopeId) {
        if (!canReadScope(viewerUserId, scopeType, scopeId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * 文書 ID だけで受ける付随 API（受信者一覧・コメント・添付）の入口。文書のスコープの中身を読めなければ、
     * その EP の不在応答（{@code notFoundCode}）を返す。文書が無いときは何もしない（サービスが同じ不在応答を返す）。
     *
     * @param viewerUserId 閲覧者
     * @param scope        文書のスコープ（{@link CirculationService#findDocumentScope}。不在なら空）
     * @param notFoundCode その EP の「存在しない ID」への応答コード
     */
    public void requireReadableDocumentScopeOrNotFound(Long viewerUserId,
                                                       Optional<CirculationService.DocumentScope> scope,
                                                       ErrorCode notFoundCode) {
        if (scope.isPresent() && !canReadScope(viewerUserId, scope.get().scopeType(), scope.get().scopeId())) {
            throw new BusinessException(notFoundCode);
        }
    }

    /**
     * 添付の発行・登録・削除の入口（CMP-261227-0758）。文書が無いときも、スコープの中身を読めないときも、
     * 同じ {@code DOCUMENT_NOT_FOUND}（404）を返す。
     *
     * @param viewerUserId 操作者
     * @param scope        文書のスコープ（{@link CirculationService#findDocumentScope}。不在なら空）
     * @return 文書のスコープ
     */
    public CirculationService.DocumentScope requireReadableDocumentScope(
            Long viewerUserId, Optional<CirculationService.DocumentScope> scope) {
        return scope.filter(s -> canReadScope(viewerUserId, s.scopeType(), s.scopeId()))
                .orElseThrow(() -> new BusinessException(CirculationErrorCode.DOCUMENT_NOT_FOUND));
    }

    private boolean canReadScope(Long viewerUserId, String scopeType, Long scopeId) {
        return CirculationReadAccess.canReadScope(
                accessControlService, scopeContentAccessGate, viewerUserId, scopeType, scopeId);
    }
}
