package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;

import java.util.Objects;

/** チャンネルへの書込認可前に固定する所属。認可クラスへ業務TXを依存させない値型。 */
public record ChatChannelMutationScope(ChannelType channelType, Long teamId, Long organizationId) {
    public static ChatChannelMutationScope of(ChatChannelEntity channel) {
        return new ChatChannelMutationScope(channel.getChannelType(), channel.getTeamId(), channel.getOrganizationId());
    }

    /** TEAM/ORGチャンネルだけが今回の対象。DM・大会・イベント・村は既存契約を保つ。 */
    public ScopeLifecycleKind lifecycleKind() {
        if (channelType == ChannelType.TEAM_PUBLIC || channelType == ChannelType.TEAM_PRIVATE) {
            return ScopeLifecycleKind.TEAM;
        }
        if (channelType == ChannelType.ORG_PUBLIC || channelType == ChannelType.ORG_PRIVATE) {
            return ScopeLifecycleKind.ORGANIZATION;
        }
        return null;
    }

    public Long lifecycleId() {
        return lifecycleKind() == ScopeLifecycleKind.TEAM ? teamId
                : lifecycleKind() == ScopeLifecycleKind.ORGANIZATION ? organizationId : null;
    }

    public boolean hasValidParent() {
        return lifecycleKind() == null
                || (lifecycleKind() == ScopeLifecycleKind.TEAM && teamId != null && organizationId == null)
                || (lifecycleKind() == ScopeLifecycleKind.ORGANIZATION && organizationId != null && teamId == null);
    }

    public record Snapshot(Long channelId, ChatChannelMutationScope scope, long generation) {
    }

    public boolean matches(ChatChannelEntity channel) {
        return channelType == channel.getChannelType() && Objects.equals(teamId, channel.getTeamId())
                && Objects.equals(organizationId, channel.getOrganizationId());
    }
}
