package dev.shivam.benchmark.repository;

import dev.shivam.benchmark.model.ResourceNodeEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface NaiveJpaNodeRepository extends JpaRepository<ResourceNodeEntity, Long> {

    List<ResourceNodeEntity> findByTenantIdAndParentIsNullOrderByIdAsc(String tenantId);

    void deleteByTenantId(String tenantId);
}
