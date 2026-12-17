package com.mannschaft.app.social.announcement.audience;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 解決済みの告知の宛先（F01.2.1 §8.1〜§8.3）。{@link BroadcastAudienceResolver} だけが作る。
 *
 * <p>告知のトランザクションの外で解決し（組織・チーム・グループは別ドメインのため）、
 * {@code AnnouncementBroadcastService} はこの値を保存するだけにする。</p>
 *
 * @param mode              宛先の種類
 * @param targetTeamIds     「チームを選ぶ」の検証済みチーム ID（重複排除・指定順）。それ以外は空
 * @param groups            「チームグループで選ぶ」で範囲を展開した後のグループ（並び順）。それ以外は空
 * @param includeUnassigned 未分類のチームを含めるか
 * @param groupTeams        グループ ID → 送信時に ACTIVE で所属していたチーム（スナップショットの元。並び順）
 * @param resolvedTeamIds   宛先チーム（重複排除。ALL では空）
 * @param directMemberCount 直属メンバー数（送信者本人を除く組織メンバー。ALL では 0）
 * @param targetAudience    {@code target_audience} に残す記録（ALL では null）
 * @param pushEnabled       宛先を絞った組織の告知で push を出すか（§8.5.1。アンケートかつ送信者が push 権限を持つときだけ真。
 *                          ALL では常に偽）。権限の判定は role ドメインを引くため、告知のトランザクションの外
 *                          （{@link BroadcastAudienceResolver#resolveForBroadcast}）で決めて運ぶ（D-3T）
 * @param pushScopeSlug     push の遷移先に使う組織の slug（{@code pushEnabled} のときだけ解決する。それ以外・解決できない
 *                          ときは null）。組織は別ドメインのため、告知のトランザクションの外で決めて運ぶ（D-3T。CMP-261206-0224）
 * @param warnings          警告（テンプレートのグループを除外したときの {@code TEMPLATE_GROUPS_REMOVED:N} など。無ければ空）
 */
public record ResolvedBroadcastAudience(
        Mode mode,
        List<Long> targetTeamIds,
        List<TargetAudience.GroupRef> groups,
        boolean includeUnassigned,
        Map<UUID, List<Long>> groupTeams,
        List<Long> resolvedTeamIds,
        int directMemberCount,
        TargetAudience targetAudience,
        boolean pushEnabled,
        String pushScopeSlug,
        List<String> warnings) {

    /** 宛先の種類。 */
    public enum Mode {
        /** すべてのチーム（絞り込みなし。従来どおり）。TEAM スコープの告知もこれ。 */
        ALL,
        /** チームを選ぶ。 */
        TEAMS,
        /** チームグループで選ぶ。 */
        GROUPS
    }

    /** 絞り込みなし。 */
    public static ResolvedBroadcastAudience unrestricted() {
        return new ResolvedBroadcastAudience(Mode.ALL, List.of(), List.of(), false, Map.of(), List.of(), 0, null, false,
                null, List.of());
    }

    /** push の可否と遷移先の組織 slug を差し替えた値（{@link BroadcastAudienceResolver} だけが使う）。 */
    ResolvedBroadcastAudience withPush(boolean enabled, String scopeSlug) {
        return new ResolvedBroadcastAudience(mode, targetTeamIds, groups, includeUnassigned, groupTeams,
                resolvedTeamIds, directMemberCount, targetAudience, enabled, scopeSlug, warnings);
    }

    /** 警告を差し替えた複製。 */
    public ResolvedBroadcastAudience withWarnings(List<String> newWarnings) {
        return new ResolvedBroadcastAudience(mode, targetTeamIds, groups, includeUnassigned, groupTeams,
                resolvedTeamIds, directMemberCount, targetAudience, pushEnabled, pushScopeSlug,
                List.copyOf(newWarnings));
    }

    /** グループ ID（並び順）。 */
    public List<UUID> groupIds() {
        return groups.stream().map(TargetAudience.GroupRef::id).toList();
    }
}
