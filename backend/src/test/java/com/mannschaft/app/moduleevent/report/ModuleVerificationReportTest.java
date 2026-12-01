package com.mannschaft.app.moduleevent.report;

import com.mannschaft.app.common.architecture.ArchUnitTestTag;
import com.mannschaft.modulithfixture.alpha.api.ApiType;
import com.mannschaft.modulithfixture.alpha.api.dto.DtoType;
import com.mannschaft.modulithfixture.alpha.api.hidden.UnexportedType;
import com.mannschaft.app.common.annotation.TransitionalBridge;
import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.core.importer.Location;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.modulith.core.ApplicationModules;
import org.springframework.modulith.core.ModulithMetadata;
import org.springframework.modulith.core.Violations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowable;

/** 小検体の実verifyから、違反ありでも成功する非空レポートの契約を検証する。 */
@Tag(ArchUnitTestTag.ARCHUNIT)
class ModuleVerificationReportTest {
    @TempDir Path temporary;

    @Test
    void 実verifyは検体の内部参照と循環を違反として返す() {
        Throwable failure = catchThrowable(() -> fixtureModules().verify());

        assertThat(failure).isInstanceOf(Violations.class);
        var violations = (Violations) failure;
        assertThat(violations.getMessages()).isNotEmpty();
        assertThat(violations.getMessage()).contains("non-exposed type", "Cycle detected");
    }

    @Test
    void 違反があっても処理は成功し非空レポートを残す() throws IOException {
        Path report = temporary.resolve("reports/modulith/fixture.txt");

        assertThatCode(() -> ModuleVerificationReport.write(fixtureModules(), report))
                .doesNotThrowAnyException();
        assertThat(Files.readString(report)).isNotBlank()
                .contains("com.mannschaft.modulithfixture", "non-exposed type", "Cycle detected");
    }

    @Test
    void 同名apiは親と明示子を統合するが未宣言の孫には再帰しない() {
        var api = fixtureModules().getModuleByName("alpha").orElseThrow()
                .getNamedInterfaces().getByName("api").orElseThrow();

        assertThat(api.contains(ApiType.class)).isTrue();
        assertThat(api.contains(DtoType.class)).isTrue();
        assertThat(api.contains(UnexportedType.class)).isFalse();
        var alpha = fixtureModules().getModuleByName("alpha").orElseThrow();
        assertThat(alpha.isExposed(ApiType.class)).isTrue();
        assertThat(alpha.isExposed(DtoType.class)).isTrue();
        assertThat(alpha.isExposed(UnexportedType.class)).isFalse();
    }

    @Test
    void レポート保存の環境障害は違反として握りつぶさない() throws IOException {
        Path blockedParent = temporary.resolve("既存ファイル");
        Files.writeString(blockedParent, "親directoryではない");

        Throwable failure = catchThrowable(() -> ModuleVerificationReport.write(
                fixtureModules(), blockedParent.resolve("fixture.txt")));

        assertThat(failure).isInstanceOf(IOException.class);
    }

    @Test
    void 初期空一覧では全違反を診断し処理は成功する() throws IOException {
        Path report = temporary.resolve("empty/report.txt");

        assertThatCode(() -> ModuleVerificationReport.writeAndRequire(gateModules(), report, Set.of()))
                .doesNotThrowAnyException();
        assertThat(Files.readString(report)).contains("non-exposed type", "Cycle detected");
    }

    @Test
    void 一覧外moduleの違反だけなら登録済みcleanは成功する() throws IOException {
        Path report = temporary.resolve("outside/report.txt");

        assertThatCode(() -> ModuleVerificationReport.writeAndRequire(gateModules(), report, Set.of("clean")))
                .doesNotThrowAnyException();
        assertThat(Files.readString(report)).contains("Alpha", "Beta", "non-exposed type");
    }

    @Test
    void 登録済み発生元の内部参照違反はレポート保存後に失敗する() throws IOException {
        Path report = temporary.resolve("origin/report.txt");

        Throwable failure = catchThrowable(() -> ModuleVerificationReport.writeAndRequire(
                gateModules(), report, Set.of("delta")));

        assertThat(Files.readString(report)).contains("Ordinary", "Beta", "non-exposed type");
        assertThat(failure).isInstanceOf(Violations.class).hasMessageContaining("delta");
    }

    @Test
    void 登録済みmoduleが内部参照の発生元でなくても完全Sccの参加なら失敗する() throws IOException {
        Path report = temporary.resolve("cycle/report.txt");

        // betaからalphaへの参照は公開型だが、alphaとbetaの循環へ参加する。
        Throwable failure = catchThrowable(() -> ModuleVerificationReport.writeAndRequire(
                gateModules(), report, Set.of("beta")));

        assertThat(Files.readString(report)).contains("Cycle detected", "alpha", "beta");
        assertThat(failure).isInstanceOf(Violations.class).hasMessageContaining("beta");
    }

    @Test
    void bridge始点と終点だけを除くとbridgeだけの循環は成功する() throws IOException {
        Path report = temporary.resolve("bridge/report.txt");

        assertThatCode(() -> ModuleVerificationReport.writeAndRequire(
                gateModules(), report, Set.of("epsilon", "zeta"))).doesNotThrowAnyException();
        assertThat(Files.readString(report)).doesNotContain("DeltaBridge")
                .contains("Ordinary", "Cycle detected");
    }

    @Test
    void bridgeと同居する通常辺と別経路の循環は登録済み判定から除かない() {
        Throwable failure = catchThrowable(() -> ModuleVerificationReport.writeAndRequire(
                gateModules(), temporary.resolve("ordinary/report.txt"), Set.of("alpha", "delta")));

        assertThat(failure).isInstanceOf(Violations.class);
    }

    @Test
    void 登録済み違反があっても保存Io例外を判定例外に置換しない() throws IOException {
        Path blocked = temporary.resolve("file");
        Files.writeString(blocked, "directoryではない");

        Throwable failure = catchThrowable(() -> ModuleVerificationReport.writeAndRequire(
                gateModules(), blocked.resolve("report.txt"), Set.of("alpha")));

        assertThat(failure).isInstanceOf(IOException.class);
    }

    private ApplicationModules gateModules() {
        return new FixtureModules("com.mannschaft.modulithgatefixture",
                DescribedPredicate.describe("transitional bridge",
                        javaClass -> javaClass.isAnnotatedWith(TransitionalBridge.class)));
    }

    /** 公開of(package,predicate)は既定でtestを除くため、公式protected入口で小検体を読む。 */
    private static final class FixtureModules extends ApplicationModules {
        private FixtureModules(String basePackage, DescribedPredicate<? super JavaClass> ignored) {
            super(ModulithMetadata.of(basePackage), ignored, location -> true);
        }
    }

    private ApplicationModules fixtureModules() {
        // production全体を取り込まず、test配下の独立検体だけを明示的に解析する。
        // verify済み状態もcacheされるため、identityの異なる公開ImportOptionで試験間を分離する。
        ImportOption includeFixtureClasses = new ImportOption() {
            @Override
            public boolean includes(Location location) {
                return true;
            }
        };
        return ApplicationModules.of("com.mannschaft.modulithfixture", includeFixtureClasses);
    }
}
