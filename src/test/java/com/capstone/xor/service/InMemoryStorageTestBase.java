package com.capstone.xor.service;

import com.amazonaws.services.s3.AmazonS3;
import com.amazonaws.services.s3.model.AmazonS3Exception;
import com.amazonaws.services.s3.model.ListObjectsV2Request;
import com.amazonaws.services.s3.model.ListObjectsV2Result;
import com.amazonaws.services.s3.model.ObjectMetadata;
import com.amazonaws.services.s3.model.S3Object;
import com.amazonaws.services.s3.model.S3ObjectSummary;
import com.capstone.xor.dto.UploadResult;
import com.capstone.xor.entity.FileMeta;
import com.capstone.xor.entity.FileVersion;
import com.capstone.xor.entity.SyncFolder;
import com.capstone.xor.entity.User;
import com.capstone.xor.repository.FileMetaRepository;
import com.capstone.xor.repository.FileVersionRepository;
import com.capstone.xor.repository.SyncFolderRepository;
import com.capstone.xor.repository.UserRepository;
import com.capstone.xor.util.FileUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.when;

/**
 * 업로드·복원 테스트의 공통 바탕.
 * S3와 리포지토리는 메모리로 대체하고 VersionCodec은 실제 구현을 쓴다. DB·AWS 없이 돈다.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
abstract class InMemoryStorageTestBase {

    protected static final long USER_ID = 1L;
    protected static final long FOLDER_ID = 10L;
    protected static final String BASE = "users/1/sync-folders/10/";

    @Mock protected AmazonS3 amazonS3;
    @Mock protected SyncFolderRepository syncFolderRepository;
    @Mock protected FileMetaRepository fileMetaRepository;
    @Mock protected UserRepository userRepository;
    @Mock protected FileVersionRepository fileVersionRepository;
    @Mock protected FileUtil fileUtil;

    protected FileService fileService;
    protected DiffService diffService;

    // 메모리 S3, 메모리 테이블
    protected final Map<String, byte[]> s3 = new HashMap<>();
    protected final List<FileMeta> files = new ArrayList<>();
    protected final List<FileVersion> versions = new ArrayList<>();
    protected final List<Path> workDirs = new ArrayList<>();
    protected SyncFolder folder;

    @BeforeEach
    void setUpStorage() {
        VersionCodec codec = new VersionCodec();
        fileService = new FileService(amazonS3, syncFolderRepository, fileMetaRepository, userRepository,
                fileVersionRepository, fileUtil, codec);
        setSnapshotInterval(5); // 설정 파일의 기본값과 같은 K
        ReflectionTestUtils.setField(fileService, "trashRetentionDays", 30); // 설정 파일의 기본값과 같은 보관 기간
        diffService = new DiffService(fileVersionRepository, fileUtil, codec);

        User user = new User();
        user.setId(USER_ID);
        folder = new SyncFolder();
        folder.setId(FOLDER_ID);
        folder.setUser(user);
        folder.setFolderPath("/test/path");

        when(syncFolderRepository.findByIdForUpdate(FOLDER_ID)).thenReturn(Optional.of(folder));
        when(syncFolderRepository.findById(FOLDER_ID)).thenReturn(Optional.of(folder));
        when(userRepository.getReferenceById(USER_ID)).thenReturn(user);

        when(fileMetaRepository.findBySyncFolderIdAndChangeSeqGreaterThanOrderByChangeSeqAsc(anyLong(), anyLong()))
                .thenAnswer(inv -> files.stream()
                        .filter(f -> f.getChangeSeq() > inv.<Long>getArgument(1))
                        .sorted(Comparator.comparingLong(FileMeta::getChangeSeq))
                        .toList());

        when(fileMetaRepository.findBySyncFolderIdAndRelativePath(anyLong(), anyString())).thenAnswer(inv ->
                files.stream().filter(f -> f.getRelativePath().equals(inv.getArgument(1))).findFirst());
        when(fileMetaRepository.findBySyncFolderIdAndDeletedFalseOrderByRelativePathAsc(anyLong()))
                .thenAnswer(inv -> files.stream()
                        .filter(f -> !f.isDeleted())
                        .sorted(Comparator.comparing(FileMeta::getRelativePath))
                        .toList());
        // 최신본 다운로드는 AmazonS3.getObject를 직접 쓴다 (테스트에서는 버킷 이름이 null)
        when(amazonS3.getObject(any(), anyString())).thenAnswer(inv -> {
            byte[] content = s3.get((String) inv.getArgument(1));
            if (content == null) {
                AmazonS3Exception notFound = new AmazonS3Exception("객체가 없습니다");
                notFound.setStatusCode(404);
                throw notFound;
            }
            ObjectMetadata metadata = new ObjectMetadata();
            metadata.setContentLength(content.length);
            S3Object object = new S3Object();
            object.setObjectMetadata(metadata);
            object.setObjectContent(new ByteArrayInputStream(content));
            return object;
        });
        when(fileMetaRepository.findById(anyLong())).thenAnswer(inv ->
                files.stream().filter(f -> f.getId().equals(inv.getArgument(0))).findFirst());
        when(fileMetaRepository.save(any(FileMeta.class))).thenAnswer(inv -> {
            FileMeta f = inv.getArgument(0);
            if (f.getId() == null) {
                f.setId(100L + files.size());
                files.add(f);
            }
            return f;
        });
        when(fileVersionRepository.save(any(FileVersion.class))).thenAnswer(inv -> {
            versions.add(inv.getArgument(0));
            return inv.getArgument(0);
        });
        when(fileVersionRepository.findByFileMeta_IdOrderByVersionNumberAsc(anyLong())).thenAnswer(inv ->
                versionsOf(inv.getArgument(0), Integer.MAX_VALUE));
        when(fileVersionRepository.findByFileMeta_IdAndVersionNumberLessThanEqualOrderByVersionNumberAsc(anyLong(), anyInt()))
                .thenAnswer(inv -> versionsOf(inv.getArgument(0), inv.getArgument(1)));

        doAnswer(inv -> versions.removeIf(v -> v.getFileMeta().getId().equals(inv.getArgument(0))))
                .when(fileVersionRepository).deleteAllByFileMetaId(anyLong());

        // 접두사로 S3 키 찾기 (영구 삭제)
        when(amazonS3.listObjectsV2(any(ListObjectsV2Request.class))).thenAnswer(inv -> {
            String prefix = inv.<ListObjectsV2Request>getArgument(0).getPrefix();
            ListObjectsV2Result result = new ListObjectsV2Result();
            s3.keySet().stream().filter(key -> key.startsWith(prefix)).sorted().forEach(key -> {
                S3ObjectSummary summary = new S3ObjectSummary();
                summary.setKey(key);
                result.getObjectSummaries().add(summary);
            });
            return result;
        });
        doAnswer(inv -> s3.remove((String) inv.getArgument(0))).when(fileUtil).deleteFromS3(anyString());

        when(fileUtil.createWorkDir()).thenAnswer(inv -> {
            Path dir = Files.createTempDirectory("xor-test-");
            workDirs.add(dir);
            return dir;
        });
        doCallRealMethod().when(fileUtil).deleteWorkDir(any());
        doCallRealMethod().when(fileUtil).deleteDirectoryRecursively(any());
        doAnswer(inv -> s3.put(inv.getArgument(0), Files.readAllBytes(inv.getArgument(1))))
                .when(fileUtil).uploadToS3(anyString(), any(Path.class), any());
        doAnswer(inv -> s3.put(inv.getArgument(1), s3.get((String) inv.getArgument(0))))
                .when(fileUtil).copyInS3(anyString(), anyString());
        when(fileUtil.downloadFromS3(anyString(), any(Path.class))).thenAnswer(inv -> {
            byte[] content = s3.get((String) inv.getArgument(0));
            if (content == null) return false;
            Files.write((Path) inv.getArgument(1), content);
            return true;
        });
    }

    // 복원 성공 시의 임시 디렉터리는 호출자가 지우는 것이므로, 테스트가 남긴 것은 여기서 치운다
    @AfterEach
    void cleanUpWorkDirs() {
        workDirs.forEach(dir -> new FileUtil(null).deleteWorkDir(dir));
    }

    protected void setSnapshotInterval(int k) {
        ReflectionTestUtils.setField(fileService, "snapshotInterval", k);
    }

    private List<FileVersion> versionsOf(Long fileId, int maxVersion) {
        return versions.stream()
                .filter(v -> v.getFileMeta().getId().equals(fileId) && v.getVersionNumber() <= maxVersion)
                .sorted(Comparator.comparingInt(FileVersion::getVersionNumber))
                .toList();
    }

    protected UploadResult upload(String dir, String name, byte[] content, Integer baseVersion) {
        return uploadAs("dev-1", "기기1", dir, name, content, baseVersion, null);
    }

    // 기기를 지정한 업로드 (두 기기 시나리오용)
    protected UploadResult uploadAs(String deviceId, String deviceName, String dir, String name, byte[] content,
                                    Integer baseVersion, Integer conflictWith) {
        MockMultipartFile file = new MockMultipartFile("file", name, "application/octet-stream", content);
        return fileService.uploadFile(USER_ID, FOLDER_ID, file, dir, baseVersion, null, conflictWith,
                deviceId, deviceName);
    }

    protected static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    // 압축이 잘 안 되는 텍스트(줄마다 무작위 영숫자 80자). 같은 줄을 반복한 본문은 gzip 스냅샷이 아주 작아져
    // 작은 수정도 스냅샷으로 저장되므로(누적 크기 규칙), DIFF를 기대하는 테스트는 이 본문을 쓴다
    protected static String randomText(long seed, int lines) {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
        java.util.Random random = new java.util.Random(seed);
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < lines; i++) {
            text.append("본문 ");
            for (int j = 0; j < 80; j++) {
                text.append(alphabet.charAt(random.nextInt(alphabet.length())));
            }
            text.append('\n');
        }
        return text.toString();
    }

    // 일반 텍스트 파일의 스냅샷 객체(.full.gz)를 테스트에서 만들고 풀 때 쓴다
    protected static byte[] gzip(byte[] content) {
        try {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            try (java.util.zip.GZIPOutputStream out = new java.util.zip.GZIPOutputStream(bos)) {
                out.write(content);
            }
            return bos.toByteArray();
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    protected static byte[] gunzip(byte[] gz) {
        try (java.util.zip.GZIPInputStream in = new java.util.zip.GZIPInputStream(new ByteArrayInputStream(gz))) {
            return in.readAllBytes();
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    protected UploadResult upload(String dir, String name, String text, Integer baseVersion) {
        return upload(dir, name, text.getBytes(StandardCharsets.UTF_8), baseVersion);
    }

    protected FileVersion version(Long fileId, int number) {
        return versions.stream()
                .filter(v -> v.getFileMeta().getId().equals(fileId) && v.getVersionNumber() == number)
                .findFirst().orElseThrow();
    }
}
