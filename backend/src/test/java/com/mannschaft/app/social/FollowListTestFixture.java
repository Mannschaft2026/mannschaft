package com.mannschaft.app.social;

import com.mannschaft.app.social.entity.FollowEntity;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicLong;

/** フォロー一覧契約の関係行。認証主体は共通の ACTIVE 利用者 fixture を使う。 */
final class FollowListTestFixture {
    private static final AtomicLong USER_IDS = new AtomicLong(947_114_100L);

    private FollowListTestFixture() { }

    static Long activeUser(EntityManager em) {
        Long id = USER_IDS.incrementAndGet();
        MembershipTestHelper.insertActiveUser(em, id);
        return id;
    }

    static FollowEntity relation(EntityManager em, FollowerType fromType, Long from,
                                 FollowerType toType, Long to, LocalDateTime at) {
        FollowEntity relation = FollowEntity.builder().followerType(fromType).followerId(from)
                .followedType(toType).followedId(to).build();
        em.persist(relation);
        // @PrePersist の現在時刻を、同一秒・途中追加の順序を検証する固定入力へ置き換える。
        ReflectionTestUtils.setField(relation, "createdAt", at);
        return relation;
    }
}
