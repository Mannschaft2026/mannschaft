package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.entity.UserEntity.UserStatus;
import com.mannschaft.app.auth.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 有効ユーザー数を認証ドメイン内で取得する。 */
@Service
@RequiredArgsConstructor
public class ActiveUserCountService {

    private final UserRepository userRepository;

    @Transactional(readOnly = true)
    public long countActiveUsers() {
        return userRepository.countByStatus(UserStatus.ACTIVE);
    }
}
