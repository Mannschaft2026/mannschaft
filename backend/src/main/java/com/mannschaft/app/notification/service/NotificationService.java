package com.mannschaft.app.notification.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.featuregate.ExtendedScopeTypeGuard;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.NotificationSourceTypeMapper;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.notification.NotificationErrorCode;
import com.mannschaft.app.notification.NotificationMapper;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.dto.NotificationResponse;
import com.mannschaft.app.notification.dto.NotificationStatsResponse;
import com.mannschaft.app.notification.dto.SnoozeRequest;
import com.mannschaft.app.notification.dto.UnreadCountResponse;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationRecipientRepository;
import com.mannschaft.app.notification.repository.NotificationRepository;
import com.mannschaft.app.notification.repository.PushSubscriptionRepository;
import com.mannschaft.app.scopefolder.entity.enums.ScopeType;
import com.mannschaft.app.scopefolder.service.MyScopeFolderQueryService;
import io.micrometer.core.annotation.Timed;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 通知サービス。通知のCRUD・既読管理・スヌーズを担当する。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class NotificationService {

    /** 除外するチームが無いときの番人値（チーム ID は常に正。空の IN を渡さない）。 */
    private static final List<Long> NO_TEAM = List.of(0L);

    private final NotificationRepository notificationRepository;
    private final PushSubscriptionRepository pushSubscriptionRepository;
    private final NotificationMapper notificationMapper;
    private final ConfirmableNotificationRecipientRepository confirmableNotificationRecipientRepository;

    /**
     * F00 Phase F セキュリティ漏れ修正で導入。通知発行先ユーザーが
     * 通知のソースコンテンツ ({@code sourceType} + {@code sourceId}) を閲覧可能か
     * を判定し、不可の場合は通知作成自体をスキップする (fail-soft, §11.1)。
     *
     * <p>設計書: {@code docs/features/F00_content_visibility_resolver.md} §11.1 / §13.5。
     */
    private final ContentVisibilityChecker visibilityChecker;

    /**
     * F15.3: マイスコープフォルダによる通知フィルタ用クエリサービス。
     * folderId 指定時にフォルダ内 scopeId 集合を取得する（設計書 §5.2.4）。
     */
    private final MyScopeFolderQueryService myScopeFolderQueryService;
    /**
     * 先行リリース（戦役 CMP-261201-2347 陣 A3-5b）: 閉鎖中は範囲外スコープ（委員会）の通知を一覧・未読件数・全件既読から外し、
     * ID 指定の操作は本人（見える人）に 403 {@code FEATURE_GATE_001} を返す。
     */
    private final ExtendedScopeTypeGuard extendedScopeTypeGuard;
    /**
     * CMP-261124-0159 PR-N（F00 §20.3.1）: 送り元が非公開チームで、閲覧者がそのチームの正式メンバー以上でない通知を
     * 一覧・未読件数・全件既読・個別操作から外す（共通の門の一括判定 1 回）。
     */
    private final NotificationTeamContentCap notificationTeamContentCap;

    /**
     * ユーザーの通知一覧をページング取得する。
     *
     * @param userId   ユーザーID
     * @param pageable ページング情報
     * @return 通知レスポンスのページ
     */
    @Timed(value = "mannschaft.repository.query", extraTags = {"operation", "NotificationService.listNotifications"})
    public Page<NotificationResponse> listNotifications(Long userId, Pageable pageable) {
        return listNotifications(userId, null, pageable);
    }

    /**
     * ユーザーの通知一覧を既読状態で絞り込んでページング取得する。
     *
     * @param userId   ユーザーID
     * @param isRead   既読状態（null なら両方）
     * @param pageable ページング情報
     * @return 通知レスポンスのページ
     */
    @Timed(value = "mannschaft.repository.query", extraTags = {"operation", "NotificationService.listNotifications"})
    public Page<NotificationResponse> listNotifications(Long userId, Boolean isRead, Pageable pageable) {
        Set<NotificationScopeType> closed = extendedScopeTypeGuard.closedConstantsOf(NotificationScopeType.class);
        // 送り元が非公開チームで本人が正式メンバー以上でない通知は出さない（F00 §20.3.1。判定は門の一括版 1 回）
        Set<Long> hiddenTeamIds = notificationTeamContentCap.findHiddenTeamIds(userId);
        Page<NotificationEntity> page;
        if (!hiddenTeamIds.isEmpty()) {
            page = closed.isEmpty()
                    ? notificationRepository.findVisibleByUserIdExcludingTeams(userId, isRead, hiddenTeamIds, pageable)
                    : notificationRepository.findVisibleByUserIdExcludingTeamsAndScopeTypes(
                            userId, isRead, closed, hiddenTeamIds, pageable);
        } else if (closed.isEmpty()) {
            page = isRead == null
                    ? notificationRepository.findByUserIdOrderByCreatedAtDesc(userId, pageable)
                    : notificationRepository.findByUserIdAndIsReadOrderByCreatedAtDesc(userId, isRead, pageable);
        } else {
            // 閉鎖中は範囲外スコープ（委員会）の通知を一覧から外す（拒否ではなく除外。陣 A3-5b）
            page = isRead == null
                    ? notificationRepository.findByUserIdAndScopeTypeNotInOrderByCreatedAtDescIdDesc(userId, closed, pageable)
                    : notificationRepository.findByUserIdAndIsReadAndScopeTypeNotInOrderByCreatedAtDescIdDesc(
                            userId, isRead, closed, pageable);
        }
        return enrichConfirmationStates(userId, page.map(notificationMapper::toNotificationResponse), pageable);
    }

    /**
     * 既存のサービス呼び出し向けに、既読条件なしでフォルダ単位の通知一覧を取得する。
     *
     * <p>{@code folderId} と {@code scopeType} の両方が指定されたときのみフォルダフィルタを適用する。
     * folderId の所有検証は {@link MyScopeFolderQueryService#getScopeIdsInFolder} 内で行われ、
     * 他人 folderId の場合は {@code SCOPE_FOLDER_NOT_FOUND} が投げられる（設計書 §9.7）。</p>
     *
     * @param userId    ユーザーID
     * @param folderId  フォルダID（任意。null ならフォルダで絞り込まない）
     * @param scopeType スコープタイプ（folderId と共に指定）
     * @param pageable  ページング
     * @return フィルタ済みの通知ページ
     */
    public Page<NotificationResponse> listNotificationsByFolder(
            Long userId, Long folderId, ScopeType scopeType, Pageable pageable) {
        if (folderId == null || scopeType == null) {
            return listNotifications(userId, pageable);
        }

        List<Long> scopeIds = myScopeFolderQueryService.getScopeIdsInFolder(userId, folderId);
        return listNotificationsInScopes(userId, toNotificationScopeType(scopeType), scopeIds, null, pageable);
    }

    /**
     * 本人の通知を、解決済みのスコープ ID 集合と既読状態で絞り込む。
     *
     * @param userId ユーザーID
     * @param scopeType 通知ドメインのスコープ種別
     * @param scopeIds 解決済みのスコープID一覧
     * @param isRead 既読状態（null なら両方）
     * @param pageable ページング情報
     * @return フィルタ済みの通知ページ
     */
    public Page<NotificationResponse> listNotificationsInScopes(
            Long userId, NotificationScopeType scopeType, List<Long> scopeIds, Boolean isRead, Pageable pageable) {
        if (scopeIds.isEmpty()) {
            return Page.empty(pageable);
        }
        List<Long> visibleScopeIds = scopeIds;
        if (scopeType == NotificationScopeType.TEAM) {
            // フォルダ内のチームのうち、親チーム上限を越えるチームの通知は出さない（F00 §20.3.1。門の一括版 1 回）
            Set<Long> hidden = notificationTeamContentCap.findHiddenTeamIds(userId, scopeIds);
            if (!hidden.isEmpty()) {
                visibleScopeIds = scopeIds.stream().filter(id -> !hidden.contains(id)).toList();
                if (visibleScopeIds.isEmpty()) {
                    return Page.empty(pageable);
                }
            }
        }

        Page<NotificationEntity> page = isRead == null
                ? notificationRepository.findByUserIdAndScopeTypeAndScopeIdInOrderByCreatedAtDesc(
                        userId, scopeType, visibleScopeIds, pageable)
                : notificationRepository.findByUserIdAndScopeTypeAndScopeIdInAndIsReadOrderByCreatedAtDesc(
                        userId, scopeType, visibleScopeIds, isRead, pageable);
        return enrichConfirmationStates(userId, page.map(notificationMapper::toNotificationResponse), pageable);
    }

    /**
     * scopefolder ドメインの {@link ScopeType} を通知ドメインの {@link NotificationScopeType} へ写像する。
     *
     * <p><b>値集合の関係</b>: {@code ScopeType} は {@code TEAM} / {@code ORGANIZATION} の 2 値のみで、
     * いずれも {@code NotificationScopeType} に同名の定数が存在する。したがって本写像は全域（total）であり、
     * 「写像できない値」は存在しない。逆に {@code NotificationScopeType} 側には
     * {@code PERSONAL} / {@code SYSTEM} / {@code FRIEND_TEAM} / {@code FRIEND_FOLDER} / {@code COMMITTEE}
     * が余分にあるが、マイスコープフォルダはチーム／組織しか分類しない（F15.3 §4.3）ため
     * それらがフォルダフィルタの引数に来ることはない。</p>
     *
     * <p><b>過去の経緯（switch → == 連鎖 → switch へ差し戻し）</b>:
     * enum に対する {@code switch} を書くと、javac が {@code $SwitchMap$...} を保持する
     * 合成クラス {@code NotificationService$1} を自動生成する。かつてクロスドメイン Entity 参照の
     * 番人（{@code CrossDomainEntityImportArchTest} / D-1）はこの合成クラスを除外しておらず、
     * 外側クラスの依存は凍結ストア済みでも合成クラスは別名のため「新規違反」と誤検出して CI が落ちて
     * いた（コミット {@code 598f56d09}）。当時はこれを {@code ==} による enum 参照比較へ書き換えて
     * 回避したが、これは番人の欠陥に対する対処療法であった。本 PR で D-1 番人自体に合成クラス除外
     * （{@code SyntheticClasses#isSynthetic}、{@code ACC_SYNTHETIC} 修飾子判定）を実装し根治したため、
     * ここでは {@code switch} 式へ差し戻す。網羅性がコンパイラに保証される形（{@code switch} 式・
     * 全 enum 定数を列挙）を維持すること。</p>
     *
     * <p><b>将来 {@code ScopeType} に定数が増えた場合（重要・{@code default} を足さないこと）</b>:
     * この {@code switch} 式には {@code TEAM} / {@code ORGANIZATION} の2ケースしか書いておらず、
     * <b>意図的に {@code default} を用意していない</b>。{@code ScopeType} は現時点で定数2つの
     * 純粋な enum であり、Java の {@code switch} 式は enum に対して既知の定数を網羅していれば
     * {@code default} 無しでコンパイルできる。{@code default} を足すとこの網羅性チェックが
     * 失われ、{@code ScopeType} に新しい定数が増えてもコンパイルが通ってしまい、写像漏れが
     * 実行時まで表面化しない状態に逆戻りする。「安全のため」と善意で {@code default} を
     * 足さないこと —— それは本メソッドをかつて {@code ==} 連鎖に歪めさせた事故
     * （上記の過去の経緯）と<b>同じ型の事故</b>である。{@code ScopeType} に定数を追加した際は、
     * ここに {@code case} を追加しない限り notification ドメインがコンパイルエラーになる。
     * これが最強の検知であり、実行時に未知値が来ることは enum である以上あり得ない。</p>
     *
     * <p>番人テスト {@code NotificationScopeTypeMappingTest} は
     * {@code ScopeType.values()} を全件ループして写像可能性を検査しており、コンパイル時の
     * 網羅性チェックと合わせた二重の守りとして<b>そのまま維持する</b>。</p>
     *
     * @param scopeType scopefolder ドメインのスコープ種別
     * @return 通知ドメインのスコープ種別
     */
    static NotificationScopeType toNotificationScopeType(ScopeType scopeType) {
        return switch (scopeType) {
            case TEAM -> NotificationScopeType.TEAM;
            case ORGANIZATION -> NotificationScopeType.ORGANIZATION;
        };
    }

    /**
     * ユーザーの未読通知件数を取得する。
     *
     * @param userId ユーザーID
     * @return 未読件数レスポンス
     */
    public UnreadCountResponse getUnreadCount(Long userId) {
        return new UnreadCountResponse(countVisibleNotifications(userId, Boolean.FALSE));
    }

    /**
     * 本人の通知のうち、指定チーム（親チーム上限を越えるチーム）から送られたものを除いた件数（個人ダッシュボード用。
     * CMP-261124-0159 PR-N）。閉鎖中スコープの扱いは呼び出し側の従来の取得と同じ（除かない）。
     *
     * @param isRead 既読状態（null なら総件数、false なら未読件数）
     */
    public long countExcludingTeams(Long userId, Boolean isRead, Set<Long> hiddenTeamIds) {
        return notificationRepository.countVisibleByUserIdExcludingTeams(
                userId, isRead, hiddenTeamIds.isEmpty() ? NO_TEAM : hiddenTeamIds);
    }

    /**
     * 本人の通知（新しい順）のうち、指定チームから送られたものを除いたもの（個人ダッシュボード用。CMP-261124-0159 PR-N）。
     *
     * @param isRead 既読状態（null なら両方）
     */
    public Page<NotificationResponse> listExcludingTeams(
            Long userId, Boolean isRead, Set<Long> hiddenTeamIds, Pageable pageable) {
        return notificationRepository.findVisibleByUserIdExcludingTeams(
                        userId, isRead, hiddenTeamIds.isEmpty() ? NO_TEAM : hiddenTeamIds, pageable)
                .map(notificationMapper::toNotificationResponse);
    }

    /**
     * 本人に見える通知の件数（一覧と同じ述語。閉鎖中の範囲外スコープと、親チーム上限を越えるチームの通知を数えない）。
     *
     * @param userId ユーザーID
     * @param isRead 既読状態（null なら総件数、false なら未読件数）
     * @return 件数
     */
    public long countVisibleNotifications(Long userId, Boolean isRead) {
        Set<NotificationScopeType> closed = extendedScopeTypeGuard.closedConstantsOf(NotificationScopeType.class);
        Set<Long> hiddenTeamIds = notificationTeamContentCap.findHiddenTeamIds(userId);
        if (!hiddenTeamIds.isEmpty()) {
            return closed.isEmpty()
                    ? notificationRepository.countVisibleByUserIdExcludingTeams(userId, isRead, hiddenTeamIds)
                    : notificationRepository.countVisibleByUserIdExcludingTeamsAndScopeTypes(
                            userId, isRead, closed, hiddenTeamIds);
        }
        if (isRead == null) {
            return closed.isEmpty()
                    ? notificationRepository.countByUserId(userId)
                    : notificationRepository.countVisibleByUserIdExcludingTeamsAndScopeTypes(
                            userId, null, closed, NO_TEAM);
        }
        if (Boolean.FALSE.equals(isRead)) {
            return closed.isEmpty()
                    ? notificationRepository.countByUserIdAndIsReadFalse(userId)
                    : notificationRepository.countByUserIdAndIsReadFalseAndScopeTypeNotIn(userId, closed);
        }
        return closed.isEmpty()
                ? notificationRepository.countVisibleByUserIdExcludingTeams(userId, Boolean.TRUE, NO_TEAM)
                : notificationRepository.countVisibleByUserIdExcludingTeamsAndScopeTypes(
                        userId, Boolean.TRUE, closed, NO_TEAM);
    }

    /**
     * 通知を既読にする。
     *
     * @param userId         ユーザーID
     * @param notificationId 通知ID
     * @return 更新された通知レスポンス
     */
    @Transactional
    public NotificationResponse markAsRead(Long userId, Long notificationId) {
        NotificationEntity entity = findVisibleNotificationOrThrow(userId, notificationId);

        // 冪等: 既読なら read_at を更新せず・保存もせず、現在の状態を 200 で返す（CMP-261030-0652）。
        // 所有者の確認（findNotificationOrThrow）を先に行うため、他人宛は未読・既読とも 404 のまま。
        if (entity.isAlreadyRead()) {
            return enrichConfirmationState(userId, notificationMapper.toNotificationResponse(entity));
        }

        entity.markAsRead();
        NotificationEntity saved = notificationRepository.save(entity);
        log.info("通知既読: userId={}, notificationId={}", userId, notificationId);
        return enrichConfirmationState(userId, notificationMapper.toNotificationResponse(saved));
    }

    /**
     * 通知を未読に戻す。
     *
     * @param userId         ユーザーID
     * @param notificationId 通知ID
     * @return 更新された通知レスポンス
     */
    @Transactional
    public NotificationResponse markAsUnread(Long userId, Long notificationId) {
        NotificationEntity entity = findVisibleNotificationOrThrow(userId, notificationId);

        if (!entity.isAlreadyRead()) {
            throw new BusinessException(NotificationErrorCode.ALREADY_UNREAD);
        }

        entity.markAsUnread();
        NotificationEntity saved = notificationRepository.save(entity);
        log.info("通知未読戻し: userId={}, notificationId={}", userId, notificationId);
        return enrichConfirmationState(userId, notificationMapper.toNotificationResponse(saved));
    }

    /**
     * 通知をスヌーズする。
     *
     * @param userId         ユーザーID
     * @param notificationId 通知ID
     * @param request        スヌーズリクエスト
     * @return 更新された通知レスポンス
     */
    @Transactional
    public NotificationResponse snoozeNotification(Long userId, Long notificationId, SnoozeRequest request) {
        NotificationEntity entity = findVisibleNotificationOrThrow(userId, notificationId);

        // 絶対時刻（オフセット付き）→ JST 壁時計に変換してから保存・比較する。
        // フロントは .toISOString()（UTC）で送るため、LocalDateTime で受けると Jackson が
        // オフセットを捨て、JST 固定 JVM の LocalDateTime.now() と約 9 時間ずれる。これを根治する。
        LocalDateTime snoozedUntilJst =
                request.getSnoozedUntil().atZoneSameInstant(ZoneId.of("Asia/Tokyo")).toLocalDateTime();
        if (snoozedUntilJst.isBefore(LocalDateTime.now())) {
            throw new BusinessException(NotificationErrorCode.INVALID_SNOOZE_TIME);
        }

        entity.snooze(snoozedUntilJst);
        NotificationEntity saved = notificationRepository.save(entity);
        log.info("通知スヌーズ: userId={}, notificationId={}, until={}", userId, notificationId, snoozedUntilJst);
        return enrichConfirmationState(userId, notificationMapper.toNotificationResponse(saved));
    }

    /**
     * ユーザーの未読通知を全て既読にする。
     *
     * @param userId ユーザーID
     * @return 既読にした件数
     */
    @Transactional
    public int markAllAsRead(Long userId) {
        Set<NotificationScopeType> closed = extendedScopeTypeGuard.closedConstantsOf(NotificationScopeType.class);
        // 閉鎖中は範囲外スコープ（委員会）の通知を既読にしない（一覧から外したものを書き換えない。陣 A3-5b）
        // 一覧から外した非公開チームの通知も既読にしない（F00 §20.3.1。件数で上限越えの通知の有無を漏らさない）
        Set<Long> hiddenTeamIds = notificationTeamContentCap.findHiddenTeamIds(userId);
        int count;
        if (!hiddenTeamIds.isEmpty()) {
            count = closed.isEmpty()
                    ? notificationRepository.markAllAsReadByUserIdExcludingTeams(userId, hiddenTeamIds)
                    : notificationRepository.markAllAsReadByUserIdExcludingTeamsAndScopeTypeNames(
                            userId, closed.stream().map(NotificationScopeType::name).toList(), hiddenTeamIds);
        } else {
            count = closed.isEmpty()
                    ? notificationRepository.markAllAsReadByUserId(userId)
                    : notificationRepository.markAllAsReadByUserIdExcludingScopeTypes(userId, closed);
        }
        log.info("通知全件既読: userId={}, count={}", userId, count);
        return count;
    }

    /**
     * 通知を作成する（内部利用）。organizationId なし版（後方互換）。
     *
     * @param userId           宛先ユーザーID
     * @param notificationType 通知種別
     * @param priority         優先度
     * @param title            タイトル
     * @param body             本文
     * @param sourceType       ソース種別
     * @param sourceId         ソースID
     * @param scopeType        スコープ種別
     * @param scopeId          スコープID
     * @param actionUrl        アクションURL
     * @param actorId          実行者ID
     * @return 作成された通知エンティティ
     */
    @Transactional
    public NotificationEntity createNotification(Long userId, String notificationType,
                                                  NotificationPriority priority, String title, String body,
                                                  String sourceType, Long sourceId,
                                                  NotificationScopeType scopeType, Long scopeId,
                                                  String actionUrl, Long actorId) {
        return createNotification(userId, notificationType, priority, title, body,
                sourceType, sourceId, scopeType, scopeId, actionUrl, actorId, null);
    }

    /**
     * 通知を作成する（内部利用）。organizationId あり版。
     *
     * <p>Phase 4-B: テナントシャーディング布石として organizationId を保持する。
     * 既存の呼び出し元との後方互換は organizationId=null で維持する。</p>
     *
     * @param userId           宛先ユーザーID
     * @param notificationType 通知種別
     * @param priority         優先度
     * @param title            タイトル
     * @param body             本文
     * @param sourceType       ソース種別
     * @param sourceId         ソースID
     * @param scopeType        スコープ種別
     * @param scopeId          スコープID
     * @param actionUrl        アクションURL
     * @param actorId          実行者ID
     * @param organizationId   組織ID（NULL許容・テナント絞り込み用）
     * @return 作成された通知エンティティ
     */
    @Transactional
    public NotificationEntity createNotification(Long userId, String notificationType,
                                                  NotificationPriority priority, String title, String body,
                                                  String sourceType, Long sourceId,
                                                  NotificationScopeType scopeType, Long scopeId,
                                                  String actionUrl, Long actorId, Long organizationId) {
        // ----------------------------------------------------------------
        // F00 Phase F: 通知発行前の visibility ガード (§11.1)
        // ----------------------------------------------------------------
        // sourceType を ReferenceType にマップして閲覧権を確認。閲覧不可の
        // ユーザーには通知を作らない (受信者リスト確定後の filterAccessible
        // 相当を、単発 createNotification 経路でも担保する)。
        //
        // fail-soft: ReferenceType に対応しない sourceType (例: MEMBER_PAYMENT)
        // や、sourceId が null の通知は visibility 判定対象外として通過させる。
        // これにより既存の Resolver 未配備 sourceType を破壊しない。
        boolean accessible = RecruitmentWaiverNotificationSourceGuard.applies(notificationType, sourceType)
                ? RecruitmentWaiverNotificationSourceGuard.canView(visibilityChecker, notificationType,
                        sourceType, sourceId, userId, scopeType, scopeId, actionUrl)
                : isAccessible(sourceType, sourceId, userId);
        if (!accessible) {
            log.warn("通知作成スキップ (visibility deny): userId={}, type={}, sourceType={}, sourceId={}",
                    userId, notificationType, sourceType, sourceId);
            return null;
        }

        NotificationEntity entity = NotificationEntity.builder()
                .userId(userId)
                .organizationId(organizationId)
                .notificationType(notificationType)
                .priority(priority)
                .title(title)
                .body(body)
                .sourceType(sourceType)
                .sourceId(sourceId)
                .scopeType(scopeType)
                .scopeId(scopeId)
                .actionUrl(actionUrl)
                .actorId(actorId)
                .build();

        NotificationEntity saved = notificationRepository.save(entity);
        log.info("通知作成: userId={}, type={}, orgId={}, notificationId={}",
                userId, notificationType, organizationId, saved.getId());
        return saved;
    }

    /**
     * 配信認可済み受信者向けの通知を作成する（配信＝受信権 統一・関所(1)通知）。
     *
     * <p>本メソッドは {@link #createNotification(Long, String, NotificationPriority, String, String,
     * String, Long, NotificationScopeType, Long, String, Long, Long)} の <b>visibility ガード
     * （{@code isAccessible} / {@code canView}）をスキップする</b>専用オーバーロードである。
     * 受信者が「配信母集団（{@code resolveOrgDistributionUserIds} がコンテンツの {@code includeSupporters}
     * トグル準拠で展開した集合）」に属することを呼び出し側で事前認可済みの場合にのみ使用する。</p>
     *
     * <p><b>なぜ専用経路が必要か</b>: 既存 {@code createNotification} の Phase F ガード
     * （§11.1）は SCHEDULE / SURVEY の {@code sourceType} を {@link ReferenceType} に解決し
     * {@code canView} で個別判定する。SURVEY の canView は結果閲覧（ResultsVisibility）軸も絡む
     * Resolver に委譲されるため、配信母集団に属する直属一般メンバー／配下チームメンバーへの
     * 公開通知が誤って deny されていた（(B) 通知レグレッションの真因＝関所(1)）。配信済みの受信者は
     * 母集団で事前認可されているため、ここでは二重の canView 判定を行わない。</p>
     *
     * <p><b>既存ガードは不変</b>: 既存 {@code createNotification} は他通知（個別通知・他ドメイン）の
     * Phase F ガードとしてそのまま機能する。本メソッドは別シグネチャの新設であり、一律バイパスではない。</p>
     *
     * @param userId           宛先ユーザーID（配信母集団で事前認可済みであること）
     * @param notificationType 通知種別
     * @param priority         優先度
     * @param title            タイトル
     * @param body             本文
     * @param sourceType       ソース種別
     * @param sourceId         ソースID
     * @param scopeType        スコープ種別
     * @param scopeId          スコープID
     * @param actionUrl        アクションURL
     * @param actorId          実行者ID
     * @return 作成された通知エンティティ（常に非 null。visibility deny によるスキップは発生しない）
     * @throws IllegalArgumentException 確定原本の照合が必須の募集免除通知をこの入口に渡した場合
     */
    @Transactional
    public NotificationEntity createNotificationPreAuthorized(
            Long userId, String notificationType,
            NotificationPriority priority, String title, String body,
            String sourceType, Long sourceId,
            NotificationScopeType scopeType, Long scopeId,
            String actionUrl, Long actorId) {
        if (RecruitmentWaiverNotificationSourceGuard.applies(notificationType, sourceType)) {
            throw new IllegalArgumentException("募集免除の通知には原本を照合する作成入口が必要です");
        }
        // 配信母集団で事前認可済みのため Phase F の isAccessible(canView) 二重判定はスキップする。
        NotificationEntity entity = NotificationEntity.builder()
                .userId(userId)
                .notificationType(notificationType)
                .priority(priority)
                .title(title)
                .body(body)
                .sourceType(sourceType)
                .sourceId(sourceId)
                .scopeType(scopeType)
                .scopeId(scopeId)
                .actionUrl(actionUrl)
                .actorId(actorId)
                .build();

        NotificationEntity saved = notificationRepository.save(entity);
        log.info("通知作成(配信認可済): userId={}, type={}, notificationId={}",
                userId, notificationType, saved.getId());
        return saved;
    }

    /**
     * 通知ソースに対する受信者の閲覧可否を判定する。
     *
     * <p>F00 Phase F セキュリティガード (§11.1)。{@code sourceType} を
     * {@link ReferenceType} に解決できない、または {@code sourceId} が null の
     * 通知は対象外として true を返す (fail-soft)。
     *
     * @param sourceType 通知 sourceType
     * @param sourceId   通知 sourceId
     * @param userId     受信者 userId
     * @return アクセス可能または判定対象外なら true
     */
    private boolean isAccessible(String sourceType, Long sourceId, Long userId) {
        if (sourceId == null) {
            return true;
        }
        Optional<ReferenceType> refType = NotificationSourceTypeMapper.resolve(sourceType);
        if (refType.isEmpty()) {
            return true;
        }
        return visibilityChecker.canView(refType.get(), sourceId, userId);
    }

    /**
     * 管理者向け通知統計を取得する。
     *
     * @return 通知統計レスポンス
     */
    public NotificationStatsResponse getStats() {
        long total = notificationRepository.count();
        long totalSubscriptions = pushSubscriptionRepository.count();

        // 全ユーザーの合計未読数・既読数をカスタムクエリで集計
        long unread = notificationRepository.countByIsReadFalse();
        long read = total - unread;

        return new NotificationStatsResponse(total, unread, read, totalSubscriptions);
    }

    private Page<NotificationResponse> enrichConfirmationStates(
            Long userId, Page<NotificationResponse> page, Pageable pageable) {
        List<NotificationResponse> enriched = enrichConfirmationStates(userId, page.getContent());
        return new PageImpl<>(enriched, pageable, page.getTotalElements());
    }

    private NotificationResponse enrichConfirmationState(Long userId, NotificationResponse response) {
        return enrichConfirmationStates(userId, List.of(response)).getFirst();
    }

    private List<NotificationResponse> enrichConfirmationStates(Long userId, List<NotificationResponse> responses) {
        List<Long> ids = responses.stream()
                .filter(response -> "CONFIRMABLE_NOTIFICATION".equals(response.getSourceType()))
                .map(NotificationResponse::getSourceId)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        if (ids.isEmpty()) {
            return responses;
        }
        Map<Long, Boolean> states = confirmableNotificationRecipientRepository
                .findConfirmationStatesByUserIdAndNotificationIdIn(userId, ids).stream()
                .collect(Collectors.toMap(row -> (Long) row[0], row -> (Boolean) row[1]));
        return responses.stream().map(response -> "CONFIRMABLE_NOTIFICATION".equals(response.getSourceType())
                ? response.toBuilder().isConfirmed(states.get(response.getSourceId())).build()
                : response).toList();
    }

    /**
     * 通知を取得する。存在しない場合は例外をスローする。
     */
    /**
     * 本人宛ての通知を取得し、閉鎖中に範囲外スコープ（委員会）のものなら 403 {@code FEATURE_GATE_001} にする（陣 A3-5b）。
     * 所有者の確認（他人宛・不在は 404）を先に行うため、閉鎖コードは本人（見える人）にだけ返る。
     */
    private NotificationEntity findVisibleNotificationOrThrow(Long userId, Long notificationId) {
        NotificationEntity entity = findNotificationOrThrow(userId, notificationId);
        // 送り元が非公開チームで本人が正式メンバー以上でない通知は、不在の通知と同一の 404（F00 §20.3.1・AC-0159-39）
        if (notificationTeamContentCap.isHidden(userId, entity.getScopeType(), entity.getScopeId())) {
            throw new BusinessException(NotificationErrorCode.NOTIFICATION_NOT_FOUND);
        }
        extendedScopeTypeGuard.requireInScope(entity.getScopeType());
        return entity;
    }

    private NotificationEntity findNotificationOrThrow(Long userId, Long notificationId) {
        return notificationRepository.findByIdAndUserId(notificationId, userId)
                .orElseThrow(() -> new BusinessException(NotificationErrorCode.NOTIFICATION_NOT_FOUND));
    }
}
