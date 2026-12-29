package com.mannschaft.app.shift.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.shift.ShiftAssignedUserIds;
import com.mannschaft.app.shift.ShiftScheduleStatus;
import com.mannschaft.app.shift.ShiftAssignmentStatus;
import com.mannschaft.app.shift.ShiftErrorCode;
import com.mannschaft.app.shift.dto.BulkCreateShiftSlotRequest;
import com.mannschaft.app.shift.dto.CreateShiftSlotRequest;
import com.mannschaft.app.shift.ShiftAssignmentOverlapException;
import com.mannschaft.app.shift.event.ShiftAssignmentAddedEvent;
import com.mannschaft.app.shift.event.ShiftAssignmentRemovedEvent;
import com.mannschaft.app.shift.dto.ShiftSlotResponse;
import com.mannschaft.app.shift.dto.SlotAssignmentMoveRequest;
import com.mannschaft.app.shift.dto.SlotAssignmentMoveResponse;
import com.mannschaft.app.shift.dto.SlotAssignmentPatchRequest;
import com.mannschaft.app.shift.dto.UpdateShiftSlotRequest;
import com.mannschaft.app.shift.entity.ShiftAssignmentEntity;
import com.mannschaft.app.shift.entity.ShiftPositionEntity;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.repository.ShiftAssignmentRepository;
import com.mannschaft.app.shift.repository.ShiftPositionRepository;
import com.mannschaft.app.shift.repository.ShiftRequestRepository;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityNotFoundException;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * シフト枠サービス（<b>トランザクション本体</b>）。シフト枠のCRUD・一括操作を担当する。
 *
 * <p><b>認可はここに無い（CMP-260923-0954 W6a）:</b> 認可（per-scope・存在オラクル対策・SYSTEM_ADMIN の扱い）は
 * トランザクションの外の {@link ShiftSlotFacade} が行う。本クラスは {@code AccessControlService}・
 * {@code ScopeConcealingAccessGate} に<b>クラスごと依存しない</b>（クラスに {@code @Transactional} があると
 * 認可用の private メソッド・ラムダまで D-3T の入口に数えられるため）。</p>
 *
 * <p><b>scope の解決と読み直し:</b> Facade は認可の前に {@link #resolveScheduleScope} /
 * {@link #resolveSlotTeamId}（readOnly・自ドメインのみ・FOR UPDATE なし）で所属チームを読み、認可の後に
 * 書き込み・参照の tx 本体を呼ぶ。書き込みは tx の中で<b>親スケジュールを {@code findByIdForUpdate} で
 * 読み直してロックし</b>（親削除と子の作成・更新を直列化。ロックは認可の後なので部外者は他チームの行を
 * 掴めない＝K6）、不在・論理削除済みなら<b>対象リソースの不在コード</b>へ揃える（スケジュール起点の
 * 作成は {@code SHIFT_001}、枠起点の更新・割当・削除は親だけが論理削除済みでも {@code SHIFT_002}＝K5）。</p>
 *
 * <p>閲覧の可視性（未公開の秘匿・割当のマスク）は認可の結果（管理者側かどうか）に依存するため、Facade が判定した
 * {@code privileged} の真偽を引数で受け取り、tx の中の最新の状態で再判定する。呼び出し元は Facade のみ。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ShiftSlotService {

    private final ShiftSlotRepository slotRepository;
    private final ScopeLifecycleLockService scopeLifecycleLockService;
    private final ShiftPositionRepository positionRepository;
    private final ShiftScheduleRepository scheduleRepository;
    private final ShiftPublicationReservationService publicationReservations;
    /** 手動割当の操作履歴（誰がいつ割り当て・解除したか）を記録するための履歴表。 */
    private final ShiftAssignmentRepository assignmentRepository;
    private final ShiftRequestRepository requestRepository;
    private final EntityManager entityManager;
    /** 割当解除の後始末（予算消化・個人 ToDo の取消）を、コミット後に走らせるためのイベント発行。 */
    private final ApplicationEventPublisher eventPublisher;

    // ═════════════════════════════════════════════════════════════════════
    // scope 解決（Facade が認可の前に呼ぶ readOnly の素の読み取り。戻り値は record で Entity は返さない）
    // ═════════════════════════════════════════════════════════════════════

    /**
     * スケジュール ID から scope（所属チーム ID・公開状態）を解決する。
     * 不在・論理削除済みは {@code SHIFT_001}（404）。
     *
     * @param scheduleId スケジュール ID
     * @return scope
     */
    public ShiftScheduleScope resolveScheduleScope(Long scheduleId) {
        ShiftScheduleEntity schedule = scheduleRepository.findById(scheduleId)
                .orElseThrow(() -> new BusinessException(ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND));
        return new ShiftScheduleScope(
                schedule.getId(), schedule.getTeamId(), schedule.getStatus(),
                schedule.getPublishedAt() != null);
    }

    /**
     * 枠 ID から所属チーム ID を解決する（枠 → 親スケジュール → チーム）。
     *
     * <p>枠が不在、または親スケジュールが不在（論理削除済み）のとき、<b>どちらも {@code SHIFT_002}（404）</b>
     * に揃える（K5: 枠起点の EP は対象リソース＝枠の不在コードで返す。親だけ削除済みでも割れない）。</p>
     *
     * @param slotId 枠 ID
     * @return 所属チーム ID
     */
    public Long resolveSlotTeamId(Long slotId) {
        ShiftSlotEntity slot = findSlotOrThrow(slotId);
        return scheduleRepository.findById(slot.getScheduleId())
                .orElseThrow(() -> new BusinessException(ShiftErrorCode.SHIFT_SLOT_NOT_FOUND))
                .getTeamId();
    }

    /**
     * スケジュールのシフト枠一覧を取得する。
     *
     * <p>tx の中で親スケジュールを読み直し、未公開（{@code DRAFT} / {@code ARCHIVED} かつ {@code publishedAt} が
     * NULL）は管理者側（{@code privileged}）以外に 404、{@code COLLECTING} / {@code ADJUSTING} は割当だけを伏せる
     * （CMP-260826-2127 / AC-3・AC-4。判定は {@link ShiftScheduleVisibilityPolicy} に閉じる）。</p>
     *
     * @param scheduleId スケジュールID
     * @param privileged 管理者側（SYSTEM_ADMIN または当該チームの ADMIN 以上）なら true
     * @return シフト枠一覧
     */
    public List<ShiftSlotResponse> listSlots(Long scheduleId, boolean privileged) {
        ShiftScheduleEntity schedule = scheduleRepository.findById(scheduleId)
                .orElseThrow(() -> new BusinessException(ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND));
        boolean masked = false;
        if (!privileged) {
            ShiftScheduleVisibilityPolicy.Visibility visibility = ShiftScheduleVisibilityPolicy
                    .classify(schedule.getStatus(), schedule.getPublishedAt());
            if (visibility.isHidden()) {
                throw new BusinessException(ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
            }
            masked = visibility.isAssignmentMasked();
        }
        List<ShiftSlotEntity> entities = slotRepository.findByScheduleIdOrderBySlotDateAscStartTimeAsc(scheduleId);
        final boolean maskAssignments = masked;
        // ポジション名は枠ごとに引かず一括取得する（CMP-261005-2105 AC-20。枠数に比例した SELECT を出さない）
        Map<Long, String> positionNames = loadPositionNames(entities, schedule.getTeamId());
        return entities.stream()
                .map(e -> applyMask(toSlotResponse(e, positionNames), maskAssignments))
                .toList();
    }

    /**
     * シフト枠を作成する。
     *
     * @param scheduleId スケジュールID
     * @param req        作成リクエスト
     * @return 作成されたシフト枠
     */
    @Transactional
    public ShiftSlotResponse createSlot(Long scheduleId, CreateShiftSlotRequest req, Long expectedTeamId, long expectedGeneration) {
        scopeLifecycleLockService.lockAndCheckGeneration(ScopeLifecycleKind.TEAM, expectedTeamId,
                expectedGeneration, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
        ShiftScheduleEntity parent = lockExpectedParentForUpdate(scheduleId, expectedTeamId, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
        // 枠時刻の検証（設計 F03.5 §11.2.5・単一の検証点）。
        ShiftSlotTimeValidator.validateTimeRange(
                req.getStartTime(), req.getEndTime(), req.endsNextDayOrFalse());
        requirePositionsInTeam(parent.getTeamId(), java.util.Collections.singletonList(req.getPositionId()));
        ShiftSlotEntity entity = ShiftSlotEntity.builder()
                .scheduleId(scheduleId)
                .slotDate(req.getSlotDate())
                .startTime(req.getStartTime())
                .endTime(req.getEndTime())
                .positionId(req.getPositionId())
                .requiredCount(req.getRequiredCount() != null ? req.getRequiredCount() : 1)
                .note(req.getNote())
                .endsNextDay(req.endsNextDayOrFalse())
                .build();

        entity = slotRepository.save(entity);
        log.info("シフト枠作成: id={}, scheduleId={}", entity.getId(), scheduleId);
        return toSlotResponse(entity, parent.getTeamId());
    }

    /**
     * シフト枠を一括作成する。
     *
     * @param scheduleId スケジュールID
     * @param req        一括作成リクエスト
     * @return 作成されたシフト枠一覧
     */
    @Transactional
    public List<ShiftSlotResponse> bulkCreateSlots(Long scheduleId, BulkCreateShiftSlotRequest req, Long expectedTeamId, long expectedGeneration) {
        scopeLifecycleLockService.lockAndCheckGeneration(ScopeLifecycleKind.TEAM, expectedTeamId,
                expectedGeneration, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
        ShiftScheduleEntity parent = lockExpectedParentForUpdate(scheduleId, expectedTeamId, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
        // 一括作成も単体作成と同じ検証点を通す（1 件でも不正ならトランザクションごと拒否）。
        req.getSlots().forEach(slotReq -> ShiftSlotTimeValidator.validateTimeRange(
                slotReq.getStartTime(), slotReq.getEndTime(), slotReq.endsNextDayOrFalse()));
        requirePositionsInTeam(parent.getTeamId(),
                req.getSlots().stream().map(CreateShiftSlotRequest::getPositionId).toList());
        List<ShiftSlotEntity> entities = req.getSlots().stream()
                .map(slotReq -> (ShiftSlotEntity) ShiftSlotEntity.builder()
                        .scheduleId(scheduleId)
                        .slotDate(slotReq.getSlotDate())
                        .startTime(slotReq.getStartTime())
                        .endTime(slotReq.getEndTime())
                        .positionId(slotReq.getPositionId())
                        .requiredCount(slotReq.getRequiredCount() != null ? slotReq.getRequiredCount() : 1)
                        .note(slotReq.getNote())
                        .endsNextDay(slotReq.endsNextDayOrFalse())
                        .build())
                .toList();

        entities = slotRepository.saveAll(entities);
        log.info("シフト枠一括作成: scheduleId={}, count={}", scheduleId, entities.size());
        Map<Long, String> positionNames = loadPositionNames(entities, parent.getTeamId());
        return entities.stream().map(e -> toSlotResponse(e, positionNames)).toList();
    }

    /**
     * シフト枠を更新する。
     *
     * @param slotId シフト枠ID
     * @param req    更新リクエスト
     * @param userId 操作者ユーザーID
     * @param newAssigneeGuard 割当を置換する更新で、<b>親ロック・枠ロック後の現在の割当</b>に無い人（新たに入る人）を
     *                         渡して検査させる関数（不適格なら例外を投げる）。所属の判定は認可と同じく
     *                         {@code AccessControlService} を持つ Facade 側にあり、本クラスは依存しない。差分を
     *                         ロック後の値で求めるのは、並行する removeUserIds で外れたばかりの不適格者が
     *                         古い一覧との比較で「既存」扱いになり無検査で書き戻されるのを防ぐため（CMP-261123-1821）
     * @return 更新されたシフト枠
     */
    @Transactional
    public ShiftSlotResponse updateSlot(Long slotId, UpdateShiftSlotRequest req, Long userId,
                                        Consumer<List<Long>> newAssigneeGuard, Long expectedTeamId, long expectedGeneration) {
        scopeLifecycleLockService.lockAndCheckGeneration(ScopeLifecycleKind.TEAM, expectedTeamId,
                expectedGeneration, ShiftErrorCode.SHIFT_SLOT_NOT_FOUND);
        ShiftSlotEntity entity = findSlotOrThrow(slotId);
        Long scheduleId = entity.getScheduleId();
        ShiftScheduleEntity parent = lockExpectedParentForUpdate(scheduleId, expectedTeamId, ShiftErrorCode.SHIFT_SLOT_NOT_FOUND);
        // 先読みした managed entity は親ロック待機中に古くなる。ロック順は親→枠で統一する。
        try {
            entityManager.refresh(entity, LockModeType.PESSIMISTIC_WRITE);
        } catch (EntityNotFoundException e) {
            throw new BusinessException(ShiftErrorCode.SHIFT_SLOT_NOT_FOUND);
        }
        if (entity.getDeletedAt() != null || !scheduleId.equals(entity.getScheduleId())) {
            throw new BusinessException(ShiftErrorCode.SHIFT_SLOT_NOT_FOUND);
        }

        // 枠時刻の検証（設計 F03.5 §11.2.5）。部分更新のため、リクエストで指定されなかった側は
        // 既存値と合成して検証する。時刻・日跨ぎのいずれも指定されていない更新（note のみ等）は
        // 検証しない — 既存の不正時刻行を理由に拒否しないための後方互換（§11.2.5「書き込み時のみ検証」）。
        if (req.getStartTime() != null || req.getEndTime() != null || req.getEndsNextDay() != null) {
            ShiftSlotTimeValidator.validateTimeRange(
                    req.getStartTime() != null ? req.getStartTime() : entity.getStartTime(),
                    req.getEndTime() != null ? req.getEndTime() : entity.getEndTime(),
                    req.getEndsNextDay() != null ? req.getEndsNextDay() : entity.isEndsNextDay());
        }

        // ポジションの変更はスケジュールの所属チームのものに限る（他チームのポジション ID は存在しない ID と同じ 404）
        requirePositionsInTeam(parent.getTeamId(), java.util.Collections.singletonList(req.getPositionId()));

        // 履歴記録のため更新前の割当を控える（CMP-260908-2117）。親・枠のロック取得後の現在値。
        List<Long> before = deserializeUserIds(entity.getAssignedUserIds());
        if (req.getAssignedUserIds() != null) {
            newAssigneeGuard.accept(req.getAssignedUserIds().stream().filter(id -> !before.contains(id)).toList());
        }

        // 重なり判定（CMP-261125-2115・E3/E4）。applyUpdate・moveLiveSlotRequests より前に、変更後の値で判定する
        // （後に置くと、判定用の読み取りの自動 flush で UPDATE が先に走り、拒否しても保存されてしまう）。
        //  - 割当を置換するとき: 新しく入る人
        //  - 日付・時刻・日跨ぎを変えるとき: 変更後に枠にいる全員（もともといる人も、変更後の時刻で）
        //  - note だけの更新・既存の重なりが残る人だけの置換は判定しない（既存の重なりを理由に止めない）
        guardUpdatedSlotInputs(entity, req, before);

        if (req.getSlotDate() != null && !req.getSlotDate().equals(entity.getSlotDate())) {
            if (!Boolean.TRUE.equals(req.getMoveRequestsConfirmed())
                    && requestRepository.findLiveIdBySlotForUpdate(scheduleId, slotId).isPresent()) {
                throw new BusinessException(ShiftErrorCode.REQUEST_DATE_MOVE_CONFIRMATION_REQUIRED);
            }
            // 枠を変更する前に一括更新する。後続の枠保存・flush が失敗すれば希望も同じ TX で戻る。
            requestRepository.moveLiveSlotRequests(scheduleId, slotId, req.getSlotDate());
        }

        // managed entity を直接ミューテート（toBuilder().build() でなくドメインメソッドで更新）。
        // ShiftSlotEntity は @Builder(toBuilder=true) / @SuperBuilder でない / BaseEntity継承(自前id無)
        // の3条件が揃うため、toBuilder().build()→save では id=null の新インスタンスが生成され
        // UPDATE でなく INSERT が走る行重複バグになる。
        entity.applyUpdate(
                req.getSlotDate(),
                req.getStartTime(),
                req.getEndTime(),
                req.getPositionId(),
                req.getRequiredCount(),
                req.getAssignedUserIds() != null ? serializeUserIds(req.getAssignedUserIds()) : null,
                req.getNote(),
                req.getEndsNextDay()
        );

        // 応答に更新後の version を載せるため flush する（CMP-261010-1432 P0）。
        slotRepository.save(entity);
        slotRepository.flush();
        List<Long> afterUpdate = deserializeUserIds(entity.getAssignedUserIds());
        recordAssignmentHistory(entity, before, afterUpdate, userId);
        publishAssignmentRemoved(parent, slotId, before, afterUpdate, userId);
        publishAssignmentAdded(parent, slotId, before, afterUpdate, userId);
        log.info("シフト枠更新: id={}", slotId);
        return toSlotResponse(entity, parent.getTeamId());
    }

    /**
     * スロットの割当ユーザーを差分更新する（楽観ロック付き）。
     *
     * @param slotId  シフト枠ID
     * @param request 差分割当リクエスト
     * @param userId  操作者ユーザーID
     * @return 更新後のシフト枠レスポンス
     */
    @Transactional
    public ShiftSlotResponse patchSlotAssignments(Long slotId, SlotAssignmentPatchRequest request, Long userId, Long expectedTeamId, long expectedGeneration) {
        scopeLifecycleLockService.lockAndCheckGeneration(ScopeLifecycleKind.TEAM, expectedTeamId,
                expectedGeneration, ShiftErrorCode.SHIFT_SLOT_NOT_FOUND);
        ShiftSlotEntity entity = findSlotOrThrow(slotId);
        ShiftScheduleEntity parent = lockExpectedParentForUpdate(entity.getScheduleId(), expectedTeamId, ShiftErrorCode.SHIFT_SLOT_NOT_FOUND);
        // 先読みした managed entity は親ロック待機中に古くなる（version・割当の比較を古い値で行ってしまう）。
        // ロック順は親→枠で統一し、親ロックの後に枠を現在値へ読み直す。
        try {
            entityManager.refresh(entity, LockModeType.PESSIMISTIC_WRITE);
        } catch (EntityNotFoundException e) {
            throw new BusinessException(ShiftErrorCode.SHIFT_SLOT_NOT_FOUND);
        }
        if (entity.getDeletedAt() != null) {
            throw new BusinessException(ShiftErrorCode.SHIFT_SLOT_NOT_FOUND);
        }

        // 楽観ロックチェック: version が一致しない場合は 409
        if (!entity.getVersion().equals(request.slotVersion())) {
            throw new BusinessException(ShiftErrorCode.OPTIMISTIC_LOCK_CONFLICT);
        }

        // 現在の割当ユーザーリストを取得
        List<Long> before = deserializeUserIds(entity.getAssignedUserIds());
        List<Long> currentUserIds = new ArrayList<>(before);

        // ユーザーを追加（ループ変数は操作者 userId と衝突しないよう addUserId とする）
        if (request.addUserIds() != null) {
            for (Long addUserId : request.addUserIds()) {
                if (!currentUserIds.contains(addUserId)) {
                    currentUserIds.add(addUserId);
                }
            }
        }

        // ユーザーを削除
        if (request.removeUserIds() != null) {
            currentUserIds.removeAll(request.removeUserIds());
        }

        // 必要人数超過チェック
        if (currentUserIds.size() > entity.getRequiredCount()) {
            throw new BusinessException(ShiftErrorCode.SLOT_ASSIGNMENT_EXCEEDED);
        }

        // 重なり判定（設計 F03.5 §11.3.5・CMP-261125-2115）。今回“新たに追加された”ユーザーだけを見る
        // （すでに入っている人の再追加は冪等な 200。既存の重なりが残る人を理由に無関係な操作を止めない）。
        // 判定は書き込みより前。重なれば 409 SHIFT_042 で何も保存しない。
        List<Long> addedUserIds = currentUserIds.stream().filter(id -> !before.contains(id)).toList();
        requireNoOverlap(entity, addedUserIds, List.of());
        if (!currentUserIds.equals(before)) {
            publicationReservations.requireNoActiveReservationForSlotMutation(parent.getId());
        }

        // managed entity を直接ミューテート（toBuilder().build() 行重複バグ回避）。
        entity.updateAssignedUserIds(serializeUserIds(currentUserIds));
        // 応答に更新後の version を載せるため flush する（CMP-261010-1432 P0。FE は次の操作でこの値を送る）。
        slotRepository.save(entity);
        slotRepository.flush();
        recordAssignmentHistory(entity, before, currentUserIds, userId);
        publishAssignmentRemoved(parent, slotId, before, currentUserIds, userId);
        publishAssignmentAdded(parent, slotId, before, currentUserIds, userId);

        log.info("スロット差分割当更新: slotId={}, added={}, removed={}",
                slotId,
                request.addUserIds() != null ? request.addUserIds().size() : 0,
                request.removeUserIds() != null ? request.removeUserIds().size() : 0);
        // warnings は応答の互換のため項目を残すが、重なりは 409 で拒否するので常に空（CMP-261125-2115 AC-20）。
        return toSlotResponse(entity, parent.getTeamId()).toBuilder().warnings(List.of()).build();
    }

    /**
     * 承認された交代の申請者だけを同じ位置で受諾者へ置換する。
     *
     * <p>呼出元は認可・受諾者資格確認後、親→枠を排他ロック付きでrefresh済みであること。
     * 交代依頼の更新と同一TXに参加し、人数・他担当・枠の業務値を保持する。</p>
     *
     * @param slotId 現在値を取得・ロック済みの対象枠ID
     * @param requesterId 申請者ID
     * @param accepterId 受諾者ID
     * @param operatorId 承認管理者ID
     */
    @Transactional
    public void replaceAssignmentForSwap(
            Long slotId, Long requesterId, Long accepterId, Long operatorId) {
        ShiftSlotEntity slot = findSlotOrThrow(slotId);
        List<Long> before = deserializeUserIds(slot.getAssignedUserIds());
        int requesterIndex = before.indexOf(requesterId);
        if (requesterIndex < 0 || requesterIndex != before.lastIndexOf(requesterId)) {
            throw new BusinessException(ShiftErrorCode.OPTIMISTIC_LOCK_CONFLICT);
        }
        if (before.contains(accepterId)) {
            throw alreadyAssigned(slot, accepterId);
        }
        // 同じシフト表の時間が重なる枠に受諾者がいれば拒否する（部分重なりも。CMP-261125-2115 AC-16）。
        // 交代は承認時にだけ判定する。交代依頼・枠・履歴のどれも変えずに 409 を返す。
        requireNoOverlap(slot, List.of(accepterId), List.of());
        publicationReservations.requireNoActiveReservationForSlotMutation(slot.getScheduleId());

        List<Long> after = new ArrayList<>(before);
        after.set(requesterIndex, accepterId);
        slot.updateAssignedUserIds(serializeUserIds(after));
        slotRepository.save(slot);
        slotRepository.flush();
        scheduleRepository.findById(slot.getScheduleId()).ifPresent(schedule -> {
            publishAssignmentRemoved(schedule, slot.getId(), before, after, operatorId);
            publishAssignmentAdded(schedule, slot.getId(), before, after, operatorId);
        });

        // 交代承認だけはBの古い提案を成立済みとみなさず、新しい手動CONFIRMEDを残す。
        // snapshotからBのPROPOSEDだけを除き、元のmanaged提案行自体は変更しない。
        List<ShiftAssignmentEntity> existing = assignmentRepository.findAllBySlotId(slot.getId()).stream()
                .filter(a -> !accepterId.equals(a.getUserId()) || a.getStatus() != ShiftAssignmentStatus.PROPOSED)
                .toList();
        recordAssignmentHistory(slot, before, after, operatorId, existing);
    }

    /**
     * 同じシフト表内で、{@code userIds} を {@code slot} へ割り当てると時間が重なる相手がいれば 409 SHIFT_042 で拒否する
     * （設計 F03.5 §11.3.5・CMP-261125-2115）。重なる相手の枠は {@code error.details.conflicts} で返す。
     *
     * <p><b>規則</b>: 半開区間・日またぎ展開（{@link ShiftAssignmentOverlapDetector}）。完全一致・部分重なり・包含は
     * いずれも拒否、端点が接するだけは許す。{@code excludedSlotIds} の枠は突き合わせない
     * （枠間移動では移動元から外す当人を、移動元の枠との重なりで誤って弾かないため）。</p>
     *
     * <p><b>探索範囲は同一スケジュール内の枠に限る</b>（マスター裁定 R1）。翌週分を DRAFT で下書きすれば、
     * 同じ人・同じ時刻の枠が別スケジュールに必ず並ぶ（複製から始まる）うえ、他の（未公開を含む）シフト表との
     * 突き合わせは 409 という観測可能な差で他表の割当を漏らす（CMP-260826-2127 で塞いだ経路と同種）ため、
     * 別のシフト表・別チームとは突き合わせない。</p>
     *
     * <p>呼び出し元は必ず親スケジュールを FOR UPDATE で取得済みであること。枠は現在読み取り（FOR SHARE）で読む
     * （親ロック待機中に別操作がコミットした割当を、REPEATABLE READ のスナップショットで見逃さないため）。
     * 永続化コンテキストに既にある枠は読み直しても状態が更新されないので、枠を書き換える前に呼ぶこと。</p>
     */
    private void requireNoOverlap(ShiftSlotEntity slot, List<Long> userIds, List<Long> excludedSlotIds) {
        if (userIds.isEmpty()) {
            return;
        }
        ShiftAssignmentOverlapLedger.of(slotRepository.findByScheduleIdForShare(slot.getScheduleId()))
                .requireNoConflict(slot, userIds, excludedSlotIds);
    }

    /**
     * 枠の入力が変わるときは公開予約を照合し、変更後の日付・時刻・日跨ぎで重なりを判定する。
     *
     * @param before 更新前（親・枠のロック後の現在値）の割当
     */
    private void guardUpdatedSlotInputs(ShiftSlotEntity entity, UpdateShiftSlotRequest req, List<Long> before) {
        java.time.LocalDate date = req.getSlotDate() != null ? req.getSlotDate() : entity.getSlotDate();
        java.time.LocalTime start = req.getStartTime() != null ? req.getStartTime() : entity.getStartTime();
        java.time.LocalTime end = req.getEndTime() != null ? req.getEndTime() : entity.getEndTime();
        boolean endsNextDay = req.getEndsNextDay() != null ? req.getEndsNextDay() : entity.isEndsNextDay();
        boolean timeChanged = !date.equals(entity.getSlotDate())
                || !start.equals(entity.getStartTime())
                || !end.equals(entity.getEndTime())
                || endsNextDay != entity.isEndsNextDay();
        List<Long> after = req.getAssignedUserIds() != null ? req.getAssignedUserIds() : before;
        if (timeChanged || !after.equals(before)) {
            publicationReservations.requireNoActiveReservationForSlotMutation(entity.getScheduleId());
        }

        List<Long> toCheck;
        if (timeChanged) {
            // 変更後に枠にいる全員を、変更後の時刻で判定する（もともといる人も含む）。
            toCheck = after;
        } else if (req.getAssignedUserIds() != null) {
            toCheck = after.stream().filter(id -> !before.contains(id)).toList();
        } else {
            toCheck = List.of();
        }
        if (toCheck.isEmpty()) {
            return;
        }
        ShiftAssignmentOverlapLedger.of(slotRepository.findByScheduleIdForShare(entity.getScheduleId()))
                .requireNoConflict(entity.getId(), date, start, end, endsNextDay, toCheck, List.of());
    }

    /**
     * 同じ枠にすでに入っている人を重ねて割り当てようとした 409 を、重なりの 409 と同じ形（conflicts 付き）で返す。
     * 相手の枠はその枠自身。
     */
    private ShiftAssignmentOverlapException alreadyAssigned(ShiftSlotEntity slot, Long userId) {
        return new ShiftAssignmentOverlapException(List.of(new ShiftAssignmentOverlapException.Conflict(
                userId, slot.getId(), slot.getSlotDate(), slot.getStartTime(), slot.getEndTime(),
                slot.isEndsNextDay())));
    }

    /**
     * 実行時に割当が外された人がいれば、{@link ShiftAssignmentRemovedEvent} を発行する
     * （CMP-261125-2115・R4）。後始末（PLANNED 予算消化の取消・個人 ToDo の取消）は TX のコミット後に走る。
     */
    private void publishAssignmentRemoved(ShiftScheduleEntity schedule, Long slotId,
                                          List<Long> before, List<Long> after, Long operatorId) {
        List<Long> removed = before.stream().filter(id -> !after.contains(id)).distinct().toList();
        if (removed.isEmpty()) {
            return;
        }
        eventPublisher.publishEvent(new ShiftAssignmentRemovedEvent(
                schedule.getId(), schedule.getTeamId(), slotId, removed, operatorId));
    }

    /**
     * 公開済み（PUBLISHED）のシフト表で割当が追加された人がいれば、{@link ShiftAssignmentAddedEvent} を発行する
     * （CMP-261203-1214）。{@link #publishAssignmentRemoved} の対。下書き・調整中のシフト表では発行しない
     * （割当は公開時の {@code ShiftPublishedEvent} が ToDo にする。追加の通知も出さない）。
     * 個人 ToDo の作成（または取消の開き直し）と本人への通知は、TX のコミット後に走る。
     */
    private void publishAssignmentAdded(ShiftScheduleEntity schedule, Long slotId,
                                        List<Long> before, List<Long> after, Long operatorId) {
        if (schedule.getStatus() != ShiftScheduleStatus.PUBLISHED) {
            return;
        }
        List<Long> added = after.stream().filter(id -> !before.contains(id)).distinct().toList();
        if (added.isEmpty()) {
            return;
        }
        eventPublisher.publishEvent(new ShiftAssignmentAddedEvent(
                schedule.getId(), schedule.getTeamId(), slotId, added, operatorId));
    }

    /**
     * 割当メンバーを枠 X（移動元）から同じシフト表の枠 Y（移動先）へ <b>1 トランザクションで</b> 移す
     * （CMP-261010-1432 P。AC-P3〜P7）。
     *
     * <p>削除と追加を 2 回の差分割当に分けると、追加が拒否されたときに移動元の割当だけが失われる。
     * 本メソッドはすべての検査（version・在籍・満員・完全一致の重複）を<b>書き換えの前に</b>済ませ、
     * どの拒否でも両枠を変えない。</p>
     *
     * <p><b>ロック順</b>: 親スケジュール（FOR UPDATE）→ 両枠（FOR UPDATE）。既存の枠更新と同じ親→子の順なので
     * 新たなデッドロックを作らない。親の ID はスカラーで読み、枠エンティティは FOR UPDATE で初めて読む
     * （先に通常読みすると、後の FOR UPDATE が永続化コンテキストの古い状態を返すため）。</p>
     *
     * <p><b>存在秘匿</b>: 認可は Facade で移動元に対して済んでいる。移動先が不在・別シフト表（同チーム）・
     * 別チームのいずれでも {@code SHIFT_SLOT_NOT_FOUND}（404）に揃える。移動先の所属は<b>ロックを取る前に</b>
     * スカラーで照合し、他シフト表・他チームの行はロックしない。</p>
     *
     * @param sourceSlotId 移動元の枠 ID
     * @param request      移動リクエスト
     * @param operatorId   操作者ユーザー ID
     * @return 両枠の更新後の状態
     */
    @Transactional
    public SlotAssignmentMoveResponse moveAssignment(
            Long sourceSlotId, SlotAssignmentMoveRequest request, Long operatorId, Long expectedTeamId, long expectedGeneration) {
        scopeLifecycleLockService.lockAndCheckGeneration(ScopeLifecycleKind.TEAM, expectedTeamId,
                expectedGeneration, ShiftErrorCode.SHIFT_SLOT_NOT_FOUND);
        Long scheduleId = slotRepository.findScheduleIdById(sourceSlotId)
                .orElseThrow(() -> new BusinessException(ShiftErrorCode.SHIFT_SLOT_NOT_FOUND));
        ShiftScheduleEntity parent = lockExpectedParentForUpdate(scheduleId, expectedTeamId, ShiftErrorCode.SHIFT_SLOT_NOT_FOUND);

        Long targetSlotId = request.targetSlotId();
        if (sourceSlotId.equals(targetSlotId)) {
            throw new BusinessException(CommonErrorCode.COMMON_001);
        }
        Long targetScheduleId = slotRepository.findScheduleIdById(targetSlotId).orElse(null);
        if (!scheduleId.equals(targetScheduleId)) {
            throw new BusinessException(ShiftErrorCode.SHIFT_SLOT_NOT_FOUND);
        }

        ShiftSlotEntity source = slotRepository.findByIdForUpdate(sourceSlotId)
                .orElseThrow(() -> new BusinessException(ShiftErrorCode.SHIFT_SLOT_NOT_FOUND));
        ShiftSlotEntity target = slotRepository.findByIdForUpdate(targetSlotId)
                .orElseThrow(() -> new BusinessException(ShiftErrorCode.SHIFT_SLOT_NOT_FOUND));

        if (!source.getVersion().equals(request.sourceSlotVersion())
                || !target.getVersion().equals(request.targetSlotVersion())) {
            throw new BusinessException(ShiftErrorCode.OPTIMISTIC_LOCK_CONFLICT);
        }

        Long movingUserId = request.userId();
        List<Long> sourceBefore = deserializeUserIds(source.getAssignedUserIds());
        List<Long> targetBefore = deserializeUserIds(target.getAssignedUserIds());
        if (!sourceBefore.contains(movingUserId)) {
            throw new BusinessException(ShiftErrorCode.MOVE_SOURCE_NOT_ASSIGNED);
        }
        if (targetBefore.contains(movingUserId)) {
            throw alreadyAssigned(target, movingUserId);
        }
        if (targetBefore.size() + 1 > target.getRequiredCount()) {
            throw new BusinessException(ShiftErrorCode.SLOT_ASSIGNMENT_EXCEEDED);
        }
        // 時間が重なる枠への移動は 409 で拒否する（書き換え前に判定する）。移動元は外す当人なので突き合わせない。
        requireNoOverlap(target, List.of(movingUserId), List.of(source.getId()));
        publicationReservations.requireNoActiveReservationForSlotMutation(scheduleId);

        List<Long> sourceAfter = new ArrayList<>(sourceBefore);
        sourceAfter.remove(movingUserId);
        List<Long> targetAfter = new ArrayList<>(targetBefore);
        targetAfter.add(movingUserId);

        source.updateAssignedUserIds(serializeUserIds(sourceAfter));
        target.updateAssignedUserIds(serializeUserIds(targetAfter));
        // 応答に両枠の更新後 version を載せるため flush する。
        slotRepository.saveAll(List.of(source, target));
        slotRepository.flush();
        recordAssignmentHistory(source, sourceBefore, sourceAfter, operatorId);
        recordAssignmentHistory(target, targetBefore, targetAfter, operatorId);
        // 移動元から外れた人の後始末（移動元の予算消化・ToDo の取消。移動先の ToDo・通知は下の publishAssignmentAdded が担う）。
        publishAssignmentRemoved(parent, sourceSlotId, sourceBefore, sourceAfter, operatorId);
        // 移動先で割当に加わった人（公開済みなら、その枠の個人 ToDo と通知。CMP-261203-1214）。
        publishAssignmentAdded(parent, targetSlotId, targetBefore, targetAfter, operatorId);

        log.info("枠間移動: scheduleId={}, from={}, to={}, userId={}",
                scheduleId, sourceSlotId, targetSlotId, movingUserId);
        // warnings は応答の互換のため項目を残すが、重なりは 409 で拒否するので常に空（CMP-261125-2115 AC-20）。
        return new SlotAssignmentMoveResponse(
                toSlotResponse(source, parent.getTeamId()),
                toSlotResponse(target, parent.getTeamId()).toBuilder().warnings(List.of()).build());
    }

    /**
     * シフト枠を削除する。
     *
     * @param slotId シフト枠ID
     */
    @Transactional
    public void deleteSlot(Long slotId, Long expectedTeamId, long expectedGeneration) {
        scopeLifecycleLockService.lockAndCheckGeneration(ScopeLifecycleKind.TEAM, expectedTeamId,
                expectedGeneration, ShiftErrorCode.SHIFT_SLOT_NOT_FOUND);
        ShiftSlotEntity entity = findSlotOrThrow(slotId);
        ShiftScheduleEntity parent = lockExpectedParentForUpdate(
                entity.getScheduleId(), expectedTeamId, ShiftErrorCode.SHIFT_SLOT_NOT_FOUND);
        publicationReservations.requireNoActiveReservationForSlotMutation(entity.getScheduleId());
        if (parent.getStatus() == ShiftScheduleStatus.PUBLISHED || parent.getStatus() == ShiftScheduleStatus.ARCHIVED) {
            throw new BusinessException(ShiftErrorCode.INVALID_SCHEDULE_STATUS);
        }
        // 枠で削除日時を一度だけ確定し、配下の希望・割当へ同じDB値をコピーする。
        if (slotRepository.softDeleteById(slotId) != 1) {
            throw new BusinessException(ShiftErrorCode.SHIFT_SLOT_NOT_FOUND);
        }
        assignmentRepository.softDeleteBySlotId(slotId);
        requestRepository.softDeleteBySlotId(slotId);
        log.info("シフト枠削除: id={}", slotId);
    }

    /**
     * シフト枠を取得する。存在しない場合は例外をスローする。
     */
    ShiftSlotEntity findSlotOrThrow(Long id) {
        return slotRepository.findById(id)
                .orElseThrow(() -> new BusinessException(ShiftErrorCode.SHIFT_SLOT_NOT_FOUND));
    }

    /** 共通スコープ行→親→枠の順を守り、認可したチームと TX 内の実所属を照合する。 */
    private ShiftScheduleEntity lockExpectedParentForUpdate(
            Long scheduleId, Long expectedTeamId, ShiftErrorCode notFoundCode) {
        ShiftScheduleEntity parent = lockParentForUpdate(scheduleId, notFoundCode);
        if (!expectedTeamId.equals(parent.getTeamId())) {
            throw new BusinessException(notFoundCode);
        }
        return parent;
    }

    /**
     * 親スケジュールを行ロック付きで読み直す（認可の後・tx の中）。
     *
     * <p>親削除と同じ行を先にロックし、確認後に子だけが作成・更新される競合を防ぐ（CMP-260917-1136）。
     * ロックは認可（Facade）の後なので、部外者の要求は他チームの親行を掴めない（K6）。
     * 親が不在・論理削除済みなら、呼び出し元の対象リソースの不在コード（{@code notFoundCode}）で拒否する
     *（スケジュール起点なら {@code SHIFT_001}、枠起点なら {@code SHIFT_002}＝K5）。</p>
     *
     * @param scheduleId   親スケジュール ID
     * @param notFoundCode 親が不在のときに投げる、対象リソースの不在コード
     */
    private ShiftScheduleEntity lockParentForUpdate(Long scheduleId, ShiftErrorCode notFoundCode) {
        return scheduleRepository.findByIdForUpdate(scheduleId)
                .orElseThrow(() -> new BusinessException(notFoundCode));
    }

    /**
     * 割当を伏せる（空配列 + {@code assignmentMasked=true}）。
     *
     * <p>{@code null} ではなく空配列にするのは、FE が {@code assignedUserIds.length} と
     * {@code .forEach} を null チェック無しで呼んでいるためである（null にすると TypeError で落ちる）。</p>
     *
     * @param response 変換済みレスポンス
     * @param masked   伏せるか
     * @return 伏せた（あるいはそのままの）レスポンス
     */
    private ShiftSlotResponse applyMask(ShiftSlotResponse response, boolean masked) {
        if (!masked) {
            return response;
        }
        return response.toBuilder()
                .assignedUserIds(List.of())
                .assignmentMasked(true)
                .build();
    }

    /**
     * 枠群が参照するポジション名を、スケジュールの所属チームを条件に 1 クエリで取得する。
     * 参照欠損・他チームのポジションはマップに含まれない（他チームのポジション名を返さない）。
     */
    private Map<Long, String> loadPositionNames(List<ShiftSlotEntity> entities, Long teamId) {
        List<Long> positionIds = entities.stream()
                .map(ShiftSlotEntity::getPositionId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (positionIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, String> names = new HashMap<>();
        positionRepository.findByIdInAndTeamId(positionIds, teamId).forEach(p -> names.put(p.getId(), p.getName()));
        return names;
    }

    /**
     * 書き込みで指定されたポジションがすべてスケジュールの所属チームのものか検証する（null は未設定として許す）。
     * 他チームのポジション・存在しない ID は区別せず 404 SHIFT_004 で拒否する。
     */
    private void requirePositionsInTeam(Long teamId, java.util.Collection<Long> positionIds) {
        java.util.Set<Long> ids = positionIds.stream().filter(Objects::nonNull)
                .collect(java.util.stream.Collectors.toSet());
        if (ids.isEmpty()) {
            return;
        }
        if (positionRepository.findByIdInAndTeamId(ids, teamId).size() != ids.size()) {
            throw new BusinessException(ShiftErrorCode.SHIFT_POSITION_NOT_FOUND);
        }
    }

    /**
     * エンティティをレスポンスDTOに変換する（単体取得・更新系。ポジション名はチームを条件に 1 件ぶんだけ引く）。
     */
    private ShiftSlotResponse toSlotResponse(ShiftSlotEntity entity, Long teamId) {
        Map<Long, String> positionNames = new HashMap<>();
        if (entity.getPositionId() != null) {
            positionRepository.findByIdAndTeamId(entity.getPositionId(), teamId)
                    .map(ShiftPositionEntity::getName)
                    .ifPresent(name -> positionNames.put(entity.getPositionId(), name));
        }
        return toSlotResponse(entity, positionNames);
    }

    /**
     * エンティティをレスポンスDTOに変換する（ポジション名は呼び出し側が一括取得したマップから引く）。
     */
    private ShiftSlotResponse toSlotResponse(ShiftSlotEntity entity, Map<Long, String> positionNames) {
        String positionName = entity.getPositionId() == null ? null : positionNames.get(entity.getPositionId());

        return ShiftSlotResponse.builder()
                .id(entity.getId())
                .scheduleId(entity.getScheduleId())
                .time(new ShiftSlotResponse.ShiftSlotTimeDto(
                        entity.getSlotDate(), entity.getStartTime(), entity.getEndTime(),
                        entity.isEndsNextDay()))
                .position(new ShiftSlotResponse.ShiftSlotPositionDto(
                        entity.getPositionId(), positionName, entity.getRequiredCount()))
                .assignedUserIds(deserializeUserIds(entity.getAssignedUserIds()))
                .note(entity.getNote())
                .version(entity.getVersion())
                .build();
    }

    /**
     * 手動割当の操作履歴を {@code shift_assignments} に記録する（CMP-260908-2117）。
     *
     * <p><b>役割の分離</b>: 現在の割当状態の正本は {@code shift_slots.assigned_user_ids} であり、
     * 本表は「誰がいつ割り当て・解除したか」を残す<b>監査・履歴用</b>である。
     * 読み出し（自分のシフト・今後の予定・充足サマリー）は本表を参照しない。
     * 設計 {@code docs/features/F03.5_shift/01_db_design.md} が
     * 「手動割当も自動割当も同じテーブルに記録する」と定めており、実装がそれに追いついていなかった。</p>
     *
     * <p><b>解除と再割当の表現</b>: 1 行 = 1 回の割当（{@code created_at} が割当時刻、
     * {@code REVOKED} への遷移時の {@code updated_at} が解除時刻）とし、次のように扱う。</p>
     * <ul>
     *   <li><b>追加</b>: 当該 (slot, user) に非 REVOKED の行が無ければ
     *       {@code CONFIRMED} 行を 1 件 INSERT する（{@code run_id} は NULL = 手動、
     *       {@code assigned_by} は操作者）。既にあれば何もしない（冪等）。</li>
     *   <li><b>解除</b>: 当該 (slot, user) の非 REVOKED 行をすべて {@code REVOKED} に遷移させる。
     *       自動割当由来の行も対象に含める — 外したという事実は割当の出自によらないうえ、
     *       残したままだと履歴表が「まだ入っている」と主張して現状と食い違うためである。</li>
     *   <li><b>外して再度入れる</b>: 上記の結果、REVOKED 行と新しい CONFIRMED 行が並ぶ。
     *       「追記のみ（解除イベント行を別に足す）」を採らないのは、{@code status} 列が
     *       PROPOSED→CONFIRMED→REVOKED という<b>状態</b>を表す ENUM であり
     *       （{@code ShiftAssignmentEntity#revoke()} も状態遷移として実装されている）、
     *       同じ列にイベント種別を混ぜると自動割当側の解釈と衝突するためである。
     *       UNIQUE KEY {@code (slot_id, user_id, run_id)} は run_id が NULL のとき
     *       MySQL では重複を許すため、行の追加は制約違反にならない。</li>
     * </ul>
     *
     * <p><b>既知の限界</b>: 解除した操作者は記録されない（{@code assigned_by} は割り当てた者を保持する）。
     * 記録するには列追加（Flyway）が要るため、本 CMP の射程外とした。</p>
     *
     * @param slot       対象スロット（保存済み）
     * @param before     更新前の割当ユーザー ID
     * @param after      更新後の割当ユーザー ID
     * @param operatorId 操作者ユーザー ID
     */
    private void recordAssignmentHistory(
            ShiftSlotEntity slot, List<Long> before, List<Long> after, Long operatorId) {
        List<Long> added = after.stream().filter(id -> !before.contains(id)).distinct().toList();
        List<Long> removed = before.stream().filter(id -> !after.contains(id)).distinct().toList();
        if (added.isEmpty() && removed.isEmpty()) {
            return;
        }

        List<ShiftAssignmentEntity> existing = assignmentRepository.findAllBySlotId(slot.getId());
        recordAssignmentHistory(slot, before, after, operatorId, existing);
    }

    /** 取得済み履歴を使って記録する。交代でも履歴SELECTを単票1回に保つための共通処理。 */
    private void recordAssignmentHistory(
            ShiftSlotEntity slot, List<Long> before, List<Long> after, Long operatorId,
            List<ShiftAssignmentEntity> existing) {
        List<Long> added = after.stream().filter(id -> !before.contains(id)).distinct().toList();
        List<Long> removed = before.stream().filter(id -> !after.contains(id)).distinct().toList();

        List<ShiftAssignmentEntity> toSave = new ArrayList<>();
        for (Long addedUserId : added) {
            boolean alreadyActive = existing.stream()
                    .anyMatch(a -> addedUserId.equals(a.getUserId())
                            && a.getStatus() != ShiftAssignmentStatus.REVOKED);
            if (alreadyActive) {
                continue;
            }
            toSave.add(ShiftAssignmentEntity.builder()
                    .slotId(slot.getId())
                    .userId(addedUserId)
                    .runId(null)
                    .status(ShiftAssignmentStatus.CONFIRMED)
                    .assignedBy(operatorId)
                    .note("手動割当")
                    .build());
        }
        for (Long removedUserId : removed) {
            existing.stream()
                    .filter(a -> removedUserId.equals(a.getUserId())
                            && a.getStatus() != ShiftAssignmentStatus.REVOKED)
                    .forEach(a -> {
                        a.revoke();
                        toSave.add(a);
                    });
        }

        if (!toSave.isEmpty()) {
            assignmentRepository.saveAll(toSave);
        }
        log.info("手動割当履歴を記録: slotId={}, operator={}, added={}, revoked={}",
                slot.getId(), operatorId, added.size(), removed.size());
    }

    /**
     * ユーザーIDリストをJSON文字列にシリアライズする。
     *
     * <p>実体は {@link ShiftAssignedUserIds}（割当 JSON の読み書きの唯一の定義）に委譲する。</p>
     */
    private String serializeUserIds(List<Long> userIds) {
        return ShiftAssignedUserIds.serialize(userIds);
    }

    /**
     * JSON文字列からユーザーIDリストをデシリアライズする。
     *
     * <p>実体は {@link ShiftAssignedUserIds} に委譲する。</p>
     */
    private List<Long> deserializeUserIds(String json) {
        return ShiftAssignedUserIds.parse(json);
    }
}
