package com.capstone.xor.repository;

import com.capstone.xor.entity.FileMeta;
import com.capstone.xor.entity.FileVersion;
import com.capstone.xor.entity.SyncFolder;
import com.capstone.xor.entity.User;
import com.capstone.xor.entity.VersionType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 엔티티 매핑·유니크 제약·리포지토리 쿼리 검증.
 * 메모리 H2로 돌기 때문에 RDS·AWS 없이 실행된다 (실제 MySQL과의 차이는 검증하지 못한다).
 */
@DataJpaTest(properties = {
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
        "spring.jpa.show-sql=false",
        "DB_PASSWORD=unused",
        "JWT_SECRET=unused",
        "AWS_ACCESS_KEY_ID=unused",
        "AWS_SECRET_ACCESS_KEY=unused"
})
class DataModelTest {

    @Autowired private TestEntityManager em;
    @Autowired private SyncFolderRepository syncFolderRepository;
    @Autowired private FileMetaRepository fileMetaRepository;
    @Autowired private FileVersionRepository fileVersionRepository;

    private User user;
    private SyncFolder folder;

    @BeforeEach
    void setUp() {
        user = em.persist(new User("tester", "pw", "tester@example.com"));
        folder = new SyncFolder();
        folder.setUser(user);
        folder.setName("보고서");
        folder.setFolderPath("C:/work/보고서");
        folder = em.persist(folder);
    }

    private FileMeta newFile(SyncFolder syncFolder, String relativePath) {
        FileMeta file = new FileMeta();
        file.setUser(user);
        file.setSyncFolder(syncFolder);
        file.setRelativePath(relativePath);
        file.setOriginalName(relativePath.substring(relativePath.lastIndexOf('/') + 1));
        file.setHash("0".repeat(64));
        return file;
    }

    private FileVersion newVersion(FileMeta file, int number, VersionType type) {
        return FileVersion.builder()
                .fileMeta(file)
                .versionNumber(number)
                .type(type)
                .s3Key("users/1/sync-folders/1/" + file.getRelativePath() + "/versions/v" + number)
                .hash("0".repeat(64))
                .originalSize(10)
                .storedSize(10)
                .processMillis(1)
                .build();
    }

    @Test
    void 새_필드의_기본값() {
        FileMeta file = fileMetaRepository.saveAndFlush(newFile(folder, "a.txt"));
        em.clear();

        FileMeta loaded = fileMetaRepository.findById(file.getId()).orElseThrow();
        assertFalse(loaded.isDeleted());
        assertNull(loaded.getDeletedAt());
        assertEquals(0, loaded.getChangeSeq());
        assertEquals(1, loaded.getCurrentVersion());
        assertEquals(0, syncFolderRepository.findById(folder.getId()).orElseThrow().getChangeSeq());
        assertEquals("보고서", syncFolderRepository.findById(folder.getId()).orElseThrow().getName());
    }

    @Test
    void 파일은_폴더와_상대경로로_찾는다() {
        fileMetaRepository.saveAndFlush(newFile(folder, "a/x.txt"));
        fileMetaRepository.saveAndFlush(newFile(folder, "b/x.txt"));

        assertTrue(fileMetaRepository.findBySyncFolderIdAndRelativePath(folder.getId(), "a/x.txt").isPresent());
        assertTrue(fileMetaRepository.findBySyncFolderIdAndRelativePath(folder.getId(), "b/x.txt").isPresent());
        assertTrue(fileMetaRepository.findBySyncFolderIdAndRelativePath(folder.getId(), "x.txt").isEmpty());
    }

    @Test
    void 같은_폴더의_같은_경로는_유니크_제약에_걸린다() {
        fileMetaRepository.saveAndFlush(newFile(folder, "a/x.txt"));
        assertThrows(DataIntegrityViolationException.class,
                () -> fileMetaRepository.saveAndFlush(newFile(folder, "a/x.txt")));
    }

    @Test
    void 다른_폴더라면_같은_경로를_쓸_수_있다() {
        SyncFolder other = new SyncFolder();
        other.setUser(user);
        other.setFolderPath("C:/work/other");
        SyncFolder otherFolder = em.persist(other);

        fileMetaRepository.saveAndFlush(newFile(folder, "x.txt"));
        assertDoesNotThrow(() -> fileMetaRepository.saveAndFlush(newFile(otherFolder, "x.txt")),
                "다른 폴더의 같은 경로는 허용되어야 한다");
    }

    @Test
    void 버전은_파일과_번호로_유니크하고_번호순으로_조회된다() {
        FileMeta file = fileMetaRepository.saveAndFlush(newFile(folder, "a.txt"));
        fileVersionRepository.saveAndFlush(newVersion(file, 2, VersionType.DIFF));
        fileVersionRepository.saveAndFlush(newVersion(file, 1, VersionType.SNAPSHOT));
        fileVersionRepository.saveAndFlush(newVersion(file, 3, VersionType.DIFF));

        List<FileVersion> all = fileVersionRepository.findByFileMeta_IdOrderByVersionNumberAsc(file.getId());
        assertEquals(List.of(1, 2, 3), all.stream().map(FileVersion::getVersionNumber).toList());

        List<FileVersion> upTo2 = fileVersionRepository
                .findByFileMeta_IdAndVersionNumberLessThanEqualOrderByVersionNumberAsc(file.getId(), 2);
        assertEquals(List.of(1, 2), upTo2.stream().map(FileVersion::getVersionNumber).toList());

        assertThrows(DataIntegrityViolationException.class,
                () -> fileVersionRepository.saveAndFlush(newVersion(file, 2, VersionType.DIFF)));
    }

    @Test
    void 폴더_잠금_조회가_동작한다() {
        SyncFolder locked = syncFolderRepository.findByIdForUpdate(folder.getId()).orElseThrow();
        locked.setChangeSeq(locked.getChangeSeq() + 1);
        syncFolderRepository.saveAndFlush(locked);
        em.clear();

        assertEquals(1, syncFolderRepository.findById(folder.getId()).orElseThrow().getChangeSeq());
        assertTrue(syncFolderRepository.findByIdForUpdate(-1L).isEmpty());
    }
}
