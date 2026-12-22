package com.mannschaft.app.moduleevent.report;

import com.mannschaft.app.common.annotation.TransitionalBridge;
import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.modulith.core.ApplicationModules;

/** 全体解析と登録moduleのgateを独立JavaExec JVMで実行する。 */
public final class ProductionModuleVerificationReport {
    private ProductionModuleVerificationReport() {
    }

    public static void main(String[] args) throws IOException {
        Path backend = Path.of("").toAbsolutePath();
        Path repository = backend.getParent();
        Path relativeList = Path.of("backend/src/test/resources/modulith/required-modules.txt");
        String event = System.getenv().getOrDefault("GITHUB_EVENT_NAME", "local");
        String head = System.getenv("GITHUB_SHA");
        if (head == null && event.equals("local")) {
            // ローカルも同じ固定blob・checkout検証を通す。
            head = localHead(repository);
        }
        ModuleRegistrationList.requireCheckout(repository, head);
        var bridgePredicate = DescribedPredicate.<JavaClass>describe("transitional bridge",
                javaClass -> javaClass.isAnnotatedWith(TransitionalBridge.class));
        var modules = ApplicationModules.of("com.mannschaft.app", bridgePredicate);
        Set<String> known = modules.stream().map(module -> module.getIdentifier().toString()).collect(Collectors.toSet());
        Path report = backend.resolve("build/test-results/archTest/modulith/production.txt");
        String payload = System.getenv("GITHUB_EVENT_PATH");
        Set<String> required;
        try {
            ModuleModelCoverage.requireProductionCoverage(modules);
            required = ModuleRegistrationList.requireAppendOnly(repository, relativeList, event,
                    payload == null ? null : Path.of(payload), head, known);
            ModuleRegistrationList.requireWorkingTreeMatch(repository.resolve(relativeList), known, required);
        } catch (IOException | IllegalArgumentException | IllegalStateException failure) {
            try {
                ModuleVerificationReport.write(modules, report);
            } catch (IOException | RuntimeException diagnosticFailure) {
                failure.addSuppressed(diagnosticFailure);
            }
            throw failure;
        }
        ModuleVerificationReport.writeAndRequire(modules, report, required);
    }

    private static String localHead(Path repository) throws IOException {
        // SHAの取得も有限待ちの共通Git入口に集約する。
        return ModuleRegistrationList.checkoutHead(repository);
    }
}
