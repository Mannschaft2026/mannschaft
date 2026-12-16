package com.mannschaft.app.cms.publication;

import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.service.BlogPostSystemSummaryReplacer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

/**
 * CMP-261207-0834 掲載元の削除による連動の取り下げ（試練）。AC-56a〜56d・56f・56g。
 *
 * <p>経路ごとに別のテストで固定する。牧場 native の DELETE（56e）とロールバック（57）は、
 * トランザクションを持たない {@code BlogPublicationCascadeNonTxIT}。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261207-0834 掲載元の削除の連動（試練）")
class BlogPublicationCascadeIT extends BlogPublicationCascadeSupport {

    @Autowired
    private BlogPostSystemSummaryReplacer replacer;

    @Test
    @DisplayName("AC-56a・AC-56g: DELETE /users/me/blog/posts/{id} で連動の取り下げが起きる")
    void ac56a_個人経路のDELETE() throws Exception {
        Stage s = stage(PostStatus.PUBLISHED);
        assertThat(outcome(send(delete(MY_POSTS + "/{id}", s.postId()), c.yamada, null))).startsWith("20");
        assertCascaded(s);
    }

    @Test
    @DisplayName("AC-56b・AC-56g: DELETE /blog/posts/{id} で連動の取り下げが起きる")
    void ac56b_汎用経路のDELETE() throws Exception {
        Stage s = stage(PostStatus.PUBLISHED);
        assertThat(outcome(send(delete("/api/v1/blog/posts/{id}", s.postId()), c.yamada, null))).startsWith("20");
        assertCascaded(s);
    }

    @Test
    @DisplayName("AC-56c・AC-56g: bulk の DELETE で連動の取り下げが起きる")
    void ac56c_bulkのDELETE() throws Exception {
        Stage s = stage(PostStatus.PUBLISHED);
        assertThat(outcome(send(patch("/api/v1/blog/posts/bulk"), c.yamada,
                Map.of("action", "DELETE", "ids", List.of(s.postId()))))).isEqualTo("200");
        assertCascaded(s);
    }

    @Test
    @DisplayName("AC-56d・AC-56g: self-review の DELETE で連動の取り下げが起きる")
    void ac56d_selfReviewのDELETE() throws Exception {
        Stage s = stage(PostStatus.PENDING_SELF_REVIEW);
        assertThat(outcome(send(patch(MY_POSTS + "/{id}/self-review", s.postId()), c.yamada,
                Map.of("action", "DELETE")))).startsWith("20");
        assertCascaded(s);
    }

    @Test
    @DisplayName("AC-56f・AC-56g: BlogPostSystemSummaryReplacer の差し替え（同じ slug の既存記事の論理削除）で連動の取り下げが起きる")
    void ac56f_システム要約の差し替え() {
        Stage s = stage(PostStatus.PUBLISHED);
        String slug = String.valueOf(postRow(s.postId()).get("slug"));
        replacer.replacePrivateUserPost(c.yamada, slug, "差し替え", "差し替えの本文", null,
                LocalDateTime.now().minusMinutes(1));
        assertCascaded(s);
    }
}
