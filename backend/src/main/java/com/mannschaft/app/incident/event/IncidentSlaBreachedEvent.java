package com.mannschaft.app.incident.event;

import com.mannschaft.app.common.event.BaseEvent;
import lombok.Getter;

import java.util.List;

/**
 * インシデントSLA超過イベント。
 *
 * <p>1回のバッチで超過を検出した全件を、1つのイベントにまとめて運ぶ。超過フラグは1回しか立たず再送されないため、
 * 件数分のイベントを出すと、非同期プールの待ち行列（100件）を超えた分の通知が失われる。</p>
 */
@Getter
public class IncidentSlaBreachedEvent extends BaseEvent {

    /** 超過したインシデントのID（1件以上） */
    private final List<Long> incidentIds;

    public IncidentSlaBreachedEvent(List<Long> incidentIds) {
        super();
        this.incidentIds = List.copyOf(incidentIds);
    }
}
