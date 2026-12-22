package com.capstone.xor.service;

import com.amazonaws.services.s3.AmazonS3;
import com.amazonaws.services.s3.model.*;
import com.capstone.xor.dto.ChangesResponse;
import com.capstone.xor.dto.FileChange;
import com.capstone.xor.dto.FileMetaDTO;
import com.capstone.xor.dto.UploadResult;
import com.capstone.xor.dto.UploadStatus;
import com.capstone.xor.entity.*;
import com.capstone.xor.exception.ConflictException;
import com.capstone.xor.exception.ResourceNotFoundException;
import com.capstone.xor.repository.FileMetaRepository;
import com.capstone.xor.repository.FileVersionRepository;
import com.capstone.xor.repository.SyncFolderRepository;
import com.capstone.xor.repository.UserRepository;
import com.capstone.xor.util.FileUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class FileService {
    private final AmazonS3 amazonS3;
    private final SyncFolderRepository syncFolderRepository;
    private final FileMetaRepository fileMetaRepository;
    private final UserRepository userRepository;
    private final FileVersionRepository fileVersionRepository;
    private final FileUtil fileUtil;
    private final VersionCodec versionCodec;

    @Value("${cloud.aws.s3.bucket}")
    private String bucketName;

    // 스냅샷 주기 K (docs/design.md 2.4). K버전마다 전체본을 저장한다. 0 이하면 주기 규칙을 끈다(실험용)
    @Value("${xor.snapshot.interval:5}")
    private int snapshotInterval;

    // 삭제된 파일의 보관 기간(일). 지나면 TrashPurgeScheduler가 영구 삭제한다. 0 이하면 자동으로 지우지 않는다
    @Value("${xor.trash.retention-days:30}")
    private int trashRetentionDays;

    // 파일 1개의 versions/ 바로 아래에 두는 객체 이름 (v3.full, v3.full.gz, v3.diff.zip)
    private static final Pattern VERSION_OBJECT_NAME = Pattern.compile("v\\d+\\.(full|full\\.gz|diff\\.zip)");

    /**
     * 사용자가 폴더에 접근 권한이 있는지 검증하는 메서드
     *
     * @param userId       사용자 ID
     * @param syncFolderId 폴더 ID
     * @throws AccessDeniedException     접근 권한이 없을 경우 발생
     * @throws ResourceNotFoundException 폴더를 찾을 수 없을 경우 발생
     */
    private SyncFolder validateFolderAccess(Long userId, Long syncFolderId) {
        SyncFolder syncFolder = syncFolderRepository.findById(syncFolderId)
                .orElseThrow(() -> new ResourceNotFoundException("폴더를 찾을 수 없습니다: " + syncFolderId));
        // 사용자와 폴더의 소유자가 일치하는지 확인
        if (!syncFolder.getUser().getId().equals(userId)) {
            throw new AccessDeniedException("해당 폴더에는 접근 권한이 없습니다: 사용자 ID" + userId);
        }
        return syncFolder;
    }

    /**
     * 변경 목록 (docs/design.md 2.5): since 이후 바뀐 파일들의 현재 상태를 changeSeq 순으로 돌려준다.
     * 한 파일이 여러 번 바뀌어도 한 건이고, 삭제된 파일은 deleted=true로 온다. since=0이면 폴더의 모든 파일이다.
     *
     * 폴더의 변경은 폴더 행 잠금 아래에서 일련번호 순으로 커밋되므로, 어떤 번호의 변경이 보이면 그보다 작은 번호의 변경도 모두 보인다.
     * cursor는 폴더를 먼저 읽고 파일을 나중에 읽어 정하고, 그 사이에 커밋된 변경이 목록에 들어왔으면 그 번호까지 올린다.
     * 따라서 cursor 이하의 변경은 빠짐없이 목록에 있다.
     */
    @Transactional(readOnly = true)
    public ChangesResponse getChanges(Long userId, Long syncFolderId, long since) {
        if (since < 0) {
            throw new IllegalArgumentException("since는 0 이상이어야 합니다.");
        }
        SyncFolder folder = validateFolderAccess(userId, syncFolderId);
        long cursor = folder.getChangeSeq();

        List<FileChange> changes = fileMetaRepository
                .findBySyncFolderIdAndChangeSeqGreaterThanOrderByChangeSeqAsc(syncFolderId, since).stream()
                .map(FileChange::new)
                .toList();
        if (!changes.isEmpty()) {
            cursor = Math.max(cursor, changes.get(changes.size() - 1).getChangeSeq());
        }
        return new ChangesResponse(cursor, changes);
    }

    /**
     * 폴더 행에 쓰기 잠금을 걸고 소유자를 확인한다.
     * 폴더 안의 변경은 이 잠금으로 한 번에 하나씩만 처리되고, changeSeq 순서와 커밋 순서가 같아진다.
     */
    private SyncFolder lockFolder(Long userId, Long syncFolderId) {
        SyncFolder syncFolder = syncFolderRepository.findByIdForUpdate(syncFolderId)
                .orElseThrow(() -> new ResourceNotFoundException("폴더를 찾을 수 없습니다: " + syncFolderId));
        if (!syncFolder.getUser().getId().equals(userId)) {
            throw new AccessDeniedException("해당 폴더에는 접근 권한이 없습니다: 사용자 ID" + userId);
        }
        return syncFolder;
    }

    /**
     * 파일 업로드 (docs/design.md 2.3).
     *
     * 1. (폴더, relativePath)로 FileMeta를 찾는다.
     * 2. 없으면 새로 만들고 v1을 SNAPSHOT으로 저장한다.
     * 3. 있으면 해시를 비교해 같으면 UNCHANGED.
     * 4. baseVersion이 왔고 서버 현재 버전과 다르면 409.
     * 5~6. DIFF 번들을 만들고 자기 검증한다. 만들 수 없거나 검증에 실패하면 SNAPSHOT.
     * 7. S3에 버전 객체를 쓰고 latest를 교체한 뒤 DB를 커밋한다.
     *
     * @param relativeDir  폴더 기준 디렉터리 부분 (파일명 제외, 루트면 빈 문자열)
     * @param baseVersion  클라이언트가 수정의 바탕으로 삼은 서버 버전 (새 파일은 0, 생략하면 검사하지 않음)
     * @param clientHash   클라이언트가 계산한 SHA-256 (선택, 전송 검증용)
     * @param conflictWith 충돌을 거쳐 올리는 경우 맞부딪힌 버전 번호 (선택)
     */
    @Transactional
    public UploadResult uploadFile(Long userId, Long syncFolderId, MultipartFile file, String relativeDir,
                                   Integer baseVersion, String clientHash, Integer conflictWith,
                                   String deviceId, String deviceName) {
        String fileName = normalizeFileName(file.getOriginalFilename());
        String relativePath = buildRelativePath(relativeDir, fileName);

        Path workDir = fileUtil.createWorkDir();
        try {
            // 받은 파일을 요청 전용 임시 디렉터리에 내려놓고 해시를 구한다
            Path newFile = workDir.resolve("new");
            file.transferTo(newFile);
            long started = System.currentTimeMillis();
            long size = Files.size(newFile);
            String hash = VersionCodec.sha256Hex(newFile);
            if (clientHash != null && !clientHash.isBlank() && !clientHash.trim().equalsIgnoreCase(hash)) {
                throw new IllegalArgumentException("전송된 파일의 해시가 요청의 hash와 다릅니다.");
            }

            // 여기서부터 폴더 잠금 구간
            SyncFolder folder = lockFolder(userId, syncFolderId);
            Optional<FileMeta> existing = fileMetaRepository.findBySyncFolderIdAndRelativePath(syncFolderId, relativePath);

            FileMeta fileMeta;
            int newVersion;
            UploadStatus status;
            Path bundle = null; // null이면 SNAPSHOT
            VersionCodec.ContentKind kind = null;
            Path packed = null;          // 스냅샷으로 저장할 때 올릴 gzip 파일 (일반 텍스트 파일이고 작아질 때만)
            boolean packedTried = false;

            if (existing.isEmpty()) {
                // 서버에 없는 파일의 현재 버전은 0으로 본다
                if (baseVersion != null && baseVersion != 0) {
                    throw new ConflictException("서버에 없는 파일입니다. 새 파일로 다시 올려야 합니다: " + relativePath, (FileChange) null);
                }
                if (conflictWith != null) {
                    throw new IllegalArgumentException("새 파일에는 conflictWith를 쓸 수 없습니다.");
                }
                fileMeta = new FileMeta();
                fileMeta.setOriginalName(fileName);
                fileMeta.setRelativePath(relativePath);
                fileMeta.setUser(userRepository.getReferenceById(userId));
                fileMeta.setSyncFolder(folder);
                fileMeta.setS3Key(baseKey(userId, syncFolderId, relativePath) + "/latest/" + fileName);
                newVersion = 1;
                status = UploadStatus.CREATED;
            } else {
                fileMeta = existing.get();
                int currentVersion = fileMeta.getCurrentVersion();

                // 같은 내용이면 아무것도 저장하지 않는다 (삭제된 파일은 되살려야 하므로 제외)
                if (!fileMeta.isDeleted() && hash.equals(fileMeta.getHash())) {
                    return new UploadResult(fileMeta.getId(), fileMeta.getRelativePath(), currentVersion,
                            fileMeta.getHash(), folder.getChangeSeq(), UploadStatus.UNCHANGED);
                }

                // 낙관적 동시성 검사: 클라이언트가 바탕으로 삼은 버전이 서버 현재 버전이어야 한다.
                // 삭제된 파일은 "새 파일"(0)로 올려도 된다(수정이 삭제를 이긴다).
                if (baseVersion != null) {
                    boolean matches = baseVersion == currentVersion || (fileMeta.isDeleted() && baseVersion == 0);
                    if (!matches) {
                        throw new ConflictException("서버의 현재 버전(v" + currentVersion + ")이 baseVersion(v"
                                + baseVersion + ")과 다릅니다: " + fileMeta.getRelativePath(), new FileChange(fileMeta));
                    }
                }
                if (conflictWith != null && (conflictWith < 1 || conflictWith > currentVersion)) {
                    throw new IllegalArgumentException("conflictWith가 존재하지 않는 버전입니다: " + conflictWith);
                }

                newVersion = currentVersion + 1;
                status = UploadStatus.UPDATED;

                // 저장 방식 결정: 스냅샷 규칙에 해당하지 않으면 DIFF 번들을 시도한다.
                // 충돌을 거친 버전(conflictWith)도 같은 규칙을 따른다
                DiffChain chain = diffChainSinceLastSnapshot(fileMeta);
                if (!shouldForceSnapshot(fileMeta, chain)) {
                    // 규칙 2의 비교 대상은 "이 버전을 스냅샷으로 저장했을 때 실제로 드는 크기"다.
                    // 일반 텍스트 파일은 gzip한 크기, 그 밖에는 원본 크기
                    kind = versionCodec.classify(newFile, fileName);
                    packed = versionCodec.gzipSnapshotIfSmaller(newFile, kind, workDir.resolve("snapshot.gz"));
                    packedTried = true;
                    long snapshotSize = packed != null ? Files.size(packed) : size;
                    bundle = tryBuildVerifiedBundle(fileMeta, newFile, hash, snapshotSize, workDir, chain.storedBytes());
                }
            }

            // OOXML이면 파트 단위 해시도 남긴다 (DIFF 버전의 복원 검증에 쓴다)
            if (kind == null) {
                kind = versionCodec.classify(newFile, fileName);
            }
            String contentHash = kind == VersionCodec.ContentKind.OOXML ? versionCodec.contentHash(newFile) : null;

            // S3: 버전 객체 → latest 교체. DB 커밋은 맨 마지막이다.
            // 이 사이에 죽으면 latest가 DB보다 앞설 수 있는데, 다음 업로드가 latest의 해시를 확인해 SNAPSHOT으로 체인을 새로 시작한다.
            String versionsPrefix = baseKey(userId, syncFolderId, fileMeta.getRelativePath()) + "/versions/v" + newVersion;
            String latestKey = fileMeta.getS3Key();
            String versionKey;
            VersionType type;
            long storedSize;
            if (bundle != null) {
                type = VersionType.DIFF;
                versionKey = versionsPrefix + ".diff.zip";
                storedSize = Files.size(bundle);
                fileUtil.uploadToS3(versionKey, bundle, "application/zip");
                fileUtil.uploadToS3(latestKey, newFile, file.getContentType());
            } else {
                type = VersionType.SNAPSHOT;
                // 일반 텍스트 파일의 스냅샷은 gzip으로 저장한다(작아질 때만).
                // latest는 다운로드와 diff의 기준이라 압축하지 않는다
                if (!packedTried) {
                    packed = versionCodec.gzipSnapshotIfSmaller(newFile, kind, workDir.resolve("snapshot.gz"));
                }
                if (packed != null) {
                    versionKey = versionsPrefix + VersionCodec.SNAPSHOT_GZIP_SUFFIX;
                    storedSize = Files.size(packed);
                    fileUtil.uploadToS3(versionKey, packed, "application/gzip");
                    fileUtil.uploadToS3(latestKey, newFile, file.getContentType());
                } else {
                    versionKey = versionsPrefix + ".full";
                    storedSize = size;
                    fileUtil.uploadToS3(versionKey, newFile, file.getContentType());
                    fileUtil.copyInS3(versionKey, latestKey);
                }
            }
            long processMillis = System.currentTimeMillis() - started;

            // DB: 폴더 일련번호를 올리고 파일·버전 기록을 갱신한다
            LocalDateTime now = LocalDateTime.now();
            folder.setChangeSeq(folder.getChangeSeq() + 1);
            syncFolderRepository.save(folder);

            fileMeta.setCurrentVersion(newVersion);
            fileMeta.setHash(hash);
            fileMeta.setSize(size);
            fileMeta.setMimeType(file.getContentType());
            fileMeta.setDeleted(false);
            fileMeta.setDeletedAt(null);
            fileMeta.setPurgeDueAt(null);
            fileMeta.setPurgedAt(null);
            fileMeta.setChangeSeq(folder.getChangeSeq());
            fileMeta.setLastDeviceId(deviceId);
            fileMeta.setLastModified(now);
            fileMeta.setLastSyncTime(now);
            fileMetaRepository.save(fileMeta);

            fileVersionRepository.save(FileVersion.builder()
                    .fileMeta(fileMeta)
                    .versionNumber(newVersion)
                    .type(type)
                    .s3Key(versionKey)
                    .hash(hash)
                    .contentHash(contentHash)
                    .originalSize(size)
                    .storedSize(storedSize)
                    .processMillis(processMillis)
                    .deviceId(deviceId)
                    .deviceName(deviceName)
                    .createdAt(now)
                    .conflictWith(conflictWith)
                    .build());

            System.out.printf("[업로드] %s v%d %s (원본 %d바이트, 저장 %d바이트, %dms)%n",
                    fileMeta.getRelativePath(), newVersion, type, size, storedSize, processMillis);
            return new UploadResult(fileMeta.getId(), fileMeta.getRelativePath(), newVersion, hash,
                    folder.getChangeSeq(), status);
        } catch (IOException e) {
            throw new UncheckedIOException("업로드 처리 중 파일 오류: " + relativePath, e);
        } finally {
            fileUtil.deleteWorkDir(workDir);
        }
    }

    // 마지막 스냅샷 이후 쌓인 DIFF 버전의 개수와 저장 크기(storedSize) 합
    private record DiffChain(int count, long storedBytes) {
    }

    private DiffChain diffChainSinceLastSnapshot(FileMeta fileMeta) {
        List<FileVersion> all = fileVersionRepository.findByFileMeta_IdOrderByVersionNumberAsc(fileMeta.getId());
        int count = 0;
        long storedBytes = 0;
        for (int i = all.size() - 1; i >= 0 && all.get(i).getType() == VersionType.DIFF; i--) {
            count++;
            storedBytes += all.get(i).getStoredSize();
        }
        return new DiffChain(count, storedBytes);
    }

    /**
     * 스냅샷 규칙 중 번들을 만들어 보기 전에 판정할 수 있는 것 (docs/design.md 2.4).
     * 참이면 이번 버전을 DIFF 없이 전체본으로 저장한다.
     *   - 삭제된 파일을 되살리는 업로드
     *   - 규칙 1: 마지막 스냅샷 이후 DIFF가 K-1개 쌓였다 (K = snapshotInterval). 복원 시 적용할 번들이 최대 K-1개로 묶인다
     * 규칙 2(누적 크기)는 번들 크기가 필요해 tryBuildVerifiedBundle에서 본다.
     */
    private boolean shouldForceSnapshot(FileMeta fileMeta, DiffChain chain) {
        if (fileMeta.isDeleted()) {
            return true;
        }
        if (snapshotInterval >= 1 && chain.count() >= snapshotInterval - 1) {
            System.out.println("[업로드] 스냅샷 주기(K=" + snapshotInterval + ")에 도달해 SNAPSHOT으로 저장: "
                    + fileMeta.getRelativePath());
            return true;
        }
        return false;
    }

    /**
     * 이전 본(latest)과 새 본으로 DIFF 번들을 만들고 자기 검증까지 마친 번들 경로를 돌려준다.
     * 다음 중 하나라도 해당하면 null(= SNAPSHOT으로 저장):
     * latest가 없거나 DB의 해시와 다름, diff 대상이 아님(바이너리·유형 불일치),
     * 번들을 이전 본에 적용한 결과가 새 본과 다름,
     * 마지막 스냅샷 이후 DIFF의 저장 크기 합 + 이번 번들 크기가 스냅샷으로 저장할 때의 크기 이상(스냅샷 규칙 2).
     *
     * @param snapshotSize     이 버전을 스냅샷으로 저장하면 드는 크기 (일반 텍스트 파일은 gzip한 크기, 그 밖에는 원본 크기)
     * @param chainStoredBytes 마지막 스냅샷 이후 쌓인 DIFF의 storedSize 합
     */
    private Path tryBuildVerifiedBundle(FileMeta fileMeta, Path newFile, String newHash, long snapshotSize, Path workDir,
                                        long chainStoredBytes) {
        String fileName = fileMeta.getOriginalName();
        try {
            Path prevFile = workDir.resolve("prev");
            if (!fileUtil.downloadFromS3(fileMeta.getS3Key(), prevFile)) {
                System.out.println("[업로드] latest가 없어 SNAPSHOT으로 저장: " + fileMeta.getRelativePath());
                return null;
            }
            if (!VersionCodec.sha256Hex(prevFile).equals(fileMeta.getHash())) {
                // 이전 업로드가 S3 쓰기와 DB 커밋 사이에 실패한 흔적. 체인을 새로 시작한다
                System.out.println("[업로드] latest의 해시가 DB와 달라 SNAPSHOT으로 저장: " + fileMeta.getRelativePath());
                return null;
            }

            Path bundle = workDir.resolve("bundle.zip");
            VersionCodec.Manifest manifest = versionCodec.buildBundle(prevFile, newFile, fileName,
                    fileMeta.getCurrentVersion(), bundle);
            if (manifest == null) {
                return null; // diff 대상이 아님
            }

            // 자기 검증: 번들을 이전 본에 적용해 새 본과 같은지 확인한다
            Path verified = workDir.resolve("verify");
            versionCodec.applyBundle(prevFile, bundle, verified);
            boolean same = VersionCodec.KIND_OOXML.equals(manifest.kind())
                    ? versionCodec.contentHash(verified).equals(versionCodec.contentHash(newFile))
                    : VersionCodec.sha256Hex(verified).equals(newHash);
            if (!same) {
                System.out.println("[업로드] 번들 자기 검증 실패, SNAPSHOT으로 저장: " + fileMeta.getRelativePath());
                return null;
            }

            // 스냅샷 규칙 2: diff는 최적화일 뿐이다. 마지막 스냅샷 이후 쌓인 DIFF와 이번 번들을 합쳐
            // 스냅샷 하나(실제 저장 크기)보다 작지 않으면 스냅샷으로 저장해 체인을 새로 시작한다 (체인이 비어 있으면 "번들 >= 스냅샷")
            long bundleSize = Files.size(bundle);
            if (chainStoredBytes + bundleSize >= snapshotSize) {
                System.out.printf("[업로드] 누적 diff 크기(%d + %d바이트)가 스냅샷 크기(%d바이트) 이상이라 SNAPSHOT으로 저장: %s%n",
                        chainStoredBytes, bundleSize, snapshotSize, fileMeta.getRelativePath());
                return null;
            }
            return bundle;
        } catch (VersionCodec.CodecException | IOException e) {
            System.out.println("[업로드] 번들 생성·검증 중 오류, SNAPSHOT으로 저장: " + fileMeta.getRelativePath()
                    + " (" + e.getMessage() + ")");
            return null;
        }
    }

    // 파일 1개가 차지하는 S3 "디렉터리" 키
    private String baseKey(Long userId, Long syncFolderId, String relativePath) {
        return String.format("users/%d/sync-folders/%d/%s", userId, syncFolderId, relativePath);
    }

    // 파일명만 남기고(경로가 섞여 오면 마지막 요소) NFC로 정규화한다
    private String normalizeFileName(String originalFilename) {
        if (originalFilename == null) {
            throw new IllegalArgumentException("파일명이 없습니다.");
        }
        String name = originalFilename.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1);
        name = Normalizer.normalize(name, Normalizer.Form.NFC);
        if (name.isEmpty() || name.equals(".") || name.equals("..")) {
            throw new IllegalArgumentException("잘못된 파일명입니다.");
        }
        return name;
    }

    // 디렉터리 부분 + 파일명 → 폴더 기준 경로 ('/' 구분, NFC)
    private String buildRelativePath(String relativeDir, String fileName) {
        String dir = relativeDir == null ? "" : relativeDir.replace('\\', '/');
        dir = Normalizer.normalize(dir, Normalizer.Form.NFC);
        if (dir.endsWith("/")) {
            dir = dir.substring(0, dir.length() - 1);
        }
        if (!dir.isEmpty()) {
            for (String segment : dir.split("/", -1)) {
                if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
                    throw new IllegalArgumentException("잘못된 경로 형식입니다.");
                }
            }
        }
        String relativePath = dir.isEmpty() ? fileName : dir + "/" + fileName;
        if (relativePath.length() > FileMeta.MAX_RELATIVE_PATH_LENGTH) {
            throw new IllegalArgumentException("경로가 너무 깁니다. (최대 " + FileMeta.MAX_RELATIVE_PATH_LENGTH + "자)");
        }
        return relativePath;
    }

    /**
     * 조회·다운로드 요청의 path(폴더 기준 실제 상대 경로, 파일명 포함)를 저장 형식으로 맞춘다: '/' 구분, NFC.
     */
    private String normalizeLookupPath(String path) {
        String normalized = path == null ? "" : Normalizer.normalize(path.replace('\\', '/'), Normalizer.Form.NFC);
        if (normalized.isEmpty() || normalized.startsWith("/") || normalized.endsWith("/")) {
            throw new IllegalArgumentException("잘못된 경로 형식입니다.");
        }
        return normalized;
    }

    // 경로 → FileMeta. 없거나 삭제된 파일은 404 (삭제된 파일의 옛 버전은 fileId로 복원한다)
    private FileMeta findLiveFile(Long syncFolderId, String path) {
        String relativePath = normalizeLookupPath(path);
        return fileMetaRepository.findBySyncFolderIdAndRelativePath(syncFolderId, relativePath)
                .filter(fileMeta -> !fileMeta.isDeleted())
                .orElseThrow(() -> new ResourceNotFoundException("파일을 찾을 수 없습니다: " + relativePath));
    }

    // 최신본 다운로드 결과. version·hash는 응답 헤더(X-File-Version, X-File-Hash)로 나간다
    public record LatestFile(String fileName, int version, String hash, long contentLength, Resource resource) {
    }

    /**
     * 최신본 다운로드: 실제 상대 경로 → FileMeta → latest 객체.
     * 저장 구조(S3 키)는 클라이언트에 드러내지 않는다.
     * 메타데이터를 읽은 뒤 본문을 보내는 사이에 새 버전이 올라오면 본문이 헤더의 해시와 다를 수 있다.
     * 클라이언트는 받은 내용의 SHA-256을 X-File-Hash와 비교하고, 다르면 다시 받는다.
     */
    @Transactional(readOnly = true)
    public LatestFile downloadLatest(Long userId, Long syncFolderId, String path) {
        validateFolderAccess(userId, syncFolderId);
        FileMeta fileMeta = findLiveFile(syncFolderId, path);
        try {
            S3Object s3Object = amazonS3.getObject(bucketName, fileMeta.getS3Key());
            // 길이는 DB의 size가 아니라 실제로 보낼 객체의 길이를 쓴다
            return new LatestFile(fileMeta.getOriginalName(), fileMeta.getCurrentVersion(), fileMeta.getHash(),
                    s3Object.getObjectMetadata().getContentLength(),
                    new InputStreamResource(s3Object.getObjectContent()));
        } catch (AmazonS3Exception e) {
            if (e.getStatusCode() == 404) {
                throw new ResourceNotFoundException("저장소에 파일 본문이 없습니다: " + fileMeta.getRelativePath(), e);
            }
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "파일 다운로드 실패: " + fileMeta.getRelativePath(), e);
        }
    }

    /**
     * 파일 삭제 (docs/design.md 2.5 삭제): 행을 지우지 않고 삭제 표시(툼스톤)만 한다.
     * S3 객체와 버전 기록은 영구 삭제(purgeFile, purgeExpiredFile) 전까지 그대로 남아 삭제된 파일의 옛 버전도 복원할 수 있고,
     * 같은 경로에 다시 업로드가 오면 uploadFile이 이 FileMeta를 되살려 버전 번호를 이어 간다.
     * 업로드와 같은 폴더 행 잠금 아래에서 changeSeq를 올려, 다른 기기의 변경 목록에 삭제가 한 건으로 전달된다.
     *
     * @param baseVersion 클라이언트가 알고 있던 서버 버전 (생략하면 검사하지 않음).
     *                    서버 현재 버전과 다르면 409 — 그 사이의 수정이 삭제를 이긴다
     * @param deviceId    삭제한 기기 (FileMeta.lastDeviceId에 남는다)
     * @return 폴더의 현재 changeSeq
     */
    @Transactional
    public long deleteFile(Long userId, Long folderId, Long fileId, Integer baseVersion, String deviceId) {
        SyncFolder folder = lockFolder(userId, folderId);
        FileMeta fileMeta = findOwnedFile(userId, folderId, fileId);

        // 이미 삭제된 파일은 아무것도 바꾸지 않는다 (재시도해도 결과가 같다)
        if (fileMeta.isDeleted()) {
            return folder.getChangeSeq();
        }

        if (baseVersion != null && baseVersion != fileMeta.getCurrentVersion()) {
            throw new ConflictException("서버의 현재 버전(v" + fileMeta.getCurrentVersion() + ")이 baseVersion(v"
                    + baseVersion + ")과 달라 삭제하지 않았습니다: " + fileMeta.getRelativePath(), new FileChange(fileMeta));
        }

        LocalDateTime now = LocalDateTime.now();
        folder.setChangeSeq(folder.getChangeSeq() + 1);
        syncFolderRepository.save(folder);

        fileMeta.setDeleted(true);
        fileMeta.setDeletedAt(now);
        fileMeta.setPurgeDueAt(trashRetentionDays > 0 ? now.plusDays(trashRetentionDays) : null);
        fileMeta.setChangeSeq(folder.getChangeSeq());
        fileMeta.setLastDeviceId(deviceId);
        fileMeta.setLastModified(now);
        fileMetaRepository.save(fileMeta);

        System.out.printf("[삭제] %s v%d 삭제 표시 (changeSeq %d)%n",
                fileMeta.getRelativePath(), fileMeta.getCurrentVersion(), folder.getChangeSeq());
        return folder.getChangeSeq();
    }

    // fileId → FileMeta. 그 사용자·폴더의 파일이 아니면 403
    private FileMeta findOwnedFile(Long userId, Long folderId, Long fileId) {
        FileMeta fileMeta = fileMetaRepository.findById(fileId)
                .orElseThrow(() -> new ResourceNotFoundException("파일을 찾을 수 없습니다: " + fileId));
        if (!fileMeta.getUser().getId().equals(userId)) {
            throw new AccessDeniedException("이 파일에 대한 접근 권한이 없습니다.");
        }
        if (!fileMeta.getSyncFolder().getId().equals(folderId)) {
            throw new AccessDeniedException("잘못된 폴더 접근입니다.");
        }
        return fileMeta;
    }

    /**
     * 삭제된 파일을 사용자가 영구 삭제한다 (docs/design.md 2.5 영구 삭제). 이미 영구 삭제된 파일이면 아무것도 하지 않는다.
     *
     * @param baseVersion 화면에서 본 버전 (생략하면 검사하지 않음). 그 사이 되살아났거나 버전이 달라졌으면 409로 거부한다
     */
    @Transactional
    public void purgeFile(Long userId, Long folderId, Long fileId, Integer baseVersion) {
        lockFolder(userId, folderId);
        FileMeta fileMeta = findOwnedFile(userId, folderId, fileId);

        if (!fileMeta.isDeleted()) {
            throw new ConflictException("삭제된 파일만 영구 삭제할 수 있습니다: " + fileMeta.getRelativePath(),
                    new FileChange(fileMeta));
        }
        if (fileMeta.getPurgedAt() != null) {
            return;
        }
        if (baseVersion != null && baseVersion != fileMeta.getCurrentVersion()) {
            throw new ConflictException("서버의 현재 버전(v" + fileMeta.getCurrentVersion() + ")이 baseVersion(v"
                    + baseVersion + ")과 달라 영구 삭제하지 않았습니다: " + fileMeta.getRelativePath(), new FileChange(fileMeta));
        }
        purge(fileMeta);
    }

    /**
     * 보관 기한이 지난 파일을 영구 삭제한다 (TrashPurgeScheduler가 부른다).
     * 대상을 고른 뒤 잠금을 잡기까지 되살아났거나 다시 삭제됐을 수 있으므로 조건을 다시 확인한다.
     *
     * @return 영구 삭제했으면 true
     */
    @Transactional
    public boolean purgeExpiredFile(Long userId, Long folderId, Long fileId, LocalDateTime now) {
        lockFolder(userId, folderId);
        FileMeta fileMeta = findOwnedFile(userId, folderId, fileId);
        if (!fileMeta.isDeleted() || fileMeta.getPurgedAt() != null
                || fileMeta.getPurgeDueAt() == null || fileMeta.getPurgeDueAt().isAfter(now)) {
            return false;
        }
        purge(fileMeta);
        return true;
    }

    /**
     * S3 객체와 버전 기록을 지우고 영구 삭제로 표시한다. 폴더 행 잠금 안에서 부른다
     * (잠금이 없으면 같은 경로에 막 다시 올라온 latest를 지울 수 있다).
     *
     * FileMeta 행은 남긴다. 오래 꺼져 있던 기기도 변경 목록에서 삭제를 받아야 하고,
     * 같은 경로에 다시 올라오면 버전 번호를 이어 가야 하기 때문이다.
     * 파일 동기화에서 보는 상태(삭제됨)는 그대로이므로 changeSeq는 올리지 않는다.
     *
     * S3를 먼저 지우고 DB를 나중에 커밋한다. 중간에 실패하면 버전 기록이 남아 있어 다시 시도할 수 있다.
     */
    private void purge(FileMeta fileMeta) {
        Set<String> keys = new LinkedHashSet<>();
        for (FileVersion version : fileVersionRepository.findByFileMeta_IdOrderByVersionNumberAsc(fileMeta.getId())) {
            keys.add(version.getS3Key());
        }
        // 업로드가 S3 쓰기와 DB 커밋 사이에 실패해 기록 없이 남은 버전 객체도 지운다
        keys.addAll(findVersionObjectKeys(fileMeta));
        keys.add(fileMeta.getS3Key());
        keys.forEach(fileUtil::deleteFromS3);

        fileVersionRepository.deleteAllByFileMetaId(fileMeta.getId());
        fileMeta.setPurgeDueAt(null);
        fileMeta.setPurgedAt(LocalDateTime.now());
        fileMetaRepository.save(fileMeta);

        System.out.printf("[영구 삭제] %s (S3 객체 %d개)%n", fileMeta.getRelativePath(), keys.size());
    }

    /**
     * 이 파일의 버전 객체 키를 S3에서 찾는다.
     * 파일 "docs"를 지우고 같은 이름의 폴더를 만들면 docs/versions/a.txt/latest/a.txt 같은 다른 파일의 객체가
     * 같은 접두사 아래에 있을 수 있다. 그래서 접두사로 지우지 않고, versions/ 바로 아래의 버전 객체 이름만 고른다.
     */
    private List<String> findVersionObjectKeys(FileMeta fileMeta) {
        String prefix = baseKey(fileMeta.getUser().getId(), fileMeta.getSyncFolder().getId(), fileMeta.getRelativePath())
                + "/versions/";
        return listS3Keys(prefix).stream()
                .filter(key -> VERSION_OBJECT_NAME.matcher(key.substring(prefix.length())).matches())
                .toList();
    }

    /**
     * 특정 파일의 메타데이터 조회
     *
     * @param userId   사용자 ID
     * @param folderId 폴더 ID
     * @param path     폴더 기준 실제 상대 경로 (파일명 포함)
     * @return 파일 메타데이터
     */
    @Transactional(readOnly = true)
    public FileMetaDTO getFileMetadata(Long userId, Long folderId, String path) {
        // 폴더 접근 권한 검증
        validateFolderAccess(userId, folderId);
        return convertToDTO(findLiveFile(folderId, path));
    }

    /**
     * FileMeta 엔티티를 FileMetaDTO로 변환하는 메서드
     * @param fileMeta 파일 메타데이터 엔티티
     * @return 파일 메타데이터 DTO
     */
    private FileMetaDTO convertToDTO(FileMeta fileMeta) {
        FileMetaDTO dto = new FileMetaDTO();
        dto.setOriginalName(fileMeta.getOriginalName());
        dto.setSize(fileMeta.getSize());
        dto.setMimeType(fileMeta.getMimeType());

        // 해시값 설정
        dto.setHash(fileMeta.getHash());

        // 폴더 기준 실제 경로 (파일명 포함). S3 키 구조는 내보내지 않는다
        dto.setRelativePath(fileMeta.getRelativePath());
        dto.setVersion(fileMeta.getCurrentVersion());

        // 파일 id 설정
        if (fileMeta.getId() != null) {
            dto.setFileId(fileMeta.getId());
        }

        // 생성 시간 설정
        if (fileMeta.getCreatedAt() != null) {
            dto.setCreatedAt(fileMeta.getCreatedAt().format(DateTimeFormatter.ISO_DATE_TIME));
        }

        // 마지막 수정일 설정
        if (fileMeta.getLastModified() != null) {
            dto.setLastModified(fileMeta.getLastModified().format(DateTimeFormatter.ISO_DATE_TIME));
        }

        // 마지막 동기화 시간 설정
        if (fileMeta.getLastSyncTime() != null) {
            dto.setLastSyncTime(fileMeta.getLastSyncTime().format(DateTimeFormatter.ISO_DATE_TIME));
        }

        return dto;
    }

    /**
     * 폴더의 파일 목록 (삭제된 파일 제외, 경로순)
     *
     * @param userId       사용자 ID
     * @param syncFolderId 폴더 ID
     * @return 파일 메타데이터 목록
     */
    @Transactional(readOnly = true)
    public List<FileMetaDTO> getFilesByUserAndFolder(Long userId, Long syncFolderId) {
        // 폴더 접근 권한 검증
        validateFolderAccess(userId, syncFolderId);

        return fileMetaRepository.findBySyncFolderIdAndDeletedFalseOrderByRelativePathAsc(syncFolderId).stream()
                .map(this::convertToDTO)
                .collect(Collectors.toList());
    }

    /**
     * 경로(파일명 포함)에 키워드가 들어간 파일 검색 (삭제된 파일 제외)
     *
     * @param userId  사용자 ID (권한 검증용)
     * @param keyword 검색 키워드
     * @return 검색된 파일 메타데이터 목록
     */
    @Transactional(readOnly = true)
    public List<FileMetaDTO> searchFilesByName(Long userId, String keyword) {
        // 사용자 존재 여부 확인
        userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("사용자를 찾을 수 없습니다: " + userId));

        return fileMetaRepository.searchByRelativePath(userId, keyword).stream()
                .map(this::convertToDTO)
                .collect(Collectors.toList());
    }

    public void deleteAllS3ObjectsWithPrefix(String prefix) {
        for (String key : listS3Keys(prefix)) {
            amazonS3.deleteObject(bucketName, key);
            System.out.printf("[S3] 삭제: %s%n", key);
        }
    }

    private List<String> listS3Keys(String prefix) {
        List<String> keys = new ArrayList<>();
        ListObjectsV2Request req = new ListObjectsV2Request()
                .withBucketName(bucketName)
                .withPrefix(prefix);
        ListObjectsV2Result result;
        do {
            result = amazonS3.listObjectsV2(req);
            for (S3ObjectSummary obj : result.getObjectSummaries()) {
                keys.add(obj.getKey());
            }
            req.setContinuationToken(result.getNextContinuationToken());
        } while (result.isTruncated());
        return keys;
    }

}
