package com.mannschaft.app.disclosure;

import com.mannschaft.app.disclosure.entity.DisclosureExportEntity;
import com.mannschaft.app.filesharing.FileScopeType;
import com.mannschaft.app.filesharing.FileVisibilityRole;
import com.mannschaft.app.filesharing.entity.SharedFileEntity;
import com.mannschaft.app.filesharing.entity.SharedFolderEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261226-1810: 既存の重要事項説明書の出力ファイルを管理者以上に絞るデータ移行の前後を確かめる。
 *
 * <p>実際の migration ファイルを classpath から読み、実 MySQL へ流す（テスト環境の表は Hibernate が作る）。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261226-1810 出力ファイルの最低可視ロールのデータ移行")
class DisclosureExportFileVisibilityMigrationIT extends AbstractMySqlIntegrationTest {

    private static final String MIGRATION_PATTERN =
            "classpath:db/migration/V*__restrict_disclosure_export_files_to_admins.sql";
    private static final String OLD_UPDATED_AT = "2025-01-02 03:04:05.678901";

    @PersistenceContext private EntityManager em;

    private Long folderId;

    @Test
    @DisplayName("出力履歴が指すファイルだけが ADMINS_AND_ABOVE になる（弱い値・論理削除済みの履歴も含む）。updated_at は変わらず、2 回目は 0 件")
    void 出力ファイルだけが管理者以上になる() {
        SharedFolderEntity folder = SharedFolderEntity.builder().scopeType(FileScopeType.ORGANIZATION)
                .organizationId(923_182_000L).name("disclosure-exports").build();
        em.persist(folder);
        folderId = folder.getId();
        Long unset = file(null);
        Long supporters = file(FileVisibilityRole.SUPPORTERS_AND_ABOVE);
        Long members = file(FileVisibilityRole.MEMBERS_AND_ABOVE);
        Long already = file(FileVisibilityRole.ADMINS_AND_ABOVE);
        Long deletedExport = file(null);
        Long deletedFile = file(null);
        Long ordinary = file(null);
        Long ordinaryMembers = file(FileVisibilityRole.MEMBERS_AND_ABOVE);
        for (Long id : new Long[]{unset, supporters, members, already, deletedFile}) {
            export(id);
        }
        // 同じファイルを指す履歴が 2 件あっても 1 回だけ数える
        export(unset);
        DisclosureExportEntity deleted = export(deletedExport);
        em.flush();
        execute("UPDATE disclosure_exports SET deleted_at = '2025-02-01 00:00:00' WHERE id = " + deleted.getId());
        execute("UPDATE shared_files SET deleted_at = '2025-02-01 00:00:00' WHERE id = " + deletedFile);
        execute("UPDATE shared_files SET updated_at = '" + OLD_UPDATED_AT + "' WHERE folder_id = " + folderId);

        assertThat(runMigration()).as("更新件数（既に絞られた 1 件を除く）").isEqualTo(5);

        for (Long id : new Long[]{unset, supporters, members, already, deletedExport, deletedFile}) {
            assertThat(value("COALESCE(min_visible_role, '-')", id)).as("出力ファイル %s", id)
                    .isEqualTo("ADMINS_AND_ABOVE");
        }
        assertThat(value("COALESCE(min_visible_role, '-')", ordinary)).as("普通のファイル").isEqualTo("-");
        assertThat(value("COALESCE(min_visible_role, '-')", ordinaryMembers)).as("普通のファイル")
                .isEqualTo("MEMBERS_AND_ABOVE");
        assertThat(em.createNativeQuery("SELECT COUNT(*) FROM shared_files WHERE folder_id = " + folderId
                + " AND updated_at = '" + OLD_UPDATED_AT + "'").getSingleResult()).as("updated_at は変わらない")
                .isEqualTo(8L);
        assertThat(em.createNativeQuery("SELECT min_visible_role FROM shared_folders WHERE id = " + folderId)
                .getSingleResult()).as("フォルダには付けない").isNull();

        assertThat(runMigration()).as("2 回目の更新件数").isZero();
    }

    private Long file(FileVisibilityRole minVisibleRole) {
        SharedFileEntity file = SharedFileEntity.builder().folderId(folderId).name("資料.pdf")
                .fileKey("files/1810/" + UUID.randomUUID()).fileSize(1L).contentType("application/pdf")
                .minVisibleRole(minVisibleRole).build();
        em.persist(file);
        return file.getId();
    }

    private DisclosureExportEntity export(Long sharedFileId) {
        DisclosureExportEntity export = DisclosureExportEntity.builder().scopeType("ORGANIZATION")
                .scopeId(923_182_000L).templateId(1L).templateCodeSnapshot("SYS").templateVersionSnapshot("1.0")
                .outputFormat(DisclosureOutputFormat.PDF).sharedFileId(sharedFileId).requesterUserId(1L)
                .dataSnapshot("{}").build();
        em.persist(export);
        return export;
    }

    private String value(String expression, Long fileId) {
        return (String) em.createNativeQuery("SELECT " + expression + " FROM shared_files WHERE id = " + fileId)
                .getSingleResult();
    }

    private int execute(String sql) {
        return em.createNativeQuery(sql).executeUpdate();
    }

    /** migration ファイルを文ごとに流し、更新件数の合計を返す。 */
    private int runMigration() {
        try {
            Resource[] found = new PathMatchingResourcePatternResolver().getResources(MIGRATION_PATTERN);
            assertThat(found).as("対象の migration は 1 本").hasSize(1);
            String sql = new String(found[0].getInputStream().readAllBytes(), StandardCharsets.UTF_8).lines()
                    .filter(line -> !line.trim().startsWith("--")).collect(Collectors.joining("\n"));
            return Arrays.stream(sql.split(";")).map(String::trim).filter(s -> !s.isEmpty())
                    .mapToInt(this::execute).sum();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
