package com.mannschaft.app.proxyvote.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.proxyvote.ProxyVoteErrorCode;
import com.mannschaft.app.proxyvote.entity.ProxyVoteMotionEntity;
import com.mannschaft.app.proxyvote.entity.ProxyVoteSessionEntity;
import com.mannschaft.app.proxyvote.repository.ProxyVoteMotionRepository;
import com.mannschaft.app.proxyvote.repository.ProxyVoteSessionRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 議決権代理行使の Controller 入口の認可ガード（CMP-261124-0159 PR-W8）。
 *
 * <p>セッション（または議案の親セッション）のスコープで共通の門 {@link ScopeContentAccessGate}（親チーム上限つき）を
 * トランザクションの外で通す。{@code ProxyDelegationService} などサービス側のコンストラクタ署名は ArchUnit 凍結ストアの
 * 照合キーに載っていて門を直接注入できず、Controller から認可シグナルが辿れなくなるため、Controller が本ガードを
 * 呼ぶ（Controller 認可シグナルの番人 {@code AuthzControllerGuardArchTest} が認める {@code *AccessGuard} の呼び出し）。
 * サービス側の判定は従来どおり残り、二重に判定する（防御の多層化）。不在は従来のサービスと同じエラーコード。</p>
 */
@Component
@RequiredArgsConstructor
public class ProxyVoteAccessGuard {

    private final ProxyVoteSessionRepository sessionRepository;
    private final ProxyVoteMotionRepository motionRepository;
    private final ScopeContentAccessGate scopeContentAccessGate;

    /** セッション ID 指定の入口。不在は SESSION_NOT_FOUND、上限を越えれば 403（COMMON_002）。 */
    public void requireSessionContentAccess(Long sessionId, Long currentUserId) {
        ProxyVoteSessionEntity session = sessionRepository.findById(sessionId)
                .orElseThrow(() -> new BusinessException(ProxyVoteErrorCode.SESSION_NOT_FOUND));
        scopeContentAccessGate.checkScopeContentAccess(currentUserId, session.resolveScopeId(), session.scopeTypeName());
    }

    /** 議案 ID 指定の入口（親セッションのスコープで判定）。不在は MOTION_NOT_FOUND / SESSION_NOT_FOUND。 */
    public void requireMotionContentAccess(Long motionId, Long currentUserId) {
        ProxyVoteMotionEntity motion = motionRepository.findById(motionId)
                .orElseThrow(() -> new BusinessException(ProxyVoteErrorCode.MOTION_NOT_FOUND));
        requireSessionContentAccess(motion.getSessionId(), currentUserId);
    }
}
