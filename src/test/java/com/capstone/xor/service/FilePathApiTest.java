package com.capstone.xor.service;

import com.capstone.xor.dto.FileMetaDTO;
import com.capstone.xor.dto.UploadResult;
import com.capstone.xor.exception.ResourceNotFoundException;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

import java.io.IOException;
import java.io.InputStream;
import java.text.Normalizer;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 목록·메타데이터·최신본 다운로드가 실제 상대 경로로 동작하는지 확인한다 (docs/design.md 2.5 API).
 * 응답과 요청 어디에도 S3 키 구조({경로}/latest/{파일명})가 나오지 않아야 한다.
 */
class FilePathApiTest extends InMemoryStorageTestBase {

    private List<FileMetaDTO> list() {
        return fileService.getFilesByUserAndFolder(USER_ID, FOLDER_ID);
    }

    private byte[] download(String path) throws IOException {
        try (InputStream in = fileService.downloadLatest(USER_ID, FOLDER_ID, path).resource().getInputStream()) {
            return in.readAllBytes();
        }
    }

    @Test
    void 목록의_relativePath는_실제_경로이고_경로순이다() {
        upload("docs/하위", "c.txt", "c", 0);
        upload("", "a.txt", "a", 0);
        upload("docs", "b.txt", "b", 0);

        List<FileMetaDTO> result = list();

        assertEquals(List.of("a.txt", "docs/b.txt", "docs/하위/c.txt"),
                result.stream().map(FileMetaDTO::getRelativePath).toList());
        assertTrue(result.stream().noneMatch(f -> f.getRelativePath().contains("/latest/")));
        FileMetaDTO c = result.get(2);
        assertEquals("c.txt", c.getOriginalName());
        assertEquals(1, c.getVersion());
        assertEquals(VersionCodec.sha256Hex(utf8("c")), c.getHash());
        assertNotNull(c.getFileId());
    }

    @Test
    void 목록에는_삭제된_파일이_나오지_않고_되살리면_다시_나온다() {
        UploadResult a = upload("", "a.txt", "a", 0);
        upload("", "b.txt", "b", 0);

        fileService.deleteFile(USER_ID, FOLDER_ID, a.getFileId(), 1, "dev-1");
        assertEquals(List.of("b.txt"), list().stream().map(FileMetaDTO::getRelativePath).toList());

        upload("", "a.txt", "a 다시", 0);
        assertEquals(List.of("a.txt", "b.txt"), list().stream().map(FileMetaDTO::getRelativePath).toList());
    }

    @Test
    void 두_하위_폴더의_같은_이름_파일을_경로로_구분해_받는다() throws Exception {
        upload("a", "x.txt", "a 폴더의 x", 0);
        upload("b", "x.txt", "b 폴더의 x", 0);
        upload("a", "x.txt", "a 폴더의 x 수정", 1);

        assertArrayEquals(utf8("a 폴더의 x 수정"), download("a/x.txt"));
        assertArrayEquals(utf8("b 폴더의 x"), download("b/x.txt"));

        FileService.LatestFile a = fileService.downloadLatest(USER_ID, FOLDER_ID, "a/x.txt");
        assertEquals(2, a.version());
        assertEquals(VersionCodec.sha256Hex(utf8("a 폴더의 x 수정")), a.hash());
        assertEquals("x.txt", a.fileName());
        assertEquals(utf8("a 폴더의 x 수정").length, a.contentLength());
        a.resource().getInputStream().close();

        assertEquals(2, fileService.getFileMetadata(USER_ID, FOLDER_ID, "a/x.txt").getVersion());
        assertEquals(1, fileService.getFileMetadata(USER_ID, FOLDER_ID, "b/x.txt").getVersion());
        // 폴더 루트에는 x.txt가 없다
        assertThrows(ResourceNotFoundException.class, () -> fileService.getFileMetadata(USER_ID, FOLDER_ID, "x.txt"));
    }

    @Test
    void 한글_공백_특수문자가_든_이름도_경로_그대로_조회된다() throws Exception {
        List<String[]> cases = List.of(
                new String[]{"", "졸업 논문 초안.txt"},
                new String[]{"보고서 모음/2026 가을", "a+b %20 #1 & c.txt"},
                new String[]{"100% 완료", "별표 & 샵#.md"},
                new String[]{"a+b", "c+d=e.txt"});

        for (String[] c : cases) {
            String path = c[0].isEmpty() ? c[1] : c[0] + "/" + c[1];
            byte[] content = utf8("내용: " + path);
            UploadResult uploaded = upload(c[0], c[1], content, 0);

            assertEquals(path, uploaded.getRelativePath());
            assertArrayEquals(content, download(path), path);
            FileMetaDTO meta = fileService.getFileMetadata(USER_ID, FOLDER_ID, path);
            assertEquals(path, meta.getRelativePath());
            assertEquals(c[1], meta.getOriginalName());
            assertEquals(uploaded.getFileId(), meta.getFileId());
            assertEquals(c[1], fileService.downloadLatest(USER_ID, FOLDER_ID, path).fileName());
        }
        assertEquals(cases.size(), list().size());
    }

    @Test
    void 조회_경로는_NFC로_맞추고_역슬래시를_받아들인다() throws Exception {
        upload("문서", "한글.txt", "내용", 0);

        // macOS는 한글 파일명을 자모 분리(NFD)로 준다
        String nfd = Normalizer.normalize("문서/한글.txt", Normalizer.Form.NFD);
        assertNotEquals("문서/한글.txt", nfd);
        assertArrayEquals(utf8("내용"), download(nfd));
        assertArrayEquals(utf8("내용"), download("문서\\한글.txt"));
    }

    @Test
    void 삭제된_파일과_없는_경로는_404다() {
        UploadResult a = upload("", "a.txt", "a", 0);
        fileService.deleteFile(USER_ID, FOLDER_ID, a.getFileId(), 1, "dev-1");

        assertThrows(ResourceNotFoundException.class, () -> fileService.downloadLatest(USER_ID, FOLDER_ID, "a.txt"));
        assertThrows(ResourceNotFoundException.class, () -> fileService.getFileMetadata(USER_ID, FOLDER_ID, "a.txt"));
        assertThrows(ResourceNotFoundException.class, () -> fileService.downloadLatest(USER_ID, FOLDER_ID, "없는/파일.txt"));
    }

    @Test
    void 예전_키_꼴의_경로는_더_이상_통하지_않는다() {
        upload("", "a.txt", "a", 0);

        assertThrows(ResourceNotFoundException.class,
                () -> fileService.downloadLatest(USER_ID, FOLDER_ID, "a.txt/latest/a.txt"));
        assertThrows(ResourceNotFoundException.class,
                () -> fileService.downloadLatest(USER_ID, FOLDER_ID, "a.txt/versions/v1.full"));
    }

    @Test
    void 잘못된_경로와_남의_폴더는_거부한다() {
        upload("", "a.txt", "a", 0);

        assertThrows(IllegalArgumentException.class, () -> fileService.downloadLatest(USER_ID, FOLDER_ID, ""));
        assertThrows(IllegalArgumentException.class, () -> fileService.downloadLatest(USER_ID, FOLDER_ID, "/a.txt"));
        assertThrows(AccessDeniedException.class, () -> fileService.downloadLatest(2L, FOLDER_ID, "a.txt"));
        assertThrows(AccessDeniedException.class, () -> fileService.getFileMetadata(2L, FOLDER_ID, "a.txt"));
        assertThrows(AccessDeniedException.class, () -> fileService.getFilesByUserAndFolder(2L, FOLDER_ID));
    }

    @Test
    void latest_객체가_없으면_틀린_내용_대신_404를_돌려준다() {
        upload("", "a.txt", "a", 0);
        s3.remove(BASE + "a.txt/latest/a.txt");

        assertThrows(ResourceNotFoundException.class, () -> fileService.downloadLatest(USER_ID, FOLDER_ID, "a.txt"));
    }
}
