package com.capstone.xor.service;

import com.amazonaws.services.s3.AmazonS3;
import com.capstone.xor.dto.UploadResult;
import com.capstone.xor.entity.FileVersion;
import com.capstone.xor.entity.VersionType;
import com.capstone.xor.repository.FileMetaRepository;
import com.capstone.xor.repository.FileVersionRepository;
import com.capstone.xor.repository.SyncFolderRepository;
import com.capstone.xor.repository.UserRepository;
import com.capstone.xor.util.FileUtil;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.support.ResourcePropertySource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * 스냅샷 규칙 테스트 (docs/design.md 2.4).
 *   규칙 1: 마지막 스냅샷 이후 DIFF가 K-1개 쌓이면 SNAPSHOT (K = xor.snapshot.interval)
 *   규칙 2: 마지막 스냅샷 이후 DIFF의 storedSize 합 + 이번 번들 크기 >= 이 버전을 스냅샷으로 저장할 때의 크기면 SNAPSHOT
 *           (스냅샷 크기 = 일반 텍스트 파일은 gzip한 크기, 그 밖에는 원본 크기)
 */
class SnapshotRuleTest extends InMemoryStorageTestBase {

    private static final String LINE = "스냅샷 규칙 테스트용 본문입니다. 작은 수정의 diff가 전체본보다 훨씬 작도록 길게 씁니다.\n";

    // 한 줄씩 덧붙이는 작은 수정으로 n개 버전을 올린다 (index 0 = v1)
    private List<byte[]> uploadSmallEdits(String name, int count) {
        List<byte[]> contents = new ArrayList<>();
        StringBuilder text = new StringBuilder(randomText(11, 200));
        for (int v = 1; v <= count; v++) {
            text.append(v).append("번째 수정\n");
            byte[] content = text.toString().getBytes(StandardCharsets.UTF_8);
            contents.add(content);
            assertEquals(v, upload("", name, content, v - 1).getVersion());
        }
        return contents;
    }

    private Long fileId() {
        return files.get(0).getId();
    }

    private List<Integer> snapshotVersions(Long fileId) {
        return versions.stream()
                .filter(v -> v.getFileMeta().getId().equals(fileId) && v.getType() == VersionType.SNAPSHOT)
                .map(FileVersion::getVersionNumber)
                .sorted()
                .toList();
    }

    private void assertRestores(Long fileId, int version, byte[] expected) throws Exception {
        DiffService.RestoredFile restored = diffService.restoreFileToVersion(fileId, version);
        assertEquals(VersionCodec.sha256Hex(expected), VersionCodec.sha256Hex(restored.file()), "v" + version);
        assertArrayEquals(expected, Files.readAllBytes(restored.file()), "v" + version);
    }

    // 압축이 거의 안 되는 무작위 텍스트 줄 (UTF-8 텍스트라 diff 대상이다)
    private static List<String> randomLines(Random random, int count) {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            StringBuilder line = new StringBuilder();
            for (int j = 0; j < 80; j++) {
                line.append(alphabet.charAt(random.nextInt(alphabet.length())));
            }
            lines.add(line.toString());
        }
        return lines;
    }

    private static byte[] join(List<String> lines) {
        return (String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    // ---------- 규칙 1: 주기 K ----------

    @Test
    void K가_5면_12버전_중_v1_v6_v11만_SNAPSHOT이고_모든_버전이_복원된다() throws Exception {
        List<byte[]> contents = uploadSmallEdits("a.txt", 12);

        assertEquals(List.of(1, 6, 11), snapshotVersions(fileId()));
        for (int v = 1; v <= 12; v++) {
            FileVersion row = version(fileId(), v);
            if (row.getType() == VersionType.SNAPSHOT) {
                // 일반 텍스트 파일의 스냅샷은 gzip으로 저장된다
                assertEquals(BASE + "a.txt/versions/v" + v + ".full.gz", row.getS3Key());
                assertEquals(s3.get(row.getS3Key()).length, row.getStoredSize());
                assertArrayEquals(contents.get(v - 1), gunzip(s3.get(row.getS3Key())));
            } else {
                assertEquals(BASE + "a.txt/versions/v" + v + ".diff.zip", row.getS3Key());
                assertTrue(row.getStoredSize() < row.getOriginalSize());
            }
            assertEquals(VersionCodec.sha256Hex(contents.get(v - 1)), row.getHash());
        }
        // latest는 언제나 최신 전체본
        assertArrayEquals(contents.get(11), s3.get(BASE + "a.txt/latest/a.txt"));

        for (int v = 1; v <= 12; v++) {
            assertRestores(fileId(), v, contents.get(v - 1));
        }
    }

    @Test
    void 복원은_대상_버전_이하의_가장_가까운_스냅샷에서_시작한다() throws Exception {
        List<byte[]> contents = uploadSmallEdits("a.txt", 12);

        // v6 스냅샷보다 앞선 객체를 모두 없애도 v6 이후는 복원된다 (v1부터 다시 쌓지 않는다)
        for (int v = 1; v <= 5; v++) {
            s3.remove(version(fileId(), v).getS3Key());
        }
        for (int v = 6; v <= 12; v++) {
            assertRestores(fileId(), v, contents.get(v - 1));
        }
        assertThrows(IllegalStateException.class, () -> diffService.restoreFileToVersion(fileId(), 5));

        // v11 스냅샷이 있으므로 v7~v10 번들이 없어도 v11, v12는 복원된다
        for (int v = 7; v <= 10; v++) {
            s3.remove(version(fileId(), v).getS3Key());
        }
        assertRestores(fileId(), 11, contents.get(10));
        assertRestores(fileId(), 12, contents.get(11));
        assertThrows(IllegalStateException.class, () -> diffService.restoreFileToVersion(fileId(), 10));
    }

    @Test
    void K_값에_따라_스냅샷_위치가_달라진다() {
        setSnapshotInterval(3);
        uploadSmallEdits("k3.txt", 8);
        assertEquals(List.of(1, 4, 7), snapshotVersions(files.get(0).getId()));

        setSnapshotInterval(1); // 매 버전 전체본
        uploadSmallEdits("k1.txt", 4);
        assertEquals(List.of(1, 2, 3, 4), snapshotVersions(files.get(1).getId()));

        setSnapshotInterval(2);
        uploadSmallEdits("k2.txt", 5);
        assertEquals(List.of(1, 3, 5), snapshotVersions(files.get(2).getId()));

        setSnapshotInterval(0); // 주기 규칙 끔: 작은 수정만 이어지면 v1만 전체본
        uploadSmallEdits("k0.txt", 12);
        assertEquals(List.of(1), snapshotVersions(files.get(3).getId()));
    }

    @Test
    void 다른_이유로_생긴_스냅샷부터_K를_다시_센다() {
        List<byte[]> contents = uploadSmallEdits("a.txt", 3); // v1 S, v2 D, v3 D
        // v4: 유형이 바뀌어(바이너리) 전체본이 된다
        byte[] binary = new byte[4096];
        new Random(7).nextBytes(binary);
        upload("", "a.txt", binary, 3);
        // v5: 다시 텍스트 (이전 본이 바이너리라 전체본)
        upload("", "a.txt", contents.get(2), 4);
        // v6~v9는 DIFF, v10이 다음 주기 스냅샷
        StringBuilder text = new StringBuilder(new String(contents.get(2), StandardCharsets.UTF_8));
        for (int v = 6; v <= 10; v++) {
            text.append(v).append("번째 수정\n");
            upload("", "a.txt", text.toString(), v - 1);
        }

        assertEquals(List.of(1, 4, 5, 10), snapshotVersions(fileId()));
    }

    @Test
    void 충돌을_거친_버전도_일반_규칙을_따른다() {
        String base = randomText(14, 200);
        UploadResult v1 = upload("", "a.txt", base, 0);
        upload("", "a.txt", base + "기기 A의 수정\n", 1);

        // 충돌 해결 업로드(conflictWith=2)라고 해서 전체본으로 강제되지 않는다
        MockMultipartFile file = new MockMultipartFile("file", "a.txt", "text/plain",
                (base + "기기 B의 수정\n").getBytes(StandardCharsets.UTF_8));
        fileService.uploadFile(USER_ID, FOLDER_ID, file, "", 2, null, 2, "dev-2", "기기2");

        FileVersion v3 = version(v1.getFileId(), 3);
        assertEquals(2, v3.getConflictWith());
        assertEquals(VersionType.DIFF, v3.getType());

        // 주기에 걸리면 충돌 버전도 전체본이 된다
        setSnapshotInterval(3);
        MockMultipartFile again = new MockMultipartFile("file", "a.txt", "text/plain",
                (base + "기기 A의 재수정\n").getBytes(StandardCharsets.UTF_8));
        fileService.uploadFile(USER_ID, FOLDER_ID, again, "", 3, null, 3, "dev-1", "기기1");
        FileVersion v4 = version(v1.getFileId(), 4);
        assertEquals(3, v4.getConflictWith());
        assertEquals(VersionType.SNAPSHOT, v4.getType());
    }

    // ---------- 규칙 2: 누적 크기 ----------

    @Test
    void 거의_전부_다시_쓴_파일은_K에_도달하기_전에_SNAPSHOT이_된다() throws Exception {
        // T7: 압축이 안 되는 내용으로 통째로 바꾸면 번들이 원본보다 작지 않다
        byte[] first = join(randomLines(new Random(1), 100));
        byte[] second = join(randomLines(new Random(2), 100));
        UploadResult v1 = upload("", "rewrite.txt", first, 0);
        upload("", "rewrite.txt", second, 1);

        assertEquals(VersionType.SNAPSHOT, version(v1.getFileId(), 2).getType());
        assertRestores(v1.getFileId(), 1, first);
        assertRestores(v1.getFileId(), 2, second);
    }

    @Test
    void 큰_수정이_쌓여_diff_합계가_원본_크기_이상이_되면_SNAPSHOT이_된다() throws Exception {
        Random random = new Random(42);
        List<String> lines = randomLines(random, 100);
        List<byte[]> contents = new ArrayList<>();
        contents.add(join(lines));
        UploadResult v1 = upload("", "big-edits.txt", contents.get(0), 0);
        Long id = v1.getFileId();

        // 매 버전마다 서로 다른 구간의 40줄(40%)을 새 내용으로 바꾼다.
        // 번들 하나는 원본보다 작지만(DIFF), 두 개가 쌓이면 원본 크기를 넘는다
        int snapshotAt = -1;
        for (int v = 2; v <= 4; v++) {
            List<String> replacement = randomLines(random, 40);
            int from = (v - 2) * 30;
            for (int i = 0; i < 40; i++) {
                lines.set(from + i, replacement.get(i));
            }
            contents.add(join(lines));
            upload("", "big-edits.txt", contents.get(v - 1), v - 1);

            FileVersion row = version(id, v);
            if (row.getType() == VersionType.SNAPSHOT) {
                snapshotAt = v;
                break;
            }
            // DIFF로 남았다면 누적 합계가 아직 원본보다 작아야 한다
            long chain = 0;
            for (int i = 2; i <= v; i++) {
                chain += version(id, i).getStoredSize();
            }
            assertTrue(chain < row.getOriginalSize(), "v" + v + " 누적 " + chain + " / 원본 " + row.getOriginalSize());
        }

        assertEquals(VersionType.DIFF, version(id, 2).getType(), "수정 한 번은 DIFF로 저장된다");
        assertTrue(snapshotAt == 3 || snapshotAt == 4, "K=5(v6)보다 먼저 SNAPSHOT이 되어야 한다: " + snapshotAt);

        // 스냅샷으로 체인이 새로 시작된다: 다음의 작은 수정은 다시 DIFF
        lines.add("작은 수정 한 줄");
        contents.add(join(lines));
        upload("", "big-edits.txt", contents.get(contents.size() - 1), snapshotAt);
        assertEquals(VersionType.DIFF, version(id, snapshotAt + 1).getType());

        for (int v = 1; v <= contents.size(); v++) {
            assertRestores(id, v, contents.get(v - 1));
        }
    }

    @Test
    void 누적_크기_규칙은_주기_규칙을_꺼도_동작한다() {
        setSnapshotInterval(0);
        byte[] first = join(randomLines(new Random(3), 100));
        byte[] second = join(randomLines(new Random(4), 100));
        UploadResult v1 = upload("", "rewrite.txt", first, 0);
        upload("", "rewrite.txt", second, 1);
        assertEquals(VersionType.SNAPSHOT, version(v1.getFileId(), 2).getType());
    }

    // ---------- K는 설정에서 읽는다 ----------

    private static int snapshotIntervalWith(Map<String, Object> properties) throws Exception {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            Map<String, Object> all = new HashMap<>(properties);
            all.putIfAbsent("cloud.aws.s3.bucket", "test-bucket");
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", all));
            context.registerBean(AmazonS3.class, () -> mock(AmazonS3.class));
            context.registerBean(SyncFolderRepository.class, () -> mock(SyncFolderRepository.class));
            context.registerBean(FileMetaRepository.class, () -> mock(FileMetaRepository.class));
            context.registerBean(UserRepository.class, () -> mock(UserRepository.class));
            context.registerBean(FileVersionRepository.class, () -> mock(FileVersionRepository.class));
            context.registerBean(FileUtil.class, () -> mock(FileUtil.class));
            context.registerBean(VersionCodec.class);
            context.registerBean(FileService.class);
            context.refresh();
            Object value = ReflectionTestUtils.getField(context.getBean(FileService.class), "snapshotInterval");
            assertNotNull(value);
            return (int) value;
        }
    }

    @Test
    void K는_xor_snapshot_interval_설정에서_읽는다() throws Exception {
        assertEquals(3, snapshotIntervalWith(Map.of("xor.snapshot.interval", "3")));
        assertEquals(10, snapshotIntervalWith(Map.of("xor.snapshot.interval", "10")));
        // 설정이 없으면 기본값 5
        assertEquals(5, snapshotIntervalWith(Map.of()));
    }

    @Test
    void 배포_설정_파일의_K는_5다() throws Exception {
        ResourcePropertySource source = new ResourcePropertySource("classpath:application.properties");
        Object configured = source.getProperty("xor.snapshot.interval");
        assertNotNull(configured, "application.properties에 xor.snapshot.interval이 있어야 한다");
        assertEquals(5, snapshotIntervalWith(Map.of("xor.snapshot.interval", configured)));
    }
}
