package com.capstone.xor.service;

import com.capstone.xor.dto.UploadResult;
import com.capstone.xor.entity.FileVersion;
import com.capstone.xor.entity.VersionType;
import com.capstone.xor.util.FileUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * 스냅샷 주기 K의 절충 실험 (docs/design.md 5.2). 테스트가 아니라 측정 도구라서 환경변수가 있을 때만 돈다.
 *
 * 실행 (Back-End/ 에서. 서버가 떠 있으면 -PbuildDir로 빌드 폴더를 따로 쓴다):
 *   XOR_EXP_DATASET=<데이터셋 폴더> XOR_EXP_OUT=<결과 폴더> ./gradlew cleanTest test \
 *       --tests "com.capstone.xor.service.SnapshotIntervalExperiment" -PbuildDir=<임시 폴더>
 *   선택: XOR_EXP_ONLY=<계열 이름 앞부분>, XOR_EXP_SKIP=<건너뛸 계열 이름, 쉼표로 구분>, XOR_EXP_REPS=<복원 반복 횟수, 기본 5>
 *   (5MB 텍스트 계열은 번들 하나에 수 초가 걸려 K=끔에서 복원만 수십 분이 든다. 필요하면 XOR_EXP_SKIP=txt-5m-r01)
 *
 * 방법: DB와 S3를 메모리로 바꾼 실제 FileService·DiffService(InMemoryStorageTestBase)에 데이터셋의 버전 이력을
 * K ∈ {1, 3, 5, 10, 20, 끔(0)}마다 처음부터 다시 올리고, 총 저장량과 모든 버전의 복원 시간을 잰다(source=service).
 * 복원 시간에는 네트워크·S3 왕복이 없다. 번들 적용과 해시 검증, 임시 파일 입출력만 들어 있다.
 *
 * 누적 크기 규칙(규칙 2)은 제품 코드에서 끌 수 없으므로, 같은 VersionCodec으로 규칙을 그대로 따라 한 모의 계산을
 * 함께 돌린다(source=sim, rule2=on/off). rule2=on의 모의 결과가 실제 서비스의 버전별 방식·크기와 같은지
 * sim_matches_service 열에 적는다. 연속한 두 버전 사이의 번들은 K나 규칙과 무관하므로 계열마다 한 번만 만든다.
 *
 * 결과: <결과 폴더>/k-tradeoff.csv
 */
@EnabledIfEnvironmentVariable(named = "XOR_EXP_DATASET", matches = ".+")
class SnapshotIntervalExperiment extends InMemoryStorageTestBase {

    private static final int[] INTERVALS = {1, 3, 5, 10, 20, 0};
    private final VersionCodec codec = new VersionCodec();
    private int reps;

    private record Series(String name, String type, String ratio, String fileName, List<Path> files) {
    }

    // 버전 하나의 저장 방식과 크기
    private record Stored(boolean snapshot, long storedSize) {
    }

    private record Timing(double meanMs, double maxMs) {
    }

    @Test
    void measure() throws IOException {
        Path dataset = Path.of(System.getenv("XOR_EXP_DATASET"));
        Path outDir = Path.of(System.getenv().getOrDefault("XOR_EXP_OUT", "build/experiment"));
        String only = System.getenv().getOrDefault("XOR_EXP_ONLY", "");
        reps = Integer.parseInt(System.getenv().getOrDefault("XOR_EXP_REPS", "5"));
        Files.createDirectories(outDir);

        List<String> skip = Arrays.asList(System.getenv().getOrDefault("XOR_EXP_SKIP", "").split(","));
        List<Series> all = loadSeries(dataset, only).stream().filter(x -> !skip.contains(x.name())).toList();
        Path scratch = Files.createTempDirectory("xor-exp-");
        try (PrintWriter out = new PrintWriter(Files.newBufferedWriter(outDir.resolve("k-tradeoff.csv"), StandardCharsets.UTF_8))) {
            out.print('﻿');
            out.println("series,type,ratio_pct,k,rule2,source,versions,snapshots,diffs,max_chain,full_sum,stored_sum,"
                    + "latest_size,saving_vs_full_pct,restore_ms_mean,restore_ms_max,sim_matches_service");
            warmUp(all.get(0), scratch);
            for (Series series : all) {
                System.out.println("[실험] " + series.name());
                long[] sizes = new long[series.files().size()];
                for (int i = 0; i < sizes.length; i++) {
                    sizes[i] = Files.size(series.files().get(i));
                }
                Path[] bundles = buildBundles(series, scratch.resolve(series.name()));
                // 스냅샷으로 저장할 때의 객체: 일반 텍스트 파일은 gzip(작아질 때만), 그 밖에는 원본. packed[i]가 null이면 원본 그대로
                Path[] packed = new Path[sizes.length];
                long[] snapSizes = new long[sizes.length];
                for (int i = 0; i < sizes.length; i++) {
                    Path file = series.files().get(i);
                    packed[i] = codec.gzipSnapshotIfSmaller(file, codec.classify(file, series.fileName()),
                            scratch.resolve(series.name()).resolve("s" + i + ".gz"));
                    snapSizes[i] = packed[i] == null ? sizes[i] : Files.size(packed[i]);
                }

                for (int k : INTERVALS) {
                    List<Stored> service = runService(series, k);
                    Timing serviceTiming = timeServiceRestores(series);
                    List<Stored> simOn = simulate(series, sizes, snapSizes, bundles, k, true);
                    List<Stored> simOff = simulate(series, sizes, snapSizes, bundles, k, false);
                    boolean same = service.equals(simOn);

                    writeRow(out, series, k, "on", "service", sizes, service, serviceTiming, String.valueOf(same));
                    writeRow(out, series, k, "on", "sim", sizes, simOn, timeSimRestores(series, bundles, packed, simOn, scratch), "");
                    writeRow(out, series, k, "off", "sim", sizes, simOff, timeSimRestores(series, bundles, packed, simOff, scratch), "");
                    out.flush();
                }
            }
        } finally {
            new FileUtil(null).deleteWorkDir(scratch);
        }
    }

    private List<Series> loadSeries(Path dataset, String only) throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        List<Series> result = new ArrayList<>();
        try (Stream<Path> dirs = Files.list(dataset)) {
            for (Path dir : dirs.sorted().toList()) {
                Path metaFile = dir.resolve("meta.json");
                String name = dir.getFileName().toString();
                if (name.startsWith("_") || !Files.exists(metaFile) || !name.startsWith(only)) {
                    continue;
                }
                String json = Files.readString(metaFile, StandardCharsets.UTF_8).replace("﻿", "");
                JsonNode meta = mapper.readTree(json);
                List<Path> files;
                try (Stream<Path> list = Files.list(dir)) {
                    files = list.filter(p -> p.getFileName().toString().matches("v\\d+\\..+")).sorted().toList();
                }
                result.add(new Series(name, meta.get("type").asText(), meta.get("ratio").isNull() ? "" : meta.get("ratio").asText(),
                        name + "." + meta.get("ext").asText(), files));
            }
        }
        if (result.isEmpty()) {
            throw new IllegalStateException("데이터셋에 계열이 없습니다: " + dataset);
        }
        return result;
    }

    // JIT이 덜 된 상태의 시간이 첫 계열에 섞이지 않게 한 번 돌려 둔다
    private void warmUp(Series series, Path scratch) throws IOException {
        for (int i = 0; i < 3; i++) {
            runService(series, 5);
            timeServiceRestores(series);
        }
    }

    private void resetStorage() {
        s3.clear();
        files.clear();
        versions.clear();
    }

    // ───────── 실제 서비스 ─────────

    private List<Stored> runService(Series series, int k) throws IOException {
        resetStorage();
        setSnapshotInterval(k);
        int base = 0;
        for (Path file : series.files()) {
            UploadResult result = upload("", series.fileName(), Files.readAllBytes(file), base);
            base = result.getVersion();
        }
        return versions.stream()
                .map(v -> new Stored(v.getType() == VersionType.SNAPSHOT, v.getStoredSize()))
                .toList();
    }

    private Timing timeServiceRestores(Series series) {
        Long fileId = files.get(0).getId();
        List<Double> perVersion = new ArrayList<>();
        for (FileVersion version : List.copyOf(versions)) {
            double[] samples = new double[reps];
            for (int r = 0; r < reps; r++) {
                long started = System.nanoTime();
                DiffService.RestoredFile restored = diffService.restoreFileToVersion(fileId, version.getVersionNumber());
                samples[r] = (System.nanoTime() - started) / 1e6;
                new FileUtil(null).deleteWorkDir(restored.workDir());
            }
            perVersion.add(median(samples));
        }
        return timing(perVersion);
    }

    // ───────── 모의 계산 (규칙을 끄고 켜기 위해) ─────────

    // bundles[i] = 버전 i(0부터)에서 i+1로 가는 번들. 만들 수 없거나 자기 검증에 실패하면 null
    private Path[] buildBundles(Series series, Path dir) throws IOException {
        Files.createDirectories(dir);
        Path[] bundles = new Path[series.files().size()];
        for (int i = 1; i < bundles.length; i++) {
            Path prev = series.files().get(i - 1);
            Path next = series.files().get(i);
            Path bundle = dir.resolve("b" + i + ".zip");
            try {
                VersionCodec.Manifest manifest = codec.buildBundle(prev, next, series.fileName(), i, bundle);
                if (manifest == null) {
                    continue;
                }
                Path verified = dir.resolve("verify");
                codec.applyBundle(prev, bundle, verified);
                boolean same = VersionCodec.KIND_OOXML.equals(manifest.kind())
                        ? codec.contentHash(verified).equals(codec.contentHash(next))
                        : VersionCodec.sha256Hex(verified).equals(VersionCodec.sha256Hex(next));
                Files.deleteIfExists(verified);
                if (same) {
                    bundles[i] = bundle;
                }
            } catch (VersionCodec.CodecException e) {
                // 전체본으로 저장되는 경우
            }
        }
        return bundles;
    }

    // FileService.uploadFile의 저장 방식 결정을 그대로 따라 한다 (docs/design.md 2.4)
    private List<Stored> simulate(Series series, long[] sizes, long[] snapSizes, Path[] bundles, int k, boolean rule2) throws IOException {
        List<Stored> result = new ArrayList<>();
        int chainCount = 0;
        long chainBytes = 0;
        for (int i = 0; i < sizes.length; i++) {
            boolean snapshot = i == 0
                    || (k >= 1 && chainCount >= k - 1)   // 규칙 1: 주기
                    || bundles[i] == null;               // diff 대상이 아님
            long bundleSize = snapshot ? 0 : Files.size(bundles[i]);
            if (!snapshot && rule2 && chainBytes + bundleSize >= snapSizes[i]) {
                snapshot = true;                          // 규칙 2: 누적 크기
            }
            if (snapshot) {
                chainCount = 0;
                chainBytes = 0;
                result.add(new Stored(true, snapSizes[i]));
            } else {
                chainCount++;
                chainBytes += bundleSize;
                result.add(new Stored(false, bundleSize));
            }
        }
        return result;
    }

    // DiffService.restoreFileToVersion과 같은 일을 한다: 가장 가까운 스냅샷 복사 → 번들 차례로 적용 → 해시 검증
    private Timing timeSimRestores(Series series, Path[] bundles, Path[] packed, List<Stored> stored, Path scratch) throws IOException {
        Path work = scratch.resolve("restore");
        Files.createDirectories(work);
        List<Double> perVersion = new ArrayList<>();
        for (int target = 0; target < stored.size(); target++) {
            int start = target;
            while (!stored.get(start).snapshot()) {
                start--;
            }
            double[] samples = new double[reps];
            for (int r = 0; r < reps; r++) {
                long started = System.nanoTime();
                Path current = work.resolve("cur");
                if (packed[start] != null) {
                    codec.gunzipSnapshot(packed[start], current);
                } else {
                    Files.copy(series.files().get(start), current, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                for (int i = start + 1; i <= target; i++) {
                    Path next = work.resolve("next");
                    codec.applyBundle(current, bundles[i], next);
                    Files.move(next, current, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                if (target > start && codec.classify(current, series.fileName()) == VersionCodec.ContentKind.OOXML) {
                    codec.contentHash(current);
                } else {
                    VersionCodec.sha256Hex(current);
                }
                samples[r] = (System.nanoTime() - started) / 1e6;
            }
            perVersion.add(median(samples));
        }
        return timing(perVersion);
    }

    // ───────── 출력 ─────────

    private void writeRow(PrintWriter out, Series series, int k, String rule2, String source, long[] sizes,
                          List<Stored> stored, Timing timing, String matches) {
        long full = Arrays.stream(sizes).sum();
        long storedSum = stored.stream().mapToLong(Stored::storedSize).sum();
        long snapshots = stored.stream().filter(Stored::snapshot).count();
        int maxChain = 0;
        int chain = 0;
        for (Stored s : stored) {
            chain = s.snapshot() ? 0 : chain + 1;
            maxChain = Math.max(maxChain, chain);
        }
        out.println(String.join(",", series.name(), series.type(), series.ratio(), String.valueOf(k), rule2, source,
                String.valueOf(stored.size()), String.valueOf(snapshots), String.valueOf(stored.size() - snapshots),
                String.valueOf(maxChain), String.valueOf(full), String.valueOf(storedSum), String.valueOf(sizes[sizes.length - 1]),
                String.format(Locale.ROOT, "%.1f", (1 - (double) storedSum / full) * 100),
                String.format(Locale.ROOT, "%.2f", timing.meanMs()), String.format(Locale.ROOT, "%.2f", timing.maxMs()), matches));
    }

    private static double median(double[] samples) {
        double[] sorted = samples.clone();
        Arrays.sort(sorted);
        int mid = sorted.length / 2;
        return sorted.length % 2 == 1 ? sorted[mid] : (sorted[mid - 1] + sorted[mid]) / 2;
    }

    private static Timing timing(List<Double> perVersion) {
        double mean = perVersion.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        double max = perVersion.stream().mapToDouble(Double::doubleValue).max().orElse(0);
        return new Timing(mean, max);
    }
}
