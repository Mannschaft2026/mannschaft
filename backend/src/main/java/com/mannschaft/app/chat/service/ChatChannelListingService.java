package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.dto.ChannelResponse;
import com.mannschaft.app.common.featuregate.ExtendedScopeTypeGuard;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Set;

/**
 * 自分が参加しているチャンネルの一覧を組み立てる（トランザクション境界は持たない）。
 *
 * <p>先行リリース（陣 A3-5）: 閉鎖中は範囲外のチャンネル種別（村ロビー・イベント・大会）を一覧から除く
 * （拒否ではなく除外）。名前なし GROUP_DM の導出名は、参加者（auth）の表示名が要るため tx の外で付ける
 * （CMP-261113-0110）。検索条件は認証主体のみで他ユーザーの識別子を受け取らない。</p>
 */
@Service
@RequiredArgsConstructor
public class ChatChannelListingService {

    private final ChatChannelService channelService;
    private final ChatGroupDmDerivedNameResolver derivedNameResolver;
    private final ExtendedScopeTypeGuard scopeTypeGuard;
    private final ChatChannelAccessGuard channelAccessGuard;

    public List<ChannelResponse> listMyChannels(Long userId) {
        List<ChannelResponse> mine = channelService.listMyChannels(userId);
        if (scopeTypeGuard.shouldExcludeOutOfScope()) {
            mine = mine.stream()
                    .filter(c -> !ExtendedScopeTypeGuard.isOutOfScopeType(c.getIdentity().channelType()))
                    .toList();
        }
        // CMP-261230-0000: メンバー行で判定しない種別は、行があっても閲覧できなければ出さない（tx の外で一括判定）
        Set<Long> unviewable = channelAccessGuard.findUnviewableNonGatedChannelIds(userId,
                mine.stream().map(ChannelResponse::getId).toList());
        if (!unviewable.isEmpty()) {
            mine = mine.stream().filter(c -> !unviewable.contains(c.getId())).toList();
        }
        return derivedNameResolver.withDerivedNames(mine, userId);
    }
}
