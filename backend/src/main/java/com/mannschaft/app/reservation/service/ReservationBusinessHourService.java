package com.mannschaft.app.reservation.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.reservation.ReservationBlockedResourceType;
import com.mannschaft.app.reservation.ReservationDayOfWeek;
import com.mannschaft.app.reservation.ReservationErrorCode;
import com.mannschaft.app.reservation.ReservationMapper;
import com.mannschaft.app.reservation.ReservationStatus;
import com.mannschaft.app.reservation.dto.BlockedTimeImpactResponse;
import com.mannschaft.app.reservation.dto.BlockedTimeRequest;
import com.mannschaft.app.reservation.dto.BlockedTimeResponse;
import com.mannschaft.app.reservation.dto.BusinessHourEntry;
import com.mannschaft.app.reservation.dto.BusinessHourResponse;
import com.mannschaft.app.reservation.dto.BusinessHoursUpdateOutcome;
import com.mannschaft.app.reservation.dto.BusinessHoursUpdateRequest;
import com.mannschaft.app.reservation.entity.ReservationBlockedTimeEntity;
import com.mannschaft.app.reservation.entity.ReservationBusinessHourEntity;
import com.mannschaft.app.reservation.entity.ReservationEntity;
import com.mannschaft.app.reservation.entity.ReservationSlotEntity;
import com.mannschaft.app.reservation.repository.ReservationBlockedTimeRepository;
import com.mannschaft.app.reservation.repository.ReservationBusinessHourRepository;
import com.mannschaft.app.reservation.repository.ReservationRepository;
import com.mannschaft.app.reservation.repository.ReservationSlotRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 予約営業時間サービス。営業時間・ブロック時間（予約不可枠）の管理を担当する。
 *
 * <p>機能B（§3.B/§4.B/§5.B）: 予約不可枠に対象軸（TEAM/STAFF）を追加し、登録/更新時の 409 ガード
 * （overlap する active 予約が存在すると {@code RESERVATION_027}）と登録前 impact プレビューを提供する。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ReservationBusinessHourService {

    /** 409 ガード / impact で「予約が生きている」と見なす active ステータス（PENDING / CONFIRMED）。 */
    private static final List<ReservationStatus> ACTIVE_STATUSES =
            List.of(ReservationStatus.PENDING, ReservationStatus.CONFIRMED);

    private final ReservationBusinessHourRepository businessHourRepository;
    private final ReservationBlockedTimeRepository blockedTimeRepository;
    private final ReservationRepository reservationRepository;
    private final ReservationSlotRepository slotRepository;
    private final NameResolverService nameResolverService;
    private final ReservationMapper reservationMapper;
    /** 予約閲覧の view ゲート（会員 or 公開）。予約作成・グリッドと同一述語（§6 単一述語）。 */
    private final ReservationViewAccessGuard viewAccessGuard;
    private final ScopeLifecycleLockService scopeLifecycleLockService;

    /**
     * チームの営業時間設定を取得する。
     *
     * <p>閲覧可否は {@link ReservationViewAccessGuard#assertCanView}（会員 or 公開。予約作成・グリッドと
     * 同一述語）。非許可は 403（RESERVATION_021）。</p>
     *
     * @param teamId チームID
     * @param userId 閲覧ユーザーID
     * @return 営業時間レスポンスリスト
     */
    public List<BusinessHourResponse> getBusinessHours(Long teamId, Long userId) {
        viewAccessGuard.assertCanView(teamId, userId);
        List<ReservationBusinessHourEntity> hours = businessHourRepository.findByTeamIdOrderByIdAsc(teamId);
        return reservationMapper.toBusinessHourResponseList(hours);
    }

    /**
     * チームの営業時間設定を一括更新し、<b>今回変更のあった曜日</b>を返す（F03.4.5 §3.2）。
     *
     * <p>保存前に現行値と突合し、{@code isOpen}/{@code openTime}/{@code closeTime} のいずれかが変わった曜日
     * （＋新規行）を {@code changedDays} に集める。コントローラはこの差分を使い、保存 tx コミット後・
     * {@code @Transactional} の外側で「変更曜日の active テンプレのみ」を horizon 28 日生成する
     * （INSERT 量の抑制・§3.2）。営業時間の縮小方向は遡及 CLOSE しない（スコープ外）が、拡大方向は
     * {@code skippedOutsideHoursCount} に落ちていたセルが自動生成で埋まる。</p>
     *
     * @param teamId  チームID
     * @param request 更新リクエスト
     * @param expectedGeneration 認可前に取得したチーム削除世代
     * @return 更新後の営業時間一覧＋変更曜日集合
     */
    @Transactional
    public BusinessHoursUpdateOutcome updateBusinessHours(
            Long teamId, BusinessHoursUpdateRequest request, long expectedGeneration) {
        scopeLifecycleLockService.lockAndCheckGeneration(
                ScopeLifecycleKind.TEAM, teamId, expectedGeneration, CommonErrorCode.COMMON_002);
        List<ReservationBusinessHourEntity> result = new ArrayList<>();
        Set<ReservationDayOfWeek> changedDays = new LinkedHashSet<>();

        for (BusinessHourEntry entry : request.getHours()) {
            if (entry.getIsOpen() && entry.getOpenTime() != null && entry.getCloseTime() != null) {
                SlotTimeValidator.validateTimeRange(entry.getOpenTime(), entry.getCloseTime(),
                        Boolean.TRUE.equals(entry.getEndsNextDay()));
            }

            Optional<ReservationBusinessHourEntity> existingOpt =
                    businessHourRepository.findByTeamIdAndDayOfWeek(teamId, entry.getDayOfWeek());
            boolean changed;
            ReservationBusinessHourEntity entity;
            if (existingOpt.isPresent()) {
                ReservationBusinessHourEntity existing = existingOpt.get();
                // 保存（mutate）前に現行値と突合して差分判定する。
                changed = !Objects.equals(existing.getIsOpen(), entry.getIsOpen())
                        || !Objects.equals(existing.getOpenTime(), entry.getOpenTime())
                        || !Objects.equals(existing.getCloseTime(), entry.getCloseTime())
                        || !Objects.equals(existing.getEndsNextDay(), entry.getEndsNextDay());
                existing.updateHours(entry.getIsOpen(), entry.getOpenTime(), entry.getCloseTime(),
                        entry.getEndsNextDay());
                entity = existing;
            } else {
                // 新規行は「変更あり」として生成対象にする（初回設定で枠を埋める・§3.2 初回体験）。
                changed = true;
                entity = ReservationBusinessHourEntity.builder()
                        .teamId(teamId)
                        .dayOfWeek(entry.getDayOfWeek())
                        .isOpen(entry.getIsOpen())
                        .openTime(entry.getOpenTime())
                        .closeTime(entry.getCloseTime())
                        .endsNextDay(Boolean.TRUE.equals(entry.getEndsNextDay()))
                        .build();
            }

            result.add(businessHourRepository.save(entity));

            if (changed) {
                ReservationDayOfWeek dow = parseDayOrNull(entry.getDayOfWeek());
                if (dow != null) {
                    changedDays.add(dow);
                }
            }
        }

        log.info("営業時間更新: teamId={}, entries={}, changedDays={}",
                teamId, request.getHours().size(), changedDays);
        return new BusinessHoursUpdateOutcome(
                reservationMapper.toBusinessHourResponseList(result), changedDays);
    }

    /**
     * 営業時間の曜日文字列（VARCHAR(3) MON..SUN）を enum へ安全変換する。
     * 想定外の値（テンプレ突合対象にならない）は {@code null} を返し、生成対象から除外する。
     */
    private ReservationDayOfWeek parseDayOrNull(String dayOfWeek) {
        try {
            return ReservationDayOfWeek.valueOf(dayOfWeek);
        } catch (IllegalArgumentException | NullPointerException e) {
            return null;
        }
    }

    /**
     * チームの特定日のブロック時間を取得する。
     *
     * @param teamId チームID
     * @param date   対象日
     * @return ブロック時間レスポンスリスト
     */
    public List<BlockedTimeResponse> getBlockedTimes(Long teamId, LocalDate date) {
        List<ReservationBlockedTimeEntity> blockedTimes =
                blockedTimeRepository.findEffectiveOnDate(teamId, date, date.minusDays(1));
        return enrichWithResourceNames(blockedTimes);
    }

    /**
     * チームのブロック時間を日付範囲で取得する。
     *
     * <p>閲覧可否は {@link ReservationViewAccessGuard#assertCanView}（会員 or 公開。予約作成・グリッドと
     * 同一述語）。非許可は 403（RESERVATION_021）。</p>
     *
     * @param teamId チームID
     * @param userId 閲覧ユーザーID
     * @param from   開始日
     * @param to     終了日
     * @return ブロック時間レスポンスリスト
     */
    public List<BlockedTimeResponse> listBlockedTimes(Long teamId, Long userId, LocalDate from, LocalDate to) {
        viewAccessGuard.assertCanView(teamId, userId);
        List<ReservationBlockedTimeEntity> blockedTimes =
                blockedTimeRepository.findByTeamIdAndBlockedDateBetweenOrderByBlockedDateAscStartTimeAsc(teamId, from, to);
        return enrichWithResourceNames(blockedTimes);
    }

    /**
     * ブロック時間（予約不可枠）を作成する。
     *
     * <p>機能B: {@code resourceType} を正規化（null→TEAM）し、overlap する active 予約が存在すれば
     * {@code RESERVATION_027}（409）で拒否する。overlap 0 件のときのみ {@code reservation_blocked_times}
     * に INSERT する（{@code reservation_slots} は触らない）。</p>
     *
     * @param teamId    チームID
     * @param request   作成リクエスト
     * @param createdBy 作成者ユーザーID
     * @return 作成されたブロック時間レスポンス
     */
    @Transactional
    public BlockedTimeResponse createBlockedTime(Long teamId, BlockedTimeRequest request, Long createdBy) {
        lockBlockedTimeScope(teamId, request.getAuthorizedTeam());
        validateTimeRange(request.getStartTime(), request.getEndTime(), Boolean.TRUE.equals(request.getEndsNextDay()));
        ReservationBlockedResourceType resourceType = resolveResourceType(request.getResourceType());
        Long resourceId = resolveResourceId(resourceType, request.getResourceId());

        // 409 ガード: overlap する active 予約が 1 件以上なら拒否（副作用ゼロ）。
        guardNoActiveOverlap(teamId, request.getBlockedDate(), resourceType, resourceId,
                request.getStartTime(), request.getEndTime(), Boolean.TRUE.equals(request.getEndsNextDay()));

        ReservationBlockedTimeEntity entity = ReservationBlockedTimeEntity.builder()
                .teamId(teamId)
                .blockedDate(request.getBlockedDate())
                .startTime(request.getStartTime())
                .endTime(request.getEndTime())
                .reason(request.getReason())
                .resourceType(resourceType)
                .resourceId(resourceId)
                .endsNextDay(Boolean.TRUE.equals(request.getEndsNextDay()))
                .createdBy(createdBy)
                .build();

        ReservationBlockedTimeEntity saved = blockedTimeRepository.save(entity);
        log.info("予約不可枠作成: teamId={}, date={}, resourceType={}, resourceId={}",
                teamId, request.getBlockedDate(), resourceType, resourceId);
        return enrichWithResourceName(saved);
    }

    /**
     * ブロック時間（予約不可枠）を更新する。
     *
     * @param teamId    チームID
     * @param blockedId ブロック時間ID
     * @param request   更新リクエスト
     * @return 更新されたブロック時間レスポンス
     */
    @Transactional
    public BlockedTimeResponse updateBlockedTime(Long teamId, Long blockedId, BlockedTimeRequest request) {
        lockBlockedTimeScope(teamId, request.getAuthorizedTeam());
        ReservationBlockedTimeEntity entity = blockedTimeRepository.findByIdAndTeamId(blockedId, teamId)
                .orElseThrow(() -> new BusinessException(ReservationErrorCode.BLOCKED_TIME_NOT_FOUND));

        validateTimeRange(request.getStartTime(), request.getEndTime(), Boolean.TRUE.equals(request.getEndsNextDay()));
        ReservationBlockedResourceType resourceType = resolveResourceType(request.getResourceType());
        Long resourceId = resolveResourceId(resourceType, request.getResourceId());

        // 更新後の枠に対しても 409 ガードを適用する（新しい対象軸/時間帯で overlap する active 予約を弾く）。
        guardNoActiveOverlap(teamId, request.getBlockedDate(), resourceType, resourceId,
                request.getStartTime(), request.getEndTime(), Boolean.TRUE.equals(request.getEndsNextDay()));

        entity.update(request.getBlockedDate(), request.getStartTime(), request.getEndTime(),
                request.getReason(), resourceType, resourceId, request.getEndsNextDay());
        ReservationBlockedTimeEntity saved = blockedTimeRepository.save(entity);
        log.info("予約不可枠更新: teamId={}, blockedId={}, resourceType={}, resourceId={}",
                teamId, blockedId, resourceType, resourceId);
        return enrichWithResourceName(saved);
    }

    /**
     * ブロック時間を削除する。
     *
     * <p>予約不可枠は slot を CLOSED に永続化しないため、削除は {@code reservation_blocked_times}
     * 行の削除のみで {@code reservation_slots} は不変。overlap が消えれば以後の runtime 判定で
     * 自動的に予約可能に戻る（§5.B）。</p>
     *
     * @param teamId    チームID
     * @param blockedId ブロック時間ID
     * @param expectedGeneration 認可前に取得したチーム削除世代
     */
    @Transactional
    public void deleteBlockedTime(Long teamId, Long blockedId, long expectedGeneration) {
        scopeLifecycleLockService.lockAndCheckGeneration(
                ScopeLifecycleKind.TEAM, teamId, expectedGeneration, CommonErrorCode.COMMON_002);
        ReservationBlockedTimeEntity entity = blockedTimeRepository.findByIdAndTeamId(blockedId, teamId)
                .orElseThrow(() -> new BusinessException(ReservationErrorCode.BLOCKED_TIME_NOT_FOUND));
        blockedTimeRepository.delete(entity);
        log.info("予約不可枠削除: teamId={}, blockedId={}", teamId, blockedId);
    }

    private void lockBlockedTimeScope(Long teamId, BlockedTimeRequest.AuthorizedTeam authorizedTeam) {
        if (authorizedTeam == null || !teamId.equals(authorizedTeam.teamId())) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        scopeLifecycleLockService.lockAndCheckGeneration(
                ScopeLifecycleKind.TEAM, teamId, authorizedTeam.generation(), CommonErrorCode.COMMON_002);
    }

    /**
     * 予約不可枠 登録前の影響プレビュー（機能B・§4.B）。overlap する既存 active 予約の
     * 件数＋一覧（管理用・氏名込み）を返す。<b>副作用ゼロ</b>。
     *
     * @param teamId       チームID
     * @param date         予約不可にしたい日
     * @param resourceType 対象軸（null→TEAM 正規化）
     * @param resourceId   STAFF 軸のときの対象スタッフ user_id
     * @param startTime    部分ブロックの開始（省略＝全日）
     * @param endTime      部分ブロックの終了（省略＝全日）
     * @return 影響プレビュー
     */
    public BlockedTimeImpactResponse getBlockedTimeImpact(
            Long teamId, LocalDate date, ReservationBlockedResourceType resourceType, Long resourceId,
            LocalTime startTime, LocalTime endTime) {

        return getBlockedTimeImpact(teamId, date, resourceType, resourceId, startTime, endTime,
                endTime != null && startTime != null && endTime.isBefore(startTime));
    }

    public BlockedTimeImpactResponse getBlockedTimeImpact(
            Long teamId, LocalDate date, ReservationBlockedResourceType resourceType, Long resourceId,
            LocalTime startTime, LocalTime endTime, boolean endsNextDay) {

        validateTimeRange(startTime, endTime, endsNextDay);
        ReservationBlockedResourceType type = resolveResourceType(resourceType);
        Long resolvedResourceId = resolveResourceId(type, resourceId);

        List<ReservationEntity> overlapping =
                findActiveOverlappingReservations(teamId, date, type, resolvedResourceId, startTime, endTime,
                        endsNextDay);

        // 枠情報（担当スタッフ）を一括取得（N+1 回避）。
        Set<Long> slotIds = overlapping.stream()
                .map(ReservationEntity::getReservationSlotId)
                .collect(Collectors.toSet());
        Map<Long, ReservationSlotEntity> slots = slotRepository.findAllById(slotIds).stream()
                .collect(Collectors.toMap(ReservationSlotEntity::getId, s -> s));

        // 予約者氏名・担当スタッフ氏名を一括解決（N+1 回避）。
        Set<Long> userIds = overlapping.stream().map(ReservationEntity::getUserId).collect(Collectors.toSet());
        Set<Long> staffIds = slots.values().stream()
                .map(ReservationSlotEntity::getStaffUserId)
                .filter(java.util.Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, String> userNames = nameResolverService.resolveUserFullNames(userIds);
        Map<Long, String> staffNames = nameResolverService.resolveUserFullNames(staffIds);

        List<BlockedTimeImpactResponse.ImpactedReservationDto> dtos = overlapping.stream()
                .map(r -> {
                    ReservationSlotEntity slot = slots.get(r.getReservationSlotId());
                    Long staffUserId = slot != null ? slot.getStaffUserId() : null;
                    return new BlockedTimeImpactResponse.ImpactedReservationDto(
                            r.getId(),
                            r.getUserId(),
                            userNames.get(r.getUserId()),
                            r.getReservationSlotId(),
                            staffUserId != null ? staffNames.get(staffUserId) : null,
                            slot != null ? slot.getStartTime() : null,
                            slot != null ? slot.getEndTime() : null,
                            r.getStatus() != null ? r.getStatus().name() : null);
                })
                .toList();

        return BlockedTimeImpactResponse.builder()
                .affectedCount(dtos.size())
                .reservations(dtos)
                .build();
    }

    /**
     * チームの営業時間設定が存在するか確認する。
     *
     * @param teamId チームID
     * @return 設定が存在する場合 true
     */
    public boolean hasBusinessHours(Long teamId) {
        return businessHourRepository.existsByTeamId(teamId);
    }

    // ========================================
    // 機能B ヘルパー
    // ========================================

    /**
     * 開始・終了時刻のバリデーション。両方 NULL（全日）または両方指定（部分）のみ許可。
     * 片方だけ指定・開始 &ge; 終了は 400（{@link ReservationErrorCode#INVALID_TIME_RANGE}）。
     */
    private void validateTimeRange(LocalTime startTime, LocalTime endTime) {
        if ((startTime == null) != (endTime == null)) {
            // 片方だけ NULL は不可（§3「両方 NULL or 両方指定」）。
            throw new BusinessException(ReservationErrorCode.INVALID_TIME_RANGE);
        }
        if (startTime != null && !startTime.isBefore(endTime)) {
            throw new BusinessException(ReservationErrorCode.INVALID_TIME_RANGE);
        }
    }

    private void validateTimeRange(LocalTime startTime, LocalTime endTime, boolean endsNextDay) {
        if (endsNextDay && startTime == null && endTime == null) {
            throw new BusinessException(ReservationErrorCode.INVALID_TIME_RANGE);
        }
        if (endsNextDay) {
            SlotTimeValidator.validateTimeRange(startTime, endTime, true);
        } else {
            validateTimeRange(startTime, endTime);
        }
    }

    /** {@code resourceType} を正規化する（未指定＝null → TEAM）。 */

    private ReservationBlockedResourceType resolveResourceType(ReservationBlockedResourceType raw) {
        return raw != null ? raw : ReservationBlockedResourceType.TEAM;
    }

    /**
     * {@code resourceId} を正規化する。STAFF 軸は必須（未指定は 400）。それ以外（TEAM 等）は NULL。
     */
    private Long resolveResourceId(ReservationBlockedResourceType type, Long resourceId) {
        if (type == ReservationBlockedResourceType.STAFF) {
            if (resourceId == null) {
                // resourceType='STAFF' かつ resourceId 未指定は入力不正（400）。
                throw new BusinessException(CommonErrorCode.COMMON_001);
            }
            return resourceId;
        }
        return null;
    }

    /**
     * 提案枠と overlap する active 予約が 1 件以上あれば {@code RESERVATION_027}（409）で拒否する。
     */
    private void guardNoActiveOverlap(Long teamId, LocalDate date, ReservationBlockedResourceType type,
                                      Long resourceId, LocalTime startTime, LocalTime endTime,
                                      boolean endsNextDay) {
        List<ReservationEntity> overlapping =
                findActiveOverlappingReservations(teamId, date, type, resourceId, startTime, endTime,
                        endsNextDay);
        if (!overlapping.isEmpty()) {
            throw new BusinessException(ReservationErrorCode.UNAVAILABILITY_HAS_ACTIVE_RESERVATIONS);
        }
    }

    /**
     * 提案された予約不可枠と overlap する active 予約を取得する（409 ガード・impact 共通の観測点）。
     *
     * <p><b>全日（start/end 両 NULL）</b>はその日・その軸の全 slot に一致するため、時刻条件を一切使わない
     * 専用クエリ {@link ReservationRepository#findActiveReservationsOnDate} で「その日の active 予約」を引く。
     * かつては全日を {@code [LocalTime.MIN, LocalTime.MAX]} に展開して半開区間クエリに渡していたが、
     * {@code reservation_slots.start_time}/{@code end_time} が MySQL の {@code TIME} 型（小数秒精度 0）で
     * バインド値 {@code LocalTime.MAX}（{@code .999999999}）が秒に丸められ、実 DB で overlap 判定が破綻して
     * 検出漏れ（impact 0 件・409 すり抜け）が起きていた（実機E2E発見バグ・2026-07-10 根治）。</p>
     *
     * <p><b>部分ブロック（時刻あり）</b>は従来どおり半開区間 overlap クエリ
     * {@link ReservationRepository#findActiveReservationsOverlappingUnavailability} を維持する（回帰なし）。</p>
     */
    private List<ReservationEntity> findActiveOverlappingReservations(
            Long teamId, LocalDate date, ReservationBlockedResourceType type, Long resourceId,
            LocalTime startTime, LocalTime endTime, boolean endsNextDay) {
        // TEAM 軸は全 slot 対象（resourceId=null）、STAFF 軸は resourceId で絞る。
        Long queryResourceId = (type == ReservationBlockedResourceType.STAFF) ? resourceId : null;
        // 全日ブロック（両 NULL）は時刻トリックを使わず、日付＋軸一致でその日の active 予約を引く。
        if (startTime == null && endTime == null) {
            return reservationRepository.findActiveReservationsOnDate(
                    teamId, date, queryResourceId, ACTIVE_STATUSES);
        }
        if (endsNextDay) {
            List<ReservationEntity> candidates = reservationRepository.findActiveReservationsOnDates(
                    teamId, List.of(date.minusDays(1), date, date.plusDays(1)), queryResourceId, ACTIVE_STATUSES);
            if (candidates == null || candidates.isEmpty()) {
                return List.of();
            }
            List<ReservationSlotEntity> candidateSlots = slotRepository.findAllById(candidates.stream()
                    .map(ReservationEntity::getReservationSlotId).distinct().toList());
            if (candidateSlots == null || candidateSlots.isEmpty()) {
                return List.of();
            }
            Map<Long, ReservationSlotEntity> slots = candidateSlots.stream()
                    .collect(Collectors.toMap(ReservationSlotEntity::getId, s -> s));
            LocalDateTime blockStart = LocalDateTime.of(date, startTime);
            LocalDateTime blockEnd = LocalDateTime.of(date.plusDays(1), endTime);
            return candidates.stream().filter(r -> {
                ReservationSlotEntity slot = slots.get(r.getReservationSlotId());
                if (slot == null) return false;
                LocalDate endDate = slot.getEndDate() == null ? slot.getSlotDate() : slot.getEndDate();
                return LocalDateTime.of(slot.getSlotDate(), slot.getStartTime()).isBefore(blockEnd)
                        && blockStart.isBefore(LocalDateTime.of(endDate, slot.getEndTime()));
            }).toList();
        }
        // 部分ブロックは半開区間 overlap で判定する（従来クエリ維持）。
        return reservationRepository.findActiveReservationsOverlappingUnavailability(
                teamId, date, queryResourceId, startTime, endTime, ACTIVE_STATUSES);
    }

    /** 単一の予約不可枠を STAFF 時の担当スタッフ表示名（resourceName）付きで変換する。 */
    private BlockedTimeResponse enrichWithResourceName(ReservationBlockedTimeEntity entity) {
        return enrichWithResourceNames(List.of(entity)).get(0);
    }

    /**
     * 予約不可枠リストを、STAFF 軸の担当スタッフ表示名（resourceName）を一括解決して付与しつつ変換する
     * （N+1 回避）。TEAM 軸は resourceName=null のまま。
     */
    private List<BlockedTimeResponse> enrichWithResourceNames(List<ReservationBlockedTimeEntity> entities) {
        if (entities.isEmpty()) {
            return List.of();
        }
        Set<Long> staffIds = entities.stream()
                .filter(e -> e.getResourceType() == ReservationBlockedResourceType.STAFF)
                .map(ReservationBlockedTimeEntity::getResourceId)
                .filter(java.util.Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, String> staffNames = staffIds.isEmpty()
                ? Collections.emptyMap()
                : nameResolverService.resolveUserFullNames(staffIds);

        return entities.stream()
                .map(e -> {
                    BlockedTimeResponse base = reservationMapper.toBlockedTimeResponse(e);
                    String resourceName = e.getResourceType() == ReservationBlockedResourceType.STAFF
                            ? staffNames.get(e.getResourceId())
                            : null;
                    return base.toBuilder()
                            .resource(new BlockedTimeResponse.ResourceDto(
                                    e.getResourceType() != null ? e.getResourceType().name() : null,
                                    e.getResourceId(),
                                    resourceName))
                            .build();
                })
                .toList();
    }
}
