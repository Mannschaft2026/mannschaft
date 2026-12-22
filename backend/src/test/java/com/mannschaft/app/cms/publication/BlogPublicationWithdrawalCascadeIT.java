package com.mannschaft.app.cms.publication;

import com.mannschaft.app.auth.entity.UserEmailConverter;
import com.mannschaft.app.auth.dto.RequestWithdrawalRequest;
import com.mannschaft.app.auth.event.WithdrawalRequestedEvent;
import com.mannschaft.app.auth.service.UserService;
import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.service.BlogPublicationRequestTxService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.cms.entity.BlogPostPublicationRequestMediaEntity;
import com.mannschaft.app.gdpr.event.AccountPurgedEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * CMP-261207-0834 退会との連動（試練）。AC-58a〜58d・76①③。
 *
 * <p>【裁Q9=(a)】退会申請（{@link WithdrawalRequestedEvent}）と同じトランザクションの同期リスナーで、
 * 山田さんの全個人記事の写しを取り下げ・PENDING を取り消し・固定行を消す。退会の確定（{@link AccountPurgedEvent}）
 * で申請行の applicant_id を NULL にする。退会申請の連動はロールバックを確かめるため、このクラスは
 * テストのトランザクションを持たない。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261207-0834 退会との連動（試練）")
class BlogPublicationWithdrawalCascadeIT extends BlogPublicationItSupport {

    @Autowired
    private UserService userService;

    @Autowired
    private ApplicationEventPublisher events;

    @Autowired
    private BlogPublicationRequestTxService txService;

    /** 山田さんの 2 記事に写し・PENDING・固定行を置く。 */
    private record World(long post1, long post2, Copy copy1, Copy copy2, UUID pending) {
    }

    private World world() {
        long post1 = personalPost(c.yamada);
        long post2 = personalPost(c.yamada);
        Copy copy1 = publishedTeamCopy(post1, Visibility.MEMBERS_ONLY);
        Copy copy2 = copyOf(post2, c.yamada, null, c.association, Visibility.MEMBERS_ONLY,
                com.mannschaft.app.cms.PostStatus.PUBLISHED, java.time.LocalDateTime.now().minusHours(1));
        UUID pending = pendingRequest(post2, c.yamada, c.soccer, null, Visibility.MEMBERS_ONLY);
        inTx(() -> {
            em.persist(BlogPostPublicationRequestMediaEntity.builder().publicationRequestId(pending)
                    .s3Key("blog/PERSONAL/" + c.yamada + "/wdr-" + UUID.randomUUID() + ".png").build());
            em.flush();
        });
        return new World(post1, post2, copy1, copy2, pending);
    }

    private void requestWithdrawal() {
        inTx(() -> userService.requestWithdrawal(c.yamada, new RequestWithdrawalRequest(null)));
    }

    private String email(long userId) {
        String ciphertext = jdbc.queryForObject("SELECT email_ciphertext FROM users WHERE id = ?", String.class, userId);
        return new UserEmailConverter().convertToEntityAttribute(ciphertext);
    }

    private static void await(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(100);
        }
        assertThat(condition.getAsBoolean()).as(what).isTrue();
    }

    private void assertWithdrawn(World w) {
        assertThat(liveCopies(w.post1())).isEmpty();
        assertThat(liveCopies(w.post2())).isEmpty();
        assertThat(requestStatus(w.copy1().requestId())).isEqualTo("WITHDRAWN");
        assertThat(requestStatus(w.copy2().requestId())).isEqualTo("WITHDRAWN");
        assertThat(requestStatus(w.pending())).isEqualTo("CANCELLED");
        assertThat(pinCount(w.pending())).isZero();
    }

    @Test
    @DisplayName("AC-58a: 退会申請と同じトランザクションで、全個人記事の写しを取り下げ・PENDING を取り消し・固定行を消す")
    void ac58a_退会申請の連動() {
        World w = world();
        requestWithdrawal();
        assertWithdrawn(w);
    }

    @Test
    @DisplayName("AC-58a: 退会申請がロールバックされれば何も変わらない")
    void ac58a_ロールバック() {
        World w = world();
        String before1 = worldOf(w.post1());
        String before2 = worldOf(w.post2());
        transactionTemplate.executeWithoutResult(status -> {
            userService.requestWithdrawal(c.yamada, new RequestWithdrawalRequest(null));
            assertThat(liveCopies(w.post1())).as("ロールバック前に連動が走っている").isEmpty();
            status.setRollbackOnly();
        });
        assertThat(worldOf(w.post1())).isEqualTo(before1);
        assertThat(worldOf(w.post2())).isEqualTo(before2);
    }

    @Test
    @DisplayName("AC-58b: 退会を取り消しても写しと申請は戻らない")
    void ac58b_退会の取消() {
        World w = world();
        requestWithdrawal();
        inTx(() -> userService.cancelWithdrawal(c.yamada));
        assertWithdrawn(w);
    }

    @Test
    @DisplayName("AC-58c: 退会の確定（AccountPurgedEvent）で山田さんの全申請行の applicant_id が NULL になり、ほかの列は変わらない")
    void ac58c_強匿名化() throws Exception {
        World w = world();
        Map<String, Object> before = requestRow(w.pending());
        inTx(() -> events.publishEvent(new AccountPurgedEvent(c.yamada, "hash-" + c.key)));
        await(() -> requestRow(w.pending()).get("applicant_id") == null, "applicant_id が NULL になる");
        for (UUID id : new UUID[]{w.copy1().requestId(), w.copy2().requestId(), w.pending()}) {
            assertThat(requestRow(id).get("applicant_id")).isNull();
        }
        Map<String, Object> after = requestRow(w.pending());
        before.remove("applicant_id");
        after.remove("applicant_id");
        before.remove("updated_at");
        after.remove("updated_at");
        assertThat(after).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-58d: 退会の連動と強匿名化は、同じイベントを 2 回処理しても状態・通知が変わらない（冪等）")
    void ac58d_冪等() throws Exception {
        World w = world();
        String mail = email(c.yamada);
        inTx(() -> events.publishEvent(new WithdrawalRequestedEvent(c.yamada, mail)));
        assertWithdrawn(w);
        String once1 = worldOf(w.post1());
        String once2 = worldOf(w.post2());
        long notifications = jdbc.queryForObject("SELECT COUNT(*) FROM notifications", Long.class);
        inTx(() -> events.publishEvent(new WithdrawalRequestedEvent(c.yamada, mail)));
        assertThat(worldOf(w.post1())).isEqualTo(once1);
        assertThat(worldOf(w.post2())).isEqualTo(once2);

        inTx(() -> events.publishEvent(new AccountPurgedEvent(c.yamada, "hash-" + c.key)));
        await(() -> requestRow(w.pending()).get("applicant_id") == null, "1 回目の強匿名化");
        String purged = worldOf(w.post2());
        inTx(() -> events.publishEvent(new AccountPurgedEvent(c.yamada, "hash-" + c.key)));
        Thread.sleep(500);
        assertThat(worldOf(w.post2())).isEqualTo(purged);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notifications", Long.class)).isEqualTo(notifications);
    }

    @Test
    @DisplayName("AC-76①: 退会申請の連動が済んだ申請（CANCELLED）を承認すると 409 CMS_008")
    void ac76_1_連動後の承認() throws Exception {
        World w = world();
        requestWithdrawal();
        assertThat(outcome(approve(c.bucho, w.pending(), approveBody(1, "MEMBERS_ONLY")))).isIn(
                "409 CMS_008", "409 CMS_009");
        assertThat(outcome(approve(c.bucho, w.pending(), approveBody(requestVersion(w.pending()), "MEMBERS_ONLY"))))
                .isEqualTo("409 CMS_008");
        assertThat(liveCopies(w.post2())).isEmpty();
    }

    @Test
    @DisplayName("AC-76③: 強匿名化後の申請は applicant_id=NULL で、承認・却下は 409 CMS_008")
    void ac76_3_強匿名化後の審査() throws Exception {
        World w = world();
        requestWithdrawal();
        inTx(() -> events.publishEvent(new AccountPurgedEvent(c.yamada, "hash-" + c.key)));
        await(() -> requestRow(w.pending()).get("applicant_id") == null, "applicant_id が NULL になる");
        int version = requestVersion(w.pending());
        assertThat(outcome(approve(c.bucho, w.pending(), approveBody(version, "MEMBERS_ONLY"))))
                .isEqualTo("409 CMS_008");
        assertThat(outcome(reject(c.bucho, w.pending(), rejectBody(version, "理由")))).isEqualTo("409 CMS_008");
    }

    @Test
    @DisplayName("AC-58e: 取引の外の確認を済ませた申請が、退会申請のコミットの後に取引へ入っても 404 CMS_001 になり、PENDING も写しも作らない（承認不要 OFF・ON の両方。検分 P1）")
    void ac58e_退会の後に取引へ入った申請() {
        long pendingPost = personalPost(c.yamada);
        long autoPost = personalPost(c.yamada);
        requestWithdrawal();

        assertThatThrownBy(() -> txService.apply(pendingPost, c.yamada, c.soccer, null, Visibility.MEMBERS_ONLY,
                null))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(CmsErrorCode.POST_NOT_FOUND));
        assertThat(countRequests(pendingPost, "PENDING")).isZero();

        setAutoApprove(c.soccer, null, true);
        assertThatThrownBy(() -> txService.apply(autoPost, c.yamada, c.soccer, null, Visibility.MEMBERS_ONLY,
                null))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(CmsErrorCode.POST_NOT_FOUND));
        assertThat(countRequests(autoPost, "APPROVED")).isZero();
        assertThat(liveCopies(autoPost)).isEmpty();
    }

    @Test
    @DisplayName("AC-58f: 作者が自分で取り下げた申請（reviewer_id=作者）も、退会の確定で applicant_id・reviewer_id の両方が NULL になり、本人を特定できない（検分 P2）")
    void ac58f_自分で取り下げた申請の強匿名化() throws Exception {
        long postId = personalPost(c.yamada);
        Copy copy = publishedTeamCopy(postId, Visibility.MEMBERS_ONLY);
        assertThat(outcome(withdraw(c.yamada, copy.copyId()))).isEqualTo("204");
        assertThat(((Number) requestRow(copy.requestId()).get("reviewer_id")).longValue()).isEqualTo(c.yamada);

        inTx(() -> events.publishEvent(new AccountPurgedEvent(c.yamada, "hash-" + c.key)));
        await(() -> requestRow(copy.requestId()).get("applicant_id") == null, "applicant_id が NULL になる");
        await(() -> requestRow(copy.requestId()).get("reviewer_id") == null, "reviewer_id が NULL になる");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM blog_post_publication_requests "
                + "WHERE applicant_id = ? OR reviewer_id = ?", Long.class, c.yamada, c.yamada)).isZero();
    }

    @Test
    @DisplayName("AC-58g: 審査者（承認・却下した部長）の退会の確定で、その者が審査した申請行の reviewer_id が NULL になり、申請者・状態は変わらない（検分 P2）")
    void ac58g_審査者の強匿名化() throws Exception {
        UUID approved = pendingRequest(personalPost(c.yamada), c.yamada, c.soccer, null, Visibility.MEMBERS_ONLY);
        assertThat(outcome(approve(c.bucho, approved, approveBody(1, "MEMBERS_ONLY")))).isEqualTo("200");
        UUID rejected = pendingRequest(personalPost(c.yamada), c.yamada, c.soccer, null, Visibility.MEMBERS_ONLY);
        assertThat(outcome(reject(c.bucho, rejected, rejectBody(1, "理由")))).isEqualTo("200");

        inTx(() -> events.publishEvent(new AccountPurgedEvent(c.bucho, "hash-bucho-" + c.key)));
        await(() -> requestRow(approved).get("reviewer_id") == null, "承認した行の reviewer_id が NULL になる");
        await(() -> requestRow(rejected).get("reviewer_id") == null, "却下した行の reviewer_id が NULL になる");
        assertThat(((Number) requestRow(approved).get("applicant_id")).longValue()).isEqualTo(c.yamada);
        assertThat(requestStatus(approved)).isEqualTo("APPROVED");
        assertThat(requestStatus(rejected)).isEqualTo("REJECTED");
    }
}
