package com.mannschaft.app.notification.fanout;

import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.api.ShiftBudgetHourlyRateMissingNoticeApi;
import com.mannschaft.app.notification.api.ShiftBudgetThresholdNoticeApi;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.service.NotificationBulkFanoutService;
import com.mannschaft.app.notification.service.NotificationBulkFanoutService.BudgetChunkProgress;
import com.mannschaft.app.notification.service.NotificationBulkFanoutService.RecipientMessage;
import com.mannschaft.app.notification.service.NotificationDispatchService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ShiftBudgetNotificationAtomicChunkIT extends AbstractMySqlIntegrationTest {
    @Autowired private NotificationFanoutJobService jobs;
    @Autowired private NotificationFanoutJobRepository jobRepository;
    @Autowired private NotificationFanoutJobMessageRepository messageRepository;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private ShiftBudgetThresholdNoticeApi thresholdNotice;
    @Autowired private ShiftBudgetHourlyRateMissingNoticeApi rateMissingNotice;
    @Autowired private JdbcTemplate jdbc;

    private final long organizationId = ThreadLocalRandom.current().nextLong(30_000_000, 40_000_000);
    private final long alertId = organizationId + 1;
    private final long allocationId = organizationId + 2;
    private final long firstUser = organizationId + 3;
    private final long secondUser = organizationId + 4;
    private final NotificationDispatchService dispatch = mock(NotificationDispatchService.class);

    @AfterEach
    void cleanUp() {
        jdbc.update("""
                DELETE m FROM notification_fanout_job_messages m JOIN notification_fanout_jobs j ON j.id = m.job_id
                WHERE j.organization_id = ?
                """, organizationId);
        jdbc.update("DELETE FROM notification_fanout_jobs WHERE organization_id = ?", organizationId);
        jdbc.update("DELETE FROM notifications WHERE organization_id = ?", organizationId);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lostChunkResultKeepsOneNotificationPerRecipientAndDispatchesOnlyCommittedIds(boolean threshold) {
        UUID jobId = enqueue(threshold);
        var writer = writer();
        var rows = recipients();

        // 1回目の結果を失ったワーカーから同じページが再送される。
        writer.commitAndDispatchBudgetChunk(jobId, 0, rows);
        assertThat(writer.commitAndDispatchBudgetChunk(jobId, 0, rows))
                .isEqualTo(new BudgetChunkProgress(secondUser, false));
        assertThat(writer.commitAndDispatchBudgetChunk(jobId, 0, List.of()))
                .isEqualTo(new BudgetChunkProgress(secondUser, false));
        assertThat(writer.commitAndDispatchBudgetChunk(jobId, secondUser, List.of()))
                .isEqualTo(new BudgetChunkProgress(secondUser, true));
        jobs.recordBudgetNoticeFailure(jobId, "確定済みチャンクの再配送が失敗した", 3, false);

        var storedJob = jobRepository.findById(jobId).orElseThrow();
        assertThat(storedJob.getStatus()).isEqualTo(NotificationFanoutJobStatus.DONE);
        assertThat(storedJob.getCursorSubjectId()).isEqualTo(secondUser);
        assertThat(storedJob.getInsertedCount()).isEqualTo(2);
        assertThat(storedJob.getRetryCount()).isZero();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<NotificationEntity>> captor = ArgumentCaptor.forClass(List.class);
        verify(dispatch).dispatchBatch(captor.capture());
        var ids = jdbc.queryForList("""
                SELECT id FROM notifications WHERE organization_id = ? ORDER BY user_id
                """, Long.class, organizationId);
        assertThat(captor.getValue()).extracting(NotificationEntity::getId).containsExactlyElementsOf(ids);
        assertThat(captor.getValue()).extracting(NotificationEntity::getUserId).containsExactly(firstUser, secondUser);
        assertThat(captor.getValue()).allSatisfy(notification -> {
            assertThat(notification.getScopeId()).isEqualTo(organizationId);
            assertThat(notification.getScopeType()).isEqualTo(NotificationScopeType.ORGANIZATION);
        });
    }

    @Test
    void cursorUpdateFailureRollsBackInsertedRowsAndDoesNotDispatch() {
        UUID jobId = enqueue(true);
        String trigger = "shift_budget_notice_atomic_" + organizationId;
        jdbc.execute("""
                CREATE TRIGGER %s BEFORE UPDATE ON notification_fanout_jobs FOR EACH ROW
                BEGIN
                    IF OLD.id = UUID_TO_BIN('%s') AND NEW.cursor_subject_id > OLD.cursor_subject_id THEN
                        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'budget notice test cursor failure';
                    END IF;
                END
                """.formatted(trigger, jobId));
        try {
            assertThatThrownBy(() -> writer().commitAndDispatchBudgetChunk(jobId, 0, recipients()))
                    .hasStackTraceContaining("budget notice test cursor failure");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notifications WHERE organization_id = ?",
                    Long.class, organizationId)).isZero();
            var stored = jobRepository.findById(jobId).orElseThrow();
            assertThat(stored.getCursorSubjectId()).isZero();
            assertThat(stored.getInsertedCount()).isZero();
            verifyNoInteractions(dispatch);
        } finally {
            jdbc.execute("DROP TRIGGER " + trigger);
        }
        assertThat(writer().commitAndDispatchBudgetChunk(jobId, 0, recipients()))
                .isEqualTo(new BudgetChunkProgress(secondUser, false));
    }

    @Test
    void fixedBudgetJobRejectsInvalidScopeAndShardBeforeInsertingRows() {
        UUID jobId = enqueue(false);
        jdbc.update("UPDATE notification_fanout_jobs SET shard_count = 2 WHERE id = UUID_TO_BIN(?)",
                jobId.toString());
        assertThatThrownBy(() -> writer().commitAndDispatchBudgetChunk(jobId, 0, recipients()))
                .isInstanceOf(IllegalArgumentException.class);
        jdbc.update("""
                UPDATE notification_fanout_jobs SET shard_count = 1, scope_ref = ?
                 WHERE id = UUID_TO_BIN(?)
                """, Long.toString(organizationId + 1), jobId.toString());
        assertThatThrownBy(() -> writer().commitAndDispatchBudgetChunk(jobId, 0, recipients()))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notifications WHERE organization_id = ?",
                Long.class, organizationId)).isZero();
        verifyNoInteractions(dispatch);
    }

    private UUID enqueue(boolean threshold) {
        if (threshold) {
            thresholdNotice.enqueue(alertId, organizationId, allocationId, 80);
            thresholdNotice.enqueue(alertId, organizationId, allocationId, 80);
        } else {
            rateMissingNotice.enqueue(UUID.randomUUID(), organizationId, allocationId, "team-slug");
        }
        UUID jobId = UUID.fromString(jdbc.queryForObject("""
                SELECT BIN_TO_UUID(id) FROM notification_fanout_jobs WHERE organization_id = ?
                """, String.class, organizationId));
        if (threshold) {
            var job = jobRepository.findById(jobId).orElseThrow();
            assertThat(job.getScopeRef()).isEqualTo(Long.toString(alertId));
            assertThat(job.getSourceId()).isEqualTo(allocationId);
            assertThat(job.getActionUrl()).isEqualTo("/admin/shift-budget/allocations?allocationId=" + allocationId);
            assertThat(messageRepository.findByJobId(jobId)).anySatisfy(message -> {
                assertThat(message.getLocale()).isEqualTo("en");
                assertThat(message.getTitle()).isEqualTo("Shift budget warning (80%)");
                assertThat(message.getBody()).isEqualTo("Budget has reached 80%");
            });
        }
        assertThat(jobs.tryMarkBudgetNoticeRunning(jobId)).isTrue();
        return jobId;
    }

    private NotificationBulkFanoutService writer() {
        return new NotificationBulkFanoutService(jdbc, dispatch, transactionManager, jobRepository);
    }

    private List<RecipientMessage> recipients() {
        return List.of(new RecipientMessage(firstUser, "件名", "本文"), new RecipientMessage(secondUser, "件名", "本文"));
    }
}
