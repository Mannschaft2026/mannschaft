package com.mannschaft.app.filesharing;

import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.ScopeContentMatrixTable.Route;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.filesharing.entity.SharedFileVersionEntity;
import com.mannschaft.app.filesharing.repository.SharedFileVersionRepository;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture;
import java.time.Duration;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.stream.Stream;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-D1: ファイル共有の folderId / fileId 指定の読み取り経路と、ダウンロード URL の発行（AC-0159-11）。
 *
 * <p>表: {@code scope_content_matrix/_filesharing_files.yaml}。ダウンロード URL は、権限なしの閲覧者（在籍サポーター・GUEST・
 * 部外者・他チーム・他組織）に対し部外者と同一の拒否になり、応答本文に URL が含まれないことを確かめる。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("V-0159-11-2: ファイル共有（ファイル詳細・DL URL 発行）の閲覧上限 Matrix（AC-0159-11）")
class FilesharingFileScopeContentAccessMatrixIT extends AbstractFilesharingScopeContentMatrixIT {

    /** 外部ストレージの署名だけを模擬する（認可・ACL 照合は実物を通す）。 */
    @MockitoBean
    private R2StorageService r2StorageService;
    @Autowired
    private SharedFileVersionRepository versionRepository;
    @Autowired
    private StorageAclService storageAclService;
    @Autowired
    private PlatformTransactionManager downloadTxManager;

    /** 対象ファイルに現行バージョンと保存 ACL を用意する（許可側で実際に URL が発行される状態にする）。 */
    private void prepareDownloadable() {
        given(r2StorageService.generateDownloadUrl(any(), any()))
                .willAnswer(inv -> "https://storage.test.invalid/download/" + inv.getArgument(0));
        Long owner = fixture.user(Actor.ADMIN);
        String fileKey = "c59/prd1/" + folderId + "/secret.txt";
        new TransactionTemplate(downloadTxManager).executeWithoutResult(t -> {
            SharedFileVersionEntity version = versionRepository.save(SharedFileVersionEntity.builder()
                    .fileId(fileId).versionNumber(1).fileKey(fileKey).fileSize(10L)
                    .contentType("text/plain").uploadedBy(owner).build());
            StorageAclScope scope = StorageAclScope.team(fixture.teamId);
            StorageAclContentReference parent = new StorageAclContentReference("SHARED_FOLDER", folderId.toString());
            storageAclService.registerPending(fileKey, owner, scope, "text/plain", Duration.ofMinutes(15), parent);
            storageAclService.claimPending(fileKey, owner, scope, parent,
                    new StorageAclAttachmentBinding("SHARED_FILE_VERSION", version.getId().toString()));
        });
    }

    @Test
    @DisplayName("V-0159-11-4: 許可側（正規メンバー・管理者）にはダウンロード URL が返る（回帰）")
    void 正規メンバーにはダウンロードURLが返る() throws Exception {
        prepareDownloadable();
        Route route = new Route("R-filesharing-dl", "GET", "/api/v1/files/{fileId}/download-url",
                Map.of("fileId", "@file"), Map.of());
        for (Actor actor : List.of(Actor.ADMIN, Actor.MEMBER)) {
            Response actual = perform(route, actor);
            assertThat(actual.status()).as("%s は 200: %s", actor, actual).isEqualTo(200);
            assertThat(actual.body()).as("%s の応答に downloadUrl が含まれる", actor).contains("downloadUrl");
        }
    }

    @Test
    @DisplayName("V-0159-11-5: 公開チーム（SUPPORTERS_AND_ABOVE）の在籍サポーターにはダウンロード URL が返る（回帰）")
    void 公開チームのサポーターにはダウンロードURLが返る() throws Exception {
        prepareDownloadable();
        new TransactionTemplate(downloadTxManager).executeWithoutResult(t ->
                ScopeContentFixture.setTeamVisibility(em, fixture.teamId, "SUPPORTERS_AND_ABOVE"));
        Route route = new Route("R-filesharing-dl", "GET", "/api/v1/files/{fileId}/download-url",
                Map.of("fileId", "@file"), Map.of());
        Response actual = perform(route, Actor.SUPPORTER);
        assertThat(actual.status()).as("公開チームのサポーターは 200: %s", actual).isEqualTo(200);
        assertThat(actual.body()).contains("downloadUrl");
    }

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "_filesharing_files.yaml");
    }

    @Test
    @DisplayName("V-0159-11-3: 権限なしにはダウンロード URL が返らず、部外者と同一応答（本文に downloadUrl を含まない）")
    void 権限なしにはダウンロードURLが返らない() throws Exception {
        Route route = new Route("R-filesharing-dl", "GET", "/api/v1/files/{fileId}/download-url",
                Map.of("fileId", "@file"), Map.of());
        Response outsider = perform(route, Actor.OUTSIDER);
        assertThat(isRejection(outsider)).as("部外者は拒否: %s", outsider).isTrue();
        for (Actor actor : List.of(Actor.SUPPORTER, Actor.GUEST, Actor.OTHER_TEAM_MEMBER, Actor.OTHER_ORG_MEMBER)) {
            Response actual = perform(route, actor);
            assertThat(sameAsOutsider(actual, outsider)).as("%s は部外者と同一応答: actual=%s outsider=%s",
                    actor, actual, outsider).isTrue();
            assertThat(actual.body()).as("%s の応答本文に URL が含まれない", actor)
                    .doesNotContain("downloadUrl").doesNotContain("http://").doesNotContain("https://");        }
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一（AC-0159-11）")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }
}
