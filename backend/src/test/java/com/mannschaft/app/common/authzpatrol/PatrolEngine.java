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

    /** 巡回の主体。SYSTEM_ADMIN は主体にしない（別戦役）。 */
    public enum Subject {
        UNAUTH, OUTSIDER, MEMBER, ADMIN, CROSS_TENANT_ADMIN, CONFUSION_TEAM_ADMIN, CONFUSION_ORG_ADMIN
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

    /** URL を作るときの対象テナント。A=通常の試験データ、C=同じ数値 ID・同じ slug のチームと組織、MISSING=存在しない ID・slug。 */
    public enum Tenant {A, C, MISSING}

    public enum ScopeKind {TEAM, ORG}

    /** URL の作り方。{@code generic} は {@code {scopeType}/{scopeId}} のように種別を値で受けるスコープの種別。 */
    public record UrlSpec(Tenant tenant, ScopeKind generic) {
        public static UrlSpec real() {
            return new UrlSpec(Tenant.A, ScopeKind.TEAM);
        }

        public static UrlSpec missing() {
            return new UrlSpec(Tenant.MISSING, ScopeKind.TEAM);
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
        /** 個別契約（行ごとに期待する応答を決めた書き込み。変化は違反にしない）。 */
        CONTRACT
    }

    /** URL の作り手。 */
    public interface UrlFactory {
        /** 対象行の URL。作れない（ハンドラ未解決など）なら null。 */
        String url(PatrolRow row, UrlSpec spec);

        boolean multipart(PatrolRow row);

        /** 対象行が受け取るスコープ変数の形（パス変数と、ハンドラのクエリ引数）。 */
        ScopeShape shape(PatrolRow row);
    }

    public record ScopeShape(boolean team, boolean org, boolean generic) {
        public boolean any() {
            return team || org || generic;
        }
    }

    public record Violation(String method, String path, Subject subject, String invariant, String evidence) {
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

        void target(String invariant) {
            coverage.computeIfAbsent(invariant, k -> new int[2])[0]++;
        }

        void checked(String invariant) {
            coverage.computeIfAbsent(invariant, k -> new int[2])[1]++;
        }

        void skip(String invariant, String reason) {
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

    // =====================================================================
    // 計画
    // =====================================================================

    /** 拒否が期待される主体（不変条件名つき）。書き込み系はこの主体でだけ叩く（AC-13）。 */
    static Map<Subject, String> deniedSubjects(PatrolRow row) {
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
                    }
                }
            }
            default -> throw new IllegalStateException("未知の区分: " + row.classification());
        }
        return m;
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

    private void runRow(PatrolRow row) {
        result.rows++;
        Map<Subject, String> denied = deniedSubjects(row);
        ScopeShape shape = urls.shape(row);
        boolean scoped = List.of("SCOPE_MEMBER", "ADMIN", "DELEGATED").contains(row.classification()) && !row.sysAdminOnly();
        boolean existenceTarget = row.isRead() && scoped && row.scopeFromPath();
        boolean confusionTarget = scoped && (row.scopeFromPath() || row.scopeFromQuery());
        java.util.Set<String> invariants = new java.util.TreeSet<>(denied.values());
        invariants.add("SERVER_5XX");
        if (existenceTarget) {
            invariants.add("EXISTENCE_HIDING");
        }
        if (confusionTarget) {
            invariants.add("TYPE_CONFUSION_2XX");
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
                runContracts(row, denied, real, multipart);
            }
            return;
        }
        result.checked("SERVER_5XX");
        denied.values().stream().distinct().forEach(result::checked);
        // 拒否が期待される主体
        Map<Subject, Obs> observed = new EnumMap<>(Subject.class);
        for (Map.Entry<Subject, String> e : denied.entrySet()) {
            Obs obs = call(row, e.getKey(), real, multipart);
            observed.put(e.getKey(), obs);
            if (kindOf(row, obs) == Kind.SUCCESS) {
                result.addViolation(new Violation(row.method(), row.path(), e.getKey(), e.getValue(), obs.brief()));
            }
        }
        // 正常対照（GET の対象で、対象スコープの ADMIN。SELF・PUBLIC は本人として同じ利用者）
        // （UNDETERMINED は未認証で成功しないことだけを確かめる対象なので、正常対照も取らない）
        if (row.isRead() && !row.sysAdminOnly() && !"UNDETERMINED".equals(row.classification())) {
            Obs obs = call(row, Subject.ADMIN, real, multipart);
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
            String missing = shape.any() ? urls.url(row, UrlSpec.missing()) : null;
            if (!shape.any()) {
                result.skip("EXISTENCE_HIDING", SKIP_UNKNOWN_SCOPE_VAR);
            } else if (missing == null) {
                result.skip("EXISTENCE_HIDING", SKIP_UNREAL_SCOPE);
            } else {
                result.checked("EXISTENCE_HIDING");
                result.existenceTargets++;
                Obs a = observed.get(Subject.CROSS_TENANT_ADMIN);
                Obs b = call(row, Subject.CROSS_TENANT_ADMIN, missing, multipart);
                if (sameResponse(a, b)) {
                    result.existenceMatched++;
                } else {
                    result.addViolation(new Violation(row.method(), row.path(), Subject.CROSS_TENANT_ADMIN, "EXISTENCE_HIDING",
                            "実在=" + a.brief() + " / 不在=" + b.brief()));
                }
            }
        }
        // 種別の取り違え（同じ数値 ID・同じ slug のチームと組織）
        if (confusionTarget) {
            if (!shape.any()) {
                result.skip("TYPE_CONFUSION_2XX", SKIP_UNKNOWN_SCOPE_VAR);
            } else {
                runConfusion(row, shape, multipart);
            }
        }
        if (!row.isRead()) {
            runContracts(row, denied, real, multipart);
        }
    }

    /** 許可リスト（{@link PatrolWritePolicy}）に登録された正常対照・個別契約の書き込み。ほかの主体では叩かない。 */
    private void runContracts(PatrolRow row, Map<Subject, String> denied, String url, boolean multipart) {
        for (PatrolWritePolicy.Contract c : policy.contractsOf(row)) {
            if (denied.containsKey(c.subject()) || c.subject() == Subject.UNAUTH) {
                throw new IllegalStateException("正常対照・個別契約の主体が、拒否が期待される主体と重なっている: " + row.key() + " " + c.subject());
            }
            result.writeControlsCalled++;
            Obs obs = call(row, c.subject(), url, multipart, c.purpose(), c.body());
            Kind kind = kindOf(row, obs);
            boolean met = c.expectedStatus() == 0 ? kind == Kind.SUCCESS : obs.status() == c.expectedStatus();
            if (met) {
                result.writeControlsSucceeded++;
            } else {
                result.uncontrolled.add(new Uncontrolled(row.method(), row.path(), row.classification() + "/" + c.purpose(), kind,
                        obs.brief()));
            }
        }
    }

    private void runConfusion(PatrolRow row, ScopeShape shape, boolean multipart) {
        result.confusionTargets++;
        if (shape.team() && shape.org()) {
            result.confusionSkippedMixed++;
            result.skip("TYPE_CONFUSION_2XX", SKIP_MIXED);
            return;
        }
        int done = 0;
        if (shape.generic()) {
            done += confuse(row, new UrlSpec(Tenant.C, ScopeKind.TEAM), Subject.CONFUSION_ORG_ADMIN, multipart);
            done += confuse(row, new UrlSpec(Tenant.C, ScopeKind.ORG), Subject.CONFUSION_TEAM_ADMIN, multipart);
        } else if (shape.team()) {
            done += confuse(row, new UrlSpec(Tenant.C, ScopeKind.TEAM), Subject.CONFUSION_ORG_ADMIN, multipart);
        } else if (shape.org()) {
            done += confuse(row, new UrlSpec(Tenant.C, ScopeKind.ORG), Subject.CONFUSION_TEAM_ADMIN, multipart);
        }
        if (done == 0) {
            result.skip("TYPE_CONFUSION_2XX", SKIP_UNREAL_SCOPE);
        } else {
            result.checked("TYPE_CONFUSION_2XX");
        }
    }

    private int confuse(PatrolRow row, UrlSpec spec, Subject subject, boolean multipart) {
        String url = urls.url(row, spec);
        if (url == null) {
            return 0;
        }
        result.confusionCalls++;
        Obs obs = call(row, subject, url, multipart);
        if (kindOf(row, obs) == Kind.SUCCESS) {
            result.addViolation(new Violation(row.method(), row.path(), subject, "TYPE_CONFUSION_2XX", obs.brief()));
        }
        return 1;
    }

    private Obs call(PatrolRow row, Subject subject, String url, boolean multipart) {
        return call(row, subject, url, multipart, Purpose.DENIED_EXPECTED, null);
    }

    /**
     * 書き込みを叩いてよい主体かの検査（許可リスト。AC-6）。拒否が期待される目的では、{@link #deniedSubjects} の主体か種別取り違えの主体だけ。
     * 正常対照・個別契約は {@link PatrolWritePolicy} に登録されたものだけが {@link #runContracts} から来る。
     */
    static void requireWriteAllowed(PatrolRow row, Subject subject, Purpose purpose, PatrolWritePolicy policy) {
        if (row.isRead()) {
            return;
        }
        boolean ok = switch (purpose) {
            case DENIED_EXPECTED -> deniedSubjects(row).containsKey(subject)
                    || subject == Subject.CONFUSION_TEAM_ADMIN || subject == Subject.CONFUSION_ORG_ADMIN;
            case CONTROL, CONTRACT -> policy.contractsOf(row).stream().anyMatch(c -> c.subject() == subject && c.purpose() == purpose);
        };
        if (!ok) {
            throw new IllegalStateException("許可リストに無い書き込み: " + row.key() + " 主体=" + subject + " 目的=" + purpose);
        }
    }

    private Obs call(PatrolRow row, Subject subject, String url, boolean multipart, Purpose purpose, String body) {
        boolean write = !row.isRead();
        requireWriteAllowed(row, subject, purpose, policy);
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
                if (purpose == Purpose.DENIED_EXPECTED) {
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
