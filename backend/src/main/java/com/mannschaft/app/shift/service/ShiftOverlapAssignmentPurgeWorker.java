package com.mannschaft.app.shift.service;

import com.mannschaft.app.shift.ShiftAssignedUserIds;
import com.mannschaft.app.shift.ShiftAssignmentStatus;
import com.mannschaft.app.shift.ShiftOverlapPurgeAction;
import com.mannschaft.app.shift.ShiftScheduleStatus;
import com.mannschaft.app.shift.SwapRequestStatus;
import com.mannschaft.app.shift.entity.ShiftAssignmentEntity;
import com.mannschaft.app.shift.entity.ShiftOverlapAssignmentPurgeEntity;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.entity.ShiftSwapRequestEntity;
import com.mannschaft.app.shift.repository.ShiftAssignmentRepository;
import com.mannschaft.app.shift.repository.ShiftChangeRequestRepository;
import com.mannschaft.app.shift.repository.ShiftOverlapAssignmentPurgeRepository;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.shift.repository.ShiftSwapRequestRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 既存の重なり割当の一回きり削除（CMP-261125-2115）の、<b>シフト表 1 つ分のトランザクション</b>を担う部品。
 *
 * <p>呼び出し元は {@link ShiftOverlapAssignmentPurgeService}（トランザクションを持たない走査役）。
 * シフト表ごとに独立してコミットするので、1 つのシフト表の失敗が他を巻き戻さず、途中で止まっても
 * 再実行で続きから進む（記録表の {@code UNIQUE(slot_id, user_id)} で同じ組を二度処理しない）。</p>
 *
 * <h2>ロックの作法（実行時の割当操作と同じ）</h2>
 * <ol>
 *   <li>親スケジュールを {@code FOR UPDATE}（{@link ShiftScheduleRepository#findByIdForUpdate}）。同じシフト表の
 *       割当操作（差分割当・枠間移動・自動割当の確定・交代承認）とここで直列化する</li>
 *   <li>その後に枠を {@code FOR SHARE}（{@link ShiftSlotRepository#findByScheduleIdForShare}）で現在読み取りする
 *       （REPEATABLE READ のスナップショットで、親ロック待ちの間にコミットされた割当を見逃さない）</li>
 * </ol>
 *
 * <p>本クラスは shift ドメインの表だけを書く。予算消化と ToDo（別ドメイン）の後始末は、枠の TX が
 * <b>コミットされた後</b>に {@link ShiftAssignmentRemovalAftermathService} で行う（呼び出し元の責務）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ShiftOverlapAssignmentPurgeWorker {

    /** RECORDED_ONLY の理由: 過去日（slot_date &lt; 実行日）。 */
    static final String REASON_PAST_DATE = "PAST_DATE";

    /** RECORDED_ONLY の理由: シフト表が ARCHIVED。 */
    static final String REASON_ARCHIVED = "ARCHIVED";

    /** 申請者が外されたら取り消す交代依頼の状態（終状態 APPROVED / REJECTED / CANCELLED は触らない）。 */
    private static final Set<SwapRequestStatus> LIVE_SWAP_STATUSES = Set.of(
            SwapRequestStatus.PENDING, SwapRequestStatus.ACCEPTED,
            SwapRequestStatus.OPEN_CALL, SwapRequestStatus.CLAIMED);

    /** 割当時刻が取れなかった組（起こらないはず）を最後に回すための番兵。 */
    private static final String UNKNOWN_ASSIGNED_AT = "9999-12-31 23.59.59.999999";

    private final ShiftScheduleRepository scheduleRepository;
    private final ShiftSlotRepository slotRepository;
    private final ShiftAssignmentRepository assignmentRepository;
    private final ShiftSwapRequestRepository swapRepository;
    private final ShiftChangeRequestRepository changeRequestRepository;
    private final ShiftOverlapAssignmentPurgeRepository purgeRepository;
    private final ShiftPublicationReservationService publicationReservations;
    private final Clock clock;

    /** 変更依頼の {@code updated_at}（JVM 既定ゾーン基準の壁時計列）に書く「今」。 */
    @Qualifier("wallClock")
    private final Clock wallClock;

    /** 1 シフト表分の結果。 */
    public record SchedulePurgeResult(int purgedPairs, int recordedOnlyPairs) {

        static SchedulePurgeResult empty() {
            return new SchedulePurgeResult(0, 0);
        }
    }

    /** 後始末（予算消化・ToDo）が未了の 1 組。 */
    public record PendingAftermath(UUID recordId, Long teamId, Long slotId, Long userId, boolean reassigned) {
    }

    /** 1 シフト表分の復元結果。 */
    public record ScheduleRestoreResult(int restoredPairs, int skippedAlreadyAssigned, int skippedOverlap,
                                        int skippedCapacity, int skippedNotRestorable) {
    }

    /** 区間の貪欲法で負けた 1 組。 */
    private record Loser(ShiftSlotEntity slot, Long userId, Long keptSlotId) {
    }

    /** 走査の 1 要素（その人がその枠に入っている）。 */
    private record Entry(ShiftSlotEntity slot, String assignedAt) {
    }

    // ═════════════════════════════════════════════════════════════════════
    // 削除
    // ═════════════════════════════════════════════════════════════════════

    /**
     * 1 つのシフト表で、重なり割当を検出し、R3 の対象は外して記録し、対象外は記録だけ残す。
     *
     * <p>（シフト表, ユーザー）ごとに割当時刻の昇順（同時刻は slot_id の小さい順）で枠を並べ、すでに残すと決めた枠と
     * 重なれば負け、重ならなければ残す（区間の貪欲法。連鎖 A-B-C で B だけを外し、A と C を残す）。
     * 判定は {@link ShiftAssignmentOverlapDetector}（半開区間・日またぎ展開）。論理削除済みの枠は読まない。</p>
     *
     * @param scheduleId シフト表 ID
     * @param today      実行日（JST）。{@code slot_date >= today} が未来日
     * @return 今回新たに記録した件数
     */
    @Transactional
    public SchedulePurgeResult purgeSchedule(Long scheduleId, LocalDate today) {
        Optional<ShiftScheduleEntity> locked = scheduleRepository.findByIdForUpdate(scheduleId);
        if (locked.isEmpty()) {
            // 走査の後に論理削除された。論理削除済みのシフト表は対象外。
            return SchedulePurgeResult.empty();
        }
        ShiftScheduleEntity schedule = locked.get();
        List<ShiftSlotEntity> slots = slotRepository.findByScheduleIdForShare(scheduleId);
        if (slots.isEmpty()) {
            return SchedulePurgeResult.empty();
        }

        List<Loser> losers = findLosers(scheduleId, slots);
        if (losers.isEmpty()) {
            return SchedulePurgeResult.empty();
        }

        Set<String> alreadyRecorded = new HashSet<>();
        purgeRepository.findAllBySlotIdIn(slots.stream().map(ShiftSlotEntity::getId).toList())
                .forEach(r -> alreadyRecorded.add(key(r.getSlotId(), r.getUserId())));

        // 枠ごとにまとめて JSON を 1 回だけ書き換える（同じ枠から 2 人外す場合も、外す前の JSON は同じものを残す）。
        Map<ShiftSlotEntity, List<Loser>> bySlot = new LinkedHashMap<>();
        for (Loser loser : losers) {
            if (alreadyRecorded.contains(key(loser.slot().getId(), loser.userId()))) {
                // 冪等: 前回の実行で記録済みの組は触らない。
                continue;
            }
            bySlot.computeIfAbsent(loser.slot(), k -> new ArrayList<>()).add(loser);
        }

        boolean archived = schedule.getStatus() == ShiftScheduleStatus.ARCHIVED;
        if (!archived && bySlot.keySet().stream().anyMatch(slot -> !slot.getSlotDate().isBefore(today))) {
            publicationReservations.requireNoActiveReservationForSlotMutation(scheduleId);
        }
        int purged = 0;
        int recordedOnly = 0;
        List<ShiftOverlapAssignmentPurgeEntity> records = new ArrayList<>();
        for (Map.Entry<ShiftSlotEntity, List<Loser>> e : bySlot.entrySet()) {
            ShiftSlotEntity slot = e.getKey();
            String originalJson = slot.getAssignedUserIds();
            List<Long> remaining = new ArrayList<>(ShiftAssignedUserIds.parse(originalJson));
            String reason = archived ? REASON_ARCHIVED
                    : slot.getSlotDate().isBefore(today) ? REASON_PAST_DATE : null;
            boolean changed = false;
            for (Loser loser : e.getValue()) {
                ShiftOverlapAssignmentPurgeEntity.ShiftOverlapAssignmentPurgeEntityBuilder<?, ?> record =
                        ShiftOverlapAssignmentPurgeEntity.builder()
                                .slotId(slot.getId())
                                .userId(loser.userId())
                                .scheduleId(scheduleId)
                                .scheduleStatus(schedule.getStatus().name())
                                .keptSlotId(loser.keptSlotId())
                                .slotDate(slot.getSlotDate())
                                .startTime(slot.getStartTime())
                                .endTime(slot.getEndTime())
                                .endsNextDay(slot.isEndsNextDay())
                                .originalAssignedUserIds(originalJson);
                if (reason != null) {
                    records.add(record.action(ShiftOverlapPurgeAction.RECORDED_ONLY)
                            .recordedOnlyReason(reason).build());
                    recordedOnly++;
                    continue;
                }
                // 順序を保ったまま、その人だけを外す（同じ人が重複して入っていても全部外す）。
                remaining.removeIf(loser.userId()::equals);
                changed = true;
                records.add(record.action(ShiftOverlapPurgeAction.PURGED)
                        .assignmentRowsRevoked(revokeHistory(slot.getId(), loser.userId()))
                        .swapsCancelled(cancelSwaps(slot.getId(), loser.userId()))
                        .changeRequestsExpired(changeRequestRepository.expireOpenRequestsBySlotAndRequester(
                                slot.getId(), loser.userId(), LocalDateTime.now(wallClock)))
                        .build());
                purged++;
            }
            if (changed) {
                // 空なら NULL（ShiftAssignedUserIds.serialize と同じ表現）。@Version で版が進み、古い画面の操作は 409 になる。
                slot.updateAssignedUserIds(ShiftAssignedUserIds.serialize(remaining));
            }
        }
        slotRepository.saveAll(bySlot.keySet());
        purgeRepository.saveAll(records);
        slotRepository.flush();
        log.info("[ShiftOverlapPurge] シフト表を処理: scheduleId={}, status={}, 外した組={}, 記録のみ={}",
                scheduleId, schedule.getStatus(), purged, recordedOnly);
        return new SchedulePurgeResult(purged, recordedOnly);
    }

    /** 区間の貪欲法で、外す（記録する）組を求める。 */
    private List<Loser> findLosers(Long scheduleId, List<ShiftSlotEntity> slots) {
        Map<String, String> assignedAtByPair = new HashMap<>();
        for (ShiftSlotRepository.AssignmentTimeRow row : slotRepository.findAssignmentTimesByScheduleId(scheduleId)) {
            assignedAtByPair.merge(key(row.getSlotId(), row.getUserId()), row.getAssignmentSortKey(),
                    (a, b) -> a.compareTo(b) <= 0 ? a : b);
        }

        Map<Long, List<Entry>> entriesByUser = new LinkedHashMap<>();
        for (ShiftSlotEntity slot : slots) {
            for (Long userId : new java.util.LinkedHashSet<>(ShiftAssignedUserIds.parse(slot.getAssignedUserIds()))) {
                if (userId == null) {
                    continue;
                }
                String assignedAt = assignedAtByPair.get(key(slot.getId(), userId));
                if (assignedAt == null) {
                    log.warn("[ShiftOverlapPurge] 割当時刻が取れない組を最後に回す: slotId={}, userId={}",
                            slot.getId(), userId);
                    assignedAt = UNKNOWN_ASSIGNED_AT;
                }
                entriesByUser.computeIfAbsent(userId, k -> new ArrayList<>()).add(new Entry(slot, assignedAt));
            }
        }

        List<Loser> losers = new ArrayList<>();
        for (Map.Entry<Long, List<Entry>> e : entriesByUser.entrySet()) {
            List<Entry> entries = e.getValue();
            if (entries.size() < 2) {
                continue;
            }
            entries.sort(Comparator.comparing(Entry::assignedAt).thenComparing(x -> x.slot().getId()));
            List<ShiftSlotEntity> kept = new ArrayList<>();
            for (Entry entry : entries) {
                ShiftSlotEntity rival = kept.stream()
                        .filter(k -> overlaps(k, entry.slot()))
                        .findFirst()
                        .orElse(null);
                if (rival == null) {
                    kept.add(entry.slot());
                } else {
                    losers.add(new Loser(entry.slot(), e.getKey(), rival.getId()));
                }
            }
        }
        return losers;
    }

    private static boolean overlaps(ShiftSlotEntity a, ShiftSlotEntity b) {
        return ShiftAssignmentOverlapDetector.overlaps(
                a.getSlotDate(), a.getStartTime(), a.getEndTime(), a.isEndsNextDay(),
                b.getSlotDate(), b.getStartTime(), b.getEndTime(), b.isEndsNextDay());
    }

    /** 実行時の解除（{@code ShiftSlotService#recordAssignmentHistory}）と同じく、非 REVOKED の履歴行を REVOKED にする。 */
    private int revokeHistory(Long slotId, Long userId) {
        List<ShiftAssignmentEntity> rows = assignmentRepository.findAllBySlotId(slotId).stream()
                .filter(a -> userId.equals(a.getUserId()) && a.getStatus() != ShiftAssignmentStatus.REVOKED)
                .toList();
        rows.forEach(ShiftAssignmentEntity::revoke);
        assignmentRepository.saveAll(rows);
        return rows.size();
    }

    /**
     * 外した人が申請者の、未決の交代依頼を CANCELLED にする。申請者がもう担当ではないので、承認しても
     * SHIFT_018 になるだけである。受諾側（accepter / claimed_by / target）は触らない（承認時の重なり判定が守る）。
     * 状態を直接変えるので通知のイベントは出ない（周知は Runbook）。
     */
    private int cancelSwaps(Long slotId, Long userId) {
        List<ShiftSwapRequestEntity> swaps = swapRepository.findBySlotId(slotId).stream()
                .filter(s -> userId.equals(s.getRequesterId()) && LIVE_SWAP_STATUSES.contains(s.getStatus()))
                .toList();
        swaps.forEach(ShiftSwapRequestEntity::cancel);
        swapRepository.saveAll(swaps);
        return swaps.size();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 後始末（予算消化・ToDo）の前後
    // ═════════════════════════════════════════════════════════════════════

    /**
     * 後始末が未了の PURGED 行を読む（読み取りだけ）。その人がすでに枠へ戻されていれば {@code reassigned=true}
     * （戻された人の予算消化・ToDo は取り消さない。{@code ShiftAssignmentRemovedListener} と同じ方針）。
     */
    @Transactional(readOnly = true)
    public List<PendingAftermath> findPendingAftermath() {
        List<ShiftOverlapAssignmentPurgeEntity> rows = purgeRepository
                .findAllByActionAndAftermathCompletedAtIsNullOrderBySlotIdAscUserIdAsc(ShiftOverlapPurgeAction.PURGED);
        Map<Long, Long> teamBySchedule = new HashMap<>();
        Map<Long, List<Long>> assignedBySlot = new HashMap<>();
        List<PendingAftermath> result = new ArrayList<>();
        for (ShiftOverlapAssignmentPurgeEntity row : rows) {
            Long teamId = teamBySchedule.computeIfAbsent(row.getScheduleId(),
                    id -> scheduleRepository.findById(id).map(ShiftScheduleEntity::getTeamId).orElse(null));
            List<Long> assigned = assignedBySlot.computeIfAbsent(row.getSlotId(),
                    id -> slotRepository.findById(id)
                            .map(ShiftSlotEntity::getAssignedUserIds)
                            .map(ShiftAssignedUserIds::parse)
                            .orElse(List.of()));
            result.add(new PendingAftermath(row.getId(), teamId, row.getSlotId(), row.getUserId(),
                    assigned.contains(row.getUserId())));
        }
        return result;
    }

    /** 後始末の件数を記録表へ残し、完了にする。 */
    @Transactional
    public void completeAftermath(UUID recordId, int consumptionsCancelled, int consumptionsConfirmedLeft,
                                  int todosCancelled) {
        purgeRepository.findById(recordId).ifPresent(record -> record.completeAftermath(
                consumptionsCancelled, consumptionsConfirmedLeft, todosCancelled, Instant.now(clock)));
    }

    // ═════════════════════════════════════════════════════════════════════
    // 復元
    // ═════════════════════════════════════════════════════════════════════

    /** 未復元の PURGED 行があるシフト表 ID（読み取りだけ）。 */
    @Transactional(readOnly = true)
    public List<Long> findScheduleIdsToRestore() {
        return purgeRepository
                .findAllByActionAndRestoredAtIsNullOrderByScheduleIdAscSlotIdAscUserIdAsc(ShiftOverlapPurgeAction.PURGED)
                .stream().map(ShiftOverlapAssignmentPurgeEntity::getScheduleId).distinct().toList();
    }

    /**
     * 1 つのシフト表の未復元の PURGED 行を、いまの枠 JSON に<b>無ければ末尾へ足す</b>形で戻す。
     *
     * <ul>
     *   <li>いまの JSON にすでにいる → 足さない（skippedAlreadyAssigned。復元済みにはしない）</li>
     *   <li>同じシフト表の別の枠と重なる → 足さない（skippedOverlap。重なりを復活させない）</li>
     *   <li>必要人数に達している → 足さない（skippedCapacity。SLOT_ASSIGNMENT_EXCEEDED と同じ不変条件）</li>
     *   <li>シフト表が ARCHIVED、または枠が過去日（{@code slot_date < today}）→ 戻さない（skippedNotRestorable。
     *       削除と同じく R3 の範囲の外には触れない）</li>
     *   <li>それ以外 → 末尾へ足し、履歴へ CONFIRMED 行（割当者は復元を起動した操作者）を足し、{@code restored_at} を記録する</li>
     * </ul>
     *
     * <p>いずれのスキップも {@code restored_at} を埋めない（未復元のまま残し、条件が変われば次の実行で戻せる）。</p>
     *
     * <p>JSON を丸ごと上書きしない（削除の後に加わった人を消さない）。予算消化・ToDo・交代依頼・変更依頼は戻さない
     * （Runbook に明記）。枠・シフト表が論理削除済みなら何もしない。</p>
     */
    @Transactional
    public ScheduleRestoreResult restoreSchedule(Long scheduleId, Long operatorUserId, LocalDate today) {
        Optional<ShiftScheduleEntity> locked = scheduleRepository.findByIdForUpdate(scheduleId);
        if (locked.isEmpty()) {
            return new ScheduleRestoreResult(0, 0, 0, 0, 0);
        }
        boolean archived = locked.get().getStatus() == ShiftScheduleStatus.ARCHIVED;
        List<ShiftSlotEntity> slots = slotRepository.findByScheduleIdForShare(scheduleId);
        Map<Long, ShiftSlotEntity> slotById = new HashMap<>();
        slots.forEach(s -> slotById.put(s.getId(), s));
        ShiftAssignmentOverlapLedger ledger = ShiftAssignmentOverlapLedger.of(slots);

        int restored = 0;
        int alreadyAssigned = 0;
        int overlap = 0;
        int capacity = 0;
        int notRestorable = 0;
        List<ShiftAssignmentEntity> history = new ArrayList<>();
        Set<ShiftSlotEntity> changedSlots = new java.util.LinkedHashSet<>();
        for (ShiftOverlapAssignmentPurgeEntity record : purgeRepository
                .findAllByScheduleIdAndActionAndRestoredAtIsNullOrderBySlotIdAscUserIdAsc(
                        scheduleId, ShiftOverlapPurgeAction.PURGED)) {
            ShiftSlotEntity slot = slotById.get(record.getSlotId());
            if (slot == null) {
                log.warn("[ShiftOverlapPurge] 復元先の枠が無い（論理削除済み）: slotId={}, userId={}",
                        record.getSlotId(), record.getUserId());
                continue;
            }
            if (archived || slot.getSlotDate().isBefore(today)) {
                notRestorable++;
                continue;
            }
            List<Long> current = new ArrayList<>(ShiftAssignedUserIds.parse(slot.getAssignedUserIds()));
            if (current.contains(record.getUserId())) {
                alreadyAssigned++;
                continue;
            }
            if (!ledger.conflicts(slot, List.of(record.getUserId()), List.of()).isEmpty()) {
                overlap++;
                continue;
            }
            if (current.size() >= slot.getRequiredCount()) {
                capacity++;
                continue;
            }
            if (restored == 0) {
                publicationReservations.requireNoActiveReservationForSlotMutation(scheduleId);
            }
            current.add(record.getUserId());
            slot.updateAssignedUserIds(ShiftAssignedUserIds.serialize(current));
            ledger.assign(slot, record.getUserId());
            changedSlots.add(slot);
            history.add(ShiftAssignmentEntity.builder()
                    .slotId(slot.getId())
                    .userId(record.getUserId())
                    .runId(null)
                    .status(ShiftAssignmentStatus.CONFIRMED)
                    // 割当者は復元バッチを起動した操作者（SYSTEM_ADMIN）。本人を割当者にすると「本人が自分で入った」と
                    // 読めて履歴を偽るため使わない（入口が操作者の取れない起動を拒否する）。
                    .assignedBy(operatorUserId)
                    .note("重なり削除の復元")
                    .build());
            record.markRestored(Instant.now(clock));
            restored++;
        }
        slotRepository.saveAll(changedSlots);
        assignmentRepository.saveAll(history);
        slotRepository.flush();
        log.info("[ShiftOverlapPurge] 復元: scheduleId={}, 復元={}, すでにいる={}, 重なり={}, 満員={}, ARCHIVED・過去日={}",
                scheduleId, restored, alreadyAssigned, overlap, capacity, notRestorable);
        return new ScheduleRestoreResult(restored, alreadyAssigned, overlap, capacity, notRestorable);
    }

    private static String key(Long slotId, Long userId) {
        return slotId + ":" + userId;
    }
}
