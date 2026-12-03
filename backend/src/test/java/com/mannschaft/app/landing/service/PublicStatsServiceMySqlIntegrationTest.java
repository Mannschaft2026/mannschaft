package com.mannschaft.app.landing.service;

import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.cache.interceptor.SimpleKey;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@Transactional(readOnly = true)
class PublicStatsServiceMySqlIntegrationTest extends AbstractMySqlIntegrationTest {

    @PersistenceContext
    private EntityManager entityManager;

    @Autowired
    private PublicStatsService publicStatsService;

    @Autowired
    private CacheManager cacheManager;

    @Test
    void matchesEstablishedCountsOnTheMigratedMySqlSchema() {
        var cache = cacheManager.getCache("public-stats");
        assertThat(cache).isNotNull();
        cache.evict(SimpleKey.EMPTY);
        try {
            var expected = (Object[]) entityManager.createNativeQuery("""
                    SELECT
                        (SELECT COUNT(*) FROM users WHERE status = 'ACTIVE' AND deleted_at IS NULL) AS total_users,
                        (SELECT COUNT(*) FROM teams WHERE deleted_at IS NULL) AS total_teams,
                        (SELECT COUNT(*) FROM organizations WHERE deleted_at IS NULL) AS total_organizations
                    """).getSingleResult();

            var actual = publicStatsService.getPublicStats();

            assertThat(actual.getTotalUsers()).isEqualTo(((Number) expected[0]).longValue());
            assertThat(actual.getTotalTeams()).isEqualTo(((Number) expected[1]).longValue());
            assertThat(actual.getTotalOrganizations()).isEqualTo(((Number) expected[2]).longValue());
            assertThat(actual.getCountryBreakdown()).isNull();
            assertThat(publicStatsService.getPublicStats()).isSameAs(actual);
        } finally {
            cache.evict(SimpleKey.EMPTY);
        }
    }
}
