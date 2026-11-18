package com.capstone.xor.service;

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
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 차분 묶음의 구성 집계 (결과.md 8장, 9장). 테스트가 아니라 측정 도구라서 환경변수가 있을 때만 돈다.
 *
 * 실행 (Back-End/ 에서. 서버가 떠 있으면 -PbuildDir로 빌드 폴더를 따로 쓴다):
 *   XOR_EXP_BUNDLE_DATASETS="<데이터셋 폴더>;<데이터셋 폴더>" XOR_EXP_OUT=<결과 폴더> ./gradlew cleanTest test \
 *       --tests "com.capstone.xor.service.BundleCompositionExperiment" -PbuildDir=<임시 폴더>
 *   선택: XOR_EXP_ONLY=<계열 이름 앞부분>
 *
 * 방법: 서버(FileService)와 같은 VersionCodec으로 모든 계열의 연속한 두 버전 v(n-1) → v(n)마다 차분 묶음을 만들고,
 * 그 묶음을 v(n-1)에 적용해 v(n)과 같은지(일반 파일은 SHA-256, 문서 파일은 contentHash) 확인한다. 서버도 이 자체 검증을 한다.
 * 스냅샷 규칙과 무관하게 모든 쌍을 만들므로, 서버에서 스냅샷으로 저장된 버전(v6, v11, v16 등)의 "차분이었다면"의 구성도 나온다.
 * 서버의 diff-match-patch는 차분 계산에 1초 제한이 있어 아주 드물게 실행마다 묶음 크기가 다를 수 있다(결과.md 5.4).
 *
 * 결과:
 *   pair-bundles.csv  쌍마다: 묶음 크기(만들 수 없으면 빈칸), 검증 결과, 그 버전을 스냅샷으로 저장할 때의 크기(일반 텍스트 파일은 gzip),
 *                     만드는 데 걸린 시간. from=0인 행은 v1(스냅샷 크기만)
 *   bundle-parts.csv  문서 파일 묶음의 파트마다: op(PATCH/FULL/BYTES/DELETE), 새 이름인지, 앞 버전의 다른 이름 파트와 내용이 같은지(이름만 바뀐 파트),
 *                     묶음 안에서 차지한 크기(압축 후), 파트의 원래 크기
 */
@EnabledIfEnvironmentVariable(named = "XOR_EXP_BUNDLE_DATASETS", matches = ".+")
class BundleCompositionExperiment {

    private final VersionCodec codec = new VersionCodec();

    private record Series(String name, String type, String fileName, List<Path> files) {
    }

    @Test
    void measure() throws IOException {
        Path outDir = Path.of(System.getenv().getOrDefault("XOR_EXP_OUT", "build/experiment"));
        String only = System.getenv().getOrDefault("XOR_EXP_ONLY", "");
        Files.createDirectories(outDir);
        List<Series> all = new ArrayList<>();
        for (String dataset : System.getenv("XOR_EXP_BUNDLE_DATASETS").split(";")) {
            if (!dataset.isBlank()) {
                all.addAll(loadSeries(Path.of(dataset.trim()), only));
            }
        }
        Path scratch = Files.createTempDirectory("xor-bundle-");
        try (PrintWriter pairs = new PrintWriter(Files.newBufferedWriter(outDir.resolve("pair-bundles.csv"), StandardCharsets.UTF_8));
             PrintWriter parts = new PrintWriter(Files.newBufferedWriter(outDir.resolve("bundle-parts.csv"), StandardCharsets.UTF_8))) {
            pairs.print('﻿');
            parts.print('﻿');
            pairs.println("series,type,from,to,kind,original_size,snapshot_size,bundle_size,verified,parts,build_ms");
            parts.println("series,type,from,to,part,op,new_name,renamed_from,stored_bytes,raw_entry_bytes,part_bytes,category");
            for (Series s : all) {
                System.out.println("[묶음] " + s.name());
                pairs.println(String.join(",", s.name(), s.type(), "0", "1", "", String.valueOf(Files.size(s.files().get(0))),
                        String.valueOf(snapshotSize(s, s.files().get(0), scratch)), "", "", "", ""));
                for (int i = 1; i < s.files().size(); i++) {
                    measurePair(s, i, scratch, pairs, parts);
                }
                pairs.flush();
                parts.flush();
            }
        } finally {
            try (Stream<Path> walk = Files.walk(scratch)) {
                walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
            }
        }
    }

    private void measurePair(Series s, int i, Path scratch, PrintWriter pairs, PrintWriter parts) throws IOException {
        Path prev = s.files().get(i - 1);
        Path next = s.files().get(i);
        Path bundle = scratch.resolve("b.zip");
        Files.deleteIfExists(bundle);
        VersionCodec.ContentKind kind = codec.classify(next, s.fileName());
        long t0 = System.nanoTime();
        VersionCodec.Manifest manifest = codec.buildBundle(prev, next, s.fileName(), i, bundle);
        double buildMs = (System.nanoTime() - t0) / 1e6;
        String bundleSize = "";
        String verified = "";
        if (manifest != null) {
            bundleSize = String.valueOf(Files.size(bundle));
            verified = String.valueOf(verify(prev, next, bundle, kind, scratch));
        }
        pairs.println(String.join(",", s.name(), s.type(), String.valueOf(i), String.valueOf(i + 1), kind.name(),
                String.valueOf(Files.size(next)), String.valueOf(snapshotSize(s, next, scratch)), bundleSize, verified,
                manifest == null ? "" : String.valueOf(manifest.parts().size()), String.format("%.1f", buildMs)));
        if (manifest == null || kind != VersionCodec.ContentKind.OOXML) {
            return;
        }
        Map<String, byte[]> prevParts = readParts(prev);
        Map<String, byte[]> nextParts = readParts(next);
        // 이름만 바뀐 파트를 찾기 위해 앞 버전 파트의 내용 해시 → 이름
        Map<String, String> prevByHash = new HashMap<>();
        prevParts.forEach((name, bytes) -> prevByHash.putIfAbsent(VersionCodec.sha256Hex(bytes), name));
        try (ZipFile zip = new ZipFile(bundle.toFile())) {
            for (VersionCodec.Part part : manifest.parts()) {
                long stored = 0;
                long raw = 0;
                if (part.entry() != null) {
                    ZipEntry entry = zip.getEntry(part.entry());
                    stored = entry.getCompressedSize();
                    raw = entry.getSize();
                }
                boolean newName = !prevParts.containsKey(part.path());
                String renamedFrom = "";
                long partBytes;
                if (VersionCodec.OP_DELETE.equals(part.op())) {
                    partBytes = prevParts.get(part.path()).length;
                } else {
                    byte[] content = nextParts.get(part.path());
                    partBytes = content.length;
                    String from = prevByHash.get(VersionCodec.sha256Hex(content));
                    if (from != null && !from.equals(part.path())) {
                        renamedFrom = from;
                    }
                }
                parts.println(String.join(",", s.name(), s.type(), String.valueOf(i), String.valueOf(i + 1), csv(part.path()),
                        part.op(), String.valueOf(newName), csv(renamedFrom), String.valueOf(stored), String.valueOf(raw),
                        String.valueOf(partBytes), category(part.path())));
            }
        }
    }

    private boolean verify(Path prev, Path next, Path bundle, VersionCodec.ContentKind kind, Path scratch) throws IOException {
        Path out = scratch.resolve("applied");
        Files.deleteIfExists(out);
        try {
            codec.applyBundle(prev, bundle, out);
        } catch (RuntimeException e) {
            return false;
        }
        return kind == VersionCodec.ContentKind.OOXML
                ? codec.contentHash(out).equals(codec.contentHash(next))
                : VersionCodec.sha256Hex(out).equals(VersionCodec.sha256Hex(next));
    }

    // 서버가 이 버전을 스냅샷으로 저장할 때의 크기 (FileService와 같이: 일반 텍스트 파일은 작아질 때만 gzip)
    private long snapshotSize(Series s, Path file, Path scratch) throws IOException {
        Path gz = scratch.resolve("snap.gz");
        Files.deleteIfExists(gz);
        Path packed = codec.gzipSnapshotIfSmaller(file, codec.classify(file, s.fileName()), gz);
        return packed == null ? Files.size(file) : Files.size(packed);
    }

    private static Map<String, byte[]> readParts(Path ooxml) throws IOException {
        Map<String, byte[]> result = new HashMap<>();
        try (ZipFile zip = new ZipFile(ooxml.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                if (!e.isDirectory()) {
                    result.put(e.getName(), zip.getInputStream(e).readAllBytes());
                }
            }
        }
        return result;
    }

    private static String category(String path) {
        if (path.contains("/media/")) return "media";
        if (path.endsWith(".rels")) return "rels";
        if (path.endsWith(".xml")) return "xml";
        return "other";
    }

    private static String csv(String v) {
        return v.contains(",") || v.contains("\"") ? "\"" + v.replace("\"", "\"\"") + "\"" : v;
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
                JsonNode meta = mapper.readTree(Files.readString(metaFile, StandardCharsets.UTF_8).replace("﻿", ""));
                List<Path> files;
                try (Stream<Path> list = Files.list(dir)) {
                    files = list.filter(p -> p.getFileName().toString().matches("v\\d+\\..+")).sorted().toList();
                }
                result.add(new Series(name, meta.get("type").asText(), name + "." + meta.get("ext").asText(), files));
            }
        }
        return result;
    }
}
