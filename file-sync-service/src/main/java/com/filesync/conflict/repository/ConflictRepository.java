package com.filesync.conflict.repository;

import com.filesync.conflict.entity.Conflict;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface ConflictRepository extends JpaRepository<Conflict, Long> {
    @Query("SELECT c FROM Conflict c WHERE c.file.user.id = :userId AND c.status = :status")
    List<Conflict> findByUserIdAndStatus(@org.springframework.data.repository.query.Param("userId") Long userId, @org.springframework.data.repository.query.Param("status") String status);
}
