package com.mannschaft.app.postal.importer;

import com.mannschaft.app.postal.PostalCodeRegionImportedEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 日本郵便の公開 zip（utf_ken_all.zip）を取得して {@link PostalCodeRegionImportService} へ渡し、
 * 成功したら {@link PostalCodeRegionImportedEvent} を発行する（CMP-261216-1824）。
 *
 * <p>呼び出し元は月次ジョブ（{@link com.mannschaft.app.postal.job.PostalCodeRegionImportScheduler}）と
 * {@code ./gradlew importPostalCodeRegions}。取得元は {@code postal.region.ken-all.download-url}。</p>
 */
@Slf4j
@Service
public class KenAllDownloadImportService {

    /** 全国一括データは約12万行。これを大きく下回るファイルは破損・取り違えとみなして取り込まない。 */
    private static final int MIN_LINE_COUNT = 100_000;

    private final PostalCodeRegionImportService importService;
    private final ApplicationEventPublisher eventPublisher;
    private final String downloadUrl;

    public KenAllDownloadImportService(
            PostalCodeRegionImportService importService,
            ApplicationEventPublisher eventPublisher,
            @Value("${postal.region.ken-all.download-url:"
                    + "https://www.post.japanpost.jp/service/search/zipcode/download/utf/zip/utf_ken_all.zip}")
            String downloadUrl) {
        this.importService = importService;
        this.eventPublisher = eventPublisher;
        this.downloadUrl = downloadUrl;
    }

    /**
     * zip を取得して取り込む。
     *
     * @return 取り込み結果
     * @throws IllegalStateException 取得・展開の失敗、行数が下限未満、形式不正
     */
    public PostalCodeRegionImportService.ImportResult downloadAndImport() {
        log.info("KEN_ALL 取り込み開始: url={}", downloadUrl);
        Path zip = null;
        try {
            zip = Files.createTempFile("ken-all-", ".zip");
            download(zip);
            byte[] csv = readCsv(zip);
            long lines = 0;
            for (byte b : csv) {
                if (b == '\n') {
                    lines++;
                }
            }
            if (lines < MIN_LINE_COUNT) {
                throw new IllegalStateException("KEN_ALL の行数が下限 " + MIN_LINE_COUNT + " 未満: " + lines);
            }
            PostalCodeRegionImportService.ImportResult result = importService.importKenAll(new InputStreamReader(
                    new ByteArrayInputStream(csv), StandardCharsets.UTF_8));
            // 取り込みはここでコミット済み。件数の増減によらず利用者の地域へ反映させる。
            eventPublisher.publishEvent(new PostalCodeRegionImportedEvent());
            return result;
        } catch (IOException e) {
            throw new IllegalStateException("KEN_ALL の取得に失敗", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("KEN_ALL の取得が中断された", e);
        } finally {
            if (zip != null) {
                try {
                    Files.deleteIfExists(zip);
                } catch (IOException e) {
                    log.warn("一時ファイルの削除に失敗: {}", zip, e);
                }
            }
        }
    }

    private void download(Path target) throws IOException, InterruptedException {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(30))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        HttpRequest request = HttpRequest.newBuilder(URI.create(downloadUrl))
                .timeout(Duration.ofMinutes(10))
                .GET()
                .build();
        HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = response.body()) {
            if (response.statusCode() / 100 != 2) {
                throw new IOException("ダウンロード失敗: status=" + response.statusCode());
            }
            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private byte[] readCsv(Path zip) throws IOException {
        try (ZipInputStream zin = new ZipInputStream(Files.newInputStream(zip))) {
            ZipEntry entry;
            while ((entry = zin.getNextEntry()) != null) {
                if (!entry.isDirectory() && entry.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".csv")) {
                    return zin.readAllBytes();
                }
            }
        }
        throw new IOException("zip に CSV がありません");
    }
}
