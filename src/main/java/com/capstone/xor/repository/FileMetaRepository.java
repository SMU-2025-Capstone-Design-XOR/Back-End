package com.capstone.xor.repository;

import com.capstone.xor.entity.FileMeta;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface FileMetaRepository extends JpaRepository<FileMeta, Long> {

    // 폴더의 파일 목록: 삭제되지 않은 파일만, 경로순
    List<FileMeta> findBySyncFolderIdAndDeletedFalseOrderByRelativePathAsc(Long syncFolderId);

    // 경로(파일명 포함)에 키워드가 들어간 파일 검색. 삭제된 파일은 제외한다
    @Query("SELECT f FROM FileMeta f WHERE f.user.id = :userId AND f.deleted = false "
            + "AND f.relativePath LIKE CONCAT('%', :keyword, '%') ORDER BY f.relativePath")
    List<FileMeta> searchByRelativePath(@Param("userId") Long userId, @Param("keyword") String keyword);

    // 폴더 아이디로 그 폴더의 모든 파일 삭제
    void deleteAllBySyncFolderId(Long syncFolderId);

    // 변경 목록: 폴더에서 changeSeq가 since보다 큰 파일들 (삭제 표시 포함, 일련번호 순)
    List<FileMeta> findBySyncFolderIdAndChangeSeqGreaterThanOrderByChangeSeqAsc(Long syncFolderId, long changeSeq);

    // 폴더 + 상대 경로(파일명 포함)로 파일 식별
    Optional<FileMeta> findBySyncFolderIdAndRelativePath(Long syncFolderId, String relativePath);

    // 자동 영구 삭제 대상. 폴더를 먼저 잠그고 파일을 읽어야 하므로 식별자만 가져온다
    interface PurgeTarget {
        Long getUserId();
        Long getFolderId();
        Long getFileId();
    }

    // 보관 기한이 지난 삭제 파일 (기한이 이른 순)
    @Query("SELECT f.user.id AS userId, f.syncFolder.id AS folderId, f.id AS fileId FROM FileMeta f "
            + "WHERE f.deleted = true AND f.purgedAt IS NULL AND f.purgeDueAt <= :now ORDER BY f.purgeDueAt")
    List<PurgeTarget> findPurgeTargets(@Param("now") LocalDateTime now);

    // 기한 없이 삭제된 파일(이 기능이 생기기 전이나 자동 영구 삭제를 끈 동안 지운 파일)에 기한을 준다
    @Transactional
    @Modifying
    @Query("UPDATE FileMeta f SET f.purgeDueAt = :dueAt "
            + "WHERE f.deleted = true AND f.purgedAt IS NULL AND f.purgeDueAt IS NULL")
    int assignMissingPurgeDueAt(@Param("dueAt") LocalDateTime dueAt);
}
