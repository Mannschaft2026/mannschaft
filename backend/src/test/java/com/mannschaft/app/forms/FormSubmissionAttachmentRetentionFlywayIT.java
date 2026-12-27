package com.mannschaft.app.forms;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.forms.FormSubmissionTestData.Res;
import com.mannschaft.app.forms.FormSubmissionTestData.Scope;
import com.mannschaft.app.support.test.AbstractFlywaySchemaIntegrationTest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static com.mannschaft.app.forms.FormSubmissionTestData.field;
import static com.mannschaft.app.forms.FormSubmissionTestData.stored;
import static com.mannschaft.app.forms.FormSubmissionTestData.storedText;
import static com.mannschaft.app.forms.FormSubmissionTestData.text;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261226-0551 決着 G3: 添付（CLAIMED の ACL）を持つ下書き・差戻しで、文字だけを直して提出しても
 * 添付の値と {@code storage_acls} が変わらない。ACL の制約と条件付き更新は実スキーマで確かめる。
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractFlywaySchemaIntegrationTest#isDockerAvailable")
@DisplayName("フォームの添付の保持の契約（G3・実スキーマ）")
class FormSubmissionAttachmentRetentionFlywayIT extends AbstractFlywaySchemaIntegrationTest {

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private PlatformTransactionManager txManager;
    @Autowired private StorageAclService storageAclService;
    @PersistenceContext private EntityManager em;

    private FormSubmissionTestData data;
    private final List<String> fileKeys = new ArrayList<>();

    @BeforeEach
    void createData() {
        data = new FormSubmissionTestData(em, txManager, mvc, mapper);
        data.create();
    }

    @AfterEach
    void deleteData() {
        for (String fileKey : fileKeys) {
            data.inTx(() -> em.createNativeQuery("DELETE FROM storage_acls WHERE file_key = :k")
                    .setParameter("k", fileKey).executeUpdate());
        }
        data.delete();
    }

    static Stream<Arguments> cases() {
        return Arrays.stream(Scope.values()).flatMap(scope -> Stream.of(SubmissionStatus.DRAFT,
                SubmissionStatus.RETURNED).map(status -> Arguments.of(scope, status)));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("cases")
    @DisplayName("G3: 文字だけ PUT して submit しても、fileKey と storage_acls は変わらない")
    void G3_文字だけ直して提出しても添付は変わらない(Scope scope, SubmissionStatus status) {
        Long templateId = data.template(scope, t -> t,
                field("name", FormFieldType.TEXT, true), field("doc", FormFieldType.FILE, true));
        String fileKey = "forms/test/" + UUID.randomUUID() + "/doc.pdf";
        Long id = data.submission(scope, templateId, status, storedText("name", "元の値"),
                stored("doc", FormFieldType.FILE).fileKey(fileKey));
        claim(scope, id, fileKey);
        String value = fileValue(id);
        String acl = acl(fileKey);
        assertThat(acl).contains("CLAIMED");

        Map<String, Object> file = new LinkedHashMap<>();
        file.put("fieldKey", "doc");
        file.put("fieldType", "FILE");
        file.put("fileKey", fileKey);
        Res saved = data.put(scope, id, false, List.of(text("name", "直した値"), file));
        assertThat(saved.status()).as(saved.body()).isEqualTo(200);
        Res submitted = data.submit(scope, id);

        assertThat(submitted.status()).as(submitted.body()).isEqualTo(200);
        assertThat(data.status(id)).isEqualTo("SUBMITTED");
        assertThat(data.texts(id)).contains("name=直した値");
        assertThat(fileValue(id)).as("添付の値（ID と fileKey）").isEqualTo(value);
        assertThat(acl(fileKey)).as("添付の ACL").isEqualTo(acl);
    }

    static Stream<Arguments> scopesAndUndeletableStatuses() {
        return Arrays.stream(Scope.values()).flatMap(scope -> Arrays.stream(SubmissionStatus.values())
                .filter(status -> status != SubmissionStatus.DRAFT).map(status -> Arguments.of(scope, status)));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndUndeletableStatuses")
    @DisplayName("M1: 下書き以外の削除は409 FORM_005で、提出・回答・添付の ACL・提出数は変わらない")
    void M1_下書き以外は削除できない(Scope scope, SubmissionStatus status) {
        Long templateId = data.template(scope, t -> t, field("doc", FormFieldType.FILE, false));
        String fileKey = "forms/test/" + UUID.randomUUID() + "/doc.pdf";
        Long id = data.submission(scope, templateId, status, stored("doc", FormFieldType.FILE).fileKey(fileKey));
        claim(scope, id, fileKey);
        String before = data.dump(templateId);
        String acl = acl(fileKey);

        Res res = delete(scope, id);

        assertThat(res.error()).as(res.body()).isEqualTo("409 FORM_005");
        assertThat(data.dump(templateId)).isEqualTo(before);
        assertThat(acl(fileKey)).isEqualTo(acl);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("M1（回帰ガード）: 本人の下書きの削除は204で、添付の ACL を解放する")
    void M1_下書きは削除できる(Scope scope) {
        Long templateId = data.template(scope, t -> t, field("doc", FormFieldType.FILE, false));
        String fileKey = "forms/test/" + UUID.randomUUID() + "/doc.pdf";
        Long id = data.submission(scope, templateId, SubmissionStatus.DRAFT,
                stored("doc", FormFieldType.FILE).fileKey(fileKey));
        claim(scope, id, fileKey);
        String acl = acl(fileKey);

        Res res = delete(scope, id);

        assertThat(res.status()).as(res.body()).isEqualTo(204);
        assertThat(data.deleted(id)).isTrue();
        assertThat(acl(fileKey)).isNotEqualTo(acl);
    }

    private Res delete(Scope scope, Long submissionId) {
        return data.call(HttpMethod.DELETE, data.owner,
                data.submissionsPath(scope.path, data.scopeId) + "/" + submissionId, null);
    }

    /** アップロード済みの添付と同じ状態（提出値に束縛した CLAIMED の ACL）にする。 */
    private void claim(Scope scope, Long submissionId, String fileKey) {
        fileKeys.add(fileKey);
        Long valueId = data.inTx(() -> ((Number) em.createNativeQuery(
                        "SELECT id FROM form_submission_values WHERE submission_id = :id AND field_key = 'doc'")
                .setParameter("id", submissionId).getSingleResult()).longValue());
        StorageAclScope aclScope = scope == Scope.TEAM
                ? StorageAclScope.team(data.scopeId) : StorageAclScope.organization(data.scopeId);
        StorageAclContentReference parent =
                new StorageAclContentReference("FORM_SUBMISSION", submissionId.toString());
        storageAclService.registerPending(fileKey, data.owner, aclScope, "application/pdf",
                Duration.ofMinutes(10), parent);
        storageAclService.claimPending(fileKey, data.owner, aclScope, parent,
                new StorageAclAttachmentBinding("FORM_SUBMISSION_VALUE", valueId.toString()));
    }

    private String fileValue(Long submissionId) {
        return data.inTx(() -> Arrays.toString((Object[]) em.createNativeQuery(
                        "SELECT id, field_type, file_key FROM form_submission_values "
                                + "WHERE submission_id = :id AND field_key = 'doc'")
                .setParameter("id", submissionId).getSingleResult()));
    }

    /** ACL の行の全列。 */
    private String acl(String fileKey) {
        return data.inTx(() -> {
            em.clear();
            return Arrays.deepToString((Object[]) em.createNativeQuery("SELECT * FROM storage_acls WHERE file_key = :k")
                    .setParameter("k", fileKey).getSingleResult());
        });
    }
}
