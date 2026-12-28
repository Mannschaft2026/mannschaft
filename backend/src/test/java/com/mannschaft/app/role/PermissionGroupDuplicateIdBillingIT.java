package com.mannschaft.app.role;

import com.mannschaft.app.common.featuregate.ExtendedScopeView;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.membership.domain.ScopeType;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.Advised;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

/**
 * 陣 A4-7 T3a: 権限グループの更新で要求に重複 ID があっても、課金権限ガード・ADMIN 専用の判定が先に効く。
 *
 * <p>重複の検出は元の要求で行うが、ROLE_007 を投げるのは課金権限ガード（{@code authorizeMutation}）と
 * {@code requireMutationAuthority} の後。DEPUTY_ADMIN が課金権限グループを重複 ID 付きで更新しても、
 * 従来どおり 403 {@code COMMON_002} と拒否の監査（{@code BILLING_PERMISSION_GROUP_DENIED}）が出る。</p>
 *
 * <p>監査の呼び出しは {@code @MockitoSpyBean} で観測すると構成キー（テストコンテキスト）が 1 つ増える（規約 31 のラチェット）。
 * そこで {@link AuditLogService} の実 proxy（{@code @Async}）の先頭に一時 advisor を足し、呼び出しスレッドで
 * {@code record} の事象種別と利用者を記録する（実処理はそのまま進める）。</p>
 */
@Transactional
@DisplayName("権限グループ更新の重複 ID と課金権限ガードの順（A4-7 T3a）")
class PermissionGroupDuplicateIdBillingIT extends AbstractPermissionScopeIT {

    private static final String T = "a47t3a-pgdup-t";
    private static final String DENIED = "BILLING_PERMISSION_GROUP_DENIED";

    @Autowired
    private AuditLogService auditLogService;

    /** {@code record} の呼び出し（事象種別, 利用者 ID, チーム ID）。 */
    private final List<List<Object>> auditCalls = new CopyOnWriteArrayList<>();
    private Advised auditProxy;
    private DefaultPointcutAdvisor auditObserver;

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
        observeAuditRecords();
    }

    @AfterEach
    void removeAuditObserver() {
        if (auditProxy != null) {
            assertThat(auditProxy.removeAdvisor(auditObserver)).isTrue();
        }
    }

    /** 実 proxy の先頭（非同期化より前）に advisor を足し、要求スレッドでの record の呼び出しを記録する。 */
    private void observeAuditRecords() {
        assertThat(auditLogService).as("前提: AuditLogService は @Async の実 proxy").isInstanceOf(Advised.class);
        auditProxy = (Advised) auditLogService;
        auditObserver = new DefaultPointcutAdvisor((MethodInterceptor) invocation -> {
            if ("record".equals(invocation.getMethod().getName())) {
                Object[] args = invocation.getArguments();
                auditCalls.add(java.util.Arrays.asList(args[0], args[1], args[3]));
            }
            return invocation.proceed();
        });
        auditProxy.addAdvisor(0, auditObserver);
    }

    /** 拒否の監査の件数。userId を渡すと、その利用者かつチーム ID 付き（旧 {@code anyLong()} 相当）のものに絞る。 */
    private long deniedAudits(Long userId) {
        return auditCalls.stream()
                .filter(c -> DENIED.equals(c.get(0)))
                .filter(c -> userId == null || (userId.equals(c.get(1)) && c.get(2) instanceof Long))
                .count();
    }

    private MvcResult update(Long groupId, Long actor, Long... permissionIds) throws Exception {
        return mockMvc.perform(patch("/api/v1/teams/" + T + "/permission-groups/" + groupId).header(ExtendedScopeView.HEADER_NAME, "OPEN")
                .contentType(MediaType.APPLICATION_JSON)
                .content(groupJson("課金", "DEPUTY_ADMIN", permissionIds))
                .with(as(actor))).andReturn();
    }

    @Test
    @DisplayName("DEPUTY_ADMIN が課金権限グループを重複 ID 付きで更新 → 403 COMMON_002・拒否の監査 1 件・DB 不変")
    void 課金ガードが重複より先() throws Exception {
        Long g = group(ScopeType.TEAM, teamId, "課金", "DEPUTY_ADMIN", "MANAGE_TEAM_BILLING");
        flushAndClear();
        auditCalls.clear();

        MvcResult r = update(g, deputyId, billing, billing);

        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(403);
        assertThat(errorCode(r)).isEqualTo("COMMON_002");
        assertThat(deniedAudits(null)).as("拒否の監査は 1 件").isEqualTo(1);
        assertThat(deniedAudits(deputyId)).as("拒否の監査は操作者のもの").isEqualTo(1);
        em.clear();
        assertThat(groupPermissionNames(g)).containsExactly("MANAGE_TEAM_BILLING");
    }

    @Test
    @DisplayName("権限のある ADMIN が重複 ID 付きで更新 → 従来どおり 404 ROLE_007・拒否の監査なし・DB 不変")
    void 権限があれば重複はROLE_007() throws Exception {
        Long g = group(ScopeType.TEAM, teamId, "課金", "DEPUTY_ADMIN", "MANAGE_TEAM_BILLING");
        flushAndClear();
        auditCalls.clear();

        MvcResult r = update(g, adminId, sched, sched);

        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(404);
        assertThat(errorCode(r)).isEqualTo("ROLE_007");
        assertThat(deniedAudits(null)).as("拒否の監査なし").isZero();
        em.clear();
        assertThat(groupPermissionNames(g)).containsExactly("MANAGE_TEAM_BILLING");
    }

}
