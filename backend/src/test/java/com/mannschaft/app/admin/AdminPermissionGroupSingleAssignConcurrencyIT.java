package com.mannschaft.app.admin;

import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.role.AbstractPermissionScopeIT;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

/**
 * 陣 A4-7 T3a・S5f（AC-18）の並行の行: 同じ利用者に別々のグループを単件で並行に割り当てても、両方とも残る
 * （使用者行のロックで直列化）。2 本の要求がそれぞれコミットする必要があるので、テスト用のトランザクションを使わず、
 * 作ったデータは最後に消す。
 */
@DisplayName("管理用の単件割当の並行（A4-7 T3a / S5f・AC-18）")
class AdminPermissionGroupSingleAssignConcurrencyIT extends AbstractPermissionScopeIT {

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    @DisplayName("同じ利用者に別々のグループを並行に割り当てても、両方とも残る（使用者行のロックで直列化）")
    void 並行の割当() throws Exception {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        long[] ids = new long[4];
        tx.executeWithoutResult(s -> {
            ids[0] = team("a47t3a-conc-" + java.util.UUID.randomUUID().toString().substring(0, 8));
            ids[1] = admin(926_121_861L, ScopeType.TEAM, ids[0]);
            ids[2] = deputy(926_121_862L, ScopeType.TEAM, ids[0]);
        });
        Long ga = tx.execute(s -> group(ScopeType.TEAM, ids[0], "並行A", "DEPUTY_ADMIN", "MANAGE_SCHEDULES"));
        Long gb = tx.execute(s -> group(ScopeType.TEAM, ids[0], "並行B", "DEPUTY_ADMIN", "MANAGE_POSTS"));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Integer>> futures = new ArrayList<>();
            for (Long gid : List.of(ga, gb)) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return mockMvc.perform(patch("/api/v1/admin/permission-groups/" + gid + "/assign/" + ids[2])
                            .param("scopeType", "TEAM").param("scopeId", String.valueOf(ids[0]))
                            .with(as(ids[1]))).andReturn().getResponse().getStatus();
                }));
            }
            start.countDown();
            for (Future<Integer> f : futures) {
                assertThat(f.get(60, TimeUnit.SECONDS)).isEqualTo(200);
            }
            List<Long> assigned = tx.execute(s -> assignedGroupIds(ids[2]));
            assertThat(assigned).containsExactlyInAnyOrder(ga, gb);
        } finally {
            pool.shutdownNow();
            tx.executeWithoutResult(s -> cleanUp(ids[0], List.of(ids[1], ids[2])));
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
