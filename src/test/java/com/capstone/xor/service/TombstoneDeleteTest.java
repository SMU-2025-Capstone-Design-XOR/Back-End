package com.capstone.xor.service;

import com.capstone.xor.dto.ChangesResponse;
import com.capstone.xor.dto.FileChange;
import com.capstone.xor.dto.UploadResult;
import com.capstone.xor.dto.UploadStatus;
import com.capstone.xor.entity.FileMeta;
import com.capstone.xor.entity.VersionType;
import com.capstone.xor.exception.ConflictException;
import com.capstone.xor.exception.ResourceNotFoundException;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

import java.nio.file.Files;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 삭제 표시(툼스톤)와 되살리기 테스트 (docs/design.md 2.5 삭제, 4장 T21).
 */
class TombstoneDeleteTest extends InMemoryStorageTestBase {

    private static final String TEXT = "삭제 테스트용 본문입니다. diff가 전체본보다 작도록 충분히 길게 씁니다.\n".repeat(30);

    private long delete(Long fileId, Integer baseVersion) {
        return fileService.deleteFile(USER_ID, FOLDER_ID, fileId, baseVersion, "dev-2");
    }

    private FileMeta meta(Long fileId) {
        return files.stream().filter(f -> f.getId().equals(fileId)).findFirst().orElseThrow();
    }

    @Test
    void 삭제는_표시만_하고_S3와_버전_기록을_남긴다() {
        UploadResult v1 = upload("docs", "a.txt", TEXT, 0);
        upload("docs", "a.txt", TEXT + "수정\n", 1);
        int objects = s3.size();

        long changeSeq = delete(v1.getFileId(), 2);

        assertEquals(3, changeSeq);
        assertEquals(3, folder.getChangeSeq());
        FileMeta file = meta(v1.getFileId());
        assertTrue(file.isDeleted());
        assertNotNull(file.getDeletedAt());
        assertEquals(3, file.getChangeSeq());
        assertEquals(2, file.getCurrentVersion()); // 삭제는 버전을 만들지 않는다
        assertEquals("dev-2", file.getLastDeviceId());
        assertEquals(1, files.size());
        assertEquals(2, versions.size());
        assertEquals(objects, s3.size());
    }

    @Test
    void 삭제는_변경_목록에_툼스톤_한_건으로_전달된다() {
        UploadResult a = upload("", "a.txt", TEXT, 0);
        upload("", "b.txt", TEXT, 0);
        long cursor = fileService.getChanges(USER_ID, FOLDER_ID, 0).getCursor();

        delete(a.getFileId(), 1);
        ChangesResponse response = fileService.getChanges(USER_ID, FOLDER_ID, cursor);

        assertEquals(1, response.getChanges().size());
        FileChange tombstone = response.getChanges().get(0);
        assertEquals("a.txt", tombstone.getRelativePath());
        assertTrue(tombstone.isDeleted());
        assertEquals(1, tombstone.getVersion());
        assertEquals("dev-2", tombstone.getDeviceId());
        assertEquals(3, tombstone.getChangeSeq());
        assertEquals(3, response.getCursor());

        // 처음 연결하는 기기(since=0)도 툼스톤을 받는다
        assertEquals(2, fileService.getChanges(USER_ID, FOLDER_ID, 0).getChanges().size());
    }

    @Test
    void baseVersion이_다르면_409이고_삭제되지_않는다() {
        UploadResult v1 = upload("", "a.txt", TEXT, 0);
        upload("", "a.txt", TEXT + "다른 기기의 수정\n", 1); // 서버는 v2

        // 삭제하려는 기기는 아직 v1만 안다: 수정이 삭제를 이긴다
        ConflictException e = assertThrows(ConflictException.class, () -> delete(v1.getFileId(), 1));

        assertEquals(2, e.getCurrentFile().getVersion());
        assertFalse(e.getCurrentFile().isDeleted());
        assertFalse(meta(v1.getFileId()).isDeleted());
        assertEquals(2, folder.getChangeSeq());
    }

    @Test
    void baseVersion을_생략하면_검사_없이_삭제한다() {
        UploadResult v1 = upload("", "a.txt", TEXT, 0);
        upload("", "a.txt", TEXT + "수정\n", 1);

        delete(v1.getFileId(), null);

        assertTrue(meta(v1.getFileId()).isDeleted());
    }

    @Test
    void 이미_삭제된_파일을_다시_삭제해도_아무것도_바뀌지_않는다() {
        UploadResult v1 = upload("", "a.txt", TEXT, 0);
        long first = delete(v1.getFileId(), 1);
        var deletedAt = meta(v1.getFileId()).getDeletedAt();

        // baseVersion이 틀려도 이미 삭제된 파일이면 성공으로 끝난다
        long second = delete(v1.getFileId(), 7);

        assertEquals(first, second);
        assertEquals(2, folder.getChangeSeq());
        assertEquals(deletedAt, meta(v1.getFileId()).getDeletedAt());
    }

    @Test
    void 삭제된_경로에_다시_올리면_같은_파일이_되살아나고_버전이_이어진다() throws Exception {
        UploadResult v1 = upload("", "a.txt", TEXT, 0);
        upload("", "a.txt", TEXT + "두 번째\n", 1);
        delete(v1.getFileId(), 2);

        // 새 파일로 올리는 기기(baseVersion=0)
        UploadResult revived = upload("", "a.txt", TEXT + "두 번째\n되살린 내용\n", 0);

        assertEquals(v1.getFileId(), revived.getFileId());
        assertEquals(3, revived.getVersion());
        assertEquals(UploadStatus.UPDATED, revived.getStatus());
        assertEquals(4, revived.getChangeSeq());
        FileMeta file = meta(v1.getFileId());
        assertFalse(file.isDeleted());
        assertNull(file.getDeletedAt());
        assertEquals(1, files.size());
        // 되살린 버전은 항상 전체본이다
        assertEquals(VersionType.SNAPSHOT, version(v1.getFileId(), 3).getType());

        // 삭제 전 버전과 되살린 버전이 모두 복원된다
        assertArrayEquals(utf8(TEXT), Files.readAllBytes(diffService.restoreFileToVersion(v1.getFileId(), 1).file()));
        assertArrayEquals(utf8(TEXT + "두 번째\n"),
                Files.readAllBytes(diffService.restoreFileToVersion(v1.getFileId(), 2).file()));
        assertArrayEquals(utf8(TEXT + "두 번째\n되살린 내용\n"),
                Files.readAllBytes(diffService.restoreFileToVersion(v1.getFileId(), 3).file()));

        // 변경 목록에는 살아 있는 최신 상태 한 건으로 온다
        FileChange change = fileService.getChanges(USER_ID, FOLDER_ID, 3).getChanges().get(0);
        assertFalse(change.isDeleted());
        assertEquals(3, change.getVersion());
    }

    @Test
    void 삭제_전과_같은_내용을_올려도_되살아난다() {
        UploadResult v1 = upload("", "a.txt", TEXT, 0);
        delete(v1.getFileId(), 1);

        // 해시가 같아도 UNCHANGED가 아니다: 삭제를 모르는 기기가 현재 버전을 바탕으로 올린 경우
        UploadResult revived = upload("", "a.txt", TEXT, 1);

        assertEquals(UploadStatus.UPDATED, revived.getStatus());
        assertEquals(2, revived.getVersion());
        assertFalse(meta(v1.getFileId()).isDeleted());
    }

    @Test
    void 삭제된_파일의_옛_버전은_삭제된_상태에서도_복원된다() throws Exception {
        UploadResult v1 = upload("", "a.txt", TEXT, 0);
        upload("", "a.txt", TEXT + "두 번째\n", 1);
        delete(v1.getFileId(), 2);

        assertArrayEquals(utf8(TEXT), Files.readAllBytes(diffService.restoreFileToVersion(v1.getFileId(), 1).file()));
        assertArrayEquals(utf8(TEXT + "두 번째\n"),
                Files.readAllBytes(diffService.restoreFileToVersion(v1.getFileId(), 2).file()));
    }

    @Test
    void 삭제된_파일에_엉뚱한_baseVersion으로_올리면_409다() {
        UploadResult v1 = upload("", "a.txt", TEXT, 0);
        upload("", "a.txt", TEXT + "두 번째\n", 1);
        delete(v1.getFileId(), 2);

        ConflictException e = assertThrows(ConflictException.class, () -> upload("", "a.txt", TEXT + "x\n", 1));
        assertTrue(e.getCurrentFile().isDeleted());
        assertEquals(2, e.getCurrentFile().getVersion());
    }

    @Test
    void 없는_파일과_남의_파일은_삭제할_수_없다() {
        UploadResult v1 = upload("", "a.txt", TEXT, 0);

        assertThrows(ResourceNotFoundException.class, () -> delete(9999L, null));
        assertThrows(AccessDeniedException.class,
                () -> fileService.deleteFile(2L, FOLDER_ID, v1.getFileId(), null, "dev-x"));
        assertFalse(meta(v1.getFileId()).isDeleted());
        assertEquals(1, folder.getChangeSeq());
    }
}
