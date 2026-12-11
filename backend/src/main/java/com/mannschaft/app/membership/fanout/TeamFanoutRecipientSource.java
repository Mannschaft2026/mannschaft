package com.mannschaft.app.membership.fanout;

import com.mannschaft.app.common.MembersOnlyTeamQuery;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.repository.MembershipRepository;
import com.mannschaft.app.notification.fanout.FanoutPageRequest;
import com.mannschaft.app.notification.fanout.FanoutRecipient;
import com.mannschaft.app.notification.fanout.FanoutRecipientSource;
import com.mannschaft.app.notification.fanout.FanoutRecipientRowMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * TEAM スコープの受信者ソース（fan-out 抜本改修 Wave-1）。チームの現役メンバー（{@code left_at IS NULL}）を
 * {@link MembershipRepository#findActiveUserIdsByScopeKeyset} でキーセット供給する。
 *
 * <h2>配置ドメイン（越境 Repository 依存の解消・D-5 番人）</h2>
 * <p>受信者解決は memberships Repository を引くため、本実装は<b>membership ドメイン</b>
 * （{@code com.mannschaft.app.membership.fanout}）に置く。notification ドメインに置くと
 * {@code MembershipRepository}（membership ドメイン）への越境 Repository 依存となり
 * {@code CrossDomainRepositoryDependencyArchTest}（D-5）が fail する。戦略シームの共有契約
 * {@link FanoutRecipientSource} は notification/fanout に残し、membership 側が実装する（依存性逆転）。
 * {@code FanoutRecipientSourceRegistry} は {@code List<FanoutRecipientSource>} 注入のため、
 * 実装がどのドメインにあっても Spring が自動登録し結線は維持される（村実装 {@code VillageFanoutRecipientSource} と同型）。</p>
 *
 * <h2>scope_ref による TEAM ID の復元</h2>
 * <p>ジョブ表の多型スコープ参照 {@code scope_ref}（VARCHAR）には対象チームの ID を文字列で格納する。
 * 本実装はこれを long へ復元し、被覆索引 {@code idx_membership_fanout_keyset}（V174 migration）を用いた
 * キーセットページングで受信者 user_id を 1 チャンクずつ返す。現役判定（{@code left_at IS NULL}）は
 * リポジトリのクエリに閉じ込め、退会者を漏れなく除外する。</p>
 *
 * <h2>非公開チームの宛先（CMP-261124-0159 PR-N・F00 §20.5.4・AC-0159-38）</h2>
 * <p>チームの公開範囲が非公開（{@code MEMBERS_AND_ABOVE}）なら、宛先を MEMBER 以上（{@code role_kind='MEMBER'}。
 * ADMIN / DEPUTY_ADMIN も在籍は MEMBER 種別）に絞ったキーセット問い合わせ
 * {@link MembershipRepository#findMemberAndAboveTeamUserIdsByKeysetExcluding} を使う（不変条件「非公開チームに
 * サポーターが在籍しない」に頼らない）。公開範囲はページごとに共通基盤の {@link MembersOnlyTeamQuery} で 1 本引く
 * （受信者数に比例しない。非公開化がジョブの途中で起きても、以降のページから絞り込みが効く）。公開側のチームは従来どおり
 * 在籍者全員（挙動不変）。カーソルは同じ user_id 昇順のため、どちらの問い合わせでも取りこぼし・重複は起きない。</p>
 */
@Component
@RequiredArgsConstructor
public class TeamFanoutRecipientSource implements FanoutRecipientSource {

    /** レジストリ解決キー。{@link ScopeType#TEAM} に対応する戦略キー。 */
    public static final String SCOPE_TYPE = "TEAM";

    /** 除外枠を使わないときの番人値（user_id は常に正）。 */
    private static final long NO_EXCLUDED_USER = 0L;

    private final MembershipRepository membershipRepository;
    private final MembersOnlyTeamQuery membersOnlyTeamQuery;

    @Override
    public String scopeType() {
        return SCOPE_TYPE;
    }

    @Override
    public List<FanoutRecipient> nextPage(FanoutPageRequest request) {
        if (!request.isSingleShard()) {
            // TEAM はシャード分割に非対応（enqueue が shard_count=1 でしか発行しない）。
            // 万一到達したら握り潰さず露見させる。
            throw new UnsupportedOperationException(
                    SCOPE_TYPE + " はシャード分割に非対応（shard_count>1 で呼ばれた）");
        }
        // scope_ref にはチーム ID を文字列で格納しているため long へ復元する（多型スコープ参照）。
        long scopeId = Long.parseLong(request.scopeRef());
        // 現役判定（left_at IS NULL）と scope_id 等値絞り込みはリポジトリのクエリに閉じ込め、
        // 被覆索引 idx_membership_fanout_keyset で 1 チャンクぶんの [user_id, locale] を昇順に返す。
        // includeSupporters は TEAM では母集団に影響しない（従来の 3 引数版と同じ挙動）。
        if (membersOnlyTeamQuery.findMembersOnlyTeamIds(List.of(scopeId)).contains(scopeId)) {
            // 非公開チーム: MEMBER 以上だけ（サポーターを宛先に入れない。除外枠は使わないので番人値 0）
            return FanoutRecipientRowMapper.toRecipients(membershipRepository.findMemberAndAboveTeamUserIdsByKeysetExcluding(
                    scopeId, NO_EXCLUDED_USER, NO_EXCLUDED_USER, request.cursorSubjectId(),
                    PageRequest.of(0, request.limit())));
        }
        return FanoutRecipientRowMapper.toRecipients(membershipRepository.findActiveUserIdsByScopeKeyset(
                ScopeType.TEAM, scopeId, request.cursorSubjectId(), PageRequest.of(0, request.limit())));
    }
}
