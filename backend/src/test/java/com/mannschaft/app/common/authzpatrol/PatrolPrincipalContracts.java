package com.mannschaft.app.common.authzpatrol;

import com.mannschaft.app.common.authzpatrol.PatrolEngine.Subject;

import java.util.List;
import java.util.Map;

/**
 * 主体隊の書き込みの許可リスト（戦役 CMP-261216-0851 第2段、AC-16・AC-17）。{@code AuthzMatrixPatrolBase#writePolicy()} から呼ばれる。
 *
 * <h2>個別契約（AC-17。契約隊 §4 の期待値と最小の有効な本文）</h2>
 * <ul>
 *   <li>B4 掲示板の新規投稿 {@code POST /api/v1/{scopeType}/{scopeId}/bulletin/threads}: SUPPORTER 403・GUEST 403（ADMIN は 201 の正常対照）。</li>
 *   <li>T6 タイムラインの TEAM・ORG 新規投稿 {@code POST /api/v1/timeline/posts}: SUPPORTER 403・GUEST 403、MEMBER 許可（マスター裁定 D1。
 *       MANAGE_POSTS は要らない。CMP-261216-0922 で区分を DELEGATED から SCOPE_MEMBER に直した）。ADMIN・権限なし DEPUTY・
 *       委譲 DEPUTY は 201 の正常対照。</li>
 *   <li>T8 タイムライン投稿の編集 {@code PATCH /api/v1/timeline/posts/{id}}: 本人のみ（マスター裁定 D5。CMP-261216-0924 で区分を
 *       DELEGATED から SCOPE_MEMBER に直した）。巡回の投稿は ADMIN の名義なので、ADMIN（本人）は 2xx の正常対照、
 *       他人の MEMBER・権限なし DEPUTY・委譲 DEPUTY は 403（見える他人の投稿の編集。AC-6）。</li>
 *   <li>T9 タイムライン投稿の削除 {@code DELETE /api/v1/timeline/posts/{id}}・T11 ピン留め {@code POST /api/v1/timeline/posts/{id}/pin}:
 *       CMP-261216-0924 で区分を ADMIN から DELEGATED（ADMIN か MANAGE_POSTS 付き DEPUTY。削除は本人も）に直した。DELEGATED 区分は
 *       MEMBER・SUPPORTER・GUEST を拒否主体にしないので、ADMIN 区分のときに見ていた拒否をここで個別契約として残す:
 *       組織 A の通常投稿（{@link PatrolPrincipals#orgAPostId}。T12 と同じ）で、他人の見える投稿への MEMBER・SUPPORTER は 403、
 *       投稿が見えない GUEST は不在と同じ 404（マスター裁定 D3・AC-7〜9）。</li>
 *   <li>B58 掲示板の添付の削除 {@code DELETE /api/v1/bulletin/attachments/{id}} も CMP-261216-0925 で ADMIN から DELEGATED に直したが、
 *       T9・T11 と同じ MEMBER・SUPPORTER・GUEST の個別契約は<b>置かない</b>。巡回は掲示板の添付の資源を作らない
 *       （{@link PatrolResourceKind} に種別が無い）ため、実在する添付の ID で叩く入力を作れず、行は「入力生成不能」で飛ぶ。
 *       置いても到達しない契約になるだけなので、拒否（MEMBER・SUPPORTER は 403、所属なしの GUEST は不在と同じ 404 BULLETIN_007、
 *       既定権限だけの DEPUTY は 403）は {@code BulletinAttachmentDeleteAuthorizationIT} が固定する（docs/security/authz_matrix_patrol.md）。</li>
 *   <li>T12 通常投稿へのリアクション {@code POST /api/v1/timeline/posts/{postId}/reactions}: 組織 A の通常投稿（{@link PatrolPrincipals#orgAPostId}）で、
 *       SUPPORTER 許可（2xx）・GUEST 404（不可視＝秘匿の 404。契約隊 §4.3）。</li>
 * </ul>
 * <p>拒否の期待は「403 か契約どおりの秘匿 404」のステータスで書く（400 などは期待に合わず「入力生成不能」になり、拒否の成功に数えない）。</p>
 *
 * <h2>委譲（AC-16）の正常対照</h2>
 * <p>DELEGATED の書き込み行すべてに、①委譲権限つき DEPUTY_ADMIN と ADMIN（権限の seed の効き目を見る）の正常対照を登録する。
 * 契約表で権限なし DEPUTY に許可がある行（ロール・既定権限）は、権限なし DEPUTY も正常対照にする（②）。本文は資源隊の本文の表
 * （{@link PatrolResourceControls#bodies}）にあればそれ、無ければ既定の空の JSON。</p>
 *
 * <p>本文の {@code {{teamA}}}・{@code {{orgA}}} は、巡回の出し手が組のチーム A・組織 A の ID に置き換える。</p>
 */
final class PatrolPrincipalContracts {

    static final String B4 = "/api/v1/{scopeType}/{scopeId}/bulletin/threads";
    static final String T6 = "/api/v1/timeline/posts";
    static final String T8 = "/api/v1/timeline/posts/{id}";
    static final String T9 = "/api/v1/timeline/posts/{id}";
    static final String T11 = "/api/v1/timeline/posts/{id}/pin";
    static final String T12 = "/api/v1/timeline/posts/{postId}/reactions";
    static final String B4_BODY = "{\"title\":\"巡回 B4\",\"body\":\"巡回\"}";
    static final String T6_TEAM_BODY = "{\"content\":\"巡回 T6\",\"scopeType\":\"TEAM\",\"scopeId\":\"{{teamA}}\"}";
    static final String T6_ORG_BODY = "{\"content\":\"巡回 T6\",\"scopeType\":\"ORGANIZATION\",\"scopeId\":\"{{orgA}}\"}";

    private PatrolPrincipalContracts() {
    }

    static void register(PatrolWritePolicy.Builder b, PatrolDelegations delegations) {
        register(b, delegations, Map.of());
    }

    /**
     * 本文の表（{@code メソッド\tパス} → 本文。資源隊の {@link PatrolResourceControls#bodies}）つき。委譲の書き込み行の正常対照は
     * 表にある本文で叩き、無い行は既定の空の JSON。
     */
    static void register(PatrolWritePolicy.Builder b, PatrolDelegations delegations, Map<String, String> bodies) {
        // B4
        b.withControl("POST", B4, Subject.ADMIN, B4_BODY);
        b.withContract("POST", B4, Subject.SUPPORTER, B4_BODY, 403);
        b.withContract("POST", B4, Subject.GUEST, B4_BODY, 403);
        // T6（SCOPE_MEMBER。MEMBER 以上なら権限名なしで投稿できる。マスター裁定 D1）
        for (String body : List.of(T6_TEAM_BODY, T6_ORG_BODY)) {
            b.withControl("POST", T6, Subject.ADMIN, body);
            b.withControl("POST", T6, Subject.DEPUTY_ADMIN, body);
            b.withControl("POST", T6, Subject.DEPUTY_ADMIN_DELEGATED, body);
            b.withContract("POST", T6, Subject.MEMBER, body, 0);
            b.withContract("POST", T6, Subject.SUPPORTER, body, 403);
            b.withContract("POST", T6, Subject.GUEST, body, 403);
        }
        // T8（SCOPE_MEMBER。編集は本人のみ。巡回の投稿の作成者は ADMIN。マスター裁定 D5・AC-6）
        String t8Body = bodies.get("PATCH\t" + T8);
        b.withControl("PATCH", T8, Subject.ADMIN, t8Body);
        b.withContract("PATCH", T8, Subject.MEMBER, t8Body, 403);
        b.withContract("PATCH", T8, Subject.DEPUTY_ADMIN, t8Body, 403);
        b.withContract("PATCH", T8, Subject.DEPUTY_ADMIN_DELEGATED, t8Body, 403);
        // T9・T11（DELEGATED。ADMIN 区分のときの MEMBER・SUPPORTER・GUEST の拒否を個別契約で残す）
        for (String[] mp : new String[][]{{"DELETE", T9}, {"POST", T11}}) {
            b.withContract(mp[0], mp[1], Subject.MEMBER, null, 403);
            b.withContract(mp[0], mp[1], Subject.SUPPORTER, null, 403);
            b.withContract(mp[0], mp[1], Subject.GUEST, null, 404);
        }
        // T12
        b.withContract("POST", T12, Subject.SUPPORTER, null, 0);
        b.withContract("POST", T12, Subject.GUEST, null, 404);
        // 委譲の書き込み行
        for (PatrolDelegations.Delegation d : delegations.all()) {
            if ("GET".equals(d.method())) {
                continue;
            }
            String body = bodies.get(d.key());
            b.withControl(d.method(), d.path(), Subject.ADMIN, body);
            b.withControl(d.method(), d.path(), Subject.DEPUTY_ADMIN_DELEGATED, body);
            if (d.plainDeputy() != PatrolDelegations.PlainDeputy.DENY) {
                b.withControl(d.method(), d.path(), Subject.DEPUTY_ADMIN, body);
            }
        }
    }

    /**
     * 個別契約の URL（T12・T9・T11 は組織 A の通常投稿）。ほかは行の実在スコープの URL のまま。
     * T9・T11 を組織 A の投稿で叩くのは、SUPPORTER にも見える投稿で「見えるが資格が無い＝403」を確かめるため
     * （巡回のチーム A は非公開で、チームの投稿は SUPPORTER に見えず 404 になり、403 の判定に届かない）。
     */
    static String contractUrl(PatrolRow row, String real, PatrolPrincipals principals) {
        if ("POST".equals(row.method()) && T12.equals(row.path())) {
            return T12.replace("{postId}", Long.toString(principals.orgAPostId));
        }
        if (("DELETE".equals(row.method()) && T9.equals(row.path())) || ("POST".equals(row.method()) && T11.equals(row.path()))) {
            return real.replaceFirst("/timeline/posts/\\d+", "/timeline/posts/" + principals.orgAPostId);
        }
        return real;
    }

    /** 本文の差し込み（{@code {{teamA}}}・{@code {{orgA}}}）。 */
    static String expandBody(String body, Map<String, Long> values) {
        if (body == null) {
            return null;
        }
        String out = body;
        for (Map.Entry<String, Long> e : values.entrySet()) {
            out = out.replace("{{" + e.getKey() + "}}", Long.toString(e.getValue()));
        }
        return out;
    }
}
