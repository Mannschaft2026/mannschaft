package com.mannschaft.app.auth.job;

import com.mannschaft.app.auth.service.UserRegionCodeBackfillBatchService;
import com.mannschaft.app.postal.KenAllDownloadImportService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.ExitCodeGenerator;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * {@code ./gradlew importPostalCodeRegions} 用のエントリーランナー（CMP-261216-1824）。
 *
 * <p>{@code postal-region-import} プロファイル時のみ起動し、取り込みと利用者への反映の後に JVM を終了する。</p>
 */
@Slf4j
@Component
@Profile("postal-region-import")
@RequiredArgsConstructor
public class PostalCodeRegionImportRunner implements ApplicationRunner {

    private final KenAllDownloadImportService importService;
    private final UserRegionCodeBackfillBatchService backfillBatchService;
    private final ConfigurableApplicationContext context;

    @Override
    public void run(ApplicationArguments args) {
        int exitCode = 0;
        try {
            importService.downloadAndImport();
            backfillBatchService.execute();
        } catch (RuntimeException e) {
            log.error("PostalCodeRegionImportRunner 失敗: error={}", e.getMessage(), e);
            exitCode = 1;
        }
        final int finalExitCode = exitCode;
        ExitCodeGenerator generator = () -> finalExitCode;
        System.exit(SpringApplication.exit(context, generator));
    }
}
