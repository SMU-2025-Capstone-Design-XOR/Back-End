package com.capstone.xor.service;

import com.amazonaws.services.s3.model.AmazonS3Exception;
import com.capstone.xor.dto.SyncFolderResponse;
import com.capstone.xor.entity.SyncFolder;
import com.capstone.xor.entity.User;
import com.capstone.xor.exception.ConflictException;
import com.capstone.xor.repository.FileMetaRepository;
import com.capstone.xor.repository.SyncFolderRepository;
import com.capstone.xor.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class SyncFolderServiceTest {

    @Mock
    private SyncFolderRepository syncFolderRepository;

    @Mock
    private FileMetaRepository fileMetaRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private FileService fileService;

    @InjectMocks
    private SyncFolderService syncFolderService;

    private static User user(long id) {
        User user = new User();
        user.setId(id);
        return user;
    }

    private static SyncFolder folder(long id, User owner, String name, String folderPath) {
        SyncFolder folder = new SyncFolder();
        folder.setId(id);
        folder.setUser(owner);
        folder.setName(name);
        folder.setFolderPath(folderPath);
        folder.setCreatedAt(new Date());
        return folder;
    }

    // 싱크 폴더 저장 테스트
    @Test
    void saveSyncFolder_shouldSaveAndReturnSyncFolder() {
        User mockUser = user(1L);
        when(userRepository.findById(1L)).thenReturn(Optional.of(mockUser));
        when(syncFolderRepository.save(any(SyncFolder.class))).thenAnswer(inv -> {
            SyncFolder saved = inv.getArgument(0);
            saved.setId(1L);
            return saved;
        });

        SyncFolderResponse savedSyncFolder = syncFolderService.saveSyncFolder(1L, "/home/user/sync-folder");

        assertNotNull(savedSyncFolder);
        assertEquals(1L, savedSyncFolder.getId());
        assertEquals("/home/user/sync-folder", savedSyncFolder.getFolderPath());
        assertEquals(mockUser.getId(), savedSyncFolder.getUserId());
        // 폴더 경로의 마지막 요소가 name으로 저장되고 응답에도 나온다
        assertEquals("sync-folder", savedSyncFolder.getName());
    }

    @Test
    void 폴더_이름은_경로의_마지막_요소이고_NFC로_맞춘다() {
        when(userRepository.findById(1L)).thenReturn(Optional.of(user(1L)));
        when(syncFolderRepository.save(any(SyncFolder.class))).thenAnswer(inv -> inv.getArgument(0));

        assertEquals("보고서", syncFolderService.saveSyncFolder(1L, "C:\\Users\\me\\Documents\\보고서").getName());
        assertEquals("보고서", syncFolderService.saveSyncFolder(1L, "/Users/me/보고서/").getName());

        // macOS가 주는 자모 분리(NFD) 경로도 같은 이름이 된다
        String nfdPath = Normalizer.normalize("/Users/me/보고서", Normalizer.Form.NFD);
        ArgumentCaptor<String> nameCaptor = ArgumentCaptor.forClass(String.class);
        assertEquals("보고서", syncFolderService.saveSyncFolder(1L, nfdPath).getName());
        verify(syncFolderRepository, atLeastOnce()).findFirstByUserIdAndName(any(), nameCaptor.capture());
        assertTrue(nameCaptor.getAllValues().stream().allMatch("보고서"::equals));
    }

    @Test
    void 같은_이름의_폴더가_이미_있으면_409와_기존_폴더를_돌려준다() {
        User mockUser = user(1L);
        SyncFolder existing = folder(7L, mockUser, "보고서", "C:\\Users\\me\\Documents\\보고서");
        when(userRepository.findById(1L)).thenReturn(Optional.of(mockUser));
        when(syncFolderRepository.findFirstByUserIdAndName(1L, "보고서")).thenReturn(Optional.of(existing));

        // 다른 기기가 다른 위치의 같은 이름 폴더를 등록하려는 경우
        ConflictException e = assertThrows(ConflictException.class,
                () -> syncFolderService.saveSyncFolder(1L, "/Users/me/Desktop/보고서"));

        SyncFolderResponse current = assertInstanceOf(SyncFolderResponse.class, e.getCurrent());
        assertEquals(7L, current.getId());
        assertEquals("보고서", current.getName());
        verify(syncFolderRepository, never()).save(any(SyncFolder.class));
    }

    @Test
    void 경로가_비었거나_이름을_알_수_없으면_거부한다() {
        assertThrows(IllegalArgumentException.class, () -> syncFolderService.saveSyncFolder(1L, null));
        assertThrows(IllegalArgumentException.class, () -> syncFolderService.saveSyncFolder(1L, "  "));

        when(userRepository.findById(1L)).thenReturn(Optional.of(user(1L)));
        assertThrows(IllegalArgumentException.class, () -> syncFolderService.saveSyncFolder(1L, "/"));
        verify(syncFolderRepository, never()).save(any(SyncFolder.class));
    }

    // 특정 유저의 모든 싱크 폴더 조회 테스트
    @Test
    void getFoldersByUser_ShouldReturnListOfFolders() {
        User mockUser = user(1L);
        List<SyncFolder> mockFolders = Arrays.asList(
                folder(1L, mockUser, "sync-folder", "/home/user/sync-folder"),
                folder(2L, mockUser, "documents", "/home/user/documents"));

        when(userRepository.findById(1L)).thenReturn(Optional.of(mockUser));
        when(syncFolderRepository.findByUser(mockUser)).thenReturn(mockFolders);

        List<SyncFolderResponse> folderDTOs = syncFolderService.getFoldersByUser(1L);

        // 다른 기기는 이 목록의 id와 name으로 같은 폴더에 연결한다
        assertEquals(2, folderDTOs.size());
        assertEquals(1L, folderDTOs.get(0).getId());
        assertEquals("sync-folder", folderDTOs.get(0).getName());
        assertEquals("documents", folderDTOs.get(1).getName());
    }

    @Test
    void deleteSyncFolder_ShouldDeleteFolderAndAllFiles() {
        SyncFolder mockSyncFolder = folder(10L, user(1L), "path", "/test/path");
        when(syncFolderRepository.findByIdForUpdate(10L)).thenReturn(Optional.of(mockSyncFolder));

        syncFolderService.deleteSyncFolder(1L, 10L);

        // S3는 폴더 접두사 아래를 통째로 지운다: 삭제 표시된 파일·버전 객체까지 포함된다.
        // 끝의 '/' 덕분에 폴더 1이 폴더 10의 객체를 건드리지 않는다
        InOrder order = inOrder(fileService, fileMetaRepository, syncFolderRepository);
        order.verify(fileService).deleteAllS3ObjectsWithPrefix("users/1/sync-folders/10/");
        order.verify(fileMetaRepository).deleteAllBySyncFolderId(10L);
        order.verify(syncFolderRepository).delete(mockSyncFolder);
    }

    @Test
    void deleteSyncFolder_WhenS3DeleteFails_ShouldPropagateAndKeepDB() {
        SyncFolder mockSyncFolder = folder(10L, user(1L), "path", "/test/path");
        when(syncFolderRepository.findByIdForUpdate(10L)).thenReturn(Optional.of(mockSyncFolder));
        doThrow(new AmazonS3Exception("S3 삭제 실패"))
                .when(fileService).deleteAllS3ObjectsWithPrefix("users/1/sync-folders/10/");

        // 예외가 그대로 전파되고(트랜잭션 롤백), DB 삭제는 수행되지 않는다
        assertThrows(AmazonS3Exception.class, () -> syncFolderService.deleteSyncFolder(1L, 10L));

        verify(fileMetaRepository, never()).deleteAllBySyncFolderId(any());
        verify(syncFolderRepository, never()).delete(any(SyncFolder.class));
    }

    @Test
    void deleteSyncFolder_WithNonExistentFolder_ShouldThrowException() {
        when(syncFolderRepository.findByIdForUpdate(999L)).thenReturn(Optional.empty());

        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> syncFolderService.deleteSyncFolder(1L, 999L)
        );

        assertEquals("존재하지 않는 폴더 입니다.", exception.getMessage());
        verify(fileService, never()).deleteAllS3ObjectsWithPrefix(any());
        verify(fileMetaRepository, never()).deleteAllBySyncFolderId(any());
    }

    @Test
    void deleteSyncFolder_WithWrongUser_ShouldThrowException() {
        SyncFolder othersFolder = folder(10L, user(2L), "path", "/test/path");
        when(syncFolderRepository.findByIdForUpdate(10L)).thenReturn(Optional.of(othersFolder));

        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> syncFolderService.deleteSyncFolder(1L, 10L) // 사용자 ID 1로 요청
        );

        assertEquals("이 폴더는 해당 사용자의 싱크 폴더가 아닙니다.", exception.getMessage());
        verify(fileService, never()).deleteAllS3ObjectsWithPrefix(any());
        verify(fileMetaRepository, never()).deleteAllBySyncFolderId(any());
    }
}
