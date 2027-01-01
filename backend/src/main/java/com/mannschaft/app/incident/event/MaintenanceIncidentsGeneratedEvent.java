package com.mannschaft.app.incident.event;

import com.mannschaft.app.common.event.BaseEvent;
import lombok.Getter;

import java.util.List;

/**
 * 定期メンテナンスのインシデント自動生成イベント。
 *
 * <p>1回のバッチで生成した全件を、1つのイベントにまとめて運ぶ。件数分の {@link IncidentReportedEvent} を出すと、
 * コミット時に一斉に非同期プールへ入り、待ち行列（100件）を超えた分の通知が失われる。
 * 画面からの報告と手動生成は1件ずつなので、{@link IncidentReportedEvent} のまま。</p>
 */
@Getter
public class MaintenanceIncidentsGeneratedEvent extends BaseEvent {

    /** 生成したインシデントのID（1件以上） */
    private final List<Long> incidentIds;

    public MaintenanceIncidentsGeneratedEvent(List<Long> incidentIds) {
        super();
        this.incidentIds = List.copyOf(incidentIds);
    }
}
