package com.mannschaft.app.role.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.role.RoleErrorCode;
import com.mannschaft.app.team.TeamErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;

/**
 * CMP-261124-0159: 再招待の有効化（{@code activateOrFail}）のエラー変換。
 * 非公開化による業務上の拒否（TEAM_073）はそのまま伝え、DB 障害などの想定外の失敗と 0 行だけを ROLE_019 にする。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("InviteReissueRequestService#activateOrFail のエラー変換（CMP-261124-0159）")
class InviteReissueActivateErrorTest {

    private static final UUID PENDING_ID = UUID.randomUUID();

    @Mock private MembershipInviteTokenIssuer issuer;
    @InjectMocks private InviteReissueRequestService service;

    @Test
    @DisplayName("有効化の前に非公開化されて TEAM_073 になったら、ROLE_019 に畳まず TEAM_073 のまま伝える")
    void 業務上の拒否はそのまま伝わる() {
        given(issuer.activateStaged(10L, 20L)).willThrow(new BusinessException(TeamErrorCode.TEAM_073));

        assertThatThrownBy(() -> service.activateOrFail(PENDING_ID, 10L, 20L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(TeamErrorCode.TEAM_073));
    }

    @Test
    @DisplayName("想定外の失敗（DB 障害など）は ROLE_019")
    void 想定外の失敗はROLE_019() {
        given(issuer.activateStaged(10L, 20L)).willThrow(new IllegalStateException("db down"));

        assertThatThrownBy(() -> service.activateOrFail(PENDING_ID, 10L, 20L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(RoleErrorCode.ROLE_019));
    }

    @Test
    @DisplayName("0 行（窓切れ・失効が先に勝った）は ROLE_019")
    void ゼロ行はROLE_019() {
        given(issuer.activateStaged(10L, 20L)).willReturn(false);

        assertThatThrownBy(() -> service.activateOrFail(PENDING_ID, 10L, 20L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(RoleErrorCode.ROLE_019));
    }
}
