package com.mannschaft.app.shift.event;

import com.mannschaft.app.common.event.BaseEvent;
import lombok.Getter;

/**
 * シフト表のアーカイブ解除（ARCHIVED → PUBLISHED）イベント（CMP-261203-1211 PR-2）。
 * 解除のトランザクション内で発行され、{@code AFTER_COMMIT} の購読者が次を行う。
 *
 * <ul>
 *   <li>{@code ShiftUnarchivedToTodoReopenListener}: アーカイブで取り消した ToDo を OPEN に戻す</li>
 *   <li>{@code ShiftBudgetConsumptionRecordListener#onShiftUnarchived}: 予算消化を計上し直す</li>
 * </ul>
 *
 * <p>公開通知は出さない（マスター裁定）。通知の購読者は {@link ShiftPublishedEvent} だけを購読するので、
 * 解除では {@link ShiftPublishedEvent} を発行せず、本イベントを使う。</p>
 */
@Getter
public class ShiftUnarchivedEvent extends BaseEvent {

    private final Long scheduleId;
    private final Long teamId;
    /** 解除した管理者のユーザーID。 */
    private final Long unarchivedByUserId;
    /** 解除で進めた後の公開世代（予算の計上先の世代）。 */
    private final long publicationGeneration;

    public ShiftUnarchivedEvent(Long scheduleId, Long teamId, Long unarchivedByUserId, long publicationGeneration) {
        super();
        this.scheduleId = scheduleId;
        this.teamId = teamId;
        this.unarchivedByUserId = unarchivedByUserId;
        this.publicationGeneration = publicationGeneration;
    }
}
