package com.mannschaft.app.common.architecture;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.core.domain.JavaMethodReference;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Parameter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import java.util.Set;
import java.util.TreeSet;

/**
 * 認可の入口の番人 G2・G3（戦役 CMP-261216-0851）の走査ロジック。番人本体（凍結一覧との突き合わせ）から分離し、
 * 合成クラスで単体検査できるようにしてある（{@code AuthzEntryGuardScanningLogicTest}）。
 *
 * <h2>G2: スコープ種別を文字列で受け取るハンドラ</h2>
 * <p>次を全て満たす Controller のハンドラメソッドを {@code FQCN#メソッド名} で返す。</p>
 * <ul>
 *   <li>クラス（最上位）が {@code @RestController}。</li>
 *   <li>メソッドが {@code @RequestMapping}（{@code @GetMapping} 等のメタ注釈を含む）付き。</li>
 *   <li>引数の型が {@code String} で、{@code @RequestParam} または {@code @PathVariable} が付く。</li>
 *   <li>そのリクエスト名が「スコープ種別」を表す。リクエスト名は注釈の {@code value}/{@code name}、無ければ引数名
 *       （{@code -parameters} 有効）。小文字化して {@code _} {@code -} を除いた名前が {@code scopetype} /
 *       {@code scopekind} / {@code scope} のいずれか。ただし {@link #NOT_SCOPE_TYPE}（{@code scope} という名前でも種別でない
 *       と 1 件ずつ確かめたもの）は除く。{@code type} 単独や {@code sortType} は種別一般であり、スコープ種別とは
 *       限らないので対象にしない。</li>
 * </ul>
 *
 * <h2>G3: Controller での slug／スコープID の手動解決</h2>
 * <p>{@code @RestController}（最上位クラス。内部クラス・ラムダ内の呼び出しも含む）のコードが、{@link #RESOLVERS} の
 * メソッドを直接呼ぶ箇所（メソッド呼び出し {@code teamService.resolveTeamId(s)} と、メソッド参照
 * {@code teamService::resolveTeamId} の両方）を返す。
 * 呼び出し先は呼び出しの宣言型（バイトコード上の所有クラス）で照合する。
 * {@code config/ScopeSlugIdConverter} 等の Spring 変換器を経由する自動変換は Controller のコードに現れないので対象外。</p>
 *
 * <h2>凍結キー（識別子）</h2>
 * <p>{@code 最上位クラスFQCN#メソッド名(引数型FQCN,…)}。引数型を含めるので、同名オーバーロードの新規違反を既存行に
 * 紛れさせない。内部クラスは {@code 内部名.メソッド名(…)}。行番号は使わない。ラムダ内の呼び出しは外側のメソッドとして
 * 数えるが、ラムダの合成メソッドからは外側の引数型を復元できないため、外側のメソッド名が同一クラスで一意のときはその
 * シグネチャ、オーバーロードがあるときは {@code メソッド名(…)} とする。</p>
 *
 * <h2>対象範囲</h2>
 * <p>{@code docs/features/early_release/scope-in.txt} の範囲内（パッケージ名の行、および {@code /} を含む Controller 単位の例外）。</p>
 */
final class AuthzEntryGuardScanning {

    static final String ROOT = "com.mannschaft.app.";
    static final String REST_CONTROLLER = "org.springframework.web.bind.annotation.RestController";
    static final String REQUEST_MAPPING = "org.springframework.web.bind.annotation.RequestMapping";
    static final String REQUEST_PARAM = "org.springframework.web.bind.annotation.RequestParam";
    static final String PATH_VARIABLE = "org.springframework.web.bind.annotation.PathVariable";

    static final Path SCOPE_IN = Paths.get("docs", "features", "early_release", "scope-in.txt");

    /** G2: スコープ種別とみなす正規化済みのリクエスト名（@RequestParam・@PathVariable とも）。 */
    static final Set<String> SCOPE_TYPE_NAMES = Set.of("scopetype", "scopekind", "scope");

    /**
     * G2: 名前が {@code scope} だがスコープ種別ではないと 1 件ずつ確かめたハンドラ（{@code FQCN#メソッド名}、引数型は問わない）。
     * {@code OrganizationController#getAllMembers} の {@code scope} は既定 {@code INDIVIDUAL}／カスケードの名簿範囲の指定。
     */
    static final Set<String> NOT_SCOPE_TYPE = Set.of(
            "com.mannschaft.app.organization.controller.OrganizationController#getAllMembers");

    /** G3: Controller が直接呼んではならない解決メソッド（所有クラスFQCN → メソッド名）。 */
    static final Set<String> RESOLVERS = Set.of(
            "com.mannschaft.app.team.service.TeamService#resolveTeamId",
            "com.mannschaft.app.team.service.TeamService#resolveTeamIdForRestore",
            "com.mannschaft.app.organization.service.OrganizationService#resolveOrgId",
            "com.mannschaft.app.organization.service.OrganizationService#resolveOrgIdForRestore",
            "com.mannschaft.app.bulletin.service.BulletinScopeIdResolver#resolve",
            "com.mannschaft.app.bulletin.service.BulletinScopeIdResolver#resolveGlobal",
            "com.mannschaft.app.timeline.service.TimelineScopeIdResolver#resolve",
            "com.mannschaft.app.dashboard.service.DashboardWidgetService#resolveScopeId",
            "com.mannschaft.app.billing.api.BillingTenantOrganizationResolver#resolveForCreate",
            "com.mannschaft.app.billing.api.BillingTenantOrganizationResolver#resolveForSystemAdmin");

    private AuthzEntryGuardScanning() {
    }

    /** scope-in.txt の読み取り結果。 */
    record ScopeIn(Set<String> packages, Set<String> controllerPaths) {

        /** 最上位クラスの FQCN が範囲内か。 */
        boolean contains(String topLevelClassName) {
            if (!topLevelClassName.startsWith(ROOT)) {
                return false;
            }
            String rest = topLevelClassName.substring(ROOT.length());
            int dot = rest.indexOf('.');
            if (dot > 0 && packages.contains(rest.substring(0, dot))) {
                return true;
            }
            return controllerPaths.contains(rest.replace('.', '/') + ".java");
        }
    }

    static ScopeIn parseScopeIn(List<String> lines) {
        Set<String> packages = new LinkedHashSet<>();
        Set<String> paths = new LinkedHashSet<>();
        for (String raw : lines) {
            int hash = raw.indexOf('#');
            String line = (hash >= 0 ? raw.substring(0, hash) : raw).strip();
            if (line.isEmpty()) {
                continue;
            }
            (line.contains("/") ? paths : packages).add(line);
        }
        return new ScopeIn(packages, paths);
    }

    static ScopeIn readScopeIn() {
        for (Path base : List.of(Paths.get(".."), Paths.get("."))) {
            Path candidate = base.resolve(SCOPE_IN).normalize();
            if (Files.exists(candidate)) {
                return parseScopeIn(readLines(candidate));
            }
        }
        throw new IllegalStateException("範囲内パッケージ一覧の正本 " + SCOPE_IN + " が見つからない");
    }

    static List<String> readLines(Path file) {
        try {
            return Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // ───────── G2 ─────────

    /** G2 の違反（{@code 最上位クラスFQCN#メソッド名}）。{@code scope} が null なら範囲で絞らない。 */
    static Set<String> scopeTypeStringHandlers(JavaClasses classes, ScopeIn scope) {
        Set<String> keys = new TreeSet<>();
        for (JavaClass javaClass : classes) {
            if (!isTargetController(javaClass, scope)) {
                continue;
            }
            for (JavaMethod method : javaClass.getMethods()) {
                if (!method.isMetaAnnotatedWith(REQUEST_MAPPING) && !method.isAnnotatedWith(REQUEST_MAPPING)) {
                    continue;
                }
                String key = keyOf(method);
                if (hasScopeTypeStringParameter(method.reflect().getParameters())
                        && !NOT_SCOPE_TYPE.contains(key.substring(0, key.indexOf('(')))) {
                    keys.add(key);
                }
            }
        }
        return keys;
    }

    static boolean hasScopeTypeStringParameter(Parameter[] parameters) {
        for (Parameter parameter : parameters) {
            if (parameter.getType() != String.class) {
                continue;
            }
            String[] named = requestName(parameter);
            if (named != null && SCOPE_TYPE_NAMES.contains(normalize(named[1]))) {
                return true;
            }
        }
        return false;
    }

    /** {@code {注釈の型名, リクエスト名}}（名前は注釈値、無ければ引数名）。どちらの注釈も無ければ null。 */
    private static String[] requestName(Parameter parameter) {
        for (java.lang.annotation.Annotation annotation : parameter.getAnnotations()) {
            String type = annotation.annotationType().getName();
            if (!REQUEST_PARAM.equals(type) && !PATH_VARIABLE.equals(type)) {
                continue;
            }
            String explicit = annotationText(annotation, "name");
            if (explicit.isEmpty()) {
                explicit = annotationText(annotation, "value");
            }
            return new String[] {type, explicit.isEmpty() ? parameter.getName() : explicit};
        }
        return null;
    }

    private static String annotationText(java.lang.annotation.Annotation annotation, String attribute) {
        try {
            Object value = annotation.annotationType().getMethod(attribute).invoke(annotation);
            return value instanceof String s ? s : "";
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(annotation + " の " + attribute + " を読めない", e);
        }
    }

    static String normalize(String name) {
        return name.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
    }

    // ───────── G3 ─────────

    /** G3 の違反（{@code 最上位クラスFQCN#呼び出し元メソッド名}）。 */
    static Set<String> controllerResolverCalls(JavaClasses classes, ScopeIn scope) {
        Set<String> keys = new TreeSet<>();
        for (JavaClass javaClass : classes) {
            if (!isTargetController(javaClass, scope)) {
                continue;
            }
            collectResolverCalls(javaClass, keys);
        }
        // 内部クラス・ラムダの呼び出しは、内部クラス側に出る。最上位が対象 Controller のものだけ拾う。
        for (JavaClass javaClass : classes) {
            if (javaClass.getEnclosingClass().isPresent()) {
                JavaClass top = topLevel(javaClass);
                if (isTargetController(top, scope)) {
                    collectResolverCalls(javaClass, keys);
                }
            }
        }
        return keys;
    }

    private static void collectResolverCalls(JavaClass javaClass, Set<String> keys) {
        for (JavaMethodCall call : javaClass.getMethodCallsFromSelf()) {
            if (RESOLVERS.contains(call.getTargetOwner().getName() + "#" + call.getName())) {
                keys.add(keyOf(call.getOrigin()));
            }
        }
        // メソッド参照（teamService::resolveTeamId）は getMethodCallsFromSelf に現れないので別に照合する。
        for (JavaMethodReference reference : javaClass.getMethodReferencesFromSelf()) {
            if (RESOLVERS.contains(reference.getTargetOwner().getName() + "#" + reference.getName())) {
                keys.add(keyOf(reference.getOrigin()));
            }
        }
    }

    // ───────── 共通 ─────────

    private static boolean isTargetController(JavaClass javaClass, ScopeIn scope) {
        return javaClass.getEnclosingClass().isEmpty()
                && javaClass.isAnnotatedWith(REST_CONTROLLER)
                && (scope == null || scope.contains(javaClass.getName()));
    }

    private static JavaClass topLevel(JavaClass javaClass) {
        JavaClass current = javaClass;
        while (current.getEnclosingClass().isPresent()) {
            current = current.getEnclosingClass().get();
        }
        return current;
    }

    /** 凍結キー（クラス Javadoc「凍結キー」参照）。 */
    static String keyOf(JavaCodeUnit origin) {
        String ownerName = origin.getOwner().getName();
        int nested = ownerName.indexOf('$');
        String topLevel = nested < 0 ? ownerName : ownerName.substring(0, nested);
        String method = origin.getName();
        String signature;
        if (method.startsWith("lambda$")) {
            String[] parts = method.split("\\$");
            method = parts.length > 1 ? parts[1] : method;
            signature = outerSignature(origin.getOwner(), method);
        } else {
            signature = signatureOf(origin);
        }
        String prefix = nested < 0 ? "" : ownerName.substring(nested + 1) + ".";
        return topLevel + "#" + prefix + method + signature;
    }

    private static String signatureOf(JavaCodeUnit unit) {
        return unit.getRawParameterTypes().stream().map(JavaClass::getName).collect(Collectors.joining(",", "(", ")"));
    }

    /** ラムダの外側メソッドのシグネチャ。同名の宣言が 1 つだけならそれ、複数（オーバーロード）なら {@code (…)}。 */
    private static String outerSignature(JavaClass owner, String methodName) {
        List<JavaCodeUnit> candidates = owner.getCodeUnits().stream()
                .filter(unit -> unit.getName().equals(methodName))
                .toList();
        return candidates.size() == 1 ? signatureOf(candidates.get(0)) : "(…)";
    }

    // ───────── 凍結一覧 ─────────

    /** 凍結一覧（1 行 1 件、{@code #} 始まりと空行は無視）。 */
    static Set<String> readFrozen(Path file) {
        Set<String> entries = new TreeSet<>();
        for (String raw : readLines(file)) {
            String line = raw.strip();
            if (!line.isEmpty() && !line.startsWith("#")) {
                entries.add(line);
            }
        }
        return entries;
    }

    /** 一覧に無い違反（新規追加）。 */
    static Set<String> newViolations(Set<String> actual, Set<String> frozen) {
        Set<String> result = new TreeSet<>(actual);
        result.removeAll(frozen);
        return result;
    }

    /** 一覧にあるが実在しない行（消し忘れ）。 */
    static Set<String> staleEntries(Set<String> actual, Set<String> frozen) {
        Set<String> result = new TreeSet<>(frozen);
        result.removeAll(actual);
        return result;
    }

    static List<String> sorted(Set<String> keys) {
        return new ArrayList<>(new TreeSet<>(keys));
    }
}
