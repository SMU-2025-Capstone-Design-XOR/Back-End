package com.capstone.xor.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

@Entity
@Table(name = "files",
        uniqueConstraints = @UniqueConstraint(
                name = "uk_files_folder_path",
                columnNames = {"sync_folder_id", "relative_path"}))
@Getter
@Setter
@NoArgsConstructor
public class FileMeta {

    // relativePath 최대 길이 (utf8mb4 유니크 인덱스 한도 3072바이트 안쪽)
    public static final int MAX_RELATIVE_PATH_LENGTH = 700;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    // 파일명만. 더 이상 식별에 쓰지 않는다
    @Column(nullable = false)
    private String originalName;

    // 폴더 기준 경로 (파일명 포함, '/' 구분, NFC 정규화). 폴더 안에서 파일을 식별한다
    @Column(name = "relative_path", nullable = false, length = MAX_RELATIVE_PATH_LENGTH)
    private String relativePath;

    // 최신 전체본(latest)의 S3 키
    @Column(length = 2048)
    private String s3Key;

    // 파일 크기
    private Long size;

    // 파일 타임
    private String mimeType;

    // 파일 해시값
    @Column(length = 64) // SHA-256 해시는 64자
    private String hash;

    // 현재 파일의 버전 (최초 1로 시작)
    @Column(nullable = false)
    private int currentVersion = 1;

    // 삭제 표시(툼스톤). 행과 버전 기록은 남긴다
    @Column(nullable = false)
    private boolean deleted = false;

    private LocalDateTime deletedAt;

    // 삭제된 파일이 자동으로 영구 삭제될 시각 (삭제할 때 정한다). 살아 있는 파일과 자동 영구 삭제를 끈 동안 지운 파일은 null
    private LocalDateTime purgeDueAt;

    // 영구 삭제한 시각. S3 객체와 버전 기록은 지워졌고, 다른 기기에 삭제를 알리기 위한 이 행만 남아 있다
    private LocalDateTime purgedAt;

    // 이 파일이 마지막으로 바뀐 시점의 폴더 일련번호
    @Column(nullable = false)
    private long changeSeq = 0L;

    // 마지막으로 바꾼 기기
    @Column(length = 64)
    private String lastDeviceId;

    // 업로드한 사용자
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    // 소속 폴더
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "sync_folder_id", nullable = false)
    private SyncFolder syncFolder;

    // 생성 시간
    private LocalDateTime createdAt = LocalDateTime.now();

    // 마지막 수정 시간
    private LocalDateTime lastModified = LocalDateTime.now();

    // 마지막 동기화 시간
    private LocalDateTime lastSyncTime = LocalDateTime.now();
}
