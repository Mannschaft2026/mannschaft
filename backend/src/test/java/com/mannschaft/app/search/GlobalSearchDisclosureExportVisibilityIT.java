package com.mannschaft.app.search;

import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.disclosure.service.DisclosureExportStorageService;
import com.mannschaft.app.filesharing.entity.SharedFileEntity;
import com.mannschaft.app.filesharing.repository.SharedFileRepository;
import com.mannschaft.app.filesharing.repository.SharedFileVersionRepository;
import com.mannschaft.app.filesharing.repository.SharedFolderRepository;
import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.support.test.MembershipTestHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261226-1810: 重要事項説明書の出力ファイルが横断検索で会員・サポーターに出ず、管理者に出ること。
 *
 * <p>FULLTEXT はコミット済みの行だけを拾うため、ほかの経路の契約（{@code DisclosureAdminOnlyContractTest}）と分けて
 * コミットするフィクスチャで確かめる。保存は本番の {@link DisclosureExportStorageService} をそのまま使い、
 * オブジェクトストレージへの送信だけを差し替える。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261226-1810 重要事項説明書の出力ファイルの横断検索での見え方")
class GlobalSearchDisclosureExportVisibilityIT extends AbstractGlobalSearchIT {

    private static final String FILE = "FILE";

    @Autowired private SharedFolderRepository folderRepository;
    @Autowired private SharedFileRepository fileRepository;
    @Autowired private SharedFileVersionRepository versionRepository;

    private final List<Long> orgIds = new ArrayList<>();

    @AfterEach
    void cleanUpFiles() {
        inTx(() -> {
            for (Long orgId : orgIds) {
                nativeUpdate("DELETE v FROM shared_file_versions v JOIN shared_files f ON f.id = v.file_id "
                        + "JOIN shared_folders d ON d.id = f.folder_id WHERE d.organization_id = :id", orgId);
                nativeUpdate("DELETE f FROM shared_files f JOIN shared_folders d ON d.id = f.folder_id "
                        + "WHERE d.organization_id = :id", orgId);
                nativeUpdate("DELETE FROM shared_folders WHERE organization_id = :id", orgId);
            }
            return null;
        });
        orgIds.clear();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("会員・サポーターの検索結果にも件数にも出ず、管理者には出る（会員が先に同名のフォルダを作っていても同じ）")
    void 出力ファイルは管理者の検索にだけ出る(boolean memberMadeFolderFirst) throws Exception {
        Long orgId = publicOrg("管理組合" + kw);
        orgIds.add(orgId);
        Long admin = viewer("admin");
        Long member = viewer("member");
        Long supporter = viewer("supporter");
        orgMember(admin, orgId);
        orgMember(member, orgId);
        orgSupporter(supporter, orgId);
        inTx(() -> {
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN", null, orgId);
            if (memberMadeFolderFirst) {
                em.createNativeQuery("INSERT INTO shared_folders (scope_type, organization_id, name, created_by, "
                                + "download_disabled, version, created_at, updated_at) "
                                + "VALUES ('ORGANIZATION', :org, 'disclosure-exports', :user, FALSE, 0, NOW(), NOW())")
                        .setParameter("org", orgId).setParameter("user", member).executeUpdate();
            }
            return null;
        });
        SharedFileEntity file = inTx(() -> new DisclosureExportStorageService(Mockito.mock(R2StorageService.class),
                folderRepository, fileRepository, versionRepository)
                .storeExportedFile(orgId, 1L, new byte[]{1}, "application/pdf", "pdf",
                        em.find(OrganizationEntity.class, orgId), null, admin).sharedFile());
        assertThat(file.getName()).as("前提: 検索語がファイル名に入る").contains(kw);

        assertThat(typeCount(search(admin, kw, FILE), FILE)).as("管理者の件数").isEqualTo(1);
        assertThat(resultIds(search(admin, kw, FILE), FILE)).as("管理者の結果").containsExactly(file.getId());
        for (Long viewer : List.of(member, supporter)) {
            assertThat(typeCount(search(viewer, kw, FILE), FILE)).as("会員・サポーターの件数").isZero();
            assertThat(resultIds(search(viewer, kw, FILE), FILE)).as("会員・サポーターの結果").isEmpty();
        }
    }
}
