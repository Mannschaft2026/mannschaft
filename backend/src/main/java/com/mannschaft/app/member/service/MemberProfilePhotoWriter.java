package com.mannschaft.app.member.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.member.MemberErrorCode;
import com.mannschaft.app.member.repository.MemberProfileRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 認可済み紹介写真キーの永続化境界。
 */
@Component
@RequiredArgsConstructor
class MemberProfilePhotoWriter {

    private final MemberProfileRepository profileRepository;

    /**
     * 認可済みプロフィールへサーバー採番済みの写真キーを条件付きで保存する。
     *
     * <p>認可で読んだ detached entity を merge しない。プロフィールの所有者・掲載先・表示状態が
     * 書込み直前に変わっていれば 0 件更新となり、競合前の値を上書きしない。</p>
     */
    @Transactional
    public void updatePhotoKey(Long profileId, Long teamPageId, Long userId, String photoKey) {
        if (profileRepository.updatePhotoS3KeyIfCurrent(profileId, teamPageId, userId, photoKey) != 1) {
            throw new BusinessException(MemberErrorCode.PROFILE_NOT_FOUND);
        }
    }
}
