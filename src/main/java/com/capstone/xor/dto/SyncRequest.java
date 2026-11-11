package com.capstone.xor.dto;

import lombok.Getter;
import lombok.Setter;

import java.util.List;

@Getter
@Setter
public class SyncRequest {
    private List<FileMetaDTO> clientFiles; // 클라이언트가 서버에 보내는 현재 폴더 내 파일들의 메타데이터 목록
    // deletedFileIds는 소유자 확인 없이 파일을 지우던 경로라 제거했다. 삭제는 DELETE …/files/{fileId}만 쓴다
}
