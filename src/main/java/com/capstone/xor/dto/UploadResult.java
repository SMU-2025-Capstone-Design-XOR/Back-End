package com.capstone.xor.dto;

import lombok.AllArgsConstructor;
import lombok.Getter;

// 업로드 응답 (docs/design.md 2.5 API 표)
@Getter
@AllArgsConstructor
public class UploadResult {
    private final Long fileId;
    private final String relativePath; // 폴더 기준 실제 경로 (파일명 포함)
    private final int version;
    private final String hash;
    private final long changeSeq;      // 폴더의 현재 일련번호
    private final UploadStatus status;
}
