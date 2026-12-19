package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 課金処理に必要なユーザー情報だけを公開する読み取り境界。 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class BillingUserQueryService {
    private final UserRepository users;

    public Optional<String> resolveEmailForStripeCustomer(Long userId) {
        return users.findById(userId)
                .filter(user -> user.getDeletedAt() == null)
                .map(UserEntity::getEmail);
    }

    public Map<Long, String> resolveBeneficiaryDisplayNames(Collection<Long> userIds) {
        return users.findByIdIn(userIds).stream().collect(Collectors.toMap(
                UserEntity::getId, user -> Objects.toString(user.getDisplayName(), "")));
    }
}
