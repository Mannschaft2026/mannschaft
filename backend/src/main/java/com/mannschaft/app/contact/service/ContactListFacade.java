package com.mannschaft.app.contact.service;

import com.mannschaft.app.contact.dto.ContactResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 連絡先一覧の唯一の入口（CMP-261231-2005）。
 *
 * <p>{@link ContactService#listContacts} の結果から、連絡先の関係が無い相手の行を丸ごと除いて返す
 * （カスタム表示名があっても除く。相手を引けない行も除く）。判定は他ドメインを読むためトランザクションの外で行う。
 * 本クラスに {@code @Transactional} を付けてはならない。</p>
 */
@Service
@RequiredArgsConstructor
public class ContactListFacade {

    private final ContactService contactService;
    private final ContactRelationQueryService contactRelationQueryService;

    /**
     * 連絡先一覧を取得する（引数は {@link ContactService#listContacts} と同じ）。
     */
    public List<ContactResponse> listContacts(Long userId, Long folderId, String q) {
        List<ContactResponse> contacts = contactService.listContacts(userId, folderId, q).stream()
                .filter(contact -> contact.getUser() != null)
                .toList();
        Set<Long> related = contactRelationQueryService.findRelatedUserIds(userId,
                contacts.stream().map(contact -> contact.getUser().getId()).filter(Objects::nonNull).toList());
        return contacts.stream()
                .filter(contact -> related.contains(contact.getUser().getId()))
                .toList();
    }
}
