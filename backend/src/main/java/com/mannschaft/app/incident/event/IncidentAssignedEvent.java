package com.mannschaft.app.incident.event;

import com.mannschaft.app.common.event.BaseEvent;
import lombok.Getter;

/**
 * インシデント担当者割当イベント。
 * 利用者が担当者に割り当てられたときに発行される。
 */
@Getter
public class IncidentAssignedEvent extends BaseEvent {

    /** インシデントID */
    private final Long incidentId;

    /** 割り当てられた利用者のID */
    private final Long assigneeId;

    /** 割り当てた利用者のID */
    private final Long actorId;

    public IncidentAssignedEvent(Long incidentId, Long assigneeId, Long actorId) {
        super();
        this.incidentId = incidentId;
        this.assigneeId = assigneeId;
        this.actorId = actorId;
    }
}
