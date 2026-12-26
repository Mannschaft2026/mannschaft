package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.bulletin.dto.ThreadResponse;
import com.mannschaft.app.common.i18n.SharedAuthorWithdrawalLookup;
import com.mannschaft.app.common.i18n.WithdrawnAuthorLabel;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** 認可済みスレッド応答の作者をページ単位で匿名化する。 */
@Service
@RequiredArgsConstructor
public class BulletinThreadAuthorMasker {
    private final SharedAuthorWithdrawalLookup lookup;
    private final WithdrawnAuthorLabel label;

    public ThreadResponse mask(ThreadResponse thread) {
        return mask(List.of(thread)).get(0);
    }

    public List<ThreadResponse> mask(List<ThreadResponse> threads) {
        Set<Long> ids = threads.stream().map(ThreadResponse::getAuthor).filter(Objects::nonNull)
                .map(ThreadResponse.AuthorDto::id).filter(Objects::nonNull).collect(Collectors.toSet());
        if (ids.isEmpty()) return threads;
        Set<Long> withdrawn = lookup.findWithdrawn(ids);
        return threads.stream().map(thread -> {
            ThreadResponse.AuthorDto author = thread.getAuthor();
            if (author == null || author.id() == null || !withdrawn.contains(author.id())) return thread;
            return thread.toBuilder().author(new ThreadResponse.AuthorDto(null, label.get(), null)).build();
        }).toList();
    }
}
