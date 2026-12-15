package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.BillingPriceBandVersionEntity;
import com.mannschaft.app.billing.BillingProductKind;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.billing.api.dto.ActiveContract;
import com.mannschaft.app.billing.api.dto.EntitlementSummaryResponse;
import com.mannschaft.app.billing.tax.BillingTaxMasterSnapshot;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import javax.sql.DataSource;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 開発・検証用 seed {@code backend/scripts/seed/dev-plan-price-bands.sql} を実 DB（Testcontainers の
 * MySQL・Flyway 適用済みスキーマ）へ流し、プラン変更の変更先候補（{@code changeablePlanKeys}）が
 * 空でなくなることを固定する。
 *
 * <p><b>症状</b>: {@code billing_price_band_versions} に PLAN の行が無く、契約の
 * {@code price_band_version_id} も NULL のため、契約投影の {@code changeablePlanKeys} が常に空になり
 * プラン変更 UI に変更先が1つも出なかった（販売マスタの整備欠落）。本 seed は開発・検証環境に限り
 * 仮の価格帯を入れる。本番の価格は本番構築の際に価格改定 API で決める。</p>
 *
 * <p>seed の SQL は {@code seed-e2e-data.js} が実行するものと同じファイルをそのまま読む（二重管理しない）。
 * 後始末は seed の固定 ID と、本テストが作った契約だけを消す。</p>
 */
@DisplayName("開発用 seed: PLAN 仮価格帯の投入で変更先候補が出る")
class DevPlanPriceBandSeedIT extends AbstractMySqlIntegrationTest {

    /** gradle test の作業ディレクトリは backend/。 */
    static final Path SEED_SQL = Paths.get("scripts/seed/dev-plan-price-bands.sql");

    private static final String ID_PREFIX = "01938000-0213-7000-8000-";
    private static final AtomicLong SCOPE_ID_SEQ = new AtomicLong(990_213_000L + (System.nanoTime() % 100_000L));

    @Autowired private DataSource dataSource;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private BillingEntitlementQueryService entitlementQueryService;
    @Autowired private BillingCurrentBandResolver bandResolver;
    @Autowired private Clock clock;

    private final List<String> createdContractIds = new ArrayList<>();
    private final List<String> foreignVersionIds = new ArrayList<>();
    private String insertedTaxCodeId;
    private final List<String> insertedPlanKeys = new ArrayList<>();

    @BeforeEach
    void requireEmptyPlanCatalog() {
        // 他の試験の残骸があると seed の「既存 revision があれば入れない」分岐に入り、検証の意味が変わる。
        // 黙って通さず前提崩れとして落とす。
        Integer existing = jdbc.queryForObject(
                "SELECT COUNT(*) FROM billing_price_versions WHERE product_kind = 'PLAN'"
                        + " AND product_key IN ('BASIC','FULL') AND deleted_at IS NULL",
                Integer.class);
        assertThat(existing).as("前提: BASIC/FULL の PLAN revision が無い DB で検証する").isZero();

        // 本テストの DB は ddl-auto=create のため Flyway の税マスタ seed（JP_STANDARD_10）が無い。
        // 実 DB（Flyway 適用済み）と同じ税マスタ行を補う。実 DB での投入は DevPlanPriceBandSeedFlywayIT が固定する。
        Integer taxCodes = jdbc.queryForObject(
                "SELECT COUNT(*) FROM billing_tax_codes WHERE code = 'JP_STANDARD_10'", Integer.class);
        if (taxCodes == 0) {
            insertedTaxCodeId = java.util.UUID.randomUUID().toString();
            jdbc.update("INSERT INTO billing_tax_codes (id, code, display_name, rate_basis_points, stripe_tax_code,"
                    + " valid_from, enabled, created_at, updated_at) VALUES (UUID_TO_BIN(?), 'JP_STANDARD_10',"
                    + " '標準税率10%', 1000, 'txcd_99999999', '1970-01-01 00:00:00', TRUE, NOW(6), NOW(6))",
                    insertedTaxCodeId);
        }
        // 同じく Flyway の plans seed（FREE/BASIC/FULL・enabled）も無いので、無いものだけ補う。
        for (String[] plan : new String[][] {{"FREE", "1"}, {"BASIC", "2"}, {"FULL", "3"}}) {
            Integer exists = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM plans WHERE plan_key = ?", Integer.class, plan[0]);
            if (exists == 0) {
                String lower = plan[0].toLowerCase();
                jdbc.update("INSERT INTO plans (plan_key, display_name_key, description_key, sort_order, enabled,"
                        + " created_at, updated_at) VALUES (?, ?, ?, ?, TRUE, NOW(6), NOW(6))",
                        plan[0], "billing.plans." + lower + ".name", "billing.plans." + lower + ".description",
                        Integer.parseInt(plan[1]));
                insertedPlanKeys.add(plan[0]);
            }
        }
    }

    @AfterEach
    void cleanUp() {
        for (String id : createdContractIds) {
            jdbc.update("DELETE FROM billing_contracts WHERE id = UUID_TO_BIN(?)", id);
        }
        jdbc.update("DELETE FROM billing_price_band_versions WHERE HEX(id) LIKE ?", hexPrefix() + "%");
        jdbc.update("DELETE FROM billing_price_versions WHERE HEX(id) LIKE ?", hexPrefix() + "%");
        for (String id : foreignVersionIds) {
            jdbc.update("DELETE FROM billing_price_versions WHERE id = UUID_TO_BIN(?)", id);
        }
        for (String planKey : insertedPlanKeys) {
            jdbc.update("DELETE FROM plans WHERE plan_key = ?", planKey);
        }
        if (insertedTaxCodeId != null) {
            jdbc.update("DELETE FROM billing_tax_codes WHERE id = UUID_TO_BIN(?)", insertedTaxCodeId);
        }
    }

    @Test
    @DisplayName("症状の再現: seed 未適用では BASIC 契約の changeablePlanKeys が空")
    void withoutSeed_changeablePlanKeysIsEmpty() {
        long userScopeId = nextScopeId();
        insertBasicContract(EntitlementScopeKind.USER, userScopeId);

        assertThat(activePlan(EntitlementScopeKind.USER, userScopeId).getChangeablePlanKeys()).isEmpty();
    }

    @Test
    @DisplayName("seed 適用後: price_band_version_id が NULL の BASIC 契約で USER/TEAM/ORG とも FULL が変更先に出る")
    void withSeed_changeablePlanKeysContainsFull_forEveryScope() {
        applySeed();

        for (EntitlementScopeKind scope : EntitlementScopeKind.values()) {
            long scopeId = nextScopeId();
            insertBasicContract(scope, scopeId);

            ActiveContract plan = activePlan(scope, scopeId);
            assertThat(plan.getChangeablePlanKeys()).as("scope=%s", scope).containsExactly("FULL");
        }
    }

    @Test
    @DisplayName("seed の band は BASIC/FULL × USER/TEAM/ORG の全人数帯で解決でき、常に BASIC < FULL・Stripe Price ref あり")
    void withSeed_bandsCoverEveryMemberCountAndKeepUpgradeOrder() {
        applySeed();
        Instant now = clock.instant();

        for (EntitlementScopeKind scope : EntitlementScopeKind.values()) {
            int[] counts = scope == EntitlementScopeKind.USER
                    ? new int[] {1}
                    : new int[] {0, 1, 20, 21, 50, 51, 100, 101, 1_000};
            for (int count : counts) {
                Optional<BillingPriceBandVersionEntity> basic =
                        bandResolver.resolveCurrentBand(BillingProductKind.PLAN, "BASIC", scope, count, now);
                Optional<BillingPriceBandVersionEntity> full =
                        bandResolver.resolveCurrentBand(BillingProductKind.PLAN, "FULL", scope, count, now);
                assertThat(basic).as("BASIC scope=%s count=%d", scope, count).isPresent();
                assertThat(full).as("FULL scope=%s count=%d", scope, count).isPresent();
                assertThat(full.get().getAmountIncludingTax())
                        .as("上位変更が成り立つ scope=%s count=%d", scope, count)
                        .isGreaterThan(basic.get().getAmountIncludingTax());
                for (BillingPriceBandVersionEntity band : List.of(basic.get(), full.get())) {
                    assertThat(band.getStripePriceRef()).startsWith("price_devseed_tentative_");
                    assertThat(band.getAmountExcludingTax() + band.getTaxAmount())
                            .isEqualTo(band.getAmountIncludingTax());
                    // BillingTaxDerivationService と同じ式（INCLUSIVE・floor）で導出されていること。
                    long expectedExcluding = band.getAmountIncludingTax() * 10_000L
                            / (10_000L + band.getTaxRateBasisPoints());
                    assertThat(band.getAmountExcludingTax()).isEqualTo(expectedExcluding);
                    // Provision / reconcile が読む新形式 snapshot（stripeTaxCode キーあり）であること。
                    assertThat(BillingTaxMasterSnapshot.isLegacyFormat(band.getTaxMasterSnapshot())).isFalse();
                }
            }
        }
    }

    @Test
    @DisplayName("seed は仮の価格であることが識別でき、再実行しても重複しない（6 revision / 18 band）")
    void seedIsTentativeAndIdempotent() {
        applySeed();
        applySeed();

        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM billing_price_versions WHERE product_kind = 'PLAN'"
                        + " AND catalog_revision = 'DEV-SEED-TENTATIVE'", Integer.class)).isEqualTo(6);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM billing_price_band_versions WHERE product_kind = 'PLAN'"
                        + " AND stripe_price_ref LIKE 'price\\_devseed\\_tentative\\_%'", Integer.class))
                .isEqualTo(18);
    }

    @Test
    @DisplayName("既に revision がある商品・スコープには seed を入れない（運営者の価格を上書きしない）")
    void seedSkipsProductScopeThatAlreadyHasRevision() {
        String operatorVersionId = "01938000-0213-7000-8000-00000000ff01";
        foreignVersionIds.add(operatorVersionId);
        jdbc.update("INSERT INTO billing_price_versions (id, product_kind, product_key, scope_kind,"
                + " catalog_revision, revision_no, status, provision_attempts, effective_from, lock_version,"
                + " creation_source, created_at, updated_at) VALUES (UUID_TO_BIN(?), 'PLAN', 'BASIC', 'USER',"
                + " 'operator-draft', 1, 'DRAFT', 0, '2025-06-01 00:00:00', 0, 'SYSTEM_BACKFILL', NOW(6), NOW(6))",
                operatorVersionId);

        applySeed();

        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM billing_price_versions WHERE product_kind = 'PLAN'"
                        + " AND product_key = 'BASIC' AND scope_kind = 'USER'", Integer.class))
                .as("BASIC×USER は既存の1件のまま").isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM billing_price_band_versions WHERE product_kind = 'PLAN'"
                        + " AND product_key = 'BASIC' AND scope_kind = 'USER'", Integer.class))
                .as("既存 revision の配下へ seed の band を差し込まない").isZero();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM billing_price_versions WHERE catalog_revision = 'DEV-SEED-TENTATIVE'",
                Integer.class)).as("他の5組には入る").isEqualTo(5);
    }

    private void applySeed() {
        ResourceDatabasePopulator populator = new ResourceDatabasePopulator(
                new FileSystemResource(SEED_SQL.toFile()));
        populator.setSqlScriptEncoding("UTF-8");
        populator.execute(dataSource);
    }

    private void insertBasicContract(EntitlementScopeKind scope, long scopeId) {
        String id = java.util.UUID.randomUUID().toString();
        jdbc.update("INSERT INTO billing_contracts (id, scope_kind, scope_id, contract_kind, plan_key, status,"
                + " price_jpy_snapshot, contracted_at, version, created_at, updated_at) VALUES (UUID_TO_BIN(?), ?, ?,"
                + " 'PLAN', 'BASIC', 'ACTIVE', 500, NOW(6), 0, NOW(6), NOW(6))", id, scope.name(), scopeId);
        createdContractIds.add(id);
    }

    private ActiveContract activePlan(EntitlementScopeKind scope, long scopeId) {
        EntitlementSummaryResponse summary = entitlementQueryService.getSummary(scopeId, scope, scopeId);
        assertThat(summary.getActivePlan()).as("scope=%s の BASIC 契約が投影に出る", scope).isNotNull();
        return summary.getActivePlan();
    }

    private static long nextScopeId() {
        return SCOPE_ID_SEQ.incrementAndGet();
    }

    private static String hexPrefix() {
        return ID_PREFIX.replace("-", "").toUpperCase();
    }
}
