package com.mannschaft.app.shift.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.todo.service.ShiftSlotTodoCreateService;
import com.mannschaft.app.todo.service.ShiftSlotTodoCreateService.CreateResult;
import com.mannschaft.app.todo.service.ShiftSlotTodoCreateService.SlotAssignee;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * シフト公開 Todo 自動作成サービス。F03.5 Phase 4-β / CMP-261202-1521。
 * ShiftPublishedEvent を受け取り、各スロットの割り当てユーザー分の枠×担当者を組み立て、
 * ToDo ドメインの {@link ShiftSlotTodoCreateService} に作成を任せる。
 *
 * <p>ToDo の組み立て・重複判定・TX・衝突耐性は ToDo ドメイン側の責務。シフト側は ToDo の Repository・Entity に
 * 依存せず、{@code @Transactional} も付けない（TX は作成 Service に閉じる）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ShiftToTaskService {

    private final ShiftSlotRepository slotRepository;
    private final ShiftSlotTodoCreateService todoCreateService;
    private final ObjectMapper objectMapper;

    /**
     * シフトスケジュール内の全スロットを元に Todo を自動作成する。
     * すでに在る組は作らない（冪等）。1 組の失敗は他を止めず、失敗は整合バッチが後で作る。
     *
     * @param scheduleId        シフトスケジュールID
     * @param teamId            チームID（ログ用）
     * @param triggeredByUserId 操作ユーザーID
     */
    public void createTodosForSchedule(Long scheduleId, Long teamId, Long triggeredByUserId) {
        List<ShiftSlotEntity> slots = slotRepository
                .findByScheduleIdOrderBySlotDateAscStartTimeAsc(scheduleId);

        List<SlotAssignee> assignees = new ArrayList<>();
        for (ShiftSlotEntity slot : slots) {
            for (Long userId : parseUserIds(slot.getAssignedUserIds())) {
                assignees.add(new SlotAssignee(slot.getId(), userId,
                        slot.getSlotDate(), slot.getStartTime(), slot.getEndTime(), slot.isEndsNextDay()));
            }
        }

        if (assignees.isEmpty()) {
            log.info("シフト公開 Todo 自動作成: 対象なし scheduleId={}, teamId={}", scheduleId, teamId);
            return;
        }

        CreateResult result = todoCreateService.createMissingPersonalTodos(assignees, triggeredByUserId);
        log.info("シフト公開 Todo 自動作成: scheduleId={}, teamId={}, 作成={}, スキップ={}, 失敗={}",
                scheduleId, teamId, result.created(), result.skipped(), result.failed());
    }

    private List<Long> parseUserIds(String json) {
        if (json == null || json.isBlank() || "[]".equals(json)) {
            return Collections.emptyList();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<Long>>() {});
        } catch (Exception e) {
            log.warn("assignedUserIds JSON 解析失敗: json={}", json);
            return Collections.emptyList();
        }
    }
}
