package com.mannschaft.app.property.repository;

import com.mannschaft.app.property.WorkPackageStatus;
import com.mannschaft.app.property.WorkPackageVisibility;
import com.mannschaft.app.property.WorkType;
import com.mannschaft.app.property.entity.PropertyWorkPackageEntity;
import jakarta.persistence.criteria.Predicate;
import org.springframework.data.jpa.domain.Specification;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/** 物件履歴パッケージの検索条件。 */
public final class PropertyWorkPackageSpecs {

    private PropertyWorkPackageSpecs() {
    }

    /**
     * 閲覧者に見える一覧の条件。
     *
     * <p>公開範囲も絞り込みもすべて DB の条件にする。取得後に間引くと件数とページの区切りが
     * 不可視のものを数えてしまうため。絞り込みは null なら掛けない。</p>
     *
     * @param visibilities 閲覧者に見える公開範囲（空なら何も一致しない）
     */
    public static Specification<PropertyWorkPackageEntity> visibleList(String scopeType, Long scopeId,
            Collection<WorkPackageVisibility> visibilities, WorkPackageStatus status, WorkType workType,
            Long vendorId, LocalDate from, LocalDate to) {
        return (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            predicates.add(cb.equal(root.get("scopeType"), scopeType));
            predicates.add(cb.equal(root.get("scopeId"), scopeId));
            predicates.add(cb.isNull(root.get("deletedAt")));
            predicates.add(root.get("visibility").in(visibilities));
            if (status != null) {
                predicates.add(cb.equal(root.get("status"), status));
            }
            if (workType != null) {
                predicates.add(cb.equal(root.get("workType"), workType));
            }
            if (vendorId != null) {
                predicates.add(cb.equal(root.get("vendorId"), vendorId));
            }
            if (from != null) {
                predicates.add(cb.greaterThanOrEqualTo(root.get("actualEndDate"), from));
            }
            if (to != null) {
                predicates.add(cb.lessThanOrEqualTo(root.get("actualEndDate"), to));
            }
            return cb.and(predicates.toArray(Predicate[]::new));
        };
    }
}
