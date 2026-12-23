package com.mannschaft.app.postal;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.region.RegionTestFixture;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.postal.importer.KenAllDownloadImportService;
import com.mannschaft.app.postal.importer.PostalCodeRegionImportService;
import com.mannschaft.app.postal.job.PostalCodeRegionImportScheduler;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * CMP-261216-1824 KEN_ALL の取得・取り込みから利用者への反映までと、失敗の伝え方。
 * 取得元はローカルの HTTP サーバー（外部には出ない）。
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261216-1824 郵便番号マスタの取り込みジョブ")
class PostalCodeRegionImportJobIT extends AbstractMySqlIntegrationTest {

    @Autowired private PostalCodeRegionImportService importService;
    @Autowired private ApplicationEventPublisher eventPublisher;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository userRepository;
    @Autowired private EncryptionService encryptionService;

    @Test
    @DisplayName("取り込みに成功すると、続けて利用者の地域コードへ反映される")
    void 取り込み成功後に利用者へ反映される() throws IOException {
        RegionTestFixture fx = new RegionTestFixture(jdbc, userRepository, encryptionService);
        UserEntity user = fx.user(null, "ja", RegionTestFixture.CHIYODA_POSTAL, null, null);
        byte[] zip = kenAllZip();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/utf_ken_all.zip", exchange -> {
            exchange.sendResponseHeaders(200, zip.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(zip);
            }
        });
        server.start();
        try {
            scheduler("http://localhost:" + server.getAddress().getPort() + "/utf_ken_all.zip").runMonthlyImport();

            assertThat(fx.region(user.getId())).isEqualTo(fx.expected("13", "13101"));
        } finally {
            server.stop(0);
            fx.cleanUp();
            jdbc.update("DELETE FROM postal_code_regions");
        }
    }

    @Test
    @DisplayName("取得に失敗した月次ジョブは例外を送出する（バッチ履歴で失敗になる）")
    void 取得失敗は例外になる() {
        assertThatThrownBy(() -> scheduler("http://localhost:1/utf_ken_all.zip").runMonthlyImport())
                .isInstanceOf(IllegalStateException.class);
    }

    private PostalCodeRegionImportScheduler scheduler(String url) {
        return new PostalCodeRegionImportScheduler(
                new KenAllDownloadImportService(importService, eventPublisher, url));
    }

    /** 行数の下限（10万行）を超える CSV。千代田区の1件以外は 9 始まりの架空番号。 */
    private static byte[] kenAllZip() throws IOException {
        StringBuilder csv = new StringBuilder("13101,\"100  \",\"1000001\"\n");
        for (int i = 0; i < 100_000; i++) {
            csv.append("13101,\"900  \",\"").append(9_000_000 + i).append("\"\n");
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(bytes)) {
            out.putNextEntry(new ZipEntry("utf_ken_all.csv"));
            out.write(csv.toString().getBytes(StandardCharsets.UTF_8));
        }
        return bytes.toByteArray();
    }
}
