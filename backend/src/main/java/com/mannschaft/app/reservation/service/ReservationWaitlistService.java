package com.mannschaft.app.reservation.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ratelimit.RateLimitResult;
import com.mannschaft.app.common.ratelimit.ValkeyRateLimiter;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.common.timezone.TeamTimezoneResolver;
import com.mannschaft.app.reservation.ReservationErrorCode;
import com.mannschaft.app.reservation.SlotStatus;
import com.mannschaft.app.reservation.WaitlistStatus;
import com.mannschaft.app.reservation.dto.WaitlistCountResponse;
import com.mannschaft.app.reservation.dto.WaitlistEntryResponse;
import com.mannschaft.app.reservation.entity.ReservationSlotEntity;
import com.mannschaft.app.reservation.entity.ReservationWaitlistEntryEntity;
import com.mannschaft.app.reservation.repository.ReservationSlotRepository;
import com.mannschaft.app.reservation.repository.ReservationRepository;
import com.mannschaft.app.reservation.repository.ReservationWaitlistEntryRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.HashMap;

/**
 * キャンセル待ち（waitlist）サービス（F03.4.5 §6.1）。
 *
 * <p>満席枠への登録・本人取消・本人一覧・枠別件数（ADMIN）・予約成立時の消し込み・
 * 空き復帰時の一斉通知・失効クリーンアップを担う。全処理 reservation ドメイン内に閉じる（原則5）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ReservationWaitlistService {

    /** レートリミット zone（登録は軽量操作のため予約作成バケットとは別・§6.4）。 */
    static final String RATE_ZONE = "reservation-waitlist";
    /** 1 ユーザー 1 分 10 回（§6.4）。 */
    static final int RATE_LIMIT = 10;
    static final Duration RATE_WINDOW = Duration.ofMinutes(1);

    /** 1 ユーザー同時 WAITING 上限（§6.1）。 */
    static final long MAX_WAITING_PER_USER = 10L;
    /** 1 枠あたり WAITING 上限（§6.1）。 */
    static final long MAX_WAITING_PER_SLOT = 50L;

    private final ReservationWaitlistEntryRepository waitlistRepository;
    private final ReservationSlotRepository slotRepository;
    private final ReservationRepository reservationRepository;
    private final ReservationViewAccessGuard viewAccessGuard;
    private final ValkeyRateLimiter rateLimiter;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TeamTimezoneResolver teamTimezoneResolver;

    // ────────────────────────────────────────────────────────────
    // 登録（会員/公開・view ゲート）
    // ────────────────────────────────────────────────────────────

    /**
     * 満席枠へキャンセル待ちを登録する（§6.1）。
     *
     * <p>認可は予約作成と同一の view ゲート（会員 or 公開）。満席（FULL）枠のみ登録可
     * （AVAILABLE は 400=WAITLIST_SLOT_NOT_FULL・過去/CLOSED は既存検証再利用）。</p>
     *
     * @param teamId チームID
     * @param slotId 枠ID
     * @param userId 登録ユーザーID
     * @return 登録されたエントリ
     */
    @Transactional
    public WaitlistEntryResponse register(Long teamId, Long slotId, Long userId) {
        // 認可（会員 or 公開）。非許可は 403（RESERVATION_021）。
        viewAccessGuard.assertCanView(teamId, userId);

        // レートリミット（1 ユーザー 1 分 10 回・超過は 429）。
        RateLimitResult rate = rateLimiter.tryConsume(
                RATE_ZONE, "user:" + userId, RATE_LIMIT, RATE_WINDOW);
        if (!rate.allowed()) {
            throw new BusinessException(ReservationErrorCode.WAITLIST_RATE_LIMITED);
        }

        // 枠解決（他チームは存在ごと 404 で秘匿）。
        ReservationSlotEntity slot = slotRepository.findByIdAndTeamId(slotId, teamId)
                .orElseThrow(() -> new BusinessException(ReservationErrorCode.SLOT_NOT_FOUND));

        // 過去枠は待つ意味がない（既存 014 を再利用）。
        // Issue #2526: slot_date/start_time は「業務ローカル時刻」であり、注入 Clock（UTC固定）を
        // そのまま LocalDateTime.now(clock) で使うと JVM 既定ゾーンとの差分だけ判定がずれる。
        // ReservationPendingExpireService#findExpirableUnits と同型に、Clock の瞬間を
        // JVM 既定ゾーンで解釈し直してから比較する。
        Instant slotStartInstant = teamTimezoneResolver == null
                ? LocalDateTime.of(slot.getSlotDate(), slot.getStartTime())
                        .atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant()
                : teamTimezoneResolver.toInstant(teamId, slot.getSlotDate(), slot.getStartTime());
        if (slotStartInstant.isBefore(clock.instant())) {
            throw new BusinessException(ReservationErrorCode.PAST_DATE_RESERVATION);
        }
        // CLOSED は受付終了（既存 005 を再利用）。
        if (slot.getSlotStatus() == SlotStatus.CLOSED) {
            throw new BusinessException(ReservationErrorCode.SLOT_CLOSED);
        }
        // 満席でなければ待つ必要はない（そのまま予約すべき）。
        if (slot.getSlotStatus() != SlotStatus.FULL) {
            throw new BusinessException(ReservationErrorCode.WAITLIST_SLOT_NOT_FULL);
        }

        if (reservationRepository.existsByReservationSlotIdAndUserIdAndStatusIn(
                slotId, userId, List.of(com.mannschaft.app.reservation.ReservationStatus.PENDING,
                        com.mannschaft.app.reservation.ReservationStatus.CONFIRMED))) {
            throw new BusinessException(ReservationErrorCode.DUPLICATE_RESERVATION);
        }

        // 重複登録ガード（アプリ層・409）。
        if (waitlistRepository.existsBySlotIdAndUserIdAndStatus(slotId, userId, WaitlistStatus.WAITING)) {
            throw new BusinessException(ReservationErrorCode.WAITLIST_ALREADY_REGISTERED);
        }

        // 上限（ユーザー10 / 枠50・400）。
        if (waitlistRepository.countByUserIdAndStatus(userId, WaitlistStatus.WAITING) >= MAX_WAITING_PER_USER) {
            throw new BusinessException(ReservationErrorCode.WAITLIST_LIMIT_EXCEEDED);
        }
        if (waitlistRepository.countBySlotIdAndStatus(slotId, WaitlistStatus.WAITING) >= MAX_WAITING_PER_SLOT) {
            throw new BusinessException(ReservationErrorCode.WAITLIST_LIMIT_EXCEEDED);
        }

        ReservationWaitlistEntryEntity entry = waitlistRepository.save(
                ReservationWaitlistEntryEntity.builder()
                        .teamId(teamId)
                        .slotId(slotId)
                        .userId(userId)
                        .status(WaitlistStatus.WAITING)
                        .build());
        log.info("キャンセル待ち登録: teamId={}, slotId={}, userId={}, entryId={}",
                teamId, slotId, userId, entry.getId());
        return toResponse(entry, slot);
    }

    // ────────────────────────────────────────────────────────────
    // 本人取消
    // ────────────────────────────────────────────────────────────

    /**
     * 本人の WAITING エントリを取消（CANCELLED）にする（§6.1）。
     *
     * <p>解決は (slot, user, WAITING) で行うため、他人のエントリは構造的に掴めない
     * （userId 絞り込み＝IDOR 秘匿）。自分の WAITING が無ければ 404=WAITLIST_ENTRY_NOT_FOUND。</p>
     *
     * @param teamId チームID（監査用途）
     * @param slotId 枠ID
     * @param userId 取消するユーザーID（本人）
     */
    @Transactional
    public void cancelOwn(Long teamId, Long slotId, Long userId) {
        ReservationWaitlistEntryEntity entry = waitlistRepository
                .findBySlotIdAndUserIdAndStatus(slotId, userId, WaitlistStatus.WAITING)
                .orElseThrow(() -> new BusinessException(ReservationErrorCode.WAITLIST_ENTRY_NOT_FOUND));
        entry.cancel();
        waitlistRepository.save(entry);
        log.info("キャンセル待ち取消: teamId={}, slotId={}, userId={}, entryId={}",
                teamId, slotId, userId, entry.getId());
    }

    // ────────────────────────────────────────────────────────────
    // 本人一覧
    // ────────────────────────────────────────────────────────────

    /**
     * 本人の WAITING 一覧を取得する（枠情報同梱・新しい順・§6.1）。
     *
     * @param userId 本人ユーザーID
     * @return 待ち一覧
     */
    public List<WaitlistEntryResponse> listMine(Long userId) {
        List<ReservationWaitlistEntryEntity> entries =
                waitlistRepository.findByUserIdAndStatusOrderByCreatedAtDesc(userId, WaitlistStatus.WAITING);
        if (entries.isEmpty()) {
            return List.of();
        }
        // N+1 回避: 枠を一括取得してからマッピングする。
        Set<Long> slotIds = entries.stream()
                .map(ReservationWaitlistEntryEntity::getSlotId)
                .collect(Collectors.toSet());
        Map<Long, ReservationSlotEntity> slotMap = slotRepository.findAllById(slotIds).stream()
                .collect(Collectors.toMap(ReservationSlotEntity::getId, s -> s));
        return entries.stream()
                .map(e -> toResponse(e, slotMap.get(e.getSlotId())))
                .toList();
    }

    // ────────────────────────────────────────────────────────────
    // 枠別件数（ADMIN 専用）
    // ────────────────────────────────────────────────────────────

    /**
     * 枠別の WAITING 件数を取得する（ADMIN 専用・§6.1）。
     *
     * <p>認可順序（§6.1 一意定義）: パスの {@code teamId} に対する予約管理の門（{@code reservationManageAccessGate.canManage}）が
     * コントローラ層で先（非 ADMIN は 403）→ 本メソッドで {@code findByIdAndTeamId} により slot を解決し、
     * 他チームの slot は 404 で秘匿する（403→404 の順）。</p>
     *
     * @param teamId チームID
     * @param slotId 枠ID
     * @return 件数レスポンス
     */
    public WaitlistCountResponse countWaiting(Long teamId, Long slotId) {
        // 他チームの slot は存在ごと 404 で秘匿（IDOR）。
        slotRepository.findByIdAndTeamId(slotId, teamId)
                .orElseThrow(() -> new BusinessException(ReservationErrorCode.SLOT_NOT_FOUND));
        long count = waitlistRepository.countBySlotIdAndStatus(slotId, WaitlistStatus.WAITING);
        return WaitlistCountResponse.builder().slotId(slotId).waitingCount(count).build();
    }

    // ────────────────────────────────────────────────────────────
    // 予約成立時の消し込み（同一 tx・reservation ドメイン内）
    // ────────────────────────────────────────────────────────────

    /**
     * 予約成立時に同一 (slot, user) の WAITING を CONVERTED へ消し込む（§6.1）。
     *
     * <p>{@code createReservation} / グループ作成の成功時に同一トランザクション内で呼ぶ。
     * WAITING が無ければ何もしない（べき等）。</p>
     *
     * @param slotId 枠ID
     * @param userId ユーザーID
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void markConvertedIfExists(Long slotId, Long userId) {
        waitlistRepository.findBySlotIdAndUserIdAndStatus(slotId, userId, WaitlistStatus.WAITING)
                .ifPresent(entry -> {
                    entry.markConverted();
                    waitlistRepository.save(entry);
                    log.info("キャンセル待ち消し込み(CONVERTED): slotId={}, userId={}, entryId={}",
                            slotId, userId, entry.getId());
                });
    }

    // 空き復帰時の一斉通知は ReservationWaitlistNotificationEventListener（AFTER_COMMIT・行ごとの条件付き claim）へ
    // 移した（Issue #2997 G3）。再通知抑制窓は ReservationWaitlistNotifyRunner#RENOTIFY_SUPPRESSION。

    // ────────────────────────────────────────────────────────────
    // 失効クリーンアップ（バッチから呼ばれる）
    // ────────────────────────────────────────────────────────────

    /**
     * 枠開始時刻を過ぎた WAITING エントリを物理削除する（§6.1・履歴価値なし）。
     *
     * @return 削除件数
     */
    @Transactional
    public int purgeExpiredWaiting() {
        // Issue #2526: 枠開始（slot_date/start_time・業務ローカル時刻）と比較するため、
        // Clock の瞬間を JVM 既定ゾーンで解釈し直してから比較する（register と同型）。
        Instant now = clock.instant();
        List<ReservationWaitlistEntryEntity> waiting = waitlistRepository.findByStatus(WaitlistStatus.WAITING);
        Map<Long, ReservationSlotEntity> slots = slotRepository.findAllById(waiting.stream()
                        .map(ReservationWaitlistEntryEntity::getSlotId).collect(Collectors.toSet()))
                .stream().collect(Collectors.toMap(ReservationSlotEntity::getId, s -> s));
        Map<Long, ZoneId> zonesByTeam = teamTimezoneResolver == null
                ? Map.of()
                : java.util.Optional.ofNullable(teamTimezoneResolver.resolveZones(slots.values().stream()
                        .map(ReservationSlotEntity::getTeamId).collect(Collectors.toSet())))
                        .orElseGet(Map::of);
        List<ReservationWaitlistEntryEntity> expired = waiting.stream()
                .filter(entry -> {
                    ReservationSlotEntity slot = slots.get(entry.getSlotId());
                    if (slot == null) return false;
                    ZoneId zone = zonesByTeam.get(slot.getTeamId());
                    Instant start = teamTimezoneResolver == null || zone == null
                            ? LocalDateTime.of(slot.getSlotDate(), slot.getStartTime())
                                .atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant()
                            : teamTimezoneResolver.toInstant(slot.getSlotDate(), slot.getStartTime(), zone);
                    return !start.isAfter(now);
                }).toList();
        if (expired.isEmpty()) {
            return 0;
        }
        waitlistRepository.deleteAll(expired);
        log.info("キャンセル待ち失効クリーンアップ: {}件を物理削除", expired.size());
        return expired.size();
    }

    // ────────────────────────────────────────────────────────────
    // 内部ヘルパー
    // ────────────────────────────────────────────────────────────

    private WaitlistEntryResponse toResponse(ReservationWaitlistEntryEntity entry, ReservationSlotEntity slot) {
        WaitlistEntryResponse.WaitlistEntryResponseBuilder builder = WaitlistEntryResponse.builder()
                .id(entry.getId())
                .teamId(entry.getTeamId())
                .slotId(entry.getSlotId())
                .status(entry.getStatus().name())
                .createdAt(entry.getCreatedAt());
        if (slot != null) {
            builder.slotDate(slot.getSlotDate())
                    .startTime(slot.getStartTime())
                    .endTime(slot.getEndTime())
                    .slotTitle(slot.getTitle());
        }
        return builder.build();
    }
}
