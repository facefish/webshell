package org.webshell.repo;

import org.springframework.data.jpa.repository.JpaRepository;
import org.webshell.domain.BatchTaskResultEntity;

import java.util.List;

public interface BatchTaskResultRepo extends JpaRepository<BatchTaskResultEntity, Long> {
    List<BatchTaskResultEntity> findByTaskIdOrderByIdAsc(Long taskId);
    List<BatchTaskResultEntity> findByTaskIdAndHostIdIn(Long taskId, List<Long> hostIds);
}
