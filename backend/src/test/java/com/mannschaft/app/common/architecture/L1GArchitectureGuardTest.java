package com.mannschaft.app.common.architecture;

import com.mannschaft.app.common.annotation.TransitionalBridge;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.platform.commons.annotation.AnnotationSupport;
import org.junit.platform.commons.annotation.Testable;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;

/** L1-G の本番全量番人。取り込みは共有 {@link ProductionClasses} のみを使う。 */
@Tag(ArchUnitTestTag.ARCHUNIT)
class KernelNoBusinessDependencyArchTest {

    private static final int BRIDGE_APPROVAL_CAP = 50;
    private static final Pattern ANONYMOUS_BINARY_NAME = Pattern.compile(".*\\$\\d+.*");
    private static final String LOMBOK_GENERATED = "lombok.Generated";

    @Test
    void 付録Aと後発16型がcommon全宣言型を一意に分類しkernel依存を検査する() {
        JavaClasses production = ProductionClasses.get();
        Map<String, String> classifications = classifications();
        assertThat(classifications.values()).allSatisfy(value -> assertThat(value)
            .isIn("kernel", "認可 interface", "業務返却"));
        Set<String> commonTypes = production.stream().filter(this::isDeclaredCommonType)
            .map(JavaClass::getName)
            .collect(java.util.stream.Collectors.toSet());
        assertThat(commonTypes).allSatisfy(name -> assertThat(classifications)
            .as("未分類common型: %s", name).containsKey(name));

        List<L1GArchitecturePolicy.TypeSpec> specs = commonTypes.stream()
            .filter(name -> !"業務返却".equals(classifications.get(name)))
            .map(production::get).map(type -> classifiedSpec(type, classifications.get(type.getName())))
            .toList();

        assertThat(L1GArchitecturePolicy.validateKernel(specs))
            .filteredOn(violation -> !"S3_GATE_AWAITING_OWNER".equals(violation.code())).isEmpty();
    }

    @Test
    void bridgeはkernel集計から除外し現行裁可一件だけを検証する() {
        List<L1GArchitecturePolicy.BridgeSpec> bridges = ProductionClasses.get().stream()
            .filter(type -> type.isAnnotatedWith(TransitionalBridge.class))
            .map(this::bridgeSpec)
            .toList();
        Map<String, L1GArchitecturePolicy.BridgeApproval> approvals = approvedBridges();

        System.out.println("[L1-G diagnostic] 現行 @TransitionalBridge 件数=" + bridges.size());
        assertThat(L1GArchitecturePolicy.validateBridges(approvals, bridges, BRIDGE_APPROVAL_CAP)).isEmpty();
    }

    @Test
    void S3旧入口のBackgroundFeaturePolicy依存は担当付き診断として出力する() {
        JavaClass s3Listener = ProductionClasses.get()
            .get("com.mannschaft.app.common.storage.S3ObjectDeleteEventListener");
        List<L1GArchitecturePolicy.Violation> violations = L1GArchitecturePolicy.validateKernel(List.of(
            classifiedSpec(s3Listener, "kernel")));

        violations.stream().filter(violation -> "S3_GATE_AWAITING_OWNER".equals(violation.code()))
            .forEach(violation -> System.out.println("[L1-G diagnostic] " + violation.detail()));
    }

    private boolean isDeclaredCommonType(JavaClass type) {
        return type.getName().startsWith("com.mannschaft.app.common.")
            && !type.isAnonymousClass()
            && !ANONYMOUS_BINARY_NAME.matcher(type.getName()).matches()
            && !type.isAnnotatedWith(LOMBOK_GENERATED)
            && !type.getName().endsWith("package-info");
    }

    private L1GArchitecturePolicy.TypeSpec classifiedSpec(JavaClass type, String classification) {
        L1GArchitecturePolicy.TypeKind kind = "認可 interface".equals(classification)
            ? L1GArchitecturePolicy.TypeKind.AUTHORIZATION_INTERFACE : L1GArchitecturePolicy.TypeKind.KERNEL;
        return new L1GArchitecturePolicy.TypeSpec(type.getName(), kind,
            type.getDirectDependenciesFromSelf().stream().map(dep -> dep.getTargetClass().getName())
                .collect(java.util.stream.Collectors.toSet()));
    }

    private L1GArchitecturePolicy.BridgeSpec bridgeSpec(JavaClass type) {
        TransitionalBridge annotation;
        try {
            annotation = Class.forName(type.getName(), false, getClass().getClassLoader())
                .getAnnotation(TransitionalBridge.class);
        } catch (ClassNotFoundException e) {
            throw new AssertionError("本番 bridge 型を読み込めない: " + type.getName(), e);
        }
        return new L1GArchitecturePolicy.BridgeSpec(type.getName(), TransitionalBridge.class.getName(),
            annotation.reason(), annotation.removalLane());
    }

    private Map<String, L1GArchitecturePolicy.BridgeApproval> approvedBridges() {
        InputStream source = getClass().getResourceAsStream("/l1g/bridge-approvals.tsv");
        assertThat(source).as("bridge承認原本").isNotNull();
        Map<String, L1GArchitecturePolicy.BridgeApproval> approvals = new LinkedHashMap<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(source))) {
            for (String line; (line = reader.readLine()) != null;) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] columns = line.split("\\t", -1);
                assertThat(columns).hasSize(3);
                assertThat(columns[2]).as("bridge理由: %s", columns[0]).isNotBlank();
                assertThat(approvals.put(columns[0], new L1GArchitecturePolicy.BridgeApproval(columns[1])))
                    .as("重複bridge: %s", columns[0]).isNull();
            }
        } catch (IOException e) {
            throw new AssertionError("bridge承認原本を読めない", e);
        }
        assertThat(approvals).hasSize(50);
        return Map.copyOf(approvals);
    }

    private Map<String, String> classifications() {
        Map<String, String> classifications = new LinkedHashMap<>();
        readTsv("/l1g/common-classification.tsv", classifications, 2);
        readTsv("/l1g/common-classification-supplement.tsv", classifications, 2);
        return Map.copyOf(classifications);
    }

    private void readTsv(String path, Map<String, String> target, int columnsExpected) {
        InputStream source = getClass().getResourceAsStream(path);
        assertThat(source).as("分類原本: %s", path).isNotNull();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(source))) {
            for (String line; (line = reader.readLine()) != null;) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] columns = line.split("\\t", -1);
                assertThat(columns).hasSize(columnsExpected);
                if (!columns[0].startsWith("com.mannschaft.app.common.")) {
                    continue;
                }
                assertThat(target.put(columns[0], columns[1])).as("分類重複: %s", columns[0]).isNull();
            }
        } catch (IOException e) {
            throw new AssertionError("分類原本を読めない: " + path, e);
        }
    }
}

/** 暫定coreを付録A §3.1 の5領域以外へ広げない番人。 */
@Tag(ArchUnitTestTag.ARCHUNIT)
class ProvisionalCoreMembershipGuardTest {

    private static final Set<String> PROVISIONAL_CORE = Set.of(
        "auth", "role", "team", "organization", "membership");

    @Test
    void 暫定coreの所属は裁可済み五領域だけである() {
        assertThat(L1GArchitecturePolicy.validateCore(PROVISIONAL_CORE)).isEmpty();
    }
}

/** D-3/D-3T の例外 E を、空集合から厳格に育てる台帳。 */
@Tag(ArchUnitTestTag.ARCHUNIT)
class CrossDomainTransactionLedger {

    private static final List<L1GArchitecturePolicy.Entry> ENTRIES = List.of();

    @Test
    void E台帳は承認済みD3_D3Tキーとrollback根拠だけを受け入れる() {
        if (ENTRIES.isEmpty()) {
            assertThat(L1GArchitecturePolicy.verifyE(ENTRIES, Set.of())).isEmpty();
            return;
        }
        JavaClasses production = ProductionClasses.get();
        Set<L1GArchitecturePolicy.ExactKey> candidates = new java.util.LinkedHashSet<>();
        classes().should(CrossDomainTransactionalArchTest.notDependOnOtherDomainRepositories())
            .evaluate(production).getFailureReport().getDetails().forEach(key -> candidates.add(
                new L1GArchitecturePolicy.ExactKey(L1GArchitecturePolicy.GuardKind.D3, key)));
        classes().should(CrossDomainTransactionalTransitiveArchTest.notReachOtherDomainRepositories())
            .evaluate(production).getFailureReport().getDetails().forEach(key -> candidates.add(
                new L1GArchitecturePolicy.ExactKey(L1GArchitecturePolicy.GuardKind.D3T, key)));
        ENTRIES.forEach(this::assertRollbackEvidenceExists);
        assertThat(L1GArchitecturePolicy.verifyE(ENTRIES, candidates)).isEmpty();
    }

    private void assertRollbackEvidenceExists(L1GArchitecturePolicy.Entry entry) {
        String[] reference = entry.atomicRollbackEvidence().split("#", -1);
        assertThat(reference).as("rollback根拠形式: %s", entry.atomicRollbackEvidence()).hasSize(2);
        try {
            Class<?> type = Class.forName(reference[0], false, getClass().getClassLoader());
            assertThat(java.util.Arrays.stream(type.getDeclaredMethods()).anyMatch(method ->
                method.getName().equals(reference[1]) && isRollbackEvidenceMethod(method)))
                .as("rollback根拠: %s", entry.atomicRollbackEvidence()).isTrue();
        } catch (ClassNotFoundException e) {
            throw new AssertionError("rollback根拠のクラスがない: " + entry.atomicRollbackEvidence(), e);
        }
    }

    static boolean isRollbackEvidenceMethod(java.lang.reflect.Method method) {
        return AnnotationSupport.isAnnotated(method, Testable.class)
            && method.getDeclaringClass().getProtectionDomain().getCodeSource() != null
            && CrossDomainTransactionLedger.class.getProtectionDomain().getCodeSource() != null
            && method.getDeclaringClass().getProtectionDomain().getCodeSource().getLocation()
                .equals(CrossDomainTransactionLedger.class.getProtectionDomain().getCodeSource().getLocation());
    }

    @Test
    void rollbackEvidenceProbe() {
        // Eのrollback根拠が参照できる実JUnitメソッドであることの最小検体。
    }
}
