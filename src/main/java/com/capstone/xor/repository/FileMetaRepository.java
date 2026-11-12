package com.capstone.xor.repository;

import com.capstone.xor.entity.FileMeta;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface FileMetaRepository extends JpaRepository<FileMeta, Long> {

    // 특정 폴더의 모든 파일 조회 (삭제 표시된 파일 포함)
    List<FileMeta> findBySyncFolderId(Long syncFolderId);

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
}
