package com.capstone.xor.dto;

import com.capstone.xor.entity.VersionType;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

// 버전 목록의 1행 = 버전 1개
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class VersionDTO {
    private Long versionId; // FileVersion의 id
    private int versionNumber; // 버전 번호
    private VersionType versionType; // SNAPSHOT or DIFF
    private long originalSize; // 원본 크기
    private long storedSize; // 이 버전 때문에 실제로 저장된 크기
    private String hash; // 원본 SHA-256
    private String deviceId; // 저장한 기기 ID (X-Device-Id)
    private String deviceName; // 저장한 기기 이름
    private LocalDateTime createdDate; // 생성 일시
    private Integer conflictWith; // 충돌을 거쳐 저장된 버전이면 맞부딪힌 버전 번호
    private String note; // 버전 메모 (없으면 null)
}
