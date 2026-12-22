package com.capstone.xor.service;

import com.capstone.xor.repository.FileMetaRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * 보관 기한이 지난 삭제 파일을 자동으로 영구 삭제한다 (docs/design.md 2.5 영구 삭제).
 * 정해진 시각이 아니라 "서버를 띄운 1분 뒤와 그 뒤 24시간마다" 돌려서, 늘 켜 두지 않는 서버에서도 거르지 않는다.
 */
@Component
@RequiredArgsConstructor
public class TrashPurgeScheduler {

    private final FileMetaRepository fileMetaRepository;
    private final FileService fileService;

    @Value("${xor.trash.retention-days:30}")
    private int retentionDays;

    @Scheduled(initialDelayString = "PT1M", fixedDelayString = "PT24H")
    public void purgeExpired() {
        purgeExpired(LocalDateTime.now());
    }

    void purgeExpired(LocalDateTime now) {
        if (retentionDays <= 0) {
            return;
        }
        // 기한 없이 삭제된 파일은 바로 지우지 않고 지금부터 보관 기간을 온전히 준다
        int assigned = fileMetaRepository.assignMissingPurgeDueAt(now.plusDays(retentionDays));

        int purged = 0;
        int failed = 0;
        for (FileMetaRepository.PurgeTarget target : fileMetaRepository.findPurgeTargets(now)) {
            try {
                // 파일마다 따로 커밋한다. 하나가 실패해도 나머지는 지우고, 실패한 파일은 다음 실행에서 다시 시도한다
                if (fileService.purgeExpiredFile(target.getUserId(), target.getFolderId(), target.getFileId(), now)) {
                    purged++;
                }
            } catch (RuntimeException e) {
                failed++;
                System.err.println("[영구 삭제] 실패, 다음 실행에서 다시 시도: fileId " + target.getFileId() + " (" + e + ")");
            }
        }
        if (assigned + purged + failed > 0) {
            System.out.printf("[영구 삭제] 기한 경과 %d개 삭제, 실패 %d개, 기한 새로 지정 %d개%n", purged, failed, assigned);
        }
    }
}
