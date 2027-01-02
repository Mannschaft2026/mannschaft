package com.mannschaft.app.common.featuregate;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 表示版ヘッダ {@value ExtendedScopeView#HEADER_NAME} の<b>対象 API の唯一の一覧</b>（陣 A4-7 T0）。
 *
 * <p>応答ヘッダの付与（{@link ExtendedScopeViewInterceptor}）・書き込みの照合の区分（{@link ExtendedScopeView#requireMatch()}）・
 * OpenAPI の記述（{@code ExtendedScopeViewOpenApiCustomizer}）のすべてが本一覧を読む。ここに無い API にはヘッダを付けない
 * （認証・公開・ダウンロードなど）。モジュールの切替は対象外（開放から閉鎖に変わった後は 403 になり、閉鎖から開放に変わった後は
 * 範囲内しか触れないので値は失われない）。</p>
 *
 * <h2>区分</h2>
 * <ul>
 *   <li>{@link HeaderKind#RESPONSE_ONLY}: 範囲外を隠す GET。応答ヘッダと {@code Cache-Control: no-store} だけを付ける。</li>
 *   <li>{@link HeaderKind#OPTIONAL}: 範囲外を保存する書き込み。要求ヘッダが送られたときだけ照合する。</li>
 *   <li>{@link HeaderKind#REQUIRED}: 要求ヘッダが無ければ 400 {@code FEATURE_GATE_003}。権限グループの更新
 *       （team PATCH・org PATCH・admin PUT）だけ。範囲外の名前の絞り込み（T3b）と同じ PR（T11）でこの区分にした
 *       （{@link #PERMISSION_GROUP_UPDATE}。別々に有効にしてはならない。陣立て書 §2-0 の鉄則）。
 *       必須の要求ヘッダは、ヘッダを送らないクライアント（旧画面・旧 PWA・将来のネイティブアプリ）にとって
 *       <b>破壊的な契約変更</b>である。区分を REQUIRED へ変えるときは README と OpenAPI の description に明記する。</li>
 * </ul>
 *
 * <p>パスは Spring のマッピング文字列で書き、パス変数の名前は比較の前に {@code {}} へ正規化する（{@link #normalize(String)}）。
 * 一覧の全項目が実在のマッピングに一致することは {@code ExtendedScopeViewIT} が検査する。</p>
 */
public final class ExtendedScopeViewTargets {

    /** ヘッダの区分。 */
    public enum HeaderKind {
        /** 応答ヘッダだけを付ける GET。 */
        RESPONSE_ONLY,
        /** 要求ヘッダが送られたら照合する書き込み。 */
        OPTIONAL,
        /** 要求ヘッダを必須にする書き込み（T3b＋T11 から）。 */
        REQUIRED
    }

    /**
     * 対象 1 件。
     *
     * @param method      HTTP メソッド（大文字）
     * @param pathPattern 正規化済みのパス（パス変数は {@code {}}）
     * @param kind        区分
     * @param matchWired  業務 Service が {@link ExtendedScopeView#requireMatch()} を呼ぶ（照合を導入済み）か。
     *                    OpenAPI の要求ヘッダと 400・409 の公開は true の操作だけ（契約と実際の動作を一致させる）。
     *                    {@code requireMatch()} 自体の動作は印に関係しない。T2・T3a・T4 などが照合を入れたら true にして
     *                    OpenAPI を再生成する（{@code ExtendedScopeViewWiringGuardIT} が Service の呼び出しを検査する）。
     *                    RESPONSE_ONLY は照合しないので常に false
     */
    public record Target(String method, String pathPattern, HeaderKind kind, boolean matchWired) {

        public Target(String method, String pathPattern, HeaderKind kind) {
            this(method, pathPattern, kind, false);
        }
    }

    /**
     * 権限グループの更新（team PATCH・org PATCH・admin PUT）の区分。T3b＋T11 で {@link HeaderKind#REQUIRED} にした
     * （閉鎖中の GET・カタログが範囲外の名前を返さなくなるのと同時。ヘッダの無い保存は 400 で拒否し、範囲外の紐付けを消さない）。
     * 既定権限の PUT などほかの書き込みは OPTIONAL のまま。
     */
    private static final HeaderKind PERMISSION_GROUP_UPDATE = HeaderKind.REQUIRED;

    private static final Pattern PATH_VARIABLE = Pattern.compile("\\{[^}/]*}");

    private static final List<Target> TARGETS = List.of(
            // ---- RESPONSE_ONLY: 範囲外を隠す GET ----
            get("/api/v1/teams/{slug}/modules"),
            get("/api/v1/teams/{slug}/modules/catalog"),
            get("/api/v1/organizations/{slug}/modules"),
            get("/api/v1/organizations/{slug}/modules/catalog"),
            get("/api/v1/notification-type-preferences"),
            get("/api/v1/permissions"),
            get("/api/v1/teams/{slug}/permission-groups"),
            get("/api/v1/organizations/{slug}/permission-groups"),
            get("/api/v1/admin/permission-groups"),
            get("/api/v1/admin/member-permissions"),
            get("/api/v1/teams/{slug}/feature-display-policies"),
            get("/api/v1/organizations/{slug}/feature-display-policies"),
            // 陣 A4-7 T14: 横断検索。閉鎖中は範囲外の種別（SearchType#isExtendedScope）を結果・件数・種別一覧から外すので、
            // FE は応答の表示版で画面の開閉との食い違いを知り、公開フラグを取り直して検索し直す。
            // サジェスト（/search/suggestions）は範囲内の種別しか返さない（開閉で内容が変わらない）ので対象外
            get("/api/v1/search"),

            // ---- OPTIONAL: 作成・複製・割当（T3a が PermissionGroupService で照合を導入済み） ----
            wired("POST", "/api/v1/teams/{slug}/permission-groups", HeaderKind.OPTIONAL),
            wired("POST", "/api/v1/organizations/{slug}/permission-groups", HeaderKind.OPTIONAL),
            wired("POST", "/api/v1/admin/permission-groups", HeaderKind.OPTIONAL),
            wired("POST", "/api/v1/admin/permission-groups/{id}/duplicate", HeaderKind.OPTIONAL),
            wired("PUT", "/api/v1/teams/{slug}/members/{userId}/permission-groups", HeaderKind.OPTIONAL),
            wired("PUT", "/api/v1/organizations/{slug}/members/{userId}/permission-groups", HeaderKind.OPTIONAL),
            wired("PATCH", "/api/v1/admin/permission-groups/{id}/assign/{userId}", HeaderKind.OPTIONAL),
            wired("PATCH", "/api/v1/admin/permission-groups/{id}/unassign/{userId}", HeaderKind.OPTIONAL),

            // ---- OPTIONAL: 既定権限（T3a が照合を導入済み）・通知種別（T2 が導入済み）・一般機能の表示（T4 が照合を導入済み） ----
            wired("PUT", "/api/v1/admin/member-permissions", HeaderKind.OPTIONAL),
            wired("PUT", "/api/v1/notification-type-preferences", HeaderKind.OPTIONAL),
            wired("PUT", "/api/v1/teams/{slug}/feature-display-policies", HeaderKind.OPTIONAL),
            wired("PUT", "/api/v1/organizations/{slug}/feature-display-policies", HeaderKind.OPTIONAL),

            // ---- REQUIRED: 権限グループの更新（T3b＋T11。PERMISSION_GROUP_UPDATE を参照）。照合は T3a で導入済み。 ----
            wired("PATCH", "/api/v1/teams/{slug}/permission-groups/{groupId}", PERMISSION_GROUP_UPDATE),
            wired("PATCH", "/api/v1/organizations/{slug}/permission-groups/{groupId}", PERMISSION_GROUP_UPDATE),
            wired("PUT", "/api/v1/admin/permission-groups/{id}", PERMISSION_GROUP_UPDATE));

    private ExtendedScopeViewTargets() {
    }

    /** 全対象（変更不可）。 */
    public static List<Target> all() {
        return TARGETS;
    }

    /**
     * メソッドとパスのマッピング文字列から対象を引く。
     *
     * @param method      HTTP メソッド。null は対象外
     * @param pathPattern ハンドラの一致パターン（{@code HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE} や OpenAPI のパス）。null は対象外
     */
    public static Optional<Target> find(String method, String pathPattern) {
        if (method == null || pathPattern == null) {
            return Optional.empty();
        }
        String normalized = normalize(pathPattern);
        String upper = method.toUpperCase(Locale.ROOT);
        return TARGETS.stream()
                .filter(t -> t.method().equals(upper) && t.pathPattern().equals(normalized))
                .findFirst();
    }

    /** パス変数の名前の違いを吸収する（{@code /teams/{slug}} と {@code /teams/{teamSlug}} を同じ型にする）。 */
    public static String normalize(String pathPattern) {
        return PATH_VARIABLE.matcher(pathPattern).replaceAll("{}");
    }

    private static Target get(String path) {
        return new Target("GET", normalize(path), HeaderKind.RESPONSE_ONLY);
    }

    private static Target write(String method, String path, HeaderKind kind) {
        return new Target(method, normalize(path), kind);
    }

    /** 業務 Service が照合（{@code requireMatch}）を呼ぶ書き込み（matchWired=true）。 */
    private static Target wired(String method, String path, HeaderKind kind) {
        return new Target(method, normalize(path), kind, true);
    }
}
