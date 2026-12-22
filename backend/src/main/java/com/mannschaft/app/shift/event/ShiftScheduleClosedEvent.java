package com.mannschaft.app.shift.event;

import com.mannschaft.app.common.event.BaseEvent;
import lombok.Getter;

/**
 * シフトスケジュールが「公開状態でなくなった」ことを表すイベント（CMP-260909-1445）。
 *
 * <p>{@link ShiftArchivedEvent} が ARCHIVED 遷移だけを表すのに対し、本イベントは
 * <b>アーカイブ以外</b>で公開が失効する経路を表す。生成元は論理削除
 * ({@link ShiftScheduleCloseReason#DELETED}) と、公開取消 PUBLISHED → ADJUSTING
 * ({@link ShiftScheduleCloseReason#UNPUBLISHED}。CMP-260910-1812 の遷移表で許可した唯一の公開後の後戻り)。</p>
 *
 * <p>いずれの経路でも、公開時に {@code ShiftPublishedEvent} を契機として積まれた
 * シフト予算の PLANNED 消化を残してはならない。残すと当該 allocation が
 * {@code SHIFT_BUDGET_012}（PLANNED 消化残存）で恒久的に削除不能になる。</p>
 *
 * <p>ARCHIVED を本イベントに含めない理由: ARCHIVED は Todo 自動キャンセル・変更依頼の
 * 自動 WITHDRAWN 化という別の購読者も持つ既存イベント {@link ShiftArchivedEvent} が
 * 表現しており、両方を発行すると同じ消化取消が二重に走る（{@code cancelAllForShift} は
 * 冪等なので実害は無いが、意図が読めなくなる）。経路とイベントは 1 対 1 に保つ。</p>
 */
@Getter
public class ShiftScheduleClosedEvent extends BaseEvent {

    private final Long scheduleId;
    /** 公開と取消を対応付ける単調増加世代。旧イベントは0。 */
    private final long publicationGeneration;
    private final Long teamId;
    /** 操作者のユーザーID。バッチ等の自動処理では null。 */
    private final Long actorUserId;
    private final ShiftScheduleCloseReason reason;

    public ShiftScheduleClosedEvent(Long scheduleId, Long teamId, Long actorUserId,
                                    ShiftScheduleCloseReason reason) {
        this(scheduleId, teamId, actorUserId, reason, 0L);
    }

    public ShiftScheduleClosedEvent(Long scheduleId, Long teamId, Long actorUserId,
                                    ShiftScheduleCloseReason reason, long publicationGeneration) {
        super();
        this.publicationGeneration = publicationGeneration;
        this.scheduleId = scheduleId;
        this.teamId = teamId;
        this.actorUserId = actorUserId;
        this.reason = reason;
    }
}
