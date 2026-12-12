package com.mannschaft.app.membership.event;

import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.membership.entity.MemberPositionEntity;
import com.mannschaft.app.membership.repository.MemberPositionRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

/** CMP-261124-0159 PR-RC: 区分の付け替えで終えた在籍の現役役職を離任させるリスナーの単体テスト。 */
@ExtendWith(MockitoExtension.class)
@DisplayName("MembershipRoleKindTransferredPositionListener（PR-RC）")
class MembershipRoleKindTransferredPositionListenerTest {

    @Mock private MemberPositionRepository memberPositionRepository;
    @InjectMocks private MembershipRoleKindTransferredPositionListener listener;

    @Test
    @DisplayName("終えた在籍の現役役職を、在籍を終えた時刻で離任させる")
    void 現役役職を離任させる() {
        MemberPositionEntity position = MemberPositionEntity.builder().membershipId(700L).positionId(1L)
                .startedAt(LocalDateTime.of(2026, 1, 1, 0, 0)).build();
        given(memberPositionRepository.findCurrentByMembership(700L)).willReturn(List.of(position));
        LocalDateTime endedAt = LocalDateTime.of(2026, 12, 12, 10, 0);

        listener.onTransferred(new MembershipRoleKindTransferredEvent(700L,
                endedAt.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant()));

        assertThat(position.getEndedAt()).as("サーバの壁時計で離任").isEqualTo(endedAt);
        verify(memberPositionRepository).saveAll(List.of(position));
    }

    @Test
    @DisplayName("発行元と同じトランザクションで動く（MANDATORY）")
    void 同じトランザクション() throws Exception {
        Transactional tx = MembershipRoleKindTransferredPositionListener.class
                .getMethod("onTransferred", MembershipRoleKindTransferredEvent.class).getAnnotation(Transactional.class);
        assertThat(tx.propagation()).isEqualTo(Propagation.MANDATORY);
    }
}
