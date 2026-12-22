package com.capstone.xor.controller;

import com.capstone.xor.dto.ChangesResponse;
import com.capstone.xor.dto.FileMetaDTO;
import com.capstone.xor.dto.UploadResult;
import com.capstone.xor.service.FileService;
import com.capstone.xor.util.DeviceHeaders;
import com.capstone.xor.util.FileUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequiredArgsConstructor
public class FileController {
    private final FileService fileService;

    // 파일 업로드 엔드포인트
    // 응답: { fileId, relativePath, version, hash, changeSeq, status: CREATED|UPDATED|UNCHANGED }
    // baseVersion이 서버 현재 버전과 다르면 409 { current: FileChange }
    @PostMapping("/users/{userId}/sync-folders/{folderId}/upload")
    public ResponseEntity<UploadResult> uploadFile(
            @PathVariable Long userId,
            @PathVariable Long folderId,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "relativePath", required = false, defaultValue = "") String relativePath,
            @RequestParam(value = "baseVersion", required = false) Integer baseVersion,
            @RequestParam(value = "hash", required = false) String hash,
            @RequestParam(value = "conflictWith", required = false) Integer conflictWith,
            @RequestHeader(value = "X-Device-Id", required = false) String deviceId,
            @RequestHeader(value = "X-Device-Name", required = false) String deviceName,
            Authentication authentication) {

        // 유효한 경로인지 검증
        if (relativePath.contains("..") || relativePath.contains("//") || relativePath.startsWith("/") || relativePath.startsWith("\\")) {
            throw new IllegalArgumentException("잘못된 경로 형식입니다.");
        }
        if (baseVersion != null && baseVersion < 0) {
            throw new IllegalArgumentException("baseVersion은 0 이상이어야 합니다.");
        }

        // jwt에서 추출한 userid와 url의 userid비교로 접근 권한 검증
        Long authenticatedUserId = (Long) authentication.getDetails();
        if (!userId.equals(authenticatedUserId)) {
            throw new AccessDeniedException("접근 권한이 없습니다.");
        }

        // 파일 업로드 처리
        UploadResult result = fileService.uploadFile(userId, folderId, file, relativePath,
                baseVersion, hash, conflictWith, DeviceHeaders.deviceId(deviceId), DeviceHeaders.deviceName(deviceName));

        return ResponseEntity.ok(result);
    }

    // 변경 목록: since 이후 바뀐 파일들의 현재 상태 (삭제 표시 포함)
    // 응답: { cursor, changes: [FileChange] }. 다음 요청에는 받은 cursor를 since로 보낸다
    @GetMapping("/users/{userId}/sync-folders/{folderId}/changes")
    public ResponseEntity<ChangesResponse> getChanges(
            @PathVariable Long userId,
            @PathVariable Long folderId,
            @RequestParam(value = "since", required = false, defaultValue = "0") long since,
            Authentication authentication) {

        Long authenticatedUserId = (Long) authentication.getDetails();
        if (!userId.equals(authenticatedUserId)) {
            throw new AccessDeniedException("접근 권한이 없습니다.");
        }

        return ResponseEntity.ok(fileService.getChanges(userId, folderId, since));
    }

    // 최신본 다운로드. path는 폴더 기준 실제 상대 경로(파일명 포함)이고 URL 인코딩은 한 번만 한다
    // 응답 헤더: X-File-Version(현재 버전 번호), X-File-Hash(SHA-256), Content-Disposition(원래 파일명)
    @GetMapping("/users/{userId}/sync-folders/{folderId}/files/download")
    public ResponseEntity<Resource> downloadFile(
            @PathVariable("userId") Long userId,
            @PathVariable("folderId") Long folderId,
            @RequestParam("path") String relativePath,
            Authentication authentication) {

        // jwt에서 추출한 userid와 url의 userid를 비교
        Long authenticatedUserId = (Long) authentication.getDetails();
        if (!userId.equals(authenticatedUserId)) {
            throw new AccessDeniedException("접근 권한이 없습니다.");
        }

        // 쿼리 파라미터는 스프링이 이미 디코딩했다. 여기서 한 번 더 디코딩하면 이름의 '+'·'%'가 깨진다
        FileService.LatestFile latest = fileService.downloadLatest(userId, folderId, relativePath);

        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .contentLength(latest.contentLength())
                .header(HttpHeaders.CONTENT_DISPOSITION, FileUtil.attachmentDisposition(latest.fileName()))
                .header("X-File-Version", String.valueOf(latest.version()))
                .header("X-File-Hash", latest.hash())
                .body(latest.resource());
    }

    // 특정 사용자와 폴더의 파일 목록 조회
    @GetMapping("/users/{userId}/sync-folders/{folderId}/files")
    public ResponseEntity<List<FileMetaDTO>> getFilesByUserAndFolder(
            @PathVariable Long userId,
            @PathVariable Long folderId,
            Authentication authentication) {

        // jwt 인증 검증
        Long authenticatedUserId = (Long) authentication.getDetails();
        if (!userId.equals(authenticatedUserId)) {
            throw new AccessDeniedException("접근 권한이 없습니다.");
        }

        List<FileMetaDTO> files = fileService.getFilesByUserAndFolder(userId, folderId);
        return ResponseEntity.ok(files);
    }

    // 파일명으로 파일 검색
    @GetMapping("/users/{userId}/files/search")
    public ResponseEntity<List<FileMetaDTO>> searchFiles(
            @PathVariable Long userId,
            @RequestParam String keyword,
            Authentication authentication) {

        // jwt인증 검증
        Long authenticatedUserId = (Long) authentication.getDetails();
        if (!userId.equals(authenticatedUserId)) {
            throw new AccessDeniedException("접근 권한이 없습니다.");
        }

        List<FileMetaDTO> files = fileService.searchFilesByName(userId, keyword);
        return ResponseEntity.ok(files);
    }

    /**
     * 특정 파일의 메타데이터 조회
     *
     * @param userId         사용자 ID
     * @param folderId       폴더 ID
     * @param relativePath   폴더 기준 실제 상대 경로 (폴더/서브폴더/파일명). URL 인코딩은 한 번만 한다
     * @param authentication 인증 정보
     * @return 파일 메타데이터
     */
    @GetMapping("/users/{userId}/sync-folders/{folderId}/files/meta")
    public ResponseEntity<FileMetaDTO> getFileMeta(
            @PathVariable Long userId,
            @PathVariable Long folderId,
            @RequestParam("path") String relativePath,
            Authentication authentication) {

        // jwt 인증 검증
        Long authenticatedUserId = (Long) authentication.getDetails();
        if (!userId.equals(authenticatedUserId)) {
            throw new AccessDeniedException("접근 권한이 없습니다.");
        }

        // 파일 메타 데이터 조회
        FileMetaDTO fileMetaDTO = fileService.getFileMetadata(userId, folderId, relativePath);
        return ResponseEntity.ok(fileMetaDTO);
    }

    /**
     * 특정 파일 삭제 (삭제 표시만 한다. S3 객체와 버전 기록은 남는다)
     *
     * @param userId         사용자 ID
     * @param folderId       폴더 ID
     * @param fileId         파일 ID
     * @param baseVersion    클라이언트가 알고 있던 서버 버전 (선택). 서버 현재 버전과 다르면 409 { current }
     * @param authentication 인증 정보
     * @return { changeSeq, message }. 이미 삭제된 파일이면 아무것도 바꾸지 않고 현재 changeSeq를 돌려준다
     */
    @DeleteMapping("/users/{userId}/sync-folders/{folderId}/files/{fileId}")
    public ResponseEntity<Map<String, Object>> deleteFile(
            @PathVariable Long userId,
            @PathVariable Long folderId,
            @PathVariable Long fileId,
            @RequestParam(value = "baseVersion", required = false) Integer baseVersion,
            @RequestHeader(value = "X-Device-Id", required = false) String deviceId,
            Authentication authentication) {

        // jwt검증 인증
        Long authenticatedUserId = (Long) authentication.getDetails();
        if (!userId.equals(authenticatedUserId)) {
            throw new AccessDeniedException("접근 권한이 없습니다.");
        }
        if (baseVersion != null && baseVersion < 0) {
            throw new IllegalArgumentException("baseVersion은 0 이상이어야 합니다.");
        }

        // 파일 삭제 서비스 호출
        long changeSeq = fileService.deleteFile(userId, folderId, fileId, baseVersion, DeviceHeaders.deviceId(deviceId));

        // 성공 응답 반환
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("changeSeq", changeSeq);
        response.put("message", "파일이 삭제되었습니다.");

        return ResponseEntity.ok(response);
    }

    /**
     * 삭제된 파일의 영구 삭제: S3 객체와 버전 기록을 모두 지운다. 되돌릴 수 없다.
     *
     * @param baseVersion 화면에서 본 버전 (선택). 서버 현재 버전과 다르거나 삭제된 파일이 아니면 409 { current }
     * @return { message }. 이미 영구 삭제된 파일이면 아무것도 바꾸지 않는다
     */
    @DeleteMapping("/users/{userId}/sync-folders/{folderId}/files/{fileId}/purge")
    public ResponseEntity<Map<String, Object>> purgeFile(
            @PathVariable Long userId,
            @PathVariable Long folderId,
            @PathVariable Long fileId,
            @RequestParam(value = "baseVersion", required = false) Integer baseVersion,
            Authentication authentication) {

        Long authenticatedUserId = (Long) authentication.getDetails();
        if (!userId.equals(authenticatedUserId)) {
            throw new AccessDeniedException("접근 권한이 없습니다.");
        }
        if (baseVersion != null && baseVersion < 0) {
            throw new IllegalArgumentException("baseVersion은 0 이상이어야 합니다.");
        }

        fileService.purgeFile(userId, folderId, fileId, baseVersion);
        return ResponseEntity.ok(Map.of("message", "파일이 영구 삭제되었습니다."));
    }
}
