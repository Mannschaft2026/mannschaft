package com.mannschaft.app.proxyvote.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.proxyvote.ProxyVoteScopeType;
import com.mannschaft.app.proxyvote.SessionStatus;
import com.mannschaft.app.proxyvote.dto.CastVoteRequest;
import com.mannschaft.app.proxyvote.entity.ProxyVoteSessionEntity;
import com.mannschaft.app.proxyvote.repository.ProxyDelegationRepository;
import com.mannschaft.app.proxyvote.repository.ProxyVoteMotionRepository;
import com.mannschaft.app.proxyvote.repository.ProxyVoteRepository;
import com.mannschaft.app.proxyvote.repository.ProxyVoteSessionRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * CMP-261124-0159 PR-W8: V-0159-W8-3: 議決権代理行使の入口が共通の門（親チーム上限つき）を通ること。
 *
 * <p>セッションのスコープ（TEAM なら teamId）で門を通し、上限を越える利用者には後続の処理（状態検査・データ取得）に進ませない。
 * 門の判定そのものは {@code ScopeContentAccessGateTest} と Matrix IT が固定する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("V-0159-W8-3: 議決権代理行使の閲覧上限（共通の門）")
class ProxyVoteScopeContentGateTest {

    private static final Long SESSION_ID = 1L;
    private static final Long TEAM_ID = 5L;
    private static final Long USER_ID = 100L;

    @Mock private ProxyVoteSessionRepository sessionRepository;
    @Mock private ProxyVoteMotionRepository motionRepository;
    @Mock private ProxyVoteRepository voteRepository;
    @Mock private ProxyDelegationRepository delegationRepository;
    @Mock private ProxyVoteQuorumCalculator quorumCalculator;
    @Mock private ScopeContentAccessGate scopeContentAccessGate;

    @InjectMocks private ProxyVoteResultService resultService;
    @InjectMocks private ProxyVoteCastService castService;

    private ProxyVoteSessionEntity teamSession() {
        return ProxyVoteSessionEntity.builder().scopeType(ProxyVoteScopeType.TEAM).teamId(TEAM_ID)
                .status(SessionStatus.OPEN).build();
    }

    private void denyAtGate() {
        doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .when(scopeContentAccessGate).checkScopeContentAccess(USER_ID, TEAM_ID, "TEAM");
    }

    @Test
    @DisplayName("協力クラスの門: 渡されたスコープ種別・ID で門を通し、上限を越えれば 403")
    void 協力クラスの門() {
        resultService.checkScopeContentAccess(USER_ID, TEAM_ID, "TEAM");
        verify(scopeContentAccessGate).checkScopeContentAccess(USER_ID, TEAM_ID, "TEAM");
        resultService.checkScopeContentAccess(USER_ID, 7L, "ORGANIZATION");
        verify(scopeContentAccessGate).checkScopeContentAccess(USER_ID, 7L, "ORGANIZATION");

        denyAtGate();
        assertThatThrownBy(() -> resultService.checkScopeContentAccess(USER_ID, TEAM_ID, "TEAM"))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002);
    }

    @Test
    @DisplayName("投票・投票変更: 上限を越える利用者は状態検査にも進まず 403（議決権＝中身の閲覧権の内側）")
    void 投票は上限を越えると進めない() {
        given(sessionRepository.findById(SESSION_ID)).willReturn(Optional.of(teamSession()));
        denyAtGate();

        assertThatThrownBy(() -> castService.castVote(SESSION_ID, new CastVoteRequest(List.of()), USER_ID))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002);
        assertThatThrownBy(() -> castService.updateVote(SESSION_ID, new CastVoteRequest(List.of()), USER_ID))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002);
        verifyNoInteractions(motionRepository, voteRepository, delegationRepository);
    }
}
