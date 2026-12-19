package com.mannschaft.app.cms.publication;

import com.mannschaft.app.auth.dto.RequestWithdrawalRequest;
import com.mannschaft.app.auth.service.UserService;
import com.mannschaft.app.cms.Visibility;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;

/**
 * CMP-261207-0834 並行実行（試練）。AC-11・29a〜29c・76②・86・87。
 *
 * <p>実 HTTP フィルタ経由の呼出しを CountDownLatch で同時に開始する（BlogScopeSettingsConcurrencyIT と同じ型）。
 * テストのトランザクションは持たない。通知の件数は AFTER_COMMIT の非同期送信を待ってから数える。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261207-0834 並行実行（試練）")
class BlogPublicationConcurrencyIT extends BlogPublicationItSupport {

    @Autowired
    private UserService userService;

    /** すべての作業を同時に始め、各結果（outcome 文字列か例外名）を返す。 */
    private List<String> race(List<Callable<String>> works) throws Exception {
        CountDownLatch ready = new CountDownLatch(works.size());
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(works.size());
        try {
            List<Future<String>> futures = new ArrayList<>();
            for (Callable<String> work : works) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    try {
                        return work.call();
                    } catch (Exception e) {
                        return "EX " + e.getClass().getSimpleName();
                    }
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            List<String> results = new ArrayList<>();
            for (Future<String> f : futures) {
                results.add(f.get(30, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    private void settleNotifications() throws InterruptedException {
        Thread.sleep(1500);
    }

    @Test
    @DisplayName("AC-11: 同じ記事・同じ掲載先への申請を 5 本並行で送ると 201 は 1 本、残りは 409 CMS_032（500 にしない）。PENDING は 1 行・管理者宛ての通知は 1 件ずつ")
    void ac11_申請の並行() throws Exception {
        long postId = personalPost(c.yamada);
        List<Callable<String>> works = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            works.add(() -> outcome(apply(c.yamada, postId, toTeam(c.soccer, "MEMBERS_ONLY"))));
        }
        List<String> results = race(works);
        assertThat(results).filteredOn("201"::equals).hasSize(1);
        assertThat(results).filteredOn("409 CMS_032"::equals).hasSize(4);
        assertThat(countRequests(postId, "PENDING")).isEqualTo(1);
        settleNotifications();
        assertThat(notificationCount(c.bucho, NOTIF_REQUESTED)).isEqualTo(1);
    }

    @Test
    @DisplayName("AC-29a: 同じ申請への承認を 2 本並行で送ると 200 は 1 本、もう 1 本は 409 CMS_009。写しは 1 行・承認通知は 1 件")
    void ac29a_承認の並行() throws Exception {
        long postId = personalPost(c.yamada);
        UUID id = pendingRequest(postId, c.yamada, c.soccer, null, Visibility.MEMBERS_ONLY);
        List<String> results = race(List.of(
                () -> outcome(approve(c.bucho, id, approveBody(1, "MEMBERS_ONLY"))),
                () -> outcome(approve(c.deputyA, id, approveBody(1, "MEMBERS_ONLY")))));
        assertThat(results).containsExactlyInAnyOrder("200", "409 CMS_009");
        assertThat(liveCopies(postId)).hasSize(1);
        settleNotifications();
        assertThat(notificationCount(c.yamada, NOTIF_APPROVED)).isEqualTo(1);
    }

    @Test
    @DisplayName("AC-29b: 承認と取消を並行で送ると一方だけが成功（取消が先なら承認は 409 CMS_009、承認が先なら取消は 409 CMS_008）。写しの有無と申請の状態が食い違わない")
    void ac29b_承認と取消() throws Exception {
        long postId = personalPost(c.yamada);
        UUID id = pendingRequest(postId, c.yamada, c.soccer, null, Visibility.MEMBERS_ONLY);
        List<String> results = race(List.of(
                () -> outcome(approve(c.bucho, id, approveBody(1, "MEMBERS_ONLY"))),
                () -> outcome(cancel(c.yamada, id))));
        String status = requestStatus(id);
        if ("APPROVED".equals(status)) {
            assertThat(results).containsExactly("200", "409 CMS_008");
            assertThat(liveCopies(postId)).hasSize(1);
        } else {
            assertThat(status).isEqualTo("CANCELLED");
            assertThat(results).containsExactly("409 CMS_009", "204");
            assertThat(liveCopies(postId)).isEmpty();
        }
    }

    @Test
    @DisplayName("AC-29c: 承認と却下を並行で送ると一方だけが成功し、通知は成功した遷移の 1 件だけ")
    void ac29c_承認と却下() throws Exception {
        long postId = personalPost(c.yamada);
        UUID id = pendingRequest(postId, c.yamada, c.soccer, null, Visibility.MEMBERS_ONLY);
        List<String> results = race(List.of(
                () -> outcome(approve(c.bucho, id, approveBody(1, "MEMBERS_ONLY"))),
                () -> outcome(reject(c.deputyA, id, rejectBody(1, "却下")))));
        assertThat(results).filteredOn("200"::equals).hasSize(1);
        assertThat(results).filteredOn(r -> r.startsWith("409")).hasSize(1);
        settleNotifications();
        long approved = notificationCount(c.yamada, NOTIF_APPROVED);
        long rejected = notificationCount(c.yamada, NOTIF_REJECTED);
        assertThat(approved + rejected).isEqualTo(1);
        assertThat(liveCopies(postId)).hasSize("APPROVED".equals(requestStatus(id)) ? 1 : 0);
    }

    @Test
    @DisplayName("AC-76②: 退会申請と承認を並行で実行すると、両方の終了後に山田さんの生存中の写しと PENDING の申請は 0 件")
    void ac76_2_退会と承認() throws Exception {
        long postId = personalPost(c.yamada);
        UUID id = pendingRequest(postId, c.yamada, c.soccer, null, Visibility.MEMBERS_ONLY);
        race(List.of(
                () -> outcome(approve(c.bucho, id, approveBody(1, "MEMBERS_ONLY"))),
                () -> {
                    inTx(() -> userService.requestWithdrawal(c.yamada, new RequestWithdrawalRequest(null)));
                    return "withdrawn";
                }));
        assertThat(liveCopies(postId)).isEmpty();
        assertThat(countRequests(postId, "PENDING")).isZero();
    }

    @Test
    @DisplayName("AC-76④: 退会申請と申請（承認不要 OFF・ON）を並行で実行すると、両方の終了後に山田さんの PENDING・生存中の写しは 0 件（申請が後なら 404 CMS_001 か、退会で 401/403。検分 P1）")
    void ac76_4_退会と申請() throws Exception {
        long postId = personalPost(c.yamada);
        race(List.of(
                () -> outcome(apply(c.yamada, postId, toTeam(c.soccer, "MEMBERS_ONLY"))),
                () -> {
                    inTx(() -> userService.requestWithdrawal(c.yamada, new RequestWithdrawalRequest(null)));
                    return "withdrawn";
                }));
        assertThat(countRequests(postId, "PENDING")).isZero();
        assertThat(liveCopies(postId)).isEmpty();
    }

    @Test
    @DisplayName("AC-76④: 承認不要 ON の掲載先への申請と退会申請を並行で実行しても、生存中の写しは残らない（検分 P1）")
    void ac76_4_退会と即掲載() throws Exception {
        setAutoApprove(c.soccer, null, true);
        long postId = personalPost(c.yamada);
        race(List.of(
                () -> outcome(apply(c.yamada, postId, toTeam(c.soccer, "MEMBERS_ONLY"))),
                () -> {
                    inTx(() -> userService.requestWithdrawal(c.yamada, new RequestWithdrawalRequest(null)));
                    return "withdrawn";
                }));
        assertThat(liveCopies(postId)).isEmpty();
        assertThat(countRequests(postId, "PENDING")).isZero();
    }

    @Test
    @DisplayName("AC-86: 掲載元の削除と申請を並行で実行すると、両方の終了後に PENDING・生存中の写し・固定行は残らない（申請が後なら 404 CMS_001）")
    void ac86_削除と申請() throws Exception {
        long postId = personalPost(c.yamada);
        List<String> results = race(List.of(
                () -> outcome(send(delete(MY_POSTS + "/{id}", postId), c.yamada, null)),
                () -> outcome(apply(c.yamada, postId, toTeam(c.soccer, "MEMBERS_ONLY")))));
        assertThat(results.get(1)).isIn("201", "404 CMS_001");
        assertThat(countRequests(postId, "PENDING")).isZero();
        assertThat(liveCopies(postId)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM blog_post_publication_request_media m "
                + "JOIN blog_post_publication_requests r ON r.id = m.publication_request_id "
                + "WHERE r.source_post_id = ?", Long.class, postId)).isZero();
        if ("201".equals(results.get(1))) {
            assertThat(countRequests(postId, "CANCELLED")).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("AC-87: 掲載元の削除と承認、削除と承認不要 ON の即掲載を並行で実行しても、生存中の写しは残らない")
    void ac87_削除と承認() throws Exception {
        long postId = personalPost(c.yamada);
        UUID id = pendingRequest(postId, c.yamada, c.soccer, null, Visibility.MEMBERS_ONLY);
        race(List.of(
                () -> outcome(send(delete(MY_POSTS + "/{id}", postId), c.yamada, null)),
                () -> outcome(approve(c.bucho, id, approveBody(1, "MEMBERS_ONLY")))));
        assertThat(liveCopies(postId)).isEmpty();
        assertThat(countRequests(postId, "PENDING")).isZero();

        setAutoApprove(c.soccer, null, true);
        long other = personalPost(c.yamada);
        race(List.of(
                () -> outcome(send(delete(MY_POSTS + "/{id}", other), c.yamada, null)),
                () -> outcome(apply(c.yamada, other, toTeam(c.soccer, "MEMBERS_ONLY")))));
        assertThat(liveCopies(other)).isEmpty();
    }
}
