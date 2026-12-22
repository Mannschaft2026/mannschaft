package com.mannschaft.app.common;

import com.mannschaft.app.common.visibility.VisibilityErrorCode;
import com.mannschaft.app.membership.domain.MembershipBasisErrorCode;
import com.mannschaft.app.organization.OrgErrorCode;
import com.mannschaft.app.team.TeamErrorCode;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.hibernate.query.NativeQuery;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Set;

/**
 * 入口の関所の判定（CMP-261124-0159・F01.2 03「入口の関所」・F00 §20.6）。
 *
 * <p>不変条件「非公開チーム（{@code teams.visibility = MEMBERS_AND_ABOVE}）には在籍中のサポーターと GUEST が 0 件、
 * 有効な SUPPORTER 招待も 0 件」を、在籍・ロール・招待を作る最下層（関所）と各入口で守るための部品。
 * 判定は呼び出し元のトランザクションの中で、チーム行を {@code FOR SHARE} で読んでから行う。非公開化
 * （チーム行の排他ロック）と直列化され、「非公開化の直後に古い判定で在籍が作られる」競合を起こさない。</p>
 *
 * <h2>ロック順の規則（F01.2 03「並行・二重実行」）</h2>
 * <p>各トランザクションで、非公開化のトランザクションも取る行（memberships・user_roles・invite_tokens・
 * supporter_applications ほか）より<b>前に</b>本部品を呼ぶ。非公開化が取らない行（users・invite_token_claims）の
 * 後でよい。招待承諾は grant TX（claim のロックの後・在籍付与の前）で呼び、claim TX では呼ばない。</p>
 *
 * <p>拒否は 403 {@code TEAM_073}（PR-01 で登録済み。新しいコードを作らない）。判定順は「既存の認可 → 公開範囲」で、
 * 本部品は認可を通った後にだけ呼ぶ（権限の無い者には従来の拒否を返す）。</p>
 *
 * <p>チームの公開範囲は team ドメインが持つが、判定材料（主キーと {@code visibility} の 1 列）の読み取りは
 * 共通の可視性基盤と同じく common に置く（{@code MembersOnlyTeamQueryService} と同じ理由。各入口のドメインから
 * team の Repository を直接参照させない）。書き込みはしない。</p>
 *
 * <p>サポーターの自己登録（CMP-261010-1127）は、0159 の判定に公開範囲・受け入れ・削除・アーカイブの判定を足した
 * {@link #lockUsersThenAssertSelfRegistrationAllowed} を通る（チームと組織の両方。スコープ行の共有ロックは 1 本のまま）。</p>
 */
@Component
public class MembersOnlyTeamEntryGuard {

    /** 非公開チームでは付与させないロール（在籍のサポーター・ゲスト）。 */
    private static final Set<String> SUPPORTER_OR_GUEST_ROLE_NAMES = Set.of("SUPPORTER", "GUEST");

    private static final String MEMBERS_ONLY = "MEMBERS_AND_ABOVE";

    private static final String PUBLIC = "PUBLIC";

    @PersistenceContext
    private EntityManager entityManager;

    /**
     * チーム行を {@code FOR SHARE} で読み、非公開チームなら true。チームが無ければ false（不在の判定は各経路の既存処理に任せる）。
     *
     * <p>呼び出し元のトランザクションが必須（{@code MANDATORY}）。ロックはそのトランザクションの終わりまで保持される。
     * 判定の前に永続化コンテキストの他の保留中の書き込みを flush しない（{@code teams} だけを同期対象にする）ので、
     * ロック順の規則を崩さない。</p>
     *
     * @param teamId チーム ID
     * @return 非公開チームなら true
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean lockAndCheckMembersOnly(Long teamId) {
        if (teamId == null) {
            return false;
        }
        List<?> rows = entityManager.createNativeQuery("SELECT visibility FROM teams WHERE id = :id FOR SHARE")
                .setParameter("id", teamId)
                .unwrap(NativeQuery.class)
                .addSynchronizedQuerySpace("teams")
                .getResultList();
        return !rows.isEmpty() && isMembersOnlyVisibility(String.valueOf(rows.get(0)));
    }

    /**
     * チーム行を {@code FOR SHARE} で読み、非公開チームなら 403 {@code TEAM_073} を投げる。
     *
     * @param teamId チーム ID
     * @throws BusinessException 非公開チームのとき（TEAM_073）
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void assertSupporterEntryAllowed(Long teamId) {
        if (lockAndCheckMembersOnly(teamId)) {
            throw rejection();
        }
    }

    /**
     * 対象ユーザーの users 行を ID 昇順で {@code FOR UPDATE} ロックしてから、チーム行を {@code FOR SHARE} で読み、
     * 非公開チームなら 403 {@code TEAM_073} を投げる（ロック順 users → teams）。
     *
     * <p>{@code MembershipGrantService#grantRole} は users 行を先にロックしてからチーム行を読む。承認側が
     * チーム行の共有ロックを持ったまま users 行を待つと、アーカイブ（teams 排他）を挟んで循環するため、承認側も
     * 同じ順にそろえる。退会済み（論理削除）の行も含めて同じ SQL でロックする（不在の判定は各経路の既存処理に任せる）。&lt;/p&gt;
     *
     * @param teamId  チーム ID
     * @param userIds 入会させる対象ユーザー ID（null・重複は無視。空ならユーザー行はロックしない）
     * @throws BusinessException 非公開チームのとき（TEAM_073）
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockUsersThenAssertSupporterEntryAllowed(Long teamId, Long... userIds) {
        lockUsersInIdOrder(userIds);
        assertSupporterEntryAllowed(teamId);
    }

    /**
     * 対象ユーザーの users 行を ID 昇順で {@code FOR UPDATE} ロックするだけ（判定はしない）。
     *
     * <p>サポーター申請の却下（{@code SupporterService#reject}）が申請行より先に申請者の users 行を取り、自己登録
     * （users → スコープ行 → 申請・在籍）とロック順 users → 申請 をそろえて直列化するために使う（CMP-261010-1127 第3回検分）。
     * 退会済み（論理削除）の行も含めて {@link #lockUsersThenAssertSupporterEntryAllowed} と同じ SQL でロックする。</p>
     *
     * @param userIds 対象ユーザー ID（null・重複は無視。空なら何もしない）
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockUsersInIdOrder(Long... userIds) {
        List<Long> sorted = userIds == null ? List.of()
                : java.util.Arrays.stream(userIds).filter(java.util.Objects::nonNull).distinct().sorted().toList();
        if (!sorted.isEmpty()) {
            entityManager.createNativeQuery("SELECT id FROM users WHERE id IN (:ids) ORDER BY id FOR UPDATE")
                    .setParameter("ids", sorted)
                    .unwrap(NativeQuery.class)
                    .addSynchronizedQuerySpace("users")
                    .getResultList();
        }
    }

    /**
     * サポーターの自己登録（{@code SupporterService#follow}）の関所（CMP-261010-1127・C1''）。0159 の
     * {@link #lockUsersThenAssertSupporterEntryAllowed} を自己登録向けに置き換え、チームと組織の両方に当てる。
     *
     * <p>申請者の {@code users} 行を {@code FOR UPDATE} で取り、続けて対象スコープの行（{@code teams}／{@code organizations}）を
     * {@code deleted_at IS NULL} 条件の {@code FOR SHARE} で読み、<b>ロックして読んだ値だけ</b>で判定する（先に読み込んだ
     * Entity やキャッシュでは判定しない）。設定の変更（チーム・組織の {@code PATCH}）・論理削除・アーカイブはスコープ行を
     * {@code FOR UPDATE} で取るため、変更のコミットより後に共有ロックを取った登録は変更後の値で拒否され、登録が先に共有ロックを
     * 取っていれば変更は登録のコミットを待つ（登録は変更より前の事象として成り立つ）。</p>
     *
     * <p>判定（この順）:</p>
     * <ol>
     *   <li>行が無い（論理削除済み・不存在）: 404（チーム {@code TEAM_001}・組織 {@code ORG_001}。Controller の slug 解決と同じ）。
     *       {@link #lockAndCheckMembersOnly} の「行が無ければ通す」は流用しない。</li>
     *   <li>アーカイブ済み: 403 {@code VISIBILITY_001}（非所属者にアーカイブ済みは見せない閲覧規則と同じ）。</li>
     *   <li>チームのメンバー限定（{@code MEMBERS_AND_ABOVE}）: 403 {@code TEAM_073}（0159 の既存の拒否）。</li>
     *   <li>{@code PUBLIC} 以外: 403 {@code VISIBILITY_001}（限定公開への自己登録は CMP-261010-1128 の範囲。先取りしない）。</li>
     *   <li>受け入れ OFF（{@code supporter_enabled = 0}）: 403 {@code MEMBERSHIP_SUPPORTER_DISABLED}。</li>
     * </ol>
     *
     * <p>ロック順は 申請者の {@code users} → スコープ行 → 申請・在籍の書き込み（組織でも users を先に取る。
     * {@code MembershipGrantService#grantRole} と同じ順）。設定側はスコープ行だけを取り users を取らないため循環しない。
     * 申請・在籍の最初の書き込みより前に呼ぶこと。承認・一括承認・招待の承諾には当てない（既存の PENDING・招待は OFF・
     * 限定公開でも処理できる。それらは従来どおり {@link #lockUsersThenAssertSupporterEntryAllowed} だけを通す）。</p>
     *
     * @param scopeType {@code TEAM} または {@code ORGANIZATION}
     * @param scopeId   チーム ID または組織 ID
     * @param userId    申請者のユーザー ID
     * @throws BusinessException 拒否するとき（判定の順は上記）
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockUsersThenAssertSelfRegistrationAllowed(String scopeType, Long scopeId, Long userId) {
        boolean team = "TEAM".equals(scopeType);
        if (!team && !"ORGANIZATION".equals(scopeType)) {
            throw new IllegalArgumentException("未知のスコープ種別: " + scopeType);
        }
        entityManager.createNativeQuery("SELECT id FROM users WHERE id = :id FOR UPDATE")
                .setParameter("id", userId)
                .unwrap(NativeQuery.class)
                .addSynchronizedQuerySpace("users")
                .getResultList();

        String table = team ? "teams" : "organizations";
        List<?> rows = entityManager.createNativeQuery("SELECT visibility, supporter_enabled, archived_at FROM " + table
                        + " WHERE id = :id AND deleted_at IS NULL FOR SHARE")
                .setParameter("id", scopeId)
                .unwrap(NativeQuery.class)
                .addSynchronizedQuerySpace(table)
                .getResultList();
        if (rows.isEmpty()) {
            throw new BusinessException(team ? TeamErrorCode.TEAM_001 : OrgErrorCode.ORG_001);
        }
        Object[] row = (Object[]) rows.get(0);
        String visibility = row[0] == null ? null : String.valueOf(row[0]);
        if (row[2] != null) {
            throw new BusinessException(VisibilityErrorCode.VISIBILITY_001);
        }
        if (team && isMembersOnlyVisibility(visibility)) {
            throw rejection();
        }
        if (!PUBLIC.equals(visibility)) {
            throw new BusinessException(VisibilityErrorCode.VISIBILITY_001);
        }
        if (!isTrue(row[1])) {
            throw new BusinessException(MembershipBasisErrorCode.MEMBERSHIP_SUPPORTER_DISABLED);
        }
    }

    private static boolean isTrue(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.intValue() != 0;
        }
        return value != null && "true".equalsIgnoreCase(String.valueOf(value));
    }

    /**
     * チームの公開範囲の値がメンバー限定（{@code MEMBERS_AND_ABOVE}）か。ロックして読んだ値の判定に使う
     * （{@link #lockAndCheckMembersOnly} と自己登録の関所 {@link #lockUsersThenAssertSelfRegistrationAllowed} が共用する）。
     *
     * @param visibility {@code teams.visibility} の値
     * @return メンバー限定なら true
     */
    public static boolean isMembersOnlyVisibility(String visibility) {
        return MEMBERS_ONLY.equals(visibility);
    }

    /** 非公開チームへのサポーター・ゲストの追加の拒否（403 {@code TEAM_073}）。 */
    public static BusinessException rejection() {
        return new BusinessException(TeamErrorCode.TEAM_073);
    }

    /** 非公開チームでは付与させないロール（SUPPORTER / GUEST）か。 */
    public static boolean isSupporterOrGuestRole(String roleName) {
        return roleName != null && SUPPORTER_OR_GUEST_ROLE_NAMES.contains(roleName);
    }
}
