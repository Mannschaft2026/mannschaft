package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.ChannelMemberRole;
import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.ChatErrorCode;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.event.service.EventScopeAccessGuard;
import com.mannschaft.app.tournament.ContactSpaceKind;
import com.mannschaft.app.tournament.ContactSpaceScopeType;
import com.mannschaft.app.tournament.service.TournamentContactSpaceAccessGate;
import com.mannschaft.app.village.service.PostingIdentityService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * チャットドメインの認可判定を一元化するガード。
 *
 * <p>チャンネル・メンバー・メッセージ・添付の各操作について「誰がこの操作をしてよいか」の判定を
 * 本クラスに集約する。判定はすべて<b>対象エンティティを取得したうえで、そのエンティティ由来のスコープ</b>
 * （{@code chat_channels.team_id} / {@code organization_id} / {@code chat_channel_members} の行）に基づく。
 * リクエストが申告したスコープ識別子は判定材料に用いない。</p>
 *
 * <p>本クラスはチャットのリポジトリと、各ドメインの正準の認可判定（{@link AccessControlService}・
 * {@link TournamentContactSpaceAccessGate}・{@link EventScopeAccessGuard}・{@link PostingIdentityService}）
 * のみに依存し、チャットの業務サービスには依存しない。循環依存を作らずに全経路が同一の判定を通ることを
 * 保証するための構成である。</p>
 *
 * <h2>トランザクションの外で呼ぶ（CMP-261105-1507）</h2>
 * <p>本クラスは {@code @Transactional} を持たない。チャンネル ID・メッセージ ID を指定する EP の認可は
 * {@link ChatChannelFacade} / {@link ChatMessageFacade}（いずれも tx なし）が本クラスで済ませてから
 * tx 本体（{@link ChatChannelService} / {@link ChatMemberService} / {@link ChatMessageService}）を呼ぶ。
 * 他ドメイン（membership / role / tournament / event / village）の読み取りをチャットの書き込み
 * トランザクションに巻き込まないためである（CLAUDE.md DB 設計の原則 #5・番人 D-3T）。</p>
 *
 * <p>エンティティを受け取る判定はパッケージ内からだけ呼ぶ（Service API にエンティティを公開しない。
 * 番人 {@code ServiceApiEntityBoundaryArchTest}）。パッケージ外（Controller）からは ID を受け取る
 * {@link #requireChannelPostAccess(Long, Long)} を使う。</p>
 *
 * <h2>存在秘匿（docs/security/01_authorization_baseline.md §3.3.2）</h2>
 * <p>チャンネル ID・メッセージ ID を指定する EP で、<b>そのチャンネルの存在を知り得ない利用者</b>への拒否は、
 * 不在 ID への応答（{@link ChatErrorCode#CHANNEL_NOT_FOUND} / {@link ChatErrorCode#MESSAGE_NOT_FOUND}）と
 * status・{@code error.code}・{@code error.message} まで完全に一致させる。存在を知り得る利用者
 * （{@link #isAwareOfChannel}）への拒否だけを 403 とする。判定は<b>拒否経路でのみ</b>追加クエリを撃ち、
 * 許可経路のクエリ回数は変えない（{@link com.mannschaft.app.common.ScopeConcealingAccessGate} と同じ流儀）。</p>
 *
 * <h2>チームの公開範囲を中身の閲覧上限にする（CMP-261124-0159 PR-D4・F00 §20.5.2 chat 行）</h2>
 * <p>チーム系チャンネル（{@code team_id} を持つチャンネル）は、チャンネルメンバー行があっても、所属チームが非公開チーム
 * （{@code MEMBERS_AND_ABOVE}）で閲覧者がそのチームの正式メンバー以上でなければ見せない（成功経路に共通の門
 * {@link ScopeContentAccessGate} を AND する）。メンバー行を残したまま外されたサポーター等は、チャンネルの存在も知り得ない
 * 利用者として扱い、拒否は不在と同一応答にする（部外者と同一応答・存在オラクルを残さない）。公開側のチームでは挙動を変えない。
 * 閲覧述語 {@link #canViewChannel(ChatChannelEntity, Long)} は STOMP の購読認可とも共有する。</p>
 *
 * <h2>SYSTEM_ADMIN は閲覧・存在秘匿で部外者と同一（CMP-261227-2127・docs/security/03_role_authority_model.md §3.6）</h2>
 * <p>閲覧の述語・存在を知り得るかの判定・親チーム上限は、SYSTEM_ADMIN かどうかを見ない。チャンネルにもスコープにも
 * 属さない SYSTEM_ADMIN には、部外者と同じ応答（不在と同一）を返す。モデレーション削除
 * （{@link #canModerateMessages}）・チャンネル管理（{@link #requireChannelAdminAccess}）・問い合わせ設定
 * （{@link #requireInquiryChannelAdmin}）の SYSTEM_ADMIN の許可は未撤去で、別課題で扱う。</p>
 */
@Service
@RequiredArgsConstructor
public class ChatChannelAccessGuard {

    private final ChatChannelRepository channelRepository;
    private final ChatChannelMemberRepository memberRepository;
    private final AccessControlService accessControlService;
    /** CMP-261124-0159: チームの中身を読む共通の門（親チーム上限）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;
    /**
     * F08.7.1 連絡機能: 大会/ディビジョンチャットの閲覧・投稿認可を委譲する（クロスドメイン・原則1）。
     * tx を持たない存在秘匿つきゲートを真偽値・不在コード指定で使い、他 Service の例外を catch しない
     * （proxy 越しの例外 catch による rollback-only 500 の芽を摘む。CMP-261116-0726）。
     */
    private final TournamentContactSpaceAccessGate tournamentContactSpaceAccessGate;
    /** 裏目付A: {@code EVENT_CHAT} の閲覧・投稿認可を event ドメインのアクセスモデルへ委譲する。 */
    private final EventScopeAccessGuard eventScopeAccessGuard;
    /** 裏目付A: {@code VILLAGE_LOBBY} の閲覧・投稿認可を village ドメインの正準判定へ委譲する。 */
    private final PostingIdentityService postingIdentityService;
    /** 先行リリース（A3-5）: 範囲外のチャンネル種別（村ロビー・イベント・大会）を閉鎖中に塞ぐ。閲覧判定の後に呼ぶ。 */
    private final com.mannschaft.app.common.featuregate.ExtendedScopeTypeGuard scopeTypeGuard;

    // ═════════════════════════════════════════════════════════════════════
    // パッケージ外（Controller）向け: ID を受け取る判定
    // ═════════════════════════════════════════════════════════════════════

    /**
     * チャンネルへの投稿権限を、本文投稿と同一の判定で保証する（添付のアップロード URL 発行など）。
     *
     * @param channelId 対象チャンネル ID
     * @param userId    呼出ユーザー ID
     * @throws BusinessException チャンネルが不在、または存在を知り得ない利用者なら {@link ChatErrorCode#CHANNEL_NOT_FOUND}、
     *                           閲覧はできるが投稿できない利用者なら 403
     */
    public void requireChannelPostAccess(Long channelId, Long userId) {
        ChatChannelEntity channel = channelRepository.findById(channelId)
                .orElseThrow(() -> new BusinessException(ChatErrorCode.CHANNEL_NOT_FOUND));
        checkChannelPostAccess(channel, userId, ChatErrorCode.CHANNEL_NOT_FOUND);
    }

    /**
     * チャンネルを閲覧できるかを例外なしで返す（STOMP の購読認可・送出直前の判定・入力中通知の所属検査用。CMP-261205-1531）。
     *
     * <p>述語は REST の閲覧認可 {@link #checkChannelViewAccess} と同一の {@link #canViewChannel(ChatChannelEntity, Long)}
     * を使う（REST と WS で閲覧可否がずれないようにする。設計書 websocket_external_broker_valkey.md §2.7）。
     * チャンネル不在・論理削除済みは {@code false}（存在を漏らさない）。</p>
     *
     * @param channelId 対象チャンネル ID
     * @param userId    閲覧ユーザー ID（未ログインは null）
     * @return 閲覧できれば {@code true}
     */
    public boolean canViewChannel(long channelId, Long userId) {
        return channelRepository.findById(channelId)
                .filter(channel -> channel.getDeletedAt() == null)
                .map(channel -> canViewChannel(channel, userId))
                .orElse(false);
    }

    /**
     * {@link #canViewChannel(long, Long)} の利用者複数版（既存購読の再認可用。CMP-261124-0159 PR-WS）。
     *
     * <p>メンバーシップ管理種別は、メンバー行の一括取得 1 本と、非公開チームのチャンネルなら公開範囲の判定 1 本と
     * 正式メンバー以上の一括判定（{@link ScopeContentAccessGate#filterAccessibleUserIdsInTeam}）で求める（利用者数に比例しない。
     * 一括判定は単体の上限判定より閲覧不可側に倒れる）。メンバー行で判定しない横断スペース（大会・村ロビー・イベント）は
     * 利用者ごとに判定する（件数はこのノードでその宛先を購読している利用者の数）。</p>
     *
     * @param channelId 対象チャンネル ID
     * @param userIds   利用者 ID（未ログインの null を含みうる）
     * @return 閲覧できる利用者 ID
     */
    public Set<Long> filterStompViewers(long channelId, java.util.Collection<Long> userIds) {
        return filterStompViewers(channelId, userIds, false);
    }

    /** 未読queue用。実購読者のうち参加行が現在もある人だけを、本文と同じACLへ通す。 */
    public Set<Long> filterUnreadQueueViewers(long channelId, java.util.Collection<Long> userIds) {
        return filterStompViewers(channelId, userIds, true);
    }

    private Set<Long> filterStompViewers(long channelId, java.util.Collection<Long> userIds, boolean requireRow) {
        Set<Long> distinct = new java.util.HashSet<>(userIds);
        if (distinct.isEmpty()) return Set.of();
        ChatChannelEntity channel = channelRepository.findById(channelId)
                .filter(c -> c.getDeletedAt() == null).orElse(null);
        if (channel == null) return Set.of();
        boolean membershipGated = tournamentScopeOf(channel) == null && channel.getChannelType().isMembershipGated();
        if (membershipGated || requireRow) {
            List<Long> ids = distinct.stream().filter(Objects::nonNull).toList();
            if (ids.isEmpty()) return Set.of();
            distinct = memberRepository.findByChannelIdAndUserIdIn(channel.getId(), ids).stream()
                    .map(ChatChannelMemberEntity::getUserId)
                    .collect(java.util.stream.Collectors.toSet());
        }
        if (distinct.isEmpty()) return Set.of();
        if (!membershipGated) {
            Set<Long> permitted = new java.util.HashSet<>();
            for (Long userId : distinct) {
                if (canViewChannel(channel, userId)) permitted.add(userId);
            }
            return permitted;
        }
        if (channel.getTeamId() == null
                || !scopeContentAccessGate.isBeyondTeamContentCap(null, channel.getTeamId(), "TEAM")) {
            return distinct;
        }
        Set<Long> accessible = scopeContentAccessGate.filterAccessibleUserIdsInTeam(channel.getTeamId(), distinct);
        return distinct.stream().filter(accessible::contains).collect(java.util.stream.Collectors.toSet());
    }

    /**
     * チャンネルの帰属スコープ（STOMP の失効キー用。CMP-261124-0159 PR-WS）。不在・論理削除済みは空。
     *
     * @param channelId 対象チャンネル ID
     * @return 帰属スコープ
     */
    public java.util.Optional<ChannelScope> findChannelScope(long channelId) {
        return channelRepository.findById(channelId)
                .filter(channel -> channel.getDeletedAt() == null)
                .map(channel -> new ChannelScope(channel.getTeamId(), channel.getOrganizationId()));
    }

    /**
     * チャンネルの帰属スコープ。
     *
     * @param teamId         帰属チーム（無ければ null）
     * @param organizationId 帰属組織（無ければ null）
     */
    public record ChannelScope(Long teamId, Long organizationId) {
    }

    // ═════════════════════════════════════════════════════════════════════
    // 閲覧・投稿（種別ごとの正準判定へ委譲）
    // ═════════════════════════════════════════════════════════════════════

    /**
     * 閉鎖中、範囲外種別のチャンネルが閲覧できる人にだけ、STOMP 購読を拒否すべきか（陣 A3-5）。
     * 閲覧できない人・不在は {@code false}（従来の購読拒否に任せ、実在を漏らさない）。
     *
     * @param channelId 対象チャンネル ID
     * @param userId    購読者
     * @return 閲覧できるが閉鎖中で拒否すべきなら {@code true}
     */
    public boolean isClosedForViewer(long channelId, Long userId) {
        return channelRepository.findById(channelId)
                .filter(channel -> channel.getDeletedAt() == null)
                .filter(channel -> com.mannschaft.app.common.featuregate.ExtendedScopeTypeGuard.isOutOfScopeType(channel.getChannelType())
                        && scopeTypeGuard.shouldExcludeOutOfScope())
                .map(channel -> canViewChannel(channel, userId))
                .orElse(false);
    }

    /**
     * メッセージ ID 指定の書き込み（編集・削除）で、閉鎖中の範囲外チャンネルなら 403 を投げる（陣 A3-5）。
     * 見える人に加えて<b>送信者本人</b>も対象にする（チャンネルを抜けて見えなくなっても、自分のメッセージは書き換えられるため）。
     * 本人でも見える人でもない場合は従来の応答に任せる。
     */
    void requireScopeOpenForMessageActor(ChatChannelEntity channel, ChatMessageEntity message, Long userId) {
        if (!com.mannschaft.app.common.featuregate.ExtendedScopeTypeGuard.isOutOfScopeType(channel.getChannelType())
                || !scopeTypeGuard.shouldExcludeOutOfScope()) {
            return;
        }
        boolean sender = userId != null && userId.equals(message.getSenderId());
        if (sender || canViewChannel(channel, userId)) {
            scopeTypeGuard.requireInScope(channel.getChannelType());
        }
    }

    /**
     * 取得済みチャンネルに対する閲覧認可（存在秘匿つき）。
     *
     * <p>種別ごとの意味論（{@link ChannelType#isMembershipGated()} を単一の出所とする）:</p>
     * <ul>
     *   <li><b>{@code TOURNAMENT_CHAT} / {@code TOURNAMENT_DIVISION_CHAT}</b> —
     *       {@link TournamentContactSpaceAccessGate#canView}（requireView と同一の述語）に委譲（F08.7.1 §4.1）。</li>
     *   <li><b>メンバーシップ管理種別</b> — {@code chat_channel_members} にメンバー行が存在することを要求する
     *       （{@code TEAM_PUBLIC} も対象。「公開」は自分で参加できる、の意で、未参加のまま本文を読めることは意味しない）。</li>
     *   <li><b>{@code VILLAGE_LOBBY} / {@code EVENT_CHAT}</b> — village / event ドメイン側のアクセスモデルで認可する。</li>
     * </ul>
     *
     * <p><b>正準の根拠</b>: {@code ChatMessageVisibilityResolver} の危険注記が
     * 「本 Resolver の canView をチャット本文可視の単独ゲートに使用してはならない。本文読取・WS 購読の認可は
     * {@code ChatChannelMemberRepository} 直参照を正とする」と明記しており、本実装はこれに従う。</p>
     *
     * @param channel      対象チャンネル（生存確認済み）
     * @param userId       閲覧ユーザー ID
     * @param notFoundCode 当該 EP の不在コード（チャンネル ID 指定なら CHANNEL_NOT_FOUND、
     *                     メッセージ ID 指定なら MESSAGE_NOT_FOUND）。存在を知り得ない利用者への拒否はこれと同一にする
     */
    void checkChannelViewAccess(ChatChannelEntity channel, Long userId, ErrorCode notFoundCode) {
        if (canViewChannel(channel, userId)) {
            // 閲覧できる人にだけ閉鎖の 403 を返す（範囲外チャンネルの実在を、見えない人に漏らさない）
            scopeTypeGuard.requireInScope(channel.getChannelType());
            return;
        }
        throw viewDenied(channel, userId, notFoundCode);
    }

    /**
     * 閲覧認可の述語本体（REST の {@link #checkChannelViewAccess} と STOMP の {@link #canViewChannel(long, Long)} が共有する）。
     *
     * <ul>
     *   <li>大会連絡チャット — {@link TournamentContactSpaceAccessGate#canView}（requireView と同一の述語）。</li>
     *   <li>メンバーシップ管理種別 — {@code chat_channel_members} 行あり。</li>
     *   <li>{@code VILLAGE_LOBBY} — 村の現役メンバー（{@link PostingIdentityService#isUserVillageMember}）。</li>
     *   <li>{@code EVENT_CHAT} — イベントスコープのメンバー（{@link EventScopeAccessGuard#isEventScopeMember}）。</li>
     *   <li>未知種別 — fail-closed で {@code false}。</li>
     * </ul>
     */
    boolean canViewChannel(ChatChannelEntity channel, Long userId) {
        ContactSpaceScopeType scope = tournamentScopeOf(channel);
        if (scope != null) {
            return tournamentContactSpaceAccessGate.canView(
                    scope, channel.getSourceId(), ContactSpaceKind.CHAT, userId);
        }
        ChannelType type = channel.getChannelType();
        if (type.isMembershipGated()) {
            return userId != null && memberRepository.existsByChannelIdAndUserId(channel.getId(), userId)
                    && !isBeyondTeamContentCap(channel, userId);
        }
        boolean allowed = switch (type) {
            case VILLAGE_LOBBY -> channel.getVillageId() != null
                    && userId != null
                    && postingIdentityService.isUserVillageMember(channel.getVillageId(), userId);
            case EVENT_CHAT -> eventScopeAccessGuard.isEventScopeMember(userId, channel.getSourceId());
            // TOURNAMENT_* は前段で委譲済みのため未到達。未知種別は fail-closed で拒否する。
            default -> false;
        };
        // CMP-261124-0159: チームに帰属する横断スペース（チームイベントのチャット等。team_id を持つ）にも、種別ごとの既存の
        // 認可に親チーム上限を AND する（一覧・詳細・メッセージ・STOMP 購読で判定を揃える）
        return allowed && !isBeyondTeamContentCap(channel, userId);
    }

    /**
     * 閲覧拒否が確定した後の例外を作る（拒否経路でのみ呼ぶ）。メンバーシップ管理種別だけは、存在を知り得る利用者に
     * 403 {@link ChatErrorCode#CHANNEL_ACCESS_DENIED} を返す。大会・村ロビー・イベントの非該当者はチャンネルの存在を
     * 知り得ないため、すべて当該 EP の不在コード（存在秘匿）。
     */
    private BusinessException viewDenied(ChatChannelEntity channel, Long userId, ErrorCode notFoundCode) {
        if (tournamentScopeOf(channel) == null && channel.getChannelType().isMembershipGated()) {
            return concealOrForbid(channel, userId, notFoundCode, ChatErrorCode.CHANNEL_ACCESS_DENIED);
        }
        return new BusinessException(notFoundCode);
    }

    /**
     * メッセージ ID 指定系の閲覧認可。拒否はすべて不在メッセージ（{@link ChatErrorCode#MESSAGE_NOT_FOUND}）
     * と同一応答にする（子リソースの不在コード。親チャンネルのコードを返すと実在が漏れる）。
     */
    void checkMessageViewAccess(ChatMessageEntity message, Long userId) {
        checkChannelViewAccess(channelOfMessage(message), userId, ChatErrorCode.MESSAGE_NOT_FOUND);
    }

    /**
     * 投稿・モデレーション認可（存在秘匿つき）。閲覧もできない利用者への拒否は {@code notFoundCode} と同一にし、
     * 閲覧はできるが投稿できない利用者（大会チャットの一般参加者等）への拒否だけを 403 にする。
     */
    void checkChannelPostAccess(ChatChannelEntity channel, Long userId, ErrorCode notFoundCode) {
        ContactSpaceScopeType scope = tournamentScopeOf(channel);
        if (scope != null) {
            // 投稿者なら許可。拒否時は閲覧可なら 403 TOUR_031、閲覧不可・不在なら当該 EP の不在コード。
            tournamentContactSpaceAccessGate.requirePost(
                    scope, channel.getSourceId(), ContactSpaceKind.CHAT, userId, notFoundCode);
            scopeTypeGuard.requireInScope(channel.getChannelType());
            return;
        }
        // 大会以外は閲覧できれば投稿もできる（種別ごとの投稿権の区別は大会連絡チャットのみ）。
        checkChannelViewAccess(channel, userId, notFoundCode);
    }

    /**
     * メッセージが属するチャンネルを取得する。チャンネルが不在（論理削除済み）なら、メッセージも不在として扱う。
     */
    ChatChannelEntity channelOfMessage(ChatMessageEntity message) {
        return channelRepository.findById(message.getChannelId())
                .orElseThrow(() -> new BusinessException(ChatErrorCode.MESSAGE_NOT_FOUND));
    }

    /** チャンネルが大会連絡チャットなら対応する連絡スペーススコープを返す。そうでなければ null。 */
    private static ContactSpaceScopeType tournamentScopeOf(ChatChannelEntity channel) {
        return switch (channel.getChannelType()) {
            case TOURNAMENT_CHAT -> ContactSpaceScopeType.TOURNAMENT;
            case TOURNAMENT_DIVISION_CHAT -> ContactSpaceScopeType.TOURNAMENT_DIVISION;
            default -> null;
        };
    }

    // ═════════════════════════════════════════════════════════════════════
    // メンバーシップ・存在秘匿
    // ═════════════════════════════════════════════════════════════════════

    /**
     * メンバーシップ管理種別（{@link ChannelType#isMembershipGated()}）のチャンネルについて、
     * 呼出ユーザーが当該チャンネルの現役メンバーであることを保証する。
     *
     * <p>村ロビー・イベント・大会チャットは {@code chat_channel_members} 行を持たない横断スペースであり、
     * それぞれのドメイン側の正準判定で認可される。本メソッドはその区別を
     * {@link ChannelType#isMembershipGated()} に委ねる。</p>
     *
     * @throws BusinessException 存在を知り得ない利用者なら {@link ChatErrorCode#CHANNEL_NOT_FOUND}（不在と同一）、
     *                           知り得るが未参加なら {@link ChatErrorCode#CHANNEL_ACCESS_DENIED}
     */
    void requireChannelMembership(ChatChannelEntity channel, Long userId) {
        // 大会連絡チャット（TOURNAMENT_CHAT / TOURNAMENT_DIVISION_CHAT）は membership 行を持たず、連絡スペースの閲覧ゲートで
        // 認可する。ここで素通しすると非公開スペースのチャンネル名が任意の認証ユーザーに返る（CMP-261116-0726 AC-10）。
        // 閲覧権なしはチャンネル ID 指定系の不在（CHANNEL_NOT_FOUND）と完全一致にする。
        if (tournamentScopeOf(channel) != null) {
            checkChannelViewAccess(channel, userId, ChatErrorCode.CHANNEL_NOT_FOUND);
            return;
        }
        // CMP-261124-0159: メンバー行で判定しない横断スペース（チームイベントのチャット等）でも、非公開チームに帰属する
        // チャンネルの詳細（名前・出所）は親チーム上限を越える閲覧者（部外者・在籍サポーター等）に不在と同一応答で返す
        if (isBeyondTeamContentCap(channel, userId)) {
            throw new BusinessException(ChatErrorCode.CHANNEL_NOT_FOUND);
        }
        if (!channel.getChannelType().isMembershipGated()) {
            // 村ロビー・イベントチャットも、詳細取得では別ドメインの正準閲覧判定を必須にする。
            // 非所属者へチャンネル名・出所を返すと、ID指定だけで横断スペースの存在が漏れるため、
            // 不在と同じ CHANNEL_NOT_FOUND に畳む（CMP-261119-1925）。
            checkChannelViewAccess(channel, userId, ChatErrorCode.CHANNEL_NOT_FOUND);
            return;
        }
        requireMembershipRowOrConceal(channel, userId, ChatErrorCode.CHANNEL_NOT_FOUND);
        scopeTypeGuard.requireInScope(channel.getChannelType());
    }

    /**
     * 種別を問わず、呼出ユーザーが当該チャンネルの現役メンバー（{@code chat_channel_members} 行あり）で
     * あることを保証する。拒否は存在秘匿つきで作り分ける。
     *
     * @param channel      対象チャンネル（生存確認済み）
     * @param userId       呼出ユーザー ID
     * @param notFoundCode 当該 EP の不在コード
     * @throws BusinessException 存在を知り得ない利用者なら {@code notFoundCode}、
     *                           知り得るが未参加なら {@link ChatErrorCode#CHANNEL_ACCESS_DENIED}
     */
    void requireMembershipRowOrConceal(ChatChannelEntity channel, Long userId, ErrorCode notFoundCode) {
        // CMP-261124-0159: メンバー行があっても、チーム系チャンネルで親チーム上限を越える閲覧者は通さない（成功経路に門を AND）
        if (userId != null && hasEffectiveMemberRow(channel, userId)) {
            return;
        }
        throw concealOrForbid(channel, userId, notFoundCode, ChatErrorCode.CHANNEL_ACCESS_DENIED);
    }

    /**
     * メンバー行で判定しない種別の、自発的な退出（自分の行の削除）の可否を保証する（CMP-261230-0000）。
     * 閲覧できなくなった後でも行があれば通す（不正な行・離脱後の残留行を本人が消せる）。行が無ければ不在と同一。
     */
    void requireOwnRowForLeave(ChatChannelEntity channel, Long userId) {
        if (userId == null || !memberRepository.existsByChannelIdAndUserId(channel.getId(), userId)) {
            throw new BusinessException(ChatErrorCode.CHANNEL_NOT_FOUND);
        }
    }

    /**
     * メンバー行を根拠にしてよいか（行があり、かつ閲覧できる前提を満たすか。CMP-261230-0000）。
     * メンバー行で判定しない種別（{@link ChannelType#isMembershipGated()} が false）は行だけでは根拠にせず、
     * 閲覧述語 {@link #canViewChannel(ChatChannelEntity, Long)} を AND する。
     */
    private boolean hasEffectiveMemberRow(ChatChannelEntity channel, Long userId) {
        if (!memberRepository.existsByChannelIdAndUserId(channel.getId(), userId)) {
            return false;
        }
        return channel.getChannelType().isMembershipGated()
                ? !isBeyondTeamContentCap(channel, userId)
                : canViewChannel(channel, userId);
    }

    /**
     * 個人設定・既読は、呼出ユーザー自身のメンバー行がある場合だけ更新できる。
     * メンバー行で判定しない種別は行を根拠にせず、閲覧できない人には行が無い人と同一の応答にする
     * （CMP-261230-0000。応答の未読件数から会話の動きが分かるため）。削除済みチャンネルは呼び出し元が扱う。
     */
    void requireOwnMemberForWrite(Long channelId, Long userId) {
        if (!memberRepository.existsByChannelIdAndUserId(channelId, userId)
                || channelRepository.findById(channelId)
                        .filter(channel -> channel.getDeletedAt() == null)
                        .filter(channel -> !channel.getChannelType().isMembershipGated())
                        .filter(channel -> !canViewChannel(channel, userId))
                        .isPresent()) {
            throw new BusinessException(ChatErrorCode.MEMBER_NOT_FOUND);
        }
    }

    /**
     * 拒否が確定した後に、越境（存在を知り得ない）か権限不足（存在を知り得る）かを作り分けた例外を返す。
     *
     * <p>拒否経路でのみ呼ぶこと（{@link #isAwareOfChannel} は追加クエリを撃つ）。</p>
     *
     * @param notFoundCode  不在時に投げるコードそのもの（専用コードを新設しない）
     * @param forbiddenCode 存在を知り得る利用者に返す 403 コード
     * @return 投げるべき例外
     */
    BusinessException concealOrForbid(ChatChannelEntity channel, Long userId,
                                      ErrorCode notFoundCode, ErrorCode forbiddenCode) {
        if (isAwareOfChannel(channel, userId)) {
            return new BusinessException(forbiddenCode);
        }
        return new BusinessException(notFoundCode);
    }

    /**
     * 呼出ユーザーがチャンネルの<b>存在を知り得る</b>かを判定する（F04.2 §5「チャンネルメンバーシップの可視性」）。
     *
     * <ul>
     *   <li>当該チャンネルのメンバー（{@code chat_channel_members} 行あり。メンバー行で判定しない種別は閲覧できる場合に限る）</li>
     *   <li>スコープチャンネルのスコープ（チーム/組織）の ADMIN / DEPUTY_ADMIN（スコープ内の全チャンネルを管理する）</li>
     *   <li>公開スコープチャンネル（{@code TEAM_PUBLIC} / {@code ORG_PUBLIC} かつ非 private）のスコープ所属者
     *       （参加を促す UI のため非メンバーにも存在が見える）</li>
     * </ul>
     * <p>上記以外（他人の DM・グループ DM、非公開チャンネルの非メンバー、他スコープの利用者、
     * 村ロビー・イベント・大会チャットの非該当者）は存在を知り得ない。SYSTEM_ADMIN であることは判定材料にせず、
     * 上の条件を満たさない SYSTEM_ADMIN は部外者と同じく存在を知り得ない（docs/security/03 §3.6・CMP-261227-2127）。</p>
     */
    boolean isAwareOfChannel(ChatChannelEntity channel, Long userId) {
        if (userId == null) {
            return false;
        }
        // CMP-261124-0159: 親チーム上限を越える閲覧者はメンバー行があっても存在を知り得ない（部外者と同一応答にする）
        if (hasEffectiveMemberRow(channel, userId)) {
            return true;
        }
        if (!channel.getChannelType().isScopeChannel()) {
            return false;
        }
        if (isScopeAdmin(channel, userId)) {
            return true;
        }
        boolean publicChannel = channel.getChannelType().isSelfJoinableScopeChannel()
                && !Boolean.TRUE.equals(channel.getIsPrivate());
        return publicChannel && canReadScopeContent(channel, userId);
    }

    /**
     * チャンネルのスコープ（チーム優先・無ければ組織）の中身を読める所属者かを判定する（CMP-261124-0159）。
     * 公開チャンネルの存在の可視性と、自己参加の資格の両方で使う。組織・公開側のチームでは従来の所属判定と同じ。
     * 非公開チームでは正式メンバー以上だけが真で、SYSTEM_ADMIN も免除しない（CMP-261227-2127）。
     */
    private boolean canReadScopeContent(ChatChannelEntity channel, Long userId) {
        if (channel.getTeamId() != null) {
            return scopeContentAccessGate.canAccessScopeContentWithoutExemption(userId, channel.getTeamId(), "TEAM");
        }
        if (channel.getOrganizationId() != null) {
            return scopeContentAccessGate.canAccessScopeContentWithoutExemption(
                    userId, channel.getOrganizationId(), "ORGANIZATION");
        }
        return false;
    }

    /**
     * チーム系チャンネル（{@code team_id} を持つ）で、閲覧者が親チーム上限を越えるか（CMP-261124-0159）。
     * 種別を問わず課し、SYSTEM_ADMIN も免除しない（CMP-261227-2127）。公開側のチーム・チームを持たないチャンネルでは
     * false（挙動不変）。
     */
    private boolean isBeyondTeamContentCap(ChatChannelEntity channel, Long userId) {
        return channel.getTeamId() != null
                && scopeContentAccessGate.isBeyondTeamContentCap(userId, channel.getTeamId(), "TEAM");
    }

    /**
     * 自分の参加チャンネル群から、親チーム上限を越えるチーム系チャンネルを除く（一括版。CMP-261124-0159・AC-0159-21 (a)）。
     *
     * <p>チーム ID を集めて {@link ScopeContentAccessGate#findTeamIdsBeyondContentCapWithoutExemption} で 1 回だけ判定する
     * （チャンネル数・チーム数に比例しない）。公開側のチーム・チームを持たないチャンネルは除かない（挙動不変）。</p>
     */
    List<ChatChannelEntity> filterContentReadable(List<ChatChannelEntity> channels, Long userId) {
        Set<Long> beyond = scopeContentAccessGate.findTeamIdsBeyondContentCapWithoutExemption(userId,
                channels.stream().map(ChatChannelEntity::getTeamId).filter(Objects::nonNull).distinct().toList());
        if (beyond.isEmpty()) {
            return channels;
        }
        return channels.stream()
                .filter(channel -> channel.getTeamId() == null || !beyond.contains(channel.getTeamId()))
                .toList();
    }

    /**
     * 指定チャンネル ID 群のうち、親チーム上限で除くべきチーム系チャンネルの ID（ID 版。ダッシュボードの
     * チャットハブ・未読件数バッジ等、パッケージ外の一覧・集計用。CMP-261124-0159・AC-0159-23）。
     *
     * <p>チャンネルの取得 1 本と {@link ScopeContentAccessGate#findTeamIdsBeyondContentCapWithoutExemption} の判定だけを撃つ
     * （件数・チーム数に比例しない）。除くものだけを返すため、公開側のチーム・チームを持たないチャンネルの扱いは
     * 呼び出し側で本戦役前と変わらない。</p>
     */
    public Set<Long> findChannelIdsBeyondTeamContentCap(Long userId, java.util.Collection<Long> channelIds) {
        if (channelIds == null || channelIds.isEmpty()) {
            return Set.of();
        }
        List<ChatChannelEntity> channels = channelRepository.findAllById(channelIds);
        Set<Long> beyondTeams = scopeContentAccessGate.findTeamIdsBeyondContentCapWithoutExemption(userId,
                channels.stream().map(ChatChannelEntity::getTeamId).filter(Objects::nonNull).distinct().toList());
        if (beyondTeams.isEmpty()) {
            return Set.of();
        }
        Set<Long> excluded = new java.util.LinkedHashSet<>();
        for (ChatChannelEntity channel : channels) {
            if (channel.getTeamId() != null && beyondTeams.contains(channel.getTeamId())) {
                excluded.add(channel.getId());
            }
        }
        return excluded;
    }

    /**
     * 指定チャンネル ID 群のうち、メンバー行で判定しない種別で閲覧者が閲覧できないものの ID（一覧・ハブ・件数バッジ・
     * ダッシュボード要約用。CMP-261230-0000）。結果は {@link #canViewChannel(ChatChannelEntity, Long)} の否定と一致する。
     * メンバーシップ管理種別は返さない。
     *
     * <p>イベントチャットは件数に比例しない一括判定（{@link EventScopeAccessGuard#filterEventScopeMemberEventIds}）、
     * 村ロビー・大会チャットは村・大会（部門）ごとに 1 回の単体判定を使う。親チーム上限は免除なしの一括判定を AND する。
     * 他ドメインを読むため、トランザクションの外から呼ぶこと（番人 D-3T）。</p>
     *
     * @param userId     閲覧者
     * @param channelIds 対象チャンネル ID 群
     * @return 閲覧できないチャンネルの ID
     */
    public Set<Long> findUnviewableNonGatedChannelIds(Long userId, java.util.Collection<Long> channelIds) {
        if (channelIds == null || channelIds.isEmpty()) {
            return Set.of();
        }
        List<ChatChannelEntity> targets = channelRepository.findAllById(channelIds).stream()
                .filter(channel -> !channel.getChannelType().isMembershipGated())
                .toList();
        if (targets.isEmpty()) {
            return Set.of();
        }
        Set<Long> memberEventIds = eventScopeAccessGuard.filterEventScopeMemberEventIds(userId, targets.stream()
                .filter(channel -> channel.getChannelType() == ChannelType.EVENT_CHAT)
                .map(ChatChannelEntity::getSourceId).filter(Objects::nonNull).distinct().toList());
        Set<Long> beyondTeams = scopeContentAccessGate.findTeamIdsBeyondContentCapWithoutExemption(userId,
                targets.stream().filter(channel -> tournamentScopeOf(channel) == null)
                        .map(ChatChannelEntity::getTeamId).filter(Objects::nonNull).distinct().toList());
        java.util.Map<java.util.UUID, Boolean> villageViewable = new java.util.HashMap<>();
        java.util.Map<TournamentSpace, Boolean> tournamentViewable = new java.util.HashMap<>();
        Set<Long> unviewable = new java.util.LinkedHashSet<>();
        for (ChatChannelEntity channel : targets) {
            ContactSpaceScopeType scope = tournamentScopeOf(channel);
            boolean viewable;
            if (scope != null) {
                viewable = tournamentViewable.computeIfAbsent(new TournamentSpace(scope, channel.getSourceId()),
                        space -> tournamentContactSpaceAccessGate.canView(
                                space.scopeType(), space.scopeId(), ContactSpaceKind.CHAT, userId));
            } else {
                boolean allowed = switch (channel.getChannelType()) {
                    case VILLAGE_LOBBY -> channel.getVillageId() != null && userId != null
                            && villageViewable.computeIfAbsent(channel.getVillageId(),
                                    villageId -> postingIdentityService.isUserVillageMember(villageId, userId));
                    case EVENT_CHAT -> channel.getSourceId() != null && memberEventIds.contains(channel.getSourceId());
                    default -> false;
                };
                viewable = allowed
                        && (channel.getTeamId() == null || !beyondTeams.contains(channel.getTeamId()));
            }
            if (!viewable) {
                unviewable.add(channel.getId());
            }
        }
        return unviewable;
    }

    /** 大会連絡チャットの判定単位（一括判定のメモ化キー）。 */
    private record TournamentSpace(ContactSpaceScopeType scopeType, Long scopeId) {
    }

    /**
     * 自己参加（{@code POST /channels/{id}/join}）の可否を、存在秘匿つきで保証する。
     *
     * <p>メンバーシップでアクセスを判定する種別のうち、自己参加を許すのは公開スコープチャンネル
     * （{@code TEAM_PUBLIC} / {@code ORG_PUBLIC} かつ非 private）だけであり、さらにそのスコープ（チーム/組織）の
     * 所属者であることを要求する。村ロビー・イベント・大会チャットは {@code chat_channel_members} で判定しない
     * 種別で、閲覧できる人だけが参加できる（閲覧できない人には不在と同一。CMP-261230-0000）。</p>
     *
     * <p>ここでの所属判定はロックを取らない事前判定である。離脱処理との競合を直列化する行ロックつきの
     * 再確認は tx 本体（{@link ChatMemberService#joinChannel}）が行う。</p>
     *
     * @throws BusinessException 存在を知り得ない利用者なら {@link ChatErrorCode#CHANNEL_NOT_FOUND}（不在と同一）、
     *                           知り得るが招待制なら {@link ChatErrorCode#CHANNEL_ACCESS_DENIED}、
     *                           知り得るがスコープ非所属なら {@link CommonErrorCode#COMMON_002}
     */
    void requireSelfJoinable(ChatChannelEntity channel, Long userId) {
        ChannelType channelType = channel.getChannelType();
        if (!channelType.isMembershipGated()) {
            if (!canViewChannel(channel, userId)) {
                throw new BusinessException(ChatErrorCode.CHANNEL_NOT_FOUND);
            }
            return;
        }
        // DM / GROUP_DM / 非公開チャンネルは招待制。自己参加は認めない。
        if (!channelType.isSelfJoinableScopeChannel() || Boolean.TRUE.equals(channel.getIsPrivate())) {
            throw concealOrForbid(channel, userId, ChatErrorCode.CHANNEL_NOT_FOUND, ChatErrorCode.CHANNEL_ACCESS_DENIED);
        }
        // 公開種別なのにスコープが無いチャンネルは所属を検証できない。安全側に倒して拒否する。
        if (channel.getTeamId() == null && channel.getOrganizationId() == null) {
            throw concealOrForbid(channel, userId, ChatErrorCode.CHANNEL_NOT_FOUND, ChatErrorCode.CHANNEL_ACCESS_DENIED);
        }
        // 公開チャンネルは「スコープ内に対する公開」。当該チーム/組織の中身を読める所属者であることを要求する
        // （CMP-261124-0159: 非公開チームでは正式メンバー以上。上限を越える者は存在を知り得ないため不在と同一応答）。
        // SYSTEM_ADMIN も免除しない（CMP-261124-0159 PR-SA・CMP-261227-2127）
        if (userId == null || !canReadScopeContent(channel, userId)) {
            throw concealOrForbid(channel, userId, ChatErrorCode.CHANNEL_NOT_FOUND, CommonErrorCode.COMMON_002);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 管理操作
    // ═════════════════════════════════════════════════════════════════════

    /**
     * チャンネル内の管理操作（メンバー追加・除外・ロール変更・アイコン変更）について、
     * 呼出ユーザーが当該チャンネルの OWNER または ADMIN であることを保証する。
     *
     * @param deniedCode 存在を知り得る利用者への拒否コード（経路ごとの API 契約に合わせる）
     * @throws BusinessException 存在を知り得ない利用者なら {@link ChatErrorCode#CHANNEL_NOT_FOUND}（不在と同一）、
     *                           知り得るが権限が不足する場合は {@code deniedCode}
     */
    void requireChannelManagerRole(ChatChannelEntity channel, Long operatorUserId, ChatErrorCode deniedCode) {
        // CMP-261230-0000: メンバー行で判定しない種別は、閲覧できない人の行（OWNER を含む）を根拠にしない
        if (!channel.getChannelType().isMembershipGated() && !canViewChannel(channel, operatorUserId)) {
            throw new BusinessException(ChatErrorCode.CHANNEL_NOT_FOUND);
        }
        ChatChannelMemberEntity operator = memberRepository
                .findByChannelIdAndUserId(channel.getId(), operatorUserId)
                .orElseThrow(() -> concealOrForbid(channel, operatorUserId,
                        ChatErrorCode.CHANNEL_NOT_FOUND, deniedCode));
        ChannelMemberRole role = operator.getRole();
        if (role != ChannelMemberRole.OWNER && role != ChannelMemberRole.ADMIN) {
            throw new BusinessException(deniedCode);
        }
    }

    /**
     * チャンネル管理操作（更新・削除・アーカイブ・グループ変換）の認可を保証する。
     * チーム/組織チャンネルは当該スコープの ADMIN 以上、DM / GROUP_DM はチャンネル OWNER のみを許可する。
     * スコープを持たない村ロビー・大会チャットは、閲覧できる OWNER のみ（閲覧できない人には不在と同一）。
     */
    void requireChannelAdminAccess(ChatChannelEntity channel, Long userId) {
        if (accessControlService.isSystemAdmin(userId)) {
            return;
        }
        if (channel.getTeamId() != null || channel.getOrganizationId() != null) {
            if (hasScopeChatManagementAccess(channel, userId)) {
                return;
            }
            // 越境は不在と同一（CHANNEL_NOT_FOUND）、存在を知り得る利用者の権限不足は従来どおり COMMON_002。
            throw concealOrForbid(channel, userId, ChatErrorCode.CHANNEL_NOT_FOUND, CommonErrorCode.COMMON_002);
        }
        // CMP-261230-0000: メンバー行で判定しない種別は、閲覧できない人の行（OWNER を含む）を根拠にしない
        if (!channel.getChannelType().isMembershipGated() && !canViewChannel(channel, userId)) {
            throw new BusinessException(ChatErrorCode.CHANNEL_NOT_FOUND);
        }
        ChatChannelMemberEntity member = memberRepository.findByChannelIdAndUserId(channel.getId(), userId)
                .orElseThrow(() -> new BusinessException(ChatErrorCode.CHANNEL_NOT_FOUND));
        if (member.getRole() != ChannelMemberRole.OWNER) {
            throw new BusinessException(ChatErrorCode.CHANNEL_ACCESS_DENIED);
        }
    }

    /**
     * F10.7: 問い合わせチャンネル設定の per-scope 認可を保証する。
     *
     * <p>コントローラーの {@code @PreAuthorize("hasRole('ADMIN')")} は per-scope 判定にならないため、
     * 当該チャンネルが属するチームの ADMIN / DEPUTY_ADMIN、または SYSTEM_ADMIN を要求する。
     * 存在を知り得ない利用者（他チーム・他人の DM 等）への拒否は不在と同一応答にする。</p>
     *
     * @throws BusinessException 存在を知り得ない利用者なら {@link ChatErrorCode#CHANNEL_NOT_FOUND}、
     *                           知り得るが権限が不足する場合は {@link CommonErrorCode#COMMON_002}
     */
    void requireInquiryChannelAdmin(ChatChannelEntity channel, Long userId) {
        if (accessControlService.isSystemAdmin(userId)) {
            return;
        }
        if (channel.getTeamId() != null
                && accessControlService.hasAdminOrPermissionInScope(userId, channel.getTeamId(), "TEAM", "MANAGE_CHAT")) {
            return;
        }
        throw concealOrForbid(channel, userId, ChatErrorCode.CHANNEL_NOT_FOUND, CommonErrorCode.COMMON_002);
    }

    /** チャンネルのスコープの ADMIN / DEPUTY_ADMIN か（存在を知り得るか）を判定する。 */
    boolean isScopeAdmin(ChatChannelEntity channel, Long userId) {
        if (channel.getTeamId() != null) {
            return accessControlService.isAdminOrAbove(userId, channel.getTeamId(), "TEAM");
        }
        if (channel.getOrganizationId() != null) {
            return accessControlService.isAdminOrAbove(userId, channel.getOrganizationId(), "ORGANIZATION");
        }
        return false;
    }

    /** チャンネル管理操作を許可できる ADMIN または MANAGE_CHAT 保持 DEPUTY_ADMIN かを判定する。 */
    private boolean hasScopeChatManagementAccess(ChatChannelEntity channel, Long userId) {
        if (channel.getTeamId() != null) {
            return accessControlService.hasAdminOrPermissionInScope(userId, channel.getTeamId(), "TEAM", "MANAGE_CHAT");
        }
        if (channel.getOrganizationId() != null) {
            return accessControlService.hasAdminOrPermissionInScope(userId, channel.getOrganizationId(), "ORGANIZATION", "MANAGE_CHAT");
        }
        return false;
    }

    // ═════════════════════════════════════════════════════════════════════
    // メッセージの編集・削除
    // ═════════════════════════════════════════════════════════════════════

    /**
     * メッセージ削除の認可（F04.2 §5「メッセージ削除権限」・§2 対象ロール）を保証する。
     *
     * <p>許可主体: 投稿者本人 / SYSTEM_ADMIN / チャンネルの OWNER・ADMIN / チャンネルのスコープ（チーム・組織）の ADMIN
     * または MANAGE_CHAT を持つ DEPUTY_ADMIN。</p>
     *
     * <p>DEPUTY_ADMIN は {@code MANAGE_CHAT} の明示付与がある場合だけ許可する。
     * 権限カタログは CMP-261107-2134 の Flyway で登録し、既定付与は行わない。</p>
     *
     * @return 投稿者本人以外による削除（モデレーション削除）なら true
     * @throws BusinessException 存在を知り得ない利用者なら {@link ChatErrorCode#MESSAGE_NOT_FOUND}（不在と同一）、
     *                           知り得るが権限が無い場合は {@link ChatErrorCode#MESSAGE_DELETE_DENIED}
     */
    boolean requireMessageDeletable(ChatChannelEntity channel, ChatMessageEntity message, Long userId) {
        if (userId != null && userId.equals(message.getSenderId())) {
            return false;
        }
        if (userId != null && canModerateMessages(channel, userId)) {
            return true;
        }
        throw concealOrForbid(channel, userId, ChatErrorCode.MESSAGE_NOT_FOUND, ChatErrorCode.MESSAGE_DELETE_DENIED);
    }

    /**
     * 呼出ユーザーが当該チャンネルのメッセージをモデレーション（他人のメッセージの削除）できるかを判定する。
     * 判定材料はチャンネル実体のスコープとメンバー行のみで、リクエストの申告値は使わない。
     */
    boolean canModerateMessages(ChatChannelEntity channel, Long userId) {
        if (userId == null) {
            return false;
        }
        if (accessControlService.isSystemAdmin(userId)) {
            return true;
        }
        var member = memberRepository.findByChannelIdAndUserId(channel.getId(), userId);
        if (member.isPresent()) {
            ChannelMemberRole role = member.get().getRole();
            // CMP-261230-0000: メンバー行で判定しない種別は、行のロールだけを根拠にしない（閲覧できることも要る）
            if ((role == ChannelMemberRole.OWNER || role == ChannelMemberRole.ADMIN)
                    && (channel.getChannelType().isMembershipGated() || canViewChannel(channel, userId))) {
                return true;
            }
        }
        // スコープ ADMIN、または MANAGE_CHAT を明示付与された DEPUTY_ADMIN。
        if (channel.getTeamId() != null) {
            return accessControlService.hasAdminOrPermissionInScope(userId, channel.getTeamId(), "TEAM", "MANAGE_CHAT");
        }
        if (channel.getOrganizationId() != null) {
            return accessControlService.hasAdminOrPermissionInScope(userId, channel.getOrganizationId(), "ORGANIZATION", "MANAGE_CHAT");
        }
        return false;
    }

    /**
     * メッセージの編集について、呼出ユーザーが<b>当該メッセージの送信者本人</b>であることを保証する。
     *
     * <p>判定は引数で渡された channelId 等ではなく、取得済みメッセージエンティティの
     * {@code senderId} に基づく。</p>
     *
     * @throws BusinessException 送信者本人でない場合。チャンネルの存在を知り得ない利用者なら
     *                           {@link ChatErrorCode#MESSAGE_NOT_FOUND}（不在と同一）、知り得るなら
     *                           {@link ChatErrorCode#MESSAGE_EDIT_DENIED}
     */
    void requireMessageOwner(ChatChannelEntity channel, ChatMessageEntity message, Long userId) {
        if (userId == null || !userId.equals(message.getSenderId())) {
            throw concealOrForbid(channel, userId, ChatErrorCode.MESSAGE_NOT_FOUND, ChatErrorCode.MESSAGE_EDIT_DENIED);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 作成（スコープ）
    // ═════════════════════════════════════════════════════════════════════

    /**
     * チャンネル作成時に、作成者が<b>申告されたスコープ（チーム / 組織）の所属者</b>であることを保証する。
     *
     * <p>チーム/組織チャンネルはそのスコープの内部資産であり、スコープ外の利用者が作成できる余地を残さない。
     * 非公開チャンネル（{@code *_PRIVATE} または {@code isPrivate=true}）はスコープの ADMIN 以上に限定する。
     * DM / GROUP_DM はスコープを持たないため本判定の対象外であり、別途 {@link ChatDmReceiveAccessGuard} で
     * 相手側の受信可否を保証する。</p>
     *
     * @throws BusinessException スコープ非所属・権限不足の場合
     */
    public void requireChannelCreationScope(ChannelType channelType, Long teamId, Long organizationId,
                                            boolean isPrivate, Long createdBy) {
        if (!channelType.isScopeChannel()) {
            return;
        }
        boolean adminRequired = isPrivate || !channelType.isSelfJoinableScopeChannel();
        if (teamId != null) {
            if (adminRequired) {
                accessControlService.checkAdminOrHasPermissionInScope(createdBy, teamId, "TEAM", "MANAGE_CHAT");
            } else {
                scopeContentAccessGate.checkMembershipForWrite(createdBy, teamId, "TEAM");
            }
            return;
        }
        if (organizationId != null) {
            if (adminRequired) {
                accessControlService.checkAdminOrHasPermissionInScope(createdBy, organizationId, "ORGANIZATION", "MANAGE_CHAT");
            } else {
                scopeContentAccessGate.checkMembershipForWrite(createdBy, organizationId, "ORGANIZATION");
            }
            return;
        }
        // スコープ種別なのにスコープ識別子が無い場合は所属を検証できない。fail-closed で拒否する。
        throw new BusinessException(ChatErrorCode.CHANNEL_ACCESS_DENIED);
    }
}
