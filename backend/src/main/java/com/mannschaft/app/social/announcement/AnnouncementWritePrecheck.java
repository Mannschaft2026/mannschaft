package com.mannschaft.app.social.announcement;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * お知らせの書き込み（ピン留め・お知らせ化）の拒否判定を、書き込み取引の<b>前</b>に行う読み取り専用の事前判定（CMP-261218-1643）。
 *
 * <p>応答の作者照会は取引の外で書き込みより前に行う（照会が失敗したら何も書かない）。拒否される要求は照会せず従来の応答を
 * 返すため、拒否判定をここで先に済ませる。書き込み取引の中の判定・重複確認はそのまま残す（二重に守る）。
 * 判定の順序と応答コードは書き込み側（{@link AnnouncementFeedService#togglePin}・
 * {@link AnnouncementCreationService#createAnnouncement}）と同じで、認可は緩めも広げもしない。</p>
 *
 * <p>{@code @Transactional} を持たない（D-3T）。対象はチーム・組織の入口のみ（COMMITTEE の入口は無い）。</p>
 */
@Component
@RequiredArgsConstructor
public class AnnouncementWritePrecheck {

    /** ピン留め最大件数（スコープごと。{@code AnnouncementFeedService} と同じ値）。 */
    private static final int MAX_PIN_COUNT = 5;

    private final AnnouncementFeedRepository feedRepository;
    private final AnnouncementSourceResolver sourceResolver;
    private final AccessControlService accessControlService;

    /**
     * ピン留めトグルできることを確かめ、応答に載る作者 ID を返す（可視性は呼び出し元の Guard が判定済みであること）。
     *
     * @return 対象お知らせの作者 ID（null あり）
     */
    public Long assertPinnable(Long announcementId, Long requestUserId) {
        AnnouncementFeedEntity entity = feedRepository.findById(announcementId)
                .orElseThrow(() -> new BusinessException(AnnouncementErrorCode.ANNOUNCE_001));
        if (!accessControlService.isAdminOrAbove(
                requestUserId, entity.getScopeId(), entity.getScopeType().name())) {
            throw new BusinessException(AnnouncementErrorCode.ANNOUNCE_002);
        }
        if (!Boolean.TRUE.equals(entity.getIsPinned())
                && feedRepository.countByScopeTypeAndScopeIdAndIsPinnedTrueAndSourceDeletedAtIsNull(
                        entity.getScopeType(), entity.getScopeId()) >= MAX_PIN_COUNT) {
            throw new BusinessException(AnnouncementErrorCode.ANNOUNCE_004);
        }
        return entity.getAuthorId();
    }

    /** お知らせ化できること（元コンテンツ・作成資格・未登録）を確かめる。 */
    public void assertCreatable(AnnouncementScopeType scopeType, Long scopeId,
                                AnnouncementSourceType sourceType, Long sourceId, Long requestUserId) {
        AnnouncementSourceResolver.SourceInfo source =
                sourceResolver.resolveSourceInfo(scopeType, scopeId, sourceType, sourceId, requestUserId);
        if (!requestUserId.equals(source.authorId())
                && !accessControlService.isAdminOrAbove(requestUserId, scopeId, scopeType.name())) {
            throw new BusinessException(AnnouncementErrorCode.ANNOUNCE_006);
        }
        if (feedRepository.findBySourceTypeAndSourceIdAndScopeTypeAndScopeId(sourceType, sourceId, scopeType, scopeId)
                .isPresent()) {
            throw new BusinessException(AnnouncementErrorCode.ANNOUNCE_003);
        }
    }
}
