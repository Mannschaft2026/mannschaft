package com.mannschaft.app.support.test;

import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.transaction.annotation.Transactional;

import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link MembershipTestHelper#insertMembership} の番人（CMP-261226-2306）の回帰ピン。
 *
 * <p>本番の一意索引 {@code uq_memberships_history (user_id, scope_type, scope_id, joined_at)}（V60.004）は
 * 統合テストのスキーマに無いため、ヘルパーが同じ 4 列の 2 行目を例外で止める。ここでは止めるべき形と、
 * 止めてはならない形（再加入・別の人・別のスコープ・user_id が NULL の行）を固定する。</p>
 *
 * <p>joined_at はヘルパーが {@code NOW()} で埋める（秒精度）。秒の境目をまたぐと「同じ joined_at」の前提が崩れ、
 * 止めるべき形が偶然通ったり、止めてはならない形の確認が空振りしたりするので、セッションの時刻
 * （MySQL の {@code SET timestamp}）を固定して {@code NOW()} を揃える。終わったら既定へ戻す。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@Transactional
class MembershipTestHelperDuplicateJoinedAtIT extends AbstractMySqlIntegrationTest {

    /** 固定する NOW()。2026-12-01 00:00:00（セッションのタイムゾーンによらず UNIX 秒で与える）。 */
    private static final long FIXED_EPOCH_SECOND = 1_796_083_200L;

    @PersistenceContext
    private EntityManager em;

    private long userId;
    private long scopeId;

    @BeforeEach
    void freezeNow() {
        // 共有 DB の他テストの行と重ならないよう、大きな乱数の ID を使う
        userId = ThreadLocalRandom.current().nextLong(30_000_000_000L, 40_000_000_000L);
        scopeId = ThreadLocalRandom.current().nextLong(30_000_000_000L, 40_000_000_000L);
        em.createNativeQuery("SET timestamp = " + FIXED_EPOCH_SECOND).executeUpdate();
    }

    @AfterEach
    void restoreNow() {
        // 接続はプールへ戻るので、固定した時刻を必ず既定へ戻す
        em.createNativeQuery("SET timestamp = DEFAULT").executeUpdate();
    }

    @Test
    @DisplayName("同じ user・scope・joined_at の 2 行目は IllegalStateException で止まり、何が重なったかを示す")
    void 同じ人と同じスコープと同じjoined_atの2行目は止まる() {
        MembershipTestHelper.insertMembership(em, userId, ScopeType.TEAM, scopeId, RoleKind.MEMBER);

        assertThatThrownBy(() -> MembershipTestHelper.insertMembership(
                em, userId, ScopeType.TEAM, scopeId, RoleKind.SUPPORTER))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("uq_memberships_history")
                .hasMessageContaining("userId=" + userId)
                .hasMessageContaining("scopeType=TEAM")
                .hasMessageContaining("scopeId=" + scopeId);
    }

    @Test
    @DisplayName("先の在籍の joined_at を過去へずらせば、同じ user・scope の 2 行目（再加入）を作れる")
    void joined_atが違えば再加入の2行目を作れる() {
        MembershipTestHelper.insertMembership(em, userId, ScopeType.TEAM, scopeId, RoleKind.MEMBER);
        em.createNativeQuery("UPDATE memberships SET joined_at = NOW() - INTERVAL 2 DAY, "
                        + "left_at = NOW() - INTERVAL 1 DAY WHERE user_id = :uid AND scope_type = 'TEAM' "
                        + "AND scope_id = :sid")
                .setParameter("uid", userId).setParameter("sid", scopeId).executeUpdate();

        assertThatCode(() -> MembershipTestHelper.insertMembership(
                em, userId, ScopeType.TEAM, scopeId, RoleKind.MEMBER))
                .doesNotThrowAnyException();
        assertThat(countRows("user_id = " + userId + " AND scope_type = 'TEAM' AND scope_id = " + scopeId))
                .isEqualTo(2L);
    }

    @Test
    @DisplayName("同じ joined_at でも、user・scope_type・scope_id のどれかが違えば作れる")
    void 人かスコープが違えば同じjoined_atでも作れる() {
        MembershipTestHelper.insertMembership(em, userId, ScopeType.TEAM, scopeId, RoleKind.MEMBER);

        assertThatCode(() -> {
            MembershipTestHelper.insertMembership(em, userId + 1, ScopeType.TEAM, scopeId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, userId, ScopeType.TEAM, scopeId + 1, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, userId, ScopeType.ORGANIZATION, scopeId, RoleKind.MEMBER);
        }).doesNotThrowAnyException();
        // 4 行とも同じ joined_at（固定した NOW()）であることを確かめ、確認が空振りしていないことを示す
        assertThat(countRows("((user_id IN (" + userId + ", " + (userId + 1) + ") AND scope_id = " + scopeId + ") "
                + "OR (user_id = " + userId + " AND scope_id = " + (scopeId + 1) + ")) "
                + "AND joined_at = FROM_UNIXTIME(" + FIXED_EPOCH_SECOND + ")"))
                .isEqualTo(4L);
    }

    @Test
    @DisplayName("user_id が NULL の行は照合しない（本番の一意索引も NULL 同士を重複とみなさない）")
    void user_idがNULLの行は照合しない() {
        MembershipTestHelper.insertMembership(em, null, ScopeType.TEAM, scopeId, RoleKind.SUPPORTER);

        assertThatCode(() -> MembershipTestHelper.insertMembership(
                em, null, ScopeType.TEAM, scopeId, RoleKind.SUPPORTER))
                .doesNotThrowAnyException();
        assertThat(countRows("user_id IS NULL AND scope_type = 'TEAM' AND scope_id = " + scopeId
                + " AND joined_at = FROM_UNIXTIME(" + FIXED_EPOCH_SECOND + ")"))
                .isEqualTo(2L);
    }

    private long countRows(String where) {
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM memberships WHERE " + where)
                .getSingleResult()).longValue();
    }
}
