package com.mannschaft.app.parking.event;

import com.mannschaft.app.common.event.DomainEvent;

import java.time.LocalDateTime;

/** 区画申請の判定確定に伴う申請者への通知。 */
public record ParkingApplicationDecidedEvent(String scopeType, Long scopeId, Long applicationId,
                                            Long userId, Long actorId, Outcome outcome, LocalDateTime occurredAt)
        implements DomainEvent {

    public enum Outcome {
        APPROVED,
        REJECTED,
        LOTTERY_WON,
        LOTTERY_LOST
    }
}
