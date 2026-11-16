package com.capstone.xor.service;

import com.capstone.xor.dto.UploadResult;
import com.capstone.xor.entity.FileVersion;
import com.capstone.xor.entity.VersionType;
import com.capstone.xor.exception.ResourceNotFoundException;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * DiffService.restoreFileToVersion 테스트 (docs/design.md 2.4 복원).
 * 실제 업로드 흐름으로 버전을 쌓은 뒤 복원한다. 틀린 파일을 돌려주느니 실패해야 한다.
 */
class DiffServiceRestoreTest extends InMemoryStorageTestBase {

    private static final String LINE = "복원 테스트용 본문입니다. diff가 전체본보다 충분히 작도록 길게 씁니다.\n";

    // 매 버전마다 한 줄씩 덧붙인 텍스트 n개를 올리고 내용 목록을 돌려준다 (index 0 = v1)
    private List<byte[]> uploadTextVersions(String name, int count) {
        List<byte[]> contents = new ArrayList<>();
        StringBuilder text = new StringBuilder(randomText(12, 60));
        for (int v = 1; v <= count; v++) {
            text.append(v).append("번째 수정\n");
            byte[] content = text.toString().getBytes(StandardCharsets.UTF_8);
            contents.add(content);
            upload("", name, content, v - 1);
        }
        return contents;
    }

    private Long fileId() {
        return files.get(0).getId();
    }

    @Test
    void 모든_버전이_업로드한_원본과_같은_해시로_복원된다() throws Exception {
        List<byte[]> contents = uploadTextVersions("a.txt", 4);
        assertEquals(VersionType.DIFF, version(fileId(), 4).getType());

        for (int v = 1; v <= 4; v++) {
            DiffService.RestoredFile restored = diffService.restoreFileToVersion(fileId(), v);
            assertArrayEquals(contents.get(v - 1), Files.readAllBytes(restored.file()), "v" + v);
        }
    }

    @Test
    void 복원본은_요청_전용_임시_디렉터리에_있고_정리하면_남는_것이_없다() throws Exception {
        uploadTextVersions("a.txt", 3);
        int before = workDirs.size();

        DiffService.RestoredFile first = diffService.restoreFileToVersion(fileId(), 3);
        DiffService.RestoredFile second = diffService.restoreFileToVersion(fileId(), 3);

        // 동시 복원이 서로 덮어쓰지 않도록 요청마다 다른 디렉터리를 쓴다
        assertEquals(before + 2, workDirs.size());
        assertNotEquals(first.workDir(), second.workDir());
        assertTrue(first.file().startsWith(first.workDir()));
        // 중간 산출물(스냅샷 사본, 번들)은 남기지 않고 복원본만 있다
        try (var entries = Files.list(first.workDir())) {
            assertEquals(List.of(first.file()), entries.toList());
        }

        fileUtil.deleteWorkDir(first.workDir());
        fileUtil.deleteWorkDir(second.workDir());
        assertFalse(Files.exists(first.workDir()));
        assertFalse(Files.exists(second.workDir()));
    }

    @Test
    void 바이너리와_빈_파일도_복원된다() throws Exception {
        byte[] png1 = new byte[4096];
        byte[] png2 = new byte[4096];
        new Random(1).nextBytes(png1);
        new Random(2).nextBytes(png2);
        UploadResult p = upload("", "a.png", png1, 0);
        upload("", "a.png", png2, 1);
        assertArrayEquals(png1, Files.readAllBytes(diffService.restoreFileToVersion(p.getFileId(), 1).file()));
        assertArrayEquals(png2, Files.readAllBytes(diffService.restoreFileToVersion(p.getFileId(), 2).file()));

        UploadResult e = upload("", "empty.txt", new byte[0], 0);
        upload("", "empty.txt", "내용 추가\n", 1);
        upload("", "empty.txt", new byte[0], 2);
        assertEquals(0, Files.size(diffService.restoreFileToVersion(e.getFileId(), 1).file()));
        assertEquals(0, Files.size(diffService.restoreFileToVersion(e.getFileId(), 3).file()));
    }

    @Test
    void 없는_버전은_404다() {
        uploadTextVersions("a.txt", 2);
        assertThrows(ResourceNotFoundException.class, () -> diffService.restoreFileToVersion(fileId(), 3));
        assertThrows(ResourceNotFoundException.class, () -> diffService.restoreFileToVersion(fileId(), 0));
    }

    @Test
    void 중간_번들이_없으면_그_이후_버전은_복원에_실패한다() throws Exception {
        List<byte[]> contents = uploadTextVersions("a.txt", 4);
        s3.remove(version(fileId(), 3).getS3Key());

        // 누락된 번들을 지나야 하는 버전은 파일을 돌려주지 않는다
        assertThrows(IllegalStateException.class, () -> diffService.restoreFileToVersion(fileId(), 3));
        assertThrows(IllegalStateException.class, () -> diffService.restoreFileToVersion(fileId(), 4));
        // 그 앞 버전은 영향이 없다
        assertArrayEquals(contents.get(1), Files.readAllBytes(diffService.restoreFileToVersion(fileId(), 2).file()));
    }

    @Test
    void 스냅샷_객체가_없으면_복원에_실패한다() {
        uploadTextVersions("a.txt", 2);
        s3.remove(version(fileId(), 1).getS3Key());
        assertThrows(IllegalStateException.class, () -> diffService.restoreFileToVersion(fileId(), 2));
    }

    @Test
    void 번들이_깨졌으면_복원에_실패한다() {
        uploadTextVersions("a.txt", 3);
        s3.put(version(fileId(), 2).getS3Key(), "zip이 아닌 내용".getBytes(StandardCharsets.UTF_8));

        assertThrows(IllegalStateException.class, () -> diffService.restoreFileToVersion(fileId(), 2));
        assertThrows(IllegalStateException.class, () -> diffService.restoreFileToVersion(fileId(), 3));
    }

    @Test
    void 다른_내용의_번들로_바뀌었으면_해시_불일치로_실패한다() throws Exception {
        // 같은 v1에서 갈라진 두 파일. b의 v2 번들은 a의 v1에도 적용은 되지만 결과가 a의 v2와 다르다
        String base = randomText(15, 60);
        UploadResult a = upload("", "a.txt", base, 0);
        upload("", "a.txt", base + "a의 수정\n", 1);
        UploadResult b = upload("", "b.txt", base, 0);
        upload("", "b.txt", base + "b의 수정\n", 1);
        FileVersion a2 = version(a.getFileId(), 2);
        FileVersion b2 = version(b.getFileId(), 2);
        assertEquals(VersionType.DIFF, a2.getType());
        assertEquals(VersionType.DIFF, b2.getType());

        s3.put(a2.getS3Key(), s3.get(b2.getS3Key()));

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> diffService.restoreFileToVersion(a.getFileId(), 2));
        assertTrue(e.getMessage().contains("복원 검증 실패"), e.getMessage());
    }

    @Test
    void 스냅샷_내용이_바뀌었으면_해시_불일치로_실패한다() {
        uploadTextVersions("a.txt", 1);
        // 텍스트 스냅샷은 gzip으로 저장되므로, 풀리기는 하지만 내용이 다른 객체로 바꿔 놓는다
        s3.put(version(fileId(), 1).getS3Key(), gzip("변조된 전체본".getBytes(StandardCharsets.UTF_8)));

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> diffService.restoreFileToVersion(fileId(), 1));
        assertTrue(e.getMessage().contains("복원 검증 실패"), e.getMessage());
    }

    @Test
    void 복원에_실패하면_임시_디렉터리를_남기지_않는다() {
        uploadTextVersions("a.txt", 3);
        s3.remove(version(fileId(), 2).getS3Key());
        int before = workDirs.size();

        assertThrows(IllegalStateException.class, () -> diffService.restoreFileToVersion(fileId(), 3));

        assertEquals(before + 1, workDirs.size());
        Path failed = workDirs.get(workDirs.size() - 1);
        assertFalse(Files.exists(failed));
    }
}
