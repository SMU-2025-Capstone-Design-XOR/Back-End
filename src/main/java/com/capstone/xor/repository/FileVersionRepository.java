package com.capstone.xor.repository;

import com.capstone.xor.entity.FileVersion;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface FileVersionRepository extends JpaRepository<FileVersion, Long> {

    // 특정 파일의 모든 버전 (버전 번호 오름차순)
    List<FileVersion> findByFileMeta_IdOrderByVersionNumberAsc(Long fileMetaId);

    // 특정 파일의 버전 1개 (메모 수정용)
    Optional<FileVersion> findByFileMeta_IdAndVersionNumber(Long fileMetaId, int versionNumber);

    // 대상 버전 이하의 버전들 (복원용)
    List<FileVersion> findByFileMeta_IdAndVersionNumberLessThanEqualOrderByVersionNumberAsc(Long fileMetaId, int versionNumber);

    // 파일의 버전 기록을 모두 지운다 (영구 삭제용)
    @Modifying
    @Query("DELETE FROM FileVersion v WHERE v.fileMeta.id = :fileMetaId")
    void deleteAllByFileMetaId(@Param("fileMetaId") Long fileMetaId);
}
