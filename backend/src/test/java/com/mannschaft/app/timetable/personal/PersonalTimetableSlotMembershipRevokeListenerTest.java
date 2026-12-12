package com.mannschaft.app.timetable.personal;

import com.mannschaft.app.role.event.MembershipChangedEvent;
import com.mannschaft.app.timetable.WeekPattern;
import com.mannschaft.app.timetable.personal.entity.PersonalTimetableSlotEntity;
import com.mannschaft.app.timetable.personal.listener.PersonalTimetableSlotMembershipRevokeListener;
import com.mannschaft.app.timetable.personal.repository.PersonalTimetableSlotRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * F03.15 Phase 4 PersonalTimetableSlotMembershipRevokeListener のユニットテスト。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("PersonalTimetableSlotMembershipRevokeListener ユニットテスト")
class PersonalTimetableSlotMembershipRevokeListenerTest {

    private static final Long USER_ID = 100L;
    private static final Long TEAM_ID = 50L;

    @Mock private PersonalTimetableSlotRepository personalSlotRepository;

    private PersonalTimetableSlotMembershipRevokeListener listener;

    @BeforeEach
    void setUp() {
        listener = new PersonalTimetableSlotMembershipRevokeListener(personalSlotRepository);
    }

    private static PersonalTimetableSlotEntity buildLinkedSlot() {
        PersonalTimetableSlotEntity s = PersonalTimetableSlotEntity.builder()
                .personalTimetableId(1L)
                .dayOfWeek("MON")
                .periodNumber(2)
                .weekPattern(WeekPattern.EVERY)
                .subjectName("test")
                .autoSyncChanges(true)
                .linkedTeamId(TEAM_ID)
                .linkedTimetableId(200L)
                .linkedSlotId(11L)
                .build();
        return s;
    }

    @Test
    @DisplayName("REMOVED + TEAM スコープで該当コマのリンクを NULL クリア")
    void TEAM_REMOVED_リンク解除() {
        PersonalTimetableSlotEntity slot = buildLinkedSlot();
        given(personalSlotRepository.findByLinkedTeamIdAndOwnerUserId(USER_ID, TEAM_ID))
                .willReturn(List.of(slot));

        listener.onMembershipChanged(new MembershipChangedEvent(
                USER_ID, "TEAM", TEAM_ID, MembershipChangedEvent.ChangeType.REMOVED));

        assertThat(slot.getLinkedTeamId()).isNull();
        assertThat(slot.getLinkedTimetableId()).isNull();
        assertThat(slot.getLinkedSlotId()).isNull();
        verify(personalSlotRepository).saveAll(anyList());
    }

    @Test
    @DisplayName("ASSIGNED は対象外")
    void ASSIGNED_スキップ() {
        listener.onMembershipChanged(new MembershipChangedEvent(
                USER_ID, "TEAM", TEAM_ID, MembershipChangedEvent.ChangeType.ASSIGNED));
        verify(personalSlotRepository, never()).findByLinkedTeamIdAndOwnerUserId(any(), any());
    }

    @Test
    @DisplayName("ORGANIZATION スコープは対象外")
    void ORG_スコープスキップ() {
        listener.onMembershipChanged(new MembershipChangedEvent(
                USER_ID, "ORGANIZATION", TEAM_ID, MembershipChangedEvent.ChangeType.REMOVED));
        verify(personalSlotRepository, never()).findByLinkedTeamIdAndOwnerUserId(any(), any());
    }

    @Test
    @DisplayName("PR-RC: 解除の失敗は握りつぶさず発行元へ伝える（同じトランザクションで巻き戻す）")
    void 解除の失敗は伝播する() {
        given(personalSlotRepository.findByLinkedTeamIdAndOwnerUserId(USER_ID, TEAM_ID))
                .willThrow(new IllegalStateException("db down"));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> listener.onMembershipChanged(new MembershipChangedEvent(
                USER_ID, "TEAM", TEAM_ID, MembershipChangedEvent.ChangeType.REMOVED)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("PR-RC: 発行元と同じトランザクションで動く（MANDATORY）")
    void 発行元と同じトランザクション() throws Exception {
        org.springframework.transaction.annotation.Transactional tx = PersonalTimetableSlotMembershipRevokeListener.class
                .getMethod("onMembershipChanged", MembershipChangedEvent.class)
                .getAnnotation(org.springframework.transaction.annotation.Transactional.class);
        assertThat(tx.propagation()).isEqualTo(org.springframework.transaction.annotation.Propagation.MANDATORY);
    }
}
