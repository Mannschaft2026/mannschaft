package com.mannschaft.app.social.announcement.payment;

import com.mannschaft.app.payment.constant.ContentGateType;
import com.mannschaft.app.payment.spi.ContentGateResolver;
import com.mannschaft.app.payment.spi.ContentGateTarget;
import com.mannschaft.app.social.announcement.AnnouncementFeedRepository;
import com.mannschaft.app.social.announcement.AnnouncementScopeType;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Optional;

/**
 * お知らせフィードの課金ゲート用スコープResolver。
 */
@Component
public class AnnouncementContentGateResolver implements ContentGateResolver {

    private final AnnouncementFeedRepository announcementFeedRepository;
    private final Clock wallClock;

    public AnnouncementContentGateResolver(AnnouncementFeedRepository announcementFeedRepository,
                                           @Qualifier("wallClock") Clock wallClock) {
        this.announcementFeedRepository = announcementFeedRepository;
        this.wallClock = wallClock;
    }
    @Override
    public String contentType() {
        return ContentGateType.ANNOUNCEMENT;
    }

    /**
     * 元コンテンツが削除されておらず、表示期間内（{@code startsAt} が未設定か現在以前、かつ {@code expiresAt} が未設定か未来）の
     * お知らせの所有スコープを返す。
     *
     * <p>表示開始前のお知らせはフィードに出ないため、課金ゲート判定 API でも「存在しない」と扱う（存在オラクル封じ。
     * CMP-261125-2120 範囲B）。境界は {@code startsAt == 現在} を表示中とする。</p>
     */
    @Override
    public Optional<ContentGateTarget> resolveForAccess(Long contentId) {
        LocalDateTime now = LocalDateTime.now(wallClock);
        return announcementFeedRepository.findById(contentId)
                .filter(feed -> feed.getSourceDeletedAt() == null)
                .filter(feed -> feed.getStartsAt() == null || !feed.getStartsAt().isAfter(now))
                .filter(feed -> feed.getExpiresAt() == null || feed.getExpiresAt().isAfter(now))
                .map(feed -> new ContentGateTarget(
                        feed.getId(),
                        feed.getScopeType() == AnnouncementScopeType.TEAM ? feed.getScopeId() : null,
                        feed.getScopeType() == AnnouncementScopeType.ORGANIZATION ? feed.getScopeId() : null));
    }

    @Override
    public boolean existsInScope(Long contentId, Long teamId, Long organizationId) {
        if (teamId != null) {
            return announcementFeedRepository.existsByIdAndScopeTypeAndScopeId(
                    contentId, AnnouncementScopeType.TEAM, teamId);
        }
        return organizationId != null
                && announcementFeedRepository.existsByIdAndScopeTypeAndScopeId(
                        contentId, AnnouncementScopeType.ORGANIZATION, organizationId);
    }
}
