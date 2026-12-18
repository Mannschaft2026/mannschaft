package com.mannschaft.app.common.architecture;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.recruitment.service.TeamWaiverScopeLock;
import com.mannschaft.app.recruitment.transitivetx.WaiverScopeReadLockOtherEntryFixture;
import com.mannschaft.app.team.repository.TeamRepository;
import com.mannschaft.app.team.service.TeamWaiverScopeLockAdapter;
import com.mannschaft.app.resident.transitivetx.ClassTransactionalFixture;
import com.mannschaft.app.resident.transitivetx.GateBoundaryFixture;
import org.junit.jupiter.api.Tag;
import com.mannschaft.app.resident.transitivetx.InheritedClassTransactionalFixture;
import com.mannschaft.app.resident.transitivetx.TransitiveTransactionalFixture;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** D-3T の本番判定ロジックを fixture で固定するメタテスト。 */
@Tag(ArchUnitTestTag.ARCHUNIT)
// 取り込み結果をテストクラス内で共有する（backend/.claudecode.md §30。メソッドごとの再取り込みを避ける）。
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CrossDomainTransactionalTransitiveGuardConditionTest {

    private final JavaClasses fixtureClasses = new ClassFileImporter().importPackages(
        "com.mannschaft.app.resident.transitivetx",
        "com.mannschaft.app.resident.repository",
        "com.mannschaft.app.membership.transitivetx",
        "com.mannschaft.app.role.transitivetx",
        "com.mannschaft.app.proxy.repository",
        "com.mannschaft.app.common.transitivetx");

    /** 門の境界検証用の取り込み。最初に使うテストで1回だけ解析し、以降は共有する。 */
    private JavaClasses gateClasses;

    @Test
    void C09共有ロックの実アダプタでも別のTransactional入口からは越境違反になる() {
        JavaClasses imported = new ClassFileImporter().importClasses(
                WaiverScopeReadLockOtherEntryFixture.class, TeamWaiverScopeLock.class,
                TeamWaiverScopeLockAdapter.class, TeamRepository.class);
        JavaClass fixture = imported.get(WaiverScopeReadLockOtherEntryFixture.class);
        assertThat(CrossDomainTransactionalTransitiveArchTest.findViolations(fixture, imported))
                .singleElement()
                .satisfies(violation -> {
                    assertThat(violation.entryFullName()).contains("lockFromOtherEntry");
                    assertThat(violation.repositoryType()).isEqualTo(TeamRepository.class.getName());
                    assertThat(violation.diagnosticPath())
                            .contains("TeamWaiverScopeLock.lockForWaiver(")
                            .contains("TeamRepository.findByIdForShare(");
                });
    }

    @Test
    void C09募集確定のみが対応する所有者の共有読取ロックを取れる() {
        String confirm =
                "com.mannschaft.app.recruitment.service.RecruitmentNoShowWaiverService.confirm("
                    + "com.mannschaft.app.recruitment.service.RecruitmentNoShowWaiverCommand)";
        String team = "com.mannschaft.app.team.service.TeamWaiverScopeLockAdapter.lockForWaiver(java.lang.Long)";
        String organization = "com.mannschaft.app.organization.service.OrganizationWaiverScopeLockAdapter.lockForWaiver(java.lang.Long)";
        String teamRead = "com.mannschaft.app.team.repository.TeamRepository.findByIdForShare(java.lang.Long)";
        String organizationRead = "com.mannschaft.app.organization.repository.OrganizationRepository.findByIdForShare(java.lang.Long)";

        assertThat(CrossDomainTransactionalTransitiveArchTest.isAuditedWaiverScopeReadLock(
                confirm, team, teamRead)).isTrue();
        assertThat(CrossDomainTransactionalTransitiveArchTest.isAuditedWaiverScopeReadLock(
                confirm, organization, organizationRead)).isTrue();
        assertThat(CrossDomainTransactionalTransitiveArchTest.isAuditedWaiverScopeReadLock(
                confirm.replace(".confirm(", ".preview("), team, teamRead)).isFalse();
        assertThat(CrossDomainTransactionalTransitiveArchTest.isAuditedWaiverScopeReadLock(
                confirm, team, organizationRead)).isFalse();
        assertThat(CrossDomainTransactionalTransitiveArchTest.isAuditedWaiverScopeReadLock(
                confirm, team.replace("Long", "Integer"), teamRead)).isFalse();
        assertThat(CrossDomainTransactionalTransitiveArchTest.isAuditedWaiverScopeReadLock(
                confirm, organization, organizationRead.replace("findByIdForShare", "deleteById"))).isFalse();
    }

    @Test
    void メソッド委譲を三段辿って別ドメインRepositoryを検出する() {
        List<CrossDomainTransactionalTransitiveArchTest.TransitiveViolation> violations =
            detect(TransitiveTransactionalFixture.class);
        assertThat(violations).filteredOn(v -> v.entryFullName().contains("execute"))
            .singleElement()
            .satisfies(v -> {
                assertThat(v.repositoryType())
                    .isEqualTo("com.mannschaft.app.proxy.repository.TransitiveProxyRepository");
                assertThat(v.diagnosticPath())
                    .contains("MembershipBridge.forward()")
                    .contains("RoleBridge.forward()")
                    .contains("TransitiveProxyRepository.save()");
            });
    }

    @Test
    void constructor呼び出しとcommon中継も探索する() {
        assertThat(detect(TransitiveTransactionalFixture.class))
            .filteredOn(v -> v.entryFullName().contains("constructThroughCommon"))
            .singleElement()
            .satisfies(v -> assertThat(v.diagnosticPath())
                .contains("CommonConstructorBridge.<init>()")
                .contains("TransitiveProxyRepository.<init>()"));
    }

    @Test
    void 循環とdiamondは停止し入口とRepository型で一件へ重複排除する() {
        List<CrossDomainTransactionalTransitiveArchTest.TransitiveViolation> violations =
            detect(TransitiveTransactionalFixture.class);
        assertThat(violations.stream().filter(v -> v.entryFullName().contains("cycle"))).hasSize(1);
        assertThat(violations.stream().filter(v -> v.entryFullName().contains("diamond"))).hasSize(1);
    }

    @Test
    void 同一ドメインRepositoryと非Transactional入口は違反にしない() {
        assertThat(detect(TransitiveTransactionalFixture.class))
            .noneMatch(v -> v.repositoryType().contains("TransitiveResidentRepository"))
            .noneMatch(v -> v.entryFullName().contains("notTransactional"));
    }

    @Test
    void readOnlyとprivateHelperは通常のTransactional入口として検出する() {
        assertThat(detect(TransitiveTransactionalFixture.class))
            .extracting(CrossDomainTransactionalTransitiveArchTest.TransitiveViolation::entryFullName)
            .anyMatch(name -> name.contains("readOnly"))
            .anyMatch(name -> name.contains("throughPrivateHelper"));
    }

    @Test
    void 未呼出しの別overloadは探索しない() {
        assertThat(detect(TransitiveTransactionalFixture.class).stream()
            .filter(v -> v.entryFullName().contains("safeOverload"))).isEmpty();
    }

    @Test
    void 継承Repositoryメソッドへの呼び出しも検出する() {
        assertThat(detect(TransitiveTransactionalFixture.class))
            .filteredOn(v -> v.entryFullName().contains("inheritedRepository"))
            .singleElement()
            .satisfies(v -> assertThat(v.repositoryType()).contains("InheritedProxyRepository"));
    }

    @Test
    void 空入口と解決不能なinterface呼び出しは例外なく違反ゼロになる() {
        assertThat(detect(TransitiveTransactionalFixture.class))
            .noneMatch(v -> v.entryFullName().contains("empty"))
            .noneMatch(v -> v.entryFullName().contains("unresolved"));
    }

    @Test
    void classレベルTransactionalは宣言メソッドを入口にする() {
        assertThat(detect(ClassTransactionalFixture.class))
            .singleElement()
            .satisfies(v -> assertThat(v.entryFullName()).contains("execute"));
    }

    @Test
    void classレベルTransactionalは継承したアプリ内メソッドも論理入口にする() {
        assertThat(detect(InheritedClassTransactionalFixture.class))
            .singleElement()
            .satisfies(v -> assertThat(v.entryFullName())
                .contains("InheritedClassTransactionalFixture.inheritedExecute")
                .contains("inherited from"));
    }

    @Test
    void 認可境界は裁定済みの読み取り専用ポート3件を完全修飾名で指す() {
        // CMP-261008-1704 マスター御裁可（最終）1: IF の FollowBatchService を読取側境界の 3 件目に加える（試練）
        assertThat(CrossDomainTransactionalTransitiveArchTest.AUTHORIZATION_BOUNDARIES)
            .containsExactlyInAnyOrder(ScopeContentAccessGate.class.getName(),
                "com.mannschaft.app.common.featuregate.ExtendedScopeGate",
                "com.mannschaft.app.common.visibility.FollowBatchService")
            .noneMatch(name -> name.contains("*") || name.endsWith(".."));
    }

    @Test
    void 共通の門では展開を止める() {
        JavaClasses classes = gateBoundaryClasses();
        JavaClass fixture = classes.get(GateBoundaryFixture.class);
        // 前提: 境界が無ければ、門の先の role / membership の Repository まで届く（境界が検出を消していることの確認）。
        assertThat(CrossDomainTransactionalTransitiveArchTest.findViolations(fixture, classes, Set.of()))
            .filteredOn(v -> v.entryFullName().contains("readThroughGate"))
            .isNotEmpty()
            .allSatisfy(v -> assertThat(v.diagnosticPath()).contains("ScopeContentAccessGate."));
        // 本番の境界では、門を呼ぶ入口は違反にならない。
        assertThat(CrossDomainTransactionalTransitiveArchTest.findViolations(fixture, classes))
            .noneMatch(v -> v.entryFullName().contains("readThroughGate"));
    }

    @Test
    void 門以外のcommon中継は境界があっても引き続き探索する() {
        JavaClasses classes = gateBoundaryClasses();
        assertThat(CrossDomainTransactionalTransitiveArchTest.findViolations(
                classes.get(GateBoundaryFixture.class), classes))
            .filteredOn(v -> v.entryFullName().contains("throughOtherCommonRelay"))
            .singleElement()
            .satisfies(v -> assertThat(v.diagnosticPath())
                .contains("CommonConstructorBridge.<init>()")
                .contains("TransitiveProxyRepository.<init>()"));
    }

    @Test
    void DSL経由の評価は直接判定と同じ違反を出す() {
        // ArchCondition.init() に渡るのは that() で絞った後の集合なので、索引が欠けると DSL でだけ見逃す。
        // 本番と同じ規則（凍結前）を DSL の経路で評価し、取り込み全体を渡した直接判定と一致することを確かめる。
        for (JavaClasses classes : List.of(fixtureClasses, gateBoundaryClasses())) {
            Set<String> direct = classes.stream()
                .flatMap(clazz -> CrossDomainTransactionalTransitiveArchTest.findViolations(clazz, classes).stream())
                .map(CrossDomainTransactionalTransitiveArchTest.TransitiveViolation::freezeKey)
                .collect(Collectors.toSet());
            assertThat(direct).isNotEmpty();
            List<String> details = CrossDomainTransactionalTransitiveArchTest.transitiveRule()
                .evaluate(classes).getFailureReport().getDetails();
            assertThat(details).hasSameSizeAs(direct);
            for (String key : direct) {
                assertThat(details).anyMatch(detail -> detail.contains(key));
            }
        }
    }

    private JavaClasses gateBoundaryClasses() {
        // fixture と、本物の門から role / membership の Repository へ届くまでの本番の一部（common 配下は fixture も含む）。
        if (gateClasses == null) {
            gateClasses = importGateBoundaryClasses();
        }
        return gateClasses;
    }

    private JavaClasses importGateBoundaryClasses() {
        return new ClassFileImporter().importPackages(
            "com.mannschaft.app.resident.transitivetx",
            "com.mannschaft.app.proxy.repository",
            "com.mannschaft.app.common",
            "com.mannschaft.app.role",
            "com.mannschaft.app.membership.repository");
    }

    private List<CrossDomainTransactionalTransitiveArchTest.TransitiveViolation> detect(
            Class<?> fixtureType) {
        JavaClass fixture = fixtureClasses.get(fixtureType);
        return CrossDomainTransactionalTransitiveArchTest.findViolations(fixture, fixtureClasses);
    }
}