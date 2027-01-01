package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.ChatErrorCode;
import com.mannschaft.app.chat.ChatMapper;
import com.mannschaft.app.chat.dto.ActiveThreadItemResponse;
import com.mannschaft.app.chat.dto.AttachmentRequest;
import com.mannschaft.app.chat.dto.AttachmentResponse;
import com.mannschaft.app.chat.dto.EditMessageRequest;
import com.mannschaft.app.chat.dto.ForwardMessageRequest;
import com.mannschaft.app.chat.dto.MessageResponse;
import com.mannschaft.app.chat.dto.SendMessageRequest;
import com.mannschaft.app.chat.dto.ThreadResponse;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatMessageAttachmentEntity;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import com.mannschaft.app.chat.entity.ChatMessageReactionEntity;
import com.mannschaft.app.chat.event.InquiryReceivedEvent;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.chat.repository.ChatMessageAttachmentRepository;
import com.mannschaft.app.chat.repository.ChatMessageReactionRepository;
import com.mannschaft.app.chat.repository.ChatMessageRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.CursorPagedResponse;
import com.mannschaft.app.common.DomainEventPublisher;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.storage.S3ObjectDeleteEvent;
import com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclDownloadRequest;
import com.mannschaft.app.common.storage.acl.StorageAccessService;
import com.mannschaft.app.role.dto.InviteCardData;
import com.mannschaft.app.event.service.EventScopeAccessGuard;
import com.mannschaft.app.role.repository.UserRoleRepository;
import com.mannschaft.app.role.service.MembershipInviteService;
import com.mannschaft.app.tournament.service.TournamentContactAccessService;
import com.mannschaft.app.village.entity.enums.VillageSubjectType;
import com.mannschaft.app.village.service.PostingIdentityService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * チャットメッセージサービス。メッセージの送受信・編集・削除・検索を担当する。
 *
 * <p><b>認可の置き場所（CMP-261105-1507）</b>: チャンネル ID・メッセージ ID を指定するメッセージ操作
 * （一覧・送信・編集・削除・スレッド・ピン留め・転送・検索・アクティブスレッド）の認可と存在秘匿は、
 * tx を持たない {@link ChatMessageFacade} が {@link ChatChannelAccessGuard} で済ませてから本クラスを呼ぶ。
 * 閲覧・投稿の認可が読む他ドメイン（membership / role / tournament / event / village）の行を、
 * チャットのトランザクションに巻き込まないためである（CLAUDE.md DB 設計の原則 #5・番人 D-3T）。
 * 本クラスのそれらのメソッドは認可を持たない tx 本体であり、Controller（REST・WebSocket）から直接呼んではならない
 * （番人 {@code AuthzTxFacadeRegistryArchTest}）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ChatMessageService {

    private static final int DEFAULT_MESSAGE_LIMIT = 50;
    private static final int MAX_MESSAGE_LIMIT = 100;
    private static final int PREVIEW_LENGTH = 100;
    /** 送信者の表示名が取得できない場合のフォールバック（既存規約に準拠）。 */
    private static final String DEFAULT_SENDER_DISPLAY_NAME = "ユーザー";

    private final ChatMessageRepository messageRepository;
    private final ChatMessageAttachmentRepository attachmentRepository;
    private final ChatMessageReactionRepository reactionRepository;
    private final ChatChannelService channelService;
    private final ChatMapper chatMapper;
    /** F13 Phase 4-β: 統合ストレージクォータ連携。添付の INSERT 時 / 論理削除時の使用量計上に使用。 */
    private final ChatAttachmentService chatAttachmentService;
    private final StorageAccessService storageAccessService;
    private final ChatChannelAccessGuard channelAccessGuard;
    private final ChatChannelMemberRepository memberRepository;
    private final ChatChannelRepository channelRepository;
    /** F04.2: WebSocket STOMP でメッセージイベントをチャンネル参加者に配信する。 */
    private final ChatMessagePublisher chatMessagePublisher;
    /** F17.1 Phase 3: VILLAGE_LOBBY での postedAs 検証用。 */
    private final PostingIdentityService postingIdentityService;
    /** F10.7: 問い合わせ通知イベント発行用。 */
    private final ApplicationEventPublisher eventPublisher;
    private final DomainEventPublisher domainEventPublisher;
    /**
     * 送信者の表示名・アバター解決（クロスドメイン・原則1）。auth ドメインの UserEntity/UserRepository を
     * 直接参照せず、common の {@link NameResolverService}（プリミティブ Map 返却・署名付きアバターURL解決）に委譲する。
     */
    private final NameResolverService nameResolver;
    /** F10.7: 送信者の ADMIN / DEPUTY_ADMIN ロール確認用。 */
    private final UserRoleRepository userRoleRepository;
    @Autowired
    private ScopeLifecycleLockService lifecycleLockService;

    /**
     * 未使用（CMP-261105-1507 で認可を {@link ChatMessageFacade} へ移した）。ただしコンストラクタの引数並びが凍結ストア
     * （D-3 / D-5）の照合キーに含まれており、ここで外すと既存の越境依存が新規違反として再計上されるため残している。
     * 凍結ストアの棚卸し（別任務）で、ストアの該当行と一緒に外すこと。
     */
    @SuppressWarnings("unused")
    private final TournamentContactAccessService tournamentContactAccessService;
    /**
     * F04.12: 招待カード（{@code message_type = 'INVITE_CARD'}）の描画契約 inviteData を role ドメインから
     * 解決する（ドメイン間 Service 呼び出し・原則1/原則5）。Entity は漏らさず {@link InviteCardData} で受け取る。
     */
    private final MembershipInviteService membershipInviteService;
    /**
     * 未使用（CMP-261105-1507 で認可を {@link ChatMessageFacade} へ移した）。ただしコンストラクタの引数並びが凍結ストア
     * （D-3 / D-5）の照合キーに含まれており、ここで外すと既存の越境依存が新規違反として再計上されるため残している。
     * 凍結ストアの棚卸し（別任務）で、ストアの該当行と一緒に外すこと。
     */
    @SuppressWarnings("unused")
    private final EventScopeAccessGuard eventScopeAccessGuard;

    /**
     * チャンネルのメッセージ一覧を取得する（カーソルベースページネーション）。
     * <p>
     * direction に "after" を指定すると cursor より新しいメッセージを昇順で返す（WebSocket再接続後のキャッチアップ用）。
     * それ以外（"before" または null）は従来通り cursor より古いメッセージを降順で返す。
     * </p>
     *
     * <p><b>認可</b>: 閲覧認可は {@link ChatMessageFacade#listMessages} がトランザクションの外で済ませる。
     * 本メソッドは認可を持たない tx 本体である。</p>
     *
     * @param channelId チャンネルID
     * @param viewerId  閲覧ユーザーID（viewer ごとの付加情報に使用）
     * @param cursor    カーソル（メッセージID）。null の場合は最新から取得
     * @param limit     取得件数
     * @param direction 取得方向。"after" で cursor より新しいメッセージを昇順取得。それ以外は従来の降順取得
     * @return カーソルページネーション付きメッセージレスポンス
     */
    public CursorPagedResponse<MessageResponse> listMessages(
            Long channelId, Long viewerId, Long cursor, Integer limit, String direction) {
        int effectiveLimit = resolveLimit(limit);
        Pageable pageable = PageRequest.of(0, effectiveLimit + 1);

        List<ChatMessageEntity> messages;
        if ("after".equals(direction) && cursor != null) {
            // cursor より新しいメッセージを昇順で取得（WebSocket切断後のキャッチアップ用）
            messages = messageRepository.findMessagesAfterCursor(channelId, cursor, pageable);
        } else if (cursor != null) {
            messages = messageRepository.findByChannelIdAndIdLessThan(channelId, cursor, pageable);
        } else {
            messages = messageRepository.findByChannelIdOrderByCreatedAtDescIdDesc(channelId, pageable);
        }

        boolean hasNext = messages.size() > effectiveLimit;
        if (hasNext) {
            messages = messages.subList(0, effectiveLimit);
        }

        List<MessageResponse> responses = enrichMessages(messages, viewerId);

        String nextCursor = hasNext && !messages.isEmpty()
                ? String.valueOf(messages.get(messages.size() - 1).getId())
                : null;

        return CursorPagedResponse.of(
                responses,
                new CursorPagedResponse.CursorMeta(nextCursor, hasNext, effectiveLimit)
        );
    }

    /**
     * チャンネルのメッセージ一覧を取得する（カーソルベースページネーション）。
     * <p>
     * 後方互換性維持のためのオーバーロード。direction = null（= "before" 相当）として委譲する。
     * </p>
     *
     * @param channelId チャンネルID
     * @param viewerId  閲覧ユーザーID（認可判定に使用）
     * @param cursor    カーソル（メッセージID）。null の場合は最新から取得
     * @param limit     取得件数
     * @return カーソルページネーション付きメッセージレスポンス
     */
    public CursorPagedResponse<MessageResponse> listMessages(Long channelId, Long viewerId, Long cursor, Integer limit) {
        return listMessages(channelId, viewerId, cursor, limit, null);
    }

    /**
     * メッセージを送信する。
     *
     * @param channelId チャンネルID
     * @param request   送信リクエスト
     * @param senderId  送信者ユーザーID
     * @return 送信されたメッセージレスポンス
     */
    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public MessageResponse sendMessage(Long channelId, SendMessageRequest request, Long senderId) {
        // 投稿認可（大会連絡チャットは connack 認可 canPost、通常チャンネルはチャンネルメンバー）は
        // ChatMessageFacade#sendMessage がトランザクションの外で済ませる（REST・WebSocket の両経路）。
        boolean sequenceMode = memberRepository.isUnreadCutoverActive();
        ChatChannelEntity channel = sequenceMode ? channelRepository.lockCurrentUnreadChannel(channelId)
                : channelService.findChannelOrThrow(channelId);
        if (channel == null) throw new BusinessException(ChatErrorCode.CHANNEL_NOT_FOUND);

        // スレッドネスト計算: 親メッセージが存在する場合に rootId・depth を設定
        Long rootId = null;
        int depth = 0;
        ChatMessageEntity parentMessage = null;
        if (request.getParentId() != null) {
            parentMessage = findMessageOrThrow(request.getParentId());
            // 他チャンネルの行をロックせず、従来どおり不在と同じ応答にする。
            if (!channel.getId().equals(parentMessage.getChannelId())) {
                throw new BusinessException(ChatErrorCode.MESSAGE_NOT_FOUND);
            }
            if (sequenceMode) {
                parentMessage = channelRepository.lockCurrentUnreadMessage(request.getParentId());
                if (parentMessage == null || !channel.getId().equals(parentMessage.getChannelId())) {
                    throw new BusinessException(ChatErrorCode.MESSAGE_NOT_FOUND);
                }
            }
            // rootId: 親がルートなら親のID、親がネストなら親の rootId を継承
            rootId = parentMessage.getRootId() != null ? parentMessage.getRootId() : parentMessage.getId();
            depth = (parentMessage.getDepth() != null ? parentMessage.getDepth() : 0) + 1;
        }

        // F17.1 Phase 3: VILLAGE_LOBBY での postedAs 検証
        VillageSubjectType postedAsType = VillageSubjectType.USER;
        Long postedAsId = null;
        if (channel.getChannelType() == ChannelType.VILLAGE_LOBBY && channel.getVillageId() != null) {
            VillageSubjectType reqType = request.getPostedAsSubjectType();
            Long reqId = request.getPostedAsSubjectId();
            postedAsType = reqType != null ? reqType : VillageSubjectType.USER;
            postedAsId = postedAsType == VillageSubjectType.USER ? senderId : reqId;
            postingIdentityService.validatePostingIdentity(
                    senderId, channel.getVillageId(), postedAsType, postedAsId);
        }

        Long unreadSequence = null;
        if (sequenceMode) {
            unreadSequence = Math.addExact(channel.getUnreadSequence(), 1L);
            channelRepository.updateUnreadSequence(channelId, unreadSequence);
        }

        ChatMessageEntity message = ChatMessageEntity.builder()
                .channelId(channelId)
                .unreadSequence(unreadSequence)
                .senderId(senderId)
                .postedAsSubjectType(postedAsType)
                .postedAsSubjectId(postedAsId)
                .parentId(request.getParentId())
                .rootId(rootId)
                .depth(depth)
                .body(request.getBody())
                .scheduledAt(request.getScheduledAt())
                .build();

        ChatMessageEntity saved = messageRepository.save(message);

        // 親メッセージの返信数をインクリメント + active_thread_count 管理
        if (parentMessage != null) {
            parentMessage.incrementReplyCount();
            // 初回返信（depth==0のルートへの返信数が1になった）場合、チャンネルのアクティブスレッド数をインクリメント
            if (parentMessage.isRootMessage() && parentMessage.getReplyCount() == 1) {
                channel.incrementActiveThreadCount();
            }
            messageRepository.save(parentMessage);
        }

        // 添付ファイルを保存（F13 Phase 4-β: 同時に StorageQuotaService.recordUpload を発火）
        List<AttachmentResponse> attachmentResponses = saveAttachments(
                saved.getId(), request.getAttachments(), channel, senderId);

        // チャンネルの最終メッセージ情報を更新
        String preview = toPreview(request.getBody());
        channel.updateLastMessage(LocalDateTime.now(), preview);

        // 未読カウント根治: 送信者以外の全チャンネルメンバーの unread_count を一括インクリメントする。
        // メンバー数に依存しない1回のUPDATE文で実施し、N+1を避ける（ChatChannelMemberRepository参照）。
        memberRepository.incrementUnreadCountForOthers(channelId, senderId);

        log.info("メッセージ送信完了: messageId={}, channelId={}, senderId={}", saved.getId(), channelId, senderId);
        // 送信者情報を 1 回だけ解決し、レスポンスの sender 付与と問い合わせ通知の displayName に共用する。
        MessageResponse.SenderDto senderDto = senderDtoOf(senderId, resolveSenders(List.of(senderId)));
        MessageResponse response = chatMapper.toMessageResponseWithDetails(
                saved, attachmentResponses, List.of(), senderDto);
        // F04.2: WebSocket でチャンネル参加者全員に配信（@Transactional 内だが配信タイミングは送信後で許容）
        chatMessagePublisher.publishCreated(channelId, response);
        eventPublisher.publishEvent(new com.mannschaft.app.chat.event.ChatUnreadInvalidatedEvent(channelId));

        // F10.7: 問い合わせチャンネルへのメッセージ送信時に InquiryReceivedEvent を発行する。
        // 送信者が ADMIN / DEPUTY_ADMIN の場合は通知しない（スタッフ間の返信は通知不要）。
        if (Boolean.TRUE.equals(channel.getIsInquiryChannel()) && channel.getTeamId() != null) {
            boolean isSenderAdmin = userRoleRepository.countTeamAdminByUserIdAndTeamId(senderId, channel.getTeamId()) > 0;
            if (!isSenderAdmin) {
                String senderDisplayName = senderDto != null ? senderDto.displayName() : DEFAULT_SENDER_DISPLAY_NAME;
                eventPublisher.publishEvent(new InquiryReceivedEvent(
                        channel.getTeamId(),
                        channelId,
                        channel.getName() != null ? channel.getName() : "問い合わせ",
                        senderId,
                        senderDisplayName,
                        saved.getId()
                ));
            }
        }

        return response;
    }

    /**
     * メッセージを編集する。
     *
     * @param messageId メッセージID
     * @param request   編集リクエスト
     * @param userId    操作ユーザーID
     * @return 編集されたメッセージレスポンス
     */
    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public MessageResponse editMessage(Long messageId, EditMessageRequest request, Long userId) {
        // 送信者本人であることは ChatMessageFacade#editMessage がトランザクションの外で保証する。
        ChatMessageEntity message = findMessageOrThrow(messageId);
        if (memberRepository.isUnreadCutoverActive()) {
            if (channelRepository.lockCurrentUnreadChannel(message.getChannelId()) == null) {
                throw new BusinessException(ChatErrorCode.CHANNEL_NOT_FOUND);
            }
            message = channelRepository.lockCurrentUnreadMessage(messageId);
            if (message == null) throw new BusinessException(ChatErrorCode.MESSAGE_NOT_FOUND);
        }

        message.editBody(request.getBody());
        ChatMessageEntity saved = messageRepository.save(message);

        // 編集したのが最新メッセージなら、部屋一覧のプレビューも新しい本文に追従させる。
        refreshPreviewAfterEdit(message);

        log.info("メッセージ編集完了: messageId={}", messageId);
        MessageResponse response = enrichMessage(saved, userId);
        // F04.2: WebSocket でチャンネル参加者全員に配信
        chatMessagePublisher.publishUpdated(saved.getChannelId(), response);
        return response;
    }

    /**
     * メッセージを削除する（論理削除）。
     *
     * @param messageId メッセージID
     * @param userId    操作ユーザーID
     */
    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public void deleteMessage(Long messageId, Long userId) {
        // F04.2 §5 の削除権限（投稿者本人 / チャンネル OWNER・ADMIN / スコープ ADMIN / SYSTEM_ADMIN）と
        // 監査ログ（CHAT_MESSAGE_DELETED_BY_ADMIN）は ChatMessageFacade#deleteMessage が担う。
        ChatMessageEntity message = findMessageOrThrow(messageId);
        boolean sequenceMode = memberRepository.isUnreadCutoverActive();
        ChatChannelEntity channel = sequenceMode ? channelRepository.lockCurrentUnreadChannel(message.getChannelId())
                : findChannelOfMessage(message);
        if (channel == null) throw new BusinessException(ChatErrorCode.CHANNEL_NOT_FOUND);
        if (sequenceMode) {
            message = channelRepository.lockCurrentUnreadMessage(messageId);
            if (message == null) throw new BusinessException(ChatErrorCode.MESSAGE_NOT_FOUND);
        }

        // F13 Phase 4-β: 論理削除前に添付ファイル一覧を取得し、各添付の使用量を減算
        List<ChatMessageAttachmentEntity> attachments = attachmentRepository.findByMessageId(messageId);
        if (!attachments.isEmpty()) {
            for (ChatMessageAttachmentEntity attachment : attachments) {
                chatAttachmentService.recordAttachmentDeletion(
                        channel, attachment, userId, message.getSenderId());
                chatAttachmentService.releaseMessageAttachment(attachment);
                if (attachment.getFileKey() != null && !attachment.getFileKey().isBlank()) {
                    domainEventPublisher.publish(new S3ObjectDeleteEvent(attachment.getFileKey()));
                }
            }
        }

        // 最新メッセージを削除する場合は、削除後に部屋一覧のプレビューを直前の未削除メッセージへ差し戻す。
        boolean wasLatest = messageRepository.findFirstByChannelIdOrderByCreatedAtDescIdDesc(message.getChannelId())
                .map(latest -> latest.getId().equals(messageId))
                .orElse(false);

        message.softDelete();
        messageRepository.save(message);

        if (wasLatest) {
            revertPreviewAfterDelete(channel);
        }

        // 返信削除後: 親の replyCount を減らし、0 になった場合は active_thread_count をデクリメント
        if (message.getParentId() != null) {
            messageRepository.findById(message.getParentId()).ifPresent(parent -> {
                parent.decrementReplyCount();
                if (parent.isRootMessage() && parent.getReplyCount() == 0) {
                    ChatChannelEntity parentChannel = channelService.findChannelOrThrow(parent.getChannelId());
                    parentChannel.decrementActiveThreadCount();
                }
                messageRepository.save(parent);
            });
        }

        log.info("メッセージ削除完了: messageId={}", messageId);
        // F04.2: WebSocket でチャンネル参加者全員に配信
        String deletedAtStr = LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        eventPublisher.publishEvent(new com.mannschaft.app.chat.event.ChatMessageDeletedEvent(
                message.getChannelId(), messageId, deletedAtStr));
        eventPublisher.publishEvent(new com.mannschaft.app.chat.event.ChatUnreadInvalidatedEvent(message.getChannelId()));
    }

    /**
     * スレッド返信一覧を取得する（後方互換のため残す）。
     *
     * @param parentId 親メッセージID
     * @return メッセージレスポンスリスト
     */
    public List<MessageResponse> listThreadReplies(Long parentId, Long userId) {
        ChatMessageEntity parent = findMessageOrThrow(parentId);
        // F08.7.1: 大会/ディビジョン連絡チャットの返信一覧も canView を通す（メッセージ本文の漏洩防止）。
        // 本メソッドは Controller から呼ばれない後方互換の入口のため、認可を自身で持つ。
        channelAccessGuard.checkMessageViewAccess(parent, userId);
        List<ChatMessageEntity> replies = messageRepository.findByParentIdOrderByCreatedAtAscIdAsc(parentId);
        return enrichMessages(replies, userId);
    }

    /**
     * スレッドの全返信をフラット取得する（無制限ネスト対応）。
     *
     * @param messageId ルートメッセージID
     * @param cursor    カーソル（ページネーション用）
     * @param limit     取得件数
     * @return スレッドレスポンス
     */
    public ThreadResponse getThread(Long messageId, String cursor, Integer limit, Long userId) {
        // 閲覧認可（拒否は不在メッセージと同一応答）は ChatMessageFacade#getThread が済ませる。
        ChatMessageEntity root = findMessageOrThrow(messageId);
        int effectiveLimit = resolveLimit(limit);

        // カーソルをページ番号に変換（簡易実装: cursor は "page_N" 形式）
        int page = parseCursorAsPage(cursor);
        Pageable pageable = PageRequest.of(page, effectiveLimit);

        Page<ChatMessageEntity> replyPage = messageRepository
                .findByRootIdAndDeletedAtIsNullOrderByCreatedAtAscIdAsc(messageId, pageable);

        List<MessageResponse> messages = enrichMessages(replyPage.getContent(), userId);

        boolean hasMore = replyPage.hasNext();
        String nextCursor = hasMore ? "page_" + (page + 1) : null;

        MessageResponse rootResponse = enrichMessage(root, userId);
        return new ThreadResponse(
                rootResponse,
                messages,
                (int) replyPage.getTotalElements(),
                nextCursor,
                hasMore
        );
    }

    /**
     * アクティブスレッド一覧を取得する（reply_count > 0 のトップレベルメッセージ）。
     *
     * @param channelId チャンネルID
     * @param cursor    カーソル（ページネーション用）
     * @param limit     取得件数
     * @return アクティブスレッドアイテムレスポンスのカーソルページ
     */
    public CursorPagedResponse<ActiveThreadItemResponse> getActiveThreads(
            Long channelId, Long userId, String cursor, Integer limit) {
        // 閲覧認可は ChatMessageFacade#getActiveThreads が ChatChannelAccessGuard#checkChannelViewAccess で済ませる
        // （大会は canView / それ以外はメンバーシップの分岐を 1 箇所に保つ）。
        int effectiveLimit = resolveLimit(limit);
        int page = parseCursorAsPage(cursor);
        Pageable pageable = PageRequest.of(page, effectiveLimit + 1);

        Page<ChatMessageEntity> threadPage = messageRepository.findActiveThreadsByChannelId(channelId, pageable);
        List<ChatMessageEntity> threads = threadPage.getContent();

        boolean hasNext = threads.size() > effectiveLimit;
        List<ChatMessageEntity> pageItems = hasNext ? threads.subList(0, effectiveLimit) : threads;

        List<ActiveThreadItemResponse> responses = pageItems.stream()
                .map(m -> new ActiveThreadItemResponse(
                        m.getId(),
                        m.getSenderId(),
                        null, // senderDisplayName は UserQueryService 経由で取得（現在は null）
                        m.getBody(),
                        m.getReplyCount(),
                        m.getUpdatedAt(),
                        truncate(m.getBody(), PREVIEW_LENGTH),
                        m.getCreatedAt()
                ))
                .collect(Collectors.toList());

        String nextCursor = hasNext ? "page_" + (page + 1) : null;
        return CursorPagedResponse.of(
                responses,
                new CursorPagedResponse.CursorMeta(nextCursor, hasNext, effectiveLimit)
        );
    }

    /**
     * カーソル文字列をページ番号に変換する。
     *
     * @param cursor カーソル文字列（"page_N" 形式）。null の場合は 0 を返す
     * @return ページ番号
     */
    private int parseCursorAsPage(String cursor) {
        if (cursor == null) {
            return 0;
        }
        try {
            return Integer.parseInt(cursor.replace("page_", ""));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * 文字列を指定長で切り詰める。
     */
    private String truncate(String text, int maxLength) {
        if (text == null) return null;
        return text.length() > maxLength ? text.substring(0, maxLength) : text;
    }

    /**
     * メッセージをピン留め/解除する。
     *
     * @param messageId メッセージID
     * @param pinned    ピン留めするかどうか
     * @return 更新されたメッセージレスポンス
     */
    @Transactional
    public MessageResponse togglePin(Long messageId, boolean pinned, Long userId) {
        // ピン留めはモデレーション相当として投稿認可（大会は canPost、通常はチャンネルメンバー）を要求する。
        // 認可は ChatMessageFacade#togglePin がトランザクションの外で済ませる。
        ChatMessageEntity message = findMessageOrThrow(messageId);
        if (pinned) {
            message.pin();
        } else {
            message.unpin();
        }
        ChatMessageEntity saved = messageRepository.save(message);
        log.info("メッセージピン留め変更: messageId={}, pinned={}", messageId, pinned);
        return enrichMessage(saved, userId);
    }

    /**
     * メッセージを転送する。
     *
     * @param messageId メッセージID
     * @param request   転送リクエスト
     * @param userId    転送者ユーザーID
     * @return 転送されたメッセージレスポンス
     */
    @Transactional
    public MessageResponse forwardMessage(Long messageId, ForwardMessageRequest request, Long userId) {
        // 転送元の閲覧認可（拒否は不在メッセージと同一応答）と転送先の投稿認可は、この順で
        // ChatMessageFacade#forwardMessage がトランザクションの外で済ませる。
        ForwardMessageRequest.AuthorizedChannels authorized = request.getAuthorizedChannels();
        if (authorized == null) {
            throw new BusinessException(ChatErrorCode.MESSAGE_NOT_FOUND);
        }
        var expectedGenerations = new ArrayList<ScopeLifecycleLockService.ExpectedGeneration>(2);
        addForwardScope(expectedGenerations, authorized.source(), ChatErrorCode.MESSAGE_NOT_FOUND);
        addForwardScope(expectedGenerations, authorized.target(), ChatErrorCode.CHANNEL_NOT_FOUND);
        if (!expectedGenerations.isEmpty()) {
            lifecycleLockService.lockAndCheckGenerations(expectedGenerations);
        }
        ChatMessageEntity original = findMessageOrThrow(messageId);
        requireForwardChannel(original.getChannelId(), authorized.source(), ChatErrorCode.MESSAGE_NOT_FOUND);
        requireForwardChannel(request.getTargetChannelId(), authorized.target(), ChatErrorCode.CHANNEL_NOT_FOUND);

        String body = request.getAdditionalComment() != null
                ? request.getAdditionalComment() + "\n\n" + original.getBody()
                : original.getBody();

        ChatMessageEntity forwarded = ChatMessageEntity.builder()
                .channelId(request.getTargetChannelId())
                .senderId(userId)
                .body(body)
                .forwardedFromId(messageId)
                .build();

        ChatMessageEntity saved = messageRepository.save(forwarded);
        log.info("メッセージ転送完了: originalId={}, forwardedId={}, targetChannelId={}",
                messageId, saved.getId(), request.getTargetChannelId());
        return enrichMessage(saved, userId);
    }

    private static void addForwardScope(List<ScopeLifecycleLockService.ExpectedGeneration> expectedGenerations,
                                        ChatChannelMutationScope.Snapshot snapshot, ErrorCode notFound) {
        if (snapshot == null || !snapshot.scope().hasValidParent()) {
            throw new BusinessException(notFound);
        }
        if (snapshot.scope().lifecycleKind() != null) {
            expectedGenerations.add(new ScopeLifecycleLockService.ExpectedGeneration(snapshot.scope().lifecycleKind(),
                    snapshot.scope().lifecycleId(), snapshot.generation(), notFound));
        }
    }

    private void requireForwardChannel(Long channelId, ChatChannelMutationScope.Snapshot snapshot, ErrorCode notFound) {
        if (!channelId.equals(snapshot.channelId())) {
            throw new BusinessException(notFound);
        }
        if (snapshot.scope().lifecycleKind() != null
                && channelRepository.findById(channelId).filter(snapshot.scope()::matches).isEmpty()) {
            throw new BusinessException(notFound);
        }
    }

    /**
     * メッセージを検索する。
     *
     * @param channelId チャンネルID
     * @param keyword   検索キーワード
     * @param limit     取得件数
     * @return メッセージレスポンスリスト
     */
    public List<MessageResponse> searchMessages(Long channelId, String keyword, Integer limit, Long userId) {
        // 閲覧認可は ChatMessageFacade#searchMessages がトランザクションの外で済ませる。
        int effectiveLimit = resolveLimit(limit);
        Pageable pageable = PageRequest.of(0, effectiveLimit);
        List<ChatMessageEntity> messages = messageRepository.searchByKeyword(channelId, keyword, pageable);
        return enrichMessages(messages, userId);
    }

    /**
     * メッセージが属するチャンネルを取得する。チャンネルが不在（論理削除済み）なら、メッセージも不在として扱う。
     */
    /** 部屋一覧プレビュー用に本文を先頭 {@value #PREVIEW_LENGTH} 文字へ切り詰める。 */
    private static String toPreview(String body) {
        return body.length() > PREVIEW_LENGTH ? body.substring(0, PREVIEW_LENGTH) : body;
    }

    /**
     * 一覧プレビューに載せる表示用の文字列を、メッセージの種別に応じて作る。
     *
     * <p>通常のテキスト・転送メッセージは本文の先頭 {@value #PREVIEW_LENGTH} 文字。招待カード
     * （{@code message_type = 'INVITE_CARD'}）の本文は内部マーカー {@code [招待カード]} なので表示に使わず、
     * 招待先名を省いた {@value #INVITE_CARD_FALLBACK_PREVIEW} を暫定で載せる。招待先名を含む本来の文言
     * （投稿時の「{招待先名} への招待を送りました」・F04.12 §D-14 の保存契約）は、role ドメインの参照を要するため
     * トランザクションの外で {@link ChatInviteCardPreviewRefresher} が {@link #applyInviteCardPreview} で上書きする
     * （D-3T: このトランザクションから role ドメインへ越境しない）。</p>
     */
    private String previewOf(ChatMessageEntity message) {
        if ("INVITE_CARD".equals(message.getMessageType())) {
            return INVITE_CARD_FALLBACK_PREVIEW;
        }
        return toPreview(message.getBody());
    }

    /** 招待カードの暫定プレビュー。招待先名を解決できない場合もこのまま残る。 */
    static final String INVITE_CARD_FALLBACK_PREVIEW = "招待を送りました";

    /**
     * 招待カードのプレビュー更新に必要な参照。
     *
     * @param messageId 招待カードのメッセージID
     * @param tokenId   招待トークンID（role ドメインの参照キー）
     * @param senderId  招待カードの送信者（inviteData の閲覧者として渡す）
     */
    public record InviteCardPreviewTarget(Long messageId, Long tokenId, Long senderId) {
    }

    /**
     * チャンネルの最新の未削除メッセージが招待カードなら、その参照を返す（トランザクションの外で呼ぶ）。
     */
    public Optional<InviteCardPreviewTarget> findLatestInviteCardPreviewTarget(Long channelId) {
        return messageRepository.findFirstByChannelIdOrderByCreatedAtDescIdDesc(channelId)
                .filter(m -> "INVITE_CARD".equals(m.getMessageType()) && m.getInviteTokenId() != null)
                .map(m -> new InviteCardPreviewTarget(m.getId(), m.getInviteTokenId(), m.getSenderId()));
    }

    /**
     * 招待カードのプレビュー文言を確定する。更新対象のカードがまだ最新のときだけ、プレビュー本文を上書きする
     * （確定までの間に新しい投稿があれば、その投稿のプレビューを壊さない）。chat ドメイン内で完結する。
     */
    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public void applyInviteCardPreview(Long channelId, Long cardMessageId, String preview) {
        boolean sequenceMode = memberRepository.isUnreadCutoverActive();
        ChatChannelEntity currentChannel = sequenceMode ? channelRepository.lockCurrentUnreadChannel(channelId) : null;
        if (sequenceMode && currentChannel == null) throw new BusinessException(ChatErrorCode.CHANNEL_NOT_FOUND);
        boolean stillLatest = messageRepository.findFirstByChannelIdOrderByCreatedAtDescIdDesc(channelId)
                .map(latest -> latest.getId().equals(cardMessageId))
                .orElse(false);
        if (!stillLatest) {
            return;
        }
        if (currentChannel == null) currentChannel = channelService.findChannelOrThrow(channelId);
        currentChannel.updateLastMessage(currentChannel.getLastMessageAt(), toPreview(preview));
    }

    /** 編集したメッセージがチャンネルの最新なら、プレビュー本文だけを新しい本文に更新する（最終投稿日時は不変）。 */
    private void refreshPreviewAfterEdit(ChatMessageEntity edited) {
        boolean isLatest = messageRepository.findFirstByChannelIdOrderByCreatedAtDescIdDesc(edited.getChannelId())
                .map(latest -> latest.getId().equals(edited.getId()))
                .orElse(false);
        if (!isLatest) {
            return;
        }
        ChatChannelEntity channel = findChannelOfMessage(edited);
        channel.updateLastMessage(channel.getLastMessageAt(), previewOf(edited));
    }

    /** 最新メッセージの削除後、プレビューを直前の未削除メッセージへ差し戻す。無ければ空にする。 */
    private void revertPreviewAfterDelete(ChatChannelEntity channel) {
        messageRepository.findFirstByChannelIdOrderByCreatedAtDescIdDesc(channel.getId())
                .ifPresentOrElse(
                        prev -> channel.updateLastMessage(prev.getCreatedAt(), previewOf(prev)),
                        () -> channel.updateLastMessage(null, null));
    }

    private ChatChannelEntity findChannelOfMessage(ChatMessageEntity message) {
        return channelRepository.findById(message.getChannelId())
                .orElseThrow(() -> new BusinessException(ChatErrorCode.MESSAGE_NOT_FOUND));
    }

    /**
     * 添付ファイルの署名付きダウンロード URL 発行について、呼出ユーザーが当該オブジェクトを
     * 閲覧してよいことを保証する。
     *
     * <p>オブジェクトキーからそれが属するチャンネルを解決し、本文閲覧と同一の判定
     * （{@link ChatChannelAccessGuard#checkChannelViewAccess}）を適用する。対象はメッセージ添付
     * （{@code chat_message_attachments.file_key}）とチャンネルアイコン
     * （{@code chat_channels.icon_key}）であり、いずれにも該当しないキーは
     * チャットが管理するオブジェクトではないため拒否する（fail-closed）。</p>
     *
     * @param fileKey ストレージ上のオブジェクトキー
     * @param userId  呼出ユーザー ID
     * @throws BusinessException 閲覧権限がない場合（{@link ChatErrorCode#CHANNEL_ACCESS_DENIED}）
     */
    public StorageAclDownloadRequest resolveAttachmentDownloadRequest(String fileKey, Long userId) {
        var messageAttachment = attachmentRepository.findFirstByFileKey(fileKey);
        if (messageAttachment.isPresent()) {
            ChatMessageAttachmentEntity attachment = messageAttachment.get();
            ChatMessageEntity message = messageRepository.findById(attachment.getMessageId()).orElse(null);
            if (message == null) {
                return null;
            }
            ChatChannelEntity channel = channelService.findChannelOrThrow(message.getChannelId());
            channelAccessGuard.checkChannelViewAccess(channel, userId, ChatErrorCode.CHANNEL_NOT_FOUND);
            return new StorageAclDownloadRequest(fileKey,
                    chatAttachmentService.resolveAclScope(channel, message.getSenderId()),
                    new StorageAclContentReference("CHAT_CHANNEL", channel.getId().toString()),
                    new StorageAclAttachmentBinding("CHAT_MESSAGE_ATTACHMENT", attachment.getId().toString()));
        }

        return channelRepository.findFirstByIconKey(fileKey)
                .map(channel -> {
                    channelAccessGuard.checkChannelViewAccess(channel, userId, ChatErrorCode.CHANNEL_NOT_FOUND);
                    return new StorageAclDownloadRequest(fileKey,
                            chatAttachmentService.resolveAclScope(channel, channel.getCreatedBy()),
                            new StorageAclContentReference("CHAT_CHANNEL", channel.getId().toString()),
                            new StorageAclAttachmentBinding("CHAT_CHANNEL_ICON", channel.getId().toString()));
                })
                .orElse(null);
    }

    /**
     * 親チャンネルの閲覧認可を先に済ませ、ACL の scope・親・attachment binding が一致する場合だけ
     * 署名 URL を発行する。未知キーは ACL 側の 404 に正規化する。
     */
    public String generateAttachmentDownloadUrl(String fileKey, Long userId, java.time.Duration ttl) {
        StorageAclDownloadRequest request = resolveAttachmentDownloadRequest(fileKey, userId);
        if (request == null) {
            return storageAccessService.generateDownloadUrl(fileKey, null, null, null, ttl);
        }
        return storageAccessService.generateDownloadUrl(fileKey, request.scope(),
                request.parentContentReference(), request.attachmentBinding(), ttl);
    }

    /**
     * メッセージエンティティを取得する。見つからない場合は例外をスローする。
     *
     * @param messageId メッセージID
     * @return メッセージエンティティ
     */
    ChatMessageEntity findMessageOrThrow(Long messageId) {
        return messageRepository.findById(messageId)
                .orElseThrow(() -> new BusinessException(ChatErrorCode.MESSAGE_NOT_FOUND));
    }

    private List<AttachmentResponse> saveAttachments(Long messageId,
                                                     List<AttachmentRequest> attachments,
                                                     ChatChannelEntity channel,
                                                     Long senderId) {
        if (attachments == null || attachments.isEmpty()) {
            return List.of();
        }
        List<AttachmentResponse> responses = new ArrayList<>();
        for (AttachmentRequest req : attachments) {
            ChatMessageAttachmentEntity attachment = ChatMessageAttachmentEntity.builder()
                    .messageId(messageId)
                    .fileKey(req.getFileKey())
                    .fileName(req.getFileName())
                    .fileSize(req.getFileSize())
                    .contentType(req.getContentType())
                    .build();
            ChatMessageAttachmentEntity saved = attachmentRepository.save(attachment);

            chatAttachmentService.claimMessageAttachment(channel, saved, senderId);

            // F13 Phase 4-β: 添付 INSERT 直後に統合クォータ使用量を加算
            chatAttachmentService.recordAttachmentUpload(channel, saved, senderId);

            responses.add(chatMapper.toAttachmentResponse(saved));
        }
        return responses;
    }

    private MessageResponse enrichMessage(ChatMessageEntity message, Long viewerUserId) {
        List<ChatMessageAttachmentEntity> attachments = attachmentRepository.findByMessageId(message.getId());
        List<ChatMessageReactionEntity> reactions = reactionRepository.findByMessageId(message.getId());
        Map<Long, MessageResponse.SenderDto> resolved = resolveSenders(
                message.getSenderId() != null ? List.of(message.getSenderId()) : List.of());
        MessageResponse response = chatMapper.toMessageResponseWithDetails(
                message,
                chatMapper.toAttachmentResponseList(attachments),
                chatMapper.toReactionResponseList(reactions),
                senderDtoOf(message.getSenderId(), resolved)
        );
        return withInviteData(response, message, viewerUserId);
    }

    private List<MessageResponse> enrichMessages(List<ChatMessageEntity> messages, Long viewerUserId) {
        // N+1 回避: 全メッセージの senderId を集め、表示名・アバターを各 1 クエリで一括解決してから Map で引く
        Map<Long, MessageResponse.SenderDto> resolved = resolveSenders(
                messages.stream().map(ChatMessageEntity::getSenderId).collect(Collectors.toList()));
        // CMP-261103-1225: メッセージごとの添付・リアクション取得（N+1）を、それぞれ messageId の IN 句 1 クエリへまとめる。
        // IN の件数は呼び出し元の取得件数（一覧・検索は最大 MAX_MESSAGE_LIMIT、返信一覧は親 1 件分）と同じで分割しない。
        // 各メッセージ内の並びは ID 昇順（修正前の findByMessageId の実際の返却順と同じ）。
        Map<Long, List<ChatMessageAttachmentEntity>> attachmentsByMessage = new HashMap<>();
        Map<Long, List<ChatMessageReactionEntity>> reactionsByMessage = new HashMap<>();
        if (!messages.isEmpty()) {
            List<Long> messageIds = messages.stream().map(ChatMessageEntity::getId).distinct().toList();
            for (ChatMessageAttachmentEntity a : attachmentRepository.findByMessageIdInOrderByIdAsc(messageIds)) {
                attachmentsByMessage.computeIfAbsent(a.getMessageId(), k -> new ArrayList<>()).add(a);
            }
            for (ChatMessageReactionEntity r : reactionRepository.findByMessageIdInOrderByIdAsc(messageIds)) {
                reactionsByMessage.computeIfAbsent(r.getMessageId(), k -> new ArrayList<>()).add(r);
            }
        }
        List<MessageResponse> responses = new ArrayList<>();
        for (ChatMessageEntity message : messages) {
            List<ChatMessageAttachmentEntity> attachments =
                    attachmentsByMessage.getOrDefault(message.getId(), List.of());
            List<ChatMessageReactionEntity> reactions =
                    reactionsByMessage.getOrDefault(message.getId(), List.of());
            MessageResponse response = chatMapper.toMessageResponseWithDetails(
                    message,
                    chatMapper.toAttachmentResponseList(attachments),
                    chatMapper.toReactionResponseList(reactions),
                    senderDtoOf(message.getSenderId(), resolved)
            );
            responses.add(withInviteData(response, message, viewerUserId));
        }
        return responses;
    }

    /**
     * F04.12: 招待カード（{@code message_type = 'INVITE_CARD'} かつ {@code invite_token_id} 非 NULL）の
     * メッセージに inviteData を付与する（設計書 §5・A-4）。それ以外のメッセージは無変更で返す
     * （{@code messageType} は既に mapper がトップレベル付与済み・inviteData は null）。
     *
     * <p>inviteData の解決は role ドメインの {@link MembershipInviteService#resolveInviteCardData(Long, Long)}
     * にドメイン間 Service 呼び出しで委譲する（chat から role の Repository/Entity を直接触らない・原則1/D-1）。
     * {@code viewerUserId} は宛先本人判定（isTarget）に用いる。</p>
     */
    private MessageResponse withInviteData(
            MessageResponse response, ChatMessageEntity message, Long viewerUserId) {
        if (!"INVITE_CARD".equals(message.getMessageType()) || message.getInviteTokenId() == null) {
            return response;
        }
        InviteCardData data = membershipInviteService.resolveInviteCardData(
                message.getInviteTokenId(), viewerUserId);
        if (data == null) {
            return response;
        }
        MessageResponse.InviteCardDto inviteData = new MessageResponse.InviteCardDto(
                data.tokenId(), data.scopeType(), data.scopeId(),
                data.scopeName(), data.status(), data.isTarget(), data.expiresAt());
        return response.toBuilder().inviteData(inviteData).build();
    }

    /**
     * 送信者 ID 群から表示情報を一括解決する（N+1 回避の肝）。
     * <p>auth ドメインの UserEntity を直接参照せず、common の {@link NameResolverService} に委譲する。
     * 重複・null を除いた一意 ID 群で表示名・アバターをそれぞれ 1 クエリ取得し、
     * {@link MessageResponse.SenderDto} の Map を構築する。displayName が解決できない ID は
     * "ユーザー" にフォールバックする。avatarUrl は署名付き表示 URL（未設定は null）。</p>
     */
    private Map<Long, MessageResponse.SenderDto> resolveSenders(Collection<Long> senderIds) {
        Set<Long> ids = new LinkedHashSet<>();
        for (Long id : senderIds) {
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
            if (displayName == null) {
                displayName = DEFAULT_SENDER_DISPLAY_NAME;
            }
            result.put(id, new MessageResponse.SenderDto(id, displayName, avatarUrls.get(id)));
        }
        return result;
    }

    /**
     * 解決済み Map から senderId に対応する {@link MessageResponse.SenderDto} を引く。
     * senderId が null なら null、Map に無ければ "ユーザー" フォールバックの DTO を返す。
     */
    private MessageResponse.SenderDto senderDtoOf(Long senderId, Map<Long, MessageResponse.SenderDto> resolved) {
        if (senderId == null) {
            return null;
        }
        MessageResponse.SenderDto dto = resolved.get(senderId);
        return dto != null ? dto : new MessageResponse.SenderDto(senderId, DEFAULT_SENDER_DISPLAY_NAME, null);
    }

    private int resolveLimit(Integer limit) {
        if (limit == null || limit <= 0) {
            return DEFAULT_MESSAGE_LIMIT;
        }
        return Math.min(limit, MAX_MESSAGE_LIMIT);
    }
}
