package com.mannschaft.app.role;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.service.MembershipService;
import com.mannschaft.app.role.dto.RoleChangeRequest;
import com.mannschaft.app.role.event.MembershipChangedEvent;
import com.mannschaft.app.role.repository.RoleRepository;
import com.mannschaft.app.role.service.RolePermissionCacheGenerationService;
import com.mannschaft.app.role.service.RolePermissionCleanupService;
import com.mannschaft.app.role.service.RoleService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import com.mannschaft.app.team.TeamErrorCode;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.mockito.AdditionalAnswers;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.assertj.core.api.Assertions.fail;

/**
 * CMP-261124-0159 PR-RC: ロール変更（{@code PATCH /teams/{slug}/members/{userId}/role}・{@link RoleService#changeRole}）が
 * 所属の区分（{@code memberships.role_kind}）とそろうことの実 MySQL 結合テスト。
 *
 * <p>欠陥: MEMBER・DEPUTY_ADMIN を SUPPORTER / GUEST へ降格しても {@code user_roles} だけが書き換わり、在籍の
 * {@code role_kind='MEMBER'} が残るため、実効ロールの解決（F00.5 §8.3。所属側の MEMBER が優先）でメンバー限定の閲覧権限が
 * 残っていた。逆に、所属だけのサポーター（{@code user_roles} 行が無い）を昇格すると ROLE_001 で必ず拒否されていた。</p>
 *
 * <p>区分の変更は新しい在籍行として扱う（F00.5 EC-10: 旧行を {@code leave_reason=TRANSFER} で終え、新しい行を作る）。
 * GUEST は在籍を持たない（{@code user_roles} の GUEST 行だけ）。SUPPORTER は在籍だけで、{@code user_roles} 行を持たない
 * （V60.010 で SUPPORTER 行は廃止済み）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@RecordApplicationEvents
@DisplayName("CMP-261124-0159 PR-RC ロール変更と所属の区分の整合（降格・昇格）")
class RoleChangeMembershipKindIT extends AbstractMySqlIntegrationTest {

    @Autowired private RoleService roleService;
    @Autowired private RoleRepository roleRepository;
    @Autowired private AccessControlService accessControlService;
    @Autowired private ScopeContentAccessGate scopeContentAccessGate;
    @Autowired private RolePermissionCacheGenerationService generationService;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private ApplicationEvents events;
    @Autowired private org.springframework.context.ApplicationEventPublisher eventPublisher;
    @PersistenceContext private EntityManager em;

    private TransactionTemplate tx;
    private ScopeContentFixture fixture;
    private final List<Long> extraUsers = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final List<Long> timetableIds = new java.util.concurrent.CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        fixture = tx.execute(t -> ScopeContentFixture.create(em));
    }

    @AfterEach
    void tearDown() {
        tx.executeWithoutResult(t -> {
            if (!timetableIds.isEmpty()) {
                em.createNativeQuery("DELETE FROM personal_timetable_slots WHERE personal_timetable_id IN (:ids)")
                        .setParameter("ids", timetableIds).executeUpdate();
                em.createNativeQuery("DELETE FROM personal_timetables WHERE id IN (:ids)")
                        .setParameter("ids", timetableIds).executeUpdate();
            }
            fixture.delete(em);
            if (!extraUsers.isEmpty()) {
                em.createNativeQuery("DELETE FROM user_roles WHERE user_id IN (:ids)").setParameter("ids", extraUsers)
                        .executeUpdate();
                em.createNativeQuery("DELETE FROM memberships WHERE user_id IN (:ids)").setParameter("ids", extraUsers)
                        .executeUpdate();
                em.createNativeQuery("DELETE FROM users WHERE id IN (:ids)").setParameter("ids", extraUsers)
                        .executeUpdate();
            }
        });
    }

    // ───────── (a)(b) 公開チームでの降格: 在籍の区分も変わり、非公開にしたチームの中身を読めない ─────────

    @Test
    @DisplayName("(a) 公開チームで MEMBER（user_roles に MEMBER 行あり）を SUPPORTER に降格すると在籍が SUPPORTER になり、非公開にしたチームの中身を読めない")
    void MEMBERをSUPPORTERへ降格すると在籍もSUPPORTER() {
        setVisibility("SUPPORTERS_AND_ABOVE");
        Long member = user(Actor.MEMBER);
        insertMemberRoleRow(member);
        long generationBefore = generation();
        events.clear();

        roleService.changeRole(fixture.teamId, "TEAM", member, new RoleChangeRequest(roleId("SUPPORTER")),
                user(Actor.ADMIN));

        assertThat(snapshot(member)).isEqualTo(Map.of("memberships", List.of("SUPPORTER"), "userRoles", List.of()));
        assertThat(endedRows(member)).as("旧 MEMBER 在籍は TRANSFER で終わる（新しい在籍行として扱う）")
                .containsExactly("MEMBER:TRANSFER");
        assertThat(accessControlService.resolveEffectiveRoleName(member, fixture.teamId, "TEAM")).isEqualTo("SUPPORTER");
        assertThat(generation()).as("認可キャッシュの世代が進む").isGreaterThan(generationBefore);
        assertThat(changeTypes(member)).as("在籍の終了と開始のイベント")
                .contains(MembershipChangedEvent.ChangeType.REMOVED, MembershipChangedEvent.ChangeType.ASSIGNED);
        assertThat(memberCount()).as("member_count は在籍実勢と一致").isEqualTo(liveMemberCount());

        setVisibility("MEMBERS_AND_ABOVE");
        assertThat(scopeContentAccessGate.canAccessScopeContent(member, fixture.teamId, "TEAM"))
                .as("降格したサポーターは非公開チームの中身を読めない").isFalse();
    }

    @Test
    @DisplayName("(a) 所属だけの MEMBER（user_roles 行なし）・DEPUTY_ADMIN を SUPPORTER に降格しても在籍が SUPPORTER になり、中身を読めない")
    void 所属だけのMEMBERとDEPUTY_ADMINもSUPPORTERへ降格できる() {
        setVisibility("SUPPORTERS_AND_ABOVE");
        for (Actor actor : List.of(Actor.MEMBER, Actor.DEPUTY_ADMIN)) {
            Long target = user(actor);
            roleService.changeRole(fixture.teamId, "TEAM", target, new RoleChangeRequest(roleId("SUPPORTER")),
                    user(Actor.ADMIN));

            assertThat(snapshot(target)).as("actor=%s", actor)
                    .isEqualTo(Map.of("memberships", List.of("SUPPORTER"), "userRoles", List.of()));
            assertThat(accessControlService.resolveEffectiveRoleName(target, fixture.teamId, "TEAM"))
                    .as("actor=%s", actor).isEqualTo("SUPPORTER");
        }
        setVisibility("MEMBERS_AND_ABOVE");
        for (Actor actor : List.of(Actor.MEMBER, Actor.DEPUTY_ADMIN)) {
            assertThat(scopeContentAccessGate.canAccessScopeContent(user(actor), fixture.teamId, "TEAM"))
                    .as("actor=%s", actor).isFalse();
        }
    }

    @Test
    @DisplayName("(b) 公開チームで MEMBER・DEPUTY_ADMIN を GUEST に降格すると在籍が終わり（GUEST は在籍を持たない）、中身を読めない")
    void GUESTへの降格は在籍を終える() {
        setVisibility("SUPPORTERS_AND_ABOVE");
        Long member = user(Actor.MEMBER);
        Long deputy = user(Actor.DEPUTY_ADMIN);
        insertMemberRoleRow(member);
        long generationBefore = generation();
        events.clear();

        for (Long target : List.of(member, deputy)) {
            roleService.changeRole(fixture.teamId, "TEAM", target, new RoleChangeRequest(roleId("GUEST")),
                    user(Actor.ADMIN));

            assertThat(snapshot(target)).isEqualTo(Map.of("memberships", List.of(), "userRoles", List.of("GUEST")));
            assertThat(endedRows(target)).containsExactly("MEMBER:TRANSFER");
            assertThat(accessControlService.resolveEffectiveRoleName(target, fixture.teamId, "TEAM")).isEqualTo("GUEST");
            assertThat(changeTypes(target)).contains(MembershipChangedEvent.ChangeType.REMOVED);
        }
        assertThat(generation()).isGreaterThan(generationBefore);
        assertThat(memberCount()).isEqualTo(liveMemberCount());

        setVisibility("MEMBERS_AND_ABOVE");
        for (Long target : List.of(member, deputy)) {
            assertThat(scopeContentAccessGate.canAccessScopeContent(target, fixture.teamId, "TEAM")).isFalse();
        }
    }

    // ───────── (c) 非公開チームでは SUPPORTER・GUEST への変更は TEAM_073（既存の契約） ─────────

    @Test
    @DisplayName("(c) 非公開チームでは SUPPORTER・GUEST への変更が TEAM_073 で、在籍・user_roles は不変（user_roles 行の有無に依らない）")
    void 非公開チームでは降格がTEAM_073() {
        Long withRow = user(Actor.MEMBER);
        Long deputy = user(Actor.DEPUTY_ADMIN);
        insertMemberRoleRow(withRow);
        for (Long target : List.of(withRow, deputy)) {
            for (String role : List.of("SUPPORTER", "GUEST")) {
                Map<String, List<String>> before = snapshot(target);
                BusinessException e = business(() -> roleService.changeRole(fixture.teamId, "TEAM", target,
                        new RoleChangeRequest(roleId(role)), user(Actor.ADMIN)));
                assertThat(e.getErrorCode()).as("role=%s", role).isEqualTo(TeamErrorCode.TEAM_073);
                assertThat(snapshot(target)).isEqualTo(before);
            }
        }
        // 所属だけの MEMBER（user_roles 行なし）
        Long membershipOnly = tx.execute(t -> {
            Long id = fixture.user(Actor.OTHER_TEAM_MEMBER);
            MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, fixture.teamId, RoleKind.MEMBER);
            return id;
        });
        BusinessException e = business(() -> roleService.changeRole(fixture.teamId, "TEAM", membershipOnly,
                new RoleChangeRequest(roleId("SUPPORTER")), user(Actor.ADMIN)));
        assertThat(e.getErrorCode()).isEqualTo(TeamErrorCode.TEAM_073);
        assertThat(snapshot(membershipOnly).get("memberships")).containsExactly("MEMBER");
    }

    // ───────── (d) 所属だけのサポーターの昇格 ─────────

    @Test
    @DisplayName("(d) 所属だけのサポーター（user_roles 行なし）を MEMBER に昇格できる: user_roles に MEMBER 行・在籍は MEMBER（旧 SUPPORTER 在籍は TRANSFER で終わる）")
    void 所属だけのサポーターをMEMBERへ昇格できる() {
        setVisibility("SUPPORTERS_AND_ABOVE");
        Long supporter = user(Actor.SUPPORTER);
        long generationBefore = generation();
        events.clear();

        roleService.changeRole(fixture.teamId, "TEAM", supporter, new RoleChangeRequest(roleId("MEMBER")),
                user(Actor.ADMIN));

        assertThat(snapshot(supporter)).isEqualTo(Map.of("memberships", List.of("MEMBER"), "userRoles", List.of("MEMBER")));
        assertThat(endedRows(supporter)).containsExactly("SUPPORTER:TRANSFER");
        assertThat(accessControlService.resolveEffectiveRoleName(supporter, fixture.teamId, "TEAM")).isEqualTo("MEMBER");
        assertThat(generation()).isGreaterThan(generationBefore);
        assertThat(changeTypes(supporter)).as("昇格はスコープを離れないので REMOVED を出さない（後始末で昇格した人の状態を消さない）")
                .contains(MembershipChangedEvent.ChangeType.ASSIGNED)
                .doesNotContain(MembershipChangedEvent.ChangeType.REMOVED);
        assertThat(memberCount()).isEqualTo(liveMemberCount());

        setVisibility("MEMBERS_AND_ABOVE");
        assertThat(scopeContentAccessGate.canAccessScopeContent(supporter, fixture.teamId, "TEAM")).isTrue();
    }

    @Test
    @DisplayName("(d) 昇格・降格を往復しても在籍中の行は常に 1 行で、区分は最後のロールに一致する")
    void 往復しても在籍は1行() {
        setVisibility("SUPPORTERS_AND_ABOVE");
        Long supporter = user(Actor.SUPPORTER);
        Long admin = user(Actor.ADMIN);

        roleService.changeRole(fixture.teamId, "TEAM", supporter, new RoleChangeRequest(roleId("DEPUTY_ADMIN")), admin);
        assertThat(snapshot(supporter)).isEqualTo(Map.of("memberships", List.of("MEMBER"), "userRoles", List.of("DEPUTY_ADMIN")));
        roleService.changeRole(fixture.teamId, "TEAM", supporter, new RoleChangeRequest(roleId("SUPPORTER")), admin);
        assertThat(snapshot(supporter)).isEqualTo(Map.of("memberships", List.of("SUPPORTER"), "userRoles", List.of()));
        roleService.changeRole(fixture.teamId, "TEAM", supporter, new RoleChangeRequest(roleId("GUEST")), admin);
        assertThat(snapshot(supporter)).isEqualTo(Map.of("memberships", List.of(), "userRoles", List.of("GUEST")));
        roleService.changeRole(fixture.teamId, "TEAM", supporter, new RoleChangeRequest(roleId("MEMBER")), admin);
        assertThat(snapshot(supporter)).isEqualTo(Map.of("memberships", List.of("MEMBER"), "userRoles", List.of("MEMBER")));
        assertThat(memberCount()).isEqualTo(liveMemberCount());
    }

    @Test
    @DisplayName("範囲外: 当該チームに在籍もロールも無い利用者（部外者・他チームのメンバー）は ROLE_001 で、在籍・ロールは作られない")
    void 範囲外の利用者はROLE_001() {
        setVisibility("SUPPORTERS_AND_ABOVE");
        for (Actor actor : List.of(Actor.OUTSIDER, Actor.OTHER_TEAM_MEMBER, Actor.OTHER_ORG_MEMBER)) {
            Long target = user(actor);
            BusinessException e = business(() -> roleService.changeRole(fixture.teamId, "TEAM", target,
                    new RoleChangeRequest(roleId("MEMBER")), user(Actor.ADMIN)));
            assertThat(e.getErrorCode()).as("actor=%s", actor).isEqualTo(RoleErrorCode.ROLE_001);
            assertThat(snapshot(target)).as("actor=%s", actor)
                    .isEqualTo(Map.of("memberships", List.of(), "userRoles", List.of()));
        }
    }

    @Test
    @DisplayName("範囲外: 権限の無い操作者（MEMBER・サポーター・部外者・他チームの ADMIN）は所属だけのサポーターを昇格できない（従来の拒否）")
    void 権限なしは昇格できない() {
        setVisibility("SUPPORTERS_AND_ABOVE");
        Long supporter = user(Actor.SUPPORTER);
        for (Actor operator : List.of(Actor.MEMBER, Actor.SUPPORTER, Actor.OUTSIDER, Actor.OTHER_TEAM_MEMBER)) {
            BusinessException e = business(() -> roleService.changeRole(fixture.teamId, "TEAM", supporter,
                    new RoleChangeRequest(roleId("MEMBER")), user(operator)));
            assertThat(e.getErrorCode()).as("operator=%s", operator).isNotEqualTo(RoleErrorCode.ROLE_001);
            assertThat(snapshot(supporter)).isEqualTo(Map.of("memberships", List.of("SUPPORTER"), "userRoles", List.of()));
        }
    }

    // ───────── 組織でも同じ ─────────

    @Test
    @DisplayName("組織: MEMBER を SUPPORTER に降格すると在籍が SUPPORTER になる（実効ロール SUPPORTER）")
    void 組織でも降格で在籍がSUPPORTER() {
        Long orgMember = user(Actor.OTHER_TEAM_MEMBER);
        tx.executeWithoutResult(t -> MembershipTestHelper.insertMembership(em, orgMember, ScopeType.ORGANIZATION,
                fixture.parentOrgId, RoleKind.MEMBER));

        roleService.changeRole(fixture.parentOrgId, "ORGANIZATION", orgMember,
                new RoleChangeRequest(roleId("SUPPORTER")), user(Actor.PARENT_ORG_ADMIN));

        List<String> kinds = tx.execute(t -> stringList(em.createNativeQuery("SELECT role_kind FROM memberships "
                + "WHERE user_id = :u AND scope_type = 'ORGANIZATION' AND scope_id = :o AND left_at IS NULL")
                .setParameter("u", orgMember).setParameter("o", fixture.parentOrgId).getResultList()));
        assertThat(kinds).containsExactly("SUPPORTER");
        assertThat(accessControlService.resolveEffectiveRoleName(orgMember, fixture.parentOrgId, "ORGANIZATION"))
                .isEqualTo("SUPPORTER");
    }

    // ───────── 途中で失敗したときの原子性（個人時間割のリンク） ─────────

    @Test
    @DisplayName("降格の途中（在籍の付け替えの後）で失敗すると、ロール・在籍・個人時間割のリンクがすべて元のまま残る。成功すればリンクは外れる")
    void 途中で失敗したらリンクも残る() {
        setVisibility("SUPPORTERS_AND_ABOVE");
        Long member = user(Actor.MEMBER);
        insertMemberRoleRow(member);
        Long slotId = insertLinkedSlot(member);
        Map<String, List<String>> before = snapshot(member);

        RoleService target = AopTestUtils.getUltimateTargetObject(roleService);
        Object real = ReflectionTestUtils.getField(target, "rolePermissionCleanupService");
        RolePermissionCleanupService failing = Mockito.mock(RolePermissionCleanupService.class);
        Mockito.doThrow(new IllegalStateException("PR-RC 試練: 在籍の付け替えの後の失敗"))
                .when(failing).removeMismatched(any(), any(), any(), any());
        ReflectionTestUtils.setField(target, "rolePermissionCleanupService", failing);
        try {
            assertThatThrownBy(() -> roleService.changeRole(fixture.teamId, "TEAM", member,
                    new RoleChangeRequest(roleId("GUEST")), user(Actor.ADMIN)))
                    .isInstanceOf(IllegalStateException.class);
        } finally {
            ReflectionTestUtils.setField(target, "rolePermissionCleanupService", real);
        }

        assertThat(snapshot(member)).as("ロール・在籍は元のまま").isEqualTo(before);
        assertThat(linkedTeamId(slotId)).as("個人時間割のリンクも元のまま（解除だけが先にコミットされない）")
                .isEqualTo(fixture.teamId);

        roleService.changeRole(fixture.teamId, "TEAM", member, new RoleChangeRequest(roleId("GUEST")), user(Actor.ADMIN));
        assertThat(linkedTeamId(slotId)).as("降格が成功すればリンクは外れる").isNull();
    }

    // ───────── 並行: 在籍の無い GUEST の同時昇格 ─────────

    @Test
    @DisplayName("在籍の無い GUEST 2 人を、別々の操作者（ADMIN・DEPUTY_ADMIN）が同じチームで同時に昇格しても（20 回）、両方が在籍の検索を終えてから進めてもデッドロックせず、両方とも MEMBER の在籍になる")
    void 在籍の無いGUESTの同時昇格はデッドロックしない() throws Exception {
        setVisibility("SUPPORTERS_AND_ABOVE");
        List<Long> operators = List.of(user(Actor.ADMIN), user(Actor.DEPUTY_ADMIN));
        Long memberRole = roleId("MEMBER");
        // 認可キャッシュ世代の行を先に作っておく（世代の初回作成どうしの競合ではなく、在籍の読み取りの競合だけを見る）
        roleService.changeRole(fixture.teamId, "TEAM", newGuest(9_690_000_000L + randomOffset()),
                new RoleChangeRequest(memberRole), operators.get(0));

        // 両方のトランザクションが「在籍の検索」（findActiveRoleKindForUpdate）を終えるまで待ち合わせてから先へ進める。
        // 検索が挿入先のギャップをロックする実装なら、ここで両方がギャップを持ったまま INSERT に進み循環待ちになる。
        RoleService target = AopTestUtils.getUltimateTargetObject(roleService);
        MembershipService real = (MembershipService) ReflectionTestUtils.getField(target, "membershipService");
        java.util.concurrent.atomic.AtomicReference<CyclicBarrier> afterSearch = new java.util.concurrent.atomic.AtomicReference<>();
        MembershipService gated = Mockito.mock(MembershipService.class, AdditionalAnswers.delegatesTo(real));
        Mockito.doAnswer(inv -> {
            Object found = real.findActiveRoleKindForUpdate(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2));
            try {
                afterSearch.get().await(20, TimeUnit.SECONDS);
            } catch (java.util.concurrent.BrokenBarrierException | java.util.concurrent.TimeoutException e) {
                throw new IllegalStateException("待ち合わせに失敗（片方のトランザクションが在籍の検索より前で止まった）", e);
            }
            return found;
        }).when(gated).findActiveRoleKindForUpdate(any(), any(), any());

        int deadlocks = 0;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        // 作った索引を 1 本ずつ記録する（途中で失敗しても、作った分だけを finally で消す）
        List<String[]> createdIndexes = new ArrayList<>();
        try {
            createProductionIndexes(createdIndexes);
            ReflectionTestUtils.setField(target, "membershipService", gated);
            for (int round = 0; round < 20; round++) {
                // 2 人を在籍の索引上の同じギャップに置く（間に在籍の行を置かない）。ロールの索引では、片方のロール行の
                // ロック読み取り（範囲の次の行まで取る）がもう片方の行に届いて直列化しないよう、間に在籍の無い利用者の
                // ロール行を 1 件はさむ（その利用者は変更しない）
                long base = 9_700_000_000L + randomOffset();
                newGuest(base + 1);
                List<Long> guests = List.of(newGuest(base), newGuest(base + 2));
                afterSearch.set(new CyclicBarrier(2));
                CyclicBarrier start = new CyclicBarrier(2);
                List<Future<Throwable>> futures = new ArrayList<>();
                for (int i = 0; i < guests.size(); i++) {
                    Long guest = guests.get(i);
                    Long operator = operators.get(i);
                    futures.add(pool.submit(() -> {
                        start.await(10, TimeUnit.SECONDS);
                        try {
                            roleService.changeRole(fixture.teamId, "TEAM", guest, new RoleChangeRequest(memberRole),
                                    operator);
                            return null;
                        } catch (Throwable t) {
                            return t;
                        }
                    }));
                }
                for (int i = 0; i < guests.size(); i++) {
                    Throwable failure = futures.get(i).get(90, TimeUnit.SECONDS);
                    if (isDeadlock(failure)) {
                        deadlocks++;
                    }
                    assertThat(failure).as("round=%s guest=%s", round, i).isNull();
                    assertThat(snapshot(guests.get(i))).as("round=%s guest=%s", round, i)
                            .isEqualTo(Map.of("memberships", List.of("MEMBER"), "userRoles", List.of("MEMBER")));
                }
            }
        } finally {
            // 差し替えの成否に依らず本物へ戻す（本物を入れ直すだけなので無害）
            ReflectionTestUtils.setField(target, "membershipService", real);
            pool.shutdownNow();
            dropIndexes(createdIndexes);
        }
        assertThat(deadlocks).as("デッドロック（MySQL 1213）の回数").isZero();
    }

    // ───────── 並行: 個人時間割のリンク解除は最新の確定行に効く ─────────

    @Test
    @DisplayName("退出の取引がスナップショットを作った後に別の取引がリンクを確定しても、同じ取引の REMOVED でそのリンクも解除される")
    void 並行して確定したリンクも解除される() throws Exception {
        Long member = user(Actor.MEMBER);
        CountDownLatch snapshotTaken = new CountDownLatch(1);
        CountDownLatch linkCommitted = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Long> linker = pool.submit(() -> {
                snapshotTaken.await(20, TimeUnit.SECONDS);
                Long slotId = insertLinkedSlot(member); // 別の取引で確定する
                linkCommitted.countDown();
                return slotId;
            });
            tx.executeWithoutResult(t -> {
                // REPEATABLE READ のスナップショットを作る（以後の通常の読み取りは、この後に確定した行を見ない）
                em.createNativeQuery("SELECT COUNT(*) FROM personal_timetable_slots").getSingleResult();
                snapshotTaken.countDown();
                try {
                    assertThat(linkCommitted.await(20, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                eventPublisher.publishEvent(new MembershipChangedEvent(
                        member, "TEAM", fixture.teamId, MembershipChangedEvent.ChangeType.REMOVED));
            });
            Long slotId = linker.get(30, TimeUnit.SECONDS);
            assertThat(linkedTeamId(slotId)).as("スナップショットの後に確定したリンクも解除される").isNull();
        } finally {
            pool.shutdownNow();
        }
    }

    // ───────── helpers ─────────

    /**
     * 招待・参加申請の承認・ロール変更が作る暫定の MEMBER 行（F01.2 03「暫定で MEMBER 行を作る」・CMP-261020-1558）を置く。
     * {@link MembershipTestHelper#insertUserRole} は所属ロールの行を禁じているため、本番の経路が作る形を直接置く。
     */
    private void insertMemberRoleRow(Long userId) {
        tx.executeWithoutResult(t -> em.createNativeQuery("INSERT INTO user_roles (user_id, role_id, team_id, "
                        + "organization_id, created_at, updated_at) VALUES (:u, :r, :t, NULL, UTC_TIMESTAMP(), UTC_TIMESTAMP())")
                .setParameter("u", userId).setParameter("r", roleId("MEMBER")).setParameter("t", fixture.teamId)
                .executeUpdate());
    }

    /**
     * 本番の索引（{@code db/migration-baseline/B276.*__baseline.sql} の {@code CREATE TABLE} と同じ定義）を、試練の間だけ作る。
     *
     * <p>試験のスキーマは Entity から作る（ddl-auto=create）ため索引が無く、ロック読み取りが表全体を走査して直列化し、
     * 本番のロックの形（索引の範囲とその次のギャップ）を再現できない。Spring の文脈ごと Flyway のスキーマへ切り替えることは
     * できない（試験のプロファイルは Flyway を止めている）ので、本番の索引の定義をそのまま写す。名前・列・一意性は本番と同じ。
     * {@code user_roles} の {@code uq_user_roles_user_scope(user_id, scope_key)} は生成列 {@code scope_key} が試験のスキーマに
     * 無いため写せない（本番で同じ検索に使われうる {@code idx_user_roles_team_user_keyset} を写す）。</p>
     *
     * <p>作った索引は作った直後に {@code created} へ 1 本ずつ記録する（途中で失敗しても、記録した分を呼び出し側が消す）。
     * 既にある索引は作らず記録もしない（消さない）。</p>
     */
    private void createProductionIndexes(List<String[]> created) {
        String[][] specs = {
                {"user_roles", "idx_user_roles_team_user_keyset", "INDEX", "(team_id, user_id)"},
                {"memberships", "uq_memberships_history", "UNIQUE INDEX", "(user_id, scope_type, scope_id, joined_at)"},
                {"memberships", "idx_memberships_scope", "INDEX", "(scope_type, scope_id, left_at)"},
                {"memberships", "idx_memberships_user", "INDEX", "(user_id, left_at)"},
                {"memberships", "idx_memberships_role_kind", "INDEX", "(scope_type, scope_id, role_kind, left_at)"},
                {"memberships", "idx_memberships_invited_by", "INDEX", "(invited_by)"},
                {"memberships", "idx_membership_fanout_keyset", "INDEX", "(scope_type, scope_id, left_at, user_id)"},
                {"memberships", "idx_membership_keep_fanout", "INDEX", "(scope_type, scope_id, role_kind, left_at, user_id)"},
                {"memberships", "idx_memberships_archive_expiry", "INDEX", "(archive_expires_at, left_at)"}};
        for (String[] spec : specs) {
            boolean exists = tx.execute(t -> ((Number) em.createNativeQuery("SELECT COUNT(*) FROM information_schema.statistics "
                            + "WHERE table_schema = DATABASE() AND table_name = :t AND index_name = :i")
                    .setParameter("t", spec[0]).setParameter("i", spec[1]).getSingleResult()).longValue() > 0);
            if (exists) {
                continue;
            }
            tx.executeWithoutResult(t -> em.createNativeQuery(
                    "CREATE " + spec[2] + " " + spec[1] + " ON " + spec[0] + " " + spec[3]).executeUpdate());
            created.add(new String[]{spec[0], spec[1]});
        }
    }

    /** 記録した索引を 1 本ずつ消す。1 本の失敗で残りを止めず、最後にまとめて失敗として返す。 */
    private void dropIndexes(List<String[]> created) {
        IllegalStateException failure = null;
        for (String[] index : created) {
            try {
                tx.executeWithoutResult(t -> em.createNativeQuery("DROP INDEX " + index[1] + " ON " + index[0])
                        .executeUpdate());
            } catch (RuntimeException e) {
                if (failure == null) {
                    failure = new IllegalStateException("試練で作った索引を消せなかった（試験のスキーマに残っている）");
                }
                failure.addSuppressed(e);
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    private static long randomOffset() {
        return ThreadLocalRandom.current().nextLong(0, 90_000_000L) * 10;
    }

    /** 在籍の無い GUEST（ロール変更で作った GUEST と同じ形）を指定 ID で作る。後始末用に記録する。 */
    private Long newGuest(long id) {
        extraUsers.add(id);
        tx.executeWithoutResult(t -> {
            MembershipTestHelper.insertActiveUser(em, id);
            MembershipTestHelper.insertUserRole(em, id, "GUEST", fixture.teamId, null);
        });
        return id;
    }

    private static boolean isDeadlock(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof org.springframework.dao.CannotAcquireLockException
                    || String.valueOf(t.getMessage()).contains("Deadlock")) {
                return true;
            }
        }
        return false;
    }

    /** 当該チームへリンクした個人時間割のコマを 1 件作る（作った行は tearDown で消す）。 */
    private Long insertLinkedSlot(Long ownerUserId) {
        return tx.execute(t -> {
            em.createNativeQuery("INSERT INTO personal_timetables (user_id, name, effective_from, status, visibility, "
                            + "week_pattern_enabled, created_at, updated_at) VALUES (:u, 'PR-RC 試練', UTC_DATE(), 'ACTIVE', "
                            + "'PRIVATE', 0, UTC_TIMESTAMP(), UTC_TIMESTAMP())")
                    .setParameter("u", ownerUserId).executeUpdate();
            Long timetableId = ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()").getSingleResult()).longValue();
            timetableIds.add(timetableId);
            em.createNativeQuery("INSERT INTO personal_timetable_slots (personal_timetable_id, day_of_week, period_number, "
                            + "week_pattern, subject_name, linked_team_id, auto_sync_changes, created_at, updated_at) "
                            + "VALUES (:p, 'MON', 1, 'EVERY', 'PR-RC 試練', :t, 1, UTC_TIMESTAMP(), UTC_TIMESTAMP())")
                    .setParameter("p", timetableId).setParameter("t", fixture.teamId).executeUpdate();
            return ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()").getSingleResult()).longValue();
        });
    }

    private Long linkedTeamId(Long slotId) {
        return tx.execute(t -> {
            Object v = em.createNativeQuery("SELECT linked_team_id FROM personal_timetable_slots WHERE id = :id")
                    .setParameter("id", slotId).getSingleResult();
            return v == null ? null : ((Number) v).longValue();
        });
    }

    private void setVisibility(String visibility) {
        tx.executeWithoutResult(t -> ScopeContentFixture.setTeamVisibility(em, fixture.teamId, visibility));
    }

    private Long roleId(String name) {
        return roleRepository.findByName(name).orElseThrow().getId();
    }

    private Long user(Actor actor) {
        return fixture.user(actor);
    }

    private long generation() {
        return generationService.currentGeneration("TEAM", fixture.teamId);
    }

    private List<MembershipChangedEvent.ChangeType> changeTypes(Long userId) {
        return events.stream(MembershipChangedEvent.class)
                .filter(ev -> userId.equals(ev.userId()) && "TEAM".equals(ev.scopeType())
                        && fixture.teamId.equals(ev.scopeId()))
                .map(MembershipChangedEvent::changeType).toList();
    }

    private long memberCount() {
        return tx.execute(t -> ((Number) em.createNativeQuery("SELECT member_count FROM teams WHERE id = :t")
                .setParameter("t", fixture.teamId).getSingleResult()).longValue());
    }

    private long liveMemberCount() {
        return tx.execute(t -> ((Number) em.createNativeQuery("SELECT COUNT(*) FROM ("
                        + "SELECT ur.user_id AS user_id FROM user_roles ur WHERE ur.team_id = :t UNION "
                        + "SELECT ms.user_id AS user_id FROM memberships ms WHERE ms.scope_type = 'TEAM' "
                        + "AND ms.scope_id = :t AND ms.left_at IS NULL) cand JOIN users u ON u.id = cand.user_id "
                        + "WHERE u.deleted_at IS NULL AND u.status = 'ACTIVE'")
                .setParameter("t", fixture.teamId).getSingleResult()).longValue());
    }

    /** 対象者の当該チームでの状態（在籍中の role_kind 一覧・user_roles のロール名一覧）。 */
    private Map<String, List<String>> snapshot(Long userId) {
        return tx.execute(t -> Map.of(
                "memberships", stringList(em.createNativeQuery("SELECT role_kind FROM memberships WHERE user_id = :u "
                        + "AND scope_type = 'TEAM' AND scope_id = :t AND left_at IS NULL ORDER BY id")
                        .setParameter("u", userId).setParameter("t", fixture.teamId).getResultList()),
                "userRoles", stringList(em.createNativeQuery("SELECT r.name FROM user_roles ur JOIN roles r "
                        + "ON r.id = ur.role_id WHERE ur.user_id = :u AND ur.team_id = :t ORDER BY ur.id")
                        .setParameter("u", userId).setParameter("t", fixture.teamId).getResultList())));
    }

    /** 終わった在籍行（role_kind:leave_reason）。 */
    private List<String> endedRows(Long userId) {
        return tx.execute(t -> stringList(em.createNativeQuery("SELECT CONCAT(role_kind, ':', leave_reason) "
                        + "FROM memberships WHERE user_id = :u AND scope_type = 'TEAM' AND scope_id = :t "
                        + "AND left_at IS NOT NULL ORDER BY id")
                .setParameter("u", userId).setParameter("t", fixture.teamId).getResultList()));
    }

    private static List<String> stringList(List<?> rows) {
        return rows.stream().map(String::valueOf).toList();
    }

    private static BusinessException business(Runnable call) {
        try {
            call.run();
        } catch (BusinessException e) {
            return e;
        }
        return fail("BusinessException が投げられなかった");
    }
}
