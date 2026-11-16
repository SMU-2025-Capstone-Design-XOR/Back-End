package com.capstone.xor.entity;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;

import java.time.LocalDateTime;

/**
 * 파일의 버전 1개 = 1행 (기존 VersionMetadata를 대체).
 * SNAPSHOT이면 s3Key는 원본 전체본(일반 텍스트 파일은 gzip한 .full.gz), DIFF이면 번들(zip) 1개를 가리킨다.
 */
@Entity
@Table(name = "file_versions",
        uniqueConstraints = @UniqueConstraint(
                name = "uk_file_versions_file_version",
                columnNames = {"file_id", "version_number"}))
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class FileVersion {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "file_id", nullable = false)
    @OnDelete(action = OnDeleteAction.CASCADE)
    private FileMeta fileMeta;

    @Column(name = "version_number", nullable = false)
    private int versionNumber;

    // SNAPSHOT(전체본) / DIFF(번들)
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private VersionType type;

    // 이 버전의 S3 객체 1개
    @Column(nullable = false, length = 2048)
    private String s3Key;

    // 업로드된 원본 바이트의 SHA-256
    @Column(nullable = false, length = 64)
    private String hash;

    // OOXML 전용: 파트 이름순 (이름, 파트 SHA-256)을 이어 붙여 다시 해시한 값
    @Column(length = 64)
    private String contentHash;

    // 원본 크기
    @Column(nullable = false)
    private long originalSize;

    // 이 버전 때문에 실제로 저장된 바이트 (latest 사본 제외)
    @Column(nullable = false)
    private long storedSize;

    // 서버가 diff·저장에 쓴 시간(ms)
    @Column(nullable = false)
    private long processMillis;

    @Column(length = 64)
    private String deviceId;

    private String deviceName;

    @Builder.Default
    private LocalDateTime createdAt = LocalDateTime.now();

    // 충돌을 거쳐 저장된 버전이면 맞부딪힌 버전 번호, 아니면 null
    private Integer conflictWith;

    // 버전 메모의 최대 길이(글자 수)
    public static final int NOTE_MAX_LENGTH = 500;

    // 사용자가 적은 버전 메모 (없으면 null). 서버에 두어 다른 기기에서도 보인다
    @Column(length = NOTE_MAX_LENGTH)
    private String note;
}
