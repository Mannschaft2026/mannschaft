package com.mannschaft.app.timeline.service;

import com.mannschaft.app.timeline.entity.TimelinePostEntity;

/**
 * 管理操作（編集・削除・ピン留め）の判定順 1・2 を通過した投稿（CMP-261216-0924）。
 *
 * <p>{@link TimelinePostAccessGuard#requireReachableForManagement} だけが作る（コンストラクタは同じパッケージに閉じ、
 * 作る場所は番人 {@code TimelinePostManagementEntryArchTest} が固定する）。{@link TimelinePostService} の管理操作は
 * これを受け取るので、到達判定（不在・削除済み→404、見えない→404）を通っていない投稿では呼べない。
 * 到達判定で取得した投稿をそのまま運ぶため、Service はトランザクションの中で同じ投稿を取り直さない
 * （検分の性能条件「同じ投稿の重複取得を追加しない」）。</p>
 *
 * <p>投稿は Entity だが、公開シグネチャに Entity を出さない（番人 D-1 API 境界）よう、取り出しは同じパッケージに限る。</p>
 */
public final class ReachableTimelinePost {

    private final TimelinePostEntity post;
    private final TimelinePostAccessGuard.ManagementOperation operation;

    ReachableTimelinePost(TimelinePostEntity post, TimelinePostAccessGuard.ManagementOperation operation) {
        this.post = post;
        this.operation = operation;
    }

    /** 到達判定で取得した投稿（トランザクションの外で取得したため永続化文脈から切り離されている）。 */
    TimelinePostEntity post() {
        return post;
    }

    /** 到達を判定した管理操作。別の操作に流用されていないかを Service が確かめる。 */
    TimelinePostAccessGuard.ManagementOperation operation() {
        return operation;
    }

    /** 投稿 ID。 */
    public Long postId() {
        return post.getId();
    }
}
