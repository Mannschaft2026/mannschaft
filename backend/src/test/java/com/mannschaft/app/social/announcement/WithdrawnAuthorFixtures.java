package com.mannschaft.app.social.announcement;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PostType;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import jakarta.persistence.EntityManager;

import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261218-1643 試練の共通フィクスチャ: 作者の状態（有効・凍結・退会受付中・パージ済み・ID 0）と、
 * 応答 JSON の「キー欠落」と「明示 null」を区別した検査。
 *
 * <p>退会者の作り方は CMP-261218-1621 の IT（PersonalBlogFollowersOnlyIT・OrgAnnouncementDelegatedPreviewIT 等）に倣う:
 * 受付中 = {@code users.deleted_at} を設定、パージ済み = users 行を削除（孤児 ID）、ID 0 はそのまま 0。凍結は退会ではない。</p>
 */
final class WithdrawnAuthorFixtures {

    /** 作者の状態。{@link #isWithdrawn()} が真なら API 応答で作者 ID を null にする。 */
    enum AuthorState {
        ACTIVE(false), FROZEN(false), PENDING(true), PURGED(true), ZERO(true);

        private final boolean withdrawn;

        AuthorState(boolean withdrawn) {
            this.withdrawn = withdrawn;
        }

        boolean isWithdrawn() {
            return withdrawn;
        }
    }

    private WithdrawnAuthorFixtures() {
    }

    /** 有効な利用者を作る（flush 済み）。 */
    static Long saveUser(EntityManager em, String name) {
        UserEntity entity = UserEntity.builder().email(name + "@wd1643.example.com")
                .lastName("試練").firstName("退会").displayName(name).isSearchable(false)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(entity);
        em.flush();
        return entity.getId();
    }

    /**
     * 指定状態の作者 ID を返す。PURGED は users 行を削除するので、所属・ロールなど users を参照する行を持たない
     * 利用者にだけ使う。
     */
    static Long author(EntityManager em, AuthorState state) {
        if (state == AuthorState.ZERO) {
            return 0L;
        }
        Long id = saveUser(em, "wd1643-" + state.name().toLowerCase() + "-" + UUID.randomUUID().toString().substring(0, 8));
        apply(em, id, state);
        return id;
    }

    /** 既存の利用者を指定状態にする（ZERO は扱わない）。 */
    static void apply(EntityManager em, Long id, AuthorState state) {
        em.flush();
        String sql = switch (state) {
            case ACTIVE -> null;
            case FROZEN -> "UPDATE users SET status = 'FROZEN' WHERE id = :id";
            case PENDING -> "UPDATE users SET deleted_at = NOW() WHERE id = :id";
            case PURGED -> "DELETE FROM users WHERE id = :id";
            case ZERO -> throw new IllegalArgumentException("ZERO は利用者行を持たない");
        };
        if (sql != null) {
            em.createNativeQuery(sql).setParameter("id", id).executeUpdate();
        }
        em.flush();
        em.clear();
    }

    /** 退会受付の取消（deleted_at を戻す）。 */
    static void cancelWithdrawal(EntityManager em, Long id) {
        em.flush();
        em.createNativeQuery("UPDATE users SET deleted_at = NULL WHERE id = :id").setParameter("id", id)
                .executeUpdate();
        em.flush();
        em.clear();
    }

    /** 公開済みのブログ記事（チームか組織）を作る。 */
    static BlogPostEntity blog(EntityManager em, Long teamId, Long orgId, Long writer, Visibility visibility) {
        BlogPostEntity post = BlogPostEntity.builder().teamId(teamId).organizationId(orgId).authorId(writer)
                .title("退会者試練の記事").slug("wd1643-" + UUID.randomUUID()).body("退会者試練の本文")
                .visibility(visibility).status(PostStatus.PUBLISHED).postType(PostType.BLOG)
                .publishedAt(LocalDateTime.now().minusDays(1)).build();
        em.persist(post);
        em.flush();
        return post;
    }

    /** 告知 1 件を作る（元は公開済みのブログ記事。記事の可視性は告知に合わせる）。 */
    static AnnouncementFeedEntity feed(EntityManager em, AnnouncementScopeType scope, Long scopeId, Long authorId,
                                       String visibility, Long blogWriter) {
        Visibility blogVisibility = switch (visibility) {
            case AnnouncementVisibility.PUBLIC -> Visibility.PUBLIC;
            case AnnouncementVisibility.SUPPORTERS_AND_ABOVE -> Visibility.SUPPORTERS_AND_ABOVE;
            default -> Visibility.MEMBERS_AND_ABOVE;
        };
        BlogPostEntity post = scope == AnnouncementScopeType.TEAM
                ? blog(em, scopeId, null, blogWriter, blogVisibility)
                : blog(em, null, scopeId, blogWriter, blogVisibility);
        AnnouncementFeedEntity feed = AnnouncementFeedEntity.builder().scopeType(scope).scopeId(scopeId)
                .sourceType(AnnouncementSourceType.BLOG_POST).sourceId(post.getId()).authorId(authorId)
                .titleCache("退会者試練の告知").excerptCache("退会者試練の要約").visibility(visibility).build();
        em.persist(feed);
        em.flush();
        return feed;
    }

    /**
     * 応答項目の {@code field} を検査する。退会者なら<b>キーがあり値が明示 null</b>、そうでなければ期待 ID。
     * キー欠落は契約違反として失敗させる（required・nullable の契約。AC-8）。
     */
    static void assertUserId(JsonNode item, String field, Long expectedId, boolean withdrawn, String label) {
        assertThat(item.has(field)).as("%s: %s のキーが応答に存在する（欠落させない）。応答=%s", label, field, item)
                .isTrue();
        if (withdrawn) {
            assertThat(item.get(field).isNull()).as("%s: 退会者の %s は明示 null。実際=%s", label, field, item.get(field))
                    .isTrue();
        } else {
            assertThat(item.get(field).isNull()).as("%s: 有効な作者の %s は保持する", label, field).isFalse();
            assertThat(item.get(field).asLong()).as("%s: %s", label, field).isEqualTo(expectedId);
        }
    }
}
