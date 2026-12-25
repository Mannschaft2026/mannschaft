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
import com.mannschaft.app.common.CursorPagedResponse;
import com.mannschaft.app.common.DomainEventPublisher;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.storage.S3ObjectDeleteEvent;
import com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclDownloadRequest;
import com.mannschaft.app.common.storage.acl.StorageAccessService;
import com.mannschaft.app.event.service.EventScopeAccessGuard;
import com.mannschaft.app.role.repository.UserRoleRepository;
import com.mannschaft.app.tournament.service.TournamentContactAccessService;
import com.mannschaft.app.village.entity.enums.VillageSubjectType;
import com.mannschaft.app.village.service.PostingIdentityService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
    /** F17.1 Phase 3: VILLAGE_LOBBY での postedAs 検証用。 */
    private final PostingIdentityService postingIdentityService;
    /** F10.7: 問い合わせ通知イベント発行用。 */
    private final ApplicationEventPublisher eventPublisher;
    private final DomainEventPublisher domainEventPublisher;
    /**
     * 問い合わせ通知（F10.7）に載せる送信者の表示名の解決に使う（通知の名前は名無しさん第2弾の範囲）。
     * メッセージ応答の送信者名は、スコープの在籍で名無しを決める {@link ChatMessagePresenter} がトランザクションの外で付ける
     * （名無しさん第1弾 CMP-261222-2300。本クラスから本名の一括解決を呼ばない: 番人 {@code NanashiChatSenderNameArchTest}）。
     */
    private final NameResolverService nameResolver;
    /** F10.7: 送信者の ADMIN / DEPUTY_ADMIN ロール確認用。 */
    private final UserRoleRepository userRoleRepository;
    /**
     * 未使用（CMP-261105-1507 で認可を {@link ChatMessageFacade} へ移した）。ただしコンストラクタの引数並びが凍結ストア
     * （D-3 / D-5）の照合キーに含まれており、ここで外すと既存の越境依存が新規違反として再計上されるため残している。
     * 凍結ストアの棚卸し（別任務）で、ストアの該当行と一緒に外すこと。
     */
    @SuppressWarnings("unused")
    private final TournamentContactAccessService tournamentContactAccessService;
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

        List<MessageResponse> responses = enrichMessages(messages);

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
    @Transactional
    public MessageResponse sendMessage(Long channelId, SendMessageRequest request, Long senderId) {
        // 投稿認可（大会連絡チャットは connack 認可 canPost、通常チャンネルはチャンネルメンバー）は
        // ChatMessageFacade#sendMessage がトランザクションの外で済ませる（REST・WebSocket の両経路）。
        ChatChannelEntity channel = channelService.findChannelOrThrow(channelId);

        // スレッドネスト計算: 親メッセージが存在する場合に rootId・depth を設定
        Long rootId = null;
        int depth = 0;
        ChatMessageEntity parentMessage = null;
        if (request.getParentId() != null) {
            parentMessage = findMessageOrThrow(request.getParentId());
            // 親は同一チャンネル内に限る。他チャンネル（存在を知り得ないものを含む）の ID は不在と同一に扱う。
            if (!channel.getId().equals(parentMessage.getChannelId())) {
                throw new BusinessException(ChatErrorCode.MESSAGE_NOT_FOUND);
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

        ChatMessageEntity message = ChatMessageEntity.builder()
                .channelId(channelId)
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
        // 予約日時が到来済み（または過去）の予約はこの送信で配信する。送信済みの印を付け、予約配信バッチが二重に配らない
        // ようにする（名無しさん第1弾 CMP-261222-2300 AC22。未来の予約は配信せず、バッチが確定させたときに一度だけ配る）。
        // 送信済みの印はエンティティの保存では書かない列なので、条件付き UPDATE で確定させ、応答用にメモリへも写す。
        if (saved.getScheduledAt() != null && !isPendingSchedule(saved.getScheduledAt(), saved.getCreatedAt())
                && messageRepository.markScheduledSentIfDue(saved.getId(), saved.getCreatedAt()) == 1) {
            saved.reflectScheduledSent(saved.getCreatedAt());
        }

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
        // 送信者は生の ID のまま返す。表示の送信者名と WebSocket の配信（コミット後）は ChatMessageFacade が付ける。
        MessageResponse response = chatMapper.toMessageResponseWithDetails(
                saved, attachmentResponses, List.of(), null);

        // F10.7: 問い合わせチャンネルへのメッセージ送信時に InquiryReceivedEvent を発行する。
        // 送信者が ADMIN / DEPUTY_ADMIN の場合は通知しない（スタッフ間の返信は通知不要）。
        if (Boolean.TRUE.equals(channel.getIsInquiryChannel()) && channel.getTeamId() != null) {
            boolean isSenderAdmin = userRoleRepository.countTeamAdminByUserIdAndTeamId(senderId, channel.getTeamId()) > 0;
            if (!isSenderAdmin) {
                String senderDisplayName = nameResolver.resolveUserDisplayName(senderId);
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
     * @return 編集されたメッセージレスポンスと、行ロック時点で送信前の予約だったか
     */
    @Transactional
    public EditResult editMessage(Long messageId, EditMessageRequest request, Long userId) {
        // 送信者本人であることは ChatMessageFacade#editMessage がトランザクションの外で保証する。
        // 予約送信の確定と同じ行をロックして読む（確定済みの印を未送信へ書き戻さない。名無しさん第1弾 CMP-261222-2300 AC22）。
        ChatMessageEntity message = findMessageForUpdateOrThrow(messageId);
        boolean unsentSchedule = message.isUnsentSchedule();

        message.editBody(request.getBody());
        ChatMessageEntity saved = messageRepository.save(message);

        // 編集したのが最新メッセージなら、部屋一覧のプレビューも新しい本文に追従させる。
        refreshPreviewAfterEdit(message);

        log.info("メッセージ編集完了: messageId={}", messageId);
        // WebSocket の配信はコミットの後に ChatMessageFacade が行う（名無しさん第1弾 CMP-261222-2300 AC17）。
        return new EditResult(enrichMessage(saved), unsentSchedule);
    }

    /**
     * 編集の結果（名無しさん第1弾 CMP-261222-2300 AC22）。
     *
     * @param message        編集後のメッセージ
     * @param unsentSchedule 行ロックを取った時点で送信前の予約だったか（真なら更新通知を配らない。確定のときに
     *                       予約配信バッチが編集後の本文を一度だけ配る）
     */
    public record EditResult(MessageResponse message, boolean unsentSchedule) {
    }

    /**
     * メッセージを削除する（論理削除）。
     *
     * @param messageId メッセージID
     * @param userId    操作ユーザーID
     * @return 行ロックを取った時点で送信前の予約だったか（真なら削除通知を配らない。受け手はその発言を知らない）
     */
    @Transactional
    public boolean deleteMessage(Long messageId, Long userId) {
        // F04.2 §5 の削除権限（投稿者本人 / チャンネル OWNER・ADMIN / スコープ ADMIN / SYSTEM_ADMIN）と
        // 監査ログ（CHAT_MESSAGE_DELETED_BY_ADMIN）は ChatMessageFacade#deleteMessage が担う。
        // 予約送信の確定と同じ行をロックして読み、確定済みかどうかをこのトランザクションの中で決める
        // （確定の後の削除は通知し、送信前の予約の削除は通知しない。名無しさん第1弾 CMP-261222-2300 AC22）。
        ChatMessageEntity message = findMessageForUpdateOrThrow(messageId);
        boolean unsentSchedule = message.isUnsentSchedule();
        ChatChannelEntity channel = findChannelOfMessage(message);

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
                .map(latest -> latest.getId().equals(message.getId()))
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
        // WebSocket の配信（MESSAGE_DELETED）はコミットの後に ChatMessageFacade が行う（N9）。
        return unsentSchedule;
    }

    /**
     * チャンネル内のメッセージを 1 件取得する（名無しさん第1弾 CMP-261222-2300 AC19・AC22）。
     *
     * <p>WebSocket の新規・更新の通知を受けた画面が、閲覧者別の印を得るために取り直す入口。応答の組立ては一覧と同じ。
     * チャンネルの閲覧認可は {@link ChatMessageFacade#getMessage} がトランザクションの外で済ませる。
     * 不在・削除済み・別チャンネル所属・送信前の予約（作成者本人以外）は、すべて同じ不在
     * （{@link ChatErrorCode#MESSAGE_NOT_FOUND}）にする（{@link #sendMessage} の親メッセージの先例と同じ）。</p>
     *
     * @param channelId チャンネルID（パスの値。メッセージの所属と一致しなければ不在）
     * @param messageId メッセージID
     * @param viewerId  閲覧ユーザーID（送信前の予約を見てよいのは作成者本人だけ）
     * @return メッセージレスポンス（送信者は生の ID。表示は {@link ChatMessagePresenter} が仕上げる）
     */
    public MessageResponse getMessage(Long channelId, Long messageId, Long viewerId) {
        ChatMessageEntity message = findMessageOrThrow(messageId);
        if (!message.getChannelId().equals(channelId)) {
            throw new BusinessException(ChatErrorCode.MESSAGE_NOT_FOUND);
        }
        if (message.isUnsentSchedule() && (viewerId == null || !viewerId.equals(message.getSenderId()))) {
            throw new BusinessException(ChatErrorCode.MESSAGE_NOT_FOUND);
        }
        return enrichMessage(message);
    }

    /**
     * 予約日時が登録時点より後か（＝送信の時点では配信せず、予約配信バッチが確定させるべき予約か）。
     * 送信（{@link #sendMessage}）とその配信（{@link ChatMessageFacade#sendMessage}）が同じ基準で判定するための窓口。
     *
     * @param scheduledAt 予約日時（null なら予約ではない）
     * @param createdAt   登録日時
     */
    static boolean isPendingSchedule(LocalDateTime scheduledAt, LocalDateTime createdAt) {
        return scheduledAt != null && createdAt != null && scheduledAt.isAfter(createdAt);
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
        return enrichMessages(replies);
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

        List<MessageResponse> messages = enrichMessages(replyPage.getContent());

        boolean hasMore = replyPage.hasNext();
        String nextCursor = hasMore ? "page_" + (page + 1) : null;

        MessageResponse rootResponse = enrichMessage(root);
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
        return enrichMessage(saved);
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
        ChatMessageEntity original = findMessageOrThrow(messageId);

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
        return enrichMessage(saved);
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
        return enrichMessages(messages);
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
    @Transactional
    public void applyInviteCardPreview(Long channelId, Long cardMessageId, String preview) {
        boolean stillLatest = messageRepository.findFirstByChannelIdOrderByCreatedAtDescIdDesc(channelId)
                .map(latest -> latest.getId().equals(cardMessageId))
                .orElse(false);
        if (!stillLatest) {
            return;
        }
        ChatChannelEntity channel = channelService.findChannelOrThrow(channelId);
        channel.updateLastMessage(channel.getLastMessageAt(), toPreview(preview));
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

    /** メッセージを行ロック付きで取得する（編集・削除のトランザクション用。予約送信の確定と排他する）。 */
    private ChatMessageEntity findMessageForUpdateOrThrow(Long messageId) {
        return messageRepository.findByIdForUpdate(messageId)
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

    /**
     * メッセージ 1 件の応答を組み立てる（チャット内の情報だけ。送信者・リアクションの userId は生の値のまま）。
     * 送信者名・名無しの判定・閲覧者別の印・招待カードの inviteData は、トランザクションの外で
     * {@link ChatMessagePresenter} が付ける（名無しさん第1弾 CMP-261222-2300。在籍判定が読む他ドメインを
     * このトランザクションに巻き込まない: CLAUDE.md DB 設計の原則 #5）。
     */
    private MessageResponse enrichMessage(ChatMessageEntity message) {
        List<ChatMessageAttachmentEntity> attachments = attachmentRepository.findByMessageId(message.getId());
        List<ChatMessageReactionEntity> reactions = reactionRepository.findByMessageId(message.getId());
        return chatMapper.toMessageResponseWithDetails(
                message,
                chatMapper.toAttachmentResponseList(attachments),
                chatMapper.toReactionResponseList(reactions),
                null);
    }

    /** {@link #enrichMessage} の一覧版（添付・リアクションは messageId の IN 句で各 1 クエリ）。 */
    private List<MessageResponse> enrichMessages(List<ChatMessageEntity> messages) {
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
            responses.add(chatMapper.toMessageResponseWithDetails(
                    message,
                    chatMapper.toAttachmentResponseList(
                            attachmentsByMessage.getOrDefault(message.getId(), List.of())),
                    chatMapper.toReactionResponseList(
                            reactionsByMessage.getOrDefault(message.getId(), List.of())),
                    null));
        }
        return responses;
    }

    private int resolveLimit(Integer limit) {
        if (limit == null || limit <= 0) {
            return DEFAULT_MESSAGE_LIMIT;
        }
        return Math.min(limit, MAX_MESSAGE_LIMIT);
    }
}
