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
