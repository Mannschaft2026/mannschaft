package com.mannschaft.app.template;

import com.mannschaft.app.common.featuregate.ExtendedScopeView.Mode;

import java.util.Map;

/**
 * モジュール（{@code module_definitions.slug}）の<b>範囲内／範囲外</b>の分類表（陣 A4-7 T1。先行リリース 戦役 CMP-261201-2347）。
 *
 * <p>slug から、その機能の実体のトップレベルパッケージ（{@code com.mannschaft.app.<名前>}）への対応を、範囲内 {@link #IN_SCOPE} と
 * 範囲外 {@link #OUT_OF_SCOPE} の 2 表で持つ。範囲の正本は {@code docs/features/early_release/scope-in.txt} で、範囲内の slug は
 * scope-in.txt の範囲内パッケージを、範囲外の slug は範囲外パッケージを指す（{@code ModuleExtendedScopeTest}（S1）が照合する。
 * 例外は {@link #OUT_OF_SCOPE_IN_SCOPE_PACKAGE} に理由付きで載せる）。Flyway 適用後の {@code module_definitions} の全 slug が
 * どちらか一方にだけ載っていることは {@code ModuleExtendedScopeCoverageIT}（S2）が照合する（モジュールを足す migration を書いたら、
 * 本表にも足さないと赤になる）。</p>
 *
 * <h2>閉鎖中の扱い（陣立て書 §2-2）</h2>
 * <ul>
 *   <li>読み取り: 範囲外と、表に無い slug（fail-closed）を一覧から除く（{@code ModuleScopeView}）。DEFAULT も同じ。</li>
 *   <li>切替: 範囲外は有効化・無効化とも 403 {@code FEATURE_GATE_001}（裁可 Q4 (a)）。保存済みの状態は変えない。</li>
 *   <li>件数: 「有効な機能 X/10」と上限の強制は非表示の分も数える（裁可 Q5）。</li>
 * </ul>
 *
 * <h2>分類で判断したもの（T1 が確定）</h2>
 * <ul>
 *   <li>{@code social} は範囲内（social パッケージ）。{@code multilingual_content} は範囲外（翻訳管理の画面は範囲外へ再分類。裁可 Q2 (a)）。</li>
 *   <li>DEFAULT の {@code file_sharing}（filesharing）・{@code digital_seal}（seal）・{@code moderation}・{@code matching}・
 *       {@code performance}・{@code analytics}・{@code direct_mail}・{@code ad_display}（advertising）・{@code corkboard} は範囲外。</li>
 *   <li>{@code voting} は proxyvote（範囲内。権限 {@code MANAGE_VOTES} と同じ）、{@code memo} は quickmemo、{@code blog_cms} は cms、
 *       {@code qr_membership} は membership（会員証）、{@code audit_log} は auth（監査ログ）、{@code messaging} は chat、
 *       {@code push_notification} は notification、{@code theme} は appearance、{@code i18n} は common、{@code data_export} は gdpr。</li>
 *   <li>{@code family} は範囲外（範囲内は CareLink の Controller 単位の例外だけ）。</li>
 * </ul>
 */
public final class ModuleExtendedScope {

    /** 範囲内の slug → パッケージ。 */
    public static final Map<String, String> IN_SCOPE = Map.ofEntries(
            // DEFAULT
            Map.entry("dashboard", "dashboard"),
            Map.entry("todo", "todo"),
            Map.entry("timeline", "timeline"),
            Map.entry("messaging", "chat"),
            Map.entry("chat", "chat"),
            Map.entry("push_notification", "notification"),
            Map.entry("survey", "survey"),
            Map.entry("search", "search"),
            Map.entry("mention", "mention"),
            Map.entry("audit_log", "auth"),
            Map.entry("data_export", "gdpr"),
            Map.entry("i18n", "common"),
            Map.entry("schedule", "schedule"),
            Map.entry("activity_record", "activity"),
            Map.entry("bulletin", "bulletin"),
            Map.entry("member_intro", "memberinfo"),
            Map.entry("circular", "circulation"),
            Map.entry("safety_check", "safetycheck"),
            Map.entry("theme", "appearance"),
            // OPTIONAL
            Map.entry("qr_membership", "membership"),
            Map.entry("gallery", "gallery"),
            Map.entry("voting", "proxyvote"),
            Map.entry("blog_cms", "cms"),
            Map.entry("memo", "quickmemo"),
            Map.entry("contact", "contact"),
            Map.entry("social", "social"));

    /** 範囲外の slug → パッケージ。 */
    public static final Map<String, String> OUT_OF_SCOPE = Map.ofEntries(
            // DEFAULT
            Map.entry("file_sharing", "filesharing"),
            Map.entry("moderation", "moderation"),
            Map.entry("matching", "matching"),
            Map.entry("performance", "performance"),
            Map.entry("digital_seal", "seal"),
            Map.entry("analytics", "analytics"),
            Map.entry("direct_mail", "directmail"),
            Map.entry("ad_display", "advertising"),
            Map.entry("corkboard", "corkboard"),
            // OPTIONAL
            Map.entry("payment", "payment"),
            Map.entry("reservation", "reservation"),
            Map.entry("service_record", "service"),
            Map.entry("equipment", "equipment"),
            Map.entry("shift", "shift"),
            Map.entry("resident_register", "resident"),
            Map.entry("parking", "parking"),
            Map.entry("medical_record", "chart"),
            Map.entry("gamification", "gamification"),
            Map.entry("knowledge_base", "knowledgebase"),
            Map.entry("incident_management", "incident"),
            Map.entry("webhook_api", "webhook"),
            Map.entry("digital_signage", "signage"),
            Map.entry("multilingual_content", "translation"),
            Map.entry("repair_longterm_plan", "repairplan"),
            Map.entry("property_history", "property"),
            Map.entry("real_estate_disclosure", "disclosure"),
            Map.entry("village", "village"),
            Map.entry("tournament", "tournament"),
            Map.entry("event", "event"),
            Map.entry("budget", "budget"),
            Map.entry("school_attendance", "school"),
            Map.entry("timetable", "timetable"),
            Map.entry("recruitment", "recruitment"),
            Map.entry("committee", "committee"),
            Map.entry("form", "forms"),
            Map.entry("job_matching", "jobmatching"),
            Map.entry("promotion", "promotion"),
            Map.entry("point_card", "pointcard"),
            Map.entry("reflection", "reflection"),
            Map.entry("family", "family"),
            Map.entry("succession", "succession"),
            Map.entry("market", "market"),
            Map.entry("workflow", "workflow"),
            Map.entry("ticket", "ticket"));

    /**
     * 範囲内パッケージを指すが範囲外に分類する slug → 理由。範囲の正本（scope-in.txt）のパッケージ単位とモジュールの単位が
     * 食い違うものだけを載せる（{@code ModuleExtendedScopeTest} が理由の記載を検査する）。
     */
    public static final Map<String, String> OUT_OF_SCOPE_IN_SCOPE_PACKAGE = Map.of(
            "multilingual_content",
            "translation パッケージは SupportedLocalesController が依存するため範囲内のままだが、翻訳管理の画面"
                    + "（/organizations/*/translations）は範囲外へ再分類した（陣 A4-7 裁可 Q2 (a)。撤去は別起票）");

    private ModuleExtendedScope() {
    }

    /** 範囲内の slug か。表に無い slug は false（閉鎖中は fail-closed で隠す）。 */
    public static boolean isInScope(String slug) {
        return slug != null && IN_SCOPE.containsKey(slug);
    }

    /**
     * 表示版 {@code mode} のもとで、その slug を見せてよいか。開放中はすべて見せ、閉鎖中は範囲内だけを見せる。
     *
     * @param slug モジュールの slug（null は閉鎖中に隠す）
     * @param mode 表示版（{@code ExtendedScopeView#current()} の確定値）
     */
    public static boolean isVisible(String slug, Mode mode) {
        return mode.isOpen() || isInScope(slug);
    }
}
