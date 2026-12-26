package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.bulletin.dto.ThreadResponse;
import com.mannschaft.app.common.i18n.SharedAuthorWithdrawalLookup;
import com.mannschaft.app.common.i18n.WithdrawnAuthorLabel;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** 認可と帰属の確認後、書込取引より前に応答作者を解決する。 */
@Service
@RequiredArgsConstructor
public class BulletinThreadWriteAuthor {
    private final SharedAuthorWithdrawalLookup lookup;
    private final WithdrawnAuthorLabel label;

    public Map<Long, String> prepare(Supplier<Long> authorizedAuthor) {
        Long id = authorizedAuthor.get();
        if (id == null) return Map.of();
        return lookup.findWithdrawn(Set.of(id)).contains(id) ? Map.of(id, label.get()) : Map.of();
    }

    public ThreadResponse mask(ThreadResponse response, Map<Long, String> withdrawn) {
        ThreadResponse.AuthorDto author = response.getAuthor();
        if (author == null || author.id() == null || !withdrawn.containsKey(author.id())) return response;
        return response.toBuilder().author(new ThreadResponse.AuthorDto(null, withdrawn.get(author.id()), null)).build();
    }
}
