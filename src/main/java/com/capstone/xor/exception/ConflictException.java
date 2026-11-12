package com.capstone.xor.exception;

import com.capstone.xor.dto.FileChange;
import com.capstone.xor.dto.SyncFolderResponse;
import lombok.Getter;

/**
 * 서버의 현재 상태와 맞부딪힌 요청 (409). 응답 본문의 current에 서버의 현재 상태를 싣는다.
 *   - 업로드·삭제의 baseVersion이 서버 현재 버전과 다를 때: current = FileChange (서버에 파일이 없으면 null)
 *   - 같은 이름의 동기화 폴더가 이미 있을 때: current = 기존 폴더(SyncFolderResponse)
 */
@Getter
public class ConflictException extends RuntimeException {

    private final transient Object current;

    public ConflictException(String message, FileChange current) {
        super(message);
        this.current = current;
    }

    public ConflictException(String message, SyncFolderResponse current) {
        super(message);
        this.current = current;
    }

    // 파일 충돌일 때의 현재 상태 (폴더 충돌이거나 서버에 파일이 없으면 null)
    public FileChange getCurrentFile() {
        return current instanceof FileChange fileChange ? fileChange : null;
    }
}
