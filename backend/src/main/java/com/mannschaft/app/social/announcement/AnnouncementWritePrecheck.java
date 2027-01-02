package com.mannschaft.app.social.announcement;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.organization.service.OrganizationWaiverScopeLifecycleQuery;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.function.Supplier;

/**
 * チーム・組織のお知らせの拒否判定を保存取引の前に行い、親の共通ロックを使う保存取引へ渡す。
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
    private final AnnouncementFeedQueryRepository feedQueryRepository;
    private final AnnouncementSourceResolver sourceResolver;
    private final AnnouncementManageAuthority manageAuthority;
    private final ScopeLifecycleLockService locks;
    private final TeamWaiverScopeLifecycleQuery teams;
    private final OrganizationWaiverScopeLifecycleQuery organizations;
    private final AnnouncementScopedWriteTransaction writeTransaction;

    /** 認可前の親世代を保持する。拒否される要求ではロック行を作成しない。 */
    public ExpectedGeneration captureScope(AnnouncementScopeType type, Long scopeId, ErrorCode rejection) {
        var kind = ScopeLifecycleKind.valueOf(type.name());
        return new ExpectedGeneration(kind, scopeId, locks.readGeneration(kind, scopeId), rejection);
    }

    /** 認可・応答用作者照会の後、業務取引と同じ行ロックで親削除と直列化する。 */
    public <T> T writeInLiveScope(ExpectedGeneration scope, Supplier<T> write) {
        requireLiveScope(scope);
        return writeTransaction.execute(scope, write);
    }

    public void requireLiveScope(ExpectedGeneration scope) {
        var parent = switch (scope.kind()) {
            case TEAM -> teams.readCommittedState(scope.id());
            case ORGANIZATION -> organizations.readCommittedState(scope.id());
        };
        if (parent.isEmpty() || parent.get().deleted()) {
            throw new BusinessException(scope.rejectionCode());
        }
    }

    /** 解除の著者・管理者判定をロック前にも行う。呼び出し元で可視性を確認済み。 */
    public void assertDeletable(Long announcementId, Long userId) {
        var entity = feedRepository.findById(announcementId)
                .orElseThrow(() -> new BusinessException(AnnouncementErrorCode.ANNOUNCE_001));
        if (!userId.equals(entity.getAuthorId())
                && !manageAuthority.canManage(userId, entity.getScopeType(), entity.getScopeId())) {
            throw new BusinessException(AnnouncementErrorCode.ANNOUNCE_002);
        }
    }

    /**
     * ピン留めトグルできることを確かめ、応答に載る作者 ID を返す（可視性は呼び出し元の Guard が判定済みであること）。
     *
     * @return 対象お知らせの作者 ID（null あり）
     */
    public Long assertPinnable(Long announcementId, Long requestUserId) {
        AnnouncementFeedEntity entity = feedRepository.findById(announcementId)
                .orElseThrow(() -> new BusinessException(AnnouncementErrorCode.ANNOUNCE_001));
        if (!manageAuthority.canManage(requestUserId, entity.getScopeType(), entity.getScopeId())) {
            throw new BusinessException(AnnouncementErrorCode.ANNOUNCE_002);
        }
        if (!Boolean.TRUE.equals(entity.getIsPinned())
                && feedQueryRepository.countEffectivePinned(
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
                && !manageAuthority.canManage(requestUserId, scopeType, scopeId)) {
            throw new BusinessException(AnnouncementErrorCode.ANNOUNCE_006);
        }
        if (feedRepository.findBySourceTypeAndSourceIdAndScopeTypeAndScopeId(sourceType, sourceId, scopeType, scopeId)
                .isPresent()) {
            throw new BusinessException(AnnouncementErrorCode.ANNOUNCE_003);
        }
    }
}
