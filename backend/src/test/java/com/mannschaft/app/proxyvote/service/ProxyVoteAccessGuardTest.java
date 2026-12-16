package com.mannschaft.app.proxyvote.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.proxyvote.ProxyVoteErrorCode;
import com.mannschaft.app.proxyvote.ProxyVoteScopeType;
import com.mannschaft.app.proxyvote.entity.ProxyVoteMotionEntity;
import com.mannschaft.app.proxyvote.entity.ProxyVoteSessionEntity;
import com.mannschaft.app.proxyvote.repository.ProxyVoteMotionRepository;
import com.mannschaft.app.proxyvote.repository.ProxyVoteSessionRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

/** {@link ProxyVoteAccessGuard} の単体テスト（Controller 入口の親チーム上限。CMP-261124-0159 PR-W8）。 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ProxyVoteAccessGuard 単体テスト")
class ProxyVoteAccessGuardTest {

    private static final Long USER_ID = 100L;
    private static final Long TEAM_ID = 5L;

    @Mock private ProxyVoteSessionRepository sessionRepository;
    @Mock private ProxyVoteMotionRepository motionRepository;
    @Mock private ScopeContentAccessGate scopeContentAccessGate;
    @InjectMocks private ProxyVoteAccessGuard guard;

    private ProxyVoteSessionEntity session() {
        return ProxyVoteSessionEntity.builder().scopeType(ProxyVoteScopeType.TEAM).teamId(TEAM_ID).build();
    }

    @Test
    @DisplayName("セッション指定: セッションのスコープで門を通す")
    void セッション指定() {
        given(sessionRepository.findById(1L)).willReturn(Optional.of(session()));
        guard.requireSessionContentAccess(1L, USER_ID);
        verify(scopeContentAccessGate).checkScopeContentAccess(USER_ID, TEAM_ID, "TEAM");
    }

    @Test
    @DisplayName("セッション指定: 上限を越えれば 403、不在は SESSION_NOT_FOUND")
    void セッション指定_拒否と不在() {
        given(sessionRepository.findById(1L)).willReturn(Optional.of(session()));
        doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .when(scopeContentAccessGate).checkScopeContentAccess(USER_ID, TEAM_ID, "TEAM");
        assertThatThrownBy(() -> guard.requireSessionContentAccess(1L, USER_ID))
                .extracting(e -> ((BusinessException) e).getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002);
        given(sessionRepository.findById(2L)).willReturn(Optional.empty());
        assertThatThrownBy(() -> guard.requireSessionContentAccess(2L, USER_ID))
                .extracting(e -> ((BusinessException) e).getErrorCode()).isEqualTo(ProxyVoteErrorCode.SESSION_NOT_FOUND);
    }

    @Test
    @DisplayName("議案指定: 親セッションのスコープで門を通し、議案の不在は MOTION_NOT_FOUND")
    void 議案指定() {
        given(motionRepository.findById(9L)).willReturn(Optional.of(ProxyVoteMotionEntity.builder().sessionId(1L).build()));
        given(sessionRepository.findById(1L)).willReturn(Optional.of(session()));
        guard.requireMotionContentAccess(9L, USER_ID);
        verify(scopeContentAccessGate).checkScopeContentAccess(USER_ID, TEAM_ID, "TEAM");
        given(motionRepository.findById(8L)).willReturn(Optional.empty());
        assertThatThrownBy(() -> guard.requireMotionContentAccess(8L, USER_ID))
                .extracting(e -> ((BusinessException) e).getErrorCode()).isEqualTo(ProxyVoteErrorCode.MOTION_NOT_FOUND);
    }
}
