package com.capstone.xor.util;

import com.amazonaws.services.s3.AmazonS3;
import com.amazonaws.services.s3.model.AmazonS3Exception;
import com.amazonaws.services.s3.model.GetObjectRequest;
import com.amazonaws.services.s3.model.ObjectMetadata;
import com.amazonaws.services.s3.model.PutObjectRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

@Component
@RequiredArgsConstructor
public class FileUtil {
    private final AmazonS3 amazonS3;

    @Value("${cloud.aws.s3.bucket}")
    private String bucketName;

    /**
     * 요청 1건이 쓰는 고유한 임시 디렉터리를 만든다.
     * 동시 요청이 서로의 임시 파일을 덮어쓰지 않도록 요청마다 따로 만들고, 끝나면 deleteWorkDir로 지운다.
     */
    public Path createWorkDir() {
        try {
            return Files.createTempDirectory("xor-work-");
        } catch (IOException e) {
            throw new UncheckedIOException("임시 디렉터리 생성 실패", e);
        }
    }

    public void deleteWorkDir(Path dir) {
        if (dir != null) {
            deleteDirectoryRecursively(dir.toFile());
        }
    }

    /**
     * 다운로드 응답의 Content-Disposition 값을 만든다 (RFC 6266 / RFC 5987).
     * 한글·공백·+ % # & 등이 그대로 살아남도록 파일명을 UTF-8 퍼센트 인코딩해 filename*에 싣는다.
     * filename*을 모르는 클라이언트를 위한 filename에도 같은 인코딩 값을 넣는다(최신본 다운로드와 같은 형식).
     * 어느 쪽을 읽든 decodeURIComponent 한 번이면 원래 이름이 나온다.
     */
    public static String attachmentDisposition(String fileName) {
        // URLEncoder는 폼 인코딩이라 공백을 +로, *를 그대로 둔다. RFC 5987의 attr-char에 맞게 고친다
        String encoded = URLEncoder.encode(fileName, StandardCharsets.UTF_8)
                .replace("+", "%20")
                .replace("*", "%2A");
        return "attachment; filename=\"" + encoded + "\"; filename*=UTF-8''" + encoded;
    }

    // 로컬 파일을 S3에 업로드
    public void uploadToS3(String s3Key, Path file, String mimeType) {
        ObjectMetadata metadata = new ObjectMetadata();
        metadata.setContentType(mimeType != null ? mimeType : "application/octet-stream");
        amazonS3.putObject(new PutObjectRequest(bucketName, s3Key, file.toFile()).withMetadata(metadata));
    }

    /**
     * S3 객체를 로컬 파일로 내려받는다.
     *
     * @return 객체가 없으면 false
     */
    public boolean downloadFromS3(String s3Key, Path dest) {
        try {
            amazonS3.getObject(new GetObjectRequest(bucketName, s3Key), dest.toFile());
            return true;
        } catch (AmazonS3Exception e) {
            if (e.getStatusCode() == 404) {
                return false;
            }
            throw e;
        }
    }

    public void deleteDirectoryRecursively(File dir) {
        if (dir.isDirectory()) {
            File[] files = dir.listFiles();
            if (files != null) {
                for (File file : files) {
                    deleteDirectoryRecursively(file);
                }
            }
        }
        if (!dir.delete() && dir.exists()) {
            System.err.println("임시 파일/디렉터리 삭제 실패: " + dir.getAbsolutePath());
        }
    }

    // S3 내 파일 복사
    public void copyInS3(String srcKey, String destKey) {
        amazonS3.copyObject(bucketName, srcKey, bucketName, destKey);
    }

    // S3 파일 삭제
    public void deleteFromS3(String key) {
        amazonS3.deleteObject(bucketName, key);
    }
}
