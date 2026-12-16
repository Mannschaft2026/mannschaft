package com.mannschaft.app.cms.event;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * スコープ管理者が掲載申請を承認し、写しを作成・差し替えた（CMP-261207-0834）。
 *
 * <p>承認の取引の中で発行し、commit 後に {@link BlogPublicationNotificationListener} が申請者へ通知する
 * （自己承認では送らない）。</p>
 *
 * @param requestId      申請 ID
 * @param copyPostId     写しの記事 ID
 * @param applicantId    申請者（強匿名化後は NULL）
 * @param reviewerId     承認した者
 * @param teamId         掲載先チーム（組織なら NULL）
 * @param organizationId 掲載先組織（チームなら NULL）
 * @param title          掲載した題名
 * @param scheduledAt    写しがまだ公開されていないとき（予約掲載。差し替えた既存の写しが予約中のときも）の掲載予定日時
 *                       （業務ローカル時刻）。承認と同時に掲載されたなら NULL。通知の文言を写しの実際の状態で出し分ける
 */
public record BlogPublicationApprovedEvent(UUID requestId, Long copyPostId, Long applicantId, Long reviewerId,
                                           Long teamId, Long organizationId, String title,
                                           LocalDateTime scheduledAt) {
}
