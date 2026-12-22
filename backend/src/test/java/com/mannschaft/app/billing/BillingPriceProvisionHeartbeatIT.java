package com.mannschaft.app.billing;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import com.mannschaft.app.common.paging.PageRequests;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** NULL旧版・DB精度境界・同世代競合を実MySQLのコミットで検証する。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class BillingPriceProvisionHeartbeatIT extends AbstractMySqlIntegrationTest {
    private static final Instant NOW = Instant.parse("2026-12-21T00:00:00Z");
    private static final Instant CUTOFF = NOW.minusSeconds(540);
    @Autowired private BillingPriceVersionRepository versions;
    @Autowired private BillingPriceBandVersionRepository bands;
    @Autowired private AuditLogService audit;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;

    @Test
    void nullLegacyCandidateRequiresEveryProvisioningBandStrictlyBeforeBoundary() {
        UUID id = fixture(null);
        try {
            setBandUpdatedAt(id, CUTOFF.minusNanos(1000));
            assertThat(candidateIds()).contains(id);
            setBandUpdatedAt(id, CUTOFF);
            assertThat(candidateIds()).doesNotContain(id);
            jdbc.update("UPDATE billing_price_versions SET provision_heartbeat_at = ? WHERE id = UNHEX(REPLACE(?, '-', ''))",
                    java.time.LocalDateTime.ofInstant(CUTOFF.minusNanos(1000), ZoneOffset.UTC), id.toString());
            // 新方式の進捗判定は親heartbeatを使うため、bandの更新時刻に引きずられない。
            setBandUpdatedAt(id, NOW);
            assertThat(candidateIds()).contains(id);
            jdbc.update("UPDATE billing_price_versions SET provision_heartbeat_at = ? WHERE id = UNHEX(REPLACE(?, '-', ''))",
                    java.time.LocalDateTime.ofInstant(CUTOFF, ZoneOffset.UTC), id.toString());
            assertThat(candidateIds()).doesNotContain(id);
        } finally {
            cleanup(id);
        }
    }

    @Test
    void heartbeatKeepsGenerationAndConcurrentClaimFencesOldCompletionAndRenewal() throws Exception {
        UUID id = fixture(CUTOFF.minusSeconds(1));
        var pool = Executors.newFixedThreadPool(2);
        try {
            long initialVersion = versions.findById(id).orElseThrow().getLockVersion();
            var writer = new BillingPriceReconcileStateWriter(versions, bands, audit,
                    Clock.fixed(NOW, ZoneOffset.UTC));
            var first = pool.submit(() -> tryClaim(writer, id, initialVersion));
            var second = pool.submit(() -> tryClaim(writer, id, initialVersion));
            List<Long> claims = List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS));
            assertThat(claims.stream().filter(version -> version >= 0).toList())
                    .containsExactly(initialVersion + 1);
            long claimedVersion = initialVersion + 1;
            var heartbeats = new BillingPriceProvisionHeartbeatService(versions, Clock.fixed(NOW.plusSeconds(1), ZoneOffset.UTC));
            assertThat((Boolean) tx().execute(status -> heartbeats.renew(id, initialVersion))).isFalse();
            assertThat((Boolean) tx().execute(status -> heartbeats.renew(id, claimedVersion))).isTrue();
            assertThat(versions.findById(id).orElseThrow().getLockVersion()).isEqualTo(claimedVersion);
            assertThatThrownBy(() -> tx().execute(status -> writer.complete(id, initialVersion, List.of(), null)))
                    .isInstanceOf(BusinessException.class);
            UUID bandId = bands.findByPriceVersionIdAndDeletedAtIsNullOrderByBandNoAsc(id).get(0).getId();
            var response = tx().execute(status -> writer.complete(id, claimedVersion,
                    List.of(new BillingPriceReconcileStateWriter.ReconcileOutcome(bandId, "price_existing", null)), null));
            assertThat(response.getStatus()).isEqualTo(BillingPriceVersionStatus.READY);
            assertThat(response.getLockVersion()).isEqualTo(claimedVersion + 1);
            assertThat((Boolean) tx().execute(status -> heartbeats.renew(id, claimedVersion))).isFalse();
        } finally {
            pool.shutdownNow();
            cleanup(id);
        }
    }

    private long tryClaim(BillingPriceReconcileStateWriter writer, UUID id, long expected) {
        try {
            return tx().execute(status -> writer.begin(id, expected, CUTOFF).lockVersion());
        } catch (BusinessException conflict) {
            assertThat(conflict.getErrorCode()).isEqualTo(PriceRevisionErrorCode.LOCK_VERSION_CONFLICT);
            return -1;
        }
    }

    private List<UUID> candidateIds() {
        return versions.findStaleProvisioningCandidates(CUTOFF, PageRequests.of(0, 1000, 1000)).stream()
                .map(BillingPriceVersionEntity::getId).toList();
    }

    private UUID fixture(Instant heartbeat) {
        return tx().execute(status -> {
            String key = "HB" + UUID.randomUUID().toString().replace("-", "");
            var revision = versions.saveAndFlush(BillingPriceVersionEntity.builder()
                    .productKind(BillingProductKind.PLAN).productKey(key).scopeKind(EntitlementScopeKind.TEAM)
                    .catalogRevision(key).revisionNo(1L).status(BillingPriceVersionStatus.PROVISIONING)
                    .provisionHeartbeatAt(heartbeat).effectiveFrom(NOW)
                    .creationSource(BillingPriceCreationSource.SYSTEM_BACKFILL).build());
            bands.saveAndFlush(BillingPriceBandVersionEntity.builder().priceVersionId(revision.getId())
                    .productKind(revision.getProductKind()).productKey(key).scopeKind(revision.getScopeKind())
                    .bandNo(1).minMembers(1).inputAmount(1000L).taxBehavior(BillingTaxBehavior.INCLUSIVE)
                    .taxCodeSnapshot("JP_TEST").taxMasterSnapshot("{}")
                    .amountExcludingTax(909L).taxAmount(91L).amountIncludingTax(1000L)
                    .taxRateBasisPoints(1000).taxNameSnapshot("消費税").includedInPrice(true)
                    .status(BillingPriceVersionStatus.PROVISIONING).effectiveFrom(NOW)
                    .creationSource(BillingPriceCreationSource.SYSTEM_BACKFILL).build());
            return revision.getId();
        });
    }

    private void setBandUpdatedAt(UUID id, Instant updatedAt) {
        jdbc.update("UPDATE billing_price_band_versions SET updated_at = ? WHERE price_version_id = UNHEX(REPLACE(?, '-', ''))",
                java.time.LocalDateTime.ofInstant(updatedAt, ZoneOffset.UTC), id.toString());
    }

    private void cleanup(UUID id) {
        tx().executeWithoutResult(status -> {
            bands.deleteAll(bands.findByPriceVersionIdAndDeletedAtIsNullOrderByBandNoAsc(id));
            versions.deleteById(id);
        });
    }

    private TransactionTemplate tx() {
        return new TransactionTemplate(transactionManager);
    }
}
