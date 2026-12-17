package com.mannschaft.app.common.authzpatrol;

import com.mannschaft.app.common.authzpatrol.PatrolResourceIds.Holder;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 資源隊の書き込みの許可リストと、正常対照の有効な本文（戦役 CMP-261216-0851 第2段。主体隊と資源隊の合流＝統合隊で中身を書いた）。
 *
 * <p>主体隊の {@link PatrolPrincipalContracts} は DELEGATED の書き込み行すべてに、ADMIN と委譲 DEPUTY（権限なし DEPUTY に許可がある行は
 * 権限なし DEPUTY も）の正常対照を登録する。本文は {@link #bodyFor} が返すもの（実在資源の ID・楽観ロックの version を入れた最小の
 * 有効な本文）を使い、ここに無い行は既定の空の JSON のまま。正常対照が成立しなかった行（AC-16 ①不成立）の理由は報告の
 * {@code uncontrolled} 行に出る。</p>
 *
 * <p>本文の {@code {{teamA}}}・{@code {{orgA}}}・{@code {{member}}} は、巡回の出し手が組のチーム A・組織 A・MEMBER の ID に置き換える。
 * 実在資源の ID は、ここで {@link PatrolResourceIds} から引いて埋める（資源が無ければ本文を返さず、空の JSON のまま＝不成立が見える）。</p>
 *
 * <h2>本文を書いていない行（AC-16 ①の不成立として残る）と理由</h2>
 * <ul>
 *   <li>下書き（{@code confirmable-notifications/drafts/{draftId}}）: 下書きは作成者本人だけが読み書きできるので、主体ごとに下書きを作らないと
 *       ①を確かめられない（主体ごとの資源の口が無い）。</li>
 *   <li>友だちチーム（{@code /teams/{id}/friend*}）・組織所属の申請／招待（{@code org-applications}・{@code org-invites}・
 *       {@code org-affiliation-restrictions}・{@code organizations/{orgSlug}}）・招待の再発行依頼・代理入力の同意・ダイジェスト・
 *       ブログの媒体: 相手チーム・申請・依頼などの前提の資源を作っていない。</li>
 *   <li>お知らせ範囲テンプレート（{@code announcement-templates}）: 空の本文で 500（例外台帳の既知の SERVER_5XX）。</li>
 * </ul>
 */
final class PatrolResourceControls {

    private PatrolResourceControls() {
    }

    /** 資源隊として足す、DELEGATED 以外の書き込みの正常対照（今は無い）。{@code resources} は null のことがある。 */
    static void register(PatrolWritePolicy.Builder b, PatrolResourceIds resources) {
    }

    /** 正常対照の本文の表（{@code メソッド\tパス} → 本文）。資源が無い本文は載せない。 */
    static Map<String, String> bodies(PatrolResourceIds resources) {
        Map<String, String> m = new HashMap<>();
        // ---- 掲示板 ----
        m.put("POST\t/api/v1/bulletin/categories",
                "{\"scopeType\":\"TEAM\",\"scopeId\":{{teamA}},\"name\":\"巡回カテゴリ追加\"}");
        m.put("PUT\t/api/v1/bulletin/categories/{categoryId}", "{\"name\":\"巡回カテゴリ改\"}");
        m.put("PATCH\t/api/v1/bulletin/threads/{threadId}/priority", "{\"priority\":\"IMPORTANT\"}");
        m.put("PATCH\t/api/v1/bulletin/threads/{threadId}/lock", "{\"locked\":true}");
        m.put("PATCH\t/api/v1/bulletin/threads/{threadId}/pin", "{\"pinned\":true}");
        m.put("POST\t/api/v1/{scopeType}/{scopeId}/bulletin/categories", "{\"name\":\"巡回カテゴリ追加\"}");
        m.put("PUT\t/api/v1/{scopeType}/{scopeId}/bulletin/categories/{categoryId}", "{\"name\":\"巡回カテゴリ改\"}");
        m.put("POST\t/api/v1/{scopeType}/{scopeId}/bulletin/archive/folders", "{\"name\":\"巡回フォルダ追加\"}");
        m.put("PUT\t/api/v1/{scopeType}/{scopeId}/bulletin/archive/folders/{folderId}", "{\"name\":\"巡回フォルダ改\"}");
        id(resources, PatrolResourceKind.BULLETIN_FOLDER, Holder.TEAM).ifPresent(folder -> m.put(
                "PATCH\t/api/v1/{scopeType}/{scopeId}/bulletin/archive/threads/{threadId}/folder",
                "{\"archiveFolderId\":\"" + folder + "\"}"));
        // ---- ブログ ----
        m.put("POST\t/api/v1/blog/posts", "{\"teamId\":\"{{teamA}}\",\"title\":\"巡回記事追加\",\"body\":\"巡回の本文\"}");
        field(resources, PatrolResourceKind.BLOG_POST, Holder.TEAM, "version").ifPresent(v ->
                m.put("PUT\t/api/v1/blog/posts/{id}", "{\"title\":\"巡回記事改\",\"body\":\"巡回の本文改\",\"version\":" + v + "}"));
        // 自動保存は下書きだけ（公開中は 409 CMS_030）。URL の {id} も下書きの記事（PatrolResourceValues の規則）
        field(resources, PatrolResourceKind.BLOG_POST_DRAFT, Holder.TEAM, "version").ifPresent(v ->
                m.put("PATCH\t/api/v1/blog/posts/{id}/auto-save", "{\"title\":\"巡回記事の自動保存\",\"version\":" + v + "}"));
        m.put("PATCH\t/api/v1/blog/posts/{id}/publish", "{\"status\":\"DRAFT\"}");
        m.put("PATCH\t/api/v1/blog/posts/{id}/public-visible", "{\"publicVisible\":true}");
        m.put("POST\t/api/v1/blog/media/upload-url", "{\"media_type\":\"IMAGE\",\"content_type\":\"image/png\",\"file_size\":1024,"
                + "\"scope_type\":\"TEAM\",\"scope_id\":{{teamA}}}");
        // ---- 確認通知（チーム・組織） ----
        for (String[] s : new String[][]{{"teams/{teamId}", "TEAM", "{{teamA}}"}, {"organizations/{orgId}", "ORGANIZATION", "{{orgA}}"}}) {
            String base = "/api/v1/" + s[0];
            String targets = "[{\"type\":\"" + s[1] + "\",\"id\":" + s[2] + "}]";
            m.put("PUT\t" + base + "/confirmable-notification-settings", "{\"defaultFirstReminderMinutes\":60}");
            m.put("POST\t" + base + "/confirmable-notification-templates", "{\"name\":\"巡回テンプレート追加\",\"title\":\"巡回の件名\"}");
            m.put("PUT\t" + base + "/confirmable-notification-templates/{templateId}", "{\"name\":\"巡回テンプレート改\",\"title\":\"巡回の件名改\"}");
            m.put("POST\t" + base + "/confirmable-recipient-groups", "{\"name\":\"巡回グループ追加\",\"targets\":" + targets + "}");
            m.put("PUT\t" + base + "/confirmable-recipient-groups/{groupId}", "{\"name\":\"巡回グループ改\",\"targets\":" + targets + "}");
            m.put("POST\t" + base + "/confirmable-notifications", "{\"title\":\"巡回の確認通知\",\"recipientUserIds\":[{{member}}]}");
            m.put("POST\t" + base + "/confirmable-notifications/recipient-preview", "{\"targets\":" + targets + "}");
            m.put("POST\t" + base + "/confirmable-notifications/drafts", "{\"title\":\"巡回の下書き\"}");
        }
        // ---- アンケート ----
        m.put("PATCH\t/api/v1/{scopeType}/{scopeId}/surveys/{surveyId}", "{\"title\":\"巡回アンケート改\"}");
        m.put("POST\t/api/v1/{scopeType}/{scopeId}/surveys/{surveyId}/questions",
                "{\"questionType\":\"FREE_TEXT\",\"questionText\":\"巡回の設問追加\",\"isRequired\":false}");
        // ---- そのほか ----
        m.put("POST\t/api/v1/chat/channels/{channelId}/membership-invite", "{\"scopeType\":\"TEAM\",\"scopeId\":{{teamA}}}");
        m.put("PUT\t/api/v1/dashboard/team/{teamPublicId}/widget-visibility",
                "{\"widgets\":[{\"widget_key\":\"TEAM_NOTICES\",\"min_role\":\"MEMBER\"}]}");
        m.put("PUT\t/api/v1/dashboard/organization/{orgPublicId}/widget-visibility",
                "{\"widgets\":[{\"widget_key\":\"ORG_NOTICES\",\"min_role\":\"MEMBER\"}]}");
        m.put("PATCH\t/api/v1/timeline/posts/{id}", "{\"content\":\"巡回の投稿改\"}");
        for (String p : new String[]{"/api/v1/teams/{teamPublicId}", "/api/v1/organizations/{orgPublicId}"}) {
            m.put("POST\t" + p + "/schedules/{scheduleId}/activity-sync-preview", "{\"scheduleUpdate\":{\"title\":\"巡回予定改\"}}");
        }
        m.put("POST\t/api/v1/teams/{teamId}/broadcast", "{\"channel\":\"TIMELINE_POST\",\"targetRole\":\"MEMBER\","
                + "\"content\":{\"title\":\"巡回の一斉配信\",\"body\":\"巡回\"}}");
        m.put("POST\t/api/v1/organizations/{orgId}/broadcast", "{\"channel\":\"TIMELINE_POST\",\"targetRole\":\"MEMBER\","
                + "\"content\":{\"title\":\"巡回の一斉配信\",\"body\":\"巡回\"}}");
        return m;
    }

    private static Optional<String> id(PatrolResourceIds resources, PatrolResourceKind kind, Holder holder) {
        return resources == null ? Optional.empty() : resources.id(kind, holder, PatrolEngine.Tenant.A);
    }

    private static Optional<String> field(PatrolResourceIds resources, PatrolResourceKind kind, Holder holder, String name) {
        return resources instanceof PatrolResources r ? r.field(kind, holder, PatrolEngine.Tenant.A, name) : Optional.empty();
    }
}
