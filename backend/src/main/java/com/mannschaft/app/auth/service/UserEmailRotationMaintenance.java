package com.mannschaft.app.auth.service;

import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.config.UserEmailRotationCoordinator;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/** 通常 Spring 起動とは独立した照合鍵移行の管理入口。 */
public final class UserEmailRotationMaintenance {
    public record Page(int count, Long lastId, boolean hasMore) { }

    private final DataSource dataSource;
    private final UserEmailKeySet keys;
    private final EncryptionService encryption;

    public UserEmailRotationMaintenance(DataSource dataSource, UserEmailKeySet keys, EncryptionService encryption) {
        this.dataSource = Objects.requireNonNull(dataSource);
        this.keys = Objects.requireNonNull(keys);
        this.encryption = Objects.requireNonNull(encryption);
    }

    public long begin(UUID id, long epoch, String oldUser, String oldHost, String writer, String writerHost)
            throws SQLException {
        requireInput(id, epoch);
        if (keys.nextId() == null) throw new IllegalArgumentException("次のメール照合鍵が必要です");
        return run(context -> {
            UserEmailRotationCoordinator.requireOldWriterStopped(context.connection(), oldUser, oldHost);
            UserEmailRotationCoordinator.requireWriterFleet(context.connection(), writer, writerHost);
            return context.transaction().execute(status -> beginLocked(context, id, epoch, oldUser, oldHost, writer, writerHost));
        });
    }

    private Long beginLocked(Session context, UUID id, long epoch, String oldUser, String oldHost,
            String writer, String writerHost) {
        var snapshot = context.rotation().lockForMaintenance();
        long dualEpoch = Math.incrementExact(epoch);
        if ("DUAL".equals(snapshot.state()) && snapshot.epoch() == dualEpoch) {
            context.rotation().requireMaintenanceKeys(snapshot);
            var operation = UserEmailRotationOperation.lock(context.jdbc(), id);
            requireDirection(snapshot, operation, dualEpoch);
            if (operation.isActiveIn("BACKFILL") && oldUser.equals(operation.oldWriter())
                    && oldHost.equals(operation.oldHost()) && writer.equals(operation.writer())
                    && writerHost.equals(operation.writerHost())) return dualEpoch;
            throw new IllegalStateException("メール照合は別の段階に進んでいます");
        }
        if (snapshot.epoch() != epoch) throw new IllegalStateException("メール照合の開始世代が一致しません");
        UserEmailRotationState.requireSingle(snapshot, keys);
        checkSingleSchema(context, snapshot.slot());
        String target = snapshot.slot().other().column();
        Long pending = context.jdbc().queryForObject("SELECT COUNT(" + target + ") FROM users", Long.class);
        Long active = context.jdbc().queryForObject("SELECT COUNT(*) FROM user_email_rotation_operations "
                + "WHERE active_key = 1", Long.class);
        if (pending == null || pending != 0 || active == null || active != 0) {
            throw new IllegalStateException("メール照合の予備列または操作進捗が空ではありません");
        }
        Long highWater = context.jdbc().queryForObject("SELECT MAX(id) FROM users", Long.class);
        if (context.jdbc().update("INSERT INTO user_email_rotation_operations (id, active_key, source_epoch, source_slot, "
                        + "target_slot, phase, high_water_id, legacy_writer_user, legacy_writer_host, current_writer_user, "
                        + "current_writer_host, created_at, updated_at) "
                        + "VALUES (UUID_TO_BIN(?), 1, ?, ?, ?, 'BACKFILL', ?, ?, ?, ?, ?, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))",
                id.toString(), dualEpoch, snapshot.activeSlot(), snapshot.slot().other().name(), highWater,
                oldUser, oldHost, writer, writerHost) != 1
                || context.jdbc().update("UPDATE user_email_key_metadata SET migration_state = 'DUAL', migration_epoch = ?, "
                        + "pending_key_id = ?, pending_key_check = ? WHERE singleton_key = 1",
                dualEpoch, keys.nextId(), keys.next("users.email.lookup-key-check:v1")) != 1) {
            throw new IllegalStateException("メール照合の開始を記録できません");
        }
        return dualEpoch;
    }

    public Page backfill(UUID id, long epoch, int size) throws SQLException {
        requireInput(id, epoch);
        requirePageSize(size);
        return run(false, context -> context.transaction().execute(status -> {
            var snapshot = context.rotation().lockForBackfill();
            requireDual(context, snapshot, epoch);
            var operation = UserEmailRotationOperation.lock(context.jdbc(), id);
            requireDirection(snapshot, operation, epoch);
            if (!operation.isActiveIn("BACKFILL")) {
                throw new IllegalStateException("メール照合の補完を許可できません");
            }
            context.jdbc().execute((org.springframework.jdbc.core.ConnectionCallback<Void>) connection -> {
                UserEmailRotationCoordinator.requireOldWriterStopped(connection, operation.oldWriter(), operation.oldHost());
                UserEmailRotationCoordinator.requireWriterFleet(connection, operation.writer(), operation.writerHost());
                return null;
            });
            var page = context.backfill().backfillPage(id, size, snapshot);
            return new Page(page.count(), page.lastId(), page.hasMore());
        }));
    }

    public void verify(UUID id, long epoch, int size, long expectedCount) throws SQLException {
        requireInput(id, epoch);
        requirePageSize(size);
        if (expectedCount < 0) throw new IllegalArgumentException("メール照合の件数指定が不正です");
        run(context -> {
            context.transaction().executeWithoutResult(status -> {
                var snapshot = requireDual(context, epoch);
                var operation = UserEmailRotationOperation.lock(context.jdbc(), id);
                requireDirection(snapshot, operation, epoch);
                if ((!operation.isActiveIn("BACKFILL") && !operation.isActiveIn("VERIFIED")) || context.jdbc().update(
                        "UPDATE user_email_rotation_operations SET phase = 'VERIFY', updated_at = UTC_TIMESTAMP(6) "
                                + "WHERE id = UUID_TO_BIN(?) AND active_key = 1", id.toString()) != 1) {
                    throw new IllegalStateException("メール照合の全件検算を開始できません");
                }
                context.verifier().verify(id, size, expectedCount);
            });
            return null;
        });
    }

    public void makeTargetNotNull(UUID id, long epoch) throws SQLException {
        requireInput(id, epoch);
        run(context -> {
            var ddl = context.transaction().execute(status -> {
                var snapshot = requireDual(context, epoch);
                var operation = UserEmailRotationOperation.lock(context.jdbc(), id);
                requireDirection(snapshot, operation, epoch);
                if (operation.isActiveIn("DDL_APPLIED")) {
                    context.checkpoints().requirePromotionEvidence(id);
                    return new Ddl(snapshot.slot().other(), true);
                }
                if (operation.isActiveIn("VERIFIED")) {
                    context.pages().verifyAll(snapshot, false);
                    context.checkpoints().recordIntent(id);
                } else if (!operation.isActiveIn("DDL_INTENT")) {
                    throw new IllegalStateException("メール照合の DDL 進捗が一致しません");
                }
                return new Ddl(snapshot.slot().other(), false);
            });
            if (!ddl.applied()) {
                changeNullability(context, ddl.slot(), false);
                context.transaction().executeWithoutResult(status -> context.checkpoints().recordApplied(id));
            }
            return null;
        });
    }

    public long markVerified(UUID id, long epoch) throws SQLException {
        requireInput(id, epoch);
        return run(context -> context.transaction().execute(status -> context.promotion().markVerified(id, epoch)));
    }

    public long promote(UUID id, long epoch, String targetKeyId, Instant retainUntil, String approvalRef)
            throws SQLException {
        return run(context -> context.transaction().execute(status ->
                context.promotion().promote(id, epoch, targetKeyId, retainUntil, approvalRef)));
    }

    public long beginRetirement(UUID id, long epoch) throws SQLException {
        return run(context -> context.transaction().execute(status -> context.retirement().begin(id, epoch)));
    }

    public void makeOldNullable(UUID id, long epoch) throws SQLException {
        requireInput(id, epoch);
        run(context -> {
            var ddl = context.transaction().execute(status -> {
                var snapshot = context.rotation().lockForMaintenance();
                context.rotation().requireRetiring(snapshot);
                var operation = UserEmailRotationOperation.lock(context.jdbc(), id);
                if (epoch < 3 || snapshot.epoch() != epoch || operation.sourceEpoch() != epoch - 3
                        || !operation.target().equals(snapshot.activeSlot())
                        || !operation.source().equals(snapshot.slot().other().name())
                        || (!operation.isActiveIn("RETIRE_DDL_INTENT") && !operation.isActiveIn("CLEAR_OLD"))) {
                    throw new IllegalStateException("メール照合の廃止 DDL 進捗が一致しません");
                }
                return new Ddl(snapshot.slot().other(), operation.isActiveIn("CLEAR_OLD"));
            });
            if (!ddl.applied()) changeNullability(context, ddl.slot(), true);
            context.transaction().executeWithoutResult(status -> context.retirement().recordOldNullable(id, epoch));
            return null;
        });
    }

    public Page clearPage(UUID id, long epoch, int size) throws SQLException {
        return run(context -> context.transaction().execute(status -> {
            var page = context.retirement().clearPage(id, epoch, size);
            return new Page(page.count(), page.lastId(), page.hasMore());
        }));
    }

    public long finishRetirement(UUID id, long epoch) throws SQLException {
        return run(context -> context.transaction().execute(status -> context.retirement().finish(id, epoch)));
    }

    private static void changeNullability(Session context, UserEmailLookup.Slot column, boolean nullable)
            throws SQLException {
        context.quiescence().requireStopped();
        var connection = context.connection();
        if (UserEmailRotationSchemaCheck.isNullable(connection, column) != nullable) {
            UserEmailRotationSchemaCheck.requireSlotConstraint(connection, column, !nullable);
            try (var statement = connection.createStatement()) {
                statement.execute("ALTER TABLE users MODIFY COLUMN " + column.column() + " VARCHAR(64) "
                        + (nullable ? "NULL" : "NOT NULL"));
            }
        }
        UserEmailRotationSchemaCheck.requireSlotConstraint(connection, column, nullable);
    }

    private static void checkSingleSchema(Session context, UserEmailLookup.Slot slot) {
        context.jdbc().execute((org.springframework.jdbc.core.ConnectionCallback<Void>) connection -> {
            UserEmailRotationSchemaCheck.requireSingleSlot(connection, slot);
            try (var statement = connection.createStatement(); var result = statement.executeQuery(
                    "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() "
                            + "AND TABLE_NAME = 'users' AND COLUMN_NAME = 'email'")) {
                if (!result.next() || result.getLong(1) != 0) {
                    throw new IllegalStateException("旧メール平文列の撤去が必要です");
                }
            }
            return null;
        });
    }

    private static UserEmailRotationState.Snapshot requireDual(Session context, long epoch) {
        var snapshot = context.rotation().lockForMaintenance();
        requireDual(context, snapshot, epoch);
        return snapshot;
    }

    private static void requireDual(Session context, UserEmailRotationState.Snapshot snapshot, long epoch) {
        context.rotation().requireMaintenanceKeys(snapshot);
        if (!"DUAL".equals(snapshot.state()) || snapshot.epoch() != epoch) {
            throw new IllegalStateException("メール照合の併用状態または世代が一致しません");
        }
    }

    private static void requireDirection(UserEmailRotationState.Snapshot snapshot,
            UserEmailRotationOperation operation, long epoch) {
        if (operation.sourceEpoch() != epoch || !operation.source().equals(snapshot.activeSlot())
                || !operation.target().equals(snapshot.slot().other().name())) {
            throw new IllegalStateException("メール照合の操作世代またはスロットが一致しません");
        }
    }

    private static void requireInput(UUID id, long epoch) {
        if (id == null || epoch < 0) throw new IllegalArgumentException("メール照合の操作指定が不正です");
    }

    private static void requirePageSize(int size) {
        if (size < 1 || size > 1000) throw new IllegalArgumentException("メール照合のページ指定が不正です");
    }

    @FunctionalInterface
    private interface MaintenanceAction<T> {
        T apply(Session context) throws SQLException;
    }

    private record Ddl(UserEmailLookup.Slot slot, boolean applied) { }

    private record Session(Connection connection, JdbcTemplate jdbc, TransactionTemplate transaction,
            UserEmailRotationQuiescence quiescence, UserEmailRotationState rotation,
            UserEmailRotationPageBackfill backfill, UserEmailRotationPageVerifier pages,
            UserEmailRotationFullVerifier verifier, UserEmailRotationDdlCheckpoint checkpoints, UserEmailRotationPromotion promotion,
            UserEmailRotationRetirement retirement) { }

    private <T> T run(MaintenanceAction<T> action) throws SQLException {
        return run(true, action);
    }

    private <T> T run(boolean writersMustStop, MaintenanceAction<T> action) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            if (!connection.getAutoCommit() || connection.isReadOnly()) {
                throw new IllegalStateException("メール照合の専用管理接続が必要です");
            }
            try (var lock = connection.createStatement()) {
                try (var result = lock.executeQuery("SELECT GET_LOCK('mannschaft_user_email_migration', 0)")) {
                    if (!result.next() || result.getInt(1) != 1) {
                        throw new IllegalStateException("別のメール移行操作が進行中です");
                    }
                }
                try {
                    Session context = openSession(connection);
                    if (writersMustStop) context.quiescence().requireStopped();
                    T result = action.apply(context);
                    if (writersMustStop) context.quiescence().requireStopped();
                    return result;
                } finally {
                    lock.execute("SELECT RELEASE_LOCK('mannschaft_user_email_migration')");
                }
            }
        }
    }

    private Session openSession(Connection connection) {
        var scopedSource = new SingleConnectionDataSource(connection, true);
        var jdbc = new JdbcTemplate(scopedSource);
        var transaction = new TransactionTemplate(new DataSourceTransactionManager(scopedSource));
        var rotation = UserEmailRotationState.forMaintenance(jdbc, keys);
        var quiescence = new UserEmailRotationQuiescence(jdbc);
        var lookup = new UserEmailLookup(jdbc, keys);
        var pages = new UserEmailRotationPageVerifier(jdbc, lookup, encryption, rotation);
        var backfill = new UserEmailRotationPageBackfill(jdbc, lookup, encryption, rotation);
        var fullVerifier = new UserEmailRotationFullVerifier(quiescence, rotation, pages, jdbc);
        var checkpoints = new UserEmailRotationDdlCheckpoint(quiescence, rotation, jdbc);
        var promotion = new UserEmailRotationPromotion(jdbc, keys, rotation, checkpoints, quiescence, pages);
        return new Session(connection, jdbc, transaction, quiescence, rotation, backfill, pages, fullVerifier, checkpoints,
                promotion, new UserEmailRotationRetirement(jdbc, rotation, quiescence, pages));
    }
}
