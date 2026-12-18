package com.mannschaft.app.common.portreadonly.repository;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;

import java.util.Set;

/** CMP-261008-1704 試練: 読み取り専用ポート番人（AC-41）の自己検査用 fixture。 */
public interface PortFixtureRepository {
    Set<Long> findIds();

    void save(Object entity);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Set<Long> findLocked();
}
