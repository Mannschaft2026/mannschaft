package com.mannschaft.app.admin.maintenance;

import com.mannschaft.app.admin.MaintenanceMode;
import com.mannschaft.app.admin.MaintenanceStatus;
import com.mannschaft.app.admin.SystemOperationMode;
import com.mannschaft.app.admin.entity.MaintenanceScheduleEntity;
import com.mannschaft.app.admin.repository.AdminMaintenanceScheduleRepository;
import com.mannschaft.app.admin.service.MaintenanceModeStateHolder;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import org.springframework.context.ApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 稼働モードの試練の共通部品（CMP-261224-2207）。
 *
 * <p>状態は1行の表なので、使ったテストは必ず {@link #restoreNormal()} で通常稼働に戻す。共有 context に残すと、
 * 同じ JVM の他のテストがすべて 503 になる。test プロファイルは Flyway を使わず初期行が無いため、行もここで置く。</p>
 */
public final class MaintenanceModeFixture {

    public static final String READ_ONLY_CODE = "ADMIN_010";
    public static final String MAINTENANCE_CODE = "ADMIN_011";

    private final JdbcTemplate jdbc;
    private final MaintenanceModeStateHolder holder;
    private final AdminMaintenanceScheduleRepository schedules;
    private final StringRedisTemplate redisTemplate;
    private final List<Long> ownedSchedules = new ArrayList<>();

    public MaintenanceModeFixture(ApplicationContext context) {
        this.jdbc = context.getBean(JdbcTemplate.class);
        this.holder = context.getBean(MaintenanceModeStateHolder.class);
        this.schedules = context.getBean(AdminMaintenanceScheduleRepository.class);
        this.redisTemplate = context.getBean(StringRedisTemplate.class);
    }

    /** そのモードで期待するエラーコード。 */
    public static String codeOf(SystemOperationMode mode) {
        return mode == SystemOperationMode.READ_ONLY ? READ_ONLY_CODE : MAINTENANCE_CODE;
    }

    /**
     * 正本（DB）の状態を直接置き、このサーバーに読み直させる。切替の経路には依存しない。
     * 切替の経路なら上書きされる Valkey の写しは、ここでは消す（値を持つ代役・実 Valkey の構成で古い写しを読まないため）。
     */
    public void enter(SystemOperationMode mode, Long scheduleId) {
        redisTemplate.delete(MaintenanceModeStateHolder.VALKEY_KEY);
        enterInDatabaseOnly(mode, scheduleId);
    }

    /** Valkey に触らずに正本だけを置く。Valkey を止めて試す場合に使う。 */
    public void enterInDatabaseOnly(SystemOperationMode mode, Long scheduleId) {
        jdbc.update("""
                INSERT INTO maintenance_mode_state (id, singleton_key, mode, schedule_id, message, changed_by, changed_at)
                VALUES (UNHEX(REPLACE(?, '-', '')), 1, ?, ?, NULL, NULL, UTC_TIMESTAMP(6))
                ON DUPLICATE KEY UPDATE mode = VALUES(mode), schedule_id = VALUES(schedule_id), message = NULL,
                    changed_by = NULL, changed_at = VALUES(changed_at)
                """, UUID.randomUUID().toString(), mode.name(), scheduleId);
        holder.expire();
    }

    public void enter(SystemOperationMode mode) {
        enter(mode, null);
    }

    /** 通常稼働へ戻し、作った予定を消す。 */
    public void restoreNormal() {
        enter(SystemOperationMode.NORMAL);
        // ここで読み直しておく。テストの保持時間は長いので、古い状態が残ると同じ context の他のテストが止まり、
        // 期限切れのまま残すと次のテストの最初の要求に読み直しの SQL が混ざる。
        assertThat(holder.current().mode()).as("後始末: 通常稼働に戻る").isEqualTo(SystemOperationMode.NORMAL);
        ownedSchedules.forEach(id -> jdbc.update("DELETE FROM maintenance_schedules WHERE id = ?", id));
        ownedSchedules.clear();
    }

    /** 予定を作る。日時は JST の壁時計（秒未満は列が持たないため切り捨てる）。 */
    public MaintenanceScheduleEntity schedule(MaintenanceMode mode, MaintenanceStatus status,
                                              Duration startsIn, Duration endsIn) {
        LocalDateTime now = jstNow();
        return schedule(mode, status, now.plus(startsIn), now.plus(endsIn), "定期メンテナンス " + UUID.randomUUID());
    }

    public MaintenanceScheduleEntity schedule(MaintenanceMode mode, MaintenanceStatus status,
                                              LocalDateTime startsAt, LocalDateTime endsAt, String title) {
        MaintenanceScheduleEntity saved = schedules.save(MaintenanceScheduleEntity.builder()
                .title(title).message("データベースを更新します").mode(mode).status(status)
                .startsAt(startsAt).endsAt(endsAt).createdBy(990_777L).build());
        ownedSchedules.add(saved.getId());
        return saved;
    }

    /** API 経由で作った予定を後始末の対象にする。 */
    public void own(Long scheduleId) {
        ownedSchedules.add(scheduleId);
    }

    public static LocalDateTime jstNow() {
        return LocalDateTime.now(UserZoneLocalDateTimeParser.SERVER_ZONE).truncatedTo(ChronoUnit.SECONDS);
    }

    public String modeInDb() {
        return jdbc.queryForObject("SELECT mode FROM maintenance_mode_state WHERE singleton_key = 1", String.class);
    }

    public String statusInDb(Long scheduleId) {
        return jdbc.queryForObject("SELECT status FROM maintenance_schedules WHERE id = ?", String.class, scheduleId);
    }
}
