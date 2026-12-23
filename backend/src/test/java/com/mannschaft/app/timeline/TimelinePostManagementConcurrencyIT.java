package com.mannschaft.app.timeline;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.timeline.dto.PostResponse;
import com.mannschaft.app.timeline.dto.UpdatePostRequest;
import com.mannschaft.app.timeline.entity.TimelinePostEntity;
import com.mannschaft.app.timeline.repository.TimelinePostRepository;
import com.mannschaft.app.timeline.service.ReachableTimelinePost;
import com.mannschaft.app.timeline.service.TimelinePostAccessGuard;
import com.mannschaft.app.timeline.service.TimelinePostAccessGuard.ManagementOperation;
import com.mannschaft.app.timeline.service.TimelinePostService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * CMP-261216-0924 検分（Codex 3回目・性能と整合性）の指摘: 到達判定（トランザクションの外）で取得した投稿を Service へ渡す形で、
 * 判定から書き込みまでの間に他者の書き込みが入ったときの整合性を固定する。
 *
 * <ul>
 *   <li>並行編集: A・B が同じ投稿を取得し、A の編集がコミットされた後の B の編集は 409（{@code COMMON_003}）。
 *       編集履歴は A の 1 行だけ（「初稿」が二重に入らず A 稿が消えない）、本文は A 稿、編集回数は 1。</li>
 *   <li>到達判定の後に投稿が HIDDEN になったら、編集は書かれず 403（{@code TIMELINE_002}。在籍する本人が HIDDEN を編集したときと同じ）。</li>
 *   <li>到達判定の後に論理削除されたら、不在と同じ 404（{@code TIMELINE_001}）。</li>
 *   <li>編集・ピン留めの応答の {@code updatedAt}・編集回数は、書いた後の DB の値と一致する。</li>
 * </ul>
 *
 * <p>本番と同じく Controller の位置（トランザクションの外）で到達判定を呼び、Service の書き込みは各自コミットする。
 * そのためテスト側はトランザクションを持たず、投入と後始末を自分で行う。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("timeline 投稿の管理操作の並行整合性（CMP-261216-0924）")
class TimelinePostManagementConcurrencyIT extends AbstractMySqlIntegrationTest {

    private static final Long ADMIN = 94_621L;
    private static final Long TEAM = 72_621L;
    private static final LocalDateTime OLD = LocalDateTime.of(2020, 1, 1, 0, 0);

    @Autowired private TimelinePostAccessGuard guard;
    @Autowired private TimelinePostService service;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private TimelinePostRepository postRepository;
    @PersistenceContext private EntityManager em;

    private Long postId;
    private LocalDateTime seededUpdatedAt;

    @BeforeEach
    void seed() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            MembershipTestHelper.insertActiveUser(em, ADMIN);
            MembershipTestHelper.insertMembership(em, ADMIN, ScopeType.TEAM, TEAM, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, ADMIN, "ADMIN", TEAM, null);
            TimelinePostEntity post = TimelinePostEntity.builder()
                    .scopeType(PostScopeType.TEAM).scopeId(TEAM).userId(ADMIN)
                    .postedAsType(PostedAsType.USER).content("初稿").status(PostStatus.PUBLISHED).build();
            em.persist(post);
            em.flush();
            postId = post.getId();
        });
        // 応答の updatedAt が「書いた後の値」かを見分けられるよう、更新日時を過去にしておく
        jdbc.update("UPDATE timeline_posts SET updated_at = ? WHERE id = ?", OLD, postId);
        seededUpdatedAt = updatedAt();
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM timeline_post_edits WHERE timeline_post_id IN (SELECT id FROM timeline_posts WHERE user_id = ?)",
                ADMIN);
        jdbc.update("DELETE FROM timeline_posts WHERE user_id = ?", ADMIN);
        jdbc.update("DELETE FROM user_roles WHERE user_id = ?", ADMIN);
        jdbc.update("DELETE FROM memberships WHERE user_id = ?", ADMIN);
        jdbc.update("DELETE FROM users WHERE id = ?", ADMIN);
    }

    @Test
    @DisplayName("並行編集: 先にコミットした A の後の B は 409 COMMON_003。履歴は A の 1 行だけ、本文は A 稿、編集回数は 1")
    void concurrentEdit_laterWriterConflicts() {
        ReachableTimelinePost readByA = guard.requireReachableForManagement(postId, ADMIN, ManagementOperation.EDIT);
        ReachableTimelinePost readByB = guard.requireReachableForManagement(postId, ADMIN, ManagementOperation.EDIT);

        PostResponse byA = service.updatePost(readByA, new UpdatePostRequest("A稿"), ADMIN);
        Throwable thrown = catchThrowable(() -> service.updatePost(readByB, new UpdatePostRequest("B稿"), ADMIN));

        assertThat(thrown).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) thrown).getErrorCode()).isEqualTo(CommonErrorCode.COMMON_003);
        Map<String, Object> row = row();
        assertThat(row.get("content")).isEqualTo("A稿");
        assertThat(((Number) row.get("edit_count")).intValue()).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT content_before FROM timeline_post_edits WHERE timeline_post_id = ? ORDER BY id",
                String.class, postId)).containsExactly("初稿");
        assertThat(byA.getStats().editCount().intValue()).isEqualTo(1);
    }

    @Test
    @DisplayName("到達判定の後に HIDDEN になった投稿の編集は書かれず 403 TIMELINE_002（履歴も増えない）")
    void hiddenAfterReach_editIsNotWritten() {
        ReachableTimelinePost reached = guard.requireReachableForManagement(postId, ADMIN, ManagementOperation.EDIT);
        jdbc.update("UPDATE timeline_posts SET status = 'HIDDEN' WHERE id = ?", postId);

        Throwable thrown = catchThrowable(() -> service.updatePost(reached, new UpdatePostRequest("隠れた後の編集"), ADMIN));

        assertThat(thrown).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) thrown).getErrorCode()).isEqualTo(TimelineErrorCode.NOT_POST_OWNER);
        Map<String, Object> row = row();
        assertThat(row.get("content")).isEqualTo("初稿");
        assertThat(((Number) row.get("edit_count")).intValue()).isZero();
        assertThat(editRows()).isZero();
    }

    @Test
    @DisplayName("到達判定の後に論理削除された投稿の編集は、不在と同じ 404 TIMELINE_001（履歴も増えない）")
    void deletedAfterReach_editIs404() {
        ReachableTimelinePost reached = guard.requireReachableForManagement(postId, ADMIN, ManagementOperation.EDIT);
        jdbc.update("UPDATE timeline_posts SET deleted_at = UTC_TIMESTAMP(), status = 'DELETED' WHERE id = ?", postId);

        Throwable thrown = catchThrowable(() -> service.updatePost(reached, new UpdatePostRequest("消えた後の編集"), ADMIN));

        assertThat(thrown).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) thrown).getErrorCode()).isEqualTo(TimelineErrorCode.POST_NOT_FOUND);
        assertThat(editRows()).isZero();
    }

    @Test
    @DisplayName("編集の応答の updatedAt・編集回数は、書いた後の DB の値と一致する")
    void editResponse_matchesDatabase() {
        ReachableTimelinePost reached = guard.requireReachableForManagement(postId, ADMIN, ManagementOperation.EDIT);

        PostResponse response = service.updatePost(reached, new UpdatePostRequest("編集後"), ADMIN);

        Map<String, Object> row = row();
        assertThat(response.getAudit().updatedAt()).isNotEqualTo(seededUpdatedAt).isEqualTo(updatedAt());
        assertThat(response.getStats().editCount().intValue()).isEqualTo(((Number) row.get("edit_count")).intValue());
        assertThat(response.getContent().content()).isEqualTo(row.get("content"));
    }

    @Test
    @DisplayName("ピン留めの応答の updatedAt は、書いた後の DB の値と一致する")
    void pinResponse_matchesDatabase() {
        ReachableTimelinePost reached = guard.requireReachableForManagement(postId, ADMIN, ManagementOperation.PIN);

        PostResponse response = service.togglePin(reached, true, ADMIN);

        assertThat(response.getAudit().updatedAt()).isNotEqualTo(seededUpdatedAt).isEqualTo(updatedAt());
        assertThat(response.getContent().isPinned()).isTrue();
    }

    private Map<String, Object> row() {
        return jdbc.queryForMap("SELECT content, edit_count, status FROM timeline_posts WHERE id = ?", postId);
    }

    /**
     * API が返すのと同じ経路（JPA。格納は UTC 壁時計で、{@code hibernate.jdbc.time_zone} によりアプリの壁時計へ戻る）で読んだ
     * 更新日時。JdbcTemplate で直接読むと格納の UTC 壁時計のままなので、応答と比べる値には使えない。
     */
    private LocalDateTime updatedAt() {
        return postRepository.findById(postId).orElseThrow().getUpdatedAt();
    }

    private long editRows() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM timeline_post_edits WHERE timeline_post_id = ?", Long.class, postId);
    }
}
