package com.mannschaft.app.cms.event;

import java.util.UUID;

/**
 * 承認不要設定により、掲載申請が即時に承認され写しが掲載された（CMP-261207-0834）。
 *
 * <p>即掲載の取引の中で発行し、commit 後に {@link BlogPublicationNotificationListener} が掲載先のスコープ管理者へ
 * 「掲載されました」を通知する（申請者本人は宛先から除く）。</p>
 *
 * @param requestId      申請 ID
 * @param copyPostId     写しの記事 ID
 * @param applicantId    申請者
 * @param teamId         掲載先チーム（組織なら NULL）
 * @param organizationId 掲載先組織（チームなら NULL）
 * @param title          掲載した題名
 */
public record BlogPublicationAutoPublishedEvent(UUID requestId, Long copyPostId, Long applicantId, Long teamId,
                                                Long organizationId, String title) {
}
