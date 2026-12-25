package com.mannschaft.app.bulletin.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;

/**
 * リアクションレスポンスDTO。
 */
@Getter
@Builder(toBuilder = true)
@AllArgsConstructor
public class ReactionResponse {

    private final Long id;
    private final String targetType;
    private final Long targetId;
    private final Long userId;
    private final String emoji;
    private final LocalDateTime createdAt;
    /** 押した人が名無しのとき true（userId は null）。 */
    private final Boolean anonymous;

    public ReactionResponse(Long id, String targetType, Long targetId, Long userId, String emoji,
                            LocalDateTime createdAt) {
        this(id, targetType, targetId, userId, emoji, createdAt, false);
    }
}
