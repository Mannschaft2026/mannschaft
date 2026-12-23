package com.mannschaft.app.cms.event;

import java.util.UUID;

/**
 * スコープ管理者が掲載申請を却下した（CMP-261207-0834）。
 *
 * <p>却下の取引の中で発行し、commit 後に {@link BlogPublicationNotificationListener} が申請者へ理由つきで通知する
 * （自分の申請を自分で却下したときは送らない）。</p>
 *
 * @param requestId       申請 ID
 * @param applicantId     申請者（強匿名化後は NULL）
 * @param reviewerId      却下した者
 * @param teamId          掲載先チーム（組織なら NULL）
 * @param organizationId  掲載先組織（チームなら NULL）
 * @param title           申請時の題名
 * @param rejectionReason 却下理由
 */
public record BlogPublicationRejectedEvent(UUID requestId, Long applicantId, Long reviewerId, Long teamId,
                                           Long organizationId, String title, String rejectionReason) {
}
