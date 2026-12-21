package com.mannschaft.app.team.listener;

import com.mannschaft.app.role.event.MembershipChangedEvent;
import com.mannschaft.app.team.repository.TeamRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * F15.4 Phase 4: {@link TeamMemberCountListener} の単体テスト。
 *
 * <p>ASSIGNED / REMOVED → チーム行のロック下で再集計、CHANGED → no-op、一括退出の再発行 → 無視、ORGANIZATION → 無視
 * の各分岐をモックで検証する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("TeamMemberCountListener 単体テスト")
class TeamMemberCountListenerTest {

    private static final Long TEAM_ID = 100L;
    private static final Long USER_ID = 1L;
    private static final Long ORG_ID = 200L;

    @Mock private TeamRepository teamRepository;
    @InjectMocks private TeamMemberCountListener listener;

    @Nested
    @DisplayName("TEAM スコープ（CMP-261124-0159: チーム行をロックして在籍実勢から再集計）")
    class TeamScope {

        @Test
        @DisplayName("ASSIGNED でチーム行をロックし、在籍実勢を数えて書き込む")
        void assignedRecalculates() {
            given(teamRepository.countLiveMembers(TEAM_ID)).willReturn(7L);

            listener.onMembershipChanged(new MembershipChangedEvent(
                    USER_ID, "TEAM", TEAM_ID, MembershipChangedEvent.ChangeType.ASSIGNED));

            InOrder order = inOrder(teamRepository);
            order.verify(teamRepository).lockForMemberCount(TEAM_ID);
            order.verify(teamRepository).countLiveMembers(TEAM_ID);
            order.verify(teamRepository).setMemberCount(TEAM_ID, 7L);
        }

        @Test
        @DisplayName("REMOVED でも同じく再集計する（±1 の相対更新はしない）")
        void removedRecalculates() {
            given(teamRepository.countLiveMembers(TEAM_ID)).willReturn(3L);

            listener.onMembershipChanged(new MembershipChangedEvent(
                    USER_ID, "TEAM", TEAM_ID, MembershipChangedEvent.ChangeType.REMOVED));

            verify(teamRepository).setMemberCount(TEAM_ID, 3L);
            verify(teamRepository, never()).incrementMemberCount(eq(TEAM_ID));
            verify(teamRepository, never()).decrementMemberCount(eq(TEAM_ID));
        }

        @Test
        @DisplayName("CHANGED ではカウント更新されない（人数不変）")
        void changedDoesNothing() {
            listener.onMembershipChanged(new MembershipChangedEvent(
                    USER_ID, "TEAM", TEAM_ID, MembershipChangedEvent.ChangeType.CHANGED));

            verifyNoInteractions(teamRepository);
        }

        @Test
        @DisplayName("一括退出の再発行（発行元で確定済み）は再集計しない")
        void bulkReplayIsSkipped() {
            listener.onMembershipChanged(new MembershipChangedEvent(
                    USER_ID, "TEAM", TEAM_ID, MembershipChangedEvent.ChangeType.REMOVED, true));

            verifyNoInteractions(teamRepository);
        }

        @Test
        @DisplayName("Repository が例外を投げてもリスナーは伝播させない（WARN ログのみ）")
        void swallowsRepositoryException() {
            given(teamRepository.countLiveMembers(TEAM_ID)).willThrow(new RuntimeException("DB error"));

            listener.onMembershipChanged(new MembershipChangedEvent(
                    USER_ID, "TEAM", TEAM_ID, MembershipChangedEvent.ChangeType.ASSIGNED));

            verify(teamRepository, never()).setMemberCount(eq(TEAM_ID), org.mockito.ArgumentMatchers.anyLong());
        }
    }

    @Nested
    @DisplayName("ORGANIZATION スコープは対象外")
    class OrganizationScope {

        @Test
        @DisplayName("ASSIGNED でも teamRepository は呼ばれない")
        void organizationAssignedIsIgnored() {
            listener.onMembershipChanged(new MembershipChangedEvent(
                    USER_ID, "ORGANIZATION", ORG_ID, MembershipChangedEvent.ChangeType.ASSIGNED));

            verifyNoInteractions(teamRepository);
        }

        @Test
        @DisplayName("REMOVED でも teamRepository は呼ばれない")
        void organizationRemovedIsIgnored() {
            listener.onMembershipChanged(new MembershipChangedEvent(
                    USER_ID, "ORGANIZATION", ORG_ID, MembershipChangedEvent.ChangeType.REMOVED));

            verifyNoInteractions(teamRepository);
        }
    }
}
