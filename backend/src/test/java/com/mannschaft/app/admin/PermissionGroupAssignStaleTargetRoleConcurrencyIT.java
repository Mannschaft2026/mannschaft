package com.mannschaft.app.admin;

import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.role.AbstractPermissionScopeIT;
import com.mannschaft.app.role.repository.PermissionGroupRepository;
import com.mannschaft.app.support.test.SharedRepositoryProxy;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.Advised;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * 陣 A4-7 T3a: 割当のロックを取る前に、別の管理者がグループの対象ロールを変えた場合。
 *
 * <p>割当はグループ行を {@code PESSIMISTIC_WRITE} でロックしてから、対象者の実効ロールとグループの対象ロールの一致を確かめる。
 * ロックより前にグループの Entity を永続化コンテキストへ読み込んでいると、ロックのクエリが最新の行を返しても Hibernate は
 * 管理中の Entity を更新せず、変更前の対象ロールで検証が通ってしまう。ここでは、ロックのクエリの直前で割当を止め、その間に
 * 対象ロールを DEPUTY_ADMIN → MEMBER に変えてコミットし、再開した割当が最新の対象ロールで 404 {@code ROLE_006} になり、
 * 割当が作られないことを確かめる。2 本の取引がそれぞれコミットする必要があるので、テスト用の取引を使わず、作ったデータは最後に消す。</p>
 *
 * <p>割当を止めるのに {@code @MockitoSpyBean} を使うと構成キー（テストコンテキスト）が 1 つ増える（規約 31 のラチェット）。
 * そこで Repository の実 proxy の先頭に一時 advisor を足し、ロックのクエリの直前で 1 回だけ待たせる。</p>
 */
@DisplayName("割当のロック前に対象ロールが変わった場合（A4-7 T3a）")
class PermissionGroupAssignStaleTargetRoleConcurrencyIT extends AbstractPermissionScopeIT {

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private ApplicationContext applicationContext;

    private Advised repositoryProxy;
    private DefaultPointcutAdvisor lockGate;

    private TransactionTemplate tx;
    private final long[] ids = new long[3];
    private Long groupId;
    private String slug;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        slug = "a47t3a-stale-" + java.util.UUID.randomUUID().toString().substring(0, 8);
        tx.executeWithoutResult(s -> {
            ids[0] = team(slug);
            ids[1] = admin(926_121_871L, ScopeType.TEAM, ids[0]);
            ids[2] = deputy(926_121_872L, ScopeType.TEAM, ids[0]);
        });
        groupId = tx.execute(s -> group(ScopeType.TEAM, ids[0], "副管理の係", "DEPUTY_ADMIN", "MANAGE_SCHEDULES"));
    }

    @AfterEach
    void tearDown() {
        if (repositoryProxy != null) {
            assertThat(repositoryProxy.removeAdvisor(lockGate)).isTrue();
            repositoryProxy = null;
        }
        tx.executeWithoutResult(s -> cleanUp(ids[0], List.of(ids[1], ids[2])));
    }

    @Test
    @DisplayName("単件割当: ロック前に対象ロールが MEMBER へ変わると、最新の対象ロールで 404 ROLE_006・割当なし")
    void 単件割当() throws Exception {
        assertStaleRoleRejected(patch("/api/v1/admin/permission-groups/" + groupId + "/assign/" + ids[2])
                .param("scopeType", "TEAM").param("scopeId", String.valueOf(ids[0])));
    }

    @Test
    @DisplayName("全件指定の割当: ロック前に対象ロールが MEMBER へ変わると、最新の対象ロールで 404 ROLE_006・割当なし")
    void 全件指定の割当() throws Exception {
        assertStaleRoleRejected(put("/api/v1/teams/" + slug + "/members/" + ids[2] + "/permission-groups")
                .contentType(MediaType.APPLICATION_JSON).content("{\"groupIds\":[" + groupId + "]}"));
    }

    private void assertStaleRoleRejected(MockHttpServletRequestBuilder request) throws Exception {
        CountDownLatch reached = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);
        AtomicBoolean armed = new AtomicBoolean(true);
        // 注入された proxy に足しても割当側へ届かないため、Bean 本体に足す。
        repositoryProxy = SharedRepositoryProxy.of(applicationContext, PermissionGroupRepository.class);
        lockGate = new DefaultPointcutAdvisor((MethodInterceptor) invocation -> {
            if ("findByIdInForUpdateOrderByIdAsc".equals(invocation.getMethod().getName())
                    && armed.compareAndSet(true, false)) {
                reached.countDown();
                assertThat(proceed.await(30, TimeUnit.SECONDS)).isTrue();
            }
            return invocation.proceed();
        });
        repositoryProxy.addAdvisor(0, lockGate);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<MvcResult> assign = pool.submit(() -> mockMvc.perform(request.with(as(ids[1]))).andReturn());
            assertThat(reached.await(30, TimeUnit.SECONDS)).as("割当がロックのクエリに達する").isTrue();
            // 別の管理者の変更（ロック前なので待たずにコミットされる）
            tx.executeWithoutResult(s -> em.createNativeQuery(
                    "UPDATE permission_groups SET target_role = 'MEMBER' WHERE id = :g")
                    .setParameter("g", groupId).executeUpdate());
            proceed.countDown();

            MvcResult r = assign.get(60, TimeUnit.SECONDS);
            assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(404);
            assertThat(errorCode(r)).isEqualTo("ROLE_006");
            List<Long> assigned = tx.execute(s -> assignedGroupIds(ids[2]));
            assertThat(assigned).as("対象ロールと合わない割当を作らない").isEmpty();
        } finally {
            proceed.countDown();
            pool.shutdownNow();
        }
    }

    private void cleanUp(Long team, List<Long> users) {
        for (String sql : List.of(
                "DELETE FROM user_permission_groups WHERE user_id IN (:u)",
                "DELETE FROM permission_group_permissions WHERE group_id IN (SELECT id FROM (SELECT id FROM permission_groups WHERE team_id = :t) x)",
                "DELETE FROM permission_groups WHERE team_id = :t",
                "DELETE FROM user_roles WHERE user_id IN (:u)",
                "DELETE FROM memberships WHERE user_id IN (:u)")) {
            var q = em.createNativeQuery(sql);
            if (sql.contains(":u")) {
                q.setParameter("u", users);
            }
            if (sql.contains(":t")) {
                q.setParameter("t", team);
            }
            q.executeUpdate();
        }
        em.createNativeQuery("DELETE FROM users WHERE id IN (:u)").setParameter("u", users).executeUpdate();
        em.createNativeQuery("DELETE FROM teams WHERE id = :t").setParameter("t", team).executeUpdate();
    }
}
