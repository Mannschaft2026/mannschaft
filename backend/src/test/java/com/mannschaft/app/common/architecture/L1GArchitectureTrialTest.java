package com.mannschaft.app.common.architecture;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * L1-G の受入試練（G01〜G06・G14）。
 *
 * <p>候補50件は裁可済みだが、本試練は付録Aで確定済みの小検体だけを固定する。
 * production の分類一覧、D-3/D-3T、{@link DomainPackages}、freeze store はこの試練の
 * 担当外であり、変更してはならない。</p>
 *
 * <p>試練は {@link L1GArchitecturePolicy} の動作を呼ぶ。各異常検体で具体的な違反コードを
 * 要求するため、コメントへの単語追加、空実装、凍結への退避では緑にならない。</p>
 */
@Tag(ArchUnitTestTag.ARCHUNIT)
class L1GArchitectureTrialTest {

    private static final Set<String> CORE = Set.of(
        "auth", "role", "team", "organization", "membership");
    private static final String BRIDGE_ANNOTATION =
        "com.mannschaft.app.common.annotation.TransitionalBridge";

    @Test
    void G01_kernel残置型と認可interfaceの業務および暫定core直接依存を拒否する() {
        List<L1GArchitecturePolicy.Violation> violations = L1GArchitecturePolicy.validateKernel(List.of(
            kernel("com.mannschaft.app.common.storage.S3StorageService", "com.mannschaft.app.billing.api.PlanApi"),
            authorization("com.mannschaft.app.common.AccessControlService",
                "com.mannschaft.app.role.service.DefaultAccessControlService")));

        assertThat(violations).extracting(L1GArchitecturePolicy.Violation::code)
            .contains("KERNEL_BUSINESS_DEPENDENCY", "AUTHORIZATION_CORE_DEPENDENCY");
    }

    @Test
    void G02_旧commonのS3待機入口はBackgroundFeaturePolicyとModeの担当付き診断へ送る() {
        List<L1GArchitecturePolicy.Violation> violations = L1GArchitecturePolicy.validateKernel(List.of(
            kernel("com.mannschaft.app.common.storage.S3ObjectDeleteEventListener",
                "com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy",
                "com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode")));

        assertThat(violations).extracting(L1GArchitecturePolicy.Violation::code)
            .contains("S3_GATE_AWAITING_OWNER");
        assertThat(violations).extracting(L1GArchitecturePolicy.Violation::detail)
            .anySatisfy(detail -> assertThat(detail)
                .contains("BackgroundFeaturePolicy", "BackgroundFeatureMode", "L1-R＋L2 admin"));
    }

    @Test
    void G03_新規common型が分類なしでkernel例外になることを拒否する() {
        List<L1GArchitecturePolicy.Violation> violations = L1GArchitecturePolicy.validateKernel(List.of(
            new L1GArchitecturePolicy.TypeSpec("com.mannschaft.app.common.NewUnclassifiedType",
                null, Set.of())));

        assertThat(violations).extracting(L1GArchitecturePolicy.Violation::code)
            .contains("KERNEL_TYPE_UNCLASSIFIED");
    }

    @Test
    void G04_橋渡しは正本annotationと承認済みFQCNと非空理由と撤去レーンを要求する() {
        Map<String, L1GArchitecturePolicy.BridgeApproval> approvals = Map.of(
            "com.mannschaft.app.common.NameResolverService",
            new L1GArchitecturePolicy.BridgeApproval("L1-R"));
        List<L1GArchitecturePolicy.BridgeSpec> bridges = List.of(
            bridge("com.mannschaft.app.common.NameResolverService", "not-the-canonical-annotation", "", "L2"),
            bridge("com.mannschaft.app.common.UnapprovedBridge", BRIDGE_ANNOTATION,
                "互換利用者が残る", "L1-R"));

        List<L1GArchitecturePolicy.Violation> violations =
            L1GArchitecturePolicy.validateBridges(approvals, bridges, 2);

        assertThat(violations).extracting(L1GArchitecturePolicy.Violation::code)
            .contains("BRIDGE_CANONICAL_ANNOTATION", "BRIDGE_REASON_EMPTY", "BRIDGE_REMOVAL_LANE_INVALID",
                "BRIDGE_FQCN_UNAPPROVED");
    }

    @Test
    void G05_橋渡し上限はN_minus_1_N_N_plus_1とannotationすり替えを判定する() {
        Map<String, L1GArchitecturePolicy.BridgeApproval> approvals = Map.of(
            "a.Bridge", new L1GArchitecturePolicy.BridgeApproval("L1-R"),
            "b.Bridge", new L1GArchitecturePolicy.BridgeApproval("L1-R"),
            "c.Bridge", new L1GArchitecturePolicy.BridgeApproval("L1-R"));

        assertThat(L1GArchitecturePolicy.validateBridges(approvals, List.of(), 2)).isEmpty();
        assertThat(L1GArchitecturePolicy.validateBridges(approvals,
            List.of(bridge("a.Bridge", BRIDGE_ANNOTATION, "利用者移行中", "L1-R")), 2)).isEmpty();
        assertThat(L1GArchitecturePolicy.validateBridges(approvals,
            List.of(bridge("a.Bridge", BRIDGE_ANNOTATION, "利用者移行中", "L1-R"),
                bridge("b.Bridge", BRIDGE_ANNOTATION, "利用者移行中", "L1-R")), 2)).isEmpty();
        assertThat(L1GArchitecturePolicy.validateBridges(approvals,
            List.of(bridge("a.Bridge", BRIDGE_ANNOTATION, "利用者移行中", "L1-R"),
                bridge("b.Bridge", BRIDGE_ANNOTATION, "利用者移行中", "L1-R"),
                bridge("c.Bridge", BRIDGE_ANNOTATION, "利用者移行中", "L1-R")), 2))
            .extracting(L1GArchitecturePolicy.Violation::code).contains("BRIDGE_CAP_EXCEEDED");
        assertThat(L1GArchitecturePolicy.validateBridges(approvals,
            List.of(bridge("a.Bridge", "com.example.TransitionalBridge", "利用者移行中", "L1-R")), 2))
            .extracting(L1GArchitecturePolicy.Violation::code).contains("BRIDGE_CANONICAL_ANNOTATION");
    }

    @Test
    void G06_暫定coreは5領域ちょうどであり漏れと余分を拒否する() {
        assertThat(L1GArchitecturePolicy.validateCore(CORE)).isEmpty();
        assertThat(L1GArchitecturePolicy.validateCore(Set.of("auth", "role", "team", "organization")))
            .extracting(L1GArchitecturePolicy.Violation::code).contains("CORE_DOMAIN_MISSING");
        assertThat(L1GArchitecturePolicy.validateCore(Set.of(
            "auth", "role", "team", "organization", "membership", "notification")))
            .extracting(L1GArchitecturePolicy.Violation::code).contains("CORE_DOMAIN_EXTRA");
    }

    /** E条件 G05/G06: 承認済みEだけを監査し、D-3/D-3Tのraw全件との被覆を要求しない。 */
    @Test
    void G14_E台帳はD3_D3T種別とexactキーとatomicRollback根拠を監査する() {
        L1GArchitecturePolicy.ExactKey d3 = new L1GArchitecturePolicy.ExactKey(
            L1GArchitecturePolicy.GuardKind.D3,
            "a.Entry (domain 'a', @Transactional) depends on other-domain repository "
                + "b.repository.BRepository (domain 'b')");
        L1GArchitecturePolicy.ExactKey d3t = new L1GArchitecturePolicy.ExactKey(
            L1GArchitecturePolicy.GuardKind.D3T,
            "@Transactional entry a.Entry.write(java.lang.String) (domain 'a') reaches "
                + "other-domain repository c.repository.CRepository (domain 'c') [D-3T]");
        Set<L1GArchitecturePolicy.ExactKey> approved = Set.of(d3, d3t);

        List<L1GArchitecturePolicy.Entry> valid = List.of(
            entry(d3), entry(d3t));
        assertThat(L1GArchitecturePolicy.verifyE(valid, approved)).isEmpty();
        L1GArchitecturePolicy.ExactKey unregisteredRaw = new L1GArchitecturePolicy.ExactKey(
            L1GArchitecturePolicy.GuardKind.D3,
            "unregistered.Entry (domain 'x', @Transactional) depends on other-domain repository "
                + "y.repository.YRepository (domain 'y')");
        assertThat(L1GArchitecturePolicy.verifyE(List.of(), Set.of()))
            .as("未登録raw %s が存在しても、E台帳が空であることは適合する", unregisteredRaw)
            .isEmpty();

        List<L1GArchitecturePolicy.Entry> invalid = List.of(
            entry(d3), entry(d3),
            new L1GArchitecturePolicy.Entry(new L1GArchitecturePolicy.ExactKey(
                L1GArchitecturePolicy.GuardKind.D3T, d3.violationKey()), "", "", "", ""));
        assertThat(L1GArchitecturePolicy.verifyE(invalid, approved))
            .extracting(L1GArchitecturePolicy.Violation::code)
            .contains("E_DUPLICATE", "E_STALE_KEY", "E_REASON_EMPTY",
                "E_F_ALTERNATIVE_NOT_IMPOSSIBLE", "E_REVIEW_CONDITION_EMPTY", "E_ATOMIC_ROLLBACK_EVIDENCE_EMPTY");
    }

    @Test
    void G14_rollback根拠は同一test出力のJUnitメソッドだけを許す() throws Exception {
        assertThat(CrossDomainTransactionLedger.isRollbackEvidenceMethod(
            CrossDomainTransactionLedger.class.getDeclaredMethod("rollbackEvidenceProbe"))).isTrue();
        assertThat(CrossDomainTransactionLedger.isRollbackEvidenceMethod(String.class.getDeclaredMethod("isEmpty")))
            .isFalse();
        assertThat(CrossDomainTransactionLedger.isRollbackEvidenceMethod(
            L1GArchitectureTrialTest.class.getDeclaredMethod("rollbackEvidenceHelper"))).isFalse();
    }

    private static void rollbackEvidenceHelper() {
        // @Test のない同一test出力helperは証拠にできない。
    }

    private static L1GArchitecturePolicy.TypeSpec kernel(String fqcn, String... dependencies) {
        return new L1GArchitecturePolicy.TypeSpec(fqcn, L1GArchitecturePolicy.TypeKind.KERNEL,
            Set.of(dependencies));
    }

    private static L1GArchitecturePolicy.TypeSpec authorization(String fqcn, String... dependencies) {
        return new L1GArchitecturePolicy.TypeSpec(fqcn, L1GArchitecturePolicy.TypeKind.AUTHORIZATION_INTERFACE,
            Set.of(dependencies));
    }

    private static L1GArchitecturePolicy.BridgeSpec bridge(
            String fqcn, String annotation, String reason, String removalLane) {
        return new L1GArchitecturePolicy.BridgeSpec(fqcn, annotation, reason, removalLane);
    }

    private static L1GArchitecturePolicy.Entry entry(L1GArchitecturePolicy.ExactKey key) {
        return new L1GArchitecturePolicy.Entry(key, "同一tx以外では不変条件が破綻する",
            "Fの予約と補償では中間状態を観測可能にする", "外部契約が変わる時",
            "AtomicRollbackIT#rollback");
    }
}

/**
 * L1-G 番人の試練専用の仮骨格。
 *
 * <p>後続greenで実番人の判定へ置き換えるまで、意図的に違反を返さない。
 * 従って上の異常検体は
 * AssertionError となる。production の全量走査や既存D-3/D-3T・freezeへの変更は
 * ここに持ち込まない。</p>
 */
final class L1GArchitecturePolicy {

    enum TypeKind { KERNEL, AUTHORIZATION_INTERFACE, BUSINESS_RETURN }

    enum GuardKind { D3, D3T }

    record TypeSpec(String fqcn, TypeKind kind, Set<String> directDependencies) { }

    record BridgeApproval(String removalLane) { }

    record BridgeSpec(String fqcn, String annotationFqcn, String reason, String removalLane) { }

    /** D-3はDependencyのraw message、D-3Tはfreeze keyのentry signature/repositoryを保持する。 */
    record ExactKey(GuardKind guardKind, String violationKey) { }

    record Entry(ExactKey key, String reason, String fAlternativeImpossible,
                 String reviewCondition, String atomicRollbackEvidence) { }

    record Violation(String code, String subject, String detail) { }

    private L1GArchitecturePolicy() {
    }

    static List<Violation> validateKernel(Collection<TypeSpec> types) {
        List<Violation> violations = new ArrayList<>();
        for (TypeSpec type : types) {
            if (type.kind() == null) {
                violations.add(new Violation("KERNEL_TYPE_UNCLASSIFIED", type.fqcn(),
                    "付録Aにない common 型を kernel 例外にできない"));
                continue;
            }
            for (String dependency : type.directDependencies()) {
                if (isBusinessDependency(dependency)) {
                    String code = type.kind() == TypeKind.AUTHORIZATION_INTERFACE
                        ? "AUTHORIZATION_CORE_DEPENDENCY" : "KERNEL_BUSINESS_DEPENDENCY";
                    violations.add(new Violation(code, type.fqcn(), dependency));
                }
                if (isAwaitingS3Gate(type.fqcn(), dependency)) {
                    violations.add(new Violation("S3_GATE_AWAITING_OWNER", type.fqcn(),
                        "BackgroundFeaturePolicy / BackgroundFeatureMode は L1-R＋L2 admin の担当"));
                }
            }
        }
        return List.copyOf(violations);
    }

    static List<Violation> validateBridges(Map<String, BridgeApproval> approvals,
                                            List<BridgeSpec> bridges, int cap) {
        List<Violation> violations = new ArrayList<>();
        if (bridges.size() > cap) {
            violations.add(new Violation("BRIDGE_CAP_EXCEEDED", "@TransitionalBridge",
                "承認上限 " + cap + " 件を超えた"));
        }
        for (BridgeSpec bridge : bridges) {
            if (!"com.mannschaft.app.common.annotation.TransitionalBridge".equals(bridge.annotationFqcn())) {
                violations.add(new Violation("BRIDGE_CANONICAL_ANNOTATION", bridge.fqcn(), bridge.annotationFqcn()));
            }
            if (bridge.reason() == null || bridge.reason().isBlank()) {
                violations.add(new Violation("BRIDGE_REASON_EMPTY", bridge.fqcn(), "reason が空"));
            }
            BridgeApproval approval = approvals.get(bridge.fqcn());
            if (approval == null) {
                violations.add(new Violation("BRIDGE_FQCN_UNAPPROVED", bridge.fqcn(), "承認済み集合にない"));
            } else if (!approval.removalLane().equals(bridge.removalLane())) {
                violations.add(new Violation("BRIDGE_REMOVAL_LANE_INVALID", bridge.fqcn(), bridge.removalLane()));
            }
        }
        return List.copyOf(violations);
    }

    static List<Violation> validateCore(Set<String> domains) {
        Set<String> expected = Set.of("auth", "role", "team", "organization", "membership");
        List<Violation> violations = new ArrayList<>();
        for (String domain : expected) {
            if (!domains.contains(domain)) {
                violations.add(new Violation("CORE_DOMAIN_MISSING", domain, "暫定core固定領域にない"));
            }
        }
        for (String domain : domains) {
            if (!expected.contains(domain)) {
                violations.add(new Violation("CORE_DOMAIN_EXTRA", domain, "裁可なしの暫定core追加"));
            }
        }
        return List.copyOf(violations);
    }

    static List<Violation> verifyE(List<Entry> entries, Set<ExactKey> approvedKeys) {
        List<Violation> violations = new ArrayList<>();
        Set<ExactKey> seen = new HashSet<>();
        for (Entry entry : entries) {
            if (!seen.add(entry.key())) {
                violations.add(new Violation("E_DUPLICATE", entry.key().violationKey(), "重複"));
            }
            if (!approvedKeys.contains(entry.key())) {
                violations.add(new Violation("E_STALE_KEY", entry.key().violationKey(), "D-3/D-3T照合不能"));
            }
            if (blank(entry.reason())) {
                violations.add(new Violation("E_REASON_EMPTY", entry.key().violationKey(), "理由が空"));
            }
            if (blank(entry.fAlternativeImpossible())) {
                violations.add(new Violation("E_F_ALTERNATIVE_NOT_IMPOSSIBLE",
                    entry.key().violationKey(), "F不能根拠が空"));
            }
            if (blank(entry.reviewCondition())) {
                violations.add(new Violation("E_REVIEW_CONDITION_EMPTY",
                    entry.key().violationKey(), "見直し条件が空"));
            }
            if (blank(entry.atomicRollbackEvidence())) {
                violations.add(new Violation("E_ATOMIC_ROLLBACK_EVIDENCE_EMPTY",
                    entry.key().violationKey(), "rollback根拠が空"));
            }
        }
        return List.copyOf(violations);
    }

    private static boolean isBusinessDependency(String dependency) {
        return dependency.startsWith("com.mannschaft.app.")
            && !dependency.startsWith("com.mannschaft.app.common.");
    }

    private static boolean isAwaitingS3Gate(String fqcn, String dependency) {
        return fqcn.contains("S3") && dependency.startsWith("com.mannschaft.app.common.backgroundgate.");
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
