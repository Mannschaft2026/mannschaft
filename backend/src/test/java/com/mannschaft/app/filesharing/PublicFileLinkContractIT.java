package com.mannschaft.app.filesharing;

import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.filesharing.entity.SharedFileEntity;
import com.mannschaft.app.filesharing.entity.SharedFileLinkEntity;
import com.mannschaft.app.filesharing.entity.SharedFileVersionEntity;
import com.mannschaft.app.filesharing.entity.SharedFolderEntity;
import com.mannschaft.app.filesharing.repository.SharedFileLinkRepository;
import com.mannschaft.app.filesharing.repository.SharedFileRepository;
import com.mannschaft.app.filesharing.repository.SharedFileVersionRepository;
import com.mannschaft.app.filesharing.repository.SharedFolderRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * F05.5 PR-D 公開ファイルリンクの<b>契約テスト</b>（本丸）。<b>認証ヘッダ無し</b>の MockMvc（実 Spring Security
 * フィルタチェーン）で公開経路を叩き、未認証で開ける範囲・エラーの HTTP セマンティクスを実 MySQL に対して検証する。
 *
 * <p>受け入れ条件 AC-D1〜D11 の未認証契約:</p>
 * <ul>
 *   <li>AC-D1: 有効リンクで<b>未ログイン</b>が access → 200</li>
 *   <li>AC-D2: 非会員（他チーム所属相当・ここでは TEAM フォルダに未所属の匿名）が access → 200（フォルダ認可を通さない）</li>
 *   <li>AC-D3: 期限切れ → 410（LINK_EXPIRED）</li>
 *   <li>AC-D4: is_active=false → 410（LINK_INACTIVE）</li>
 *   <li>AC-D5: 存在しない token → 404（LINK_NOT_FOUND・存在秘匿）</li>
 *   <li>AC-D6: password 誤り → 403（LINK_PASSWORD_INVALID）、正 → 200</li>
 *   <li>AC-D7: download_allowed=false で download-url → 403（LINK_DOWNLOAD_NOT_ALLOWED）</li>
 *   <li>AC-D8: download_allowed=true かつ download_disabled=true → 403（DOWNLOAD_DISABLED・C 優先）</li>
 *   <li>AC-D10: access で access_count がインクリメントされる（実 DB 読み直し）</li>
 *   <li>正常 DL: download_allowed=true かつ C 未禁止 → 200（DL URL）</li>
 * </ul>
 *
 * <p>{@code application-test.yml} は {@code ddl-auto=create} + {@code flyway.enabled=false} のため、
 * {@code is_active} / {@code download_allowed} 列は Entity の {@code columnDefinition} から生成される
 * （V136.001 マイグレーションは from-scratch Flyway 番人テスト側で検証される）。</p>
 */
@AutoConfigureMockMvc
@DisplayName("PublicFileLinkController 公開リンク 契約テスト (F05.5 PR-D)")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class PublicFileLinkContractIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private SharedFolderRepository folderRepository;
    @Autowired
    private SharedFileRepository fileRepository;
    @Autowired
    private SharedFileVersionRepository versionRepository;
    @Autowired
    private SharedFileLinkRepository linkRepository;
    @Autowired
    private StorageAclService storageAclService;
    @Autowired
    private PasswordEncoder passwordEncoder;
    @Autowired
    private com.mannschaft.app.common.token.SecretTokenVault vault;

    /** R2 は外部依存のため mock（DL URL 発行の成功パスで使用）。 */
    @MockitoBean
    private R2StorageService r2StorageService;

    private Long fileId;
    private Long downloadDisabledFileId;

    @BeforeEach
    void setUp() {
        linkRepository.deleteAll();
        versionRepository.deleteAll();
        fileRepository.deleteAll();
        folderRepository.deleteAll();

        given(r2StorageService.generateDownloadUrl(anyString(), any(Duration.class)))
                .willReturn("https://r2.example.com/signed");

        // TEAM スコープのフォルダ（匿名/非会員は本来アクセス不可 → トークンが capability であることを示す）。
        SharedFolderEntity folder = folderRepository.save(SharedFolderEntity.builder()
                .scopeType(FileScopeType.TEAM).teamId(9001L).name("契約テスト用").createdBy(1L).build());

        String keySuffix = UUID.randomUUID().toString();
        String fileKey = "team/9001/" + keySuffix + "/doc.pdf";
        String downloadDisabledFileKey = "team/9001/" + keySuffix + "/locked.pdf";

        SharedFileEntity file = fileRepository.save(SharedFileEntity.builder()
                .folderId(folder.getId()).name("doc.pdf").fileKey(fileKey)
                .fileSize(1024L).contentType("application/pdf").createdBy(1L).build());
        fileId = file.getId();
        registerClaimedVersion(file, folder, fileKey, 1024L);

        SharedFileEntity ddFile = fileRepository.save(SharedFileEntity.builder()
                .folderId(folder.getId()).name("locked.pdf").fileKey(downloadDisabledFileKey)
                .fileSize(2048L).contentType("application/pdf").downloadDisabled(true).createdBy(1L).build());
        downloadDisabledFileId = ddFile.getId();
        registerClaimedVersion(ddFile, folder, downloadDisabledFileKey, 2048L);
    }

    private void registerClaimedVersion(SharedFileEntity file, SharedFolderEntity folder, String fileKey, long fileSize) {
        SharedFileVersionEntity version = versionRepository.save(SharedFileVersionEntity.builder()
                .fileId(file.getId()).versionNumber(1).fileKey(fileKey).fileSize(fileSize)
                .contentType("application/pdf").uploadedBy(1L).build());
        StorageAclScope scope = StorageAclScope.team(9001L);
        StorageAclContentReference parent = new StorageAclContentReference("SHARED_FOLDER", folder.getId().toString());
        storageAclService.registerPending(fileKey, 1L, scope, "application/pdf", Duration.ofMinutes(15), parent);
        storageAclService.claimPending(fileKey, 1L, scope, parent,
                new StorageAclAttachmentBinding("SHARED_FILE_VERSION", version.getId().toString()));
    }

    private String seedLink(Long targetFileId, LocalDateTime expiresAt, boolean active,
                            boolean downloadAllowed, String rawPassword) {
        // 保存するのはハッシュだけ。呼び出し側へは平文（発行応答相当）を返す。
        String plaintext = vault.issueBase64Url().plaintext();
        SharedFileLinkEntity.SharedFileLinkEntityBuilder<?, ?> b = SharedFileLinkEntity.builder()
                .fileId(targetFileId).tokenHash(vault.hash(plaintext))
                .expiresAt(expiresAt).downloadAllowed(downloadAllowed).accessCount(0).createdBy(1L);
        if (rawPassword != null) {
            b.passwordHash(passwordEncoder.encode(rawPassword));
        }
        SharedFileLinkEntity saved = linkRepository.save(b.build());
        if (!active) {
            saved.deactivate();
            saved = linkRepository.save(saved);
        }
        return plaintext;
    }

    // ======================= access（メタ）=======================

    @Test
    @DisplayName("AC-D1: 有効リンクで未ログインが access → 200")
    void D1_未ログイン_access_200() throws Exception {
        String token = seedLink(fileId, LocalDateTime.now().plusDays(1), true, false, null);
        mockMvc.perform(post("/api/v1/public/file-links/{token}/access", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").exists());
    }

    @Test
    @WithMockUser(username = "88888")
    @DisplayName("AC-D2: 非会員（TEAM 未所属のログイン済ユーザー）が access → 200（フォルダ認可を通さない）")
    void D2_非会員_access_200() throws Exception {
        String token = seedLink(fileId, LocalDateTime.now().plusDays(1), true, false, null);
        mockMvc.perform(post("/api/v1/public/file-links/{token}/access", token))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("AC-D3: 期限切れ token → 410（LINK_EXPIRED）")
    void D3_期限切れ_410() throws Exception {
        String token = seedLink(fileId, LocalDateTime.now().minusDays(1), true, false, null);
        mockMvc.perform(post("/api/v1/public/file-links/{token}/access", token))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.error.code").value("FILE_SHARING_011"));
    }

    @Test
    @DisplayName("AC-D4: is_active=false → 410（LINK_INACTIVE）")
    void D4_失効_410() throws Exception {
        String token = seedLink(fileId, LocalDateTime.now().plusDays(1), false, false, null);
        mockMvc.perform(post("/api/v1/public/file-links/{token}/access", token))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.error.code").value("FILE_SHARING_018"));
    }

    @Test
    @DisplayName("AC-D5: 存在しない token → 404（LINK_NOT_FOUND・存在秘匿）")
    void D5_存在しないトークン_404() throws Exception {
        mockMvc.perform(post("/api/v1/public/file-links/{token}/access", "no-such-token"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("FILE_SHARING_007"));
    }

    @Test
    @DisplayName("AC-D6: password 誤り → 403、正 → 200")
    void D6_パスワード分岐() throws Exception {
        String token = seedLink(fileId, LocalDateTime.now().plusDays(1), true, false, "secret");
        mockMvc.perform(post("/api/v1/public/file-links/{token}/access", token)
                        .contentType("application/json").content("{\"password\":\"wrong\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FILE_SHARING_012"));
        mockMvc.perform(post("/api/v1/public/file-links/{token}/access", token)
                        .contentType("application/json").content("{\"password\":\"secret\"}"))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("AC-D10: access で access_count がインクリメントされる")
    void D10_アクセスカウント増加() throws Exception {
        String token = seedLink(fileId, LocalDateTime.now().plusDays(1), true, false, null);
        mockMvc.perform(post("/api/v1/public/file-links/{token}/access", token))
                .andExpect(status().isOk());
        SharedFileLinkEntity reloaded = linkRepository.findByTokenHash(vault.hash(token)).orElseThrow();
        org.assertj.core.api.Assertions.assertThat(reloaded.getAccessCount()).isEqualTo(1);
    }

    // ======================= access 応答の downloadDisabled（ALIC-5）=======================
    // 公開応答の「ダウンロード不可」は download-url の判定（リンク B' → ファイル/フォルダ C）と一致させる。
    // 閲覧専用リンクで downloadDisabled=false を返すと、FE がボタンを出し押下で 403 FILE_SHARING_019 になる。

    @Test
    @DisplayName("ALIC-5: 閲覧専用リンク（download_allowed=false）の access 応答は downloadDisabled=true")
    void ALIC5_閲覧専用リンク_downloadDisabled_true() throws Exception {
        String token = seedLink(fileId, LocalDateTime.now().plusDays(1), true, false, null);
        mockMvc.perform(post("/api/v1/public/file-links/{token}/access", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.downloadDisabled").value(true));
    }

    @Test
    @DisplayName("ALIC-5: DL 許可リンクでもファイルが DL 禁止なら access 応答は downloadDisabled=true")
    void ALIC5_ファイル禁止_downloadDisabled_true() throws Exception {
        String token = seedLink(downloadDisabledFileId, LocalDateTime.now().plusDays(1), true, true, null);
        mockMvc.perform(post("/api/v1/public/file-links/{token}/access", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.downloadDisabled").value(true));
    }

    @Test
    @DisplayName("ALIC-5: DL 許可リンクでもフォルダが DL 禁止なら access 応答は downloadDisabled=true（download-url と一致）")
    void ALIC5_フォルダ禁止_downloadDisabled_true() throws Exception {
        SharedFolderEntity lockedFolder = folderRepository.save(SharedFolderEntity.builder()
                .scopeType(FileScopeType.TEAM).teamId(9001L).name("DL禁止フォルダ")
                .downloadDisabled(true).createdBy(1L).build());
        String fileKey = "team/9001/" + UUID.randomUUID() + "/in-locked-folder.pdf";
        SharedFileEntity file = fileRepository.save(SharedFileEntity.builder()
                .folderId(lockedFolder.getId()).name("in-locked-folder.pdf").fileKey(fileKey)
                .fileSize(512L).contentType("application/pdf").createdBy(1L).build());
        registerClaimedVersion(file, lockedFolder, fileKey, 512L);
        String token = seedLink(file.getId(), LocalDateTime.now().plusDays(1), true, true, null);
        mockMvc.perform(post("/api/v1/public/file-links/{token}/access", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.downloadDisabled").value(true));
        // 同じリンクの download-url も DL 不可（応答と実判定が一致していること）。
        mockMvc.perform(post("/api/v1/public/file-links/{token}/download-url", token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FILE_SHARING_017"));
    }

    @Test
    @DisplayName("ALIC-5: リンク DL 許可かつファイル/フォルダ未禁止なら access 応答は downloadDisabled=false")
    void ALIC5_両方許可_downloadDisabled_false() throws Exception {
        String token = seedLink(fileId, LocalDateTime.now().plusDays(1), true, true, null);
        mockMvc.perform(post("/api/v1/public/file-links/{token}/access", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.downloadDisabled").value(false));
    }

    @Test
    @WithMockUser(username = "88888")
    @DisplayName("ALIC-5: 旧経路 /shared-links/{token}/access も閲覧専用リンクで downloadDisabled=true")
    void ALIC5_旧経路_閲覧専用_downloadDisabled_true() throws Exception {
        String token = seedLink(fileId, LocalDateTime.now().plusDays(1), true, false, null);
        mockMvc.perform(post("/api/v1/shared-links/{token}/access", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.downloadDisabled").value(true));
    }

    @Test
    @WithMockUser(username = "88888")
    @DisplayName("ALIC-5: 旧経路 /shared-links/{token}/access も両方許可なら downloadDisabled=false")
    void ALIC5_旧経路_両方許可_downloadDisabled_false() throws Exception {
        String token = seedLink(fileId, LocalDateTime.now().plusDays(1), true, true, null);
        mockMvc.perform(post("/api/v1/shared-links/{token}/access", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.downloadDisabled").value(false));
    }

    // ======================= download-url =======================

    @Test
    @DisplayName("AC-D7: download_allowed=false で download-url → 403（LINK_DOWNLOAD_NOT_ALLOWED）")
    void D7_DL未許可_403() throws Exception {
        String token = seedLink(fileId, LocalDateTime.now().plusDays(1), true, false, null);
        mockMvc.perform(post("/api/v1/public/file-links/{token}/download-url", token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FILE_SHARING_019"));
    }

    @Test
    @DisplayName("AC-D8: download_allowed=true かつ download_disabled=true → 403（DOWNLOAD_DISABLED・C 優先）")
    void D8_C禁止優先_403() throws Exception {
        String token = seedLink(downloadDisabledFileId, LocalDateTime.now().plusDays(1), true, true, null);
        mockMvc.perform(post("/api/v1/public/file-links/{token}/download-url", token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FILE_SHARING_017"));
    }

    @Test
    @DisplayName("正常 DL: download_allowed=true かつ C 未禁止 → 200（DL URL 発行）")
    void DL許可_200() throws Exception {
        String token = seedLink(fileId, LocalDateTime.now().plusDays(1), true, true, null);
        mockMvc.perform(post("/api/v1/public/file-links/{token}/download-url", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.downloadUrl").value("https://r2.example.com/signed"));
    }
}
