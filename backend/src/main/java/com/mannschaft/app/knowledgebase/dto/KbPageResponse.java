package com.mannschaft.app.knowledgebase.dto;

import com.mannschaft.app.knowledgebase.PageAccessLevel;
import com.mannschaft.app.knowledgebase.PageStatus;

import java.time.LocalDateTime;

/**
 * ナレッジベースページ詳細レスポンス。
 * pinned（スコープ共通）と favorited（本人）は詳細の取得だけが値を持ち、ほかの操作の応答では null。
 */
public record KbPageResponse(
        Long id,
        String scopeType,
        Long scopeId,
        Long parentId,
        String path,
        int depth,
        String title,
        String slug,
        String body,
        String icon,
        PageAccessLevel accessLevel,
        PageStatus status,
        int viewCount,
        Long createdBy,
        Long lastEditedBy,
        Long version,
        LocalDateTime createdAt,
        LocalDateTime updatedAt,
        Boolean pinned,
        Boolean favorited
) {}
