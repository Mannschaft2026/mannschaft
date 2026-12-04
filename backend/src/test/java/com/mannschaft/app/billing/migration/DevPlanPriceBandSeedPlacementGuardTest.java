package com.mannschaft.app.billing.migration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 番人: 開発・検証用の PLAN 仮価格帯 seed が本番に流れない置き場にあることを静的に固定する。
 *
 * <p>本番の価格は本番構築の際に価格改定 API で決める。仮の価格が本番 DB に入ると、そのまま
 * 「いま販売中の価格」として見積り・請求に使われてしまうため、次の3点を機械的に守る。</p>
 * <ol>
 *   <li>seed の SQL は {@code backend/scripts/seed/} にあり、{@code src/main/resources}（jar・Docker
 *       イメージに入る）の外にある。</li>
 *   <li>どの {@code application*.yml} の Flyway {@code locations} も {@code classpath:} 以外（scripts 等）を
 *       指していない。</li>
 *   <li>Flyway の migration / baseline のどれにも、seed の目印（{@code DEV-SEED-TENTATIVE}・
 *       {@code price_devseed_tentative_}）が混入していない。</li>
 * </ol>
 */
@DisplayName("開発用 PLAN 仮価格帯 seed の置き場の番人")
class DevPlanPriceBandSeedPlacementGuardTest {

    /** gradle test の作業ディレクトリは backend/。 */
    private static final Path SEED_SQL = Paths.get("scripts/seed/dev-plan-price-bands.sql");
    private static final Path SEED_RUNNER = Paths.get("scripts/seed-e2e-data.js");
    private static final Path MAIN_RESOURCES = Paths.get("src/main/resources");
    private static final List<String> SEED_MARKERS = List.of("DEV-SEED-TENTATIVE", "price_devseed_tentative_");
    private static final Pattern FLYWAY_LOCATIONS = Pattern.compile("^\\s*locations:\\s*(.+)$", Pattern.MULTILINE);

    @Test
    @DisplayName("seed SQL は scripts/seed にあり、開発用 seed（seed-e2e-data.js）から実行される")
    void seedLivesOutsideMainResourcesAndIsRunByDevSeed() throws IOException {
        assertThat(SEED_SQL).exists();
        assertThat(SEED_SQL.toAbsolutePath().normalize().startsWith(MAIN_RESOURCES.toAbsolutePath().normalize()))
                .isFalse();
        assertThat(Files.readString(SEED_RUNNER)).contains("dev-plan-price-bands.sql");
    }

    @Test
    @DisplayName("Flyway の locations は classpath: のみ（scripts 配下を本番の migration に含めない）")
    void flywayLocationsAreClasspathOnly() throws IOException {
        try (Stream<Path> files = Files.list(MAIN_RESOURCES)) {
            for (Path yml : files.filter(p -> p.getFileName().toString().matches("application.*\\.ya?ml")).toList()) {
                Matcher m = FLYWAY_LOCATIONS.matcher(Files.readString(yml));
                while (m.find()) {
                    for (String location : m.group(1).split(",")) {
                        assertThat(location.trim()).as("%s の Flyway locations", yml).startsWith("classpath:db/");
                    }
                }
            }
        }
    }

    @Test
    @DisplayName("Flyway の migration / baseline に seed の仮価格が混入していない")
    void noTentativePriceInFlywayScripts() throws IOException {
        for (Path dir : List.of(MAIN_RESOURCES.resolve("db/migration"), MAIN_RESOURCES.resolve("db/migration-baseline"))) {
            try (Stream<Path> files = Files.walk(dir)) {
                for (Path sql : files.filter(p -> p.toString().endsWith(".sql")).toList()) {
                    String content = Files.readString(sql);
                    for (String marker : SEED_MARKERS) {
                        assertThat(content).as("%s に %s", sql, marker).doesNotContain(marker);
                    }
                }
            }
        }
    }
}
