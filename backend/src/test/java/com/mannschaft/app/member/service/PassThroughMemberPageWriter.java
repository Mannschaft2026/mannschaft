package com.mannschaft.app.member.service;

import com.mannschaft.app.member.entity.TeamPageEntity;
import jakarta.persistence.EntityManager;

import java.util.function.Function;

import static org.mockito.Mockito.mock;

/** 単体テスト用。実物の {@link MemberPageWriter} に、テストのページを返すロック取得を差し込む。 */
public final class PassThroughMemberPageWriter {

    private PassThroughMemberPageWriter() {
    }

    public static MemberPageWriter of(Function<Long, TeamPageEntity> pages) {
        // スタブではなく既定応答にする（使わないテストで strictness に触れず、overload にも依存しない）。
        EntityManager entityManager = mock(EntityManager.class, invocation ->
                "find".equals(invocation.getMethod().getName())
                        ? pages.apply(invocation.getArgument(1)) : null);
        return new MemberPageWriter(entityManager);
    }
}
