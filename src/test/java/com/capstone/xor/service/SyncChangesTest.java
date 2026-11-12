package com.capstone.xor.service;

import com.capstone.xor.dto.ChangesResponse;
import com.capstone.xor.dto.FileChange;
import com.capstone.xor.dto.UploadResult;
import com.capstone.xor.entity.SyncFolder;
import com.capstone.xor.entity.User;
import com.capstone.xor.exception.ResourceNotFoundException;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

/**
 * 변경 목록(FileService.getChanges)의 커서 테스트 (docs/design.md 2.5 변경 감지).
 * 기기 B가 받은 cursor를 다음 since로 쓰는 동안 빠지는 변경이 없어야 한다.
 */
class SyncChangesTest extends InMemoryStorageTestBase {

    private static final String TEXT = "변경 목록 테스트용 본문입니다. diff가 전체본보다 작도록 충분히 길게 씁니다.\n".repeat(30);

    private ChangesResponse changes(long since) {
        return fileService.getChanges(USER_ID, FOLDER_ID, since);
    }

    private static List<String> paths(ChangesResponse response) {
        return response.getChanges().stream().map(FileChange::getRelativePath).toList();
    }

    @Test
    void 빈_폴더는_cursor_0과_빈_목록이다() {
        ChangesResponse response = changes(0);
        assertEquals(0, response.getCursor());
        assertTrue(response.getChanges().isEmpty());
    }

    @Test
    void since_0은_모든_파일을_일련번호_순으로_돌려준다() {
        upload("", "a.txt", TEXT + "a\n", 0);
        upload("docs", "b.txt", TEXT + "b\n", 0);
        upload("docs/하위", "c.txt", TEXT + "c\n", 0);

        ChangesResponse response = changes(0);

        assertEquals(3, response.getCursor());
        assertEquals(List.of("a.txt", "docs/b.txt", "docs/하위/c.txt"), paths(response));
        FileChange first = response.getChanges().get(0);
        assertEquals(1, first.getVersion());
        assertEquals(1, first.getChangeSeq());
        assertEquals(VersionCodec.sha256Hex(utf8(TEXT + "a\n")), first.getHash());
        assertEquals((long) utf8(TEXT + "a\n").length, first.getSize());
        assertEquals("dev-1", first.getDeviceId());
        assertFalse(first.isDeleted());
        assertNotNull(first.getLastModified());
    }

    @Test
    void 받은_cursor로_다시_물으면_빈_목록이고_이후_변경만_온다() {
        upload("", "a.txt", TEXT, 0);
        upload("", "b.txt", TEXT, 0);
        long cursor = changes(0).getCursor();

        ChangesResponse idle = changes(cursor);
        assertTrue(idle.getChanges().isEmpty());
        assertEquals(cursor, idle.getCursor());

        UploadResult edited = upload("", "b.txt", TEXT + "수정\n", 1);
        ChangesResponse next = changes(cursor);

        assertEquals(List.of("b.txt"), paths(next));
        assertEquals(2, next.getChanges().get(0).getVersion());
        assertEquals(edited.getHash(), next.getChanges().get(0).getHash());
        assertEquals(3, next.getCursor());
    }

    @Test
    void 한_파일이_여러_번_바뀌어도_한_건만_오고_최신_상태다() {
        upload("", "a.txt", TEXT, 0);
        upload("", "b.txt", TEXT, 0);
        upload("", "a.txt", TEXT + "1\n", 1);
        upload("", "a.txt", TEXT + "1\n2\n", 2);
        upload("", "a.txt", TEXT + "1\n2\n3\n", 3);

        ChangesResponse response = changes(0);

        // 순서는 "마지막으로 바뀐 시점" 기준이다: b(2) → a(5)
        assertEquals(List.of("b.txt", "a.txt"), paths(response));
        FileChange a = response.getChanges().get(1);
        assertEquals(4, a.getVersion());
        assertEquals(5, a.getChangeSeq());
        assertEquals(5, response.getCursor());
    }

    @Test
    void 커서를_따라가면_어떤_변경도_빠지지_않는다() {
        // 기기 B가 변경 사이사이에 폴링하는 상황: 매번 받은 cursor를 since로 쓴다
        long cursor = 0;
        int delivered = 0;
        for (int round = 1; round <= 6; round++) {
            upload("", "f" + (round % 3) + ".txt", TEXT + round + "\n", null);
            if (round % 2 == 0) {
                upload("sub", "g" + round + ".txt", TEXT + round + "\n", 0);
            }
            ChangesResponse response = changes(cursor);
            for (FileChange change : response.getChanges()) {
                assertTrue(change.getChangeSeq() > cursor, "이미 받은 변경이 다시 오면 안 된다");
                assertTrue(change.getChangeSeq() <= response.getCursor(), "cursor보다 앞선 변경은 없어야 한다");
            }
            delivered += response.getChanges().size();
            cursor = response.getCursor();
        }

        // 업로드 9건 = 변경 9건이 한 번씩 전달됐고, 커서는 폴더의 현재 일련번호다
        assertEquals(9, delivered);
        assertEquals(folder.getChangeSeq(), cursor);
        assertTrue(changes(cursor).getChanges().isEmpty());
    }

    @Test
    void 내용이_같은_재업로드는_변경으로_잡히지_않는다() {
        upload("", "a.txt", TEXT, 0);
        long cursor = changes(0).getCursor();

        upload("", "a.txt", TEXT, 1); // UNCHANGED

        assertTrue(changes(cursor).getChanges().isEmpty());
        assertEquals(cursor, changes(cursor).getCursor());
    }

    @Test
    void 음수_since는_거부한다() {
        assertThrows(IllegalArgumentException.class, () -> changes(-1));
    }

    @Test
    void 다른_사용자의_폴더와_없는_폴더는_볼_수_없다() {
        upload("", "a.txt", TEXT, 0);

        assertThrows(AccessDeniedException.class, () -> fileService.getChanges(2L, FOLDER_ID, 0));

        when(syncFolderRepository.findById(999L)).thenReturn(Optional.empty());
        assertThrows(ResourceNotFoundException.class, () -> fileService.getChanges(USER_ID, 999L, 0));

        // 남의 폴더 id를 자기 경로에 넣어도 소유자 확인에 걸린다
        User other = new User();
        other.setId(2L);
        SyncFolder othersFolder = new SyncFolder();
        othersFolder.setId(20L);
        othersFolder.setUser(other);
        when(syncFolderRepository.findById(20L)).thenReturn(Optional.of(othersFolder));
        assertThrows(AccessDeniedException.class, () -> fileService.getChanges(USER_ID, 20L, 0));
    }
}
