package com.mannschaft.app.config;

import org.flywaydb.core.Flyway;

/** 締め期間の移行試験専用。メール移行の切替は対象外。 */
public final class PreflightTestSupport {
    private PreflightTestSupport() { }

    public static void migrate(Flyway flyway) {
        ShiftBudgetClosePeriodPreflight.check(flyway);
        flyway.repair();
        flyway.migrate();
    }
}
