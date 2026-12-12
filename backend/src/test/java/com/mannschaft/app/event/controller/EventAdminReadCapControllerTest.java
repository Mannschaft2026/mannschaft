package com.mannschaft.app.event.controller;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.event.EventScopeType;
import com.mannschaft.app.event.service.EventRollCallService;
import com.mannschaft.app.event.service.EventRsvpService;
import com.mannschaft.app.event.service.EventScopeAccessGuard;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 管理者向けの閲覧（点呼履歴・事前通知一覧）が、従来の管理者判定に親チーム上限を AND することの単体テスト
 * （CMP-261124-0159 PR-W9・AC-0159-25）。ガードの @Transactional クラスに入口を足さないため、上限は Controller が課す。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("イベントの管理者向け閲覧の親チーム上限（CMP-261124-0159 PR-W9）")
class EventAdminReadCapControllerTest {

    private static final Long USER_ID = 5L;
    private static final Long TEAM_ID = 77L;
    private static final Long EVENT_ID = 9L;

    @Mock private EventRollCallService rollCallService;
    @Mock private EventRsvpService rsvpService;
    @Mock private EventScopeAccessGuard eventScopeAccessGuard;
    @Mock private ScopeContentAccessGate scopeContentAccessGate;

    @InjectMocks private EventRollCallController rollCallController;
    @InjectMocks private EventRsvpController rsvpController;

    @BeforeEach
    void authenticate() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(String.valueOf(USER_ID), "N/A", List.of()));
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("在籍を失いロールだけが残った管理者（親チーム上限越え）は 403 COMMON_002。管理者判定・サービスへ進まない")
    void beyondCap_forbidden() {
        given(scopeContentAccessGate.isBeyondTeamContentCap(USER_ID, TEAM_ID, "TEAM")).willReturn(true);

        assertThatThrownBy(() -> rollCallController.getSessions(TEAM_ID, EVENT_ID))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002);
        assertThatThrownBy(() -> rsvpController.getAdvanceNotices(TEAM_ID, EVENT_ID))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002);

        verify(eventScopeAccessGuard, never()).requireScopeAdmin(USER_ID, EventScopeType.TEAM, TEAM_ID, EVENT_ID);
        verify(rollCallService, never()).getRollCallSessions(EVENT_ID);
        verify(rsvpService, never()).getAdvanceNotices(EVENT_ID, TEAM_ID);
    }

    @Test
    @DisplayName("上限内は従来どおり管理者判定（requireScopeAdmin）へ進む")
    void withinCap_delegatesToAdminCheck() {
        given(scopeContentAccessGate.isBeyondTeamContentCap(USER_ID, TEAM_ID, "TEAM")).willReturn(false);
        given(rollCallService.getRollCallSessions(EVENT_ID)).willReturn(List.of());

        assertThat(rollCallController.getSessions(TEAM_ID, EVENT_ID).getBody()).isNotNull();

        verify(eventScopeAccessGuard).requireScopeAdmin(USER_ID, EventScopeType.TEAM, TEAM_ID, EVENT_ID);
    }

    @Test
    @DisplayName("Z-C1: 非所属の SYSTEM_ADMIN も上限を免除されず、上限越えなら 403 COMMON_002（管理者判定・サービスへ進まない）")
    void systemAdmin_beyondCap_forbidden() {
        // 戦役 Z-C1: 旧テスト（main #5590）は SYSTEM_ADMIN を上限の対象外として通していた。SYSTEM_ADMIN はチーム・組織に入らない
        // 運用管理専用（マスター決定 2026-12-11）のため、上限越えなら在籍を失った管理者・部外者と同じ拒否にする。
        org.mockito.Mockito.lenient().when(scopeContentAccessGate.isSystemAdmin(USER_ID)).thenReturn(true);
        given(scopeContentAccessGate.isBeyondTeamContentCap(USER_ID, TEAM_ID, "TEAM")).willReturn(true);

        assertThatThrownBy(() -> rsvpController.getAdvanceNotices(TEAM_ID, EVENT_ID))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002);
        assertThatThrownBy(() -> rollCallController.getSessions(TEAM_ID, EVENT_ID))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002);

        verify(scopeContentAccessGate, never()).isSystemAdmin(USER_ID);
        verify(eventScopeAccessGuard, never()).requireScopeAdmin(USER_ID, EventScopeType.TEAM, TEAM_ID, EVENT_ID);
        verify(rsvpService, never()).getAdvanceNotices(EVENT_ID, TEAM_ID);
    }
}
