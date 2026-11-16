package com.capstone.xor.service;

import com.capstone.xor.entity.FileVersion;
import com.capstone.xor.entity.VersionType;
import com.capstone.xor.exception.ResourceNotFoundException;
import com.capstone.xor.repository.FileVersionRepository;
import com.capstone.xor.util.FileUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 버전 복원: 가장 가까운 스냅샷 찾기 → DIFF 번들을 순서대로 적용 → 해시 검증.
 * 판정·diff·번들 처리는 VersionCodec이 맡는다.
 */
@Service
@RequiredArgsConstructor
public class DiffService {

    private final FileVersionRepository fileVersionRepository;
    private final FileUtil fileUtil;
    private final VersionCodec versionCodec;

    /**
     * 복원 결과. file은 요청 전용 임시 디렉터리 workDir 안에 있다.
     * 호출자는 응답을 다 보낸 뒤 workDir을 지워야 한다 (FileUtil.deleteWorkDir).
     */
    public record RestoredFile(Path file, Path workDir) {
    }

    /**
     * 파일을 대상 버전으로 복원해 임시 파일로 돌려준다.
     * 복원 결과의 해시가 저장 당시와 다르면 파일을 돌려주지 않고 예외를 던진다.
     * 실패하면 임시 디렉터리는 여기서 지운다. 성공했을 때의 정리는 호출자 몫이다.
     */
    public RestoredFile restoreFileToVersion(Long fileMetaId, int targetVersion) {
        List<FileVersion> versions = fileVersionRepository
                .findByFileMeta_IdAndVersionNumberLessThanEqualOrderByVersionNumberAsc(fileMetaId, targetVersion);
        if (versions.isEmpty() || versions.get(versions.size() - 1).getVersionNumber() != targetVersion) {
            throw new ResourceNotFoundException("버전을 찾을 수 없습니다: v" + targetVersion);
        }

        // 대상 버전 이하에서 가장 가까운 스냅샷
        int start = -1;
        for (int i = versions.size() - 1; i >= 0; i--) {
            if (versions.get(i).getType() == VersionType.SNAPSHOT) {
                start = i;
                break;
            }
        }
        if (start == -1) {
            throw new IllegalStateException("버전 " + targetVersion + " 복원 실패: 기준이 되는 스냅샷이 없습니다.");
        }

        Path workDir = fileUtil.createWorkDir();
        try {
            FileVersion snapshot = versions.get(start);
            Path current = workDir.resolve("v" + snapshot.getVersionNumber());
            if (snapshot.getS3Key().endsWith(VersionCodec.SNAPSHOT_GZIP_SUFFIX)) {
                // 일반 텍스트 파일의 스냅샷은 gzip으로 저장돼 있다. 풀어서 원본으로 만든다
                Path packed = workDir.resolve("v" + snapshot.getVersionNumber() + ".gz");
                download(snapshot, packed);
                try {
                    versionCodec.gunzipSnapshot(packed, current);
                } catch (VersionCodec.CodecException e) {
                    throw new IllegalStateException("버전 " + targetVersion + " 복원 실패 (v"
                            + snapshot.getVersionNumber() + " 스냅샷): " + e.getMessage(), e);
                }
                Files.deleteIfExists(packed);
            } else {
                download(snapshot, current);
            }

            // 스냅샷 이후의 DIFF 번들을 버전 순으로 적용
            for (int i = start + 1; i < versions.size(); i++) {
                FileVersion version = versions.get(i);
                if (version.getVersionNumber() != versions.get(i - 1).getVersionNumber() + 1) {
                    throw new IllegalStateException("버전 " + targetVersion + " 복원 실패: v"
                            + (versions.get(i - 1).getVersionNumber() + 1) + " 기록이 없습니다.");
                }
                Path bundle = workDir.resolve("v" + version.getVersionNumber() + ".diff.zip");
                download(version, bundle);
                Path next = workDir.resolve("v" + version.getVersionNumber());
                try {
                    versionCodec.applyBundle(current, bundle, next);
                } catch (VersionCodec.CodecException e) {
                    throw new IllegalStateException("버전 " + targetVersion + " 복원 실패 (v"
                            + version.getVersionNumber() + " 적용 중): " + e.getMessage(), e);
                }
                Files.deleteIfExists(current);
                Files.deleteIfExists(bundle);
                current = next;
            }

            verify(versions.get(versions.size() - 1), current);
            return new RestoredFile(current, workDir);
        } catch (IOException e) {
            fileUtil.deleteWorkDir(workDir);
            throw new UncheckedIOException("버전 " + targetVersion + " 복원 중 파일 오류", e);
        } catch (RuntimeException e) {
            fileUtil.deleteWorkDir(workDir);
            throw e;
        }
    }

    private void download(FileVersion version, Path dest) {
        if (!fileUtil.downloadFromS3(version.getS3Key(), dest)) {
            throw new IllegalStateException("버전 " + version.getVersionNumber() + "의 저장 객체가 없습니다.");
        }
    }

    /**
     * 복원 결과를 저장 당시의 해시와 비교한다.
     * OOXML의 DIFF 버전은 파트를 다시 압축해 만들므로 바이트가 아니라 contentHash(파트 이름·내용)로 비교한다.
     */
    private void verify(FileVersion target, Path restored) {
        boolean matches;
        if (target.getType() == VersionType.DIFF && target.getContentHash() != null) {
            try {
                matches = target.getContentHash().equals(versionCodec.contentHash(restored));
            } catch (VersionCodec.CodecException e) {
                matches = false;
            }
        } else {
            matches = target.getHash().equals(VersionCodec.sha256Hex(restored));
        }
        if (!matches) {
            throw new IllegalStateException("버전 " + target.getVersionNumber() + " 복원 검증 실패");
        }
    }
}
