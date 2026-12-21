package com.mannschaft.app.common.architecture;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.common.gatereadonly.CleanGate;
import com.mannschaft.app.common.gatereadonly.ViolatingGates;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.EvaluationResult;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.TestInstance;

import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

/** 門の読み取り専用番人（{@link ScopeContentAccessGateReadOnlyArchTest}）の自己検査。違反するダミーの門で赤になる。 */
@Tag(ArchUnitTestTag.ARCHUNIT)
// 取り込み結果をテストクラス内で共有する（backend/.claudecode.md §30。メソッドごとの再取り込みを避ける）。
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ScopeContentAccessGateReadOnlyGuardConditionTest {

    private final JavaClasses fixtureClasses = new ClassFileImporter()
        .importPackages("com.mannschaft.app.common.gatereadonly");

    @Test
    void 番人の対象は本物の門の完全修飾名である() {
        assertThat(ScopeContentAccessGateReadOnlyArchTest.GATE_CLASS_NAME)
            .isEqualTo(ScopeContentAccessGate.class.getName());
        assertThat(ScopeContentAccessGateReadOnlyArchTest.EXTENDED_SCOPE_GATE_CLASS_NAME)
            .isEqualTo(ExtendedScopeGate.class.getName());
        // CMP-261008-1704（試練）: 3 件目は IF の FollowBatchService（唯一の実装へ展開して検査するポート）
        assertThat(ScopeContentAccessGateReadOnlyArchTest.FOLLOW_BATCH_SERVICE_CLASS_NAME)
            .isEqualTo("com.mannschaft.app.common.visibility.FollowBatchService");
        // 認可境界は「読み取り専用の門」の全件（番人の対象 3 件）と過不足なく一致する。陣が門を足すときはここへ 1 行足す
        assertThat(CrossDomainTransactionalTransitiveArchTest.AUTHORIZATION_BOUNDARIES)
            .containsExactlyInAnyOrder(ScopeContentAccessGateReadOnlyArchTest.GATE_CLASS_NAME,
                ScopeContentAccessGateReadOnlyArchTest.EXTENDED_SCOPE_GATE_CLASS_NAME,
                ScopeContentAccessGateReadOnlyArchTest.FOLLOW_BATCH_SERVICE_CLASS_NAME);
    }

    @Test
    void 本物の門は読み取り専用である() {
        JavaClasses production = ProductionClasses.get();
        assertThat(ScopeContentAccessGateReadOnlyArchTest.findViolations(
            production.get(ScopeContentAccessGate.class), production)).isEmpty();
        assertThat(ScopeContentAccessGateReadOnlyArchTest.findViolations(
            production.get(ExtendedScopeGate.class), production)).isEmpty();
        // CMP-261008-1704（試練）: 3 件目の IF は唯一の実装へ展開して検査する
        assertThat(ScopeContentAccessGateReadOnlyArchTest.findPortViolations(
            production.get(ScopeContentAccessGateReadOnlyArchTest.FOLLOW_BATCH_SERVICE_CLASS_NAME), production))
            .isEmpty();
    }

    @Test
    void 読み取りだけの門は合格する() {
        assertThat(detect(CleanGate.class)).isEmpty();
    }

    @Test
    void readOnlyでないTransactionalはクラスでもメソッドでも赤になる() {
        assertThat(detect(ViolatingGates.WriteTransactionalClassGate.class))
            .anyMatch(v -> v.contains("readOnly = true でない"));
        assertThat(detect(ViolatingGates.WriteTransactionalMethodGate.class))
            .anyMatch(v -> v.contains("readOnly = true でない"));
    }

    @Test
    void 中継を経由したRepositoryのsaveは赤になる() {
        assertThat(detect(ViolatingGates.SaveThroughHelperGate.class))
            .anyMatch(v -> v.contains("GateFixtureRepository.save()") && v.contains("WriteHelper.write()"));
    }

    @Test
    void interfaceの実装を経由したdeleteは赤になる() {
        assertThat(detect(ViolatingGates.DeleteThroughPortGate.class))
            .anyMatch(v -> v.contains("GateFixtureRepository.deleteById()"));
    }

    @Test
    void Modifyingの付いたメソッドは赤になる() {
        assertThat(detect(ViolatingGates.ModifyingGate.class))
            .anyMatch(v -> v.contains("GateFixtureRepository.bulkTouch()"));
    }

    @Test
    void 悲観ロックは赤になる() {
        assertThat(detect(ViolatingGates.LockAnnotationGate.class)).anyMatch(v -> v.contains("@Lock"));
        assertThat(detect(ViolatingGates.ForUpdateQueryGate.class)).anyMatch(v -> v.contains("FOR UPDATE"));
        assertThat(detect(ViolatingGates.EntityManagerLockGate.class)).anyMatch(v -> v.contains("PESSIMISTIC_WRITE"));
    }

    @Test
    void EntityManagerの書き込みは赤になる() {
        assertThat(detect(ViolatingGates.EntityManagerWriteGate.class))
            .anyMatch(v -> v.contains("EntityManager.persist()"));
    }

    // ---- 本番と同じ DSL の経路（ArchRule.evaluate）での自己検査 ----
    // ArchCondition.init() に渡るのは that() で絞った後の集合なので、直接判定が赤でも DSL では緑になりうる
    // （門に絞ると interface の実装の索引が空になり、DeleteThroughPortGate を見逃していた）。

    @Test
    void DSL経由でもinterfaceの実装を経由したdeleteは赤になる() {
        EvaluationResult result = evaluate(ViolatingGates.DeleteThroughPortGate.class);
        assertThat(result.hasViolation()).isTrue();
        assertThat(result.getFailureReport().getDetails())
            .anyMatch(v -> v.contains("GateFixtureRepository.deleteById()"));
    }

    @TestFactory
    Stream<DynamicTest> DSL経由でも違反するダミーの門はすべて赤になり直接判定と同じ違反を出す() {
        return Stream.of(ViolatingGates.class.getDeclaredClasses())
            .filter(gate -> gate.getSimpleName().endsWith("Gate"))
            .map(gate -> dynamicTest(gate.getSimpleName(), () -> {
                List<String> direct = detect(gate);
                assertThat(direct).as("直接判定で赤になる前提").isNotEmpty();
                List<String> details = evaluate(gate).getFailureReport().getDetails();
                assertThat(details).hasSameSizeAs(direct);
                for (String violation : direct) {
                    assertThat(details).anyMatch(detail -> detail.contains(violation));
                }
            }));
    }

    @Test
    void DSL経由でも読み取りだけの門は合格する() {
        assertThat(evaluate(CleanGate.class).hasViolation()).isFalse();
    }

    @Test
    void DSL経由で門が取り込みに無ければ赤になる() {
        EvaluationResult result = ScopeContentAccessGateReadOnlyArchTest
            .readOnlyGateRule("com.mannschaft.app.common.gatereadonly.NoSuchGate").evaluate(fixtureClasses);
        assertThat(result.hasViolation()).isTrue();
        assertThat(result.getFailureReport().getDetails()).anyMatch(v -> v.contains("取り込みに無い"));
    }

    @Test
    void 本番の規則をDSL経由で本番の全クラスに評価すると合格する() {
        assertThat(ScopeContentAccessGateReadOnlyArchTest.gate_should_be_read_only_authorization_port
            .evaluate(ProductionClasses.get()).hasViolation()).isFalse();
    }

    private EvaluationResult evaluate(Class<?> gate) {
        return ScopeContentAccessGateReadOnlyArchTest.readOnlyGateRule(gate.getName()).evaluate(fixtureClasses);
    }

    private List<String> detect(Class<?> gate) {
        return ScopeContentAccessGateReadOnlyArchTest.findViolations(fixtureClasses.get(gate), fixtureClasses);
    }
}
