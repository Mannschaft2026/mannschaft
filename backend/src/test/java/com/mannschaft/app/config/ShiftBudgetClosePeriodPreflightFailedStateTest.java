package com.mannschaft.app.config;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationInfoService;
import org.flywaydb.core.api.MigrationState;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.configuration.Configuration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CMP-260909-2152 Codex 検分 r13 P2: Flyway の FAILED（{@code isApplied()=true}）も事前検査の対象に含める。
 *
 * <p>旧仕訳の異常で CLI の取り込みが失敗した（履歴に FAILED が残る）後、データを直さずにアプリを起動すると、
 * 是正前は FAILED が「適用済み」扱いで検査対象から外れ、異常行 ID を報告しないまま {@code repair()} が履歴を変えていた。
 * 異常が残る間は事前検査で起動を止め、{@code repair()}・{@code migrate()} を呼ばない（履歴不変）。</p>
 *
 * <p>実 DB での再現は {@code ClosePeriodMigrationTest#試練146f_取り込み失敗のFAILEDは事前検査で止める}（CI）。</p>
 */
@DisplayName("CMP-260909-2152 r13 P2 事前検査は Flyway の FAILED も再適用対象として検査し、異常があれば repair しない")
class ShiftBudgetClosePeriodPreflightFailedStateTest {

    private static final long ANOMALY_JOURNAL_ID = 901L;

    private Flyway flyway;
    private final List<String> executed = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        flyway = mock(Flyway.class);
        MigrationInfoService info = mock(MigrationInfoService.class);
        when(flyway.info()).thenReturn(info);
        MigrationInfo[] migrations = {
                migration("287.20261119175103", "create shift budget close periods", MigrationState.SUCCESS),
                migration("287.20261119175109", "backfill work date of shift budget consumptions", MigrationState.SUCCESS),
                migration("287.20261119175110", "import legacy monthly close into shift budget close periods",
                        MigrationState.FAILED),
                migration("287.20261119175111", "modify shift budget consumptions work date not null",
                        MigrationState.PENDING)
        };
        when(info.all()).thenReturn(migrations);
        Configuration configuration = mock(Configuration.class);
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        when(flyway.getConfiguration()).thenReturn(configuration);
        when(configuration.getDataSource()).thenReturn(dataSource);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            executed.add(sql);
            if (sql.contains("information_schema")) {
                // 表・列はすべて存在する（α の作成済み・旧仕訳表あり）
                return rows(1L);
            }
            if (sql.contains("LAST_DAY")) {
                return rows(ANOMALY_JOURNAL_ID);
            }
            return rows();
        });
    }

    @Test
    @DisplayName("取り込みが FAILED のまま残り旧仕訳に異常がある → 事前検査が異常行 ID を示して起動を止める")
    void FAILEDの取り込みも検査する() {
        assertThatThrownBy(() -> ShiftBudgetClosePeriodPreflight.check(flyway))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("月末日以外")
                .hasMessageContaining(String.valueOf(ANOMALY_JOURNAL_ID));
    }

    @Test
    @DisplayName("起動戦略（事前検査 → repair → migrate）は異常が残る間 repair・migrate を呼ばない（履歴不変）")
    void 異常が残る間はrepairしない() {
        assertThatThrownBy(() -> new FlywayRepairConfig().flywayMigrationStrategy(mock(com.mannschaft.app.common.EncryptionService.class),
                mock(com.mannschaft.app.auth.service.UserEmailKeySet.class), "cutover").migrate(flyway))
                .isInstanceOf(IllegalStateException.class);

        verify(flyway, never()).repair();
        verify(flyway, never()).migrate();
    }

    private static MigrationInfo migration(String version, String description, MigrationState state) {
        MigrationInfo m = mock(MigrationInfo.class);
        when(m.getVersion()).thenReturn(MigrationVersion.fromVersion(version));
        when(m.getDescription()).thenReturn(description);
        when(m.getState()).thenReturn(state);
        return m;
    }

    private static ResultSet rows(Long... values) throws Exception {
        ResultSet rs = mock(ResultSet.class);
        int[] cursor = {-1};
        when(rs.next()).thenAnswer(inv -> ++cursor[0] < values.length);
        when(rs.getLong(1)).thenAnswer(inv -> values[cursor[0]]);
        return rs;
    }
}
