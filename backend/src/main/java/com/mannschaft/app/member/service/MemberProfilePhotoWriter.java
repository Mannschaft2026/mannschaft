package com.mannschaft.app.member.service;

import com.mannschaft.app.member.entity.MemberProfileEntity;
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

    /** 認可済みプロフィールへサーバー採番済みの写真キーを保存する。 */
    @Transactional
    public void updatePhotoKey(MemberProfileEntity profile, String photoKey) {
        profile.updatePhotoS3Key(photoKey);
        profileRepository.save(profile);
    }
}
