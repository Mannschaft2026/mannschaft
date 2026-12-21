package com.mannschaft.app.social.service;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.social.FollowerType;
import com.mannschaft.app.social.event.TeamFriendNotificationEvent;
import com.mannschaft.app.social.SocialErrorCode;
import com.mannschaft.app.social.dto.FollowOperationResponse;
import com.mannschaft.app.social.dto.FollowTeamResponse;
import com.mannschaft.app.social.dto.PastForwardHandling;
import com.mannschaft.app.social.dto.TeamFriendListResponse;
import com.mannschaft.app.social.dto.TeamFriendView;
import com.mannschaft.app.social.entity.FollowEntity;
import com.mannschaft.app.social.entity.FriendContentForwardEntity;
import com.mannschaft.app.social.entity.TeamFriendEntity;
import com.mannschaft.app.social.entity.TeamFriendFollowOperationEntity;
import com.mannschaft.app.social.entity.TeamFriendPairStateEntity;
import com.mannschaft.app.social.repository.FollowRepository;
import com.mannschaft.app.social.repository.FriendContentForwardRepository;
import com.mannschaft.app.social.repository.TeamFriendRepository;
import com.mannschaft.app.team.service.TeamService;
import com.mannschaft.app.timeline.service.TimelineFriendForwardPostService;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * フレンドチーム関係ファサードサービス（F01.5 Phase 1）。
 *
 * <p>
 * チーム間のフォロー・フォロー解除・相互フォロー検知と、それに伴う監査ログ・通知発火を
 * 担当する。フレンド一覧取得は {@link TeamFriendQueryService} に、
 * 公開設定変更は {@link TeamFriendVisibilityService} に委譲する
 * （リファクタリング第4弾 Phase 4-B で分離）。
 * </p>
 *
 * <p>
 * 設計書: {@code docs/features/F01.5_team_friend_relationships.md}<br>
 * リファクタ設計書: {@code docs/refactoring/phase4_overview.md} §2
 * </p>
 *
 * <p>
 * 更新処理は調停行をロックする書込トランザクションで実行し、一覧は読み取り専用とする。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TeamFriendsService {

    /** {@code MANAGE_FRIEND_TEAMS} 権限の論理名 */
    private static final String PERM_MANAGE_FRIEND_TEAMS = "MANAGE_FRIEND_TEAMS";

    /** スコープ識別子（チーム） */
    private static final String SCOPE_TEAM = "TEAM";

    /** NOWAIT 競合発生時にクライアントに案内する再試行秒数 */
    private static final int NOWAIT_RETRY_AFTER_SECONDS = 5;

    private final FollowRepository followRepository;
    private final TeamFriendRepository teamFriendRepository;
    private final FriendContentForwardRepository friendContentForwardRepository;
    private final TimelineFriendForwardPostService timelineFriendForwardPostService;
    private final TeamService teamService;
    private final AccessControlService accessControlService;
    private final AuditLogService auditLogService;
    private final TeamFriendQueryService teamFriendQueryService;
    private final TeamFriendVisibilityService teamFriendVisibilityService;
    private final TeamFriendOperations friendOperations;
    private final CacheManager cacheManager;
    private final EntityManager entityManager;

    /**
     * Issue #2834 / CMP-056 第1群ロットB: フレンド成立／解除の通知は業務コミット後に配送リスナーへ
     * 委譲する（{@code TeamFriendNotificationListener}）。本サービスは通知を直接組み立てない。
     * これにより PR #2861 の Codex 検分 P1 が自認していた「通知の DB 例外が rollback-only を立てて
     * フレンド成立／解除ごと巻き戻す」構造欠陥が根治される。
     */
    private final ApplicationEventPublisher applicationEventPublisher;

    // ═════════════════════════════════════════════════════════════
    // 1. チーム間フォロー + 相互フォロー検知
    // ═════════════════════════════════════════════════════════════

    /** 既存クライアントのフォロー。 */
    @CacheEvict(value = "teamFriendList", allEntries = true)
    public FollowTeamResponse follow(Long teamId, Long targetTeamId, Long userId) {
        return follow(teamId, targetTeamId, userId, null);
    }

    /** 発行済み操作、または旧クライアントの要求をペア単位で確定する。 */
    @CacheEvict(value = "teamFriendList", allEntries = true)
    public FollowTeamResponse follow(Long teamId, Long targetTeamId, Long userId, UUID operationId) {
        requireFollowable(teamId, targetTeamId, userId);
        boolean aToB = teamId < targetTeamId;
        TeamFriendPairStateEntity pair = findPair(teamId, targetTeamId, userId, operationId);
        try {
            FollowTeamResponse result = friendOperations.withPair(pair,
                    locked -> applyFollow(locked, teamId, targetTeamId, userId, operationId, aToB));
            if (result == null) {
                throw new BusinessException(SocialErrorCode.FRIEND_ALREADY_FOLLOWING);
            }
            return result;
        } catch (TeamFriendOperations.PairBusyException exception) {
            if (operationId == null) {
                throw new BusinessException(SocialErrorCode.FRIEND_NOWAIT_TIMEOUT, exception);
            }
            return FollowTeamResponse.builder()
                    .followerTeamId(teamId)
                    .followedTeamId(targetTeamId)
                    .retryAfterSeconds(NOWAIT_RETRY_AFTER_SECONDS)
                    .build();
        }
    }

    public FollowOperationResponse prepareFollow(Long teamId, Long targetTeamId, Long userId) {
        requireFollowable(teamId, targetTeamId, userId);
        return friendOperations.prepare(teamId, targetTeamId, userId);
    }

    private void requireFollowable(Long teamId, Long targetTeamId, Long userId) {
        if (teamId == null || targetTeamId == null) {
            throw new BusinessException(SocialErrorCode.FRIEND_TARGET_TEAM_NOT_FOUND);
        }
        if (teamId.equals(targetTeamId)) {
            throw new BusinessException(SocialErrorCode.FRIEND_CANNOT_SELF_FOLLOW);
        }
        requireManageFriendTeams(userId, teamId);
        if (!teamService.isFollowableTeam(targetTeamId)) {
            throw new BusinessException(SocialErrorCode.FRIEND_TARGET_TEAM_NOT_FOUND);
        }
    }

    private TeamFriendPairStateEntity findPair(long teamId, long targetTeamId, long userId, UUID operationId) {
        if (operationId == null) {
            return friendOperations.ensurePair(teamId, targetTeamId);
        }
        var pair = friendOperations.findPair(teamId, targetTeamId)
                .orElseThrow(() -> new BusinessException(SocialErrorCode.FRIEND_FOLLOW_OPERATION_INVALID));
        friendOperations.requireValid(pair, operationId, userId, teamId < targetTeamId);
        return pair;
    }

    private FollowTeamResponse applyFollow(TeamFriendPairStateEntity pair, long teamId, long targetTeamId,
                                           long userId, UUID operationId, boolean aToB) {
        TeamFriendFollowOperationEntity operation = operationId == null ? null
                : friendOperations.lockOperation(pair, operationId, userId, aToB);
        if (operation == null && pair.generation(aToB) != 0) {
            throw new BusinessException(SocialErrorCode.FRIEND_FOLLOW_OPERATION_INVALID);
        }

        FollowEntity follow = directedFollow(teamId, targetTeamId).orElse(null);
        FollowEntity reverseFollow = directedFollow(targetTeamId, teamId).orElse(null);
        var existingFriend = reverseFollow == null ? null
                : teamFriendRepository.findByTeamAIdAndTeamBId(pair.getTeamAId(), pair.getTeamBId()).orElse(null);
        boolean replay = operation != null && operation.getAppliedFollowId() != null;
        if (replay && (follow == null || !operation.getAppliedFollowId().equals(follow.getId()))) {
            throw new BusinessException(SocialErrorCode.FRIEND_FOLLOW_OPERATION_INVALID);
        }

        boolean repair = follow != null && reverseFollow != null && existingFriend == null;
        if (follow != null && !repair && !replay) {
            return null;
        }

        boolean createdFollow = follow == null;
        if (createdFollow) {
            follow = followRepository.save(FollowEntity.builder()
                    .followerType(FollowerType.TEAM).followerId(teamId)
                    .followedType(FollowerType.TEAM).followedId(targetTeamId).build());
            // 既存環境ごとのDB列精度に合わせ、同じ操作の再送と同じ時刻を返す。
            entityManager.refresh(follow);
            recordFollowAudit(userId, teamId, targetTeamId, follow.getId());
        }

        TeamFriendEntity friend = existingFriend;
        if (reverseFollow != null && friend == null) {
            friend = establishFriend(pair, aToB, follow, reverseFollow, teamId, targetTeamId, userId);
        }
        if (operation != null && !replay) {
            operation.apply(follow.getId(), createdFollow, friendOperations.utcNow());
        }
        if (repair && operation == null) {
            // キーなしの重複は従来どおり409だが、修復がコミットされた後にキャッシュも失効させる。
            TeamFriendOperations.afterCommit(() -> {
                var cache = cacheManager.getCache("teamFriendList");
                if (cache != null) {
                    cache.clear();
                }
            });
            return null;
        }
        return followResponse(teamId, targetTeamId, follow, friend);
    }

    private Optional<FollowEntity> directedFollow(long teamId, long targetTeamId) {
        return followRepository.findByFollowerTypeAndFollowerIdAndFollowedTypeAndFollowedId(
                FollowerType.TEAM, teamId, FollowerType.TEAM, targetTeamId);
    }

    private TeamFriendEntity establishFriend(TeamFriendPairStateEntity pair, boolean aToB,
                                             FollowEntity follow, FollowEntity reverseFollow,
                                             long teamId, long targetTeamId, long userId) {
        var friend = teamFriendRepository.save(TeamFriendEntity.builder()
                .teamAId(pair.getTeamAId()).teamBId(pair.getTeamBId())
                .aFollowId(aToB ? follow.getId() : reverseFollow.getId())
                .bFollowId(aToB ? reverseFollow.getId() : follow.getId())
                .establishedAt(LocalDateTime.now()).isPublic(false).build());
        entityManager.refresh(friend);
        recordFriendEstablishedAudit(userId, friend);
        applicationEventPublisher.publishEvent(new TeamFriendNotificationEvent(
                TeamFriendNotificationEvent.Kind.ESTABLISHED, teamId, targetTeamId, friend.getId(), userId));
        return friend;
    }

    private FollowTeamResponse followResponse(long teamId, long targetTeamId, FollowEntity follow,
                                               TeamFriendEntity friend) {
        var response = FollowTeamResponse.builder()
                .followId(follow.getId()).followerTeamId(teamId).followedTeamId(targetTeamId)
                .createdAt(follow.getCreatedAt()).mutual(friend != null);
        if (friend != null) {
            response.teamFriendId(friend.getId()).establishedAt(friend.getEstablishedAt()).isPublic(friend.getIsPublic());
        }
        return response.build();
    }

    // ═════════════════════════════════════════════════════════════
    // 2. フォロー解除 + フレンド解除 + 過去転送処理（3モード）
    // ═════════════════════════════════════════════════════════════

    /**
     * 自チームが他チームへのフォローを解除する。相互フォロー状態だった場合は
     * フレンド関係（{@link TeamFriendEntity}）も自動削除する。
     *
     * <p>
     * 過去転送投稿（{@link FriendContentForwardEntity}）の扱いは {@code mode}
     * に従って 3 モードで分岐する:
     * </p>
     *
     * <ul>
     *   <li>{@link PastForwardHandling#KEEP}: 転送履歴を保持（既定）</li>
     *   <li>{@link PastForwardHandling#SOFT_DELETE}: 転送投稿を論理削除し
     *       {@code is_revoked = TRUE} を立てる</li>
     *   <li>{@link PastForwardHandling#ARCHIVE}: 転送投稿の
     *       {@code scope_type} を {@code FRIEND_ARCHIVE} に変更し通常タイムラインから除外</li>
     * </ul>
     *
     * <p>
     * 設計書 §6 の方針により、B→A のフォロー（相手側）は自動削除しない。片方向
     * フォロー状態が残り、相手チームが自発的に解除するまで維持される。
     * </p>
     *
     * @param teamId       自チーム ID
     * @param targetTeamId フォロー解除先チーム ID
     * @param mode         過去転送投稿の扱い（null の場合は {@link PastForwardHandling#KEEP} が適用される）
     * @param userId       操作実行者のユーザー ID
     * @throws BusinessException 権限不足・フォロー関係不存在時
     */
    @CacheEvict(value = "teamFriendList", allEntries = true)
    public void unfollow(Long teamId, Long targetTeamId, PastForwardHandling mode, Long userId) {
        unfollow(teamId, targetTeamId, mode, userId, null);
    }

    /** 発行済みの操作、または従来の方向指定で取消を確定する。 */
    @CacheEvict(value = "teamFriendList", allEntries = true)
    public void unfollow(Long teamId, Long targetTeamId, PastForwardHandling mode, Long userId, UUID operationId) {
        if (teamId == null || targetTeamId == null) {
            throw new BusinessException(SocialErrorCode.FRIEND_FOLLOW_NOT_FOUND);
        }
        if (teamId.equals(targetTeamId)) {
            throw new BusinessException(SocialErrorCode.FRIEND_CANNOT_SELF_FOLLOW);
        }
        accessControlService.checkPermission(userId, teamId, SCOPE_TEAM, PERM_MANAGE_FRIEND_TEAMS);
        var pair = operationId == null ? findPairForLegacyCancellation(teamId, targetTeamId)
                : findPair(teamId, targetTeamId, userId, operationId);
        try {
            friendOperations.withPair(pair, locked -> {
                applyCancellation(locked, teamId, targetTeamId, mode, userId, operationId);
                return null;
            });
        } catch (TeamFriendOperations.PairBusyException exception) {
            throw new BusinessException(SocialErrorCode.FRIEND_NOWAIT_TIMEOUT, exception);
        }
    }

    private TeamFriendPairStateEntity findPairForLegacyCancellation(long teamId, long targetTeamId) {
        return friendOperations.findPair(teamId, targetTeamId).orElseGet(() -> {
            if (directedFollow(teamId, targetTeamId).isEmpty()) {
                throw new BusinessException(SocialErrorCode.FRIEND_FOLLOW_NOT_FOUND);
            }
            return friendOperations.ensurePair(teamId, targetTeamId);
        });
    }

    private void applyCancellation(TeamFriendPairStateEntity pair, long teamId, long targetTeamId,
                                   PastForwardHandling mode, long userId, UUID operationId) {
        boolean aToB = teamId < targetTeamId;
        var operation = operationId == null ? null : friendOperations.lockOperation(pair, operationId, userId, aToB);
        var follow = directedFollow(teamId, targetTeamId).orElse(null);
        if (operation != null && (!operation.isCreatedFollow()
                || follow == null || !follow.getId().equals(operation.getAppliedFollowId()))) {
            // 既存フォローを使った不整合修復は、操作の失効だけで取り消す。
            friendOperations.discard(operation);
            return;
        }
        if (follow == null) {
            throw new BusinessException(SocialErrorCode.FRIEND_FOLLOW_NOT_FOUND);
        }

        PastForwardHandling effectiveMode = mode != null ? mode : PastForwardHandling.KEEP;
        var friendOpt = teamFriendRepository.findByTeamAIdAndTeamBId(pair.getTeamAId(), pair.getTeamBId());

        // 5. 過去転送投稿の処理（フレンド関係が成立していた場合のみ意味を持つ）
        if (friendOpt.isPresent()) {
            handlePastForwards(teamId, targetTeamId, effectiveMode, userId);
        }

        // 6. team_friends 物理削除 — team_friend_folder_members は FK CASCADE で自動削除
        friendOpt.ifPresent(friend -> {
            teamFriendRepository.deleteByTeamAIdAndTeamBId(friend.getTeamAId(), friend.getTeamBId());
            log.info("フレンド関係解除: teamFriendId={}, teamAId={}, teamBId={}, mode={}",
                    friend.getId(), friend.getTeamAId(), friend.getTeamBId(), effectiveMode);
        });

        // 7. follows 削除
        followRepository.delete(follow);
        pair.advance(aToB, friendOperations.utcNow());

        // 8. 監査ログ + 通知発火（Phase 2: FRIEND_DISSOLVED）
        recordUnfollowAudit(userId, teamId, targetTeamId, effectiveMode);
        friendOpt.ifPresent(friend -> {
            recordFriendDissolvedAudit(userId, friend, effectiveMode);
            // 両チームの ADMIN への FRIEND_DISSOLVED 通知は業務コミット後に配送する
            //（Issue #2834 / CMP-056 第1群ロットB）。
            applicationEventPublisher.publishEvent(new TeamFriendNotificationEvent(
                    TeamFriendNotificationEvent.Kind.DISSOLVED,
                    teamId, targetTeamId, friend.getId(), userId));
        });
    }

    /**
     * 過去転送投稿（双方向の両チームから出発したものすべて）を {@code mode} に従って処理する。
     *
     * @param teamId        自チーム ID（解除操作を行っている側）
     * @param targetTeamId  相手チーム ID
     * @param mode          過去転送投稿の扱い
     * @param userId        操作実行者のユーザー ID
     */
    private void handlePastForwards(Long teamId, Long targetTeamId,
                                    PastForwardHandling mode, Long userId) {
        if (mode == PastForwardHandling.KEEP) {
            return;
        }

        // 自チームが転送した（source = 相手チーム）履歴
        List<FriendContentForwardEntity> outgoing = friendContentForwardRepository
                .findByForwardingTeamIdAndIsRevokedFalseOrderByForwardedAtDesc(
                        teamId, Pageable.unpaged());
        // 相手チームが転送した（source = 自チーム）履歴
        List<FriendContentForwardEntity> incoming = friendContentForwardRepository
                .findByForwardingTeamIdAndIsRevokedFalseOrderByForwardedAtDesc(
                        targetTeamId, Pageable.unpaged());

        for (FriendContentForwardEntity fwd : outgoing) {
            if (!targetTeamId.equals(fwd.getSourceTeamId())) {
                continue;
            }
            applyForwardHandling(fwd, mode, userId);
        }
        for (FriendContentForwardEntity fwd : incoming) {
            if (!teamId.equals(fwd.getSourceTeamId())) {
                continue;
            }
            applyForwardHandling(fwd, mode, userId);
        }
    }

    /**
     * 単一の転送レコードに対して解除時処理を適用する。
     *
     * @param fwd    転送レコード
     * @param mode   処理モード（KEEP は呼び出し側で除外済み）
     * @param userId 操作実行者のユーザー ID
     */
    private void applyForwardHandling(FriendContentForwardEntity fwd,
                                      PastForwardHandling mode, Long userId) {
        if (mode == PastForwardHandling.SOFT_DELETE
                && timelineFriendForwardPostService.softDeleteFriendForwardPostIfPresent(fwd.getForwardedPostId())) {
            fwd.revoke(userId);
            friendContentForwardRepository.save(fwd);
        }
        if (mode == PastForwardHandling.ARCHIVE) {
            timelineFriendForwardPostService.archiveFriendForwardPost(fwd.getForwardedPostId());
        }
    }

    // ═════════════════════════════════════════════════════════════
    // 3. フレンド一覧取得（TeamFriendQueryService へ委譲）
    // ═════════════════════════════════════════════════════════════

    /**
     * 自チームのフレンドチーム一覧を取得する。{@link TeamFriendQueryService} へ委譲する。
     *
     * @param teamId     自チーム ID
     * @param userId     閲覧者ユーザー ID
     * @param pageable   ページング
     * @param publicOnly {@code true} の場合 {@code is_public = TRUE} のみ返却（SUPPORTER 向け）
     * @return フレンドチーム一覧
     */
    @Transactional(readOnly = true)
    public Page<TeamFriendView> listFriends(Long teamId, Long userId,
                                            Pageable pageable, boolean publicOnly) {
        return teamFriendQueryService.listFriends(teamId, userId, pageable, publicOnly);
    }

    /**
     * {@link TeamFriendListResponse} として整形したレスポンスを返却する。
     * {@link TeamFriendQueryService} へ委譲する。
     *
     * @param teamId     自チーム ID
     * @param userId     閲覧者ユーザー ID
     * @param pageable   ページング
     * @param publicOnly SUPPORTER 向け {@code is_public} 絞り込みフラグ
     * @return レスポンス
     */
    @Transactional(readOnly = true)
    public TeamFriendListResponse listFriendsResponse(Long teamId, Long userId,
                                                      Pageable pageable, boolean publicOnly) {
        return teamFriendQueryService.listFriendsResponse(teamId, userId, pageable, publicOnly);
    }

    // ═════════════════════════════════════════════════════════════
    // 4. 公開設定変更（TeamFriendVisibilityService へ委譲）
    // ═════════════════════════════════════════════════════════════

    /**
     * フレンド関係の公開設定（{@code is_public}）を変更する。
     * {@link TeamFriendVisibilityService} へ委譲する。
     *
     * @param teamId       自チーム ID
     * @param teamFriendId フレンド関係 ID
     * @param isPublic     公開フラグ
     * @param userId       操作実行者のユーザー ID
     */
    public void setVisibility(Long teamId, Long teamFriendId, boolean isPublic, Long userId) {
        if (!accessControlService.isAdmin(userId, teamId, SCOPE_TEAM)) {
            throw new BusinessException(SocialErrorCode.FRIEND_VISIBILITY_ADMIN_ONLY);
        }
        var friend = teamFriendRepository.findById(teamFriendId)
                .orElseThrow(() -> new BusinessException(SocialErrorCode.FRIEND_RELATION_NOT_FOUND));
        if (!friend.getTeamAId().equals(teamId) && !friend.getTeamBId().equals(teamId)) {
            throw new BusinessException(SocialErrorCode.FRIEND_VISIBILITY_ADMIN_ONLY);
        }
        var pair = friendOperations.ensurePair(friend.getTeamAId(), friend.getTeamBId());
        try {
            friendOperations.withPair(pair, locked -> {
                teamFriendVisibilityService.setVisibility(teamId, teamFriendId, isPublic, userId);
                return null;
            });
        } catch (TeamFriendOperations.PairBusyException exception) {
            throw new BusinessException(SocialErrorCode.FRIEND_NOWAIT_TIMEOUT, exception);
        }
    }

    // ═════════════════════════════════════════════════════════════
    // 権限・監査ログのヘルパー
    // ═════════════════════════════════════════════════════════════

    /**
     * ADMIN または {@code MANAGE_FRIEND_TEAMS} 権限を保持していることを要求する。
     * 失敗時は 403 に相当する {@link BusinessException} をスローする。
     *
     * <p>
     * ADMIN にはデフォルトで {@code MANAGE_FRIEND_TEAMS} が付与される仕様のため、
     * {@link AccessControlService#checkPermission(Long, Long, String, String)}
     * の一度の判定で ADMIN / DEPUTY_ADMIN（権限保持）の両方を網羅できる。ただし
     * {@code AccessControlService} は内部で {@link com.mannschaft.app.common.CommonErrorCode#COMMON_002}
     * （403）をスローするため、Service 呼び出し側では独自の
     * {@link SocialErrorCode#FRIEND_INSUFFICIENT_PERMISSION} を使いたい場合は
     * {@code hasPermission} で事前判定する必要がある。ここでは監査性を優先し
     * 既存ヘルパーの {@link AccessControlService#checkPermission} を採用する。
     * </p>
     *
     * @param userId ユーザー ID
     * @param teamId チーム ID
     */
    void requireManageFriendTeams(Long userId, Long teamId) {
        accessControlService.checkPermission(userId, teamId, SCOPE_TEAM, PERM_MANAGE_FRIEND_TEAMS);
    }

    /**
     * フォロー実行の監査ログを記録する。
     */
    private void recordFollowAudit(Long userId, Long followerTeamId,
                                   Long followedTeamId, Long followId) {
        TeamFriendOperations.afterCommit(() -> auditLogService.record(
                "TEAM_FOLLOW", userId, null,
                followerTeamId, null,
                null, null, null,
                String.format(
                        "{\"follower_team_id\":%d,\"followed_team_id\":%d,\"follow_id\":%d}",
                        followerTeamId, followedTeamId, followId)));
    }

    /**
     * フォロー解除の監査ログを記録する。
     */
    private void recordUnfollowAudit(Long userId, Long followerTeamId,
                                     Long followedTeamId, PastForwardHandling mode) {
        TeamFriendOperations.afterCommit(() -> auditLogService.record(
                "TEAM_UNFOLLOW", userId, null,
                followerTeamId, null,
                null, null, null,
                String.format(
                        "{\"follower_team_id\":%d,\"followed_team_id\":%d,\"past_forward_handling\":\"%s\"}",
                        followerTeamId, followedTeamId, mode.name())));
    }

    /**
     * フレンド成立の監査ログを記録する。
     */
    private void recordFriendEstablishedAudit(Long userId, TeamFriendEntity friend) {
        TeamFriendOperations.afterCommit(() -> auditLogService.record(
                "FRIEND_ESTABLISHED", userId, null,
                friend.getTeamAId(), null,
                null, null, null,
                String.format(
                        "{\"team_a_id\":%d,\"team_b_id\":%d,\"team_friend_id\":%d}",
                        friend.getTeamAId(), friend.getTeamBId(), friend.getId())));
    }

    /**
     * フレンド解除の監査ログを記録する。
     */
    private void recordFriendDissolvedAudit(Long userId, TeamFriendEntity friend,
                                            PastForwardHandling mode) {
        TeamFriendOperations.afterCommit(() -> auditLogService.record(
                "FRIEND_DISSOLVED", userId, null,
                friend.getTeamAId(), null,
                null, null, null,
                String.format(
                        "{\"team_a_id\":%d,\"team_b_id\":%d,\"past_forward_handling\":\"%s\"}",
                        friend.getTeamAId(), friend.getTeamBId(), mode.name())));
    }

}
