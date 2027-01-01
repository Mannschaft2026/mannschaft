package com.mannschaft.app.admin.service;

import com.mannschaft.app.admin.AdminErrorCode;
import com.mannschaft.app.admin.AdminMapper;
import com.mannschaft.app.admin.MaintenanceMode;
import com.mannschaft.app.admin.MaintenanceNoticeRound;
import com.mannschaft.app.admin.MaintenanceStatus;
import com.mannschaft.app.admin.SystemOperationMode;
import com.mannschaft.app.admin.dto.CreateMaintenanceScheduleRequest;
import com.mannschaft.app.admin.dto.MaintenanceScheduleResponse;
import com.mannschaft.app.admin.dto.UpdateMaintenanceScheduleRequest;
import com.mannschaft.app.admin.entity.MaintenanceScheduleEntity;
import com.mannschaft.app.admin.event.MaintenanceScheduledEvent;
import com.mannschaft.app.admin.repository.AdminMaintenanceScheduleRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * メンテナンススケジュールサービス。メンテナンスの登録・更新・削除と、手動・自動の開始・完了を担当する。
 *
 * <p>予定を変える操作は、最初に {@link MaintenanceModeSwitchService#lockMode()} で直列化してから予定を読む。</p>
 */
@Slf4j
@Service("adminMaintenanceScheduleService")
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class MaintenanceScheduleService {

    /**
     * 一覧に含めるステータス（issue #2544）。
     * <p>{@code List.of(...)} は復元不能な {@code ImmutableCollections} を返すため、
     * {@code @Cacheable} メソッドの内部では生成しない（戻り値に流れないクエリ引数であっても、
     * 静的番人は流れ先を判別できないので定数へ退避する）。</p>
     */
    private static final List<MaintenanceStatus> LISTED_STATUSES =
            List.of(MaintenanceStatus.SCHEDULED, MaintenanceStatus.ACTIVE, MaintenanceStatus.COMPLETED);

    private final AdminMaintenanceScheduleRepository repository;
    private final AdminMapper adminMapper;
    private final MaintenanceModeSwitchService modeSwitchService;
    private final ApplicationEventPublisher eventPublisher;

    /**
     * 事前通知の「登録した時刻」「開始日時を変えた時刻」を得る壁時計。
     * その時点で過ぎている回を送らない判定に使うため、この2つの時刻はここから得る。
     */
    @Qualifier("wallClock")
    private final Clock wallClock;

    /**
     * メンテナンススケジュール一覧を取得する。
     *
     * @return スケジュール一覧
     */
    @Cacheable(value = "maintenanceSchedules")
    public List<MaintenanceScheduleResponse> getAllSchedules() {
        List<MaintenanceScheduleEntity> entities =
                repository.findByStatusInOrderByStartsAtDesc(LISTED_STATUSES);
        return adminMapper.toMaintenanceScheduleResponseList(entities);
    }

    /**
     * メンテナンススケジュール詳細を取得する。
     *
     * @param id スケジュールID
     * @return スケジュール詳細
     */
    public MaintenanceScheduleResponse getSchedule(Long id) {
        MaintenanceScheduleEntity entity = findOrThrow(id);
        return adminMapper.toMaintenanceScheduleResponse(entity);
    }

    /**
     * メンテナンススケジュールを作成する。
     *
     * @param req    作成リクエスト
     * @param userId 作成者ID
     * @return 作成されたスケジュール
     */
    @Transactional
    @CacheEvict(value = "maintenanceSchedules", allEntries = true)
    public MaintenanceScheduleResponse createSchedule(CreateMaintenanceScheduleRequest req, Long userId) {
        validatePeriod(req.getStartsAt(), req.getEndsAt());

        MaintenanceMode mode = req.getMode() != null
                ? parseMaintenanceMode(req.getMode())
                : MaintenanceMode.MAINTENANCE;

        modeSwitchService.lockMode();
        rejectOverlap(req.getStartsAt(), req.getEndsAt(), null);

        Instant registeredAt = wallClock.instant();
        MaintenanceScheduleEntity entity = MaintenanceScheduleEntity.builder()
                .title(req.getTitle())
                .message(req.getMessage())
                .mode(mode)
                .startsAt(req.getStartsAt())
                .endsAt(req.getEndsAt())
                .createdBy(userId)
                .registeredNoticeBaseAt(registeredAt)
                .startsAtDecidedAt(registeredAt)
                .build();
        entity = repository.save(entity);
        eventPublisher.publishEvent(new MaintenanceScheduledEvent(entity.getId(), entity.getMode(),
                toInstant(entity.getStartsAt()), toInstant(entity.getEndsAt()), userId));

        log.info("メンテナンススケジュール作成: id={}, title={}", entity.getId(), req.getTitle());
        return adminMapper.toMaintenanceScheduleResponse(entity);
    }

    /**
     * メンテナンススケジュールを更新する。
     *
     * @param id  スケジュールID
     * @param req 更新リクエスト
     * @return 更新後のスケジュール
     */
    @Transactional
    @CacheEvict(value = "maintenanceSchedules", allEntries = true)
    public MaintenanceScheduleResponse updateSchedule(Long id, UpdateMaintenanceScheduleRequest req) {
        modeSwitchService.lockMode();
        MaintenanceScheduleEntity entity = findOrThrow(id);

        if (entity.getStatus() != MaintenanceStatus.SCHEDULED) {
            throw new BusinessException(AdminErrorCode.INVALID_MAINTENANCE_STATUS);
        }

        validatePeriod(req.getStartsAt(), req.getEndsAt());

        MaintenanceMode mode = req.getMode() != null
                ? parseMaintenanceMode(req.getMode())
                : entity.getMode();

        rejectOverlap(req.getStartsAt(), req.getEndsAt(), id);
        if (!toStoredPrecision(req.getStartsAt()).equals(entity.getStartsAt())) {
            entity.startsAtDecidedAt(wallClock.instant());
        }
        entity.update(req.getTitle(), req.getMessage(), mode, req.getStartsAt(), req.getEndsAt());
        entity = repository.save(entity);

        log.info("メンテナンススケジュール更新: id={}", id);
        return adminMapper.toMaintenanceScheduleResponse(entity);
    }

    /**
     * メンテナンススケジュールを削除する（キャンセル）。
     *
     * @param id スケジュールID
     */
    @Transactional
    @CacheEvict(value = "maintenanceSchedules", allEntries = true)
    public void deleteSchedule(Long id) {
        modeSwitchService.lockMode();
        MaintenanceScheduleEntity entity = findOrThrow(id);

        if (entity.getStatus() != MaintenanceStatus.SCHEDULED) {
            throw new BusinessException(AdminErrorCode.INVALID_MAINTENANCE_STATUS);
        }

        entity.changeStatus(MaintenanceStatus.CANCELLED);
        repository.save(entity);
        log.info("メンテナンススケジュールキャンセル: id={}", id);
    }

    /**
     * メンテナンスを手動で開始し、その予定のモードを利用者のアクセスへ反映する。
     *
     * @param id スケジュールID
     * @return 更新後のスケジュール
     */
    @Transactional
    @CacheEvict(value = "maintenanceSchedules", allEntries = true)
    public MaintenanceScheduleResponse activate(Long id) {
        modeSwitchService.lockMode();
        MaintenanceScheduleEntity entity = findOrThrow(id);

        if (entity.getStatus() != MaintenanceStatus.SCHEDULED) {
            throw new BusinessException(AdminErrorCode.INVALID_MAINTENANCE_STATUS);
        }

        entity.changeStatus(MaintenanceStatus.ACTIVE);
        entity = repository.save(entity);
        modeSwitchService.startSchedule(id, SystemOperationMode.valueOf(entity.getMode().name()),
                SecurityUtils.getCurrentUserIdOrNull());

        log.info("メンテナンス手動開始: id={}", id);
        return adminMapper.toMaintenanceScheduleResponse(entity);
    }

    /**
     * メンテナンスを完了にし、その予定に由来するモードを通常稼働へ戻す。
     *
     * @param id スケジュールID
     * @return 更新後のスケジュール
     */
    @Transactional
    @CacheEvict(value = "maintenanceSchedules", allEntries = true)
    public MaintenanceScheduleResponse complete(Long id) {
        modeSwitchService.lockMode();
        MaintenanceScheduleEntity entity = findOrThrow(id);

        if (entity.getStatus() != MaintenanceStatus.ACTIVE) {
            throw new BusinessException(AdminErrorCode.INVALID_MAINTENANCE_STATUS);
        }

        entity.changeStatus(MaintenanceStatus.COMPLETED);
        entity = repository.save(entity);
        modeSwitchService.finishSchedule(id, SecurityUtils.getCurrentUserIdOrNull());

        log.info("メンテナンス完了: id={}", id);
        return adminMapper.toMaintenanceScheduleResponse(entity);
    }

    /**
     * 時刻に達していて遷移が必要な予定の ID を、処理する順（終了が先、開始は早い順）で返す。
     *
     * @param now 現在の壁時計（予定の日時と同じ JST）
     */
    public List<Long> findDueScheduleIds(LocalDateTime now) {
        return repository.findDueIds(now);
    }

    /**
     * 時刻に達した予定を1件、実行者なしで遷移させる。ロックを得た後の内容で判定し直すため、
     * 候補を選んだ後に取り消し・延期された予定や、ほかのサーバーが済ませた予定には何もしない。
     *
     * <ul>
     *   <li>実施中で終了時刻に達した: 完了にし、その予定に由来するモードを通常稼働へ戻す</li>
     *   <li>未開始のまま終了時刻に達した（サーバーの停止中や見送りの間に過ぎた）: 取り消す</li>
     *   <li>開始時刻に達した: 開始する。別の予定の実施中・即時切替中なら見送り、次の回に判定し直す</li>
     * </ul>
     *
     * @param id  予定 ID
     * @param now 現在の壁時計（予定の日時と同じ JST）
     * @return 遷移させたら true
     */
    @Transactional
    @CacheEvict(value = "maintenanceSchedules", allEntries = true)
    public boolean transitionIfDue(Long id, LocalDateTime now) {
        SystemOperationMode currentMode = modeSwitchService.lockMode();
        MaintenanceScheduleEntity entity = findOrThrow(id);
        boolean ended = !now.isBefore(entity.getEndsAt());

        if (entity.getStatus() == MaintenanceStatus.ACTIVE && ended) {
            entity.changeStatus(MaintenanceStatus.COMPLETED);
            modeSwitchService.finishSchedule(id, null);
            log.info("メンテナンス自動終了: id={}", id);
            return true;
        }
        if (entity.getStatus() != MaintenanceStatus.SCHEDULED || now.isBefore(entity.getStartsAt())) {
            return false;
        }
        if (ended) {
            entity.changeStatus(MaintenanceStatus.CANCELLED);
            log.warn("開始しないまま終了時刻を過ぎたメンテナンス予定を取り消す: id={}, startsAt={}, endsAt={}",
                    id, entity.getStartsAt(), entity.getEndsAt());
            return true;
        }
        if (currentMode != SystemOperationMode.NORMAL) {
            log.info("別の予定の実施中か即時切替中のため、メンテナンスの自動開始を見送る: id={}, currentMode={}",
                    id, currentMode);
            return false;
        }
        entity.changeStatus(MaintenanceStatus.ACTIVE);
        modeSwitchService.startSchedule(id, SystemOperationMode.valueOf(entity.getMode().name()), null);
        log.info("メンテナンス自動開始: id={}", id);
        return true;
    }

    /**
     * いま送るべき事前通知の回を返す。対象は開始前の SCHEDULED の予定だけで、回の時刻から
     * {@link MaintenanceNoticeRound#ALLOWED_DELAY} を超えて遅れた回は含めない。登録済みかどうかは見ない。
     *
     * @param now 現在の壁時計（予定の日時と同じ JST）
     */
    public List<DueNotice> findDueNotices(LocalDateTime now) {
        Instant nowInstant = toInstant(now);
        return repository.findNoticeCandidates(now, nowInstant.minus(MaintenanceNoticeRound.ALLOWED_DELAY),
                        now.plus(MaintenanceNoticeRound.DAY_BEFORE.leadTime()))
                .stream()
                .flatMap(entity -> Arrays.stream(MaintenanceNoticeRound.values())
                        .filter(round -> round.isDue(toInstant(entity.getStartsAt()),
                                entity.getRegisteredNoticeBaseAt(), entity.getStartsAtDecidedAt(), nowInstant))
                        .map(round -> new DueNotice(entity.getId(), entity.getTitle(), entity.getMode(), round,
                                noticeKey(entity, round))))
                .toList();
    }

    /**
     * いま送るべき事前通知の1回分。
     *
     * @param idempotencyKey 「予定 ID・回・開始日時」（登録時の回は「予定 ID・回」）から決まる冪等キー
     */
    public record DueNotice(Long scheduleId, String title, MaintenanceMode mode, MaintenanceNoticeRound round,
                            UUID idempotencyKey) {
    }

    // ---- private helpers ----

    private static UUID noticeKey(MaintenanceScheduleEntity entity, MaintenanceNoticeRound round) {
        String name = "maintenance-notice:" + entity.getId() + ":" + round
                + (round == MaintenanceNoticeRound.REGISTERED ? "" : ":" + entity.getStartsAt());
        return UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8));
    }

    /** 開始日時の列は秒精度で、DB は端数を四捨五入する。保存済みの値と比べる前にそろえる。 */
    private static LocalDateTime toStoredPrecision(LocalDateTime value) {
        return value.plusNanos(500_000_000).truncatedTo(ChronoUnit.SECONDS);
    }

    private MaintenanceScheduleEntity findOrThrow(Long id) {
        return repository.findById(id)
                .orElseThrow(() -> new BusinessException(AdminErrorCode.MAINTENANCE_NOT_FOUND));
    }

    private MaintenanceMode parseMaintenanceMode(String mode) {
        try {
            return MaintenanceMode.valueOf(mode);
        } catch (IllegalArgumentException e) {
            throw new BusinessException(AdminErrorCode.INVALID_MAINTENANCE_MODE);
        }
    }

    private void rejectOverlap(LocalDateTime startsAt, LocalDateTime endsAt, Long excludedId) {
        if (repository.existsOverlapping(startsAt, endsAt, excludedId)) {
            throw new BusinessException(AdminErrorCode.MAINTENANCE_PERIOD_OVERLAP);
        }
    }

    private static Instant toInstant(LocalDateTime jst) {
        return jst.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant();
    }

    private void validatePeriod(LocalDateTime startsAt, LocalDateTime endsAt) {
        if (startsAt != null && endsAt != null && !startsAt.isBefore(endsAt)) {
            throw new BusinessException(AdminErrorCode.INVALID_MAINTENANCE_PERIOD);
        }
    }
}
