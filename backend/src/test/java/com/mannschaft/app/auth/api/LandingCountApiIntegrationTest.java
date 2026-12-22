package com.mannschaft.app.auth.api;

import com.mannschaft.app.organization.api.OrganizationCountApi;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.team.api.TeamCountApi;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ランディング向け件数公開窓口の実 MySQL 結合テスト。
 *
 * <p>各ドメインの既存 {@code @SQLRestriction("deleted_at IS NULL")} と、ユーザーの ACTIVE 条件が
 * Spring Data の実クエリに反映されることを検証する。チーム・組織の private / archived 行は論理削除ではないため、
 * 件数に含まれることも意図どおり確認する。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("ランディング件数API 結合テスト")
class LandingCountApiIntegrationTest extends AbstractMySqlIntegrationTest {

    @Autowired
    private ActiveUserCountApi activeUserCountApi;

    @Autowired
    private TeamCountApi teamCountApi;

    @Autowired
    private OrganizationCountApi organizationCountApi;

    @PersistenceContext
    private EntityManager entityManager;

    @Test
    @DisplayName("ACTIVEかつ未削除のユーザーと、未削除のチーム・組織だけを実DBから数える")
    void countsEntitiesWithTheirEstablishedFilteringSemantics() {
        long usersBefore = activeUserCountApi.countActiveUsers();
        long teamsBefore = teamCountApi.countTeams();
        long organizationsBefore = organizationCountApi.countOrganizations();

        String suffix = UUID.randomUUID().toString();
        insertUser("active-" + suffix + "@example.com", "ACTIVE", false);
        insertUser("frozen-" + suffix + "@example.com", "FROZEN", false);
        insertUser("deleted-active-" + suffix + "@example.com", "ACTIVE", true);

        insertTeam("public-" + suffix, "PUBLIC", false, false);
        insertTeam("members-only-" + suffix, "MEMBERS_AND_ABOVE", false, false);
        insertTeam("archived-" + suffix, "PUBLIC", true, false);
        insertTeam("deleted-" + suffix, "PUBLIC", false, true);

        insertOrganization("public-" + suffix, "PUBLIC", false, false);
        insertOrganization("private-" + suffix, "PRIVATE", false, false);
        insertOrganization("archived-" + suffix, "PUBLIC", true, false);
        insertOrganization("deleted-" + suffix, "PUBLIC", false, true);
        entityManager.flush();
        entityManager.clear();

        assertThat(activeUserCountApi.countActiveUsers()).isEqualTo(usersBefore + 1);
        assertThat(teamCountApi.countTeams()).isEqualTo(teamsBefore + 3);
        assertThat(organizationCountApi.countOrganizations()).isEqualTo(organizationsBefore + 3);
    }

    private void insertUser(String email, String status, boolean deleted) {
        var emailColumns = com.mannschaft.app.support.test.MembershipTestHelper.userEmailColumns(entityManager, email);
        entityManager.createNativeQuery("""
                        INSERT INTO users (
                            email_ciphertext, email_lookup, last_name, first_name, display_name, status,
                            is_searchable, handle_searchable, contact_approval_required,
                            online_visibility, dm_receive_from, encryption_key_version,
                            locale, timezone, reporting_restricted, follow_list_visibility,
                            care_notification_enabled, offline_only, deleted_at, created_at, updated_at)
                        VALUES (
                            :ciphertext, :lookup, '件数', '試験', '件数 試験', :status,
                            1, 1, 1,
                            'NOBODY', 'ANYONE', 1,
                            'ja', 'Asia/Tokyo', 0, 'PUBLIC',
                            1, 0, :deletedAt, NOW(), NOW())
                        """)
                .setParameter("ciphertext", emailColumns.ciphertext())
                .setParameter("lookup", emailColumns.lookup())
                .setParameter("status", status)
                .setParameter("deletedAt", deleted ? java.time.LocalDateTime.now() : null)
                .executeUpdate();
    }

    private void insertTeam(String name, String visibility, boolean archived, boolean deleted) {
        entityManager.createNativeQuery("""
                        INSERT INTO teams (
                            name, visibility, supporter_enabled, version, member_count, slug,
                            archived_at, deleted_at, created_at, updated_at)
                        VALUES (
                            :name, :visibility, 1, 0, 0, :slug,
                            :archivedAt, :deletedAt, NOW(), NOW())
                        """)
                .setParameter("name", name)
                .setParameter("visibility", visibility)
                .setParameter("slug", "ct-" + UUID.randomUUID().toString().substring(0, 8))
                .setParameter("archivedAt", archived ? java.time.LocalDateTime.now() : null)
                .setParameter("deletedAt", deleted ? java.time.LocalDateTime.now() : null)
                .executeUpdate();
    }

    private void insertOrganization(String name, String visibility, boolean archived, boolean deleted) {
        entityManager.createNativeQuery("""
                        INSERT INTO organizations (
                            name, org_type, visibility, hierarchy_visibility, supporter_enabled, version, slug,
                            archived_at, deleted_at, created_at, updated_at)
                        VALUES (
                            :name, 'OTHER', :visibility, 'NONE', 1, 0, :slug,
                            :archivedAt, :deletedAt, NOW(), NOW())
                        """)
                .setParameter("name", name)
                .setParameter("visibility", visibility)
                .setParameter("slug", "co-" + UUID.randomUUID().toString().substring(0, 8))
                .setParameter("archivedAt", archived ? java.time.LocalDateTime.now() : null)
                .setParameter("deletedAt", deleted ? java.time.LocalDateTime.now() : null)
                .executeUpdate();
    }
}
