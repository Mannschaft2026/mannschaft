package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.bulletin.TargetType;
import com.mannschaft.app.bulletin.dto.AttachmentResponse;
import com.mannschaft.app.bulletin.dto.ReactionResponse;
import com.mannschaft.app.bulletin.dto.ThreadResponse;
import com.mannschaft.app.bulletin.entity.BulletinReplyEntity;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.repository.BulletinReplyRepository;
import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import com.mannschaft.app.membership.authorship.AuthorView;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 認可済みのスレッド・添付・リアクションの応答に、投稿者表示と閲覧者別の可否を業務トランザクションの外で補完する
 * （名無しさん第1弾 CMP-261222-2300）。返信は {@link BulletinReplyResponseEnricher} が担う。
 * 他ドメインの在籍・権限の照会を業務 TX へ取り込まないため、Transactional を付けない。
 */
@Service
@RequiredArgsConstructor
public class BulletinViewerResponseEnricher {

    private static final String SOURCE_TYPE_SAFETY_CHECK = "SAFETY_CHECK";

    private final BulletinThreadRepository threadRepository;
    private final BulletinReplyRepository replyRepository;
    private final BulletinAuthorViews authorViews;
    private final BulletinAccessGuard accessGuard;

    public ThreadResponse thread(ThreadResponse thread, Long viewerId) {
        return threads(List.of(thread), viewerId).get(0);
    }

    public Page<ThreadResponse> threads(Page<ThreadResponse> page, Long viewerId) {
        List<ThreadResponse> enriched = threads(page.getContent(), viewerId);
        Map<ThreadResponse, ThreadResponse> byOriginal = new java.util.IdentityHashMap<>();
        for (int i = 0; i < enriched.size(); i++) {
            byOriginal.put(page.getContent().get(i), enriched.get(i));
        }
        return page.map(byOriginal::get);
    }

    /** 投稿者は一覧まとめて1回、管理の資格はスコープごとに1回だけ照会する。 */
    private List<ThreadResponse> threads(List<ThreadResponse> threads, Long viewerId) {
        List<BulletinAuthorViews.Row> rows = threads.stream()
                .filter(t -> t.getRawAuthorId() != null)
                .map(t -> new BulletinAuthorViews.Row(
                        ScopeType.valueOf(t.getScopeType()), t.getScopeId(), t.getRawAuthorId()))
                .toList();
        BulletinAuthorViews.Authors authors = rows.isEmpty() ? null : authorViews.resolve(rows);
        Map<String, Boolean> manageContent = new HashMap<>();
        Map<String, Boolean> adminOrAbove = new HashMap<>();
        return threads.stream().map(t -> {
            Long authorId = t.getRawAuthorId();
            ScopeType scopeType = t.getScopeType() == null ? null : ScopeType.valueOf(t.getScopeType());
            ThreadResponse.ThreadResponseBuilder builder = t.toBuilder();
            if (authorId != null) {
                AuthorView view = authors.get(scopeType, t.getScopeId(), authorId);
                builder.author(new ThreadResponse.AuthorDto(
                        view.userId(), view.displayName(), view.avatarUrl(), view.anonymous()));
            }
            boolean isMine = viewerId != null && viewerId.equals(authorId);
            String scopeKey = t.getScopeType() + ":" + t.getScopeId();
            boolean canEdit = isMine && (!Boolean.TRUE.equals(t.getIsLocked())
                    || adminOrAbove.computeIfAbsent(scopeKey,
                            key -> accessGuard.isAdminOrAbove(viewerId, scopeType, t.getScopeId())));
            boolean canDelete = !SOURCE_TYPE_SAFETY_CHECK.equals(t.getSourceType())
                    && (isMine || (viewerId != null && scopeType != null
                            && BulletinAuthorViews.isNanashiScope(scopeType)
                            && manageContent.computeIfAbsent(scopeKey,
                                    key -> accessGuard.canManageContent(viewerId, scopeType, t.getScopeId()))));
            return builder.isMine(isMine).canEdit(canEdit).canDelete(canDelete).build();
        }).toList();
    }

    /** 名無しの人の userId を落とす。1回の応答の対象は1件のスレッド／返信。 */
    public List<ReactionResponse> reactions(List<ReactionResponse> reactions) {
        if (reactions.isEmpty()) {
            return reactions;
        }
        ReactionResponse first = reactions.get(0);
        Optional<BulletinThreadEntity> thread = findThread(first.getTargetType(), first.getTargetId());
        Set<Long> anonymous = thread
                .map(t -> authorViews.anonymousUserIds(t.getScopeType(), t.getScopeId(),
                        reactions.stream().map(ReactionResponse::getUserId).toList()))
                .orElse(null);
        return reactions.stream()
                // スコープが分からないときは本人の ID へ倒さず名無しにする
                .map(r -> anonymous == null || anonymous.contains(r.getUserId())
                        ? r.toBuilder().userId(null).anonymous(true).build()
                        : r)
                .toList();
    }

    public ReactionResponse reaction(ReactionResponse reaction) {
        return reactions(List.of(reaction)).get(0);
    }

    /** 名無しの作成者の createdBy を落とし、閲覧者別の可否を付ける。1回の応答の対象は1件のスレッド／返信。 */
    public List<AttachmentResponse> attachments(List<AttachmentResponse> attachments, Long viewerId) {
        if (attachments.isEmpty()) {
            return attachments;
        }
        AttachmentResponse first = attachments.get(0);
        Optional<BulletinThreadEntity> thread = findThread(first.getTargetType(), first.getTargetId());
        Set<Long> anonymous = thread
                .map(t -> authorViews.anonymousUserIds(t.getScopeType(), t.getScopeId(),
                        attachments.stream().map(AttachmentResponse::getCreatedBy).filter(Objects::nonNull).toList()))
                .orElse(null);
        boolean hasOthers = attachments.stream()
                .anyMatch(a -> viewerId == null || !viewerId.equals(a.getCreatedBy()));
        boolean canDeleteOthers = hasOthers && viewerId != null && thread
                .map(t -> accessGuard.isAdminOrContentDeputy(viewerId, t.getScopeType(), t.getScopeId()))
                .orElse(false);
        return attachments.stream().map(a -> {
            boolean isMine = viewerId != null && viewerId.equals(a.getCreatedBy());
            boolean hidden = anonymous == null || anonymous.contains(a.getCreatedBy());
            return a.toBuilder()
                    .createdBy(hidden ? null : a.getCreatedBy())
                    .anonymous(hidden)
                    .isMine(isMine)
                    .canDelete(isMine || canDeleteOthers)
                    .build();
        }).toList();
    }

    public AttachmentResponse attachment(AttachmentResponse attachment, Long viewerId) {
        return attachments(List.of(attachment), viewerId).get(0);
    }

    private Optional<BulletinThreadEntity> findThread(String targetType, Long targetId) {
        Optional<Long> threadId = TargetType.valueOf(targetType) == TargetType.THREAD
                ? Optional.of(targetId)
                : replyRepository.findById(targetId).map(BulletinReplyEntity::getThreadId);
        return threadId.flatMap(threadRepository::findById);
    }
}
