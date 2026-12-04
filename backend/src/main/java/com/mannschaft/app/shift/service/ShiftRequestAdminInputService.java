package com.mannschaft.app.shift.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.shift.ShiftErrorCode;
import com.mannschaft.app.shift.ShiftMapper;
import com.mannschaft.app.shift.ShiftPreference;
import com.mannschaft.app.shift.ShiftRequestInputSource;
import com.mannschaft.app.shift.ShiftScheduleStatus;
import com.mannschaft.app.shift.dto.AdminShiftRequestInputRequest;
import com.mannschaft.app.shift.dto.ShiftRequestResponse;
import com.mannschaft.app.shift.dto.UpdateShiftRequestRequest;
import com.mannschaft.app.shift.entity.ShiftRequestEntity;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.event.ShiftRequestAdminInputEvent;
import com.mannschaft.app.shift.repository.ShiftRequestRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.Optional;

/**
 * シフト管理者によるメンバーのシフト希望の直接入力・変更・削除の <b>トランザクション本体</b>（CMP-261204-2259）。
 *
 * <p>認可（ADMIN・MANAGE_SHIFTS 付き DEPUTY_ADMIN だけ・越境は不在と同一の 404）と対象メンバーの適格性、
 * 監査ログは tx の外の {@link ShiftRequestFacade} が行う。本クラスは shift ドメインの Repository だけに触れ、
 * 認可クラスにも他ドメインの Repository にも依存しない。本人の提出・更新・削除は {@link ShiftRequestService}。</p>
 *
 * <ul>
 *   <li>状態は COLLECTING・ADJUSTING のときだけ可（DRAFT・PUBLISHED・ARCHIVED は 409 {@code SHIFT_012}）。
 *       提出期限は問わない（期限後の調整で管理者が埋めるための機能）。状態遷移には触れない。</li>
 *   <li>希望には「管理者入力」の印（{@code input_source = ADMIN}・操作者・日時）を付ける。
 *       F14.1 の代理入力（{@code is_proxy_input}）とは別の列で、流用しない。</li>
 *   <li>一意性は本人の提出と同じ（枠指定は枠ごと、日単位は日ごとに 1 件。重複は 409 {@code SHIFT_015}）。</li>
 *   <li>確定後に本人へ通知するイベント（{@link ShiftRequestAdminInputEvent}）を publish する。</li>
 *   <li>親スケジュール行の {@code FOR UPDATE} は認可の後（tx の中）で取る。認可の後に親や希望が消えた競合は、
 *       解決時と同じコード（scheduleId 指定は {@code SHIFT_001}、希望 ID 指定は {@code SHIFT_003}）の 404 で DB を変えない。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ShiftRequestAdminInputService {

    private final ShiftRequestRepository requestRepository;
    private final ShiftSlotRepository slotRepository;
    private final ShiftScheduleService scheduleService;
    private final ShiftMapper shiftMapper;
    private final ApplicationEventPublisher eventPublisher;
    @Qualifier("wallClock")
    private final Clock wallClock;

    /**
     * 管理者入力の結果。Facade が tx の外で監査ログを書くための材料を添える。
     *
     * @param response         応答（削除のときは null）
     * @param requestId        希望 ID
     * @param scheduleId       シフト表 ID
     * @param teamId           シフト表のチーム ID（スケジュール実体由来）
     * @param targetUserId     希望の持ち主
     * @param slotId           枠 ID（日単位の希望は null）
     * @param slotDate         希望日
     * @param beforePreference 変更前の希望（新規入力は null）
     * @param afterPreference  変更後の希望（削除は null）
     */
    public record AdminInputResult(ShiftRequestResponse response, Long requestId, Long scheduleId, Long teamId,
                                   Long targetUserId, Long slotId, LocalDate slotDate,
                                   String beforePreference, String afterPreference) { }

    /**
     * メンバーのシフト希望を新規入力する。
     *
     * @param req         入力リクエスト
     * @param adminUserId 操作したシフト管理者
     * @return 結果
     */
    @Transactional
    public AdminInputResult create(AdminShiftRequestInputRequest req, Long adminUserId) {
        // 親スケジュール行のロック兼読み直し（認可の後。不在・論理削除済みなら Facade の解決時と同じ SHIFT_001）。
        ShiftScheduleEntity schedule = scheduleService.findScheduleForUpdateOrThrow(req.getScheduleId());
        validateSlotIdentity(req);
        validateAdminInputStatus(schedule);
        findDuplicate(req).ifPresent(existing -> {
            throw new BusinessException(ShiftErrorCode.REQUEST_ALREADY_EXISTS);
        });

        ShiftPreference preference = EnumInputParser.parse(ShiftPreference.class, req.getPreference(), "preference");
        ShiftRequestEntity entity = ShiftRequestEntity.builder()
                .scheduleId(req.getScheduleId())
                .userId(req.getUserId())
                .slotId(req.getSlotId())
                .slotDate(req.getSlotDate())
                .preference(preference)
                .note(req.getNote())
                .inputSource(ShiftRequestInputSource.ADMIN)
                .adminInputBy(adminUserId)
                .adminInputAt(LocalDateTime.now(wallClock))
                .build();
        // 事前チェックは原子的でない。最後の砦は DB の UNIQUE 制約で、その違反は 409 へ写像する（本人の提出と同じ）。
        try {
            entity = requestRepository.saveAndFlush(entity);
        } catch (DataIntegrityViolationException e) {
            log.info("シフト希望の一意性制約違反（管理者入力・同時提出）: scheduleId={}, userId={}, slotId={}",
                    req.getScheduleId(), req.getUserId(), req.getSlotId());
            throw new BusinessException(ShiftErrorCode.REQUEST_ALREADY_EXISTS);
        }

        publish(entity, schedule, adminUserId, ShiftRequestAdminInputEvent.Action.CREATED);
        log.info("シフト希望の管理者入力（新規）: id={}, scheduleId={}, userId={}, admin={}",
                entity.getId(), req.getScheduleId(), req.getUserId(), adminUserId);
        return new AdminInputResult(shiftMapper.toRequestResponse(entity), entity.getId(), schedule.getId(),
                schedule.getTeamId(), entity.getUserId(), entity.getSlotId(), entity.getSlotDate(),
                null, preference.name());
    }

    /**
     * メンバーのシフト希望を変更する（操作者は持ち主ではない管理者）。
     *
     * @param requestId   希望 ID
     * @param req         更新リクエスト
     * @param adminUserId 操作したシフト管理者
     * @return 結果
     */
    @Transactional
    public AdminInputResult update(Long requestId, UpdateShiftRequestRequest req, Long adminUserId) {
        ShiftRequestEntity entity = findRequestOrThrow(requestId);
        ShiftScheduleEntity schedule = lockParentAndRefresh(entity);
        validateAdminInputStatus(schedule);

        String before = entity.getPreference() == null ? null : entity.getPreference().name();
        ShiftPreference preference = EnumInputParser.parse(ShiftPreference.class, req.getPreference(), "preference");
        entity.updatePreference(preference, req.getNote());
        entity.markAdminInput(adminUserId, LocalDateTime.now(wallClock));
        entity = requestRepository.save(entity);

        publish(entity, schedule, adminUserId, ShiftRequestAdminInputEvent.Action.UPDATED);
        log.info("シフト希望の管理者入力（変更）: id={}, admin={}", requestId, adminUserId);
        return new AdminInputResult(shiftMapper.toRequestResponse(entity), entity.getId(), schedule.getId(),
                schedule.getTeamId(), entity.getUserId(), entity.getSlotId(), entity.getSlotDate(),
                before, preference.name());
    }

    /**
     * メンバーのシフト希望を削除する（操作者は持ち主ではない管理者）。削除理由は {@code ADMIN_DELETED}。
     *
     * @param requestId   希望 ID
     * @param adminUserId 操作したシフト管理者
     * @return 結果（応答本体は null）
     */
    @Transactional
    public AdminInputResult delete(Long requestId, Long adminUserId) {
        ShiftRequestEntity entity = findRequestOrThrow(requestId);
        ShiftScheduleEntity schedule = lockParentAndRefresh(entity);
        validateAdminInputStatus(schedule);

        String before = entity.getPreference() == null ? null : entity.getPreference().name();
        if (requestRepository.softDeleteByIdAsAdmin(requestId, adminUserId, LocalDateTime.now(wallClock)) == 0) {
            throw new BusinessException(ShiftErrorCode.SHIFT_REQUEST_NOT_FOUND);
        }

        publish(entity, schedule, adminUserId, ShiftRequestAdminInputEvent.Action.DELETED);
        log.info("シフト希望の管理者入力（削除）: id={}, admin={}", requestId, adminUserId);
        return new AdminInputResult(null, entity.getId(), schedule.getId(), schedule.getTeamId(),
                entity.getUserId(), entity.getSlotId(), entity.getSlotDate(), before, null);
    }

    private void publish(ShiftRequestEntity entity, ShiftScheduleEntity schedule, Long adminUserId,
                         ShiftRequestAdminInputEvent.Action action) {
        eventPublisher.publishEvent(new ShiftRequestAdminInputEvent(entity.getId(), schedule.getId(),
                schedule.getTeamId(), entity.getUserId(), adminUserId, action, entity.getSlotDate()));
    }

    /** 状態は COLLECTING・ADJUSTING だけ可。それ以外は 409 {@code SHIFT_012}。 */
    private void validateAdminInputStatus(ShiftScheduleEntity schedule) {
        if (schedule.getStatus() != ShiftScheduleStatus.COLLECTING
                && schedule.getStatus() != ShiftScheduleStatus.ADJUSTING) {
            throw new BusinessException(ShiftErrorCode.INVALID_SCHEDULE_STATUS);
        }
    }

    /**
     * {@code slotId} の実体整合（本人の提出と同じ。設計 §11.5.1.1）。不在・他スケジュールの枠は 403
     * {@code SHIFT_019}（存在オラクルにしない）、日付の食い違いは 400 {@code SHIFT_037}。
     */
    private void validateSlotIdentity(AdminShiftRequestInputRequest req) {
        if (req.getSlotId() == null) {
            return;
        }
        ShiftSlotEntity slot = slotRepository.findById(req.getSlotId())
                .orElseThrow(() -> new BusinessException(ShiftErrorCode.ACCESS_DENIED));
        if (!Objects.equals(slot.getScheduleId(), req.getScheduleId())) {
            throw new BusinessException(ShiftErrorCode.ACCESS_DENIED);
        }
        if (!Objects.equals(slot.getSlotDate(), req.getSlotDate())) {
            throw new BusinessException(ShiftErrorCode.REQUEST_SLOT_DATE_MISMATCH);
        }
    }

    /** 枠指定は {@code (scheduleId, userId, slotId)}、日単位は {@code (scheduleId, userId, slotDate)} で重複を引く。 */
    private Optional<ShiftRequestEntity> findDuplicate(AdminShiftRequestInputRequest req) {
        if (req.getSlotId() != null) {
            return requestRepository.findByScheduleIdAndUserIdAndSlotId(
                    req.getScheduleId(), req.getUserId(), req.getSlotId());
        }
        return requestRepository.findByScheduleIdAndUserIdAndSlotIdIsNullAndSlotDate(
                req.getScheduleId(), req.getUserId(), req.getSlotDate());
    }

    /**
     * 親スケジュール行を FOR UPDATE で取り、希望と親を current read で読み直す（{@link ShiftRequestService#updateRequest} と同じ手順）。
     * 認可の後に親や希望が消えた・親が付け替わった場合は {@code SHIFT_003}（404）で DB を変えない。
     */
    private ShiftScheduleEntity lockParentAndRefresh(ShiftRequestEntity entity) {
        Long scheduleId = entity.getScheduleId();
        ShiftScheduleEntity schedule = scheduleService.findScheduleForUpdate(scheduleId)
                .orElseThrow(() -> new BusinessException(ShiftErrorCode.SHIFT_REQUEST_NOT_FOUND));
        try {
            requestRepository.refreshForPreferenceUpdate(schedule, entity);
        } catch (EmptyResultDataAccessException e) {
            throw new BusinessException(ShiftErrorCode.SHIFT_REQUEST_NOT_FOUND);
        }
        if (schedule.getDeletedAt() != null || entity.getDeletedAt() != null
                || !scheduleId.equals(entity.getScheduleId())) {
            throw new BusinessException(ShiftErrorCode.SHIFT_REQUEST_NOT_FOUND);
        }
        return schedule;
    }

    private ShiftRequestEntity findRequestOrThrow(Long id) {
        return requestRepository.findById(id)
                .orElseThrow(() -> new BusinessException(ShiftErrorCode.SHIFT_REQUEST_NOT_FOUND));
    }
}
