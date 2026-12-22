package com.capstone.xor.service;

import com.capstone.xor.dto.FileChange;
import com.capstone.xor.dto.UploadResult;
import com.capstone.xor.entity.FileMeta;
import com.capstone.xor.entity.VersionType;
import com.capstone.xor.exception.ConflictException;
import com.capstone.xor.exception.ResourceNotFoundException;
import com.capstone.xor.repository.FileMetaRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 삭제된 파일의 영구 삭제 테스트: 사용자가 지우는 경우와 보관 기한이 지나 자동으로 지우는 경우 (docs/design.md 2.5).
 */
class PurgeDeletedFileTest extends InMemoryStorageTestBase {

    private static final String TEXT = randomText(1, 40);

    private record Target(Long getUserId, Long getFolderId, Long getFileId) implements FileMetaRepository.PurgeTarget {
    }

    private TrashPurgeScheduler scheduler;

    @BeforeEach
    void setUpScheduler() {
        scheduler = new TrashPurgeScheduler(fileMetaRepository, fileService);
        ReflectionTestUtils.setField(scheduler, "retentionDays", 30);

        when(fileMetaRepository.findPurgeTargets(any())).thenAnswer(inv -> files.stream()
                .filter(f -> f.isDeleted() && f.getPurgedAt() == null && f.getPurgeDueAt() != null
                        && !f.getPurgeDueAt().isAfter(inv.getArgument(0)))
                .sorted(Comparator.comparing(FileMeta::getPurgeDueAt))
                .map(f -> (FileMetaRepository.PurgeTarget) new Target(USER_ID, FOLDER_ID, f.getId()))
                .toList());
        when(fileMetaRepository.assignMissingPurgeDueAt(any())).thenAnswer(inv -> {
            List<FileMeta> targets = files.stream()
                    .filter(f -> f.isDeleted() && f.getPurgedAt() == null && f.getPurgeDueAt() == null).toList();
            targets.forEach(f -> f.setPurgeDueAt(inv.getArgument(0)));
            return targets.size();
        });
    }

    private void delete(Long fileId) {
        fileService.deleteFile(USER_ID, FOLDER_ID, fileId, null, "dev-2");
    }

    private void purge(Long fileId, Integer baseVersion) {
        fileService.purgeFile(USER_ID, FOLDER_ID, fileId, baseVersion);
    }

    private FileMeta meta(Long fileId) {
        return files.stream().filter(f -> f.getId().equals(fileId)).findFirst().orElseThrow();
    }

    @Test
    void 영구_삭제하면_S3와_버전_기록은_지워지고_삭제_표시_행은_남는다() {
        UploadResult a = upload("docs", "a.txt", TEXT, 0);
        upload("docs", "a.txt", TEXT + "수정\n", 1);
        UploadResult other = upload("docs", "b.txt", TEXT, 0);
        Set<String> otherKeys = Set.of(BASE + "docs/b.txt/latest/b.txt", BASE + "docs/b.txt/versions/v1.full.gz");
        delete(a.getFileId());
        long changeSeq = folder.getChangeSeq();

        purge(a.getFileId(), 2);

        assertEquals(otherKeys, s3.keySet());
        assertEquals(List.of(other.getFileId()), versions.stream().map(v -> v.getFileMeta().getId()).toList());
        FileMeta file = meta(a.getFileId());
        assertTrue(file.isDeleted());
        assertNotNull(file.getPurgedAt());
        assertNull(file.getPurgeDueAt());
        assertEquals(changeSeq, folder.getChangeSeq());

        // 오래 꺼져 있던 기기(since=0)도 삭제를 받는다
        FileChange tombstone = fileService.getChanges(USER_ID, FOLDER_ID, 0).getChanges().stream()
                .filter(c -> c.getFileId().equals(a.getFileId())).findFirst().orElseThrow();
        assertTrue(tombstone.isDeleted());
        assertTrue(tombstone.isPurged());
        assertThrows(ResourceNotFoundException.class, () -> diffService.restoreFileToVersion(a.getFileId(), 1));
    }

    @Test
    void 영구_삭제한_경로에_다시_올리면_버전_번호를_이어_전체본으로_시작한다() throws Exception {
        UploadResult a = upload("", "a.txt", TEXT, 0);
        upload("", "a.txt", TEXT + "두 번째\n", 1);
        delete(a.getFileId());
        purge(a.getFileId(), 2);

        // 삭제를 아직 모르는 기기가 v2를 바탕으로 고쳐 올린 경우 (수정이 삭제를 이긴다)
        UploadResult v3 = upload("", "a.txt", TEXT + "세 번째\n", 2);
        UploadResult v4 = upload("", "a.txt", TEXT + "세 번째\n네 번째\n", 3);

        assertEquals(a.getFileId(), v3.getFileId());
        assertEquals(3, v3.getVersion());
        FileMeta file = meta(a.getFileId());
        assertFalse(file.isDeleted());
        assertNull(file.getPurgedAt());
        assertNull(file.getPurgeDueAt());
        assertEquals(VersionType.SNAPSHOT, version(a.getFileId(), 3).getType());
        assertEquals(VersionType.DIFF, version(a.getFileId(), 4).getType());
        assertArrayEquals(utf8(TEXT + "세 번째\n네 번째\n"),
                Files.readAllBytes(diffService.restoreFileToVersion(a.getFileId(), v4.getVersion()).file()));
        assertThrows(ResourceNotFoundException.class, () -> diffService.restoreFileToVersion(a.getFileId(), 2));
    }

    @Test
    void 새_파일로_올려도_되살아난다() {
        UploadResult a = upload("", "a.txt", TEXT, 0);
        delete(a.getFileId());
        purge(a.getFileId(), null);

        assertEquals(2, upload("", "a.txt", TEXT, 0).getVersion());
    }

    @Test
    void 같은_이름의_폴더_안에_있는_다른_파일은_건드리지_않는다() {
        UploadResult file = upload("", "docs", TEXT, 0);
        delete(file.getFileId());
        // 지운 파일 docs와 같은 이름의 폴더. 하위 폴더 이름이 저장 구조의 이름(versions, latest)과 겹치는 경우까지 본다
        upload("docs", "a.txt", TEXT, 0);
        upload("docs/versions", "v1.full", TEXT, 0);
        upload("docs/latest", "docs", TEXT, 0);
        Set<String> live = new java.util.HashSet<>(s3.keySet());
        live.removeAll(Set.of(BASE + "docs/latest/docs", BASE + "docs/versions/v1.full.gz"));

        purge(file.getFileId(), 1);

        assertEquals(live, s3.keySet());
        assertEquals(6, live.size());
    }

    @Test
    void DB_기록_없이_남은_버전_객체도_지운다() {
        UploadResult a = upload("", "a.txt", TEXT, 0);
        s3.put(BASE + "a.txt/versions/v2.diff.zip", new byte[]{1}); // v2 업로드가 DB 커밋 전에 실패한 흔적
        delete(a.getFileId());

        purge(a.getFileId(), 1);

        assertTrue(s3.isEmpty());
    }

    @Test
    void 살아_있거나_버전이_달라진_파일은_409이고_아무것도_지우지_않는다() {
        UploadResult a = upload("", "a.txt", TEXT, 0);
        ConflictException live = assertThrows(ConflictException.class, () -> purge(a.getFileId(), 1));
        assertFalse(live.getCurrentFile().isDeleted());

        // 화면은 v1에서 삭제된 상태를 보고 있지만, 그 사이 v2로 되살아났다가 다시 삭제됐다
        delete(a.getFileId());
        upload("", "a.txt", TEXT + "되살림\n", 0);
        delete(a.getFileId());
        int objects = s3.size();
        ConflictException stale = assertThrows(ConflictException.class, () -> purge(a.getFileId(), 1));

        assertEquals(2, stale.getCurrentFile().getVersion());
        assertEquals(objects, s3.size());
        assertEquals(2, versions.size());
        assertNull(meta(a.getFileId()).getPurgedAt());
    }

    @Test
    void 다시_영구_삭제해도_아무것도_바뀌지_않는다() {
        UploadResult a = upload("", "a.txt", TEXT, 0);
        delete(a.getFileId());
        purge(a.getFileId(), 1);
        LocalDateTime purgedAt = meta(a.getFileId()).getPurgedAt();

        purge(a.getFileId(), 1);

        assertEquals(purgedAt, meta(a.getFileId()).getPurgedAt());
    }

    @Test
    void 남의_파일은_영구_삭제할_수_없다() {
        UploadResult a = upload("", "a.txt", TEXT, 0);
        delete(a.getFileId());

        assertThrows(AccessDeniedException.class, () -> fileService.purgeFile(2L, FOLDER_ID, a.getFileId(), null));
        assertThrows(ResourceNotFoundException.class, () -> purge(9999L, null));
        assertEquals(2, s3.size());
    }

    @Test
    void S3_삭제가_실패하면_버전_기록이_남아_다시_시도할_수_있다() {
        UploadResult a = upload("", "a.txt", TEXT, 0);
        delete(a.getFileId());
        doThrow(new IllegalStateException("S3 오류")).when(fileUtil).deleteFromS3(BASE + "a.txt/latest/a.txt");

        assertThrows(IllegalStateException.class, () -> purge(a.getFileId(), 1));

        assertNull(meta(a.getFileId()).getPurgedAt());
        assertEquals(1, versions.size());
        verify(fileVersionRepository, never()).deleteAllByFileMetaId(any());
    }

    @Test
    void 기한이_지난_파일만_자동으로_영구_삭제한다() {
        UploadResult a = upload("", "a.txt", TEXT, 0);
        UploadResult live = upload("", "live.txt", TEXT, 0);
        delete(a.getFileId());
        LocalDateTime dueAt = meta(a.getFileId()).getPurgeDueAt();
        assertEquals(meta(a.getFileId()).getDeletedAt().plusDays(30), dueAt);

        scheduler.purgeExpired(dueAt.minusMinutes(1));
        assertNull(meta(a.getFileId()).getPurgedAt());

        scheduler.purgeExpired(dueAt);
        assertNotNull(meta(a.getFileId()).getPurgedAt());
        assertFalse(meta(live.getFileId()).isDeleted());
        assertEquals(2, s3.size());
    }

    @Test
    void 기한_없이_삭제된_파일은_바로_지우지_않고_보관_기간을_새로_준다() {
        UploadResult a = upload("", "a.txt", TEXT, 0);
        delete(a.getFileId());
        meta(a.getFileId()).setDeletedAt(LocalDateTime.now().minusDays(90)); // 이 기능이 생기기 전에 지운 파일
        meta(a.getFileId()).setPurgeDueAt(null);
        LocalDateTime now = LocalDateTime.now();

        scheduler.purgeExpired(now);
        assertNull(meta(a.getFileId()).getPurgedAt());
        assertEquals(now.plusDays(30), meta(a.getFileId()).getPurgeDueAt());

        scheduler.purgeExpired(now.plusDays(30));
        assertNotNull(meta(a.getFileId()).getPurgedAt());
    }

    @Test
    void 대상으로_고른_뒤_되살아난_파일은_지우지_않는다() {
        UploadResult a = upload("", "a.txt", TEXT, 0);
        delete(a.getFileId());
        LocalDateTime dueAt = meta(a.getFileId()).getPurgeDueAt();
        upload("", "a.txt", TEXT, 0);

        assertFalse(fileService.purgeExpiredFile(USER_ID, FOLDER_ID, a.getFileId(), dueAt));
        assertNull(meta(a.getFileId()).getPurgeDueAt());
        assertEquals(2, versions.size());
    }

    @Test
    void 한_파일이_실패해도_나머지는_지운다() {
        UploadResult a = upload("", "a.txt", TEXT, 0);
        UploadResult b = upload("", "b.txt", TEXT, 0);
        delete(a.getFileId());
        delete(b.getFileId());
        doThrow(new IllegalStateException("S3 오류")).when(fileUtil).deleteFromS3(eq(BASE + "a.txt/latest/a.txt"));

        scheduler.purgeExpired(LocalDateTime.now().plusDays(31));

        assertNull(meta(a.getFileId()).getPurgedAt());
        assertNotNull(meta(b.getFileId()).getPurgedAt());
    }

    @Test
    void 보관_기간이_0이면_자동으로_지우지_않는다() {
        ReflectionTestUtils.setField(fileService, "trashRetentionDays", 0);
        ReflectionTestUtils.setField(scheduler, "retentionDays", 0);
        UploadResult a = upload("", "a.txt", TEXT, 0);
        delete(a.getFileId());

        scheduler.purgeExpired(LocalDateTime.now().plusYears(1));

        assertNull(meta(a.getFileId()).getPurgeDueAt());
        assertNull(meta(a.getFileId()).getPurgedAt());
        assertEquals(2, s3.size());
    }
}
