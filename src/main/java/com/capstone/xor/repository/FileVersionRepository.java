package com.capstone.xor.repository;

import com.capstone.xor.entity.FileVersion;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface FileVersionRepository extends JpaRepository<FileVersion, Long> {

    // 특정 파일의 모든 버전 (버전 번호 오름차순)
    List<FileVersion> findByFileMeta_IdOrderByVersionNumberAsc(Long fileMetaId);

    // 대상 버전 이하의 버전들 (복원용)
    List<FileVersion> findByFileMeta_IdAndVersionNumberLessThanEqualOrderByVersionNumberAsc(Long fileMetaId, int versionNumber);
}
