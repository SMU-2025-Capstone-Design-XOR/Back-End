package com.capstone.xor.controller;

import com.capstone.xor.dto.VersionDTO;
import com.capstone.xor.entity.FileMeta;
import com.capstone.xor.entity.FileVersion;
import com.capstone.xor.exception.ResourceNotFoundException;
import com.capstone.xor.repository.FileMetaRepository;
import com.capstone.xor.repository.FileVersionRepository;
import com.capstone.xor.service.DiffService;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.List;

@RestController
@RequestMapping("/users/{userId}/sync-folders/{folderId}/files/{fileId}")
@RequiredArgsConstructor
public class FileVersionController {

    private final FileVersionRepository fileVersionRepository;
    private final DiffService diffService;
    private final FileMetaRepository fileMetaRepository;

    // 버전 목록: 버전 1개 = 1행
    @GetMapping("/versions")
    public ResponseEntity<List<VersionDTO>> getFileVersions(
            @PathVariable Long userId,
            @PathVariable Long folderId,
            @PathVariable("fileId") Long fileMetaId,
            Authentication authentication) {

        loadOwnedFile(userId, folderId, fileMetaId, authentication);

        List<VersionDTO> result = fileVersionRepository.findByFileMeta_IdOrderByVersionNumberAsc(fileMetaId).stream()
                .map(this::toDTO)
                .toList();

        return ResponseEntity.ok(result);
    }

    // 특정 버전 복원본 다운로드 (원래 파일명으로 내려준다)
    @GetMapping("/{version}")
    public ResponseEntity<Resource> restoreFileVersion(
            @PathVariable Long userId,
            @PathVariable Long folderId,
            @PathVariable("fileId") Long fileMetaId,
            @PathVariable int version,
            Authentication authentication) {

        FileMeta fileMeta = loadOwnedFile(userId, folderId, fileMetaId, authentication);

        File restored = diffService.restoreFileToVersion(fileMetaId, version);

        ContentDisposition disposition = ContentDisposition.attachment()
                .filename(fileMeta.getOriginalName(), StandardCharsets.UTF_8)
                .build();
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .header("X-File-Version", String.valueOf(version))
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .contentLength(restored.length())
                .body(new FileSystemResource(restored));
    }

    /**
     * 경로의 userId가 로그인한 사용자인지, 파일이 그 사용자·폴더의 것인지 확인하고 FileMeta를 돌려준다.
     */
    private FileMeta loadOwnedFile(Long userId, Long folderId, Long fileMetaId, Authentication authentication) {
        Long authenticatedUserId = (Long) authentication.getDetails();
        if (!userId.equals(authenticatedUserId)) {
            throw new AccessDeniedException("접근 권한이 없습니다.");
        }
        FileMeta fileMeta = fileMetaRepository.findById(fileMetaId)
                .orElseThrow(() -> new ResourceNotFoundException("파일을 찾을 수 없습니다: " + fileMetaId));
        if (!fileMeta.getUser().getId().equals(userId) ||
                !fileMeta.getSyncFolder().getId().equals(folderId)) {
            throw new AccessDeniedException("이 파일에 대한 접근 권한이 없습니다.");
        }
        return fileMeta;
    }

    private VersionDTO toDTO(FileVersion v) {
        return VersionDTO.builder()
                .versionId(v.getId())
                .versionNumber(v.getVersionNumber())
                .versionType(v.getType())
                .originalSize(v.getOriginalSize())
                .storedSize(v.getStoredSize())
                .hash(v.getHash())
                .deviceName(v.getDeviceName())
                .createdDate(v.getCreatedAt())
                .conflictWith(v.getConflictWith())
                .build();
    }
}
