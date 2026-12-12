package com.mannschaft.app.role.service;

import com.mannschaft.app.role.repository.RolePermissionRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link DelegatedPermissionPolicy} の単体テスト（CMP-261211-1354）。
 * 委譲権限＝DEPUTY_ADMIN の既定付与に無い権限。名前の一覧を持たず、新しい権限は既定で委譲権限になる。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("DelegatedPermissionPolicy 単体テスト")
class DelegatedPermissionPolicyTest {

    @Mock
    private RolePermissionRepository rolePermissionRepository;

    @InjectMocks
    private DelegatedPermissionPolicy policy;

    @Test
    @DisplayName("DEPUTY_ADMIN の既定付与に無い権限を 1 つでも含めば委譲権限を含む（新しい権限 ID も既定で委譲権限）")
    void containsDelegatedWhenAnyPermissionIsNotDeputyDefault() {
        given(rolePermissionRepository.findDefaultPermissionIdsByRoleName("DEPUTY_ADMIN")).willReturn(List.of(1L, 2L));

        assertThat(policy.containsDelegated(List.of(1L, 2L))).isFalse();
        assertThat(policy.containsDelegated(List.of(1L, 999L))).isTrue();
    }

    @Test
    @DisplayName("空・null は委譲権限を含まない（DB を引かない）")
    void emptyIsNotDelegated() {
        assertThat(policy.containsDelegated(List.of())).isFalse();
        assertThat(policy.containsDelegated(null)).isFalse();
        verify(rolePermissionRepository, never()).findDefaultPermissionIdsByRoleName("DEPUTY_ADMIN");
    }
}
