package com.mannschaft.app.cms.event;

import java.util.UUID;

/**
 * 個人記事の掲載申請（承認不要 OFF。PENDING）を受け付けた（CMP-261207-0834）。
 *
 * <p>申請の取引の中で発行し、commit 後に {@link BlogPublicationNotificationListener} が掲載先のスコープ管理者へ通知する。
 * 申請者本人は宛先から除く（スコープ管理者の自己申請。裁定 Q1=(a)）。</p>
 *
 * @param requestId      申請 ID
 * @param applicantId    申請者
 * @param teamId         掲載先チーム（組織なら NULL）
 * @param organizationId 掲載先組織（チームなら NULL）
 * @param title          申請時の題名
 */
public record BlogPublicationRequestedEvent(UUID requestId, Long applicantId, Long teamId, Long organizationId,
                                            String title) {
}
