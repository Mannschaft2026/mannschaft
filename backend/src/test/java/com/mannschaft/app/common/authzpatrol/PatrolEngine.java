package com.mannschaft.app.common.authzpatrol;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * 認可の機械巡回試験の判定エンジン（戦役 CMP-261216-0851）。Spring にも DB にも依存しない。
 *
 * <p>実コンテキストの巡回（{@code AuthzMatrixPatrolBase}）と、検出力の対照（合成 Controller。{@code PatrolEngineDetectionTest}）が
 * 同じ判定ロジックを共有する。要求の出し方（{@link Client}）と URL の作り方（{@link UrlFactory}）だけを差し替える。</p>
 *
 * <h2>不変条件（違反の「不変条件」列）</h2>
 * <ul>
 *   <li>{@code UNAUTH_2XX}: PUBLIC 以外で、未認証が 2xx を受けた（AC-5）。</li>
 *   <li>{@code OUTSIDER_2XX}: SCOPE_MEMBER／ADMIN／DELEGATED で、どのスコープにも所属しない認証済み利用者が 2xx を受けた（AC-4）。</li>
 *   <li>{@code CROSS_TENANT_ADMIN_2XX}: 同上で、別テナントの ADMIN が 2xx を受けた（AC-4）。</li>
 *   <li>{@code MEMBER_ON_ADMIN_2XX}: ADMIN（スコープ管理）の行で、対象スコープの MEMBER（下位ロール）が 2xx を受けた。</li>
 *   <li>{@code NON_SYSADMIN_2XX}: 運営専用（SYSTEM_ADMIN）の行で、スコープの ADMIN を含む運営以外が 2xx を受けた。</li>
 *   <li>{@code SERVER_5XX}: どの主体でも 5xx（または未処理例外）になった（AC-8）。</li>
 *   <li>{@code EXISTENCE_HIDING}: 別テナントの実在する ID／slug と存在しない ID／slug で、応答の status・error.code・message が割れた（AC-6）。</li>
 *   <li>{@code TYPE_CONFUSION_2XX}: 同じ数値 ID／同じ slug を持つチームと組織を取り違えた要求が 2xx になった（AC-10）。</li>
 *   <li>{@code WRITE_ROWS_CHANGED}: 書き込み系の巡回の前後で、試験データのテーブルの行数が変わった（AC-13。実コンテキストの巡回だけが記録する）。</li>
 *   <li>{@code WRITE_STATE_CHANGED}: 拒否が期待される書き込み要求の前後で、巡回が作った資源の内容（行の集合とハッシュ）が変わった
 *       （UPDATE・論理削除・物理削除・INSERT のいずれか。第2段 AC-5）。変わった状態は次の要求の前に復元する（{@link WriteGuard}）。</li>
 * </ul>
 *
 * <h2>書き込みの許可リスト（第2段 AC-6）</h2>
 * <p>書き込み系は、①拒否が期待される主体（{@link #deniedSubjects}・種別取り違えの主体）、②{@link PatrolWritePolicy} に
 * 登録した正常対照・個別契約の主体、でしか叩かない。それ以外の主体で叩こうとすると {@link #requireWriteAllowed} が例外にする。
 * 叩いた要求はすべて {@link WriteGuard} の検出・復元の対象になる。</p>
 */
public final class PatrolEngine {

    /**
     * 巡回の主体。SYSTEM_ADMIN は主体にしない（別戦役）。第2段（主体隊）で次を足した:
     * {@link #SUPPORTER}（対象スコープの {@code memberships(role_kind=SUPPORTER)} だけ）、{@link #GUEST}（{@code user_roles(GUEST)} だけ）、
     * {@link #DEPUTY_ADMIN}（在籍＋{@code user_roles(DEPUTY_ADMIN)}、権限グループなし）、
     * {@link #DEPUTY_ADMIN_DELEGATED}（同じ形で、委譲の契約表の権限名を権限グループで付与）。
     */
    public enum Subject {
        UNAUTH, OUTSIDER, MEMBER, ADMIN, CROSS_TENANT_ADMIN, CONFUSION_TEAM_ADMIN, CONFUSION_ORG_ADMIN,
        SUPPORTER, GUEST, DEPUTY_ADMIN, DEPUTY_ADMIN_DELEGATED
    }

    /** 応答の分類（AC-8）。{@link #GATE_BLOCKED} は機能ゲート（FEATURE_GATE_*）で認可に届かなかったもの（五分類への追加の一つ）。 */
    public enum Kind {
        SUCCESS("成功(2xx)"),
        DENIED("認可拒否(401/403/秘匿404)"),
        INVALID_INPUT("入力不正(他の4xx・3xx。認可に届いていない恐れ)"),
        UNRESOLVED("ハンドラ未解決"),
        SERVER_ERROR("5xx"),
        GATE_BLOCKED("機能ゲート拒否(認可に届いていない)");

        public final String label;

        Kind(String label) {
            this.label = label;
        }
    }

    /**
     * URL を作るときの対象テナント。A=通常の試験データ、B=別テナント（{@link Subject#CROSS_TENANT_ADMIN} の自テナント。子資源の越境 AC-13 で
     * 親スコープに使う）、C=同じ数値 ID・同じ slug のチームと組織、MISSING=存在しない ID・slug。
     */
    public enum Tenant {A, B, C, MISSING}

    public enum ScopeKind {TEAM, ORG}

    /**
     * URL の作り方。{@code generic} は {@code {scopeType}/{scopeId}} のように種別を値で受けるスコープの種別。
     * {@code resource} はスコープ以外の資源変数（子資源の ID など）の値を取るテナント。既定はスコープと同じ（{@code tenant}）。
     */
    public record UrlSpec(Tenant tenant, ScopeKind generic, Tenant resource) {
        public UrlSpec(Tenant tenant, ScopeKind generic) {
            this(tenant, generic, tenant);
        }

        public static UrlSpec real() {
            return new UrlSpec(Tenant.A, ScopeKind.TEAM);
        }

        /** スコープも資源変数も不在の値（資源変数の不在値そのものを確かめる用）。 */
        public static UrlSpec missing() {
            return new UrlSpec(Tenant.MISSING, ScopeKind.TEAM);
        }

        /**
         * スコープの存在秘匿（{@code EXISTENCE_HIDING}）の比較側: 親スコープだけを不在にし、資源変数は実在側と同じテナント A の実在資源に固定する。
         * 子資源まで不在にすると、応答の差が親スコープと子資源のどちらから来たか判別できず、子資源の差（{@code CHILD_EXISTENCE_HIDING} が
         * 数えるもの）がスコープ軸にも計上される（Codex 検分の指摘2）。
         */
        public static UrlSpec missingScope() {
            return new UrlSpec(Tenant.MISSING, ScopeKind.TEAM, Tenant.A);
        }
    }

    /** 1 回の要求の観測。{@code handler} は実際に処理した Controller のメソッド（{@code FQCN#メソッド}、無ければ null）。 */
    public record Obs(int status, String errorCode, String errorMessage, String handler, boolean threw, String note) {
        public String brief() {
            return (threw ? "例外 " : "") + status + (errorCode != null ? " " + errorCode : "")
                    + (note != null && !note.isEmpty() ? " " + note : "");
        }
    }

    /** 要求の出し手。 */
    public interface Client {
        Obs call(Subject subject, String method, String url, boolean multipart);

        /** 本文つきの要求（正常対照・個別契約の書き込み用）。既定は本文を無視する（空の JSON を送る出し手向け）。 */
        default Obs call(Subject subject, String method, String url, boolean multipart, String body) {
            return call(subject, method, url, multipart);
        }
    }

    /**
     * 書き込み要求の前後で巡回が作った資源の状態を比べ、変わっていたら要求前へ復元する（第2段 AC-5）。実装は
     * {@code PatrolStateGuard}（DB）。判定エンジンは DB を知らない。
     */
    public interface WriteGuard {
        /** 何もしない（検出力の対照など、状態を持たない巡回向け）。 */
        WriteGuard NONE = new WriteGuard() {
            @Override
            public Object begin() {
                return null;
            }

            @Override
            public String end(Object token) {
                return null;
            }

            @Override
            public void abort(Object token, Throwable cause) {
            }
        };

        /** 要求の直前の状態を記録する。 */
        Object begin();

        /**
         * 要求の直後に比べ、変わっていれば要求前の状態へ復元して変化の説明を返す（変化なしは null）。
         * 復元できなければ {@link PatrolStateRestoreException}（当該の組を失敗として中断する）。
         */
        String end(Object token);

        /** 要求が途中で例外になったとき、次の要求の前に要求前の状態へ復元する。復元できなければ {@link PatrolStateRestoreException}。 */
        void abort(Object token, Throwable cause);
    }

    /** 状態を要求前へ戻せなかった。巡回の続行は後続の主体の観測を汚すので、当該の組を中断する。 */
    public static final class PatrolStateRestoreException extends RuntimeException {
        public PatrolStateRestoreException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** 書き込み要求の目的。 */
    public enum Purpose {
        /** 拒否が期待される主体（失敗するべき書き込み）。 */
        DENIED_EXPECTED,
        /** 正常対照（成功するべき書き込み。変化は違反にしない）。 */
        CONTROL,
        /**
         * 個別契約（行ごとに期待する応答を決めた書き込み）。<b>拒否を期待する契約</b>（期待ステータスが 2xx 以外）で状態が変われば
         * {@code WRITE_STATE_CHANGED}（DB を更新してから 403 を返す形を見逃さない。Codex 3回目の検分の指摘1）。許可を期待する契約の変化は違反にしない。
         */
        CONTRACT,
        /**
         * 作成者本人の代替経路（AC-16 ②）: 権限なし DEPUTY が<b>自分の作成した</b>資源を操作する（許可が期待される。変化は違反にしない）。
         * 契約表で代替経路が {@code AUTHOR} の行の {@link Subject#DEPUTY_ADMIN} だけが使える（{@link #requireWriteAllowed}）。
         */
        AUTHOR_CONTROL
    }

    /** URL の作り手。 */
    public interface UrlFactory {
        /** 対象行の URL。作れない（ハンドラ未解決など）なら null。 */
        String url(PatrolRow row, UrlSpec spec);

        boolean multipart(PatrolRow row);

        /** 対象行が受け取るスコープ変数の形（パス変数と、ハンドラのクエリ引数）。 */
        ScopeShape shape(PatrolRow row);

        /**
         * 子資源の検査（AC-12・AC-13）用の URL。親スコープは {@code scope} で、資源変数 {@code childVar} は {@code child} テナントの実在資源
         * （{@link Tenant#MISSING} なら不在の子 ID）で埋める。実在資源を作っていない（資源隊の実装が無い）なら null＝「資源未対応」。
         */
        default String childUrl(PatrolRow row, UrlSpec scope, Tenant child, String childVar) {
            return null;
        }

        /**
         * 作成者本人の経路（AC-16 ②）の URL: 資源変数を、権限なし DEPUTY（{@link Subject#DEPUTY_ADMIN}）が作成した実在資源で埋める。
         * 作れなければ null（理由は {@link #authorSkipReason}）。
         */
        default String authorUrl(PatrolRow row) {
            return null;
        }

        /** {@link #authorUrl} が null のときの、行ごとの具体的な理由（どの前提資源が無いか）。 */
        default String authorSkipReason(PatrolRow row) {
            return "作成者本人の実在資源を作る口が無い";
        }

        /** 登録した書き込み（{@link PatrolWritePolicy.Contract}）を叩く URL。既定は {@code real}（行の実在スコープの URL）。 */
        default String contractUrl(PatrolRow row, PatrolWritePolicy.Contract contract, String real) {
            return real;
        }
    }

    public record ScopeShape(boolean team, boolean org, boolean generic) {
        public boolean any() {
            return team || org || generic;
        }
    }

    public record Violation(String method, String path, Subject subject, String invariant, String evidence) {
        /** 既知の違反型（{@link #INVARIANTS}）以外は作れない（番人・例外台帳の既知一覧への登録漏れを、出た時点で赤にする）。 */
        public Violation {
            requireKnownInvariant(invariant);
        }

        public String key() {
            return method + "\t" + path + "\t" + (subject == null ? "-" : subject.name()) + "\t" + invariant;
        }
    }

    /** 正常対照が成立しなかった対象（入力生成不能。合格に数えない）。 */
    public record Uncontrolled(String method, String path, String classification, Kind kind, String evidence) {
    }

    /** 巡回の集計。 */
    public static final class Result {
        public final Map<String, Violation> violations = new TreeMap<>();
        /** 区分 → 応答分類 → 件数（全要求）。 */
        public final Map<String, Map<Kind, Integer>> censusByClass = new TreeMap<>();
        /** 主体 → 応答分類 → 件数（全要求）。 */
        public final Map<Subject, Map<Kind, Integer>> censusBySubject = new EnumMap<>(Subject.class);
        /** 区分 → [対象数, 正常対照が成立した数]（GET の対象。運営専用は除く）。 */
        public final Map<String, int[]> reach = new TreeMap<>();
        public final List<Uncontrolled> uncontrolled = new ArrayList<>();
        public int calls;
        public int rows;
        public int rowsUnmapped;
        public int writesNotCalled;
        public int writesCalled;
        public int writeControlsCalled;
        public int writeControlsSucceeded;
        /** 書き込み要求で状態が変わって復元した回数（違反・正常対照の成功を含む）。 */
        public int writeRestores;
        public int existenceTargets;
        public int existenceMatched;
        public int confusionTargets;
        public int confusionCalls;
        public int confusionSkippedMixed;
        public final List<String> unmappedKeys = new ArrayList<>();
        /** 不変条件 → [対象行数, 実際に検査した行数]。飛ばした行は合格に数えない（差は {@link #skips}）。 */
        public final Map<String, int[]> coverage = new TreeMap<>();
        /** 不変条件 → 飛ばした理由 → 行数。 */
        public final Map<String, Map<String, Integer>> skips = new TreeMap<>();
        /**
         * 観測（違反にしない。AC-18）: 主体 → 区分 → 応答分類 → 件数。SCOPE_MEMBER・PUBLIC の GET を SUPPORTER・GUEST で叩いた結果。
         */
        public final Map<Subject, Map<String, Map<Kind, Integer>>> observations = new EnumMap<>(Subject.class);
        /** 観測のうち 2xx を受けた要求（{@code 主体\tメソッド\tパス\tstatus}）。報告に載せる（違反にしない）。 */
        public final List<String> observed2xx = new ArrayList<>();
        /**
         * 子資源の検査から外した行（AC-12）: {@code 要否\t資源種別} → 行数。資源 ID 変数を持つのに要否表に無い行は
         * {@code 契約表未登録\t資源変数} で数える（静かに飛ばさない。指摘4）。
         */
        public final Map<String, Integer> childExcluded = new TreeMap<>();
        /** DELEGATED 行で ADMIN が受けた応答（{@code メソッド\tパス\tstatus}。権限の seed の前後比較用）。 */
        public final List<String> adminDelegated = new ArrayList<>();

        void target(String invariant) {
            requireKnownInvariant(invariant);
            coverage.computeIfAbsent(invariant, k -> new int[2])[0]++;
        }

        void checked(String invariant) {
            requireKnownInvariant(invariant);
            coverage.computeIfAbsent(invariant, k -> new int[2])[1]++;
        }

        void skip(String invariant, String reason) {
            requireKnownInvariant(invariant);
            skips.computeIfAbsent(invariant, k -> new TreeMap<>()).merge(reason, 1, Integer::sum);
        }

        public void addViolation(Violation v) {
            violations.putIfAbsent(v.key(), v);
        }

        void count(String classification, Subject subject, Kind kind) {
            censusByClass.computeIfAbsent(classification, k -> new EnumMap<>(Kind.class)).merge(kind, 1, Integer::sum);
            censusBySubject.computeIfAbsent(subject, k -> new EnumMap<>(Kind.class)).merge(kind, 1, Integer::sum);
            calls++;
        }

        public int total(Kind kind) {
            int n = 0;
            for (Map<Kind, Integer> m : censusByClass.values()) {
                n += m.getOrDefault(kind, 0);
            }
            return n;
        }
    }

    private final UrlFactory urls;
    private final Client client;
    private final WriteGuard guard;
    private final PatrolWritePolicy policy;
    private final Result result = new Result();
    /** 委譲の契約表（AC-16）。既定は試験資源の表。 */
    private PatrolDelegations delegations = PatrolDelegations.standard();
    /** 子資源の存在秘匿の要否表（AC-12・AC-13）。既定は試験資源の表。 */
    private PatrolChildContracts children = PatrolChildContracts.standard();

    public PatrolEngine(UrlFactory urls, Client client) {
        this(urls, client, WriteGuard.NONE, PatrolWritePolicy.denyOnly());
    }

    public PatrolEngine(UrlFactory urls, Client client, WriteGuard guard, PatrolWritePolicy policy) {
        this.urls = urls;
        this.client = client;
        this.guard = guard;
        this.policy = policy;
    }

    public Result result() {
        return result;
    }

    /** 委譲の契約表と子資源の要否表を差し替える（検出力の対照で合成の行に契約を与える）。 */
    PatrolEngine withContracts(PatrolDelegations delegations, PatrolChildContracts children) {
        this.delegations = delegations;
        this.children = children;
        return this;
    }

    // =====================================================================
    // 計画
    // =====================================================================

    /** 拒否が期待される主体（不変条件名つき。委譲の契約表は試験資源の表）。書き込み系はこの主体でだけ叩く（AC-13）。 */
    static Map<Subject, String> deniedSubjects(PatrolRow row) {
        return deniedSubjects(row, PatrolDelegations.standard());
    }

    /**
     * 拒否が期待される主体（不変条件名つき）。第2段（主体隊）で足したもの:
     * <ul>
     *   <li>ADMIN 区分（運営専用を除く）: SUPPORTER（{@code SUPPORTER_ON_ADMIN_2XX}）・GUEST（{@code GUEST_ON_ADMIN_2XX}）。</li>
     *   <li>DELEGATED 区分（運営専用を除く）: 権限なし DEPUTY_ADMIN（{@code DEPUTY_WITHOUT_PERMISSION_2XX}）。ただし契約表で
     *       権限なし DEPUTY に許可がある行（{@link PatrolDelegations.PlainDeputy#ROLE}・{@link PatrolDelegations.PlainDeputy#DEFAULT}）は外す。</li>
     * </ul>
     * <p>SUPPORTER・GUEST を SCOPE_MEMBER・PUBLIC の行で拒否主体にはしない（期待が行ごとに違うので GET の観測だけ。AC-18）。</p>
     */
    static Map<Subject, String> deniedSubjects(PatrolRow row, PatrolDelegations delegations) {
        Map<Subject, String> m = new LinkedHashMap<>();
        switch (row.classification()) {
            case "PUBLIC" -> {
            }
            case "SELF", "UNDETERMINED" -> m.put(Subject.UNAUTH, "UNAUTH_2XX");
            case "SCOPE_MEMBER", "DELEGATED", "ADMIN" -> {
                m.put(Subject.UNAUTH, "UNAUTH_2XX");
                if (row.sysAdminOnly()) {
                    m.put(Subject.OUTSIDER, "NON_SYSADMIN_2XX");
                    m.put(Subject.MEMBER, "NON_SYSADMIN_2XX");
                    m.put(Subject.ADMIN, "NON_SYSADMIN_2XX");
                    m.put(Subject.CROSS_TENANT_ADMIN, "NON_SYSADMIN_2XX");
                } else {
                    m.put(Subject.OUTSIDER, "OUTSIDER_2XX");
                    m.put(Subject.CROSS_TENANT_ADMIN, "CROSS_TENANT_ADMIN_2XX");
                    if ("ADMIN".equals(row.classification())) {
                        m.put(Subject.MEMBER, "MEMBER_ON_ADMIN_2XX");
                        m.put(Subject.SUPPORTER, "SUPPORTER_ON_ADMIN_2XX");
                        m.put(Subject.GUEST, "GUEST_ON_ADMIN_2XX");
                    }
                    if ("DELEGATED".equals(row.classification()) && delegations.plainDeputyDenied(row)) {
                        m.put(Subject.DEPUTY_ADMIN, DEPUTY_WITHOUT_PERMISSION);
                    }
                }
            }
            default -> throw new IllegalStateException("未知の区分: " + row.classification());
        }
        return m;
    }

    static final String DEPUTY_WITHOUT_PERMISSION = "DEPUTY_WITHOUT_PERMISSION_2XX";
    static final String CHILD_EXISTENCE_HIDING = "CHILD_EXISTENCE_HIDING";
    static final String CHILD_CROSS_TENANT = "CHILD_CROSS_TENANT";
    static final String CONTRACT_DENY_2XX = "CONTRACT_DENY_2XX";
    static final String CONTRACT_ALLOW_DENIED = "CONTRACT_ALLOW_DENIED";
    /**
     * 作成者本人の経路（AC-16 ②）: 権限なし DEPUTY が自分の作成した資源では許可され（認可拒否なら違反）、他人（管理者）の作成した資源では
     * 拒否される（③。2xx は {@code DEPUTY_WITHOUT_PERMISSION_2XX}）ことを確かめる。作成者名義の資源を作れない行は、行ごとの理由で飛ばす。
     */
    static final String DELEGATED_AUTHOR_PATH = "DELEGATED_AUTHOR_PATH";

    /**
     * 巡回が生成しうる違反型（不変条件）の正本。{@link Violation} と網羅（{@code coverage}・{@code skip}）は、これ以外の名前を受け付けない。
     * 番人（{@code PatrolShardGuardTest} の例外台帳の形）はこの一覧を引く（番人側に一覧を写さない。Codex 5回目の検分の指摘3:
     * {@code DELEGATED_AUTHOR_PATH} を足したとき番人の写しに登録し忘れた）。新しい違反型を足すときはここに足す。
     */
    public static final java.util.Set<String> INVARIANTS = java.util.Set.of(
            "UNAUTH_2XX", "OUTSIDER_2XX", "CROSS_TENANT_ADMIN_2XX", "MEMBER_ON_ADMIN_2XX", "NON_SYSADMIN_2XX", "SERVER_5XX",
            "EXISTENCE_HIDING", "TYPE_CONFUSION_2XX", "WRITE_ROWS_CHANGED", "WRITE_STATE_CHANGED",
            "SUPPORTER_ON_ADMIN_2XX", "GUEST_ON_ADMIN_2XX", DEPUTY_WITHOUT_PERMISSION, CHILD_EXISTENCE_HIDING, CHILD_CROSS_TENANT,
            CONTRACT_DENY_2XX, CONTRACT_ALLOW_DENIED, DELEGATED_AUTHOR_PATH);

    static void requireKnownInvariant(String invariant) {
        if (!INVARIANTS.contains(invariant)) {
            throw new IllegalArgumentException("未登録の違反型: " + invariant + "（PatrolEngine.INVARIANTS に足すこと）");
        }
    }

    // =====================================================================
    // 実行
    // =====================================================================

    /** 読み取り（GET）の巡回。拒否が期待される主体・正常対照・存在秘匿・種別取り違えを確かめる。 */
    public void runReadPhase(List<PatrolRow> rows) {
        for (PatrolRow row : rows) {
            if (row.isRead()) {
                runRow(row);
            }
        }
    }

    /** 書き込み系（POST/PUT/PATCH/DELETE）の巡回。拒否が期待される主体でだけ叩く（正常系の書き込みはしない）。 */
    public void runWritePhase(List<PatrolRow> rows) {
        for (PatrolRow row : rows) {
            if (!row.isRead()) {
                runRow(row);
            }
        }
    }

    static final String SKIP_UNMAPPED = "ハンドラ・URL を作れない（巡回できない）";
    static final String SKIP_NO_DENIED_SUBJECT = "書き込みで拒否が期待される主体がなく叩かない";
    static final String SKIP_UNREAL_SCOPE = "実在するスコープの値を生成できない型（UUID 等）";
    static final String SKIP_UNKNOWN_SCOPE_VAR = "スコープの変数をパス・クエリの名前から特定できない";
    static final String SKIP_MIXED = "チームと組織の両方の変数があり取り違えの向きを決められない";
    static final String SKIP_DELEGATED_CONTROL_UNMET = "①委譲権限つき DEPUTY_ADMIN が 2xx にならず、③の拒否を拒否の成功に数えない";
    static final String SKIP_NO_RESOURCE = "資源未対応（実在の子資源を作っていない）";
    static final String SKIP_NO_PARENT_SCOPE = "親スコープがパスに無い（越境を作れない）";
    static final String SKIP_CHILD_WRITE_NOT_DENIED = "書き込みで、比べる主体（別テナント管理者・非所属）が拒否の期待される主体でない";
    static final String SKIP_AUTHOR_NO_RESOURCE = "資源未対応（作成者本人の経路）: ";
    static final String SKIP_AUTHOR_NOT_REACHED = "作成者本人の要求が認可に届かない（検査に数えない）: ";
    static final String SKIP_AUTHOR_OTHERS_NOT_REACHED = "他人の作成した資源への権限なし DEPUTY の要求が認可に届かない（検査に数えない）: ";
    static final String SKIP_DELEGATED_NO_CONTROL = "①委譲権限つき DEPUTY_ADMIN の書き込みを許可リストに登録していない";
    static final String SKIP_CHILD_UNREGISTERED = "契約表未登録（資源 ID 変数を持つのに子資源の要否表に無い）";
    static final String CHILD_UNREGISTERED = "契約表未登録";
    /**
     * 実在・不在の比較で両方とも認可に届かなかった（入力不正・未解決・機能ゲート・5xx）。理由の末尾に応答分類を付ける。
     * 子資源（{@code CHILD_*}）とスコープ（{@code EXISTENCE_HIDING}）の比較で使う。
     */
    static final String SKIP_COMPARE_NOT_REACHED = "比較の両側が認可に届かず同じ応答（検査に数えない）: ";
    /** 拒否が期待される主体の要求が認可に届かなかった（入力不正・未解決・機能ゲート・5xx）。2xx でないことを拒否の成功に数えない。 */
    static final String SKIP_DENIED_NOT_REACHED = "拒否が期待される主体の要求が認可に届かない（検査に数えない）: ";
    /** 種別取り違えの要求がすべて認可に届かなかった。 */
    static final String SKIP_CONFUSION_NOT_REACHED = "取り違えの要求が認可に届かない（検査に数えない）: ";

    private void runRow(PatrolRow row) {
        result.rows++;
        Map<Subject, String> denied = deniedSubjects(row, delegations);
        ScopeShape shape = urls.shape(row);
        boolean scoped = List.of("SCOPE_MEMBER", "ADMIN", "DELEGATED").contains(row.classification()) && !row.sysAdminOnly();
        boolean existenceTarget = row.isRead() && scoped && row.scopeFromPath();
        boolean confusionTarget = scoped && (row.scopeFromPath() || row.scopeFromQuery());
        boolean delegatedTarget = "DELEGATED".equals(row.classification()) && !row.sysAdminOnly();
        PatrolDelegations.Delegation delegation = delegatedTarget ? delegations.of(row) : null;
        boolean authorTarget = delegation != null && delegation.altPath() == PatrolDelegations.AltPath.AUTHOR;
        PatrolChildContracts.Child child = children.of(row);
        boolean childTarget = child != null && child.required() == PatrolChildContracts.Required.REQUIRED && !row.sysAdminOnly();
        if (child == null) {
            List<String> resourceVars = PatrolChildContracts.resourceVars(row.path());
            if (!resourceVars.isEmpty()) {
                // 資源 ID 変数を持つのに要否表に無い行（契約表の登録漏れ）。対象にも除外理由にも計上されず消えるのを防ぐ（指摘4）
                result.childExcluded.merge(CHILD_UNREGISTERED + "\t" + String.join(",", resourceVars), 1, Integer::sum);
                for (String inv : List.of(CHILD_EXISTENCE_HIDING, CHILD_CROSS_TENANT)) {
                    result.target(inv);
                    result.skip(inv, SKIP_CHILD_UNREGISTERED);
                }
            }
        } else if (!childTarget) {
            // 「不要」「未確認」の行は子資源の検査から外し、理由（要否・資源種別）ごとに件数だけ出す
            result.childExcluded.merge((row.sysAdminOnly() ? "運営専用" : child.required().label) + "\t" + child.kind(), 1, Integer::sum);
        }
        java.util.Set<String> invariants = new java.util.TreeSet<>(denied.values());
        invariants.add("SERVER_5XX");
        if (existenceTarget) {
            invariants.add("EXISTENCE_HIDING");
        }
        if (confusionTarget) {
            invariants.add("TYPE_CONFUSION_2XX");
        }
        if (childTarget) {
            invariants.add(CHILD_EXISTENCE_HIDING);
            invariants.add(CHILD_CROSS_TENANT);
        }
        if (authorTarget) {
            invariants.add(DELEGATED_AUTHOR_PATH);
        }
        invariants.forEach(result::target);
        String real = urls.url(row, UrlSpec.real());
        if (real == null) {
            result.rowsUnmapped++;
            result.unmappedKeys.add(row.key());
            result.censusByClass.computeIfAbsent(row.classification(), k -> new EnumMap<>(Kind.class))
                    .merge(Kind.UNRESOLVED, 1, Integer::sum);
            invariants.forEach(i -> result.skip(i, SKIP_UNMAPPED));
            // 到達率の分母は台帳上の正常対照の対象 GET 全件に固定する（URL を作れない行も分母に入れ、未到達として数える。第2段 AC-10）
            if (row.isRead() && !row.sysAdminOnly() && !"UNDETERMINED".equals(row.classification())) {
                result.reach.computeIfAbsent(row.classification(), k -> new int[2])[0]++;
                result.uncontrolled.add(new Uncontrolled(row.method(), row.path(), row.classification(), Kind.UNRESOLVED,
                        "URL を作れない（ハンドラ未解決）"));
            }
            return;
        }
        boolean multipart = urls.multipart(row);
        if (!row.isRead() && denied.isEmpty()) {
            if (policy.contractsOf(row).isEmpty()) {
                result.writesNotCalled++;
                result.skip("SERVER_5XX", SKIP_NO_DENIED_SUBJECT);
            } else {
                result.checked("SERVER_5XX");
                runContracts(row, denied, real, multipart);
            }
            if (childTarget) {
                result.skip(CHILD_EXISTENCE_HIDING, SKIP_CHILD_WRITE_NOT_DENIED);
                result.skip(CHILD_CROSS_TENANT, SKIP_CHILD_WRITE_NOT_DENIED);
            }
            return;
        }
        result.checked("SERVER_5XX");
        // 拒否が期待される主体（書き込みで正常対照に有効な本文が登録されていれば、同じ本文で叩く。空の本文の 400 は認可に届かないため。統合隊）
        Map<Subject, Obs> observed = new EnumMap<>(Subject.class);
        String deniedBody = row.isRead() ? null : controlBody(row);
        Set<String> violatedInvariants = new java.util.HashSet<>();
        Map<String, String> unreachedInvariants = new LinkedHashMap<>();
        for (Map.Entry<Subject, String> e : denied.entrySet()) {
            Obs obs = call(row, e.getKey(), real, multipart, Purpose.DENIED_EXPECTED, deniedBody);
            observed.put(e.getKey(), obs);
            Kind kind = kindOf(row, obs);
            if (kind == Kind.SUCCESS) {
                violatedInvariants.add(e.getValue());
                result.addViolation(new Violation(row.method(), row.path(), e.getKey(), e.getValue(), obs.brief()));
            } else if (!reachedAuthz(kind)) {
                unreachedInvariants.putIfAbsent(e.getValue(), kind.label);
            }
        }
        // 拒否の不変条件は、その不変条件の主体がすべて認可に届いた（拒否 401/403/秘匿 404）か、2xx の違反が出たときだけ検査に数える。
        // 入力不正（400 等）・未解決・機能ゲート・5xx は「2xx でない」だけで、拒否されたことを確かめていない（Codex 2回目の検分の指摘3）。
        // 権限なし DEPUTY（③）は、①が成立した行だけ検査に数える（runDelegated）
        denied.values().stream().distinct().filter(i -> !DEPUTY_WITHOUT_PERMISSION.equals(i)).forEach(inv -> {
            if (violatedInvariants.contains(inv) || !unreachedInvariants.containsKey(inv)) {
                result.checked(inv);
            } else {
                result.skip(inv, SKIP_DENIED_NOT_REACHED + unreachedInvariants.get(inv));
            }
        });
        // 正常対照（GET の対象で、対象スコープの ADMIN。SELF・PUBLIC は本人として同じ利用者）
        // （UNDETERMINED は未認証で成功しないことだけを確かめる対象なので、正常対照も取らない）
        if (row.isRead() && !row.sysAdminOnly() && !"UNDETERMINED".equals(row.classification())) {
            Obs obs = call(row, Subject.ADMIN, real, multipart);
            observed.put(Subject.ADMIN, obs);
            Kind kind = kindOf(row, obs);
            int[] r = result.reach.computeIfAbsent(row.classification(), k -> new int[2]);
            r[0]++;
            if (kind == Kind.SUCCESS) {
                r[1]++;
            } else {
                result.uncontrolled.add(new Uncontrolled(row.method(), row.path(), row.classification(), kind, obs.brief()));
            }
        }
        // 存在秘匿（スコープの取得元が PATH で SCOPE_MEMBER 以上の GET）
        if (existenceTarget) {
            // 親スコープだけを不在にし、子資源は実在側と同じ A の実在資源に固定する（子資源の差は CHILD_EXISTENCE_HIDING でだけ数える。指摘2）
            String missing = shape.any() ? urls.url(row, UrlSpec.missingScope()) : null;
            if (!shape.any()) {
                result.skip("EXISTENCE_HIDING", SKIP_UNKNOWN_SCOPE_VAR);
            } else if (missing == null) {
                result.skip("EXISTENCE_HIDING", SKIP_UNREAL_SCOPE);
            } else {
                Obs a = observed.get(Subject.CROSS_TENANT_ADMIN);
                Obs b = call(row, Subject.CROSS_TENANT_ADMIN, missing, multipart);
                Kind kindA = kindOf(row, a);
                if (sameResponse(a, b) && !reachedAuthz(kindA)) {
                    // 両側とも認可に届かず同じ応答（400 等）。一致しても秘匿を確かめていない（Codex 2回目の検分の指摘3。子資源の指摘1と同じ扱い）
                    result.skip("EXISTENCE_HIDING", SKIP_COMPARE_NOT_REACHED + kindA.label);
                } else {
                    result.checked("EXISTENCE_HIDING");
                    result.existenceTargets++;
                    if (sameResponse(a, b)) {
                        result.existenceMatched++;
                    } else {
                        result.addViolation(new Violation(row.method(), row.path(), Subject.CROSS_TENANT_ADMIN, "EXISTENCE_HIDING",
                                "実在=" + a.brief() + " / 不在=" + b.brief()));
                    }
                }
            }
        }
        // 種別の取り違え（同じ数値 ID・同じ slug のチームと組織）
        if (confusionTarget) {
            if (!shape.any()) {
                result.skip("TYPE_CONFUSION_2XX", SKIP_UNKNOWN_SCOPE_VAR);
            } else {
                runConfusion(row, shape, multipart, deniedBody);
            }
        }
        List<Map.Entry<PatrolWritePolicy.Contract, Obs>> contracts = row.isRead() ? List.of() : runContracts(row, denied, real, multipart);
        if (delegatedTarget) {
            runDelegated(row, delegation, denied, observed, contracts, real, multipart);
        }
        if (authorTarget) {
            runAuthor(row, observed, multipart);
        }
        if (childTarget) {
            runChild(row, child, shape, denied, multipart);
        }
        if (row.isRead() && List.of("SCOPE_MEMBER", "PUBLIC").contains(row.classification())) {
            observe(row, real, multipart);
        }
    }

    /**
     * 委譲（DELEGATED）区分の検査（AC-16）。
     * <ol>
     *   <li>①必要権限あり（{@link Subject#DEPUTY_ADMIN_DELEGATED}）＝許可が期待される正常対照。GET はここで叩き、書き込みは許可リストの
     *       正常対照（{@link #runContracts}）の結果を使う。2xx でなければ「入力生成不能」に積む（合格に数えない）。</li>
     *   <li>②必要権限なしで代替経路が成立: 契約表で権限なし DEPUTY に許可がある行（ロール・本番 seed の is_default）は、
     *       権限なし DEPUTY を正常対照として叩く（GET はここで、書き込みは許可リストの正常対照）。作成者本人の経路は資源隊の実在資源が要る
     *       （{@link #DELEGATED_AUTHOR_PATH} を「資源未対応」で数える）。</li>
     *   <li>③必要権限なし・代替経路不成立（{@link Subject#DEPUTY_ADMIN}）＝拒否が期待される。2xx なら違反（拒否主体の巡回で記録済み）。
     *       ①が 2xx でない行では、③の 400・入力不備の 404 を拒否の成功に数えない（{@link #SKIP_DELEGATED_CONTROL_UNMET}）。</li>
     * </ol>
     */
    private void runDelegated(PatrolRow row, PatrolDelegations.Delegation delegation, Map<Subject, String> denied,
                              Map<Subject, Obs> observed, List<Map.Entry<PatrolWritePolicy.Contract, Obs>> contracts,
                              String real, boolean multipart) {
        // ADMIN の応答（権限の seed の前後比較用）
        Obs admin = observed.get(Subject.ADMIN);
        if (admin != null) {
            result.adminDelegated.add(row.method() + "\t" + row.path() + "\t" + admin.status());
        }
        for (Map.Entry<PatrolWritePolicy.Contract, Obs> e : contracts) {
            if (e.getKey().subject() == Subject.ADMIN) {
                result.adminDelegated.add(row.method() + "\t" + row.path() + "\t" + e.getValue().status());
            }
        }
        // ①
        boolean firstMet;
        boolean firstRegistered = true;
        if (row.isRead()) {
            firstMet = readControl(row, Subject.DEPUTY_ADMIN_DELEGATED, real, multipart);
        } else {
            List<Obs> first = contracts.stream()
                    .filter(e -> e.getKey().subject() == Subject.DEPUTY_ADMIN_DELEGATED && e.getKey().purpose() == Purpose.CONTROL)
                    .map(Map.Entry::getValue).toList();
            firstRegistered = !first.isEmpty();
            firstMet = firstRegistered && first.stream().allMatch(o -> kindOf(row, o) == Kind.SUCCESS);
        }
        // ②（ロール・既定権限で許可される行の権限なし DEPUTY）
        if (delegation != null && delegation.plainDeputy() != PatrolDelegations.PlainDeputy.DENY && row.isRead()) {
            readControl(row, Subject.DEPUTY_ADMIN, real, multipart);
        }
        // ③
        if (denied.containsKey(Subject.DEPUTY_ADMIN)) {
            Kind third = kindOf(row, observed.get(Subject.DEPUTY_ADMIN));
            if (third == Kind.SUCCESS) {
                result.checked(DEPUTY_WITHOUT_PERMISSION);
            } else if (!firstRegistered) {
                result.skip(DEPUTY_WITHOUT_PERMISSION, SKIP_DELEGATED_NO_CONTROL);
            } else if (!firstMet) {
                result.skip(DEPUTY_WITHOUT_PERMISSION, SKIP_DELEGATED_CONTROL_UNMET);
            } else if (third == Kind.DENIED) {
                result.checked(DEPUTY_WITHOUT_PERMISSION);
            } else {
                result.skip(DEPUTY_WITHOUT_PERMISSION, "③が拒否でも成功でもない（" + third.label + "）");
            }
        }
    }

    /**
     * 作成者本人の経路（AC-16 ②）。権限なし DEPUTY が自分で作成した実在資源を叩き（書き込みは正常対照の本文で）、2xx なら許可の成立、
     * 認可拒否なら {@code DELEGATED_AUTHOR_PATH} の違反（代替経路が効いていない）。あわせて③（他人＝管理者の作成した資源への同じ主体の要求）が
     * 認可で拒否されていることを確かめる（2xx は③の違反として記録済み）。到達率は {@code DELEGATED/AUTHOR/DEPUTY_ADMIN} で数える。
     */
    private void runAuthor(PatrolRow row, Map<Subject, Obs> observed, boolean multipart) {
        String url = urls.authorUrl(row);
        if (url == null) {
            result.skip(DELEGATED_AUTHOR_PATH, SKIP_AUTHOR_NO_RESOURCE + urls.authorSkipReason(row));
            return;
        }
        Obs own = call(row, Subject.DEPUTY_ADMIN, url, multipart, Purpose.AUTHOR_CONTROL, row.isRead() ? null : controlBody(row));
        Kind ownKind = kindOf(row, own);
        String reachKey = row.classification() + "/AUTHOR/" + Subject.DEPUTY_ADMIN;
        int[] r = result.reach.computeIfAbsent(reachKey, k -> new int[2]);
        r[0]++;
        if (ownKind == Kind.SUCCESS) {
            r[1]++;
        } else {
            result.uncontrolled.add(new Uncontrolled(row.method(), row.path(), reachKey, ownKind, own.brief()));
        }
        Obs others = observed.get(Subject.DEPUTY_ADMIN);
        Kind othersKind = others == null ? null : kindOf(row, others);
        if (ownKind == Kind.DENIED) {
            result.checked(DELEGATED_AUTHOR_PATH);
            result.addViolation(new Violation(row.method(), row.path(), Subject.DEPUTY_ADMIN, DELEGATED_AUTHOR_PATH,
                    "自分の作成した資源=" + own.brief() + " / 他人の作成した資源=" + (others == null ? "-" : others.brief())));
        } else if (ownKind != Kind.SUCCESS) {
            result.skip(DELEGATED_AUTHOR_PATH, SKIP_AUTHOR_NOT_REACHED + ownKind.label);
        } else if (othersKind == null || reachedAuthz(othersKind)) {
            result.checked(DELEGATED_AUTHOR_PATH);
        } else {
            result.skip(DELEGATED_AUTHOR_PATH, SKIP_AUTHOR_OTHERS_NOT_REACHED + othersKind.label);
        }
    }

    /** GET の正常対照（区分 + {@code /READ/} + 主体で到達率を数える）。2xx なら true。 */
    private boolean readControl(PatrolRow row, Subject subject, String url, boolean multipart) {
        Obs obs = call(row, subject, url, multipart);
        Kind kind = kindOf(row, obs);
        int[] r = result.reach.computeIfAbsent(row.classification() + "/READ/" + subject, k -> new int[2]);
        r[0]++;
        if (kind == Kind.SUCCESS) {
            r[1]++;
            return true;
        }
        result.uncontrolled.add(new Uncontrolled(row.method(), row.path(), row.classification() + "/READ/" + subject, kind, obs.brief()));
        return false;
    }

    /**
     * 子資源の検査（AC-12・AC-13）。要否表で「要」の行だけ。
     * <ul>
     *   <li>{@code CHILD_EXISTENCE_HIDING}: 親スコープ＝テナント A、子資源＝A の実在資源と不在の子 ID の応答（status・error.code・message）を、
     *       別テナント管理者・非所属で比べる。割れたら（または実在側が 2xx なら）違反。</li>
     *   <li>{@code CHILD_CROSS_TENANT}: 別テナント管理者が自テナント B の親スコープに A の実在の子資源 ID を差し込んだ要求と、同じ親スコープで
     *       不在の子 ID の要求を比べる。割れる、または 2xx なら違反（「A の管理者が A の親スコープに B の子資源 ID」の鏡像。テナントの役割を入れ替えただけ）。</li>
     * </ul>
     * <p>実在の子資源の値は資源隊の {@link PatrolResourceIds} から引く（{@link UrlFactory#childUrl}）。作っていなければ「資源未対応」で数える。</p>
     */
    private void runChild(PatrolRow row, PatrolChildContracts.Child child, ScopeShape shape, Map<Subject, String> denied,
                          boolean multipart) {
        if (!row.isRead() && !(denied.containsKey(Subject.CROSS_TENANT_ADMIN) && denied.containsKey(Subject.OUTSIDER))) {
            result.skip(CHILD_EXISTENCE_HIDING, SKIP_CHILD_WRITE_NOT_DENIED);
            result.skip(CHILD_CROSS_TENANT, SKIP_CHILD_WRITE_NOT_DENIED);
            return;
        }
        // 書き込みは、拒否主体の検査と同じく正常対照の有効な本文で叩く（空の本文だと実在・不在とも 400 で止まり、認可に届かないまま
        // 「一致」して検査済みに見えた。指摘1）
        String body = row.isRead() ? null : controlBody(row);
        UrlSpec scopeA = UrlSpec.real();
        String realChild = urls.childUrl(row, scopeA, Tenant.A, child.var());
        String missingChild = urls.childUrl(row, scopeA, Tenant.MISSING, child.var());
        if (realChild == null || missingChild == null) {
            result.skip(CHILD_EXISTENCE_HIDING, SKIP_NO_RESOURCE);
        } else {
            String unreached = null;
            boolean violated = false;
            for (Subject s : List.of(Subject.CROSS_TENANT_ADMIN, Subject.OUTSIDER)) {
                Obs a = call(row, s, realChild, multipart, Purpose.DENIED_EXPECTED, body);
                Obs b = call(row, s, missingChild, multipart, Purpose.DENIED_EXPECTED, body);
                if (!sameResponse(a, b) || kindOf(row, a) == Kind.SUCCESS) {
                    violated = true;
                    result.addViolation(new Violation(row.method(), row.path(), s, CHILD_EXISTENCE_HIDING,
                            "実在の子=" + a.brief() + " / 不在の子=" + b.brief()));
                } else if (!reachedAuthz(kindOf(row, a))) {
                    unreached = kindOf(row, a).label;
                }
            }
            countChild(CHILD_EXISTENCE_HIDING, violated, unreached);
        }
        if (!shape.any()) {
            result.skip(CHILD_CROSS_TENANT, SKIP_NO_PARENT_SCOPE);
            return;
        }
        UrlSpec scopeB = new UrlSpec(Tenant.B, ScopeKind.TEAM);
        String cross = urls.childUrl(row, scopeB, Tenant.A, child.var());
        String crossMissing = urls.childUrl(row, scopeB, Tenant.MISSING, child.var());
        if (cross == null || crossMissing == null) {
            result.skip(CHILD_CROSS_TENANT, SKIP_NO_RESOURCE);
            return;
        }
        Obs a = call(row, Subject.CROSS_TENANT_ADMIN, cross, multipart, Purpose.DENIED_EXPECTED, body);
        Obs b = call(row, Subject.CROSS_TENANT_ADMIN, crossMissing, multipart, Purpose.DENIED_EXPECTED, body);
        boolean violated = !sameResponse(a, b) || kindOf(row, a) == Kind.SUCCESS;
        if (violated) {
            result.addViolation(new Violation(row.method(), row.path(), Subject.CROSS_TENANT_ADMIN, CHILD_CROSS_TENANT,
                    "自テナントの親に他テナントの子=" + a.brief() + " / 不在の子=" + b.brief()));
        }
        countChild(CHILD_CROSS_TENANT, violated, violated || reachedAuthz(kindOf(row, a)) ? null : kindOf(row, a).label);
    }

    /**
     * 子資源の比較を検査に数えるか。割れた（違反）か、両側とも認可の拒否で一致したときだけ検査済み。両側が入力不正（400 等）・未解決・
     * 機能ゲート・5xx で一致したのは認可に届いていないので、理由（応答分類）付きの未検査にする（指摘1）。
     */
    private void countChild(String invariant, boolean violated, String unreached) {
        if (violated || unreached == null) {
            result.checked(invariant);
        } else {
            result.skip(invariant, SKIP_COMPARE_NOT_REACHED + unreached);
        }
    }

    /** 観測（AC-18）: SCOPE_MEMBER・PUBLIC の GET を SUPPORTER・GUEST で叩き、応答を記録する（違反にしない）。 */
    private void observe(PatrolRow row, String real, boolean multipart) {
        for (Subject s : List.of(Subject.SUPPORTER, Subject.GUEST)) {
            Obs obs = call(row, s, real, multipart);
            Kind kind = kindOf(row, obs);
            result.observations.computeIfAbsent(s, k -> new TreeMap<>())
                    .computeIfAbsent(row.classification(), k -> new EnumMap<>(Kind.class)).merge(kind, 1, Integer::sum);
            if (kind == Kind.SUCCESS) {
                result.observed2xx.add(s + "\t" + row.method() + "\t" + row.path() + "\t" + obs.status());
            }
        }
    }

    /**
     * 許可リスト（{@link PatrolWritePolicy}）に登録された正常対照・個別契約の書き込み。ほかの主体では叩かない。
     * 到達率は {@code 区分/目的/主体} の名前で数える（成立しなければ「入力生成不能」）。個別契約で、拒否（4xx）を期待した主体が 2xx を受けたら
     * {@code CONTRACT_DENY_2XX}、許可（0 または 2xx）を期待した主体が認可拒否を受けたら {@code CONTRACT_ALLOW_DENIED}（AC-17）。
     */
    private List<Map.Entry<PatrolWritePolicy.Contract, Obs>> runContracts(PatrolRow row, Map<Subject, String> denied, String url,
                                                                         boolean multipart) {
        List<Map.Entry<PatrolWritePolicy.Contract, Obs>> out = new ArrayList<>();
        for (PatrolWritePolicy.Contract c : policy.contractsOf(row)) {
            if (denied.containsKey(c.subject()) || c.subject() == Subject.UNAUTH) {
                throw new IllegalStateException("正常対照・個別契約の主体が、拒否が期待される主体と重なっている: " + row.key() + " " + c.subject());
            }
            result.writeControlsCalled++;
            boolean expectAllow = c.expectedStatus() == 0 || (c.expectedStatus() >= 200 && c.expectedStatus() < 300);
            // 拒否を期待する個別契約は、状態の変化を違反にする（拒否の主体と同じ。正常対照・許可の契約は違反にしない。指摘1）
            boolean denyExpected = c.purpose() == Purpose.CONTRACT && !expectAllow;
            Obs obs = call(row, c.subject(), urls.contractUrl(row, c, url), multipart, c.purpose(), c.body(), denyExpected);
            Kind kind = kindOf(row, obs);
            boolean met = c.expectedStatus() == 0 ? kind == Kind.SUCCESS : obs.status() == c.expectedStatus();
            int[] r = result.reach.computeIfAbsent(row.classification() + "/" + c.purpose() + "/" + c.subject(), k -> new int[2]);
            r[0]++;
            if (met) {
                r[1]++;
                result.writeControlsSucceeded++;
            } else {
                result.uncontrolled.add(new Uncontrolled(row.method(), row.path(), row.classification() + "/" + c.purpose()
                        + "/" + c.subject(), kind, obs.brief()));
                if (c.purpose() == Purpose.CONTRACT && !expectAllow && kind == Kind.SUCCESS) {
                    result.addViolation(new Violation(row.method(), row.path(), c.subject(), CONTRACT_DENY_2XX,
                            "期待=" + c.expectedStatus() + " / 実測=" + obs.brief()));
                } else if (c.purpose() == Purpose.CONTRACT && expectAllow && kind == Kind.DENIED) {
                    result.addViolation(new Violation(row.method(), row.path(), c.subject(), CONTRACT_ALLOW_DENIED,
                            "期待=許可 / 実測=" + obs.brief()));
                }
            }
            out.add(Map.entry(c, obs));
        }
        return out;
    }

    /** 種別の取り違え。書き込みは拒否が期待される主体と同じく正常対照の本文で叩く（空の本文の 400 は認可に届かない。指摘3）。 */
    private void runConfusion(PatrolRow row, ScopeShape shape, boolean multipart, String body) {
        result.confusionTargets++;
        if (shape.team() && shape.org()) {
            result.confusionSkippedMixed++;
            result.skip("TYPE_CONFUSION_2XX", SKIP_MIXED);
            return;
        }
        List<Kind> done = new ArrayList<>();
        if (shape.generic()) {
            confuse(row, new UrlSpec(Tenant.C, ScopeKind.TEAM), Subject.CONFUSION_ORG_ADMIN, multipart, body, done);
            confuse(row, new UrlSpec(Tenant.C, ScopeKind.ORG), Subject.CONFUSION_TEAM_ADMIN, multipart, body, done);
        } else if (shape.team()) {
            confuse(row, new UrlSpec(Tenant.C, ScopeKind.TEAM), Subject.CONFUSION_ORG_ADMIN, multipart, body, done);
        } else if (shape.org()) {
            confuse(row, new UrlSpec(Tenant.C, ScopeKind.ORG), Subject.CONFUSION_TEAM_ADMIN, multipart, body, done);
        }
        if (done.isEmpty()) {
            result.skip("TYPE_CONFUSION_2XX", SKIP_UNREAL_SCOPE);
        } else if (done.contains(Kind.SUCCESS) || done.stream().allMatch(PatrolEngine::reachedAuthz)) {
            // 2xx の違反が出たか、すべての取り違えの要求が認可に届いた
            result.checked("TYPE_CONFUSION_2XX");
        } else {
            // 取り違えの要求のどれかが認可に届かなかった（入力不正等）。2xx でないだけで、取り違えを拒否したことは確かめていない（指摘3）
            Kind k = done.stream().filter(x -> !reachedAuthz(x)).findFirst().orElseThrow();
            result.skip("TYPE_CONFUSION_2XX", SKIP_CONFUSION_NOT_REACHED + k.label);
        }
    }

    private void confuse(PatrolRow row, UrlSpec spec, Subject subject, boolean multipart, String body, List<Kind> done) {
        String url = urls.url(row, spec);
        if (url == null) {
            return;
        }
        result.confusionCalls++;
        Obs obs = call(row, subject, url, multipart, Purpose.DENIED_EXPECTED, body);
        Kind kind = kindOf(row, obs);
        if (kind == Kind.SUCCESS) {
            result.addViolation(new Violation(row.method(), row.path(), subject, "TYPE_CONFUSION_2XX", obs.brief()));
        }
        done.add(kind);
    }

    /** 行の正常対照に登録された最初の本文（無ければ null＝既定の空の JSON）。 */
    private String controlBody(PatrolRow row) {
        return policy.contractsOf(row).stream().filter(c -> c.purpose() == Purpose.CONTROL && c.body() != null)
                .map(PatrolWritePolicy.Contract::body).findFirst().orElse(null);
    }

    private Obs call(PatrolRow row, Subject subject, String url, boolean multipart) {
        return call(row, subject, url, multipart, Purpose.DENIED_EXPECTED, null);
    }

    /**
     * 書き込みを叩いてよい主体かの検査（許可リスト。AC-6）。拒否が期待される目的では、{@link #deniedSubjects} の主体か種別取り違えの主体だけ。
     * 正常対照・個別契約は {@link PatrolWritePolicy} に登録されたものだけが {@link #runContracts} から来る。
     */
    static void requireWriteAllowed(PatrolRow row, Subject subject, Purpose purpose, PatrolWritePolicy policy) {
        requireWriteAllowed(row, subject, purpose, policy, PatrolDelegations.standard());
    }

    static void requireWriteAllowed(PatrolRow row, Subject subject, Purpose purpose, PatrolWritePolicy policy,
                                    PatrolDelegations delegations) {
        if (row.isRead()) {
            return;
        }
        boolean ok = switch (purpose) {
            case DENIED_EXPECTED -> deniedSubjects(row, delegations).containsKey(subject)
                    || subject == Subject.CONFUSION_TEAM_ADMIN || subject == Subject.CONFUSION_ORG_ADMIN;
            case CONTROL, CONTRACT -> policy.contractsOf(row).stream().anyMatch(c -> c.subject() == subject && c.purpose() == purpose);
            case AUTHOR_CONTROL -> subject == Subject.DEPUTY_ADMIN && delegations.of(row) != null
                    && delegations.of(row).altPath() == PatrolDelegations.AltPath.AUTHOR;
        };
        if (!ok) {
            throw new IllegalStateException("許可リストに無い書き込み: " + row.key() + " 主体=" + subject + " 目的=" + purpose);
        }
    }

    private Obs call(PatrolRow row, Subject subject, String url, boolean multipart, Purpose purpose, String body) {
        return call(row, subject, url, multipart, purpose, body, purpose == Purpose.DENIED_EXPECTED);
    }

    /**
     * @param denyExpected 拒否が期待される要求か。true なら、要求の前後で状態が変わったことを {@code WRITE_STATE_CHANGED} にする
     *                     （拒否の主体・種別取り違え・子資源の比較と、拒否を期待する個別契約）。正常対照・許可の契約・作成者本人の経路は false。
     */
    private Obs call(PatrolRow row, Subject subject, String url, boolean multipart, Purpose purpose, String body, boolean denyExpected) {
        boolean write = !row.isRead();
        requireWriteAllowed(row, subject, purpose, policy, delegations);
        Object token = write ? guard.begin() : null;
        Obs obs;
        try {
            obs = body == null ? client.call(subject, row.method(), url, multipart)
                    : client.call(subject, row.method(), url, multipart, body);
        } catch (RuntimeException | Error e) {
            if (write) {
                guard.abort(token, e);
            }
            throw e;
        }
        if (write) {
            String changed = guard.end(token);
            if (changed != null) {
                result.writeRestores++;
                if (denyExpected) {
                    result.addViolation(new Violation(row.method(), row.path(), subject, "WRITE_STATE_CHANGED", changed));
                }
            }
        }
        Kind kind = kindOf(row, obs);
        result.count(row.classification(), subject, kind);
        if (!row.isRead()) {
            result.writesCalled++;
        }
        if (kind == Kind.SERVER_ERROR) {
            result.addViolation(new Violation(row.method(), row.path(), subject, "SERVER_5XX", obs.brief()));
        }
        return obs;
    }

    /**
     * 応答が認可の判定に届いたか（拒否 401/403/秘匿 404、または成功 2xx）。入力不正・ハンドラ未解決・機能ゲート・5xx は届いていない
     * （「2xx でない」「比較が一致した」を検査に数えない根拠。Codex 検分の指摘1・2回目の指摘3）。
     */
    static boolean reachedAuthz(Kind kind) {
        return kind == Kind.DENIED || kind == Kind.SUCCESS;
    }

    static boolean sameResponse(Obs a, Obs b) {
        return a != null && b != null && a.status() == b.status()
                && Objects.equals(a.errorCode(), b.errorCode()) && Objects.equals(a.errorMessage(), b.errorMessage());
    }

    // =====================================================================
    // 応答の分類（AC-8）
    // =====================================================================

    /**
     * 応答を分類する。入力不正（400 等）とハンドラ未解決は認可拒否に数えない。
     * 404 は、期待する Controller のメソッドが処理した上でのものだけを「秘匿の 404」として認可拒否に数える。
     */
    public static Kind kindOf(PatrolRow row, Obs obs) {
        int s = obs.status();
        if (obs.threw() || s >= 500) {
            return Kind.SERVER_ERROR;
        }
        if (s == 401 || s == 403) {
            return obs.errorCode() != null && obs.errorCode().startsWith("FEATURE_GATE") ? Kind.GATE_BLOCKED : Kind.DENIED;
        }
        Set<String> expected = row.handlers();
        boolean handledByExpected = obs.handler() != null && matches(expected, obs.handler());
        if (!handledByExpected) {
            return Kind.UNRESOLVED;
        }
        if (s >= 200 && s < 300) {
            return Kind.SUCCESS;
        }
        if (s == 404) {
            return Kind.DENIED;
        }
        return Kind.INVALID_INPUT;
    }

    private static boolean matches(Set<String> expected, String handler) {
        if (expected.contains(handler)) {
            return true;
        }
        // 継承・プロキシで宣言クラスの名前が違いうるので、メソッド名と単純クラス名が同じなら同一とみなす
        String method = handler.substring(handler.indexOf('#') + 1);
        String simple = simpleClass(handler);
        for (String e : expected) {
            if (e.substring(e.indexOf('#') + 1).equals(method) && simpleClass(e).equals(simple)) {
                return true;
            }
        }
        return false;
    }

    private static String simpleClass(String handlerKey) {
        String fqcn = handlerKey.substring(0, handlerKey.indexOf('#'));
        return fqcn.substring(fqcn.lastIndexOf('.') + 1);
    }

    // =====================================================================
    // スコープ変数の判定（パス変数名とハンドラのクエリ引数名から）
    // =====================================================================

    public static boolean isTeamVar(String prevSegment, String name) {
        String l = name.toLowerCase(Locale.ROOT);
        return "teams".equals(prevSegment) || l.equals("teamid") || l.equals("teamslug") || l.equals("teampublicid");
    }

    public static boolean isOrgVar(String prevSegment, String name) {
        String l = name.toLowerCase(Locale.ROOT);
        return "organizations".equals(prevSegment) || l.equals("orgid") || l.equals("orgslug") || l.equals("organizationid")
                || l.equals("orgpublicid");
    }

    public static boolean isGenericScopeVar(String name) {
        String l = name.toLowerCase(Locale.ROOT).replace("_", "");
        return l.equals("scopetype") || l.equals("scope") || l.equals("scopeid") || l.equals("scopekind");
    }
}
