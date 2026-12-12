package com.mannschaft.app.parking.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.parking.ParkingErrorCode;
import com.mannschaft.app.parking.ParkingMapper;
import com.mannschaft.app.parking.SpaceType;
import com.mannschaft.app.parking.VisitorReservationStatus;
import com.mannschaft.app.parking.dto.AvailabilityResponse;
import com.mannschaft.app.parking.dto.CreateVisitorReservationRequest;
import com.mannschaft.app.parking.dto.VisitorReservationResponse;
import com.mannschaft.app.parking.entity.ParkingSettingsEntity;
import com.mannschaft.app.parking.entity.ParkingSpaceEntity;
import com.mannschaft.app.parking.entity.ParkingVisitorReservationEntity;
import com.mannschaft.app.parking.repository.ParkingSettingsRepository;
import com.mannschaft.app.parking.repository.ParkingSpaceRepository;
import com.mannschaft.app.parking.repository.ParkingVisitorReservationRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 来場者予約サービス。予約の作成・承認・拒否・チェックイン・完了・空き確認を担当する。
 *
 * <p>認可根治戦役 Wave2 トランシェ2B: getDetail/approve/reject/checkIn/complete/cancel は
 * これまで {@code findById} でテナント串刺し取得していた（来場者氏名・ナンバープレートPIIが
 * 他スコープから閲覧/操作可能なBOLA）。対象の {@link ParkingVisitorReservationEntity#getSpaceId()}
 * から区画を scope 込みで fetch し、entity 由来の scopeType/scopeId で認可する。
 * 閲覧（一覧・詳細）は Controller の requireScopeMember と閲覧範囲（CMP-261202-0039: ADMIN / MANAGE_PARKING 保有者は全件、
 * それ以外は本人分のみ）、承認/拒否は ADMIN または MANAGE_PARKING 保有者のみ
 * （CMP-261209-0439。判定は D-3T 回避のため入口の {@link ParkingApplicationAccessPolicy#canManage} が行い、
 * 結果を {@code canManage} で受ける）、チェックイン/完了は加えて予約者本人にも許可する（スコープ設定
 * {@code visitorSelfCheckInAllowed} で受付・管理者に絞れる。CMP-261209-0440）、
 * cancel は予約者本人（{@code reservedBy}）によるセルフキャンセルを F09.3 のキャンセルポリシーの範囲で許容し、
 * 他人の予約の取消は ADMIN または MANAGE_PARKING 保有者に限る（それ以外には存在秘匿の 404。CMP-261209-0503）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ParkingVisitorReservationService {

    private final ParkingVisitorReservationRepository reservationRepository;
    private final ParkingSpaceRepository spaceRepository;
    private final ParkingSettingsRepository settingsRepository;
    private final ParkingMapper parkingMapper;

    @Qualifier("wallClock")
    private final Clock wallClock;

    private static final List<VisitorReservationStatus> EXCLUDE_STATUSES = List.of(
            VisitorReservationStatus.CANCELLED, VisitorReservationStatus.REJECTED, VisitorReservationStatus.NO_SHOW);

    /** 取消できる状態（F09.3 キャンセルポリシー。それ以外の COMPLETED / NO_SHOW / REJECTED / CANCELLED は 409。CMP-261209-0503）。 */
    private static final Set<VisitorReservationStatus> CANCELLABLE_STATUSES = Set.of(
            VisitorReservationStatus.PENDING_APPROVAL, VisitorReservationStatus.CONFIRMED,
            VisitorReservationStatus.CHECKED_IN);

    /** 予約者本人が CONFIRMED の予約を取り消せる期限（予約開始のこの時間前まで。F09.3 の設計判断でハードコード）。 */
    private static final Duration SELF_CANCEL_DEADLINE = Duration.ofHours(24);

    /**
     * 予約一覧をページング取得する。
     *
     * <p>CMP-261202-0039: 全件を閲覧できるのは ADMIN または MANAGE_PARKING 保有者のみ（F09.3）。
     * 判定は D-3T 回避のため入口で {@link ParkingApplicationAccessPolicy#canViewAll} が行い、結果を {@code viewAll} で受ける。
     * それ以外（一般メンバー・権限なし DEPUTY_ADMIN 等）は DB で予約者本人（reserved_by）に絞るため、
     * {@code meta.total}/{@code totalPages} も絞り込み後の件数になる（他人の予約数が漏れない）。
     * 呼び出し側（Controller）は事前にスコープ所属（{@code requireScopeMember}）を検証すること。</p>
     *
     * @param spaceIds 対象スコープの区画 ID
     * @param currentUserId 操作ユーザー（本人絞り込みに使う）
     * @param viewAll 全件閲覧可か（false は本人分のみ）
     * @param date 予約日（未指定は null）
     */
    public Page<VisitorReservationResponse> list(List<Long> spaceIds, Long currentUserId, boolean viewAll,
                                                 LocalDate date, Pageable pageable) {
        if (spaceIds.isEmpty()) {
            return Page.empty(pageable);
        }
        Page<ParkingVisitorReservationEntity> page;
        if (viewAll) {
            page = date != null
                    ? reservationRepository.findBySpaceIdInAndReservedDate(spaceIds, date, pageable)
                    : reservationRepository.findBySpaceIdIn(spaceIds, pageable);
        } else {
            page = date != null
                    ? reservationRepository.findBySpaceIdInAndReservedDateAndReservedBy(spaceIds, date, currentUserId, pageable)
                    : reservationRepository.findBySpaceIdInAndReservedBy(spaceIds, currentUserId, pageable);
        }
        return page.map(parkingMapper::toVisitorReservationResponse);
    }

    /**
     * 予約詳細を取得する。
     *
     * <p>CMP-261202-0039: 全件閲覧できない利用者（{@code viewAll=false}）が他人の予約を引いた場合は、
     * 存在しない ID と同じ {@code VISITOR_RESERVATION_NOT_FOUND}（404）を返す（存在秘匿）。
     * スコープ所属は呼び出し側（Controller）の {@code requireScopeMember} が検証済みであること。</p>
     *
     * @param viewAll 全件閲覧可か（{@link ParkingApplicationAccessPolicy#canViewAll} の結果）
     */
    public VisitorReservationResponse getDetail(String scopeType, Long scopeId, Long id, Long currentUserId,
                                                boolean viewAll) {
        ParkingVisitorReservationEntity entity = findScopeReservationOrThrow(scopeType, scopeId, id);
        if (!viewAll && !entity.getReservedBy().equals(currentUserId)) {
            throw new BusinessException(ParkingErrorCode.VISITOR_RESERVATION_NOT_FOUND);
        }
        return parkingMapper.toVisitorReservationResponse(entity);
    }

    /**
     * 予約を作成する。
     */
    @Transactional
    public VisitorReservationResponse create(String scopeType, Long scopeId, Long userId,
                                              CreateVisitorReservationRequest request) {
        ParkingSpaceEntity space = spaceRepository.findByIdAndScopeTypeAndScopeId(request.getSpaceId(), scopeType, scopeId)
                .orElseThrow(() -> new BusinessException(ParkingErrorCode.SPACE_NOT_FOUND));
        ParkingSettingsEntity settings = settingsRepository.findByScopeTypeAndScopeId(scopeType, scopeId)
                .orElseGet(() -> ParkingSettingsEntity.builder().scopeType(scopeType).scopeId(scopeId).build());

        // 日数チェック
        long daysAhead = java.time.temporal.ChronoUnit.DAYS.between(
                LocalDate.now(wallClock), request.getReservedDate());
        if (daysAhead > settings.getVisitorReservationMaxDaysAhead()) {
            throw new BusinessException(ParkingErrorCode.VISITOR_RESERVATION_DATE_OUT_OF_RANGE);
        }

        // 30分スロットバリデーション
        validateTimeSlot(request.getTimeFrom(), request.getTimeTo());

        // 1日あたり上限チェック
        long todayCount = reservationRepository.countByReservedByAndReservedDateAndStatusNotIn(
                userId, request.getReservedDate(), EXCLUDE_STATUSES);
        if (todayCount >= settings.getMaxVisitorReservationsPerDay()) {
            throw new BusinessException(ParkingErrorCode.VISITOR_RESERVATION_LIMIT);
        }

        // 時間帯重複チェック
        List<ParkingVisitorReservationEntity> existing = reservationRepository
                .findBySpaceIdAndReservedDateAndStatusNotIn(request.getSpaceId(), request.getReservedDate(), EXCLUDE_STATUSES);
        boolean overlap = existing.stream().anyMatch(r ->
                request.getTimeFrom().isBefore(r.getTimeTo()) && request.getTimeTo().isAfter(r.getTimeFrom()));
        if (overlap) {
            throw new BusinessException(ParkingErrorCode.TIME_SLOT_CONFLICT);
        }

        VisitorReservationStatus initialStatus = Boolean.TRUE.equals(settings.getVisitorReservationRequiresApproval())
                ? VisitorReservationStatus.PENDING_APPROVAL
                : VisitorReservationStatus.CONFIRMED;

        ParkingVisitorReservationEntity entity = ParkingVisitorReservationEntity.builder()
                .spaceId(space.getId())
                .reservedBy(userId)
                .visitorName(request.getVisitorName())
                .visitorPlateNumber(request.getVisitorPlateNumber())
                .reservedDate(request.getReservedDate())
                .timeFrom(request.getTimeFrom())
                .timeTo(request.getTimeTo())
                .purpose(request.getPurpose())
                .status(initialStatus)
                .build();
        ParkingVisitorReservationEntity saved = reservationRepository.save(entity);
        log.info("来場者予約作成: spaceId={}, date={}", request.getSpaceId(), request.getReservedDate());
        return parkingMapper.toVisitorReservationResponse(saved);
    }

    /**
     * 予約を承認する（ADMIN または MANAGE_PARKING 保有者のみ）。
     *
     * <p>自己承認の制限（2026-12-09 マスター裁定・CMP-261209-0947）: 予約者本人による承認は、同じスコープに
     * 本人以外の承認権限者がいれば 403（{@code PARKING_036}）。本人しかいなければ従来どおり承認できる。
     * 判定順は 権限（403 {@code COMMON_002}）→ スコープ内の予約の存在（404 {@code PARKING_006}）→
     * 自己承認（403 {@code PARKING_036}）→ 状態（409 {@code PARKING_023}）。</p>
     *
     * @param canManage           操作権限の有無（{@link ParkingApplicationAccessPolicy#canManage} の結果）
     * @param otherManagerExists  本人以外の承認権限者の有無（{@link ParkingApplicationAccessPolicy#hasOtherManager} の結果）
     */
    @Transactional
    public VisitorReservationResponse approve(String scopeType, Long scopeId, Long id, Long approvedBy,
                                              boolean canManage, boolean otherManagerExists) {
        requireManage(canManage);
        ParkingVisitorReservationEntity entity = findScopeReservationOrThrow(scopeType, scopeId, id);
        if (otherManagerExists && entity.getReservedBy().equals(approvedBy)) {
            throw new BusinessException(ParkingErrorCode.VISITOR_SELF_APPROVAL_FORBIDDEN);
        }
        if (entity.getStatus() != VisitorReservationStatus.PENDING_APPROVAL) {
            throw new BusinessException(ParkingErrorCode.INVALID_VISITOR_STATUS);
        }
        entity.approve(approvedBy);
        ParkingVisitorReservationEntity saved = reservationRepository.save(entity);
        log.info("来場者予約承認: id={}", id);
        return parkingMapper.toVisitorReservationResponse(saved);
    }

    /**
     * 予約を拒否する（ADMIN または MANAGE_PARKING 保有者のみ）。
     *
     * @param canManage 操作権限の有無（{@link ParkingApplicationAccessPolicy#canManage} の結果）
     */
    @Transactional
    public VisitorReservationResponse reject(String scopeType, Long scopeId, Long id, Long approvedBy, String adminComment,
                                             boolean canManage) {
        requireManage(canManage);
        ParkingVisitorReservationEntity entity = findScopeReservationOrThrow(scopeType, scopeId, id);
        if (entity.getStatus() != VisitorReservationStatus.PENDING_APPROVAL) {
            throw new BusinessException(ParkingErrorCode.INVALID_VISITOR_STATUS);
        }
        entity.reject(approvedBy, adminComment);
        ParkingVisitorReservationEntity saved = reservationRepository.save(entity);
        log.info("来場者予約拒否: id={}", id);
        return parkingMapper.toVisitorReservationResponse(saved);
    }

    /**
     * チェックインする（ADMIN・MANAGE_PARKING 保有者、または設定で許可されていれば予約者本人。CMP-261209-0440）。
     *
     * @param currentUserId 操作ユーザー（予約者本人かの判定に使う）
     * @param canManage 操作権限の有無（{@link ParkingApplicationAccessPolicy#canManage} の結果）
     */
    @Transactional
    public VisitorReservationResponse checkIn(String scopeType, Long scopeId, Long id, Long currentUserId,
                                              boolean canManage) {
        ParkingVisitorReservationEntity entity = findOperableReservationOrThrow(scopeType, scopeId, id, currentUserId,
                canManage);
        if (entity.getStatus() != VisitorReservationStatus.CONFIRMED) {
            throw new BusinessException(ParkingErrorCode.INVALID_VISITOR_STATUS);
        }
        entity.checkIn();
        ParkingVisitorReservationEntity saved = reservationRepository.save(entity);
        log.info("来場者チェックイン: id={}", id);
        return parkingMapper.toVisitorReservationResponse(saved);
    }

    /**
     * 完了にする（ADMIN・MANAGE_PARKING 保有者、または設定で許可されていれば予約者本人。CMP-261209-0440）。
     *
     * @param currentUserId 操作ユーザー（予約者本人かの判定に使う）
     * @param canManage 操作権限の有無（{@link ParkingApplicationAccessPolicy#canManage} の結果）
     */
    @Transactional
    public VisitorReservationResponse complete(String scopeType, Long scopeId, Long id, Long currentUserId,
                                               boolean canManage) {
        ParkingVisitorReservationEntity entity = findOperableReservationOrThrow(scopeType, scopeId, id, currentUserId,
                canManage);
        if (entity.getStatus() != VisitorReservationStatus.CHECKED_IN) {
            throw new BusinessException(ParkingErrorCode.INVALID_VISITOR_STATUS);
        }
        entity.complete();
        ParkingVisitorReservationEntity saved = reservationRepository.save(entity);
        log.info("来場者予約完了: id={}", id);
        return parkingMapper.toVisitorReservationResponse(saved);
    }

    /**
     * 予約をキャンセルする（F09.3 キャンセルポリシー。CMP-261209-0503）。
     *
     * <p>ポリシー表の「ADMIN」は、承認・却下と同じく ADMIN または MANAGE_PARKING 保有者（{@code canManage}）。
     * 判定は D-3T 回避のため入口の {@link ParkingApplicationAccessPolicy#canManage} が行い、結果を {@code canManage} で受ける。</p>
     * <ol>
     *   <li>予約が存在しない・他スコープは {@code VISITOR_RESERVATION_NOT_FOUND}（404）。</li>
     *   <li>他人の予約は {@code canManage} が無ければ、存在しない ID と同じ {@code VISITOR_RESERVATION_NOT_FOUND}（404）。
     *       状態も存在も明かさない（チェックイン・完了と同じ存在秘匿。ユーザー決定 2026-12-11）。</li>
     *   <li>{@code COMPLETED} / {@code NO_SHOW} / {@code REJECTED} / {@code CANCELLED} は誰でも
     *       {@code INVALID_VISITOR_STATUS}（409）。</li>
     *   <li>管理権限の無い予約者本人は、{@code PENDING_APPROVAL} と、予約開始の24時間前より前の {@code CONFIRMED} だけ取り消せる。
     *       24時間以内の {@code CONFIRMED} と {@code CHECKED_IN} は {@code VISITOR_CANCEL_MANAGER_ONLY}（403）。</li>
     * </ol>
     *
     * @param currentUserId 操作ユーザー（予約者本人かの判定に使う）
     * @param canManage 操作権限の有無（{@link ParkingApplicationAccessPolicy#canManage} の結果）
     */
    @Transactional
    public void cancel(String scopeType, Long scopeId, Long id, Long currentUserId, boolean canManage) {
        ParkingVisitorReservationEntity entity = findScopeReservationOrThrow(scopeType, scopeId, id);
        if (!canManage && !entity.getReservedBy().equals(currentUserId)) {
            throw new BusinessException(ParkingErrorCode.VISITOR_RESERVATION_NOT_FOUND);
        }
        VisitorReservationStatus status = entity.getStatus();
        if (!CANCELLABLE_STATUSES.contains(status)) {
            throw new BusinessException(ParkingErrorCode.INVALID_VISITOR_STATUS);
        }
        if (!canManage && !selfCancellable(entity)) {
            throw new BusinessException(ParkingErrorCode.VISITOR_CANCEL_MANAGER_ONLY);
        }
        entity.cancel();
        reservationRepository.save(entity);
        log.info("来場者予約キャンセル: id={}", id);
    }

    /**
     * 予約者本人が取り消せる状態か（キャンセルポリシー）。{@code PENDING_APPROVAL} は無条件、
     * {@code CONFIRMED} は予約開始（予約日＋開始時刻。起点はユーザー決定 2026-12-11）まで24時間より長く残っているときだけ。
     * {@code CHECKED_IN} は不可。
     */
    private boolean selfCancellable(ParkingVisitorReservationEntity entity) {
        return switch (entity.getStatus()) {
            case PENDING_APPROVAL -> true;
            case CONFIRMED -> LocalDateTime.now(wallClock)
                    .isBefore(entity.getReservedDate().atTime(entity.getTimeFrom()).minus(SELF_CANCEL_DEADLINE));
            default -> false;
        };
    }

    /**
     * 承認・却下の権限を要求する（CMP-261209-0439）。非該当は 403（COMMON_002）。
     * 予約 ID の存在を問わず同じ 403 にするため、予約の取得より前に呼ぶ（存在オラクルを作らない）。
     */
    private static void requireManage(boolean canManage) {
        if (!canManage) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * 時刻が30分単位であることを検証する。
     */
    private void validateTimeSlot(LocalTime timeFrom, LocalTime timeTo) {
        if (timeFrom.getMinute() % 30 != 0 || timeTo.getMinute() % 30 != 0) {
            throw new BusinessException(ParkingErrorCode.INVALID_TIME_SLOT);
        }
        if (!timeTo.isAfter(timeFrom)) {
            throw new BusinessException(ParkingErrorCode.INVALID_TIME_SLOT);
        }
    }

    /**
     * 指定日の来場者用区画の空き状況を取得する。
     */
    public AvailabilityResponse getAvailability(String scopeType, Long scopeId, LocalDate date) {
        List<ParkingSpaceEntity> visitorSpaces = spaceRepository.findByScopeTypeAndScopeIdAndSpaceType(
                scopeType, scopeId, SpaceType.VISITOR, Pageable.unpaged()).getContent();
        List<Long> visitorSpaceIds = visitorSpaces.stream().map(ParkingSpaceEntity::getId).toList();

        List<ParkingVisitorReservationEntity> reservations = visitorSpaceIds.isEmpty()
                ? List.of()
                : reservationRepository.findBySpaceIdInAndReservedDateAndStatusNotIn(visitorSpaceIds, date, EXCLUDE_STATUSES);

        Set<Long> reservedSpaceIds = new java.util.HashSet<>();
        reservations.forEach(r -> reservedSpaceIds.add(r.getSpaceId()));

        List<AvailabilityResponse.SpaceAvailability> spaces = new ArrayList<>();
        for (ParkingSpaceEntity space : visitorSpaces) {
            spaces.add(new AvailabilityResponse.SpaceAvailability(
                    space.getId(), space.getSpaceNumber(), !reservedSpaceIds.contains(space.getId())));
        }
        return new AvailabilityResponse(date, spaces);
    }

    /**
     * チェックイン・完了の対象予約を、操作者の権限に応じて取得する（CMP-261209-0440）。
     *
     * <ol>
     *   <li>{@code canManage=true}（ADMIN / MANAGE_PARKING 保有者）は他人の予約も操作できる。</li>
     *   <li>それ以外は予約者本人の予約だけが対象。存在しない・他スコープ・他人の予約は区別せず
     *       {@code VISITOR_RESERVATION_NOT_FOUND}（404）にする（詳細取得と同じ存在秘匿）。</li>
     *   <li>本人の予約でも、スコープの設定 {@code visitorSelfCheckInAllowed=false} なら
     *       {@code VISITOR_SELF_CHECK_IN_DISABLED}（403）。設定が未作成なら既定の true として扱う。</li>
     * </ol>
     * 状態の検証は呼び出し側が行う（権限・存在の判定の後）。
     */
    private ParkingVisitorReservationEntity findOperableReservationOrThrow(String scopeType, Long scopeId, Long id,
                                                                          Long currentUserId, boolean canManage) {
        ParkingVisitorReservationEntity entity = findScopeReservationOrThrow(scopeType, scopeId, id);
        if (canManage) {
            return entity;
        }
        if (!entity.getReservedBy().equals(currentUserId)) {
            throw new BusinessException(ParkingErrorCode.VISITOR_RESERVATION_NOT_FOUND);
        }
        boolean selfAllowed = settingsRepository.findByScopeTypeAndScopeId(scopeType, scopeId)
                .map(ParkingSettingsEntity::getVisitorSelfCheckInAllowed)
                .map(Boolean.TRUE::equals)
                .orElse(true);
        if (!selfAllowed) {
            throw new BusinessException(ParkingErrorCode.VISITOR_SELF_CHECK_IN_DISABLED);
        }
        return entity;
    }

    /**
     * 対象予約を scope 込みで取得する（他スコープの予約へのBOLA・PII越境防止）。
     *
     * <p>予約自体は scopeType/scopeId を保持しないため、紐づく区画を経由して
     * 対象スコープに属するかを検証する。区画がスコープ外、または予約自体が
     * 見つからない場合は同一の {@code VISITOR_RESERVATION_NOT_FOUND} を返し存在秘匿する。</p>
     */
    private ParkingVisitorReservationEntity findScopeReservationOrThrow(String scopeType, Long scopeId, Long id) {
        ParkingVisitorReservationEntity entity = reservationRepository.findById(id)
                .orElseThrow(() -> new BusinessException(ParkingErrorCode.VISITOR_RESERVATION_NOT_FOUND));
        spaceRepository.findByIdAndScopeTypeAndScopeId(entity.getSpaceId(), scopeType, scopeId)
                .orElseThrow(() -> new BusinessException(ParkingErrorCode.VISITOR_RESERVATION_NOT_FOUND));
        return entity;
    }
}
