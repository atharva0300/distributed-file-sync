package com.filesync.conflict.service;

import com.filesync.conflict.dto.ConflictResponse;
import com.filesync.conflict.repository.ConflictRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.stream.Collectors;

/**
 * Lists the conflicts recorded by the sync worker. A conflict is created when an upload's base
 * version no longer matches the file's current version (optimistic concurrency control).
 */
@Service
@RequiredArgsConstructor
public class ConflictService {

    private final ConflictRepository conflictRepository;

    @Transactional(readOnly = true)
    public List<ConflictResponse> getConflicts(Long userId) {
        return conflictRepository.findByUserIdAndStatus(userId, "OPEN").stream()
                .map(ConflictResponse::from)
                .collect(Collectors.toList());
    }
}
