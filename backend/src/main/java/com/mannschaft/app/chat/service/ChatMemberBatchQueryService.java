package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.ChatGroupDmDerivedName;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.common.NameResolverService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * チャンネルメンバーの一括照会サービス（CMP-261103-1225 / #4270 の N+1 解消用・read-only）。
 *
 * <p>ダッシュボード・業務アラートなど chat 以外のドメインが、チャンネルごとに
 * {@link ChatChannelMemberRepository} を呼んでいた箇所（チャンネル数比例の SQL）を、
 * チャンネル群まとめて 1 クエリで引けるようにする。他ドメインから chat の Repository を
 * 直接参照しない（番人 D-5）ため、本 Service を経由させる。戻り値は ID と数値だけで、
 * Entity をシグネチャに出さない（番人 D-1 API 境界）。</p>
 *
 * <p>入力が空なら SQL を発行せず空 Map を返す（{@code IN ()} を発行しない）。</p>
 */
@Service
@RequiredArgsConstructor
public class ChatMemberBatchQueryService {

    private final ChatChannelMemberRepository chatChannelMemberRepository;
    private final NameResolverService nameResolverService;
    /** CMP-261124-0159: 親チーム上限で除くチャンネルの判定（chat の認可ガードへ委譲）。 */
    private final ChatChannelAccessGuard channelAccessGuard;

    /**
     * 指定ユーザーが参加しているチャンネルについて、チャンネル ID → 未読数を返す。
     *
     * <p>参加していないチャンネルはキーを持たない（呼び出し側はキーの有無で参加判定できる）。
     * 単票版 {@code findByChannelIdAndUserId(channelId, userId)} をチャンネルごとに呼ぶのと同じ結果になる。</p>
     *
     * @param userId     ユーザー ID
     * @param channelIds 対象チャンネル ID 群
     * @return チャンネル ID → 未読数（参加チャンネルのみ）
     */
    @com.mannschaft.app.config.ReadFromPrimary
    @Transactional(readOnly = true)
    public Map<Long, Integer> findUnreadCountByChannelForMember(Long userId, Collection<Long> channelIds) {
        Map<Long, Integer> result = new HashMap<>();
        if (userId == null || channelIds == null || channelIds.isEmpty()) {
            return result;
        }
        List<ChatChannelMemberEntity> members = chatChannelMemberRepository.findByUserIdAndChannelIdIn(userId, channelIds);
        Map<Long, Integer> unreadCounts = chatChannelMemberRepository.effectiveUnreadCounts(members);
        for (ChatChannelMemberEntity member : members) {
            result.putIfAbsent(member.getChannelId(), unreadCounts.getOrDefault(member.getId(), 0));
        }
        return result;
    }

    /**
     * チャンネルごとに「指定ユーザー以外で参加日時が最も古いメンバー」のユーザー ID を返す（DM 相手の解決用）。
     *
     * <p>単票版 {@code findByChannelIdOrderByJoinedAtAsc(channelId)} から自分以外の先頭を採るのと同じ規則で、
     * 同時刻参加は ID の小さい方を採る。他メンバーがいないチャンネルはキーを持たない。</p>
     *
     * @param channelIds 対象チャンネル ID 群
     * @param userId     除外するユーザー ID（呼出ユーザー）
     * @return チャンネル ID → 相手ユーザー ID
     */
    @Transactional(readOnly = true)
    public Map<Long, Long> findFirstOtherMemberUserIdByChannel(Collection<Long> channelIds, Long userId) {
        Map<Long, Long> result = new HashMap<>();
        if (channelIds == null || channelIds.isEmpty()) {
            return result;
        }
        for (ChatChannelMemberEntity m : chatChannelMemberRepository
                .findByChannelIdInAndUserIdNotOrderByJoinedAtAscIdAsc(channelIds, userId)) {
            result.putIfAbsent(m.getChannelId(), m.getUserId());
        }
        return result;
    }

    /**
     * チャンネルごとに「指定ユーザー以外のメンバーのユーザー ID」を、導出名の並び
     * （{@link ChatGroupDmDerivedName#MEMBER_ORDER}: 参加日時の昇順・同値はメンバー行 ID の昇順）で返す
     * （CMP-261113-0110）。全チャンネル分を 1 クエリで取得する。他メンバーがいないチャンネルはキーを持たない。
     *
     * @param channelIds 対象チャンネル ID 群
     * @param userId     除外するユーザー ID（呼出ユーザー）
     * @return チャンネル ID → 参加者ユーザー ID（並び順確定済み）
     */
    @Transactional(readOnly = true)
    public Map<Long, List<Long>> findOrderedOtherMemberUserIdsByChannel(Collection<Long> channelIds, Long userId) {
        if (channelIds == null || channelIds.isEmpty()) {
            return new HashMap<>();
        }
        return ChatGroupDmDerivedName.orderedOtherUserIdsByChannel(
                chatChannelMemberRepository.findByChannelIdInAndUserIdNotOrderByJoinedAtAscIdAsc(channelIds, userId),
                userId);
    }

    /**
     * 名前なし GROUP_DM の導出表示名を、チャンネルごとに返す（CMP-261113-0110）。
     *
     * <p>チャンネル一覧・詳細・作成系の応答（{@code ChannelResponse.derivedName}・{@link ChatGroupDmDerivedNameResolver} 経由）と
     * ダッシュボードのチャットハブ（{@code DirectMessageItemDto.derivedName}）が共通に使う唯一の導出経路である。
     * 参加者の並び（chat）は {@link #findOrderedOtherMemberUserIdsByChannel} で、参加者の表示名（auth）は
     * {@link NameResolverService#resolveUserDisplayNames} でそれぞれ 1 クエリにまとめて取得する（チャンネル数に比例しない）。
     * 表示名が返らない（ソフトデリート済み等）参加者は {@value ChatGroupDmDerivedName#UNKNOWN_USER_NAME}。</p>
     *
     * <p><b>本メソッドは自前のトランザクションを持たない</b>（{@code @Transactional} を付けない）。他ドメイン（auth）の
     * 読み取りを chat のトランザクションへ持ち込まないため（CLAUDE.md DB 設計の原則 #5・番人 D-3T）。チャンネル系の
     * 呼出元はトランザクションの外から呼ぶ。</p>
     *
     * @param targetChannelIds 導出対象（名前なし GROUP_DM）のチャンネル ID 群（対象判定は呼出側で済ませる）
     * @param userId           導出名から除外するユーザー ID（呼出ユーザー）
     * @param knownNames       既に引いた表示名（作成系がトランザクションの前に引いた分。無ければ空）。ここに無い参加者だけを引く
     * @return チャンネル ID → 導出名（参加者 0 名のチャンネルはキーを持たない）
     */
    public Map<Long, String> findGroupDmDerivedNameByChannel(Collection<Long> targetChannelIds, Long userId,
                                                             Map<Long, String> knownNames) {
        Map<Long, String> result = new HashMap<>();
        if (targetChannelIds == null || targetChannelIds.isEmpty()) {
            return result;
        }
        Map<Long, List<Long>> participantsByChannel = findOrderedOtherMemberUserIdsByChannel(targetChannelIds, userId);
        if (participantsByChannel.isEmpty()) {
            return result;
        }
        Set<Long> missing = new HashSet<>();
        participantsByChannel.values().forEach(missing::addAll);
        missing.removeAll(knownNames.keySet());
        Map<Long, String> names = new HashMap<>(knownNames);
        names.putAll(findUserDisplayNames(missing));
        participantsByChannel.forEach((channelId, participants) -> {
            String derived = ChatGroupDmDerivedName.format(participants, names::get);
            if (derived != null) {
                result.put(channelId, derived);
            }
        });
        return result;
    }

    /**
     * ユーザー ID 群の表示名を引く（導出名の唯一の表示名取得経路。ソフトデリート済みは含まれない）。
     * 自前のトランザクションを持たない（{@link #findGroupDmDerivedNameByChannel} と同じ理由）。
     *
     * @param userIds ユーザー ID 群
     * @return ユーザー ID → 表示名
     */
    public Map<Long, String> findUserDisplayNames(Collection<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return Map.of();
        }
        return nameResolverService.resolveUserDisplayNames(new HashSet<>(userIds));
    }

    /**
     * 親チーム上限で除くべきチーム系チャンネルの ID（CMP-261124-0159・AC-0159-23）。
     * ダッシュボードのチャットハブがチャンネル一覧から除くために使う（{@link ChatChannelAccessGuard} へ委譲）。
     *
     * @param userId     閲覧者
     * @param channelIds 閲覧者が参加しているチャンネルの ID 群
     * @return 除くチャンネルの ID（公開側のチーム・チームを持たないチャンネルは含まない）
     */
    public Set<Long> findChannelIdsBeyondTeamContentCap(Long userId, Collection<Long> channelIds) {
        return channelAccessGuard.findChannelIdsBeyondTeamContentCap(userId, channelIds);
    }

    /**
     * メンバー行で判定しない種別のうち、閲覧者が閲覧できないチャンネルの ID（CMP-261230-0000。
     * {@link ChatChannelAccessGuard} へ委譲）。他ドメインを読むため自前のトランザクションを持たない。
     *
     * @param userId     閲覧者
     * @param channelIds 対象チャンネル ID 群
     * @return 表示・集計から除くチャンネルの ID
     */
    public Set<Long> findUnviewableNonGatedChannelIds(Long userId, Collection<Long> channelIds) {
        return channelAccessGuard.findUnviewableNonGatedChannelIds(userId, channelIds);
    }

    /**
     * 閲覧者が参加しているチャンネルの未読数の合計（CMP-261124-0159・AC-0159-23 の件数バッジ）。
     *
     * <p>メンバー行の取得 1 本と、親チーム上限の一括判定（チャンネル取得 1 本＋門）だけを撃つ（チャンネル数・チーム数に
     * 比例しない）。上限を越えるチーム系チャンネルと、閲覧できないイベント・村ロビー・大会チャット（CMP-261230-0000）の
     * 未読は数えない。それ以外は本戦役前と同じくメンバー行の未読数を合計する。</p>
     *
     * @param userId 閲覧者
     * @return 未読数の合計
     */
    public long sumUnreadCountExcludingBeyondTeamContentCap(Long userId) {
        List<ChatChannelMemberEntity> memberships = chatChannelMemberRepository.findByUserId(userId);
        if (memberships.isEmpty()) {
            return 0L;
        }
        List<Long> channelIds = memberships.stream().map(ChatChannelMemberEntity::getChannelId)
                .filter(java.util.Objects::nonNull).distinct().toList();
        Set<Long> excluded = new HashSet<>(channelAccessGuard.findChannelIdsBeyondTeamContentCap(userId, channelIds));
        excluded.addAll(channelAccessGuard.findUnviewableNonGatedChannelIds(userId, channelIds));
        List<ChatChannelMemberEntity> visible = memberships.stream()
                .filter(member -> !excluded.contains(member.getChannelId())).toList();
        return chatChannelMemberRepository.effectiveUnreadCounts(visible).values().stream()
                .mapToLong(Integer::longValue).sum();
    }
}
