package com.capstone.xor.exception;

import com.capstone.xor.dto.FileChange;
import lombok.Getter;

/**
 * 업로드의 baseVersion이 서버 현재 버전과 다를 때 (409).
 * current는 서버의 현재 메타데이터이고, 서버에 파일이 없으면 null이다.
 */
@Getter
public class ConflictException extends RuntimeException {

    private final transient FileChange current;

    public ConflictException(String message, FileChange current) {
        super(message);
        this.current = current;
    }
}
