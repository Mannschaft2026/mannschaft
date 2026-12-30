package com.mannschaft.app.service;

import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.acl.StorageAclEntity;
import com.mannschaft.app.common.storage.acl.StorageAclMode;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAclStatus;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.service.entity.ServiceRecordAttachmentEntity;
import com.mannschaft.app.service.entity.ServiceRecordEntity;
import com.mannschaft.app.service.entity.ServiceRecordFieldEntity;
import com.mannschaft.app.service.entity.ServiceRecordReactionEntity;
import com.mannschaft.app.service.entity.ServiceRecordSettingsEntity;
import com.mannschaft.app.service.entity.ServiceRecordValueEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.TeamScopeFixture;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * F07.1 記録の一覧は、値・項目定義・添付（URL 発行の ACL 照合を含む）・リアクションを 1 ページ分まとめて引く
 * （CMP-261224-1451。実 Security・実 MySQL）。記録の件数を増やしても SQL の総数が増えないことを固定する。
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("F07.1 記録の一覧の SQL 数は件数に比例しない")
class ServiceRecordListQueryCountIT extends AbstractMySqlIntegrationTest {

    private static final String ME = "/api/v1/service-records/me";
    private static final String RECORDS = "/api/v1/teams/{teamId}/service-records";
    private static final String HISTORY = "/api/v1/teams/{teamId}/members/{userId}/service-history";

    @Autowired private MockMvc mockMvc;
    /** 署名は資格情報が要る（CI には無い）ので差し替える。ACL の照合は実物のまま。 */
    @MockitoBean private R2StorageService r2StorageService;
    @PersistenceContext private EntityManager em;

    private TeamScopeFixture fx;
    private Long menuField;
    private Long amountField;

    @BeforeEach
    void setUp() {
        given(r2StorageService.generateDownloadUrl(anyString(), any()))
                .willAnswer(invocation -> signedUrl(invocation.getArgument(0)));
        fx = new TeamScopeFixture(em, null);
        ServiceRecordSettingsEntity settings = ServiceRecordSettingsEntity.builder().teamId(fx.teamA).build();
        settings.update(true, true);
        em.persist(settings);
        menuField = field("メニュー", FieldType.TEXT, 0);
        amountField = field("数量", FieldType.NUMBER, 1);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {ME, RECORDS, HISTORY})
    @DisplayName("1 件でも 6 件でも SQL の総数は同じで、値・添付・リアクションは記録ごとに正しく付く")
    void sqlCount_isConstant(String path) throws Exception {
        List<Long> ids = new ArrayList<>(List.of(record(1)));
        Result one = call(path);
        for (int i = 2; i <= 6; i++) {
            ids.add(record(i));
        }
        Result six = call(path);

        assertThat(JsonPath.<List<Object>>read(six.body(), "$.data")).hasSize(6);
        for (int i = 1; i <= 6; i++) {
            String row = "$.data[?(@.title == '記録" + i + "')]";
            assertThat(JsonPath.<List<String>>read(six.body(), row + ".customFields[*].fieldName"))
                    .containsExactly("メニュー", "数量");
            assertThat(JsonPath.<List<String>>read(six.body(), row + ".customFields[*].value"))
                    .containsExactly("施術" + i, String.valueOf(i));
            assertThat(JsonPath.<List<String>>read(six.body(), row + ".attachments[*].fileName"))
                    .as("添付は並び順").containsExactly("前" + i + ".jpg", "後" + i + ".jpg");
            assertThat(JsonPath.<List<String>>read(six.body(), row + ".attachments[*].downloadUrl"))
                    .as("URL はその記録・その添付の key から作る")
                    .containsExactly(signedUrl(fileKey(ids.get(i - 1), 0)), signedUrl(fileKey(ids.get(i - 1), 1)));
            if (ME.equals(path)) {
                assertThat(JsonPath.<List<String>>read(six.body(), row + ".myReaction")).containsExactly("LIKE");
            }
        }
        assertThat(six.sqls()).as("1 件のとき %s 本", one.sqls().size()).hasSize(one.sqls().size());
    }

    private record Result(String body, List<String> sqls) {
    }

    private Result call(String path) throws Exception {
        em.flush();
        em.clear();
        Long actor = ME.equals(path) ? fx.member : fx.admin;
        Object[] variables = ME.equals(path) ? new Object[0]
                : RECORDS.equals(path) ? new Object[] {fx.teamA} : new Object[] {fx.teamA, fx.member};
        try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
            MockHttpServletResponse response = mockMvc.perform(get(path, variables).with(user(actor.toString())))
                    .andReturn().getResponse();
            String body = response.getContentAsString(StandardCharsets.UTF_8);
            assertThat(response.getStatus()).as(body).isEqualTo(200);
            return new Result(body, List.copyOf(capture.capturedSqls()));
        }
    }

    private Long field(String name, FieldType type, int sortOrder) {
        ServiceRecordFieldEntity field = ServiceRecordFieldEntity.builder()
                .teamId(fx.teamA).fieldName(name).fieldType(type).sortOrder(sortOrder).build();
        em.persist(field);
        return field.getId();
    }

    /** 値 2 つ・添付 2 つ（並び順と登録順が逆）・本人のリアクションを持つ記録。 */
    private Long record(int number) {
        ServiceRecordEntity record = ServiceRecordEntity.builder().teamId(fx.teamA).memberUserId(fx.member)
                .serviceDate(LocalDate.of(2026, 4, number)).title("記録" + number)
                .status(ServiceRecordStatus.CONFIRMED).build();
        em.persist(record);
        em.persist(ServiceRecordValueEntity.builder().serviceRecordId(record.getId()).fieldId(menuField)
                .value("施術" + number).build());
        em.persist(ServiceRecordValueEntity.builder().serviceRecordId(record.getId()).fieldId(amountField)
                .value(String.valueOf(number)).build());
        attachment(record.getId(), "後" + number + ".jpg", 1);
        attachment(record.getId(), "前" + number + ".jpg", 0);
        em.persist(ServiceRecordReactionEntity.builder().serviceRecordId(record.getId()).userId(fx.member)
                .reactionType(ReactionType.LIKE).build());
        return record.getId();
    }

    private static String fileKey(Long recordId, int sortOrder) {
        return "service-records/it/" + recordId + "-" + sortOrder;
    }

    private static String signedUrl(String fileKey) {
        return "https://files.example.test/" + fileKey;
    }

    private void attachment(Long recordId, String fileName, int sortOrder) {
        String fileKey = fileKey(recordId, sortOrder);
        ServiceRecordAttachmentEntity attachment = ServiceRecordAttachmentEntity.builder().serviceRecordId(recordId)
                .fileKey(fileKey).fileName(fileName).contentType("image/jpeg").fileSize(1L).sortOrder(sortOrder).build();
        em.persist(attachment);
        StorageAclScope scope = StorageAclScope.team(fx.teamA);
        em.persist(StorageAclEntity.builder().fileKey(fileKey).ownerId(fx.admin).scopeType(scope.type())
                .scopeKey(scope.scopeKey()).aclMode(StorageAclMode.CONTENT_BOUND).contentType("image/jpeg")
                .parentContentReferenceType("SERVICE_RECORD").parentContentReferenceKey(recordId.toString())
                .attachmentBindingType("SERVICE_RECORD_ATTACHMENT")
                .attachmentBindingKey(attachment.getId().toString())
                .status(StorageAclStatus.CLAIMED).expiresAt(Instant.now().plusSeconds(3600)).build());
    }
}
