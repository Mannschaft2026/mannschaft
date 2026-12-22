package com.mannschaft.app.notification.confirmable;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationPriority;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationRecipientEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationStatus;
import com.mannschaft.app.notification.confirmable.entity.UnconfirmedVisibility;
import com.mannschaft.app.notification.confirmable.service.ConfirmableNotificationQueryService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-N: 受信者本人の確認通知の未確認一覧の親チーム上限（F00 §20.3.1・AC-0159-39）。
 *
 * <p>送り元が非公開チームの確認通知は、受信者がそのチームの正式メンバー以上でなければ一覧に出さない。受信者行は今も在籍
 * していることを示さないため、非公開チームに在籍しない SYSTEM_ADMIN にも出さない（区分 (b)）。親の確認通知は受信者行と同じ
 * SQL で取得し、親の件数を増やしても問い合わせ本数が増えないこと（LAZY の N+1 が無いこと）も固定する。
 * 作成した行は後始末で消す（テスト作成データのみ）。</p>
 */
@org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-N: 確認通知の未確認一覧の親チーム上限（AC-0159-39）")
class ConfirmablePendingTeamContentCapIT extends AbstractMySqlIntegrationTest {

    @Autowired private ConfirmableNotificationQueryService queryService;
    @Autowired private org.springframework.test.web.servlet.MockMvc mockMvc;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager em;

    private TransactionTemplate tx;
    private ScopeContentFixture fixture;
    private final List<Long> notificationIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        fixture = tx.execute(t -> ScopeContentFixture.create(em));
        tx.executeWithoutResult(t -> ScopeContentFixture.setTeamVisibility(em, fixture.otherTeamId, "PUBLIC"));
    }

    @AfterEach
    void tearDown() {
        tx.executeWithoutResult(t -> {
            for (Long id : notificationIds) {
                em.createNativeQuery("DELETE FROM confirmable_notification_recipients WHERE confirmable_notification_id = :id")
                        .setParameter("id", id).executeUpdate();
                em.createNativeQuery("DELETE FROM confirmable_notifications WHERE id = :id")
                        .setParameter("id", id).executeUpdate();
            }
            fixture.delete(em);
        });
    }

    /** 確認通知（親）を作り、指定の受信者に未確認の受信者行を置く。 */
    private Long notify(Long teamId, Actor... recipients) {
        return tx.execute(t -> {
            ConfirmableNotificationEntity entity = ConfirmableNotificationEntity.builder()
                    .scopeType(com.mannschaft.app.membership.ScopeType.TEAM)
                    .scopeId(teamId)
                    .title("上限試練の確認通知")
                    .body("本文")
                    .priority(ConfirmableNotificationPriority.NORMAL)
                    .status(ConfirmableNotificationStatus.ACTIVE)
                    .deadlineAt(LocalDateTime.now().plusDays(7))
                    .unconfirmedVisibility(UnconfirmedVisibility.CREATOR_AND_ADMIN)
                    .totalRecipientCount(recipients.length)
                    .build();
            em.persist(entity);
            em.flush();
            for (Actor actor : recipients) {
                em.persist(ConfirmableNotificationRecipientEntity.builder()
                        .confirmableNotification(entity)
                        .user(em.getReference(UserEntity.class, fixture.user(actor)))
                        .confirmToken(UUID.randomUUID().toString())
                        .isConfirmed(false)
                        .build());
            }
            em.flush();
            notificationIds.add(entity.getId());
            return entity.getId();
        });
    }

    private List<Long> pendingParentIds(Actor actor) {
        return tx.execute(t -> queryService.listPending(fixture.user(actor)).stream()
                .map(r -> r.getConfirmableNotification().getId()).toList());
    }

    @Test
    @DisplayName("V-0159-39-7: 非公開チームの確認通知は、正式メンバー以上にだけ未確認一覧に出る（サポーター・在籍しない SYSTEM_ADMIN には出ない）")
    void 未確認一覧は非公開チームの確認通知を権限なしに出さない() {
        Long capped = notify(fixture.teamId, Actor.MEMBER, Actor.ADMIN, Actor.SUPPORTER, Actor.SYSTEM_ADMIN);
        Long open = notify(fixture.otherTeamId, Actor.MEMBER, Actor.SUPPORTER, Actor.SYSTEM_ADMIN);

        assertThat(pendingParentIds(Actor.MEMBER)).contains(capped, open);
        assertThat(pendingParentIds(Actor.ADMIN)).contains(capped);
        assertThat(pendingParentIds(Actor.SUPPORTER)).doesNotContain(capped).contains(open);
        assertThat(pendingParentIds(Actor.SYSTEM_ADMIN)).as("受信者行は在籍を示さない（区分 (b)）")
                .doesNotContain(capped).contains(open);
    }

    @Test
    @DisplayName("V-0159-39-8: 親の確認通知の件数を増やしても、未確認一覧の問い合わせ本数は増えない（親と受信者 user は受信者行と同じ SQL で取得）")
    void 親の件数を増やしても問い合わせ本数は増えない() {
        notify(fixture.teamId, Actor.MEMBER);
        notify(fixture.otherTeamId, Actor.MEMBER);
        long few = count(Actor.MEMBER);
        for (int i = 0; i < 10; i++) {
            notify(i % 2 == 0 ? fixture.teamId : fixture.otherTeamId, Actor.MEMBER);
        }
        long many = count(Actor.MEMBER);

        assertThat(pendingParentIds(Actor.MEMBER)).hasSize(12);
        assertThat(many).isEqualTo(few);
    }

    @Test
    @DisplayName("V-0159-39-9: 保留中一覧 API はトランザクションの外でも 200 で空でない応答を返し（受信者 user を遅延ロードしない）、非公開チームの確認通知を権限なしに出さない")
    void 保留中一覧APIはトランザクションの外で200を返す() throws Exception {
        Long capped = notify(fixture.teamId, Actor.MEMBER, Actor.SUPPORTER);
        Long open = notify(fixture.otherTeamId, Actor.MEMBER, Actor.SUPPORTER);
        Long memberCapped = recipientId(capped, Actor.MEMBER);
        Long memberOpen = recipientId(open, Actor.MEMBER);
        Long supporterCapped = recipientId(capped, Actor.SUPPORTER);
        Long supporterOpen = recipientId(open, Actor.SUPPORTER);

        String member = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/v1/me/confirmable-notifications/pending")
                        .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors
                                .user(String.valueOf(fixture.user(Actor.MEMBER)))))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        List<Number> memberRows = com.jayway.jsonpath.JsonPath.read(member, "$.data[*].id");
        assertThat(memberRows.stream().map(Number::longValue).toList())
                .as("正式メンバーには非公開チーム・公開チームの両方の受信者行（受信者 user の項目を読んでも 500 にならない）")
                .containsExactlyInAnyOrder(memberCapped, memberOpen);
        List<Number> memberUsers = com.jayway.jsonpath.JsonPath.read(member, "$.data[*].userId");
        assertThat(memberUsers).allMatch(u -> u.longValue() == fixture.user(Actor.MEMBER));

        String supporter = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/v1/me/confirmable-notifications/pending")
                        .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors
                                .user(String.valueOf(fixture.user(Actor.SUPPORTER)))))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        List<Number> supporterRows = com.jayway.jsonpath.JsonPath.read(supporter, "$.data[*].id");
        assertThat(supporterRows.stream().map(Number::longValue).toList())
                .as("サポーターには公開チームの受信者行だけ（非公開チームの受信者行は出さない）")
                .containsExactly(supporterOpen)
                .doesNotContain(supporterCapped);
    }

    /** 確認通知（親）と受信者の区分から、受信者行の ID を引く。 */
    private Long recipientId(Long notificationId, Actor actor) {
        return tx.execute(t -> ((Number) em.createNativeQuery(
                        "SELECT id FROM confirmable_notification_recipients WHERE confirmable_notification_id = :n AND user_id = :u")
                .setParameter("n", notificationId).setParameter("u", fixture.user(actor)).getSingleResult()).longValue());
    }

    private long count(Actor actor) {
        return tx.execute(t -> {
            em.clear();
            try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
                queryService.listPending(fixture.user(actor)).forEach(r -> {
                    r.getConfirmableNotification().getTitle();
                    r.getUser().getDisplayName();
                });
                return capture.totalCount();
            }
        });
    }
}
