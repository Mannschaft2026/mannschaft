package com.mannschaft.app.common.architecture;

import com.tngtech.archunit.core.domain.JavaAnnotation;
import com.tngtech.archunit.core.domain.JavaCall;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.domain.JavaFieldAccess;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTag;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;

import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;

/**
 * D-3T の越境読み取り専用の認可境界 3 件（共通の門 {@code ScopeContentAccessGate}（F00 §20）・{@code ExtendedScopeGate}・
 * IF のポート {@code FollowBatchService}）が読み取り専用であることの番人（CMP-261124-0159 PR-D0 で門 1 件から始め、
 * CMP-261008-1704 で 3 件に拡張）。
 *
 * <p>D-3T（{@link CrossDomainTransactionalTransitiveArchTest}）は門を「越境読み取り専用の認可境界」として扱い、
 * そこで展開を止める（{@link CrossDomainTransactionalTransitiveArchTest#AUTHORIZATION_BOUNDARIES}）。その前提条件
 * ——門の先で書き込みやロックが起きないこと——を本番人が機械的に保証する。前提が崩れたら境界は名乗れない。</p>
 *
 * <ol>
 *   <li>門のクラス・メソッドに {@code @Transactional} が付いていないか、付いていても {@code readOnly = true}。
 *       合成注釈（メタ注釈）経由の {@code @Transactional} は readOnly を確かめられないため違反とする。</li>
 *   <li>門のすべてのコード単位から呼び出しを推移的に辿り（interface 呼び出しは取込集合内の<b>全</b>具象実装へ展開する。
 *       D-3T の単一実装展開より保守的）、次のいずれにも到達しない。
 *       <ul>
 *         <li>Repository（{@code .repository} パッケージの型、または Spring Data {@code Repository} の派生）の
 *             {@code save*} / {@code delete*} / {@code flush*} / {@code @Modifying} の付いたメソッド</li>
 *         <li>{@code EntityManager} / Hibernate {@code Session} の {@code persist} / {@code merge} / {@code remove} /
 *             {@code flush} / {@code lock} など、JPA {@code Query#executeUpdate} / {@code setLockMode}、
 *             {@code JdbcTemplate} 系の {@code update} / {@code batchUpdate} / {@code execute}</li>
 *       </ul></li>
 *   <li>悲観ロックを使わない: 到達するメソッドに {@code @Lock} が無く、{@code @Query} に {@code FOR UPDATE} /
 *       {@code FOR SHARE} が無く、{@code LockModeType} の {@code PESSIMISTIC_*} を参照しない。</li>
 *   <li>推移的に到達したメソッドの実効 {@code @Transactional}（メソッドの注釈、無ければ所属クラスの注釈。合成注釈を含む）が
 *       readOnly である（CMP-261008-1704 中3 の拡張。門の先で書き込みトランザクションを開かない）。</li>
 * </ol>
 *
 * <p>対象は門 2 件（{@link #GATE_CLASS_NAME}・{@link #EXTENDED_SCOPE_GATE_CLASS_NAME}）と、IF のポート 1 件
 * （{@link #FOLLOW_BATCH_SERVICE_CLASS_NAME}。唯一の具象実装へ展開して検査する。{@link #findPortViolations}）。</p>
 *
 * <p>自己検査は {@code ScopeContentAccessGateReadOnlyGuardConditionTest}（違反するダミーの門で赤になることを確かめる）。</p>
 */
@AnalyzeClasses(packages = "com.mannschaft.app", importOptions = ImportOption.DoNotIncludeTests.class)
@ArchTag(ArchUnitTestTag.ARCHUNIT)
class ScopeContentAccessGateReadOnlyArchTest {

    static final String GATE_CLASS_NAME = "com.mannschaft.app.common.ScopeContentAccessGate";

    private static final String REPOSITORY_MARKER = ".repository";
    private static final String SPRING_DATA_REPOSITORY = "org.springframework.data.repository.Repository";
    private static final String MODIFYING = "org.springframework.data.jpa.repository.Modifying";
    private static final String LOCK = "org.springframework.data.jpa.repository.Lock";
    private static final String QUERY = "org.springframework.data.jpa.repository.Query";
    private static final String LOCK_MODE_TYPE = "jakarta.persistence.LockModeType";
    private static final Pattern REPOSITORY_WRITE = Pattern.compile("^(save|delete|flush).*");
    private static final Pattern LOCKING_SQL = Pattern.compile("(?i)\\bFOR\\s+(UPDATE|SHARE)\\b");
    private static final Map<String, Set<String>> PERSISTENCE_WRITES = Map.of(
        "jakarta.persistence.EntityManager",
            Set.of("persist", "merge", "remove", "flush", "lock", "joinTransaction"),
        "org.hibernate.Session",
            Set.of("persist", "merge", "remove", "flush", "lock", "save", "saveOrUpdate", "update", "delete"),
        "jakarta.persistence.Query", Set.of("executeUpdate", "setLockMode"),
        "jakarta.persistence.TypedQuery", Set.of("executeUpdate", "setLockMode"),
        "org.hibernate.query.Query", Set.of("executeUpdate", "setLockMode", "setHibernateLockMode"),
        "org.hibernate.query.NativeQuery", Set.of("executeUpdate", "setLockMode", "setHibernateLockMode"),
        "org.springframework.jdbc.core.JdbcTemplate", Set.of("update", "batchUpdate", "execute"),
        "org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate",
            Set.of("update", "batchUpdate", "execute"),
        "org.springframework.jdbc.core.simple.JdbcClient", Set.of("update"));

    @ArchTest
    static final ArchRule gate_should_be_read_only_authorization_port = readOnlyGateRule(GATE_CLASS_NAME);

    /** 範囲外の閉鎖判定の門も D-3T の境界（{@code AUTHORIZATION_BOUNDARIES}）なので、同じ読み取り専用の前提を課す。 */
    static final String EXTENDED_SCOPE_GATE_CLASS_NAME = "com.mannschaft.app.common.featuregate.ExtendedScopeGate";

    @ArchTest
    static final ArchRule extended_scope_gate_should_be_read_only = readOnlyGateRule(EXTENDED_SCOPE_GATE_CLASS_NAME);

    /**
     * D-3T の読取側境界の 3 件目（CMP-261008-1704 §2.2 / AC-41。マスター御裁可（最終）1）。IF なので、取込集合から
     * 唯一の具象実装を解決し、実装の全メソッドから推移的に検査する（{@link #findPortViolations}）。
     */
    static final String FOLLOW_BATCH_SERVICE_CLASS_NAME = "com.mannschaft.app.common.visibility.FollowBatchService";

    @ArchTest
    static final ArchRule follow_batch_service_should_be_read_only = readOnlyPortRule(FOLLOW_BATCH_SERVICE_CLASS_NAME);

    /**
     * IF {@code port} から取込集合内の唯一の具象実装を解決し、実装の全メソッドから推移的に読み取り専用を検査した違反を返す
     * （CMP-261008-1704 §2.2 中3 / AC-41）。
     *
     * <p>実装が 0 件・2 件以上なら違反とする（2 件以上を黙って許すと、D-3T の単一実装展開と食い違う）。
     * 実装に対しては {@link #findViolations} と同じ検査（書き込み・悲観ロック・推移先のメソッド／所属クラスの
     * readOnly でない {@code @Transactional}。合成注釈を含む）を当てる。IF 自身の {@code @Transactional} も検査する。</p>
     */
    static List<String> findPortViolations(JavaClass port, Iterable<JavaClass> candidates) {
        List<JavaClass> implementations = implementationIndex(candidates).getOrDefault(port.getName(), List.of());
        if (implementations.isEmpty()) {
            return List.of("ポート " + port.getName() + " の具象実装が無い（0 件）。境界を名乗るには唯一の実装が要る");
        }
        if (implementations.size() > 1) {
            return List.of("ポート " + port.getName() + " の具象実装が " + implementations.size() + " 件ある（複数: "
                + implementations.stream().map(JavaClass::getName).sorted().toList()
                + "）。境界を名乗るには唯一の実装でなければならない");
        }
        Set<String> violations = new LinkedHashSet<>();
        checkTransactional(port.tryGetAnnotationOfType(Transactional.class.getName()),
            port.isMetaAnnotatedWith(Transactional.class), port.getName(), violations);
        for (JavaMethod method : port.getMethods()) {
            checkTransactional(method.tryGetAnnotationOfType(Transactional.class.getName()),
                method.isMetaAnnotatedWith(Transactional.class), method.getFullName(), violations);
        }
        violations.addAll(findViolations(implementations.get(0), candidates));
        return List.copyOf(violations);
    }

    /** IF のポート {@code portClassName} が読み取り専用であることを求める規則（{@link #readOnlyGateRule} の IF 版）。 */
    static ArchRule readOnlyPortRule(String portClassName) {
        return classes()
            .should(beReadOnlyAuthorizationPort(portClassName, true))
            .because("D-3T の越境読み取り専用の認可境界（IF）は、唯一の実装が書き込み・悲観ロック・書き込みトランザクションを"
                + "持ってはならない（CMP-261008-1704 マスター御裁可（最終）1）")
            .as(simpleName(portClassName) + " should be a read-only authorization port (D-3T boundary precondition)");
    }

    /**
     * 門 {@code gateClassName} が読み取り専用であることを求める規則。自己検査も同じ規則を DSL 経由で評価する。
     *
     * <p><b>that() で門に絞り込まない理由</b>: {@link ArchCondition#init(Collection)} に渡るのは that() で
     * 絞り込んだ後の集合である。門の1クラスに絞ると interface の実装の索引に実装クラス
     * （例: {@code DefaultAccessControlService}）が入らず、interface の先の書き込みを見逃す。そこで規則は
     * 取り込み全体を対象にし、門かどうかの判定は condition の中で行う（索引は取り込み全体から作る）。
     * 門が取り込みに無いとき（改名・移動）は {@link ArchCondition#finish(ConditionEvents)} で違反にする。</p>
     */
    static ArchRule readOnlyGateRule(String gateClassName) {
        return classes()
            .should(beReadOnlyAuthorizationPort(gateClassName, false))
            .because("F00 §20 の共通の門は D-3T の越境読み取り専用の認可境界であり（CMP-261124-0159 PR-D0）、"
                + "境界を名乗る前提として書き込み・悲観ロック・書き込みトランザクションを持ってはならない")
            .as(simpleName(gateClassName) + " should be a read-only authorization port (D-3T boundary precondition)");
    }

    private static String simpleName(String className) {
        return className.substring(className.lastIndexOf('.') + 1);
    }

    static ArchCondition<JavaClass> beReadOnlyAuthorizationPort(String gateClassName, boolean port) {
        return new ArchCondition<>("contain " + gateClassName + " as a read-only authorization port") {
            private List<JavaClass> imported = List.of();
            private boolean gateFound;

            @Override
            public void init(Collection<JavaClass> classes) {
                // 絞り込む前の取り込み全体。interface の実装の索引はここから作る。
                imported = List.copyOf(classes);
                gateFound = false;
            }

            @Override
            public void check(JavaClass clazz, ConditionEvents events) {
                if (!clazz.getName().equals(gateClassName)) {
                    return;
                }
                gateFound = true;
                for (String violation : port ? findPortViolations(clazz, imported) : findViolations(clazz, imported)) {
                    events.add(SimpleConditionEvent.violated(clazz, violation));
                }
            }

            @Override
            public void finish(ConditionEvents events) {
                if (!gateFound) {
                    events.add(SimpleConditionEvent.violated(gateClassName,
                        "門 " + gateClassName + " が取り込みに無い（改名・移動したなら番人の対象も直すこと）"));
                }
            }
        };
    }

    /** 門 {@code gate} の読み取り専用違反を返す（空なら合格）。{@code candidates} は interface 展開に使う取込集合。 */
    static List<String> findViolations(JavaClass gate, Iterable<JavaClass> candidates) {
        Set<String> violations = new LinkedHashSet<>();
        checkTransactional(gate.tryGetAnnotationOfType(Transactional.class.getName()),
            gate.isMetaAnnotatedWith(Transactional.class), gate.getName(), violations);
        for (JavaMethod method : gate.getMethods()) {
            checkTransactional(method.tryGetAnnotationOfType(Transactional.class.getName()),
                method.isMetaAnnotatedWith(Transactional.class), method.getFullName(), violations);
        }
        Map<String, List<JavaClass>> implementations = implementationIndex(candidates);
        Deque<JavaCodeUnit> queue = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        gate.getCodeUnits().stream().sorted(Comparator.comparing(JavaCodeUnit::getFullName)).forEach(unit -> {
            if (visited.add(unit.getFullName())) {
                queue.add(unit);
            }
        });
        while (!queue.isEmpty()) {
            JavaCodeUnit current = queue.removeFirst();
            checkLockAnnotations(current, violations);
            checkEffectiveTransactional(current, violations);
            for (JavaFieldAccess access : current.getFieldAccesses()) {
                if (access.getTarget().getOwner().getName().equals(LOCK_MODE_TYPE)
                        && access.getTarget().getName().startsWith("PESSIMISTIC")) {
                    violations.add("悲観ロック " + LOCK_MODE_TYPE + "." + access.getTarget().getName()
                        + " を参照する: " + current.getFullName());
                }
            }
            for (JavaCall<?> call : current.getCallsFromSelf()) {
                JavaClass owner = call.getTarget().getOwner();
                String targetName = call.getTarget().getName();
                Optional<? extends JavaCodeUnit> resolved = call.getTarget().resolveMember();
                if (isRepository(owner) && (REPOSITORY_WRITE.matcher(targetName).matches()
                        || resolved.map(unit -> unit.isAnnotatedWith(MODIFYING)).orElse(false))) {
                    violations.add("Repository の書き込み系メソッド " + owner.getName() + "." + targetName
                        + "() へ到達する: " + current.getFullName());
                }
                if (isPersistenceWrite(owner, targetName)) {
                    violations.add("永続化の書き込み・ロック " + owner.getName() + "." + targetName
                        + "() へ到達する: " + current.getFullName());
                }
                resolved.ifPresent(unit -> checkLockAnnotations(unit, violations));
                if (!owner.getPackageName().startsWith(DomainPackages.ROOT_PACKAGE + ".")) {
                    continue;
                }
                for (JavaCodeUnit callee : resolve(call, implementations)) {
                    if (visited.add(callee.getFullName())) {
                        queue.addLast(callee);
                    }
                }
            }
        }
        return List.copyOf(violations);
    }

    private static void checkTransactional(Optional<? extends JavaAnnotation<?>> direct, boolean metaAnnotated,
            String name, Set<String> violations) {
        if (direct.isPresent()) {
            if (!Boolean.TRUE.equals(direct.get().get("readOnly").orElse(false))) {
                violations.add("@Transactional が readOnly = true でない: " + name);
            }
        } else if (metaAnnotated) {
            violations.add("合成注釈経由の @Transactional は readOnly を確かめられない: " + name);
        }
    }

    /**
     * 推移的に到達したメソッドの実効 {@code @Transactional}（メソッドの注釈があればそれ、無ければ所属クラスの注釈。
     * Spring の解決順と同じ）が readOnly であることを確かめる（CMP-261008-1704 中3 / AC-41 の拡張。既存の門にも当てる）。
     * 門の先で書き込みトランザクションが開くと、門を呼ぶ側の取引の性質が変わるため、境界を名乗れない。
     */
    private static void checkEffectiveTransactional(JavaCodeUnit unit, Set<String> violations) {
        if (!(unit instanceof JavaMethod method)) {
            return;
        }
        Optional<? extends JavaAnnotation<?>> onMethod = method.tryGetAnnotationOfType(Transactional.class.getName());
        if (onMethod.isPresent() || method.isMetaAnnotatedWith(Transactional.class)) {
            checkTransactional(onMethod, method.isMetaAnnotatedWith(Transactional.class), method.getFullName(),
                violations);
            return;
        }
        JavaClass owner = method.getOwner();
        checkTransactional(owner.tryGetAnnotationOfType(Transactional.class.getName()),
            owner.isMetaAnnotatedWith(Transactional.class), method.getFullName() + "（クラス " + owner.getName() + "）",
            violations);
    }

    private static void checkLockAnnotations(JavaCodeUnit unit, Set<String> violations) {
        if (unit.isAnnotatedWith(LOCK)) {
            violations.add("@Lock の付いたメソッドへ到達する: " + unit.getFullName());
        }
        unit.tryGetAnnotationOfType(QUERY).flatMap(query -> query.get("value")).ifPresent(value -> {
            if (LOCKING_SQL.matcher(String.valueOf(value)).find()) {
                violations.add("@Query に FOR UPDATE / FOR SHARE がある: " + unit.getFullName());
            }
        });
    }

    private static boolean isRepository(JavaClass owner) {
        String packageName = owner.getPackageName();
        return packageName.contains(REPOSITORY_MARKER + ".") || packageName.endsWith(REPOSITORY_MARKER)
            || owner.isAssignableTo(SPRING_DATA_REPOSITORY);
    }

    private static boolean isPersistenceWrite(JavaClass owner, String methodName) {
        for (Map.Entry<String, Set<String>> entry : PERSISTENCE_WRITES.entrySet()) {
            if (entry.getValue().contains(methodName)
                    && (owner.getName().equals(entry.getKey()) || owner.isAssignableTo(entry.getKey()))) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, List<JavaClass>> implementationIndex(Iterable<JavaClass> candidates) {
        Map<String, List<JavaClass>> index = new LinkedHashMap<>();
        for (JavaClass candidate : candidates) {
            if (!candidate.getPackageName().startsWith(DomainPackages.ROOT_PACKAGE + ".")
                    || candidate.isInterface() || candidate.getModifiers().contains(JavaModifier.ABSTRACT)) {
                continue;
            }
            for (JavaClass contract : candidate.getAllRawInterfaces()) {
                index.computeIfAbsent(contract.getName(), ignored -> new ArrayList<>()).add(candidate);
            }
        }
        return index;
    }

    /** 静的解決に加え、interface 呼び出しは取込集合内の全具象実装の本体へ展開する（保守側）。 */
    private static List<JavaCodeUnit> resolve(JavaCall<?> call, Map<String, List<JavaClass>> implementations) {
        List<JavaCodeUnit> result = new ArrayList<>();
        call.getTarget().resolveMember().ifPresent(result::add);
        JavaClass owner = call.getTarget().getOwner();
        if (!owner.isInterface()) {
            return result;
        }
        String[] parameterTypes = call.getTarget().getRawParameterTypes().stream()
            .map(JavaClass::getName).toArray(String[]::new);
        for (JavaClass implementation : implementations.getOrDefault(owner.getName(), List.of())) {
            Optional<JavaClass> current = Optional.of(implementation);
            while (current.isPresent()) {
                Optional<? extends JavaCodeUnit> body = call.getTarget().getName().equals("<init>")
                    ? Optional.empty()
                    : current.get().tryGetMethod(call.getTarget().getName(), parameterTypes);
                if (body.isPresent()) {
                    result.add(body.get());
                    break;
                }
                current = current.get().getRawSuperclass();
            }
        }
        return result;
    }
}
