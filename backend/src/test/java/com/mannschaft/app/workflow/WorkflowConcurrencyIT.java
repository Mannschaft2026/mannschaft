package com.mannschaft.app.workflow;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import com.mannschaft.app.workflow.dto.ApprovalDecisionRequest;
import com.mannschaft.app.workflow.dto.TemplateStepRequest;
import com.mannschaft.app.workflow.dto.UpdateWorkflowTemplateRequest;
import com.mannschaft.app.workflow.entity.WorkflowRequestApproverEntity;
import com.mannschaft.app.workflow.entity.WorkflowRequestEntity;
import com.mannschaft.app.workflow.entity.WorkflowRequestStepEntity;
import com.mannschaft.app.workflow.entity.WorkflowTemplateEntity;
import com.mannschaft.app.workflow.service.WorkflowApprovalService;
import com.mannschaft.app.workflow.service.WorkflowRequestService;
import com.mannschaft.app.workflow.service.WorkflowTemplateService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261226-0021: 承認判断・取下げ・テンプレート更新の競合を、独立した 2 つのトランザクションで検査する。
 *
 * <p>先の操作を未コミットのまま止め、後の操作が「DB の応答待ちで止まる」か「終わる」まで進めてから先をコミットする。
 * これで、後の操作がロックを待つ前に古いスナップショットを取っていた場合も検出できる。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261226-0021: ワークフローの同時操作")
class WorkflowConcurrencyIT extends AbstractMySqlIntegrationTest {

    @Autowired private WorkflowApprovalService approvalService;
    @Autowired private WorkflowRequestService requestService;
    @Autowired private WorkflowTemplateService templateService;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager em;

    private TransactionTemplate tx;
    private ScopeContentFixture fixture;
    private Long admin;
    private Long approverA;
    private Long approverB;
    private Long templateId;
    private Long requestId;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        fixture = tx.execute(t -> ScopeContentFixture.create(em));
        admin = fixture.user(Actor.ADMIN);
        approverA = fixture.user(Actor.MEMBER);
        approverB = fixture.user(Actor.DEPUTY_ADMIN);
    }

    @AfterEach
    void tearDown() {
        tx.executeWithoutResult(t -> {
            if (requestId != null) {
                delete("workflow_request_approvers WHERE request_step_id IN "
                        + "(SELECT id FROM workflow_request_steps WHERE request_id = :id)", requestId);
                delete("workflow_request_steps WHERE request_id = :id", requestId);
                delete("workflow_requests WHERE id = :id", requestId);
            }
            if (templateId != null) {
                delete("workflow_template_steps WHERE template_id = :id", templateId);
                delete("workflow_templates WHERE id = :id", templateId);
            }
            fixture.delete(em);
        });
    }

    @Test
    @DisplayName("ALL の承認者が同時に承認しても、申請は APPROVED になる")
    void ALLの同時承認で申請が完了する() {
        createRequest(ApprovalType.ALL);

        Throwable second = race(() -> decide(approverA, "APPROVED"), () -> decide(approverB, "APPROVED"));

        assertThat(second).isNull();
        assertThat(status()).isEqualTo("APPROVED");
        assertThat(decisions()).containsExactly("APPROVED", "APPROVED");
    }

    @Test
    @DisplayName("ANY の承認者が全員同時に却下しても、申請は REJECTED になる")
    void ANYの同時却下で申請が却下になる() {
        createRequest(ApprovalType.ANY);

        Throwable second = race(() -> decide(approverA, "REJECTED"), () -> decide(approverB, "REJECTED"));

        assertThat(second).isNull();
        assertThat(status()).isEqualTo("REJECTED");
        assertThat(decisions()).containsExactly("REJECTED", "REJECTED");
    }

    @Test
    @DisplayName("取下げと競合した承認は拒まれ、取り下げた申請に判断を残さない")
    void 取下げの後に続く承認は拒まれる() {
        createRequest(ApprovalType.ALL);

        Throwable second = race(this::withdraw, () -> decide(approverA, "APPROVED"));

        assertThat(second).isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getErrorCode())
                .isEqualTo(WorkflowErrorCode.INVALID_STATUS_TRANSITION));
        assertThat(status()).isEqualTo("WITHDRAWN");
        assertThat(decisions()).containsExactly("PENDING", "PENDING");
    }

    @Test
    @DisplayName("最後の承認と競合した取下げは拒まれ、申請は APPROVED のまま")
    void 完了した承認の後に続く取下げは拒まれる() {
        createRequest(ApprovalType.ANY);

        Throwable second = race(() -> decide(approverA, "APPROVED"), this::withdraw);

        assertThat(second).isInstanceOfAny(BusinessException.class, ObjectOptimisticLockingFailureException.class);
        assertThat(status()).isEqualTo("APPROVED");
    }

    @Test
    @DisplayName("同じ version のテンプレート更新が同時に来たら、後の更新は競合で拒まれる")
    void テンプレートの同時更新は後を拒む() {
        createRequest(ApprovalType.ALL);

        Throwable second = race(() -> updateTemplate(approverA), () -> updateTemplate(approverB));

        assertThat(second).isInstanceOf(ObjectOptimisticLockingFailureException.class);
        assertThat(strings("SELECT approver_user_ids FROM workflow_template_steps WHERE template_id = :id", templateId))
                .containsExactly("[" + approverA + "]");
    }

    /**
     * first を未コミットのまま保持し、second が DB 待ちで止まるか終わるまで待ってから first をコミットする。
     *
     * @return second が投げた例外（成功なら null）
     */
    private Throwable race(Runnable first, Runnable second) {
        CompletableFuture<Thread> secondThread = new CompletableFuture<>();
        CompletableFuture<Void> secondResult = new CompletableFuture<>();
        tx.executeWithoutResult(t -> {
            first.run();
            em.flush();
            Thread thread = new Thread(() -> {
                secondThread.complete(Thread.currentThread());
                try {
                    second.run();
                    secondResult.complete(null);
                } catch (Throwable e) {
                    secondResult.completeExceptionally(e);
                }
            }, "workflow-race-second");
            thread.setDaemon(true);
            thread.start();
            awaitBlockedOrDone(secondThread.join(), secondResult);
        });
        try {
            secondResult.orTimeout(60, TimeUnit.SECONDS).join();
            return null;
        } catch (CompletionException e) {
            return e.getCause();
        }
    }

    /** thread が MySQL の応答を 1 秒続けて待っている（＝行ロック待ち）か、処理が終わるまで待つ。 */
    private static void awaitBlockedOrDone(Thread thread, CompletableFuture<Void> result) {
        long deadline = System.nanoTime() + Duration.ofSeconds(40).toNanos();
        int waitingSamples = 0;
        while (!result.isDone() && waitingSamples < 20) {
            assertThat(System.nanoTime()).as("後の操作がロック待ちにも完了にもならない: %s",
                    Arrays.toString(thread.getStackTrace())).isLessThan(deadline);
            boolean waiting = Arrays.stream(thread.getStackTrace())
                    .anyMatch(frame -> frame.getClassName().startsWith("com.mysql.cj.protocol.ReadAheadInputStream"));
            waitingSamples = waiting ? waitingSamples + 1 : 0;
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }

    private void decide(Long userId, String decision) {
        approvalService.decide(requestId, userId, new ApprovalDecisionRequest(decision, null, null), Optional.empty());
    }

    private void withdraw() {
        requestService.withdrawRequest("teams", fixture.teamId, requestId, admin);
    }

    /** ステップだけを変える更新（テンプレート本体の列は変えない）。 */
    private void updateTemplate(Long approver) {
        templateService.updateTemplate("teams", fixture.teamId, templateId, admin, new UpdateWorkflowTemplateRequest(
                "同時操作", null, null, null, false, 0, 0L,
                List.of(new TemplateStepRequest(1, "一次", "ALL", "USER", "[" + approver + "]", null, null)), null));
    }

    private void createRequest(ApprovalType approvalType) {
        tx.executeWithoutResult(t -> {
            WorkflowTemplateEntity template = WorkflowTemplateEntity.builder()
                    .scopeType("teams").scopeId(fixture.teamId).name("同時操作").createdBy(admin).build();
            em.persist(template);
            WorkflowRequestEntity request = WorkflowRequestEntity.builder()
                    .templateId(template.getId()).scopeType("teams").scopeId(fixture.teamId).title("同時操作")
                    .requestedBy(admin).status(WorkflowStatus.IN_PROGRESS).currentStepOrder(1).build();
            em.persist(request);
            WorkflowRequestStepEntity step = WorkflowRequestStepEntity.builder()
                    .requestId(request.getId()).stepOrder(1).approvalType(approvalType)
                    .status(StepStatus.IN_PROGRESS).build();
            em.persist(step);
            for (Long approver : List.of(approverA, approverB)) {
                em.persist(WorkflowRequestApproverEntity.builder()
                        .requestStepId(step.getId()).approverUserId(approver).build());
            }
            templateId = template.getId();
            requestId = request.getId();
        });
    }

    private String status() {
        return strings("SELECT status FROM workflow_requests WHERE id = :id", requestId).get(0);
    }

    private List<String> decisions() {
        return strings("SELECT a.decision FROM workflow_request_approvers a "
                + "JOIN workflow_request_steps s ON s.id = a.request_step_id WHERE s.request_id = :id ORDER BY a.id",
                requestId);
    }

    private List<String> strings(String sql, Long id) {
        return tx.execute(t -> {
            List<?> rows = em.createNativeQuery(sql).setParameter("id", id).getResultList();
            return rows.stream().map(String::valueOf).toList();
        });
    }

    private void delete(String fromAndWhere, Long id) {
        em.createNativeQuery("DELETE FROM " + fromAndWhere).setParameter("id", id).executeUpdate();
    }
}
