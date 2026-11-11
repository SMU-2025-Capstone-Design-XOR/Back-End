package com.capstone.xor.dto;

public enum UploadStatus {
    CREATED,   // 새 파일 (v1)
    UPDATED,   // 새 버전 생성
    UNCHANGED  // 서버와 내용이 같아 아무것도 저장하지 않음
}
