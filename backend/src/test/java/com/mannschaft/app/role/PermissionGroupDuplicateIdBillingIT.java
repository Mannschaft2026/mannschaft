package com.mannschaft.app.role;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.membership.domain.ScopeType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

/**
 * 陣 A4-7 T3a: 権限グループの更新で要求に重複 ID があっても、課金権限ガード・ADMIN 専用の判定が先に効く。
 *
 * <p>重複の検出は元の要求で行うが、ROLE_007 を投げるのは課金権限ガード（{@code authorizeMutation}）と
 * {@code requireMutationAuthority} の後。DEPUTY_ADMIN が課金権限グループを重複 ID 付きで更新しても、
 * 従来どおり 403 {@code COMMON_002} と拒否の監査（{@code BILLING_PERMISSION_GROUP_DENIED}）が出る。</p>
 */
@Transactional
@DisplayName("権限グループ更新の重複 ID と課金権限ガードの順（A4-7 T3a）")
class PermissionGroupDuplicateIdBillingIT extends AbstractPermissionScopeIT {

    private static final String T = "a47t3a-pgdup-t";
    private static final String DENIED = "BILLING_PERMISSION_GROUP_DENIED";

    @MockitoSpyBean
    private AuditLogService auditLogService;

    private Long teamId;
    private Long adminId;
    private Long deputyId;
    private Long billing;
    private Long sched;

    @BeforeEach
    void setUp() {
        teamId = team(T);
        adminId = admin(926_121_861L, ScopeType.TEAM, teamId);
        deputyId = deputy(926_121_862L, ScopeType.TEAM, teamId);
        billing = permission("MANAGE_TEAM_BILLING");
        sched = permission("MANAGE_SCHEDULES");
        flushAndClear();
        clearInvocations(auditLogService);
    }

    private MvcResult update(Long groupId, Long actor, Long... permissionIds) throws Exception {
        return mockMvc.perform(patch("/api/v1/teams/" + T + "/permission-groups/" + groupId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(groupJson("課金", "DEPUTY_ADMIN", permissionIds))
                .with(as(actor))).andReturn();
    }

    @Test
    @DisplayName("DEPUTY_ADMIN が課金権限グループを重複 ID 付きで更新 → 403 COMMON_002・拒否の監査 1 件・DB 不変")
    void 課金ガードが重複より先() throws Exception {
        Long g = group(ScopeType.TEAM, teamId, "課金", "DEPUTY_ADMIN", "MANAGE_TEAM_BILLING");
        flushAndClear();
        clearInvocations(auditLogService);

        MvcResult r = update(g, deputyId, billing, billing);

        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(403);
        assertThat(errorCode(r)).isEqualTo("COMMON_002");
        verify(auditLogService, times(1)).record(eq(DENIED), eq(deputyId), any(), anyLong(), any(),
                any(), any(), any(), any());
        em.clear();
        assertThat(groupPermissionNames(g)).containsExactly("MANAGE_TEAM_BILLING");
    }

    @Test
    @DisplayName("権限のある ADMIN が重複 ID 付きで更新 → 従来どおり 404 ROLE_007・拒否の監査なし・DB 不変")
    void 権限があれば重複はROLE_007() throws Exception {
        Long g = group(ScopeType.TEAM, teamId, "課金", "DEPUTY_ADMIN", "MANAGE_TEAM_BILLING");
        flushAndClear();
        clearInvocations(auditLogService);

        MvcResult r = update(g, adminId, sched, sched);

        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(404);
        assertThat(errorCode(r)).isEqualTo("ROLE_007");
        verify(auditLogService, never()).record(eq(DENIED), any(), any(), any(), any(), any(), any(), any(), any());
        em.clear();
        assertThat(groupPermissionNames(g)).containsExactly("MANAGE_TEAM_BILLING");
    }

}
