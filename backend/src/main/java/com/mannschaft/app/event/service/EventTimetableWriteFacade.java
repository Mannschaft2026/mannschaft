package com.mannschaft.app.event.service;

import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.event.dto.CreateTimetableItemRequest;
import com.mannschaft.app.event.dto.ReorderTimetableRequest;
import com.mannschaft.app.event.dto.TimetableItemResponse;
import com.mannschaft.app.event.dto.UpdateTimetableItemRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

/** 既存のイベント管理者認可後に、タイムテーブルの変更と親スコープの削除を直列化する。 */
@Service
@RequiredArgsConstructor
public class EventTimetableWriteFacade {

    private final EventScopeAccessGuard accessGuard;
    private final EventWriteFacade events;
    private final EventWriteTransaction transaction;
    private final EventTimetableService timetable;

    public TimetableItemResponse create(Long userId, Long eventId, CreateTimetableItemRequest request) {
        ExpectedGeneration scope = authorize(userId, eventId);
        return transaction.execute(scope, () -> timetable.createTimetableItem(eventId, request));
    }

    public TimetableItemResponse update(Long userId, Long eventId, Long itemId, UpdateTimetableItemRequest request) {
        ExpectedGeneration scope = authorize(userId, eventId);
        return transaction.execute(scope, () -> timetable.updateTimetableItem(eventId, itemId, request));
    }

    public void delete(Long userId, Long eventId, Long itemId) {
        ExpectedGeneration scope = authorize(userId, eventId);
        transaction.execute(scope, () -> {
            timetable.deleteTimetableItem(eventId, itemId);
            return null;
        });
    }

    public List<TimetableItemResponse> reorder(Long userId, Long eventId, ReorderTimetableRequest request) {
        ExpectedGeneration scope = authorize(userId, eventId);
        return transaction.execute(scope, () -> timetable.reorderTimetableItems(eventId, request));
    }

    private ExpectedGeneration authorize(Long userId, Long eventId) {
        ExpectedGeneration scope = events.captureEvent(eventId);
        accessGuard.requireAdminByEventId(userId, eventId);
        events.requireLiveParent(scope);
        return scope;
    }
}
