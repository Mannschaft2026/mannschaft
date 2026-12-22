package com.mannschaft.app.social.service;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.auth.service.UserRowLockService;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.user.service.UserBlockQueryService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.paging.PageRequests;
import com.mannschaft.app.social.FollowListVisibility;
import com.mannschaft.app.social.FollowerType;
import com.mannschaft.app.social.SocialErrorCode;
import com.mannschaft.app.social.SocialMapper;
import com.mannschaft.app.social.dto.FollowResponse;
import com.mannschaft.app.social.entity.FollowEntity;
import com.mannschaft.app.social.repository.FollowRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy;

/**
 * フォローサービス。フォロー・アンフォロー・フォロー一覧取得を担当する。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class FollowService {

    private static final int DEFAULT_FOLLOW_SIZE = 20;

    private final FollowRepository followRepository;
    private final SocialMapper socialMapper;
    private final UserRepository userRepository;
    private final UserRowLockService userRowLockService;
    private final UserBlockQueryService userBlockQueryService;

    /**
     * フォローする。
     *
     * <p>USER 宛て（CMP-261008-1704 軍議案 §2.3・マスター御裁可（最終）2）は、両端の users 行を
     * {@link UserRowLockService#lockAll} で ID 昇順にロックしてから判定する（ブロック・退会申請・取消・物理削除と
     * 同じ users 行のロックで直列化する）。両端の有効性はロックの結果だけで判定し、照会し直さない。</p>
     * <ul>
     *   <li>フォローする側が有効でない → 403</li>
     *   <li>相手が有効でない（不在・退会申請中・FROZEN・ARCHIVED など）、または相手にブロックされている →
     *       存在しない ID と同じ 404（本文も同一）</li>
     *   <li>自分が相手をブロックしている → 403</li>
     *   <li>既にフォローしている → 409</li>
     * </ul>
     *
     * <p>越境の理由（{@code domain_db_design_principles.md} 原則 5 の例外。監査済み例外として D-3T に登録）:
     * 「ブロック関係とフォロー関係が併存しない」不変条件を、users 行のロックの下でブロックの有無を確かめてから
     * フォロー行を作ることで保証する。auth（users 行のロック）・user（ブロックの照会）へは各ドメインの公開 Service
     * 経由でだけ触れ、書き込みは自ドメインの follows に限る。</p>
     *
     * @param followedType フォロー対象種別（USER / TEAM。それ以外は 400）
     * @param followedId   フォロー対象ID
     * @param userId       フォローするユーザーID
     * @return 作成されたフォロー
     */
    @Transactional
    public FollowResponse follow(String followedType, Long followedId, Long userId) {
        // 運営アカウント（SYSTEM_ADMIN）は個人としてのフォローもできない（戦役 Z-A PR2。マスター決定 2026-11-26）。
        // 判定は FollowController が取引の外で済ませる（social の取引を role へ越境させない。D-3T）。
        PlatformAccountAffiliationPolicy.assertJudgedAffiliatable(userId);
        FollowerType targetType = parseFollowTargetType(followedType);

        if (targetType == FollowerType.USER) {
            // 自分自身のフォロー防止
            if (followedId.equals(userId)) {
                throw new BusinessException(SocialErrorCode.CANNOT_FOLLOW_SELF);
            }
            // 両端の users 行をロックしてから、ロックの結果とブロックの有無で判定する（私的補助メソッドに分けない:
            // クラス宣言の @Transactional では補助メソッドも D-3T の入口として数えられ、監査済み例外の鍵から外れるため）
            Map<Long, UserRowLockService.UserState> states = userRowLockService.lockAll(userId, followedId);
            if (states.get(userId) != UserRowLockService.UserState.ACTIVE) {
                throw new BusinessException(CommonErrorCode.COMMON_002);
            }
            if (states.get(followedId) != UserRowLockService.UserState.ACTIVE) {
                throw new BusinessException(SocialErrorCode.FOLLOW_USER_NOT_FOUND);
            }
            if (userBlockQueryService.isBlocking(userId, followedId)) {
                throw new BusinessException(SocialErrorCode.FOLLOW_BLOCKED_BY_SELF);
            }
            if (userBlockQueryService.isBlocking(followedId, userId)) {
                // 相手にブロックされていることを推測させない。存在しない ID と同じ 404（マスター御裁可（最終）2）
                throw new BusinessException(SocialErrorCode.FOLLOW_USER_NOT_FOUND);
            }
        }

        if (followRepository.existsByFollowerTypeAndFollowerIdAndFollowedTypeAndFollowedId(
                FollowerType.USER, userId, targetType, followedId)) {
            throw new BusinessException(SocialErrorCode.FOLLOW_ALREADY_EXISTS);
        }

        FollowEntity follow = FollowEntity.builder()
                .followerType(FollowerType.USER)
                .followerId(userId)
                .followedType(targetType)
                .followedId(followedId)
                .build();
        follow = followRepository.save(follow);

        log.info("フォロー: followedType={}, followedId={}, userId={}", followedType, followedId, userId);
        return socialMapper.toFollowResponse(follow);
    }

    /**
     * POST /social/follows で受け付けるフォロー対象種別を解釈する。USER と TEAM だけを受け付け、
     * それ以外（ORGANIZATION・SOCIAL_PROFILE・未知の値）は 400 にする（AC-45。500 にしない）。
     */
    static FollowerType parseFollowTargetType(String followedType) {
        if (FollowerType.USER.name().equals(followedType)) {
            return FollowerType.USER;
        }
        if (FollowerType.TEAM.name().equals(followedType)) {
            return FollowerType.TEAM;
        }
        throw new BusinessException(SocialErrorCode.UNSUPPORTED_FOLLOW_TYPE);
    }

    /**
     * アンフォローする。
     *
     * @param followedType フォロー対象種別
     * @param followedId   フォロー対象ID
     * @param userId       アンフォローするユーザーID
     */
    @Transactional
    public void unfollow(String followedType, Long followedId, Long userId) {
        FollowerType targetType = FollowerType.valueOf(followedType);

        FollowEntity follow = followRepository
                .findByFollowerTypeAndFollowerIdAndFollowedTypeAndFollowedId(
                        FollowerType.USER, userId, targetType, followedId)
                .orElseThrow(() -> new BusinessException(SocialErrorCode.FOLLOW_NOT_FOUND));

        followRepository.delete(follow);

        log.info("アンフォロー: followedType={}, followedId={}, userId={}", followedType, followedId, userId);
    }

    /**
     * {@code a} と {@code b} の間の USER→USER フォローを両方向とも削除する（CMP-261008-1704 軍議案 §2.3）。
     *
     * <p>ブロック成立と同じ取引で {@code UserBlockService#block} から呼ばれる（呼出元が両端の users 行をロック済み）。
     * TEAM・ORGANIZATION が絡むフォローには触れない。ブロックを解除してもフォローは戻らない。</p>
     *
     * @param a 一方のユーザーID
     * @param b 他方のユーザーID
     */
    @Transactional
    public void removeUserFollowsBetween(Long a, Long b) {
        int deleted = followRepository.deleteUserFollowsBetween(a, b);
        log.info("ブロック成立によるフォロー解除: a={}, b={}, deleted={}", a, b, deleted);
    }

    /**
     * フォロー一覧（自分がフォローしている対象）を取得する。
     *
     * @param userId ユーザーID
     * @param size   取得件数
     * @return フォロー一覧
     */
    public List<FollowResponse> getFollowing(Long userId, int size, boolean usersOnly) {
        int followSize = size > 0 ? size : DEFAULT_FOLLOW_SIZE;
        return socialMapper.toFollowResponseList(findFollowing(userId, usersOnly, PageRequest.of(0, followSize)));
    }

    /**
     * フォロワー一覧（自分をフォローしている対象）を取得する。
     *
     * @param userId ユーザーID
     * @param size   取得件数
     * @return フォロワー一覧
     */
    public List<FollowResponse> getFollowers(Long userId, int size, boolean usersOnly) {
        int followSize = size > 0 ? size : DEFAULT_FOLLOW_SIZE;
        return socialMapper.toFollowResponseList(findFollowers(FollowerType.USER, userId, usersOnly, PageRequest.of(0, followSize)));
    }

    /** 指定利用者がフォローしている対象の ID を種別で絞り込む。 */
    public List<Long> listFollowedIds(Long userId, FollowerType followedType) {
        return followRepository.findFollowedIdsByFollowerAndType(FollowerType.USER, userId, followedType);
    }

    /** 指定対象の新着フォローから、呼び出し元が指定した件数上限内の通知先利用者 ID を取得する。 */
    public List<Long> listUserFollowerIds(FollowerType followedType, Long followedId, int limit) {
        return followRepository.findByFollowedTypeAndFollowedIdOrderByCreatedAtDesc(
                        followedType, followedId, PageRequests.of(0, limit, limit)).stream()
                .filter(follow -> follow.getFollowerType() == FollowerType.USER)
                .map(FollowEntity::getFollowerId)
                .toList();
    }

    /**
     * フォロー状態を確認する。
     *
     * @param followedType フォロー対象種別
     * @param followedId   フォロー対象ID
     * @param userId       ユーザーID
     * @return フォロー中の場合 true
     */
    public boolean isFollowing(String followedType, Long followedId, Long userId) {
        return followRepository.existsByFollowerTypeAndFollowerIdAndFollowedTypeAndFollowedId(
                FollowerType.USER, userId, FollowerType.valueOf(followedType), followedId);
    }

    // =========================================================
    // F04.4 / F01.7 Phase 2: フォロー可視化
    // =========================================================

    /**
     * フォロー一覧の閲覧権限を確認するヘルパー。
     * 本人は常に閲覧可。PUBLIC は誰でも閲覧可。
     * FRIENDS_ONLY は相互フォロー関係（双方向）の場合のみ可。
     * PRIVATE は本人のみ。
     *
     * @param targetUserId 閲覧対象ユーザーID
     * @param requesterId  閲覧者のユーザーID
     * @throws BusinessException FOLLOW_LIST_NOT_PUBLIC — 閲覧権限なし
     */
    void checkFollowListAccess(Long targetUserId, Long requesterId) {
        if (targetUserId.equals(requesterId)) {
            return; // 本人は常に閲覧可
        }
        UserEntity target = userRepository.findById(targetUserId)
                .orElseThrow(() -> new BusinessException(SocialErrorCode.FOLLOW_USER_NOT_FOUND));
        FollowListVisibility visibility = target.getFollowListVisibility() != null
                ? target.getFollowListVisibility() : FollowListVisibility.PUBLIC;

        if (visibility == FollowListVisibility.PUBLIC) {
            return;
        }
        if (visibility == FollowListVisibility.FRIENDS_ONLY) {
            // 相互フォロー（A→B かつ B→A）を確認
            boolean mutual = followRepository.existsByFollowerTypeAndFollowerIdAndFollowedTypeAndFollowedId(
                            FollowerType.USER, requesterId, FollowerType.USER, targetUserId)
                    && followRepository.existsByFollowerTypeAndFollowerIdAndFollowedTypeAndFollowedId(
                            FollowerType.USER, targetUserId, FollowerType.USER, requesterId);
            if (mutual) {
                return;
            }
        }
        // PRIVATE または FRIENDS_ONLY で相互フォローでない場合
        throw new BusinessException(SocialErrorCode.FOLLOW_LIST_NOT_PUBLIC);
    }

    /**
     * 他ユーザーのフォロー中一覧を取得する（公開設定チェック付き）。
     *
     * @param targetUserId 対象ユーザーID
     * @param requesterId  閲覧者のユーザーID
     * @param size         取得件数
     * @return フォロー中一覧
     */
    public List<FollowResponse> getUserFollowing(Long targetUserId, Long requesterId, int size) {
        checkFollowListAccess(targetUserId, requesterId);
        int followSize = size > 0 ? size : DEFAULT_FOLLOW_SIZE;
        return socialMapper.toFollowResponseList(findFollowing(targetUserId, false, PageRequest.of(0, followSize)));
    }

    /**
     * 他ユーザーのフォロワー一覧を取得する（公開設定チェック付き）。
     *
     * @param targetUserId 対象ユーザーID
     * @param requesterId  閲覧者のユーザーID
     * @param size         取得件数
     * @return フォロワー一覧
     */
    public List<FollowResponse> getUserFollowers(Long targetUserId, Long requesterId, int size) {
        checkFollowListAccess(targetUserId, requesterId);
        int followSize = size > 0 ? size : DEFAULT_FOLLOW_SIZE;
        return socialMapper.toFollowResponseList(findFollowers(FollowerType.USER, targetUserId, false, PageRequest.of(0, followSize)));
    }

    /**
     * ユーザーがフォローしているチーム一覧を取得する。
     *
     * @param userId ユーザーID
     * @param size   取得件数
     * @return フォロー中のチーム一覧
     */
    public List<FollowResponse> getFollowedTeams(Long userId, int size) {
        int followSize = size > 0 ? size : DEFAULT_FOLLOW_SIZE;
        return socialMapper.toFollowResponseList(
                followRepository.findByFollowerTypeAndFollowerIdAndFollowedTypeOrderByCreatedAtDesc(
                        FollowerType.USER, userId, FollowerType.TEAM, PageRequest.of(0, followSize)));
    }

    /**
     * チームのフォロワー一覧を取得する。
     *
     * @param teamId チームID
     * @param size   取得件数
     * @return チームのフォロワー一覧
     */
    public List<FollowResponse> getTeamFollowers(Long teamId, int size, boolean teamsOnly) {
        int followSize = size > 0 ? size : DEFAULT_FOLLOW_SIZE;
        return socialMapper.toFollowResponseList(findFollowers(FollowerType.TEAM, teamId, teamsOnly, PageRequest.of(0, followSize)));
    }

    /**
     * フォロー一覧の公開設定を取得する。
     *
     * @param userId ユーザーID
     * @return 公開設定
     */
    public FollowListVisibility getFollowListVisibility(Long userId) {
        UserEntity user = userRepository.findById(userId)
                .orElseThrow(() -> new BusinessException(SocialErrorCode.FOLLOW_USER_NOT_FOUND));
        return user.getFollowListVisibility() != null
                ? user.getFollowListVisibility() : FollowListVisibility.PUBLIC;
    }

    /**
     * フォロー一覧の公開設定を更新する。
     *
     * @param userId     ユーザーID
     * @param visibility 新しい公開設定
     */
    @Transactional
    // TODO: SocialドメインとAuthドメインをまたいでいる。将来はFollowListVisibilityUpdatedEventで分離予定
    public void updateFollowListVisibility(Long userId, FollowListVisibility visibility) {
        UserEntity user = userRepository.findById(userId)
                .orElseThrow(() -> new BusinessException(SocialErrorCode.FOLLOW_USER_NOT_FOUND));
        user.updateFollowListVisibility(visibility);
        userRepository.save(user);
    }

    /**
     * 自分または対象ユーザーがフォローしている関係を取得する。{@code usersOnly} が true（呼び出し側が閉鎖中に渡す）なら
     * フォロー対象の種別が USER のものだけを DB 側で絞る。取得後に除くと 1 ページの件数が size に満たなくなるため。
     */
    private List<FollowEntity> findFollowing(Long followerUserId, boolean usersOnly, Pageable pageable) {
        if (usersOnly) {
            return followRepository.findByFollowerTypeAndFollowerIdAndFollowedTypeOrderByCreatedAtDesc(
                    FollowerType.USER, followerUserId, FollowerType.USER, pageable);
        }
        return followRepository.findByFollowerTypeAndFollowerIdOrderByCreatedAtDesc(
                FollowerType.USER, followerUserId, pageable);
    }

    /**
     * 対象をフォローしている関係を取得する。{@code sameTypeOnly} が true（呼び出し側が閉鎖中に渡す）なら
     * 発信側の種別を対象と同じ種別だけに DB 側で絞る（ユーザーのフォロワーなら USER 発、チームのフォロワーなら
     * チーム間フレンドの TEAM 発）。
     */
    private List<FollowEntity> findFollowers(FollowerType followedType, Long followedId, boolean sameTypeOnly,
                                             Pageable pageable) {
        if (sameTypeOnly) {
            return followRepository.findByFollowedTypeAndFollowedIdAndFollowerTypeOrderByCreatedAtDesc(
                    followedType, followedId, followedType, pageable);
        }
        return followRepository.findByFollowedTypeAndFollowedIdOrderByCreatedAtDesc(
                followedType, followedId, pageable);
    }
}
