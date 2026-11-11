package com.capstone.xor.controller;

import com.capstone.xor.service.S3Service;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/s3")
@RequiredArgsConstructor
public class S3Controller {
    private final S3Service s3Service;

    // Presigned URL 발급 (다운로드). 본인 소유 키(users/{본인 ID}/…)에 대해서만 발급한다
    @GetMapping("/presigned-download")
    public String getPresignedDownloadUrl(
            @RequestParam("key") String key,
            @RequestParam(value = "expire", defaultValue = "15") int expireMinutes,
            Authentication authentication) {

        Long authenticatedUserId = (Long) authentication.getDetails();
        String ownPrefix = "users/" + authenticatedUserId + "/";
        if (!key.startsWith(ownPrefix) || key.contains("..")) {
            throw new AccessDeniedException("접근 권한이 없습니다.");
        }
        if (expireMinutes < 1 || expireMinutes > 60 * 24) {
            throw new IllegalArgumentException("만료 시간은 1분 이상 1440분 이하여야 합니다.");
        }
        return s3Service.generatePresignedUrl(key, expireMinutes);
    }
}
