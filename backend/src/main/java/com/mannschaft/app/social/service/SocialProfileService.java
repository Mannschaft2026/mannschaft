package com.mannschaft.app.social.service;

import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.social.FollowerType;
import com.mannschaft.app.social.SocialErrorCode;
import com.mannschaft.app.social.dto.CreateProfileRequest;
import com.mannschaft.app.social.dto.ProfileResponse;
import com.mannschaft.app.social.dto.UpdateProfileRequest;
import com.mannschaft.app.social.entity.UserSocialProfileEntity;
import com.mannschaft.app.social.repository.FollowRepository;
import com.mannschaft.app.social.repository.UserSocialProfileRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * ソーシャルプロフィールサービス。プロフィールのCRUDを担当する。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class SocialProfileService {

    private final UserSocialProfileRepository profileRepository;
    private final FollowRepository followRepository;
    private final ExtendedScopeGate extendedScopeGate;

    /**
     * 複数ユーザーの有効なソーシャルプロフィールのハンドルを 1 SQL で解決する。
     * プロフィールが無い・無効なユーザーは結果に含めない（グローバル検索の結果 URL 解決。CMP-261116-0722）。
     *
     * @param userIds ユーザー ID
     * @return ユーザー ID → ハンドル
     */
    public java.util.Map<Long, String> findActiveHandlesByUserIds(java.util.Collection<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return java.util.Map.of();
        }
        java.util.Map<Long, String> result = new java.util.HashMap<>();
        for (UserSocialProfileEntity profile : profileRepository.findByUserIdInAndIsActiveTrue(userIds)) {
            if (profile.getHandle() != null) {
                result.put(profile.getUserId(), profile.getHandle());
            }
        }
        return result;
    }

    /**
     * ソーシャルプロフィールを作成する。
     *
     * @param req    作成リクエスト
     * @param userId ユーザーID
     * @return 作成されたプロフィール
     */
    @Transactional
    public ProfileResponse createProfile(CreateProfileRequest req, Long userId) {
        if (profileRepository.existsByUserId(userId)) {
            throw new BusinessException(SocialErrorCode.PROFILE_ALREADY_EXISTS);
        }
        if (profileRepository.existsByHandle(req.getHandle())) {
            throw new BusinessException(SocialErrorCode.HANDLE_ALREADY_TAKEN);
        }

        UserSocialProfileEntity profile = UserSocialProfileEntity.builder()
                .userId(userId)
                .handle(req.getHandle())
                .displayName(req.getDisplayName())
                .avatarUrl(req.getAvatarUrl())
                .bio(req.getBio())
                .build();
        profile = profileRepository.save(profile);

        log.info("ソーシャルプロフィール作成: id={}, handle={}, userId={}", profile.getId(), req.getHandle(), userId);
        return toProfileResponse(profile);
    }

    /**
     * ソーシャルプロフィールを更新する。
     *
     * @param req    更新リクエスト
     * @param userId ユーザーID
     * @return 更新されたプロフィール
     */
    @Transactional
    public ProfileResponse updateProfile(UpdateProfileRequest req, Long userId) {
        UserSocialProfileEntity profile = profileRepository.findByUserId(userId)
                .orElseThrow(() -> new BusinessException(SocialErrorCode.PROFILE_NOT_FOUND));

        if (req.getHandle() != null && !req.getHandle().equals(profile.getHandle())) {
            if (profileRepository.existsByHandle(req.getHandle())) {
                throw new BusinessException(SocialErrorCode.HANDLE_ALREADY_TAKEN);
            }
            profile.changeHandle(req.getHandle());
        }

        profile.updateProfile(req.getDisplayName(), req.getBio(), req.getAvatarUrl());
        profile = profileRepository.save(profile);

        log.info("ソーシャルプロフィール更新: id={}, userId={}", profile.getId(), userId);
        return toProfileResponse(profile);
    }

    /**
     * 自分のソーシャルプロフィールを取得する。
     * プロフィール未作成の場合は例外を投げず null を返す（FE 側で空配列化）。
     *
     * @param userId ユーザーID
     * @return プロフィール。未作成の場合は null
     */
    public ProfileResponse getMyProfile(Long userId) {
        return profileRepository.findByUserId(userId)
                .map(this::toProfileResponse)
                .orElse(null);
    }

    /**
     * ハンドルでソーシャルプロフィールを取得する。
     *
     * @param handle ハンドル
     * @return プロフィール
     */
    public ProfileResponse getProfileByHandle(String handle) {
        UserSocialProfileEntity profile = profileRepository.findByHandle(handle)
                .orElseThrow(() -> new BusinessException(SocialErrorCode.PROFILE_NOT_FOUND));
        if (!profile.getIsActive()) {
            throw new BusinessException(SocialErrorCode.PROFILE_INACTIVE);
        }
        return toProfileResponse(profile);
    }

    /**
     * 指定のプロフィールが userId の持ち物で、かつ有効か（CMP-261206-2114 ブログ記事の複製の名義検証）。
     *
     * @param profileId プロフィール ID
     * @param userId    ユーザー ID
     * @return 持ち主が一致し、有効なら true（存在しない・無効・他人のものは false）
     */
    public boolean isActiveProfileOf(Long profileId, Long userId) {
        return profileRepository.findById(profileId)
                .filter(profile -> profile.getUserId().equals(userId) && Boolean.TRUE.equals(profile.getIsActive()))
                .isPresent();
    }

    /**
     * ユーザーIDでソーシャルプロフィールを取得する。
     *
     * <p>{@link #getProfileByHandle} と同一の可視性判定を適用する。無効化済み
     * プロフィールは所有者以外に非公開とし、無効化フラグを迂回した閲覧を防ぐ。</p>
     *
     * @param userId ユーザーID
     * @return プロフィール
     */
    public ProfileResponse getProfileByUserId(Long userId) {
        UserSocialProfileEntity profile = profileRepository.findByUserId(userId)
                .orElseThrow(() -> new BusinessException(SocialErrorCode.PROFILE_NOT_FOUND));
        if (!profile.getIsActive()) {
            throw new BusinessException(SocialErrorCode.PROFILE_INACTIVE);
        }
        return toProfileResponse(profile);
    }

    /**
     * ソーシャルプロフィールを無効化する。
     *
     * @param userId ユーザーID
     */
    @Transactional
    public void deactivateProfile(Long userId) {
        UserSocialProfileEntity profile = profileRepository.findByUserId(userId)
                .orElseThrow(() -> new BusinessException(SocialErrorCode.PROFILE_NOT_FOUND));
        profile.deactivate();
        profileRepository.save(profile);

        log.info("ソーシャルプロフィール無効化: userId={}", userId);
    }

    // --- プライベートメソッド ---

    /**
     * エンティティをレスポンスDTOに変換する。フォロー数を集計する。
     */
    private ProfileResponse toProfileResponse(UserSocialProfileEntity entity) {
        // 閉鎖中（先行リリース。陣 A3-4 追補）は個人→チーム/組織のフォローが範囲外なので、USER 相手だけで数える
        // （一覧が TEAM・ORGANIZATION の関係を除くのと件数を合わせる）。
        boolean closed = extendedScopeGate.isClosed();
        long followingCount = closed
                ? followRepository.countByFollowerTypeAndFollowerIdAndFollowedType(
                        FollowerType.USER, entity.getUserId(), FollowerType.USER)
                : followRepository.countByFollowerTypeAndFollowerId(FollowerType.USER, entity.getUserId());
        long followerCount = closed
                ? followRepository.countByFollowedTypeAndFollowedIdAndFollowerType(
                        FollowerType.USER, entity.getUserId(), FollowerType.USER)
                : followRepository.countByFollowedTypeAndFollowedId(FollowerType.USER, entity.getUserId());

        return new ProfileResponse(
                entity.getId(),
                entity.getUserId(),
                entity.getHandle(),
                entity.getDisplayName(),
                entity.getAvatarUrl(),
                entity.getBio(),
                entity.getIsActive(),
                followingCount,
                followerCount,
                entity.getCreatedAt(),
                entity.getUpdatedAt());
    }
}
