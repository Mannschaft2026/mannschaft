package com.mannschaft.app.contact.service;

import com.mannschaft.app.contact.dto.ContactableMemberResponse;
import com.mannschaft.app.contact.dto.HandleSearchResponse;
import com.mannschaft.app.dashboard.service.ContactFolderRegistrationQueryService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Set;

/**
 * 連絡先を追加する相手を探す画面（@ハンドル検索・チーム/組織のメンバー一覧）の入口（CMP-261231-2005）。
 *
 * <p>{@code isContact} は「承認済みの関係がある」かつ「自分側の連絡先の行がある」。自分側だけ削除した相手は
 * {@code false} になり、画面の追加ボタン（再申請）で戻せる。承認済みの有無は各サービスが返し、本クラスが
 * 自分側の行の有無を重ねる。行は他ドメインにあるため、サービスのトランザクションの外でまとめて引く。
 * 本クラスに {@code @Transactional} を付けてはならない。</p>
 */
@Service
@RequiredArgsConstructor
public class ContactDiscoveryFacade {

    private final ContactHandleService contactHandleService;
    private final ContactableMemberService contactableMemberService;
    private final ContactFolderRegistrationQueryService contactFolderRegistrationQueryService;

    /** @ハンドル検索（引数は {@link ContactHandleService#searchByHandle} と同じ）。 */
    public HandleSearchResponse searchByHandle(Long currentUserId, String handle) {
        HandleSearchResponse found = contactHandleService.searchByHandle(currentUserId, handle);
        if (!Boolean.TRUE.equals(found.getIsContact())) {
            return found;
        }
        boolean registered = contactFolderRegistrationQueryService
                .findRegisteredContactIds(currentUserId, List.of(found.getUserId()))
                .contains(found.getUserId());
        return found.toBuilder().isContact(registered).build();
    }

    /** チームの連絡先申請可能メンバー一覧（引数は {@link ContactableMemberService} と同じ）。 */
    public List<ContactableMemberResponse> getTeamContactableMembers(
            Long currentUserId, Long teamId, String q, int page, int size) {
        return applyRegistration(currentUserId,
                contactableMemberService.getTeamContactableMembers(currentUserId, teamId, q, page, size));
    }

    /** 組織の連絡先申請可能メンバー一覧（引数は {@link ContactableMemberService} と同じ）。 */
    public List<ContactableMemberResponse> getOrgContactableMembers(
            Long currentUserId, Long orgId, String q, int page, int size) {
        return applyRegistration(currentUserId,
                contactableMemberService.getOrgContactableMembers(currentUserId, orgId, q, page, size));
    }

    private List<ContactableMemberResponse> applyRegistration(
            Long currentUserId, List<ContactableMemberResponse> members) {
        Set<Long> registered = contactFolderRegistrationQueryService.findRegisteredContactIds(currentUserId,
                members.stream()
                        .filter(member -> Boolean.TRUE.equals(member.getIsContact()))
                        .map(ContactableMemberResponse::getUserId)
                        .toList());
        return members.stream()
                .map(member -> Boolean.TRUE.equals(member.getIsContact()) && !registered.contains(member.getUserId())
                        ? member.toBuilder().isContact(false).build()
                        : member)
                .toList();
    }
}
