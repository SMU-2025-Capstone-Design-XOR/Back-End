package com.capstone.xor.dto;

import com.capstone.xor.entity.FileMeta;
import lombok.Getter;

import java.time.LocalDateTime;

// 파일 1개의 현재 서버 상태. 409 응답 본문과 (이후 단계의) 변경 목록에 쓴다
@Getter
public class FileChange {
    private final Long fileId;
    private final String relativePath;
    private final int version;
    private final String hash;
    private final Long size;
    private final boolean deleted;
    private final boolean purged;             // 영구 삭제됨: 버전 기록이 없어 되살릴 수 없다
    private final LocalDateTime purgeDueAt;   // 자동 영구 삭제 예정 시각 (예정이 없으면 null)
    private final LocalDateTime lastModified;
    private final String deviceId;
    private final long changeSeq;

    public FileChange(FileMeta fileMeta) {
        this.fileId = fileMeta.getId();
        this.relativePath = fileMeta.getRelativePath();
        this.version = fileMeta.getCurrentVersion();
        this.hash = fileMeta.getHash();
        this.size = fileMeta.getSize();
        this.deleted = fileMeta.isDeleted();
        this.purged = fileMeta.getPurgedAt() != null;
        this.purgeDueAt = fileMeta.getPurgeDueAt();
        this.lastModified = fileMeta.getLastModified();
        this.deviceId = fileMeta.getLastDeviceId();
        this.changeSeq = fileMeta.getChangeSeq();
    }
}
