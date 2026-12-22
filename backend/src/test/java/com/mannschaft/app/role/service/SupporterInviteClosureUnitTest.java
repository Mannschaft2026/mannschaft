package com.mannschaft.app.role.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.role.entity.RoleEntity;
import com.mannschaft.app.role.repository.InviteTokenRepository;
import com.mannschaft.app.role.repository.RoleRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;

/**
 * 閉鎖中は SUPPORTER ロールの招待の発行（個人指名）・再発行を拒否することの単体試験（陣 A3-4 追補・検分 H2）。
 *
 * <p>共有招待の発行・承諾・参加申請承認は実 DB の {@code SupporterInviteClosureIT} で踏む。ここは
 * 実 DB の準備が重い個人指名招待（チャット）と再招待の入口を、判定の分岐だけで固める。</p>
 */
@DisplayName("閉鎖中の応援者招待の拒否（個人指名・再招待）")
class SupporterInviteClosureUnitTest {

    private static final String GATE = "FEATURE_GATE_001";

    private static RoleEntity role(long id, String name) {
        RoleEntity role = org.mockito.Mockito.mock(RoleEntity.class);
        org.mockito.Mockito.lenient().when(role.getId()).thenReturn(id);
        org.mockito.Mockito.lenient().when(role.getName()).thenReturn(name);
        return role;
    }

    @Nested
    @ExtendWith(MockitoExtension.class)
    @DisplayName("MembershipInviteService（チャットからの個人指名招待）")
    class MembershipInvite {
        @Mock private RoleRepository roleRepository;
        @Mock private ExtendedScopeGate extendedScopeGate;
        @InjectMocks private MembershipInviteService service;

        @Test
        @DisplayName("閉鎖中: SUPPORTER ロールの指定は 403 FEATURE_GATE_001")
        void 閉鎖中は応援者を指定できない() {
            given(extendedScopeGate.isClosed()).willReturn(true);
            RoleEntity supporter = role(2L, "SUPPORTER");
            given(roleRepository.findById(2L)).willReturn(Optional.of(supporter));

            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(service, "resolveNonPrivilegedRoleId", 2L))
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.getErrorCode().getCode()).isEqualTo(GATE));
        }

        @Test
        @DisplayName("閉鎖中でも MEMBER の指定は従来どおり")
        void 閉鎖中もメンバーは指定できる() {
            RoleEntity member = role(3L, "MEMBER");
            given(roleRepository.findById(3L)).willReturn(Optional.of(member));

            Long id = ReflectionTestUtils.invokeMethod(service, "resolveNonPrivilegedRoleId", 3L);

            assertThat(id).isEqualTo(3L);
        }

        @Test
        @DisplayName("開放中: SUPPORTER の指定は従来どおり（回帰）")
        void 開放中は応援者を指定できる() {
            given(extendedScopeGate.isClosed()).willReturn(false);
            RoleEntity supporter = role(2L, "SUPPORTER");
            given(roleRepository.findById(2L)).willReturn(Optional.of(supporter));

            Long id = ReflectionTestUtils.invokeMethod(service, "resolveNonPrivilegedRoleId", 2L);

            assertThat(id).isEqualTo(2L);
        }
    }

    @Nested
    @ExtendWith(MockitoExtension.class)
    @DisplayName("InviteReissueRequestService（再招待）")
    class Reissue {
        @Mock private RoleRepository roleRepository;
        @Mock private InviteTokenRepository inviteTokenRepository;
        @Mock private ExtendedScopeGate extendedScopeGate;
        @InjectMocks private InviteReissueRequestService service;

        @Test
        @DisplayName("閉鎖中: 元の招待が SUPPORTER の再招待は 403 FEATURE_GATE_001")
        void 閉鎖中は応援者の再招待を拒否する() {
            given(extendedScopeGate.isClosed()).willReturn(true);
            given(inviteTokenRepository.findRoleNameByTokenHash("h")).willReturn(Optional.of("SUPPORTER"));

            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(service, "grantRoleId", "h"))
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.getErrorCode().getCode()).isEqualTo(GATE));
        }

        @Test
        @DisplayName("閉鎖中でも元の招待が MEMBER の再招待は従来どおり")
        void 閉鎖中もメンバーの再招待は通る() {
            given(inviteTokenRepository.findRoleNameByTokenHash("h")).willReturn(Optional.of("MEMBER"));
            RoleEntity member = role(3L, "MEMBER");
            given(roleRepository.findByName("MEMBER")).willReturn(Optional.of(member));

            Long id = ReflectionTestUtils.invokeMethod(service, "grantRoleId", "h");

            assertThat(id).isEqualTo(3L);
        }
    }
}
