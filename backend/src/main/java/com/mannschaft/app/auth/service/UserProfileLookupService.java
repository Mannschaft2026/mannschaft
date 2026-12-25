package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;

/**
 * 他ドメインへ、ユーザーの表示用の素材（表示名・姓名・アバターの保存値）を Entity を渡さずに返す（認証ドメインの窓口）。
 *
 * <p>名無しさん第1弾（CMP-261222-2300）の投稿者名の判定
 * （{@code membership.authorship.ScopedAuthorResolver}）が使う。判定の側が {@code UserRepository} や
 * {@code UserEntity} を直接持たないための境界（D-1 / D-3 / D-5）。</p>
 *
 * <p>{@code users} の {@code @SQLRestriction} により、退会受付中・物理削除済みのユーザーは返らない。
 * 1 回の呼び出しで SQL は 1 本（{@code findAllById}）。</p>
 */
@Service
@RequiredArgsConstructor
public class UserProfileLookupService {

    private final UserRepository userRepository;

    /**
     * 引けるユーザーの表示用の素材をまとめて返す。
     *
     * @param userIds ユーザー ID（空なら SQL を撃たずに空を返す）
     * @return 引けたユーザーの素材（順不同。引けない ID は含まない）
     */
    @Transactional(readOnly = true)
    public List<UserProfile> findProfiles(Collection<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return List.of();
        }
        return userRepository.findAllById(userIds).stream()
                .map(UserProfileLookupService::toProfile)
                .toList();
    }

    private static UserProfile toProfile(UserEntity user) {
        return new UserProfile(user.getId(), user.getDisplayName(), user.getLastName(), user.getFirstName(),
                user.getAvatarUrl());
    }

    /**
     * ユーザーの表示用の素材。
     *
     * @param id          ユーザー ID
     * @param displayName 表示名
     * @param lastName    姓
     * @param firstName   名
     * @param avatarUrl   アバターの保存値（URL への解決は呼び出し側）
     */
    public record UserProfile(Long id, String displayName, String lastName, String firstName, String avatarUrl) {
    }
}
