package com.capstone.xor.controller;

import com.capstone.xor.dto.VersionDTO;
import com.capstone.xor.entity.FileMeta;
import com.capstone.xor.entity.FileVersion;
import com.capstone.xor.exception.ResourceNotFoundException;
import com.capstone.xor.repository.FileMetaRepository;
import com.capstone.xor.repository.FileVersionRepository;
import com.capstone.xor.service.DiffService;
import com.capstone.xor.util.FileUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

import java.io.File;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/users/{userId}/sync-folders/{folderId}/files/{fileId}")
@RequiredArgsConstructor
public class FileVersionController {

    private final FileVersionRepository fileVersionRepository;
    private final DiffService diffService;
    private final FileMetaRepository fileMetaRepository;
    private final FileUtil fileUtil;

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

    /**
     * 버전 메모 수정. 본문 { "note": "..." }. 앞뒤 공백을 떼고, 비어 있으면 메모를 지운다(null).
     * 길이는 FileVersion.NOTE_MAX_LENGTH(500자)까지.
     */
    @PutMapping("/versions/{version}/note")
    public ResponseEntity<VersionDTO> updateVersionNote(
            @PathVariable Long userId,
            @PathVariable Long folderId,
            @PathVariable("fileId") Long fileMetaId,
            @PathVariable int version,
            @RequestBody Map<String, String> body,
            Authentication authentication) {

        loadOwnedFile(userId, folderId, fileMetaId, authentication);

        String note = body.get("note");
        note = note == null ? "" : note.strip();
        if (note.length() > FileVersion.NOTE_MAX_LENGTH) {
            throw new IllegalArgumentException("메모는 " + FileVersion.NOTE_MAX_LENGTH + "자까지 쓸 수 있습니다.");
        }

        FileVersion fileVersion = fileVersionRepository.findByFileMeta_IdAndVersionNumber(fileMetaId, version)
                .orElseThrow(() -> new ResourceNotFoundException("버전을 찾을 수 없습니다: v" + version));
        fileVersion.setNote(note.isEmpty() ? null : note);
        return ResponseEntity.ok(toDTO(fileVersionRepository.save(fileVersion)));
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

        DiffService.RestoredFile restored = diffService.restoreFileToVersion(fileMetaId, version);

        // 복원본은 요청 전용 임시 디렉터리에 있다. 요청 처리가 끝날 때(본문 전송 완료·전송 실패 모두) 지운다.
        // 요청 범위 소멸 콜백은 응답 본문을 다 쓰고 스트림을 닫은 뒤에 실행된다
        Path workDir = restored.workDir();
        RequestContextHolder.currentRequestAttributes().registerDestructionCallback(
                "xor.restoreWorkDir", () -> fileUtil.deleteWorkDir(workDir), RequestAttributes.SCOPE_REQUEST);

        File restoredFile = restored.file().toFile();
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, FileUtil.attachmentDisposition(fileMeta.getOriginalName()))
                .header("X-File-Version", String.valueOf(version))
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .contentLength(restoredFile.length())
                .body(new FileSystemResource(restoredFile));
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
                .deviceId(v.getDeviceId())
                .deviceName(v.getDeviceName())
                .createdDate(v.getCreatedAt())
                .conflictWith(v.getConflictWith())
                .note(v.getNote())
                .build();
    }
}
