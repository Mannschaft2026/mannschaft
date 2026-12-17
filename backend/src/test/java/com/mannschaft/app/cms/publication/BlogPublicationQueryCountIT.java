package com.mannschaft.app.cms.publication;

import com.mannschaft.app.auth.dto.RequestWithdrawalRequest;
import com.mannschaft.app.auth.service.UserService;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.support.test.MembershipTestHelper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261207-0834 クエリ本数（試練）。AC-63・64a〜64d。
 *
 * <p>Hibernate の {@code StatementInspector}（{@link SqlIntentCounter}・application-test.yml で常時登録）が捕捉した
 * SQL を、対象の表・種類に絞って数える（画像ごとの INSERT や R2 の複製は数えない）。件数を変えた 2 回で同じ本数になることを
 * 確かめる。通知の宛先解決（AC-64d）は commit 後の非同期スレッドで走るため、スレッドを限らない捕捉で数える。</p>
 */
@Isolated
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261207-0834 クエリ本数（試練）")
class BlogPublicationQueryCountIT extends BlogPublicationMediaSupport {

    @Autowired
    private UserService userService;

    private static Predicate<String> selectOn(String table) {
        return sql -> {
            String s = sql.toLowerCase();
            return s.startsWith("select") && s.contains(table);
        };
    }

    private long count(List<String> sqls, Predicate<String> filter) {
        return sqls.stream().filter(filter).count();
    }

    /** n 枚の画像を固定した PENDING を作る（固定は申請 API で作る）。 */
    private UUID pendingWithImages(int n) throws Exception {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < n; i++) {
            body.append(img(uploadPersonal(c.yamada))).append('\n');
        }
        long postId = createPersonal(c.yamada, body.toString(), null);
        return applyToSoccer(postId);
    }

    private List<String> approveCaptured(UUID id) throws Exception {
        try (var capture = SqlIntentCounter.captureCurrentThread()) {
            assertThat(outcome(approve(c.bucho, id, approveBody(1, "MEMBERS_ONLY")))).isEqualTo("200");
            return new ArrayList<>(capture.capturedSqls());
        }
    }

    @Test
    @DisplayName("AC-64a・AC-64b・AC-64c: 承認の画像複製で blog_media_uploads の SELECT・複製元 ACL の SELECT・掲載先の容量の契約取得とロックの回数は、画像 1 枚と 20 枚で同じ")
    void ac64abc_画像の枚数に比例しない() throws Exception {
        List<String> one = approveCaptured(pendingWithImages(1));
        List<String> twenty = approveCaptured(pendingWithImages(20));
        assertThat(count(twenty, selectOn("blog_media_uploads"))).as("AC-64a 台帳の SELECT")
                .isEqualTo(count(one, selectOn("blog_media_uploads")));
        assertThat(count(twenty, selectOn("storage_acls"))).as("AC-64b ACL の SELECT")
                .isEqualTo(count(one, selectOn("storage_acls")));
        assertThat(count(twenty, selectOn("storage_subscriptions"))).as("AC-64c 契約の取得とロック")
                .isEqualTo(count(one, selectOn("storage_subscriptions")));
        assertThat(count(one, selectOn("blog_media_uploads"))).as("承認が画像を読んでいること").isPositive();
    }

    @Test
    @DisplayName("AC-64d: 通知の宛先の解決は掲載先ごとに 1 回で、宛先が 2 人でも 10 人でもロールの SELECT 回数が同じ")
    void ac64d_宛先の人数に比例しない() throws Exception {
        long few = rolesSelectsForApply(c.soccer);
        inTx(() -> {
            for (int i = 0; i < 8; i++) {
                Long extra = newDeputyOf(c.soccer, i);
                MembershipTestHelper.grantTeamDeputyPermission(em, extra, c.soccer, MANAGE_CONTENT);
            }
            em.flush();
        });
        long many = rolesSelectsForApply(c.soccer);
        assertThat(many).isEqualTo(few);
    }

    private Long newDeputyOf(long teamId, int i) {
        Long id = saveUser(c.key, "q-deputy-" + i, "副", "部長" + i);
        em.flush();
        teamRole(id, "DEPUTY_ADMIN", teamId);
        return id;
    }

    private long rolesSelectsForApply(long teamId) throws Exception {
        long postId = personalPost(c.yamada);
        SqlIntentCounter.reset();
        assertThat(outcome(apply(c.yamada, postId, toTeam(teamId, "MEMBERS_ONLY")))).isEqualTo("201");
        Thread.sleep(1500);
        return count(SqlIntentCounter.capturedSqls(), selectOn("user_roles"));
    }

    @Test
    @DisplayName("AC-63: 退会申請の連動の取り下げは写しの件数に比例しない（作者の個人記事が 1 件でも 50 件でも、掲載申請・写しに関わる SQL の本数が同じ）")
    void ac63_連動は一括() {
        long one = cascadeSqlCount(1);
        setUpCast();
        long fifty = cascadeSqlCount(50);
        assertThat(fifty).isEqualTo(one);
    }

    private long cascadeSqlCount(int posts) {
        List<Long> sources = new ArrayList<>();
        for (int i = 0; i < posts; i++) {
            long postId = personalPost(c.yamada);
            publishedTeamCopy(postId, Visibility.MEMBERS_ONLY);
            sources.add(postId);
        }
        long counted;
        try (var capture = SqlIntentCounter.captureCurrentThread()) {
            inTx(() -> userService.requestWithdrawal(c.yamada, new RequestWithdrawalRequest(null)));
            counted = count(capture.capturedSqls(), sql -> sql.toLowerCase().contains("blog_post_publication_request")
                    || sql.toLowerCase().contains("source_post_id"));
        }
        // 連動が実際に走ったことを前提にする（走らずに 0 本どうしで一致しても意味がない）
        for (long source : sources) {
            assertThat(liveCopies(source)).as("連動で写しが取り下げられている").isEmpty();
        }
        assertThat(counted).isPositive();
        return counted;
    }
}
