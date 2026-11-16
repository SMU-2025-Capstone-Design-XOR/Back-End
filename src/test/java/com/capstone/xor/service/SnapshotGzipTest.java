package com.capstone.xor.service;

import com.capstone.xor.dto.UploadResult;
import com.capstone.xor.entity.FileVersion;
import com.capstone.xor.entity.VersionType;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 스냅샷 압축 테스트 (docs/design.md 2.3).
 * 일반 텍스트 파일의 스냅샷만 gzip으로 저장하고(작아질 때만), 문서 파일과 바이너리는 그대로 둔다.
 * latest 사본은 언제나 원본 그대로다.
 */
class SnapshotGzipTest extends InMemoryStorageTestBase {

    private static final String LINE = "스냅샷 압축 테스트용 본문입니다. 같은 줄이 반복되므로 gzip으로 잘 줄어듭니다.\n";
    // 압축이 덜 되는 본문: 작은 수정이 DIFF로 남는다
    private static final String BODY = randomText(22, 50);


    private byte[] restore(Long fileId, int version) throws Exception {
        return Files.readAllBytes(diffService.restoreFileToVersion(fileId, version).file());
    }

    @Test
    void 텍스트_스냅샷은_gzip으로_저장되고_바이트_동일하게_복원된다() throws Exception {
        byte[] content = utf8(LINE.repeat(80));
        UploadResult result = upload("docs", "a.txt", content, 0);

        FileVersion v1 = version(result.getFileId(), 1);
        assertEquals(VersionType.SNAPSHOT, v1.getType());
        assertEquals(BASE + "docs/a.txt/versions/v1.full.gz", v1.getS3Key());
        // hash와 originalSize는 원본 기준, storedSize는 실제 저장된(압축된) 크기
        assertEquals(VersionCodec.sha256Hex(content), v1.getHash());
        assertEquals(content.length, v1.getOriginalSize());
        assertEquals(s3.get(v1.getS3Key()).length, v1.getStoredSize());
        assertTrue(v1.getStoredSize() < v1.getOriginalSize());
        assertArrayEquals(content, gunzip(s3.get(v1.getS3Key())));
        assertNull(s3.get(BASE + "docs/a.txt/versions/v1.full"));

        // latest는 압축하지 않는다
        assertArrayEquals(content, s3.get(BASE + "docs/a.txt/latest/a.txt"));

        assertArrayEquals(content, restore(result.getFileId(), 1));
    }

    @Test
    void 확장자가_없거나_낯선_텍스트도_내용이_UTF8이면_압축된다() {
        for (String name : List.of("Makefile", "server.log", "data.csv")) {
            UploadResult result = upload("", name, utf8(LINE.repeat(40)), 0);
            assertTrue(version(result.getFileId(), 1).getS3Key().endsWith(".full.gz"), name);
        }
    }

    @Test
    void 압축해도_줄지_않는_텍스트는_그대로_저장된다() throws Exception {
        // gzip 머리말·꼬리말(약 20바이트)보다 작은 내용은 압축하면 오히려 커진다
        byte[] tiny = utf8("가나다");
        UploadResult result = upload("", "tiny.txt", tiny, 0);

        FileVersion v1 = version(result.getFileId(), 1);
        assertEquals(BASE + "tiny.txt/versions/v1.full", v1.getS3Key());
        assertEquals(tiny.length, v1.getStoredSize());
        assertArrayEquals(tiny, s3.get(v1.getS3Key()));
        assertArrayEquals(tiny, restore(result.getFileId(), 1));

        // 빈 파일도 마찬가지
        UploadResult empty = upload("", "empty.txt", new byte[0], 0);
        assertEquals(BASE + "empty.txt/versions/v1.full", version(empty.getFileId(), 1).getS3Key());
        assertArrayEquals(new byte[0], restore(empty.getFileId(), 1));
    }

    @Test
    void 바이너리_스냅샷은_압축하지_않는다() throws Exception {
        // 0으로 찬 바이너리는 gzip으로 크게 줄지만, 텍스트가 아니므로 대상이 아니다
        byte[] binary = new byte[4096];
        binary[0] = (byte) 0xFF;
        binary[1] = (byte) 0xFE;
        UploadResult result = upload("", "a.bin", binary, 0);

        FileVersion v1 = version(result.getFileId(), 1);
        assertEquals(BASE + "a.bin/versions/v1.full", v1.getS3Key());
        assertEquals(binary.length, v1.getStoredSize());
        assertArrayEquals(binary, s3.get(v1.getS3Key()));
        assertArrayEquals(binary, restore(result.getFileId(), 1));
    }

    @Test
    void 문서_파일_스냅샷은_압축하지_않는다() throws Exception {
        Map<String, byte[]> parts = new LinkedHashMap<>();
        parts.put("[Content_Types].xml", utf8("<?xml version=\"1.0\"?><Types/>"));
        parts.put("_rels/.rels", utf8("<?xml version=\"1.0\"?><Relationships/>"));
        parts.put("word/document.xml", utf8("<?xml version=\"1.0\"?><w:document><w:body>"
                + "<w:p>문단</w:p>".repeat(50) + "</w:body></w:document>"));
        Path dir = Files.createTempDirectory("xor-test-gzip-");
        workDirs.add(dir);
        Path docx = dir.resolve("a.docx");
        new VersionCodec().writeZip(docx, parts);
        byte[] content = Files.readAllBytes(docx);

        UploadResult result = upload("", "a.docx", content, 0);

        FileVersion v1 = version(result.getFileId(), 1);
        assertNotNull(v1.getContentHash()); // 문서 파일로 판정됐다
        assertEquals(BASE + "a.docx/versions/v1.full", v1.getS3Key());
        assertEquals(content.length, v1.getStoredSize());
        assertArrayEquals(content, s3.get(v1.getS3Key()));
        assertArrayEquals(content, restore(result.getFileId(), 1));
    }

    @Test
    void 압축된_스냅샷_뒤의_DIFF_체인과_다음_스냅샷이_모두_복원된다() throws Exception {
        List<byte[]> contents = new ArrayList<>();
        StringBuilder text = new StringBuilder(randomText(21, 60));
        for (int v = 1; v <= 7; v++) {
            text.append(v).append("번째 수정\n");
            contents.add(utf8(text.toString()));
            upload("", "a.txt", contents.get(v - 1), v - 1);
        }
        Long id = files.get(0).getId();

        // K=5: v1, v6이 스냅샷(압축), 나머지는 DIFF
        for (int v = 1; v <= 7; v++) {
            FileVersion row = version(id, v);
            if (v == 1 || v == 6) {
                assertEquals(VersionType.SNAPSHOT, row.getType(), "v" + v);
                assertTrue(row.getS3Key().endsWith("/versions/v" + v + ".full.gz"), "v" + v);
            } else {
                assertEquals(VersionType.DIFF, row.getType(), "v" + v);
                assertTrue(row.getS3Key().endsWith("/versions/v" + v + ".diff.zip"), "v" + v);
            }
            assertArrayEquals(contents.get(v - 1), restore(id, v), "v" + v);
        }
        // latest는 마지막 버전의 원본
        assertArrayEquals(contents.get(6), s3.get(BASE + "a.txt/latest/a.txt"));
    }

    @Test
    void 되살린_파일과_충돌_버전의_스냅샷도_같은_방식으로_저장된다() throws Exception {
        byte[] first = utf8(BODY);
        UploadResult v1 = upload("", "a.txt", first, 0);
        fileService.deleteFile(USER_ID, FOLDER_ID, v1.getFileId(), 1, "dev-1");

        // 삭제된 경로에 다시 올리면 같은 파일의 v2가 스냅샷으로 저장된다
        byte[] revived = utf8(BODY + "되살림\n");
        upload("", "a.txt", revived, 0);
        FileVersion v2 = version(v1.getFileId(), 2);
        assertEquals(VersionType.SNAPSHOT, v2.getType());
        assertTrue(v2.getS3Key().endsWith("/versions/v2.full.gz"));
        assertArrayEquals(revived, restore(v1.getFileId(), 2));

        // 충돌을 거친 버전이 주기 스냅샷 자리에 오면 압축된 스냅샷이 된다
        setSnapshotInterval(2);
        byte[] merged = utf8(BODY + "되살림\n충돌 뒤 올림\n");
        uploadAs("dev-2", "기기2", "", "a.txt", merged, 2, 2);
        FileVersion v3 = version(v1.getFileId(), 3);
        assertEquals(2, v3.getConflictWith());
        assertEquals(VersionType.DIFF, v3.getType());
        byte[] again = utf8(BODY + "되살림\n충돌 뒤 올림\n한 번 더\n");
        uploadAs("dev-1", "기기1", "", "a.txt", again, 3, 3);
        FileVersion v4 = version(v1.getFileId(), 4);
        assertEquals(VersionType.SNAPSHOT, v4.getType());
        assertTrue(v4.getS3Key().endsWith("/versions/v4.full.gz"));
        assertArrayEquals(again, restore(v1.getFileId(), 4));
        assertArrayEquals(merged, restore(v1.getFileId(), 3));
    }

    @Test
    void 압축된_스냅샷_객체가_깨져_있으면_틀린_파일을_주지_않고_실패한다() {
        UploadResult result = upload("", "a.txt", utf8(LINE.repeat(40)), 0);
        FileVersion v1 = version(result.getFileId(), 1);

        byte[] broken = new byte[64];
        new Random(7).nextBytes(broken);
        s3.put(v1.getS3Key(), broken);
        assertThrows(IllegalStateException.class, () -> diffService.restoreFileToVersion(result.getFileId(), 1));

        // 풀리기는 하지만 내용이 다른 경우는 해시 검증에서 걸린다
        s3.put(v1.getS3Key(), gzip("다른 내용".getBytes(StandardCharsets.UTF_8)));
        assertThrows(IllegalStateException.class, () -> diffService.restoreFileToVersion(result.getFileId(), 1));
    }

    // ---------- 누적 크기 규칙의 비교 대상은 스냅샷의 실제 저장 크기 ----------

    @Test
    void 변경분이_원본보다_작아도_gzip_스냅샷보다_작지_않으면_스냅샷으로_저장된다() throws Exception {
        // 같은 줄이 반복되는 본문은 gzip 스냅샷이 수백 바이트다. 한 줄을 덧붙인 변경분 묶음(zip)은
        // 원본(약 9KB)보다는 훨씬 작지만 gzip 스냅샷보다는 크다
        byte[] first = utf8(LINE.repeat(80));
        byte[] second = utf8(LINE.repeat(80) + "한 줄 추가\n");
        UploadResult v1 = upload("", "a.txt", first, 0);
        upload("", "a.txt", second, 1);

        FileVersion row = version(v1.getFileId(), 2);
        assertEquals(VersionType.SNAPSHOT, row.getType());
        assertTrue(row.getS3Key().endsWith("/versions/v2.full.gz"));
        assertTrue(row.getStoredSize() < row.getOriginalSize() / 10);
        assertArrayEquals(first, restore(v1.getFileId(), 1));
        assertArrayEquals(second, restore(v1.getFileId(), 2));
    }

    @Test
    void 변경분이_gzip_스냅샷보다_작으면_변경분으로_저장된다() throws Exception {
        String base = randomText(31, 60);
        UploadResult v1 = upload("", "a.txt", utf8(base), 0);
        upload("", "a.txt", utf8(base + "한 줄 추가\n"), 1);

        FileVersion snapshot = version(v1.getFileId(), 1);
        FileVersion row = version(v1.getFileId(), 2);
        assertEquals(VersionType.DIFF, row.getType());
        assertTrue(row.getStoredSize() < snapshot.getStoredSize());
        assertArrayEquals(utf8(base + "한 줄 추가\n"), restore(v1.getFileId(), 2));
    }

    @Test
    void 쌓인_변경분의_합이_gzip_스냅샷_크기에_이르면_스냅샷으로_바뀐다() throws Exception {
        setSnapshotInterval(0); // 주기 규칙을 꺼서 누적 크기 규칙만 본다
        StringBuilder text = new StringBuilder(randomText(32, 30));
        List<byte[]> contents = new ArrayList<>();
        contents.add(utf8(text.toString()));
        UploadResult v1 = upload("", "a.txt", contents.get(0), 0);
        Long id = v1.getFileId();

        int snapshotAt = -1;
        for (int v = 2; v <= 30 && snapshotAt < 0; v++) {
            text.append(randomText(100 + v, 2));
            contents.add(utf8(text.toString()));
            upload("", "a.txt", contents.get(v - 1), v - 1);
            FileVersion row = version(id, v);
            if (row.getType() == VersionType.SNAPSHOT) {
                snapshotAt = v;
                // 이 시점의 원본은 쌓인 변경분보다 훨씬 크다: 예전 기준(원본 크기)이었다면 아직 변경분이었다
                long chain = 0;
                for (int i = 2; i < v; i++) {
                    chain += version(id, i).getStoredSize();
                }
                assertTrue(chain < row.getOriginalSize(), "누적 " + chain + " / 원본 " + row.getOriginalSize());
                assertTrue(row.getS3Key().endsWith(".full.gz"));
            } else {
                // 변경분으로 남았다면 누적 합이 그 버전의 gzip 크기보다 작다
                long chain = 0;
                for (int i = 2; i <= v; i++) {
                    chain += version(id, i).getStoredSize();
                }
                assertTrue(chain < gzip(contents.get(v - 1)).length, "v" + v);
            }
        }
        assertTrue(snapshotAt > 2, "변경분이 몇 개 쌓인 뒤 스냅샷이 되어야 한다: " + snapshotAt);
        for (int v = 1; v <= contents.size(); v++) {
            assertArrayEquals(contents.get(v - 1), restore(id, v), "v" + v);
        }
    }

    @Test
    void 바이너리와_문서_파일의_비교_대상은_그대로_원본_크기다() {
        // 문서 파일: 작은 수정은 변경분으로 남는다 (스냅샷이 압축되지 않으므로 기준이 원본 크기)
        VersionCodec codec = new VersionCodec();
        try {
            Path dir = Files.createTempDirectory("xor-test-gzip-");
            workDirs.add(dir);
            byte[][] docs = new byte[2][];
            for (int n = 0; n < 2; n++) {
                Map<String, byte[]> parts = new LinkedHashMap<>();
                parts.put("[Content_Types].xml", utf8("<?xml version=\"1.0\"?><Types/>"));
                parts.put("_rels/.rels", utf8("<?xml version=\"1.0\"?><Relationships/>"));
                parts.put("word/document.xml", utf8("<?xml version=\"1.0\"?><w:document><w:body>"
                        + randomText(33, 80).replace("\n", "</w:p><w:p>") + (n == 1 ? "<w:p>추가</w:p>" : "")
                        + "</w:body></w:document>"));
                Path docx = dir.resolve("d" + n + ".docx");
                codec.writeZip(docx, parts);
                docs[n] = Files.readAllBytes(docx);
            }
            UploadResult v1 = upload("", "a.docx", docs[0], 0);
            upload("", "a.docx", docs[1], 1);
            assertEquals(VersionType.SNAPSHOT, version(v1.getFileId(), 1).getType());
            assertTrue(version(v1.getFileId(), 1).getS3Key().endsWith("/versions/v1.full"));
            assertEquals(VersionType.DIFF, version(v1.getFileId(), 2).getType());
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
