package com.mannschaft.app.forms;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.provider.Arguments;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * フォーム提出の契約テストの基底（実 Security フィルタ・実 MySQL・commit あり）。
 *
 * <p>DisplayName の「回帰ガード」は、実装前から green で、変更後も動きを守るべき試験を表す。
 * それ以外は規則が未実装の間は失敗する試験である。</p>
 */
abstract class AbstractFormSubmissionContractIT extends AbstractMySqlIntegrationTest {

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private PlatformTransactionManager txManager;
    @PersistenceContext protected EntityManager em;

    protected FormSubmissionTestData data;

    @BeforeEach
    void createData() {
        data = new FormSubmissionTestData(em, txManager, mvc, mapper);
        data.create();
    }

    @AfterEach
    void deleteData() {
        data.delete();
    }

    /** SUBMITTED へ進む3つの経路。 */
    enum SubmitPath { CREATE, PUT, SUBMIT }

    static Stream<Arguments> scopesAndPaths() {
        return Arrays.stream(FormSubmissionTestData.Scope.values())
                .flatMap(scope -> Arrays.stream(SubmitPath.values()).map(path -> Arguments.of(scope, path)));
    }

    /**
     * 指定の経路で {@code values}（テキスト項目）を提出する操作を用意する。PUT は別の値の下書き、
     * submit は同じ値の下書きを先に保存しておく。
     */
    Supplier<FormSubmissionTestData.Res> prepare(SubmitPath path, FormSubmissionTestData.Scope scope,
                                                 Long templateId, Map<String, String> values) {
        List<Map<String, Object>> body = values.entrySet().stream()
                .map(e -> FormSubmissionTestData.text(e.getKey(), e.getValue())).toList();
        return switch (path) {
            case CREATE -> () -> data.createSubmission(scope, templateId, true, body);
            case PUT -> {
                Long id = data.submission(scope, templateId, SubmissionStatus.DRAFT,
                        FormSubmissionTestData.storedText("name", "下書きの値"));
                yield () -> data.put(scope, id, true, body);
            }
            case SUBMIT -> {
                Long id = data.submission(scope, templateId, SubmissionStatus.DRAFT, values.entrySet().stream()
                        .map(e -> FormSubmissionTestData.storedText(e.getKey(), e.getValue()))
                        .toArray(com.mannschaft.app.forms.entity.FormSubmissionValueEntity
                                .FormSubmissionValueEntityBuilder[]::new));
                yield () -> data.submit(scope, id);
            }
        };
    }
}
