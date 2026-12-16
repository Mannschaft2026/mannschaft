package com.mannschaft.app.effortrecord.event;

import com.mannschaft.app.effortrecord.service.EffortShareCoordinator;
import com.mannschaft.app.effortrecord.service.EffortTeamShareTxService;
import com.mannschaft.app.membership.event.MembershipsBulkEndedEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * CMP-261124-0159 PR-T: 非公開化の一括退出による頑張り記録の共有の失効を、1 件の非同期タスクで加入期間ごとに行う
 * （1 件ずつのイベントで event-pool に人数分のタスクを積まない）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261124-0159 EffortShareEventListener 一括退出")
class EffortShareEventListenerBulkTest {

    @Mock private EffortShareCoordinator coordinator;
    @Mock private EffortTeamShareTxService teamTx;

    @InjectMocks
    private EffortShareEventListener listener;

    @Test
    @DisplayName("TEAM の一括退出は、終えた加入期間ごとに共有を失効させ、1 件の失敗で残りを止めない")
    void 加入期間ごとに失効させる() {
        given(coordinator.revokeForMembership(10L, 21L, 101L)).willThrow(new IllegalStateException("試練"));

        listener.onMembershipsBulkEnded(new MembershipsBulkEndedEvent("TEAM", 10L, List.of(
                new MembershipsBulkEndedEvent.EndedMembership(21L, 101L),
                new MembershipsBulkEndedEvent.EndedMembership(22L, 102L)),
                MembershipsBulkEndedEvent.Reason.MEMBERS_ONLY_TRANSITION));

        verify(coordinator).revokeForMembership(10L, 21L, 101L);
        verify(coordinator).revokeForMembership(10L, 22L, 102L);
    }

    @Test
    @DisplayName("TEAM 以外の一括退出では何もしない")
    void チーム以外は対象外() {
        listener.onMembershipsBulkEnded(new MembershipsBulkEndedEvent("ORGANIZATION", 10L, List.of(
                new MembershipsBulkEndedEvent.EndedMembership(21L, 101L)),
                MembershipsBulkEndedEvent.Reason.MEMBERS_ONLY_TRANSITION));

        verifyNoInteractions(coordinator);
    }
}
