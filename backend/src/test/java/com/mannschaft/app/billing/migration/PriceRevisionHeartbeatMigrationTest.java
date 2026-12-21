package com.mannschaft.app.billing.migration;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** 旧行のNULLを保持する加算DDLであることを固定する。 */
class PriceRevisionHeartbeatMigrationTest {
    @Test
    void addsNullableMicrosecondHeartbeatWithoutBackfillingOldWorkers() throws Exception {
        Path migration = Path.of("src/main/resources/db/migration/V305.20261221003355__add_price_revision_provision_heartbeat.sql");
        assertThat(migration).exists();
        String sql = Files.readString(migration).toLowerCase();
        assertThat(sql).contains("alter table billing_price_versions", "provision_heartbeat_at datetime(6) null");
        assertThat(sql).doesNotContain("update billing_price_versions", "not null", "default current_timestamp");
    }
}
