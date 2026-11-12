package com.capstone.xor.dto;

import lombok.AllArgsConstructor;
import lombok.Getter;

import java.util.List;

/**
 * 변경 목록 응답 (docs/design.md 2.5).
 * changes는 사건 기록이 아니라 "since 이후 바뀐 파일들의 현재 상태"다. 한 파일이 여러 번 바뀌어도 한 건만 온다.
 * 클라이언트는 changes를 모두 반영한 뒤 cursor를 다음 요청의 since로 쓴다.
 */
@Getter
@AllArgsConstructor
public class ChangesResponse {
    private final long cursor;               // 이 응답이 반영한 폴더 일련번호
    private final List<FileChange> changes;  // changeSeq 오름차순, 삭제 표시(툼스톤) 포함
}
