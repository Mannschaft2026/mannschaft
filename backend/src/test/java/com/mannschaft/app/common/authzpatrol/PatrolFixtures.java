package com.mannschaft.app.common.authzpatrol;

import jakarta.persistence.EntityManager;

/** 巡回の試験データを入れる SQL（実コンテキストの巡回 {@code AuthzMatrixPatrolBase} と、後始末・状態比較の対照試験が共有する）。 */
final class PatrolFixtures {

    private PatrolFixtures() {
    }

    /** 非公開（MEMBERS_AND_ABOVE）のチーム。公開範囲による素通しを巡回の違反に混ぜない。 */
    static void insertTeam(EntityManager em, long id, String name, String slug) {
        em.createNativeQuery("INSERT INTO teams (id, name, visibility, supporter_enabled, version, member_count, slug, "
                        + "created_at, updated_at) VALUES (:id, :name, 'MEMBERS_AND_ABOVE', 1, 0, 0, :slug, NOW(), NOW())")
                .setParameter("id", id).setParameter("name", name).setParameter("slug", slug).executeUpdate();
    }

    /** 非公開（PRIVATE）の組織。 */
    static void insertOrg(EntityManager em, long id, String name, String slug) {
        em.createNativeQuery("INSERT INTO organizations (id, name, org_type, visibility, hierarchy_visibility, "
                        + "supporter_enabled, version, slug, created_at, updated_at) "
                        + "VALUES (:id, :name, 'OTHER', 'PRIVATE', 'NONE', 1, 0, :slug, NOW(), NOW())")
                .setParameter("id", id).setParameter("name", name).setParameter("slug", slug).executeUpdate();
    }
}
