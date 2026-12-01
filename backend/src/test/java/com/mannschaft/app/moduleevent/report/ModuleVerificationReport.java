package com.mannschaft.app.moduleevent.report;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.modulith.core.ApplicationModules;
import org.springframework.modulith.core.Violations;

/** 全体診断を保存してから、登録済みmoduleの境界を強制する。 */
final class ModuleVerificationReport {
    private ModuleVerificationReport() {
    }

    static Path writeAndRequire(ApplicationModules modules, Path report, Set<String> required) throws IOException {
        var all = modules.detectViolations();
        Map<String, Violations> origins = new LinkedHashMap<>();
        Map<String, Set<String>> graph = new HashMap<>();
        modules.stream().forEach(module -> {
            origins.put(module.getIdentifier().toString(), module.detectDependencies(modules));
            graph.put(module.getIdentifier().toString(), module.getDirectDependencies(modules).uniqueModules()
                    .map(target -> target.getIdentifier().toString()).collect(java.util.stream.Collectors.toSet()));
        });
        if (!graph.keySet().containsAll(required)) {
            throw new IllegalArgumentException("未知の登録module: " + required);
        }
        // 全頂点からの到達可能性で自身へ戻る頂点を求める。列挙cycleの表示上限には依存しない。
        Set<String> cyclic = new HashSet<>();
        for (String origin : graph.keySet()) {
            Set<String> visited = new HashSet<>();
            var pending = new ArrayDeque<>(graph.get(origin));
            while (!pending.isEmpty()) {
                String target = pending.removeFirst();
                if (target.equals(origin)) {
                    cyclic.add(origin);
                    break;
                }
                if (visited.add(target)) {
                    pending.addAll(graph.getOrDefault(target, Set.of()));
                }
            }
        }
        StringBuilder diagnostic = new StringBuilder(all.hasViolations() ? all.getMessage() : "境界違反なし");
        origins.forEach((name, violations) -> violations.getMessages().stream().distinct()
                .forEach(message -> diagnostic.append("\n発生元 ").append(name).append(": ").append(message)));
        diagnostic.append("\n完全directGraphの循環参加module: ").append(cyclic.stream().sorted().toList()).append('\n');
        save(report, diagnostic.toString());
        for (String name : required.stream().sorted().toList()) {
            origins.get(name).throwIfPresent();
            if (cyclic.contains(name)) {
                // 判定根拠は上の全graph。例外型はModulithの診断を保つ。
                all.throwIfPresent();
                throw new IllegalStateException("循環参加module: " + name);
            }
        }
        return report;
    }

    static Path write(ApplicationModules modules, Path report) throws IOException {
        var violations = modules.detectViolations();
        save(report, violations.hasViolations() ? violations.getMessage() + "\n" : "境界違反なし\n");
        return report;
    }

    private static void save(Path report, String diagnostic) throws IOException {
        Path parent = report.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        Files.writeString(report, diagnostic, StandardCharsets.UTF_8);
    }
}
