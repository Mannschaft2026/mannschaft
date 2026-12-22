package com.mannschaft.app.moduleevent.report;

import com.mannschaft.app.MannschaftApplication;
import com.mannschaft.app.common.annotation.TransitionalBridge;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.type.classreading.SimpleMetadataReaderFactory;
import org.springframework.modulith.core.ApplicationModules;

/** 既存modelの収録集合をcompiled classと照合し、解析漏れによる偽の緑を拒否する。 */
final class ModuleModelCoverage {
    private ModuleModelCoverage() {
    }

    static void requireProductionCoverage(ApplicationModules modules) throws IOException {
        Path compiledRoot;
        try {
            compiledRoot = Path.of(MannschaftApplication.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (URISyntaxException exception) {
            throw new IOException("本番compiled classの配置を取得できない", exception);
        }
        Path app = compiledRoot.resolve("com/mannschaft/app");
        if (!Files.isDirectory(app)) {
            throw new IOException("本番compiled app class directoryが存在しない: " + app);
        }
        Set<String> compiled = new HashSet<>();
        Set<String> bridges = new HashSet<>();
        var metadataReaders = new SimpleMetadataReaderFactory();
        // bytecodeのメタデータだけを読む。ArchUnitの二重importやclass初期化は行わない。
        try (var paths = Files.walk(app)) {
            for (Path file : paths.filter(path -> path.toString().endsWith(".class")).toList()) {
                var metadata = metadataReaders.getMetadataReader(new FileSystemResource(file)).getAnnotationMetadata();
                compiled.add(metadata.getClassName());
                if (metadata.hasAnnotation(TransitionalBridge.class.getName())) {
                    bridges.add(metadata.getClassName());
                }
            }
        }
        Set<String> imported = new HashSet<>();
        modules.getRootPackages().forEach(root -> root.toSingle().stream()
                .forEach(type -> imported.add(type.getName())));
        modules.stream().forEach(module -> module.getBasePackage().stream()
                .forEach(type -> imported.add(type.getName())));
        Set<String> open = modules.stream().filter(module -> module.isOpen())
                .map(module -> module.getIdentifier().toString()).collect(Collectors.toSet());
        requireCoverage(imported, compiled, bridges, modules.stream().count(), open);
        System.out.println("Modulith収録集合を照合: compiled=" + compiled.size() + ", imported=" + imported.size()
                + ", 明示bridge控除=" + bridges.stream().sorted().toList());
    }

    static void requireCoverage(Set<String> imported, Set<String> compiled, Set<String> bridges,
            long moduleCount, Set<String> openModules) {
        if (moduleCount == 0 || !openModules.isEmpty()) {
            throw new IllegalStateException("module数0またはOPEN moduleを拒否: count=" + moduleCount + ", open=" + openModules);
        }
        if (!compiled.containsAll(bridges)) {
            throw new IllegalStateException("compiled集合に存在しないbridge控除を拒否");
        }
        Set<String> expected = new HashSet<>(compiled);
        expected.removeAll(bridges);
        Set<String> missing = new HashSet<>(expected);
        missing.removeAll(imported);
        Set<String> unexpected = new HashSet<>(imported);
        unexpected.removeAll(expected);
        if (!missing.isEmpty() || !unexpected.isEmpty()) {
            throw new IllegalStateException("Modulith収録集合の不一致: missing=" + missing + ", unexpected=" + unexpected);
        }
    }
}
