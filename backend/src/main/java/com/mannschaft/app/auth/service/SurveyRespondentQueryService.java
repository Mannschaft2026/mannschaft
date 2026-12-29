package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;

/** アンケートの回答者表示に必要な値をまとめて取得する。 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class SurveyRespondentQueryService {
    private final UserRepository userRepository;

    public List<Respondent> findByIds(Collection<Long> ids, boolean includeAvatar) {
        if (ids.isEmpty()) {
            return List.of();
        }
        return userRepository.findAllById(ids).stream()
                .map(user -> new Respondent(user.getId(), user.getLastName(), user.getFirstName(),
                        includeAvatar ? user.getAvatarUrl() : null))
                .toList();
    }

    public record Respondent(Long id, String lastName, String firstName, String avatarUrl) {}
}
