package com.mannschaft.app.template.repository;

import com.mannschaft.app.template.entity.ModuleLevelAvailabilityEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * モジュール×レベル別利用可否リポジトリ。
 */
public interface ModuleLevelAvailabilityRepository extends JpaRepository<ModuleLevelAvailabilityEntity, Long> {

    List<ModuleLevelAvailabilityEntity> findByModuleId(Long moduleId);

    Optional<ModuleLevelAvailabilityEntity> findByModuleIdAndLevel(Long moduleId, ModuleLevelAvailabilityEntity.Level level);

    /**
     * 複数モジュールの、あるレベルの利用可否を 1 本の SQL で読む（陣 A4-7 T1。テンプレート適用の候補確定で N+1 を避ける）。
     * 登録の無いモジュールは結果に含まれない（呼び出し側で従来どおり「利用可」とみなす）。
     */
    List<ModuleLevelAvailabilityEntity> findByModuleIdInAndLevel(
            Collection<Long> moduleIds, ModuleLevelAvailabilityEntity.Level level);
}
