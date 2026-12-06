package com.mannschaft.app.moduleevent.report;

import com.mannschaft.app.common.architecture.ArchUnitTestTag;
import java.util.Set;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 解析漏れ・想定外収録・OPEN・空modelを集合照合が拒否することを固定する。 */
@Tag(ArchUnitTestTag.ARCHUNIT)
class ModuleModelCoverageTest {
    @Test
    void 明示bridgeだけを控除した完全一致は成功する() {
        assertThatCode(() -> ModuleModelCoverage.requireCoverage(
                Set.of("app.Main", "app.alpha.Type"),
                Set.of("app.Main", "app.alpha.Type", "app.alpha.Bridge"),
                Set.of("app.alpha.Bridge"), 1, Set.of())).doesNotThrowAnyException();
    }

    @Test
    void compiledにある通常classの収録漏れを拒否する() {
        assertThatThrownBy(() -> ModuleModelCoverage.requireCoverage(
                Set.of("app.Main"), Set.of("app.Main", "app.alpha.Type"), Set.of(), 1, Set.of()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("missing=[app.alpha.Type]");
    }

    @Test
    void compiledにないclassの想定外収録を拒否する() {
        assertThatThrownBy(() -> ModuleModelCoverage.requireCoverage(
                Set.of("app.Main", "app.Alien"), Set.of("app.Main"), Set.of(), 1, Set.of()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("unexpected=[app.Alien]");
    }

    @Test
    void bridgeも解析集合へ残っていれば拒否する() {
        assertThatThrownBy(() -> ModuleModelCoverage.requireCoverage(
                Set.of("app.Main", "app.Bridge"), Set.of("app.Main", "app.Bridge"),
                Set.of("app.Bridge"), 1, Set.of()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("unexpected=[app.Bridge]");
    }

    @Test
    void 空modelを拒否する() {
        assertThatThrownBy(() -> ModuleModelCoverage.requireCoverage(
                Set.of(), Set.of(), Set.of(), 0, Set.of()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("count=0");
    }

    @Test
    void openModuleを拒否する() {
        assertThatThrownBy(() -> ModuleModelCoverage.requireCoverage(
                Set.of("app.Main"), Set.of("app.Main"), Set.of(), 1, Set.of("alpha")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("open=[alpha]");
    }
}
