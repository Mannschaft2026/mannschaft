package com.mannschaft.app.cms.publication;

import com.mannschaft.app.cms.PostStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261207-0834 連動の取り下げのうち、テストのトランザクションを持てないもの（試練）。AC-56e・57。
 *
 * <p>AC-56e: 牧場 native の self-review DELETE は呼出し側にトランザクションが無いときだけ通る。
 * AC-57: 削除を外側のトランザクションに包んでロールバックし、連動も一緒に巻き戻ることを確かめる。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261207-0834 掲載元の削除の連動（トランザクションなし・試練）")
class BlogPublicationCascadeNonTxIT extends BlogPublicationCascadeSupport {

    @Test
    @DisplayName("AC-56e・AC-56g: 牧場 native 経路の self-review DELETE で連動の取り下げが起きる")
    void ac56e_牧場nativeのDELETE() throws Exception {
        Stage s = stage(PostStatus.PENDING_SELF_REVIEW);
        assertThat(outcome(send(patch(MY_POSTS + "/{id}/self-review", s.postId()), c.yamada,
                Map.of("action", "DELETE")))).startsWith("20");
        assertCascaded(s);
    }

    @Test
    @DisplayName("AC-57: 連動は削除と同じトランザクション。削除がロールバックされれば写し・申請・固定行・お知らせの表示も元のまま")
    void ac57_ロールバック() throws Exception {
        Stage s = stage(PostStatus.PUBLISHED);
        assertThat(outcome(send(post("/api/v1/teams/{teamId}/announcements", c.soccer), c.bucho,
                Map.of("sourceType", "BLOG_POST", "sourceId", s.soccerCopy().copyId())))).isEqualTo("201");

        transactionTemplate.executeWithoutResult(status -> {
            try {
                assertThat(outcome(send(delete(MY_POSTS + "/{id}", s.postId()), c.yamada, null))).startsWith("20");
                // 連動が同じトランザクションで走ったことをロールバックの前に確かめる（走っていなければ巻き戻しの検証は無意味）
                assertThat(liveCopies(s.postId())).as("ロールバック前").isEmpty();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            status.setRollbackOnly();
        });

        assertUntouched(s);
        String list = send(get("/api/v1/teams/{teamId}/announcements", c.soccer), c.sato, null)
                .getResponse().getContentAsString();
        assertThat(list).contains("\"sourceId\":" + s.soccerCopy().copyId());
    }
}
