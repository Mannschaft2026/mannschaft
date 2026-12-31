package com.mannschaft.app.common.authzpatrol;

import com.mannschaft.app.common.authzpatrol.PatrolEngine.ScopeKind;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Tenant;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.UrlSpec;
import com.mannschaft.app.common.authzpatrol.PatrolResourceIds.Holder;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * パス変数・クエリ引数の名前から、作った実在資源の値を引く表（戦役 CMP-261216-0851 第2段、資源隊。{@code RealUrls#value} が呼ぶ）。
 *
 * <p>資源 ID は変数名だけでは決まらない（{@code {id}} はどの資源か）ので、<b>行のパスの断片 + 変数名</b>で規則を引く
 * （最初に一致した規則。同じパスでもメソッドで資源の状態を変える規則は
 * {@link Rule#method()} を持つ。この規則は操作を成立させる引き当てだけに使い、子資源の存在秘匿の比較には使わない）。規則が無い変数は {@link Optional#empty()}（従来どおり存在しない値で埋まり、
 * 未到達の理由は「資源未対応」になる）。</p>
 */
final class PatrolResourceValues {

    private static final Pattern VAR = Pattern.compile("\\{([^}/]+)}");

    /** 規則 1 件。{@code holder} が null なら行のパスから決める（チーム変数→TEAM、組織変数→ORG、種別変数→{@link UrlSpec#generic()}、無ければ TEAM）。 */
    record Rule(String method, String pathContains, String var, PatrolResourceKind kind, String field, Holder holder) {
        /** メソッドを問わない規則。 */
        Rule(String pathContains, String var, PatrolResourceKind kind, String field, Holder holder) {
            this(null, pathContains, var, kind, field, holder);
        }

        /**
         * この行に当たる規則か（変数名は見ない）。クエリ引数の規則は {@link #queryRule}。
         *
         * @param existenceCheck 子資源の存在秘匿（AC-12・13）の引き当てなら true。{@link #method} を持つ規則は使わない。
         *                       下書きは他人には「不在」扱いなので、下書きを引くと公開済みに残る応答差が見えなくなる
         */
        boolean matchesRow(PatrolRow row, boolean existenceCheck) {
            return (method == null || (!existenceCheck && method.equals(row.method())))
                    && (pathContains.startsWith("/") ? row.path().contains(pathContains) : queryRule(row, this));
        }
    }

    private static Rule r(String pathContains, String var, PatrolResourceKind kind) {
        return new Rule(pathContains, var, kind, "id", null);
    }

    private static Rule r(String pathContains, String var, PatrolResourceKind kind, Holder holder) {
        return new Rule(pathContains, var, kind, "id", holder);
    }

    private static Rule slug(String pathContains, String var, PatrolResourceKind kind, Holder holder) {
        return new Rule(pathContains, var, kind, "slug", holder);
    }

    /** {@code method} の行だけに当たる規則。 */
    private static Rule only(String method, String pathContains, String var, PatrolResourceKind kind) {
        return new Rule(method, pathContains, var, kind, "id", null);
    }

    /** 規則の表（上ほど先に引く）。 */
    static final List<Rule> RULES = List.of(
            // 掲示板
            r("/bulletin/categories/{categoryId}", "categoryId", PatrolResourceKind.BULLETIN_CATEGORY),
            r("/bulletin/threads/{threadId}", "threadId", PatrolResourceKind.BULLETIN_THREAD),
            r("/bulletin/replies/{replyId}", "replyId", PatrolResourceKind.BULLETIN_REPLY),
            // 統合隊で追加（委譲 DEPUTY の正常対照 AC-16・子資源の検査 AC-12・13 の資源 ID）
            r("/bulletin/threads/{threadId}/replies/{replyId}", "replyId", PatrolResourceKind.BULLETIN_REPLY),
            r("/bulletin/archive/threads/{threadId}", "threadId", PatrolResourceKind.BULLETIN_THREAD),
            r("/bulletin/archive/folders/{folderId}", "folderId", PatrolResourceKind.BULLETIN_FOLDER),
            // スケジュール
            r("/me/schedules/{id}", "id", PatrolResourceKind.SCHEDULE, Holder.USER),
            r("/schedules/{scheduleId}/comments/{commentId}", "commentId", PatrolResourceKind.SCHEDULE_COMMENT),
            r("/schedules/{scheduleId}", "scheduleId", PatrolResourceKind.SCHEDULE),
            // ブログ
            slug("/users/{userId}/blog/posts/{slug}", "slug", PatrolResourceKind.BLOG_POST, Holder.USER),
            slug("/blog/posts/{slug}", "slug", PatrolResourceKind.BLOG_POST, null),
            r("/blog/posts/{id}/auto-save", "id", PatrolResourceKind.BLOG_POST_DRAFT),
            r("/blog/posts/{id}/preview-token", "id", PatrolResourceKind.BLOG_POST_DRAFT),
            r("/blog/posts/{id}", "id", PatrolResourceKind.BLOG_POST),
            // チャット
            r("/chat/channels/{channelId}", "channelId", PatrolResourceKind.CHAT_CHANNEL),
            r("/chat/messages/{messageId}", "messageId", PatrolResourceKind.CHAT_MESSAGE),
            // 公開ページ（PUBLIC 区分の行は公開テナント D の資源を引く）
            new Rule("/public/blog-posts/preview/{token}", "token", PatrolResourceKind.BLOG_POST_PREVIEW, "token", Holder.TEAM),
            r("/public/blog-posts/{postId}", "postId", PatrolResourceKind.BLOG_POST, Holder.TEAM),
            // タイムラインの {postId} はブログ記事ではない（下の汎用の /posts/{postId} に落ちると、ブログ記事の ID を
            // タイムライン投稿の ID として送り、ID の帯の重なり次第で別の投稿に当たって結果が揺れた。統合隊）
            r("/timeline/posts/{postId}", "postId", PatrolResourceKind.TIMELINE_POST),
            r("/posts/{postId}", "postId", PatrolResourceKind.BLOG_POST),
            r("/public/activities/{id}", "id", PatrolResourceKind.ACTIVITY_RESULT, Holder.TEAM),
            // 確認通知・会員証
            r("/confirmable-notifications/{notificationId}", "notificationId", PatrolResourceKind.CONFIRMABLE_NOTIFICATION),
            r("/member-cards/{id}", "id", PatrolResourceKind.MEMBER_CARD),
            r("/confirmable-notification-templates/{templateId}", "templateId", PatrolResourceKind.CONFIRMABLE_TEMPLATE),
            r("/confirmable-recipient-groups/{groupId}", "groupId", PatrolResourceKind.CONFIRMABLE_RECIPIENT_GROUP),
            // アンケート
            r("/surveys/{surveyId}/publish", "surveyId", PatrolResourceKind.SURVEY_DRAFT),
            // 更新は下書きだけ（公開後は 409 SURVEY_004。公開済みを引くと正常対照が成立しない。CMP-261230-1144）
            only("PATCH", "/surveys/{surveyId}", "surveyId", PatrolResourceKind.SURVEY_DRAFT),
            r("/surveys/{surveyId}", "surveyId", PatrolResourceKind.SURVEY),
            // チームページ・メンバー
            r("/team/pages/{id}", "id", PatrolResourceKind.TEAM_PAGE),
            r("/team/members/{id}", "id", PatrolResourceKind.MEMBER_PROFILE),
            r("teamPageId", "teamPageId", PatrolResourceKind.TEAM_PAGE),
            // TODO・プロジェクト
            r("/todos/{id}", "id", PatrolResourceKind.TODO, Holder.USER),
            r("/users/me/projects/{id}", "id", PatrolResourceKind.PROJECT, Holder.USER),
            r("/projects/{id}", "id", PatrolResourceKind.PROJECT),
            // タイムライン
            r("/timeline/posts/{id}", "id", PatrolResourceKind.TIMELINE_POST),
            // クイックメモ
            r("/quick-memos/{id}", "id", PatrolResourceKind.QUICK_MEMO, Holder.USER),
            // 活動記録
            r("/activities/{id}", "id", PatrolResourceKind.ACTIVITY_RESULT));

    private PatrolResourceValues() {
    }

    static Optional<String> valueFor(PatrolResources resources, PatrolRow row, String varName, String prevSegment, UrlSpec spec) {
        return valueFor(resources, row, varName, prevSegment, spec, true);
    }

    /**
     * @param allowPublic false なら PUBLIC 区分の行でも公開テナント D でなく A の（非公開の）資源を引く。子資源の存在秘匿（AC-12・13）は
     *                    「非公開の実在資源」と「不在」を比べるので false で引く（公開資源は 200 が正しく、比べる意味がない）。
     *                    false のときはメソッドで絞る規則も使わない（{@link Rule#matchesRow}）。
     */
    static Optional<String> valueFor(PatrolResources resources, PatrolRow row, String varName, String prevSegment, UrlSpec spec,
                                     boolean allowPublic) {
        Rule rule = ruleFor(row, varName, !allowPublic);
        if (rule == null) {
            return Optional.empty();
        }
        Holder holder = rule.holder() != null ? rule.holder() : holderOf(row, spec);
        // PUBLIC 区分の行は公開テナント D の資源（公開範囲の成立する資源）を使う
        PatrolResources.Side side = allowPublic && "PUBLIC".equals(row.classification()) && resources.hasPublicTenant()
                ? PatrolResources.Side.D : PatrolResources.Side.A;
        // 資源変数のテナントは spec.resource()（既定はスコープと同じ。スコープの存在秘匿の比較側はスコープだけ不在・資源は A。指摘2）
        return resources.field(rule.kind(), holder, spec.resource(), rule.field(), side);
    }

    /**
     * 作成者本人の経路（AC-16 ②）用: 資源変数を、権限なし DEPUTY が作成した資源（{@link PatrolResources.Side#AUTHOR}）から引く。
     * 作っていなければ empty。
     */
    static Optional<String> authorValueFor(PatrolResources resources, PatrolRow row, String varName, String prevSegment, UrlSpec spec) {
        Rule rule = ruleFor(row, varName, false);
        if (rule == null) {
            return Optional.empty();
        }
        Holder holder = rule.holder() != null ? rule.holder() : holderOf(row, spec);
        return resources.field(rule.kind(), holder, Tenant.A, rule.field(), PatrolResources.Side.AUTHOR);
    }

    /** 変数に当たる規則の資源種別（規則が無ければ empty）。 */
    static Optional<PatrolResourceKind> kindFor(PatrolRow row, String varName) {
        Rule rule = ruleFor(row, varName, false);
        return rule == null ? Optional.empty() : Optional.of(rule.kind());
    }

    private static Rule ruleFor(PatrolRow row, String varName, boolean existenceCheck) {
        for (Rule rule : RULES) {
            if (rule.var().equals(varName) && rule.matchesRow(row, existenceCheck)) {
                return rule;
            }
        }
        return null;
    }

    /** クエリ引数の規則（パスの断片でなく、ハンドラのクエリ引数名で引く）。 */
    private static boolean queryRule(PatrolRow row, Rule rule) {
        return !row.pathVariables().contains(rule.var());
    }

    /** 行のパスから資源の保持者を決める。 */
    static Holder holderOf(PatrolRow row, UrlSpec spec) {
        String prev = "";
        boolean generic = false;
        for (String seg : row.path().split("/", -1)) {
            Matcher m = VAR.matcher(seg);
            if (m.matches()) {
                String name = m.group(1).split(":", 2)[0];
                if (PatrolEngine.isGenericScopeVar(name)) {
                    generic = true;
                } else if (PatrolEngine.isTeamVar(prev, name)) {
                    return Holder.TEAM;
                } else if (PatrolEngine.isOrgVar(prev, name)) {
                    return Holder.ORG;
                }
            }
            prev = seg;
        }
        if (generic) {
            return spec.generic() == ScopeKind.ORG ? Holder.ORG : Holder.TEAM;
        }
        return Holder.TEAM;
    }

    /**
     * 行のパス変数のうち、実在の値で埋められない資源変数（スコープ変数・userId を除き、規則が無い、または規則の種別を作れていない）。
     * 未到達の理由「資源未対応」の根拠になる。
     */
    static List<String> unresolvedVars(PatrolResources resources, PatrolRow row) {
        List<String> out = new ArrayList<>();
        UrlSpec spec = UrlSpec.real();
        String prev = "";
        for (String seg : row.path().split("/", -1)) {
            Matcher m = VAR.matcher(seg);
            if (m.matches()) {
                String name = m.group(1).split(":", 2)[0];
                boolean scope = PatrolEngine.isGenericScopeVar(name) || PatrolEngine.isTeamVar(prev, name)
                        || PatrolEngine.isOrgVar(prev, name);
                String lower = name.toLowerCase(Locale.ROOT).replace("_", "");
                if (!scope && !lower.equals("userid") && valueFor(resources, row, name, prev, spec).isEmpty()) {
                    out.add(name);
                }
            }
            prev = seg;
        }
        return out;
    }

    /** 規則に載っている、この種別を引く変数があるか（作れていない種別の理由づけ用）。 */
    static boolean hasRuleFor(PatrolRow row) {
        for (Rule rule : RULES) {
            if (rule.pathContains().startsWith("/") && rule.matchesRow(row, false)) {
                return true;
            }
        }
        return false;
    }

    /** 不在値を使う存在秘匿の比較側（{@link Tenant#MISSING}）に渡すための補助。 */
    static UrlSpec missing() {
        return new UrlSpec(Tenant.MISSING, ScopeKind.TEAM);
    }
}
