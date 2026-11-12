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

    // 특정 폴더의 모든 파일 조회
    List<FileMeta> findBySyncFolderId(Long syncFolderId);

    // 특정 사용자와 폴더의 파일 조회
    List<FileMeta> findByUserIdAndSyncFolderId(Long userId, Long syncFolderId);

    // 파일명으로 검색
    @Query("SELECT f FROM FileMeta f WHERE f.user.id = :userId AND f.s3Key LIKE %:keyword%")
    List<FileMeta> findByUserIdAndS3KeyContaining(@Param("userId") Long userId, @Param("keyword") String keyword);

    // 사용자 id, 폴더 id, 상대경로로 메타데이터 조회
    Optional<FileMeta> findByUserIdAndSyncFolderIdAndS3Key(Long userId, Long syncFolderId, String S3Key);

    // 폴더 아이디로 그 폴더의 모든 파일 삭제
    void deleteAllBySyncFolderId(Long syncFolderId);

    // 변경 목록: 폴더에서 changeSeq가 since보다 큰 파일들 (삭제 표시 포함, 일련번호 순)
    List<FileMeta> findBySyncFolderIdAndChangeSeqGreaterThanOrderByChangeSeqAsc(Long syncFolderId, long changeSeq);

    // 폴더 + 상대 경로(파일명 포함)로 파일 식별
    Optional<FileMeta> findBySyncFolderIdAndRelativePath(Long syncFolderId, String relativePath);
}
