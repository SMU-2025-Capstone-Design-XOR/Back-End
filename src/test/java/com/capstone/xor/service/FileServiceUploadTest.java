package com.capstone.xor.service;

import com.amazonaws.services.s3.AmazonS3;
import com.capstone.xor.dto.UploadResult;
import com.capstone.xor.dto.UploadStatus;
import com.capstone.xor.entity.FileMeta;
import com.capstone.xor.entity.FileVersion;
import com.capstone.xor.entity.SyncFolder;
import com.capstone.xor.entity.User;
import com.capstone.xor.entity.VersionType;
import com.capstone.xor.exception.ConflictException;
import com.capstone.xor.repository.FileMetaRepository;
import com.capstone.xor.repository.FileVersionRepository;
import com.capstone.xor.repository.SyncFolderRepository;
import com.capstone.xor.repository.UserRepository;
import com.capstone.xor.util.FileUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.access.AccessDeniedException;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * FileService.uploadFile의 흐름 테스트 (docs/design.md 2.3).
 * S3와 리포지토리는 메모리로 대체하고 VersionCodec은 실제 구현을 쓴다. DB·AWS 없이 돈다.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class FileServiceUploadTest {

    private static final long USER_ID = 1L;
    private static final long FOLDER_ID = 10L;
    private static final String BASE = "users/1/sync-folders/10/";

    @Mock private AmazonS3 amazonS3;
    @Mock private SyncFolderRepository syncFolderRepository;
    @Mock private FileMetaRepository fileMetaRepository;
    @Mock private UserRepository userRepository;
    @Mock private FileVersionRepository fileVersionRepository;
    @Mock private FileUtil fileUtil;

    private FileService fileService;

    // 메모리 S3, 메모리 테이블
    private final Map<String, byte[]> s3 = new HashMap<>();
    private final List<FileMeta> files = new ArrayList<>();
    private final List<FileVersion> versions = new ArrayList<>();
    private final List<Path> workDirs = new ArrayList<>();
    private SyncFolder folder;

    @BeforeEach
    void setUp() {
        fileService = new FileService(amazonS3, syncFolderRepository, fileMetaRepository, userRepository,
                fileVersionRepository, fileUtil, new VersionCodec());

        User user = new User();
        user.setId(USER_ID);
        folder = new SyncFolder();
        folder.setId(FOLDER_ID);
        folder.setUser(user);
        folder.setFolderPath("/test/path");

        when(syncFolderRepository.findByIdForUpdate(FOLDER_ID)).thenReturn(Optional.of(folder));
        when(userRepository.getReferenceById(USER_ID)).thenReturn(user);

        when(fileMetaRepository.findBySyncFolderIdAndRelativePath(anyLong(), anyString())).thenAnswer(inv ->
                files.stream().filter(f -> f.getRelativePath().equals(inv.getArgument(1))).findFirst());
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

    private UploadResult upload(String dir, String name, byte[] content, Integer baseVersion) {
        MockMultipartFile file = new MockMultipartFile("file", name, "application/octet-stream", content);
        return fileService.uploadFile(USER_ID, FOLDER_ID, file, dir, baseVersion, null, null, "dev-1", "기기1");
    }

    private UploadResult upload(String dir, String name, String text, Integer baseVersion) {
        return upload(dir, name, text.getBytes(StandardCharsets.UTF_8), baseVersion);
    }

    private FileVersion version(Long fileId, int number) {
        return versions.stream()
                .filter(v -> v.getFileMeta().getId().equals(fileId) && v.getVersionNumber() == number)
                .findFirst().orElseThrow();
    }

    private static final String LONG_TEXT = "첫째 줄입니다. 충분히 긴 본문이어야 diff가 전체본보다 작습니다.\n".repeat(40);

    @Test
    void 새_파일은_v1_SNAPSHOT으로_저장된다() {
        UploadResult result = upload("docs", "a.txt", LONG_TEXT, 0);

        assertEquals(UploadStatus.CREATED, result.getStatus());
        assertEquals(1, result.getVersion());
        assertEquals("docs/a.txt", result.getRelativePath());
        assertEquals(1, result.getChangeSeq());
        assertEquals(VersionCodec.sha256Hex(LONG_TEXT.getBytes(StandardCharsets.UTF_8)), result.getHash());

        FileVersion v1 = version(result.getFileId(), 1);
        assertEquals(VersionType.SNAPSHOT, v1.getType());
        assertEquals(BASE + "docs/a.txt/versions/v1.full", v1.getS3Key());
        assertEquals(v1.getOriginalSize(), v1.getStoredSize());
        assertEquals("기기1", v1.getDeviceName());
        assertNull(v1.getContentHash());

        // 버전 객체와 latest가 모두 원본 그대로 저장된다
        assertArrayEquals(LONG_TEXT.getBytes(StandardCharsets.UTF_8), s3.get(v1.getS3Key()));
        assertArrayEquals(LONG_TEXT.getBytes(StandardCharsets.UTF_8), s3.get(BASE + "docs/a.txt/latest/a.txt"));
        assertEquals(BASE + "docs/a.txt/latest/a.txt", files.get(0).getS3Key());
        assertEquals("dev-1", files.get(0).getLastDeviceId());
    }

    @Test
    void 같은_내용을_다시_올리면_UNCHANGED이고_아무것도_저장하지_않는다() {
        UploadResult first = upload("", "a.txt", LONG_TEXT, null);
        int objects = s3.size();

        UploadResult second = upload("", "a.txt", LONG_TEXT, null);

        assertEquals(UploadStatus.UNCHANGED, second.getStatus());
        assertEquals(1, second.getVersion());
        assertEquals(first.getChangeSeq(), second.getChangeSeq());
        assertEquals(1, versions.size());
        assertEquals(objects, s3.size());
    }

    @Test
    void 텍스트_수정은_DIFF_번들_1개와_버전_1행으로_저장된다() throws Exception {
        UploadResult v1 = upload("", "a.txt", LONG_TEXT, 0);
        String edited = LONG_TEXT + "마지막에 한 줄 추가\n";
        UploadResult v2 = upload("", "a.txt", edited, 1);

        assertEquals(UploadStatus.UPDATED, v2.getStatus());
        assertEquals(2, v2.getVersion());
        assertEquals(2, v2.getChangeSeq());
        assertEquals(v1.getFileId(), v2.getFileId());

        assertEquals(2, versions.size()); // 버전당 1행
        FileVersion row = version(v2.getFileId(), 2);
        assertEquals(VersionType.DIFF, row.getType());
        assertEquals(BASE + "a.txt/versions/v2.diff.zip", row.getS3Key());
        assertTrue(row.getStoredSize() < row.getOriginalSize());
        assertEquals(s3.get(row.getS3Key()).length, row.getStoredSize());

        // latest는 새 전체본으로 교체된다
        assertArrayEquals(edited.getBytes(StandardCharsets.UTF_8), s3.get(BASE + "a.txt/latest/a.txt"));

        // 저장된 번들을 v1 전체본에 적용하면 v2가 나온다
        Path dir = Files.createTempDirectory("xor-test-verify-");
        workDirs.add(dir);
        Path base = Files.write(dir.resolve("base"), s3.get(BASE + "a.txt/versions/v1.full"));
        Path bundle = Files.write(dir.resolve("bundle.zip"), s3.get(row.getS3Key()));
        Path out = dir.resolve("out");
        new VersionCodec().applyBundle(base, bundle, out);
        assertEquals(v2.getHash(), VersionCodec.sha256Hex(out));
    }

    @Test
    void 하위_폴더의_같은_이름_파일은_서로_다른_파일이다() {
        UploadResult a = upload("a", "x.txt", LONG_TEXT, 0);
        UploadResult b = upload("b", "x.txt", LONG_TEXT + "다른 내용\n", 0);

        assertNotEquals(a.getFileId(), b.getFileId());
        assertEquals(UploadStatus.CREATED, b.getStatus());
        assertEquals(1, b.getVersion());
        assertEquals("a/x.txt", a.getRelativePath());
        assertEquals("b/x.txt", b.getRelativePath());

        // 한쪽을 고쳐도 다른 쪽 버전은 그대로다
        UploadResult a2 = upload("a", "x.txt", LONG_TEXT + "a만 수정\n", 1);
        assertEquals(2, a2.getVersion());
        assertEquals(1, files.stream().filter(f -> f.getRelativePath().equals("b/x.txt")).findFirst().orElseThrow().getCurrentVersion());
    }

    @Test
    void baseVersion이_서버_버전과_다르면_409이고_아무것도_바뀌지_않는다() {
        upload("", "a.txt", LONG_TEXT, 0);
        upload("", "a.txt", LONG_TEXT + "기기 A의 수정\n", 1); // 서버는 v2

        ConflictException e = assertThrows(ConflictException.class,
                () -> upload("", "a.txt", LONG_TEXT + "기기 B의 수정\n", 1)); // B는 아직 v1 기준

        assertNotNull(e.getCurrent());
        assertEquals(2, e.getCurrent().getVersion());
        assertEquals("a.txt", e.getCurrent().getRelativePath());
        assertEquals(2, versions.size());
        assertEquals(2, folder.getChangeSeq());

        // 새 파일(baseVersion=0)인데 같은 경로가 이미 있는 경우도 409
        assertThrows(ConflictException.class, () -> upload("", "a.txt", "전혀 다른 새 파일\n", 0));
    }

    @Test
    void baseVersion을_생략하면_검사_없이_받는다() {
        upload("", "a.txt", LONG_TEXT, null);
        UploadResult v2 = upload("", "a.txt", LONG_TEXT + "수정\n", null);
        assertEquals(UploadStatus.UPDATED, v2.getStatus());
        assertEquals(2, v2.getVersion());
    }

    @Test
    void conflictWith가_버전에_기록된다() {
        upload("", "a.txt", LONG_TEXT, 0);
        upload("", "a.txt", LONG_TEXT + "기기 A의 수정\n", 1);

        MockMultipartFile file = new MockMultipartFile("file", "a.txt", "text/plain",
                (LONG_TEXT + "기기 B의 수정\n").getBytes(StandardCharsets.UTF_8));
        UploadResult v3 = fileService.uploadFile(USER_ID, FOLDER_ID, file, "", 2, null, 2, "dev-2", "기기2");

        assertEquals(3, v3.getVersion());
        assertEquals(2, version(v3.getFileId(), 3).getConflictWith());
        assertNull(version(v3.getFileId(), 2).getConflictWith());
    }

    @Test
    void 미지원_확장자와_확장자_없는_텍스트도_업로드되고_DIFF로_저장된다() {
        for (String name : List.of("README.md", "server.log", "Makefile")) {
            UploadResult v1 = upload("", name, LONG_TEXT, 0);
            UploadResult v2 = upload("", name, LONG_TEXT + "수정\n", 1);
            assertEquals(UploadStatus.UPDATED, v2.getStatus(), name);
            assertEquals(VersionType.DIFF, version(v1.getFileId(), 2).getType(), name);
        }
    }

    @Test
    void 바이너리와_UTF8이_아닌_텍스트는_전체본으로_저장된다() {
        byte[] png1 = new byte[2048];
        byte[] png2 = new byte[2048];
        new Random(1).nextBytes(png1);
        new Random(2).nextBytes(png2);
        UploadResult p1 = upload("", "a.png", png1, 0);
        UploadResult p2 = upload("", "a.png", png2, 1);
        assertEquals(UploadStatus.UPDATED, p2.getStatus());
        FileVersion pv2 = version(p1.getFileId(), 2);
        assertEquals(VersionType.SNAPSHOT, pv2.getType());
        assertEquals(BASE + "a.png/versions/v2.full", pv2.getS3Key());
        assertArrayEquals(png2, s3.get(pv2.getS3Key()));

        Charset eucKr = Charset.forName("EUC-KR");
        UploadResult c1 = upload("", "a.csv", LONG_TEXT.getBytes(eucKr), 0);
        upload("", "a.csv", (LONG_TEXT + "수정\n").getBytes(eucKr), 1);
        assertEquals(VersionType.SNAPSHOT, version(c1.getFileId(), 2).getType());
    }

    @Test
    void 유형이_바뀌면_전체본으로_저장된다() {
        UploadResult v1 = upload("", "a.txt", LONG_TEXT, 0);
        byte[] binary = new byte[1024];
        new Random(3).nextBytes(binary);
        UploadResult v2 = upload("", "a.txt", binary, 1);

        assertEquals(UploadStatus.UPDATED, v2.getStatus());
        assertEquals(VersionType.SNAPSHOT, version(v1.getFileId(), 2).getType());
    }

    @Test
    void latest가_DB와_다르면_체인을_새로_시작한다() {
        UploadResult v1 = upload("", "a.txt", LONG_TEXT, 0);
        // 이전 업로드가 S3 쓰기와 DB 커밋 사이에 실패한 상황을 흉내 낸다
        s3.put(BASE + "a.txt/latest/a.txt", "DB에 기록되지 않은 내용".getBytes(StandardCharsets.UTF_8));

        upload("", "a.txt", LONG_TEXT + "수정\n", 1);

        assertEquals(VersionType.SNAPSHOT, version(v1.getFileId(), 2).getType());
    }

    @Test
    void 요청의_hash가_실제_내용과_다르면_거부한다() {
        MockMultipartFile file = new MockMultipartFile("file", "a.txt", "text/plain", "abc".getBytes(StandardCharsets.UTF_8));
        assertThrows(IllegalArgumentException.class, () -> fileService.uploadFile(
                USER_ID, FOLDER_ID, file, "", 0, "0".repeat(64), null, null, null));
        assertTrue(files.isEmpty());
        assertTrue(s3.isEmpty());
    }

    @Test
    void 잘못된_경로는_거부한다() {
        assertThrows(IllegalArgumentException.class, () -> upload("../secret", "a.txt", "x", 0));
        assertThrows(IllegalArgumentException.class, () -> upload("a//b", "a.txt", "x", 0));
        assertTrue(s3.isEmpty());
    }

    @Test
    void 다른_사용자의_폴더에는_올릴_수_없다() {
        MockMultipartFile file = new MockMultipartFile("file", "a.txt", "text/plain", "abc".getBytes(StandardCharsets.UTF_8));
        assertThrows(AccessDeniedException.class, () -> fileService.uploadFile(
                2L, FOLDER_ID, file, "", 0, null, null, null, null));
        assertTrue(s3.isEmpty());
    }

    @Test
    void 요청별_임시_디렉터리는_끝나면_지워진다() {
        upload("", "a.txt", LONG_TEXT, 0);
        upload("", "a.txt", LONG_TEXT + "수정\n", 1);
        assertEquals(2, workDirs.size());
        assertTrue(workDirs.stream().noneMatch(Files::exists));
    }
}
