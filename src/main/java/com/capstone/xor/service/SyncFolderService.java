package com.capstone.xor.service;

import com.capstone.xor.dto.SyncFolderResponse;
import com.capstone.xor.entity.SyncFolder;
import com.capstone.xor.entity.User;
import com.capstone.xor.exception.ConflictException;
import com.capstone.xor.repository.FileMetaRepository;
import com.capstone.xor.repository.SyncFolderRepository;
import com.capstone.xor.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.text.Normalizer;
import java.util.List;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class SyncFolderService {

    private final SyncFolderRepository syncFolderRepository;
    private final UserRepository userRepository;
    private final FileMetaRepository fileMetaRepository;
    private final FileService fileService;

    /**
     * 싱크 폴더 등록.
     * 폴더는 id로 식별하고, 이름(folderPath의 마지막 요소)은 사용자 안에서 하나뿐이어야 한다.
     * 다른 기기는 폴더를 새로 등록하지 않고 목록(GET)에서 id를 받아 `~/XOR/{사용자명}/{폴더 이름}`에 연결하므로,
     * 이름이 겹치면 두 폴더가 같은 로컬 위치를 가리키게 된다.
     * 같은 이름이 이미 있으면 409와 함께 기존 폴더를 current로 돌려준다(클라이언트는 그 id에 연결하거나 다른 이름을 고른다).
     */
    @Transactional
    public SyncFolderResponse saveSyncFolder(Long userId, String folderPath) {
        if (folderPath == null || folderPath.isBlank()) {
            throw new IllegalArgumentException("폴더 경로가 없습니다.");
        }
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("존재하지 않는 사용자 입니다."));

        String name = extractFolderName(folderPath);
        Optional<SyncFolder> existing = syncFolderRepository.findFirstByUserIdAndName(userId, name);
        if (existing.isPresent()) {
            throw new ConflictException("같은 이름의 동기화 폴더가 이미 있습니다: " + name,
                    new SyncFolderResponse(existing.get()));
        }

        SyncFolder syncFolder = new SyncFolder();
        syncFolder.setUser(user);
        syncFolder.setName(name);
        syncFolder.setFolderPath(folderPath);
        SyncFolder savedSyncFolder = syncFolderRepository.save(syncFolder);

        return new SyncFolderResponse(savedSyncFolder);
    }

    // 폴더 경로의 마지막 요소를 폴더 이름으로 쓴다 (예: C:\Users\me\보고서 → 보고서). macOS의 자모 분리 표기는 NFC로 맞춘다
    private String extractFolderName(String folderPath) {
        String normalized = folderPath.trim().replace('\\', '/');
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        String name = normalized.substring(normalized.lastIndexOf('/') + 1);
        if (name.isEmpty()) {
            throw new IllegalArgumentException("폴더 이름을 알 수 없는 경로입니다: " + folderPath);
        }
        return Normalizer.normalize(name, Normalizer.Form.NFC);
    }

    // 특정 유저의 모든 싱크 폴더 조회
    public List<SyncFolderResponse> getFoldersByUser(Long userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("존재하지 않는 사용자 입니다."));

        return syncFolderRepository.findByUser(user).stream()
                .map(SyncFolderResponse::new) // 각 SyncFolder 엔티티를 SyncFolderDTO로 변환
                .toList();
    }


    /**
     * 싱크 폴더 삭제: S3 객체와 DB 기록을 모두 지운다.
     * S3는 파일별이 아니라 폴더 접두사 `users/{userId}/sync-folders/{folderId}/` 아래를 통째로 지운다.
     * 삭제 표시된 파일의 객체, 버전 객체, DB에 기록되지 못한 객체까지 남지 않는다.
     * 폴더 행 잠금을 잡아 진행 중인 업로드·삭제와 겹치지 않게 한다.
     */
    @Transactional
    public void deleteSyncFolder(Long userId, Long folderId) {
        // 폴더 존재 및 권한 확인
        SyncFolder folder = syncFolderRepository.findByIdForUpdate(folderId)
                .orElseThrow(() -> new IllegalArgumentException("존재하지 않는 폴더 입니다."));

        if (!folder.getUser().getId().equals(userId)) {
            throw new IllegalArgumentException("이 폴더는 해당 사용자의 싱크 폴더가 아닙니다.");
        }

        // S3: 폴더 아래 전부 삭제. 끝의 '/'가 있어야 폴더 1이 폴더 10의 객체를 건드리지 않는다
        fileService.deleteAllS3ObjectsWithPrefix(String.format("users/%d/sync-folders/%d/", userId, folderId));

        // db에서 메타데이터 삭제 (버전 기록은 FK의 ON DELETE CASCADE로 함께 지워진다)
        fileMetaRepository.deleteAllBySyncFolderId(folderId);

        // 싱크 폴더 자체 삭제
        syncFolderRepository.delete(folder);

        System.out.println("싱크폴더 삭제 완료: " + folder.getName() + " (id " + folderId + ")");
    }
}
