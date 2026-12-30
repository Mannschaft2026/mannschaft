package com.mannschaft.app.support.test;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;

/** Repository の遅延生成がテストの設定だけに入り、本番側の設定に漏れないことを固定する（CMP-261004-2047 AC-8）。 */
@DisplayName("Repository の遅延生成とバッチ走査の設定値")
class RepositoryBootstrapModeSettingsTest {

    private static final String BOOTSTRAP_MODE = "spring.data.jpa.repositories.bootstrap-mode";
    private static final String SCAN_ENABLED = "mannschaft.batch.registry.scan-enabled";
    private static final Path MAIN_RESOURCES = Path.of("src/main/resources");

    @Test
    @DisplayName("テストで読まれる application-test.yml は lazy")
    void テストの設定はlazy() throws IOException {
        // クラスパスの先頭（src/test/resources 側）だけが読まれ、main 側の同名ファイルは隠れる。
        assertThat(values(new ClassPathResource("application-test.yml"), BOOTSTRAP_MODE)).containsExactly("lazy");
    }

    @Test
    @DisplayName("本番側の設定は bootstrap-mode を持たず（既定の default）、走査の無効化は openapi-gen だけ")
    void 本番側の設定は既定のまま() throws IOException {
        List<Path> files;
        try (Stream<Path> found = Files.list(MAIN_RESOURCES)) {
            // application-local.yml は各自の手元だけにある（追跡対象外）ので調べない。
            files = found.filter(p -> p.getFileName().toString().matches("application(-(?!local\\.)[\\w-]+)?\\.yml"))
                    .sorted().toList();
        }
        assertThat(files).extracting(p -> p.getFileName().toString())
                .contains("application.yml", "application-prod.yml", "application-openapi-gen.yml");
        for (Path file : files) {
            Resource yaml = new FileSystemResource(file);
            assertThat(values(yaml, BOOTSTRAP_MODE)).as("%s の %s", file, BOOTSTRAP_MODE).isEmpty();
            if (file.endsWith("application-openapi-gen.yml")) {
                assertThat(values(yaml, SCAN_ENABLED)).as("%s の %s", file, SCAN_ENABLED).containsExactly("false");
            } else {
                assertThat(values(yaml, SCAN_ENABLED)).as("%s の %s", file, SCAN_ENABLED).isEmpty();
            }
        }
    }

    private static List<String> values(Resource yaml, String key) throws IOException {
        List<String> values = new ArrayList<>();
        for (PropertySource<?> document : new YamlPropertySourceLoader().load(yaml.getDescription(), yaml)) {
            Object value = document.getProperty(key);
            if (value != null) {
                values.add(value.toString());
            }
        }
        return values;
    }
}
