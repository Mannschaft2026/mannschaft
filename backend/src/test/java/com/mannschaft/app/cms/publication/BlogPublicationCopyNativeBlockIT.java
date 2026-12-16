package com.mannschaft.app.cms.publication;

import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.Visibility;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

/**
 * CMP-261207-0834 牧場の native 経路での写しの書込封鎖（試練・AC-45）。
 *
 * <p>{@code BlogRanchNativeOperationFacade} は呼出し側にトランザクションが無いときだけ native 経路を通るため、
 * このクラスはテストのトランザクションを持たない（作った行はクラス固有の key で他と衝突しない）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261207-0834 牧場 native 経路の写しの書込封鎖（試練）")
class BlogPublicationCopyNativeBlockIT extends BlogPublicationItSupport {

    private static final String POSTS = "/api/v1/blog/posts";

    @Test
    @DisplayName("AC-45: native の changeStatus（PATCH publish）は写しに 409 CMS_008 で写しは不変")
    void ac45_changeStatus() throws Exception {
        Copy copy = publishedTeamCopy(personalPost(c.yamada), Visibility.MEMBERS_ONLY);
        Map<String, Object> before = postRow(copy.copyId());
        for (String status : List.of("ARCHIVED", "DRAFT", "PUBLISHED")) {
            assertThat(outcome(send(patch(POSTS + "/{id}/publish", copy.copyId()), c.bucho,
                    Map.of("status", status)))).as(status).isEqualTo("409 CMS_008");
        }
        assertThat(postRow(copy.copyId())).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-45: native の selfReview（個人経路の self-review）は写しを変えない（作者の山田さんが送っても成功しない。応答は既存の門か CMS_008）")
    void ac45_selfReview() throws Exception {
        Copy copy = copyOf(personalPost(c.yamada), c.yamada, c.soccer, null, Visibility.MEMBERS_ONLY,
                PostStatus.PENDING_SELF_REVIEW, LocalDateTime.now().minusHours(1));
        Map<String, Object> before = postRow(copy.copyId());
        for (String action : List.of("PUBLISH", "DRAFT", "DELETE")) {
            String got = outcome(send(patch(MY_POSTS + "/{id}/self-review", copy.copyId()), c.yamada,
                    Map.of("action", action)));
            assertThat(got).as(action).isIn("409 CMS_008", "403 COMMON_002", "404 CMS_001");
        }
        assertThat(postRow(copy.copyId())).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-45: native の bulk PUBLISH は写しを含むと 409 CMS_008 で全体ロールバック")
    void ac45_bulk() throws Exception {
        Copy copy = copyOf(personalPost(c.yamada), c.yamada, c.soccer, null, Visibility.MEMBERS_ONLY,
                PostStatus.DRAFT, null);
        long normal = scopePost(c.soccer, null, c.bucho, PostStatus.DRAFT, Visibility.MEMBERS_ONLY, null);
        Map<String, Object> normalBefore = postRow(normal);
        Map<String, Object> copyBefore = postRow(copy.copyId());
        assertThat(outcome(send(patch(POSTS + "/bulk"), c.bucho,
                Map.of("action", "PUBLISH", "ids", List.of(normal, copy.copyId()))))).isEqualTo("409 CMS_008");
        assertThat(postRow(normal)).isEqualTo(normalBefore);
        assertThat(postRow(copy.copyId())).isEqualTo(copyBefore);
    }
}
