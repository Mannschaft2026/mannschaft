package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.bulletin.BulletinMapper;
import com.mannschaft.app.bulletin.ReadTrackingMode;
import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.bulletin.dto.ReadStatusResponse;
import com.mannschaft.app.bulletin.entity.BulletinReadStatusEntity;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.repository.BulletinReadStatusRepository;
import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.village.service.VillageBulletinAccessService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * 掲示板既読ステータスサービス。既読マーク・既読者一覧を担当する。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class BulletinReadStatusService {

    private final BulletinReadStatusRepository readStatusRepository;
    private final BulletinThreadRepository threadRepository;
    /** 親アンケートが下書きの間、専用スレッドを非著者から隠すゲート（CMP-261126-2258）。 */
    private final BulletinSurveyDraftGate surveyDraftGate;
    private final BulletinThreadService threadService;
    private final BulletinMapper bulletinMapper;
    private final BulletinAccessGuard accessGuard;
    /** F17.1 村掲示板グローバル方式: 村スコープの閲覧認可を委譲する。 */
    private final VillageBulletinAccessService villageBulletinAccessService;

    /**
     * スレッドを既読にする。既に既読の場合は何もしない。所属メンバーのみ。
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @param threadId  スレッドID
     * @param userId    ユーザーID
     */
    @Transactional
    public void markAsRead(ScopeType scopeType, Long scopeId, Long threadId, Long userId) {
        accessGuard.checkMembershipForWrite(userId, scopeType, scopeId);
        BulletinThreadEntity thread = threadService.findThreadOrThrow(scopeType, scopeId, threadId);

        if (readStatusRepository.existsByThreadIdAndUserId(threadId, userId)) {
            return;
        }

        BulletinReadStatusEntity entity = BulletinReadStatusEntity.builder()
                .threadId(threadId)
                .userId(userId)
                .build();
        readStatusRepository.save(entity);

        thread.incrementReadCount();
        threadRepository.save(thread);

        log.info("既読マーク: threadId={}, userId={}", threadId, userId);
    }

    /**
     * スレッドの既読者一覧を取得する。所属メンバーのみ。
     *
     * <p>設計書 §6（既読プライバシー）に従い、{@code read_tracking_mode} で個人情報の返却を制御する:</p>
     * <ul>
     *   <li>{@code INDIVIDUAL}（= 設計書 SHOW_READERS）: 既読者の配列をフル返却</li>
     *   <li>{@code COUNT_ONLY}（および NONE 相当）: 既読者の配列は返さず、件数のみを表示用に許容
     *       （本メソッドは空リストを返す。件数は {@link #getReadCount(Long)} で取得）</li>
     * </ul>
     *
     * <p>{@code filter=unread}（未読者一覧）は ADMIN のみ許可する（CRITICAL スレッドの確認漏れチェック用）。
     * 非 ADMIN が unread を指定した場合は 403。</p>
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @param threadId  スレッドID
     * @param userId    操作ユーザーID
     * @param filter    フィルタ（{@code "unread"} 指定時は ADMIN のみ）
     * @return 既読ステータスレスポンスリスト（プライバシーモードにより空配列の場合あり）
     */
    public List<ReadStatusResponse> listReadUsers(ScopeType scopeType, Long scopeId, Long threadId,
                                                  Long userId, String filter) {
        accessGuard.checkScopeContentAccess(userId, scopeType, scopeId);
        BulletinThreadEntity thread = threadService.findThreadOrThrow(scopeType, scopeId, threadId);

        // filter=unread は ADMIN のみ
        boolean unreadFilter = "unread".equalsIgnoreCase(filter);
        if (unreadFilter && !accessGuard.isAdmin(userId, scopeType, scopeId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }

        // 既読プライバシー: INDIVIDUAL（SHOW_READERS）のみ readers をフル返却。
        // COUNT_ONLY / NONE は個人情報を返さない（件数は read_count / getReadCount で取得）。
        // ADMIN は確認漏れチェックの責務があるため、モードに関わらず参照可能とする。
        boolean canSeeReaders = thread.getReadTrackingMode() == ReadTrackingMode.INDIVIDUAL
                || accessGuard.isAdmin(userId, scopeType, scopeId);
        if (!canSeeReaders) {
            return List.of();
        }

        List<BulletinReadStatusEntity> readStatuses = readStatusRepository.findByThreadIdOrderByReadAtDesc(threadId);
        return bulletinMapper.toReadStatusResponseList(readStatuses);
    }

    /**
     * スレッドの既読数を取得する。
     *
     * @param threadId スレッドID
     * @return 既読数
     */
    public long getReadCount(Long threadId) {
        return readStatusRepository.countByThreadId(threadId);
    }

    // ========================================================================
    // F17.1 村掲示板グローバル方式 — 既読系（グローバル経路）
    // ========================================================================

    /**
     * グローバル方式でスレッドを既読にする（F17.1 村掲示板グローバル方式）。
     *
     * <p>{@code threadId} のみで叩かれるため、スレッドの {@code scopeType} を逆引きして認可経路を分岐する。
     * VILLAGE は村可視性認可（閲覧可能 = 既読可能）、ORG/TEAM/PERSONAL は所属認可。既読済みなら何もしない。</p>
     *
     * @param threadId スレッド ID
     * @param userId   ユーザー ID
     */
    @Transactional
    public void markAsReadGlobal(Long threadId, Long userId) {
        BulletinThreadEntity thread = findThreadByIdOrThrow(threadId);
        if (thread.getScopeType() == ScopeType.VILLAGE) {
            villageBulletinAccessService.checkVillageBulletinViewAccess(thread.getScopeVillageId(), userId);
        } else if (!isTournamentScope(thread.getScopeType())) {
            accessGuard.checkMembershipForWrite(userId, thread.getScopeType(), thread.getScopeId());
        }
        // F08.7.1: 大会/ディビジョン連絡の既読化は閲覧可能なら可。閲覧は Controller が tx 外で認可済み
        // （BulletinTournamentScopeAccessGuard#checkThreadView・存在秘匿つき・D-3T。CMP-261116-0726）。
        markReadInternal(thread, userId);
    }

    /**
     * 一括既読の対象となる、閲覧者に見えるスレッド ID（CMP-261126-2258）。
     *
     * <p>親アンケートが閲覧者から隠れる下書きのスレッドは、一覧と同じ述語で除く（既読化もせず件数にも入れない。
     * 入れると隠しスレッドの存在が件数差で漏れる）。</p>
     */
    private List<Long> visibleThreadIds(ScopeType scopeType, Long scopeId, Long userId) {
        return threadRepository.findVisibleIdsByScopeTypeAndScopeIdIn(scopeType, List.of(scopeId),
                BulletinSurveyDraftGate.viewerParam(userId),
                surveyDraftGate.manageScopeIdsOf(userId, scopeType, scopeId));
    }

    /**
     * グローバル方式でスコープ内の全スレッドを一括既読にする（F17.1 村掲示板グローバル方式）。
     *
     * <p>FE は {@code POST /api/v1/bulletin/threads/read-all} に {@code scopeType / scopeId / scopeVillageId}
     * を渡す。VILLAGE は村可視性認可、ORG/TEAM/PERSONAL は所属認可を行ったうえで、スコープ内の未読スレッドを
     * すべて既読化する（既読済みは件数を二重計上しない）。</p>
     *
     * @param scopeType      スコープ種別
     * @param scopeId        スコープ ID（VILLAGE 時は 0）
     * @param scopeVillageId 村 ID（VILLAGE 時必須）
     * @param userId         ユーザー ID
     * @return 新たに既読化したスレッド件数
     */
    @Transactional
    public int markAllAsReadGlobal(ScopeType scopeType, Long scopeId, UUID scopeVillageId, Long userId) {
        List<Long> threadIds;
        if (scopeType == ScopeType.VILLAGE) {
            if (scopeVillageId == null) {
                throw new BusinessException(CommonErrorCode.COMMON_001);
            }
            villageBulletinAccessService.checkVillageBulletinViewAccess(scopeVillageId, userId);
            threadIds = threadRepository.findIdsByScopeVillageId(scopeVillageId);
        } else if (isTournamentScope(scopeType)) {
            // F08.7.1: 一括既読も閲覧可能なら可。閲覧は Controller が tx 外で認可済み
            // （BulletinTournamentScopeAccessGuard#checkListView・存在秘匿つき・D-3T。CMP-261116-0726）。
            threadIds = visibleThreadIds(scopeType, scopeId, userId);
        } else {
            // 件数（未読だった件数）を返す書き込みは中身の存在を漏らすため、閲覧の門を通す（F00 §20.3・CMP-261124-0159）。
            accessGuard.checkScopeContentAccess(userId, scopeType, scopeId);
            threadIds = visibleThreadIds(scopeType, scopeId, userId);
        }
        if (threadIds.isEmpty()) {
            return 0;
        }

        // 既読済みを 1 クエリで差し引き、未読のみを既読化（N+1 回避・件数二重計上防止）
        Set<Long> alreadyRead = new HashSet<>(readStatusRepository.findReadThreadIds(threadIds, userId));
        List<Long> unreadIds = threadIds.stream().filter(id -> !alreadyRead.contains(id)).toList();
        if (!unreadIds.isEmpty()) {
            List<BulletinReadStatusEntity> statuses = unreadIds.stream()
                    .<BulletinReadStatusEntity>map(id -> BulletinReadStatusEntity.builder().threadId(id).userId(userId).build())
                    .toList();
            readStatusRepository.saveAll(statuses);
            threadRepository.incrementReadCounts(unreadIds, LocalDateTime.now(UserZoneLocalDateTimeParser.SERVER_ZONE));
        }
        int marked = unreadIds.size();
        log.info("一括既読: scopeType={}, scopeId={}, villageId={}, userId={}, marked={}",
                scopeType, scopeId, scopeVillageId, userId, marked);
        return marked;
    }

    /**
     * グローバル方式でスレッドの既読者一覧を取得する（F17.1 村掲示板グローバル方式）。
     *
     * <p>{@code threadId} のみで叩かれるため、スレッドの {@code scopeType} を逆引きして認可経路を分岐する。
     * VILLAGE は村可視性認可、ORG/TEAM/PERSONAL は所属認可。既読プライバシー（{@code read_tracking_mode}）と
     * {@code filter=unread}（ADMIN/村モデレーターのみ）の制御は既存スコープ経路と同等とする。</p>
     *
     * @param threadId スレッド ID
     * @param userId   操作ユーザーID
     * @param filter   フィルタ（{@code "unread"} 指定時は ADMIN / 村モデレーターのみ）
     * @return 既読ステータスレスポンスリスト（プライバシーモードにより空配列の場合あり）
     */
    public List<ReadStatusResponse> listReadUsersGlobal(Long threadId, Long userId, String filter) {
        BulletinThreadEntity thread = findThreadByIdOrThrow(threadId);
        if (isTournamentScope(thread.getScopeType())) {
            // 大会/ディビジョン連絡は Controller が tx 外の判定（BulletinTournamentScopeAccessGuard#checkThreadReaders）
            // を経て listTournamentReadUsers を呼ぶ。本経路に来るのは呼び分けの誤りなので fail-closed で不在にする
            // （CMP-261116-0726）。
            throw new BusinessException(com.mannschaft.app.bulletin.BulletinErrorCode.THREAD_NOT_FOUND);
        }
        if (thread.getScopeType() != ScopeType.VILLAGE) {
            return listReadUsers(thread.getScopeType(), thread.getScopeId(), threadId, userId, filter);
        }
        // VILLAGE: 閲覧認可
        villageBulletinAccessService.checkVillageBulletinViewAccess(thread.getScopeVillageId(), userId);

        boolean unreadFilter = "unread".equalsIgnoreCase(filter);
        // filter=unread（未読者一覧）は村モデレーターのみ（確認漏れチェック用）。非モデレーターは 403。
        boolean isModerator = isVillageModerator(thread.getScopeVillageId(), userId);
        if (unreadFilter && !isModerator) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }

        // 既読プライバシー: INDIVIDUAL（SHOW_READERS）または村モデレーターのみ readers をフル返却。
        boolean canSeeReaders = thread.getReadTrackingMode() == ReadTrackingMode.INDIVIDUAL || isModerator;
        if (!canSeeReaders) {
            return List.of();
        }
        List<BulletinReadStatusEntity> readStatuses = readStatusRepository.findByThreadIdOrderByReadAtDesc(threadId);
        return bulletinMapper.toReadStatusResponseList(readStatuses);
    }

    /**
     * 大会/ディビジョン連絡スレッドの既読者一覧を取得する（F08.7.1・CMP-261116-0726）。
     *
     * <p>閲覧認可と投稿・管理権（モデレーター相当）の判定は、呼び出し側 Controller が tx 外で
     * {@code BulletinTournamentScopeAccessGuard#checkThreadReaders} により済ませ、その結果を {@code canModerate}
     * で渡す。本メソッドは bulletin ドメインの Repository だけを読む（他ドメインの例外を tx 内で catch しない
     * ことで rollback-only による 500 を防ぐ。AC-15）。</p>
     *
     * @param threadId    スレッド ID
     * @param canModerate 投稿・管理権（チーム代表/副代表・主催組織 ADMIN・SYSTEM_ADMIN）を持つか
     * @param filter      フィルタ（{@code "unread"} はモデレーター相当のみ。それ以外は 403 COMMON_002）
     * @return 既読ステータスレスポンスリスト（既読プライバシーにより空配列の場合あり）
     * @throws BusinessException スレッドが不在、または大会/ディビジョン連絡スレッドでない（BULLETIN_002・404）
     */
    public List<ReadStatusResponse> listTournamentReadUsers(Long threadId, boolean canModerate, String filter) {
        BulletinThreadEntity thread = findThreadByIdOrThrow(threadId);
        if (!isTournamentScope(thread.getScopeType())) {
            // 大会以外のスレッドはこの経路の認可を経ていない。fail-closed で不在にする。
            throw new BusinessException(com.mannschaft.app.bulletin.BulletinErrorCode.THREAD_NOT_FOUND);
        }
        if ("unread".equalsIgnoreCase(filter) && !canModerate) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        // 既読プライバシー: INDIVIDUAL またはモデレーター相当のみ既読者をフル返却。
        boolean canSeeReaders = thread.getReadTrackingMode() == ReadTrackingMode.INDIVIDUAL || canModerate;
        if (!canSeeReaders) {
            return List.of();
        }
        return bulletinMapper.toReadStatusResponseList(readStatusRepository.findByThreadIdOrderByReadAtDesc(threadId));
    }

    /**
     * 既読レコードを作成し、未既読の場合のみスレッドの既読数をインクリメントする。
     */
    private void markReadInternal(BulletinThreadEntity thread, Long userId) {
        if (readStatusRepository.existsByThreadIdAndUserId(thread.getId(), userId)) {
            return;
        }
        readStatusRepository.save(BulletinReadStatusEntity.builder()
                .threadId(thread.getId())
                .userId(userId)
                .build());
        thread.incrementReadCount();
        threadRepository.save(thread);
        log.info("既読マーク（グローバル）: threadId={}, userId={}", thread.getId(), userId);
    }

    /**
     * 村モデレーター判定（例外を投げずに boolean で返す）。{@code filter=unread} 可否判定に使う。
     */
    private boolean isVillageModerator(UUID villageId, Long userId) {
        try {
            villageBulletinAccessService.checkVillageBulletinModerator(villageId, userId);
            return true;
        } catch (BusinessException e) {
            return false;
        }
    }

    /**
     * スレッドを ID のみで取得する（グローバル方式の逆引き）。存在しなければ 404。
     */
    private BulletinThreadEntity findThreadByIdOrThrow(Long threadId) {
        BulletinThreadEntity thread = threadRepository.findById(threadId)
                .orElseThrow(() -> new BusinessException(
                        com.mannschaft.app.bulletin.BulletinErrorCode.THREAD_NOT_FOUND));
        // CMP-261126-2258: 親アンケートが下書きの間は非著者に不在と同一応答
        surveyDraftGate.requireVisible(thread, com.mannschaft.app.bulletin.BulletinErrorCode.THREAD_NOT_FOUND);
        return thread;
    }

    /** スレッドが大会/ディビジョン連絡スペースか。 */
    private static boolean isTournamentScope(ScopeType scopeType) {
        return scopeType == ScopeType.TOURNAMENT || scopeType == ScopeType.TOURNAMENT_DIVISION;
    }
}
