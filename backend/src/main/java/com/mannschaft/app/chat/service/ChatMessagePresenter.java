package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.dto.ActiveThreadItemResponse;
import com.mannschaft.app.chat.dto.MessageResponse;
import com.mannschaft.app.chat.dto.ReactionResponse;
import com.mannschaft.app.chat.dto.ThreadResponse;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import com.mannschaft.app.chat.repository.ChatMessageRepository;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.membership.authorship.AuthorDirectory;
import com.mannschaft.app.membership.authorship.AuthorRef;
import com.mannschaft.app.membership.authorship.AuthorScope;
import com.mannschaft.app.membership.authorship.AuthorView;
import com.mannschaft.app.membership.authorship.NameStyle;
import com.mannschaft.app.membership.authorship.ScopedAuthorResolver;
import com.mannschaft.app.role.dto.InviteCardData;
import com.mannschaft.app.role.service.InviteCardDataResolver;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * チャットのメッセージ応答を、表示に出す形へ仕上げる組立て役（名無しさん第1弾 CMP-261222-2300）。
 *
 * <p>tx 本体（{@link ChatMessageService}）は送信者・リアクションの userId を<b>生の値</b>のまま返し、
 * 本クラスがトランザクションの外で次を付ける。</p>
 * <ul>
 *   <li><b>送信者</b>: チーム・組織のチャンネル（{@link ChannelType#isScopeChannel()}）では、チャンネルのスコープ
 *       （チャンネル実体の teamId / organizationId。リクエスト値は使わない）に在籍しているかを正準の入口
 *       {@link ScopedAuthorResolver} で決め、在籍していなければ名無し（senderId・sender の id / 名前 / アバターは null、
 *       {@code sender.anonymous=true}）。リアクションの userId も同じ判定で名無しの人の分を null にする。
 *       それ以外の種別（DM・GROUP_DM・村・イベント・大会）は第1弾の外なので従来どおり（AC21）。</li>
 *   <li><b>閲覧者別の印</b>（REST のみ）: {@code isMine / canEdit / canDelete / myReactions}（myReactions は閲覧者本人の
 *       リアクションの絵文字。生の userId で決めるので、閲覧者が名無しの対象でも自分の分が分かる）。判定は生の送信者 ID と閲覧者の比較、
 *       削除はモデレーション権限（{@link ChatChannelAccessGuard#canModerateMessages} を Facade が求めて渡す）。
 *       WebSocket の配信（{@link #forBroadcast}）には載せない（配信は全員同一内容。AC15）。</li>
 *   <li><b>招待カードの inviteData</b>（REST のみ。宛先本人かが閲覧者で変わる）。</li>
 * </ul>
 *
 * <p>本クラスに {@code @Transactional} を付けないこと。在籍判定が読む他ドメイン（auth / membership / organization）・
 * 招待カードが読む role ドメインを、チャットの書き込みトランザクションへ巻き込まないためである（CLAUDE.md DB 設計の原則 #5）。
 * 解決は一覧 1 回につき送信者・リアクションの全員をまとめて 1 回（N+1 禁止）。判定の例外は握りつぶさず上へ投げる
 * （本名へ倒さない。REST は 500）。</p>
 */
@Component
@RequiredArgsConstructor
public class ChatMessagePresenter {

    /** 第1弾の外の種別で、送信者の表示名が引けない場合のフォールバック（従来の規約のまま）。 */
    static final String DEFAULT_SENDER_DISPLAY_NAME = "ユーザー";

    private final ScopedAuthorResolver scopedAuthorResolver;
    /** 第1弾の外（DM 等）の送信者名。従来どおりスコープを見ずに引く（AC21）。 */
    private final NameResolverService nameResolver;
    private final ChatMessageRepository messageRepository;
    /** 招待カードの inviteData（一覧のカードをまとめて解決する。件数に比例して照会しない）。 */
    private final InviteCardDataResolver inviteCardDataResolver;

    /** 閲覧者。 */
    public record Viewer(Long userId, boolean canModerate) {
    }

    // ═════════════════════════════════════════════════════════════════════
    // REST（閲覧者別の印つき）
    // ═════════════════════════════════════════════════════════════════════

    /** 1 チャンネルのメッセージ群を閲覧者向けに仕上げる。 */
    public List<MessageResponse> forViewer(ChatChannelEntity channel, List<MessageResponse> raw, Viewer viewer) {
        if (raw == null || raw.isEmpty()) {
            return raw == null ? List.of() : raw;
        }
        Senders senders = resolve(channel, raw);
        Map<Long, InviteCardData> inviteData = resolveInviteData(raw, viewer.userId());
        List<MessageResponse> result = new ArrayList<>(raw.size());
        for (MessageResponse message : raw) {
            result.add(withFlags(senders.apply(message), message, viewer, inviteData));
        }
        return result;
    }

    /** 1 件を閲覧者向けに仕上げる。 */
    public MessageResponse forViewer(ChatChannelEntity channel, MessageResponse raw, Viewer viewer) {
        if (raw == null) {
            return null;
        }
        return forViewer(channel, List.of(raw), viewer).get(0);
    }

    /** スレッド（根と返信）を閲覧者向けに仕上げる（解決は根と返信をまとめて 1 回）。 */
    public ThreadResponse forViewer(ChatChannelEntity channel, ThreadResponse raw, Viewer viewer) {
        if (raw == null) {
            return null;
        }
        List<MessageResponse> all = new ArrayList<>();
        if (raw.root() != null) {
            all.add(raw.root());
        }
        all.addAll(raw.messages());
        List<MessageResponse> presented = forViewer(channel, all, viewer);
        MessageResponse root = raw.root() != null ? presented.get(0) : null;
        List<MessageResponse> replies = presented.subList(raw.root() != null ? 1 : 0, presented.size());
        return new ThreadResponse(root, List.copyOf(replies), raw.totalCount(), raw.nextCursor(), raw.hasMore());
    }

    /** アクティブスレッド一覧の senderId を、名無しの行で null にする。 */
    public List<ActiveThreadItemResponse> threadsForViewer(ChatChannelEntity channel,
                                                           List<ActiveThreadItemResponse> raw) {
        if (raw == null || raw.isEmpty() || !channel.getChannelType().isScopeChannel()) {
            return raw;
        }
        Senders senders = resolveScoped(Map.of(channel.getId(), channel),
                raw.stream().map(item -> new ChannelUser(channel.getId(), item.senderId())).toList());
        return raw.stream()
                .map(item -> new ActiveThreadItemResponse(
                        item.id(),
                        senders.visibleUserId(channel.getId(), item.senderId()),
                        item.senderDisplayName(),
                        item.body(),
                        item.replyCount(),
                        item.lastReplyAt(),
                        item.lastReplyPreview(),
                        item.createdAt()))
                .toList();
    }

    // ═════════════════════════════════════════════════════════════════════
    // WebSocket（全員同一内容）
    // ═════════════════════════════════════════════════════════════════════

    /** 配信用に仕上げる（閲覧者別の印・inviteData を載せない）。 */
    public MessageResponse forBroadcast(ChatChannelEntity channel, MessageResponse raw) {
        if (raw == null) {
            return null;
        }
        return resolve(channel, List.of(raw)).apply(raw);
    }

    /** 複数チャンネルにまたがるメッセージ群を配信用に仕上げる（予約配信バッチ。解決はまとめて 1 回）。 */
    public List<MessageResponse> forBroadcast(Map<Long, ChatChannelEntity> channels, List<MessageResponse> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        Senders senders = resolve(channels, raw);
        return raw.stream().map(senders::apply).toList();
    }

    /** リアクションの再配信用に、名無しの人の userId を null にする。 */
    public List<ReactionResponse> reactionsForBroadcast(ChatChannelEntity channel, List<ReactionResponse> raw) {
        if (raw == null || raw.isEmpty()) {
            return raw == null ? List.of() : raw;
        }
        Senders senders = resolve(Map.of(channel.getId(), channel), raw.stream()
                .map(r -> new ChannelUser(channel.getId(), r.getUserId())).toList());
        return senders.reactions(channel.getId(), raw);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 解決
    // ═════════════════════════════════════════════════════════════════════

    private Senders resolve(ChatChannelEntity channel, List<MessageResponse> messages) {
        return resolve(Map.of(channel.getId(), channel), messages);
    }

    private Senders resolve(Map<Long, ChatChannelEntity> channels, List<MessageResponse> messages) {
        List<ChannelUser> people = new ArrayList<>();
        for (MessageResponse message : messages) {
            people.add(new ChannelUser(message.getChannelId(), message.getSenderId()));
            for (ReactionResponse reaction : reactionsOf(message)) {
                people.add(new ChannelUser(message.getChannelId(), reaction.getUserId()));
            }
        }
        return resolve(channels, people);
    }

    private Senders resolve(Map<Long, ChatChannelEntity> channels, Collection<ChannelUser> people) {
        Map<Long, ChatChannelEntity> scoped = new HashMap<>();
        Map<Long, ChatChannelEntity> unscoped = new HashMap<>();
        channels.forEach((id, channel) ->
                (channel.getChannelType().isScopeChannel() ? scoped : unscoped).put(id, channel));
        Senders fromScope = resolveScoped(scoped, people.stream()
                .filter(p -> scoped.containsKey(p.channelId())).toList());
        Map<Long, MessageResponse.SenderDto> legacy = resolveUnscoped(people.stream()
                .filter(p -> unscoped.containsKey(p.channelId())).map(ChannelUser::userId).toList());
        return new Senders(channels, fromScope.directory, fromScope.scopes, legacy);
    }

    /** チーム・組織のチャンネルの送信者を、スコープの在籍で決める（正準の入口を 1 回だけ呼ぶ）。 */
    private Senders resolveScoped(Map<Long, ChatChannelEntity> channels, Collection<ChannelUser> people) {
        Map<Long, AuthorScope> scopes = new HashMap<>();
        channels.forEach((id, channel) -> {
            AuthorScope scope = scopeOf(channel);
            if (scope != null) {
                scopes.put(id, scope);
            }
        });
        Set<AuthorRef> refs = new LinkedHashSet<>();
        for (ChannelUser person : people) {
            AuthorScope scope = scopes.get(person.channelId());
            if (scope != null && person.userId() != null) {
                refs.add(new AuthorRef(scope, person.userId()));
            }
        }
        AuthorDirectory directory = refs.isEmpty()
                ? AuthorDirectory.empty()
                : scopedAuthorResolver.resolve(refs, NameStyle.DISPLAY_NAME);
        return new Senders(channels, directory, scopes, Map.of());
    }

    /**
     * チャンネル実体から判定のスコープを作る。TEAM_* はチーム、ORG_* は組織。スコープ ID が欠けた行は判定できないので
     * null（＝名無しに倒す。本名へは倒さない）。
     */
    private static AuthorScope scopeOf(ChatChannelEntity channel) {
        ChannelType type = channel.getChannelType();
        if ((type == ChannelType.TEAM_PUBLIC || type == ChannelType.TEAM_PRIVATE) && channel.getTeamId() != null) {
            return AuthorScope.team(channel.getTeamId());
        }
        if ((type == ChannelType.ORG_PUBLIC || type == ChannelType.ORG_PRIVATE)
                && channel.getOrganizationId() != null) {
            return AuthorScope.organization(channel.getOrganizationId());
        }
        return null;
    }

    /** 第1弾の外の種別の送信者（従来の解決のまま: 表示名・アバターを各 1 回、表示名が引けなければ "ユーザー"）。 */
    private Map<Long, MessageResponse.SenderDto> resolveUnscoped(Collection<Long> userIds) {
        Set<Long> ids = new LinkedHashSet<>();
        for (Long id : userIds) {
            if (id != null) {
                ids.add(id);
            }
        }
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<Long, String> displayNames = nameResolver.resolveUserDisplayNames(ids);
        Map<Long, String> avatarUrls = nameResolver.resolveUserAvatarUrls(ids);
        Map<Long, MessageResponse.SenderDto> result = new HashMap<>();
        for (Long id : ids) {
            String displayName = displayNames.get(id);
            result.put(id, new MessageResponse.SenderDto(
                    id, displayName != null ? displayName : DEFAULT_SENDER_DISPLAY_NAME, avatarUrls.get(id)));
        }
        return result;
    }

    /** 招待カードの inviteData を引く（招待カードがあるときだけ。宛先本人かは閲覧者で決まる）。 */
    private Map<Long, InviteCardData> resolveInviteData(List<MessageResponse> messages, Long viewerUserId) {
        List<Long> cardIds = messages.stream()
                .filter(m -> "INVITE_CARD".equals(m.getMessageType()))
                .map(MessageResponse::getId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (cardIds.isEmpty()) {
            return Map.of();
        }
        // カード→トークンは 1 回、トークン→描画データも一覧まとめて 1 回で解決する（ループ内で照会しない。AC8）
        Map<Long, Long> tokenByCard = new HashMap<>();
        for (ChatMessageEntity card : messageRepository.findAllById(cardIds)) {
            if (card.getInviteTokenId() != null) {
                tokenByCard.put(card.getId(), card.getInviteTokenId());
            }
        }
        if (tokenByCard.isEmpty()) {
            return Map.of();
        }
        Map<Long, InviteCardData> byToken = inviteCardDataResolver.resolve(tokenByCard.values(), viewerUserId);
        Map<Long, InviteCardData> result = new HashMap<>();
        tokenByCard.forEach((cardId, tokenId) -> {
            InviteCardData data = byToken.get(tokenId);
            if (data != null) {
                result.put(cardId, data);
            }
        });
        return result;
    }

    private static MessageResponse withFlags(MessageResponse presented, MessageResponse raw, Viewer viewer,
                                             Map<Long, InviteCardData> inviteData) {
        boolean mine = viewer.userId() != null && viewer.userId().equals(raw.getSenderId());
        MessageResponse.MessageResponseBuilder builder = presented.toBuilder()
                .isMine(mine)
                .canEdit(mine)
                .canDelete(mine || viewer.canModerate())
                .myReactions(myReactionsOf(raw, viewer.userId()));
        InviteCardData data = inviteData.get(presented.getId());
        if (data != null) {
            builder.inviteData(new MessageResponse.InviteCardDto(
                    data.tokenId(), data.scopeType(), data.scopeId(),
                    data.scopeName(), data.status(), data.isTarget(), data.expiresAt()));
        }
        return builder.build();
    }

    /**
     * 閲覧者本人のリアクションの絵文字（生の userId と閲覧者を比べる。名無し化の前の値で決めるので、閲覧者が名無しの
     * 対象でも自分の分が分かる。Codex 検分4回目 P2-2）。
     */
    private static List<String> myReactionsOf(MessageResponse raw, Long viewerUserId) {
        if (viewerUserId == null) {
            return List.of();
        }
        return reactionsOf(raw).stream()
                .filter(r -> viewerUserId.equals(r.getUserId()))
                .map(ReactionResponse::getEmoji)
                .distinct()
                .toList();
    }

    private static List<ReactionResponse> reactionsOf(MessageResponse message) {
        return message.getEngagement() != null && message.getEngagement().reactions() != null
                ? message.getEngagement().reactions()
                : List.of();
    }

    /** （チャンネル, ユーザー）の組。 */
    private record ChannelUser(Long channelId, Long userId) {
    }

    /** 解決済みの送信者表。 */
    private static final class Senders {
        private final Map<Long, ChatChannelEntity> channels;
        private final AuthorDirectory directory;
        private final Map<Long, AuthorScope> scopes;
        private final Map<Long, MessageResponse.SenderDto> legacy;

        private Senders(Map<Long, ChatChannelEntity> channels, AuthorDirectory directory,
                        Map<Long, AuthorScope> scopes, Map<Long, MessageResponse.SenderDto> legacy) {
            this.channels = channels;
            this.directory = directory;
            this.scopes = scopes;
            this.legacy = legacy;
        }

        /** チャンネルが分からない行は判定できないので、名無しの側に倒す（本名へは倒さない）。 */
        private boolean scoped(Long channelId) {
            ChatChannelEntity channel = channels.get(channelId);
            return channel == null || channel.getChannelType().isScopeChannel();
        }

        /** 送信者の表示情報。senderId が null（システムメッセージ等）なら null。 */
        MessageResponse.SenderDto sender(Long channelId, Long userId) {
            if (userId == null) {
                return null;
            }
            if (scoped(channelId)) {
                AuthorView view = directory.get(scopes.get(channelId), userId);
                return view.anonymous()
                        ? MessageResponse.SenderDto.ANONYMOUS
                        : new MessageResponse.SenderDto(view.userId(), view.displayName(), view.avatarUrl());
            }
            MessageResponse.SenderDto dto = legacy.get(userId);
            return dto != null ? dto : new MessageResponse.SenderDto(userId, DEFAULT_SENDER_DISPLAY_NAME, null);
        }

        /** 表示に出してよいユーザー ID（名無しなら null）。 */
        Long visibleUserId(Long channelId, Long userId) {
            if (userId == null || !scoped(channelId)) {
                return userId;
            }
            return directory.get(scopes.get(channelId), userId).anonymous() ? null : userId;
        }

        List<ReactionResponse> reactions(Long channelId, List<ReactionResponse> raw) {
            if (!scoped(channelId)) {
                return raw;
            }
            return raw.stream()
                    .map(r -> new ReactionResponse(r.getId(), r.getMessageId(),
                            visibleUserId(channelId, r.getUserId()), r.getEmoji(), r.getCreatedAt()))
                    .toList();
        }

        MessageResponse apply(MessageResponse message) {
            MessageResponse.SenderDto sender = sender(message.getChannelId(), message.getSenderId());
            MessageResponse.MessageResponseBuilder builder = message.toBuilder()
                    .senderId(sender != null ? sender.id() : null)
                    .sender(sender);
            MessageResponse.MessageEngagementDto engagement = message.getEngagement();
            if (engagement != null && engagement.reactions() != null && !engagement.reactions().isEmpty()) {
                builder.engagement(new MessageResponse.MessageEngagementDto(
                        engagement.replyCount(), engagement.reactionCount(), engagement.isPinned(),
                        engagement.attachments(), reactions(message.getChannelId(), engagement.reactions())));
            }
            return builder.build();
        }
    }
}
