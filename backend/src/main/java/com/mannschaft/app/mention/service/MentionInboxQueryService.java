package com.mannschaft.app.mention.service;

import com.mannschaft.app.mention.repository.MentionRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;

/**
 * 統合インボックス（F04.11）の MENTION ソース用の読み取り窓口（CMP-270101-0901）。
 * 受信箱がメンションの Entity・Repository を直接読まないよう、値だけを返す。本人宛て以外は返さない。
 */
@Service
@RequiredArgsConstructor
public class MentionInboxQueryService {

    private final MentionRepository mentionRepository;

    /** 判定用の行（本文は持たない）。{@code createdAt} は行の壁時計を UTC オフセットで瞬間にしたもの。 */
    public record MentionRow(Long id, String targetType, Long targetId, boolean read, Instant createdAt) {
    }

    /** 表示する中身。 */
    public record MentionContent(Long id, String targetType, Long targetId, String contentSnippet) {
    }

    /** 本人宛てのメンションすべての判定用の行を、新しい順に最大 {@code limit} 件返す。 */
    public List<MentionRow> findRows(Long userId, int limit) {
        return mentionRepository.findInboxRows(userId, Limit.of(limit)).stream()
                .map(m -> new MentionRow(m.getId(), m.getTargetType(), m.getTargetId(),
                        Boolean.TRUE.equals(m.getRead()),
                        m.getCreatedAt() != null ? m.getCreatedAt().toInstant(ZoneOffset.UTC) : null))
                .toList();
    }

    /** 指定したメンションのうち、本人宛てのものの中身。 */
    public List<MentionContent> findContents(Long userId, Collection<Long> mentionIds) {
        return mentionRepository.findByMentionedUserIdAndIdIn(userId, mentionIds).stream()
                .map(m -> new MentionContent(m.getId(), m.getTargetType(), m.getTargetId(), m.getContentSnippet()))
                .toList();
    }

    /** 本人宛てのメンションか。 */
    public boolean isVisibleTo(Long userId, Long mentionId) {
        return mentionRepository.findById(mentionId)
                .filter(m -> userId.equals(m.getMentionedUserId()))
                .isPresent();
    }
}
