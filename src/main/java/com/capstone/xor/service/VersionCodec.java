package com.capstone.xor.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import name.fraser.neil.plaintext.diff_match_patch;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.zip.Deflater;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * 버전 저장·복원에 쓰는 순수 파일 연산 (docs/design.md 2.2, 2.3).
 * S3와 DB를 모르며 로컬 파일만 다룬다. 그래서 단위 테스트가 오프라인에서 돈다.
 *
 * - 판정: OOXML(docx/xlsx/pptx이면서 읽을 수 있는 zip) / TEXT(엄격한 UTF-8 해독 성공) / BINARY(그 외)
 * - DIFF 번들: 한 버전의 변경을 zip 하나에 담는다. manifest.json + 파트별 내용(p/0, p/1, ...)
 * - 번들 적용: 이전 본 + 번들 → 새 본. 하나라도 어긋나면 예외를 던진다(조용히 틀리지 않는다)
 * - contentHash: OOXML의 "모든 파트의 이름과 내용"에 대한 해시
 */
@Component
public class VersionCodec {

    public enum ContentKind { OOXML, TEXT, BINARY }

    public static final int FORMAT = 1;
    public static final String KIND_PLAIN = "PLAIN";
    public static final String KIND_OOXML = "OOXML";
    public static final String OP_PATCH = "PATCH";
    public static final String OP_FULL = "FULL";
    public static final String OP_DELETE = "DELETE";
    /** 바이너리 파트에서 달라진 바이트 구간만 담는다 (OOXML 번들 전용) */
    public static final String OP_BYTES = "BYTES";
    // 바이트 패치가 파트 크기의 1/4을 넘으면 쓰지 않고 통째로 담는다
    private static final int SPARSE_MAX_FRACTION = 4;
    // 다른 바이트 사이의 같은 바이트가 이 개수 미만이면 한 구간으로 묶는다
    private static final int SPARSE_GAP = 16;
    public static final String MANIFEST_ENTRY = "manifest.json";
    public static final String CONTENT_TYPES_PART = "[Content_Types].xml";
    /** gzip으로 저장한 스냅샷 객체의 키 접미사. 복원은 s3Key가 이것으로 끝나면 압축을 푼다 */
    public static final String SNAPSHOT_GZIP_SUFFIX = ".full.gz";

    // 이 크기를 넘는 텍스트는 diff하지 않는다 (diff-match-patch의 시간·메모리 보호). 일반 파일이면 전체본, OOXML 파트면 FULL
    public static final long MAX_TEXT_BYTES = 32L * 1024 * 1024;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 번들 안의 파트 1개. DELETE는 entry가 없다. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Part(String path, String op, String entry) {}

    /** manifest.json */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Manifest(int format, String kind, int base, List<Part> parts) {}

    /** 번들을 만들 수 없거나 적용할 수 없을 때 */
    public static class CodecException extends RuntimeException {
        public CodecException(String message) { super(message); }
        public CodecException(String message, Throwable cause) { super(message, cause); }
    }

    // ------------------------------------------------------------------
    // 스냅샷 압축
    // ------------------------------------------------------------------

    /**
     * 스냅샷 저장용 압축: 일반 텍스트 파일(TEXT)만 gzip으로 묶는다.
     * 문서 파일(OOXML)은 이미 zip이고 바이너리는 줄어든다는 보장이 없어 대상이 아니다.
     *
     * @return 압축본 경로. 텍스트가 아니거나 압축해도 원본보다 작지 않으면 null(= 원본 그대로 저장)
     */
    public Path gzipSnapshotIfSmaller(Path file, ContentKind kind, Path out) throws IOException {
        if (kind != ContentKind.TEXT) {
            return null;
        }
        try (OutputStream os = new GZIPOutputStream(Files.newOutputStream(out))) {
            Files.copy(file, os);
        }
        if (Files.size(out) >= Files.size(file)) {
            Files.deleteIfExists(out);
            return null;
        }
        return out;
    }

    /** gzip으로 저장한 스냅샷을 원본으로 푼다. 형식이 깨져 있으면 CodecException */
    public void gunzipSnapshot(Path gz, Path out) {
        try (InputStream is = new GZIPInputStream(Files.newInputStream(gz))) {
            Files.copy(is, out, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new CodecException("압축된 스냅샷을 풀 수 없습니다", e);
        }
    }

    // ------------------------------------------------------------------
    // 판정
    // ------------------------------------------------------------------

    /** 파일 내용으로 유형을 판정한다. 확장자는 OOXML 후보를 고르는 데만 쓴다. */
    public ContentKind classify(Path file, String fileName) {
        try {
            if (hasOoxmlExtension(fileName) && isReadableOoxml(file)) {
                return ContentKind.OOXML;
            }
            if (Files.size(file) > MAX_TEXT_BYTES) {
                return ContentKind.BINARY;
            }
            return decodeStrictUtf8(Files.readAllBytes(file)) != null ? ContentKind.TEXT : ContentKind.BINARY;
        } catch (IOException e) {
            throw new CodecException("파일 유형 판정 실패: " + fileName, e);
        }
    }

    public static boolean hasOoxmlExtension(String fileName) {
        if (fileName == null) return false;
        String lower = fileName.toLowerCase(Locale.ROOT);
        return lower.endsWith(".docx") || lower.endsWith(".xlsx") || lower.endsWith(".pptx");
    }

    /** zip으로 열리고, 파트 이름이 모두 안전하며, [Content_Types].xml이 있으면 OOXML로 본다. */
    private boolean isReadableOoxml(Path file) {
        try (ZipFile zip = new ZipFile(file.toFile())) {
            return readPartEntries(zip).containsKey(CONTENT_TYPES_PART);
        } catch (IOException | CodecException | IllegalArgumentException e) {
            // 손상됐거나 zip이 아닌 파일: OOXML로 다루지 않는다 (전체본으로 저장됨)
            return false;
        }
    }

    /**
     * 엄격한 UTF-8 해독. 잘못된 바이트가 하나라도 있으면 null.
     * 성공한 경우 다시 UTF-8로 부호화하면 원본 바이트와 정확히 같다(BOM, CRLF, 끝 줄바꿈 보존).
     */
    public static String decodeStrictUtf8(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 번들 생성
    // ------------------------------------------------------------------

    /**
     * prev → next의 DIFF 번들을 outZip에 쓴다.
     *
     * @return 작성한 manifest. diff 대상이 아니면(바이너리, 두 본의 유형이 다름) null — 호출자는 전체본으로 저장한다.
     */
    public Manifest buildBundle(Path prev, Path next, String fileName, int baseVersion, Path outZip) {
        ContentKind prevKind = classify(prev, fileName);
        ContentKind nextKind = classify(next, fileName);
        if (prevKind != nextKind || nextKind == ContentKind.BINARY) {
            return null;
        }
        try {
            return nextKind == ContentKind.TEXT
                    ? buildPlainBundle(prev, next, fileName, baseVersion, outZip)
                    : buildOoxmlBundle(prev, next, baseVersion, outZip);
        } catch (IOException e) {
            throw new CodecException("DIFF 번들 생성 실패: " + fileName, e);
        }
    }

    private Manifest buildPlainBundle(Path prev, Path next, String fileName, int baseVersion, Path outZip) throws IOException {
        String prevText = decodeStrictUtf8(Files.readAllBytes(prev));
        String nextText = decodeStrictUtf8(Files.readAllBytes(next));
        if (prevText == null || nextText == null) {
            return null;
        }
        Manifest manifest = new Manifest(FORMAT, KIND_PLAIN, baseVersion,
                List.of(new Part(fileName, OP_PATCH, "p/0")));
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(outZip))) {
            writeEntry(zos, "p/0", makePatch(prevText, nextText).getBytes(StandardCharsets.UTF_8));
            writeEntry(zos, MANIFEST_ENTRY, MAPPER.writeValueAsBytes(manifest));
        }
        return manifest;
    }

    private Manifest buildOoxmlBundle(Path prev, Path next, int baseVersion, Path outZip) throws IOException {
        List<Part> parts = new ArrayList<>();
        try (ZipFile prevZip = new ZipFile(prev.toFile());
             ZipFile nextZip = new ZipFile(next.toFile());
             ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(outZip))) {

            Map<String, ZipEntry> prevEntries = readPartEntries(prevZip);
            Map<String, ZipEntry> nextEntries = readPartEntries(nextZip);
            int index = 0;

            // 새 본에 있는 파트: 추가 → FULL, 변경 → 텍스트면 PATCH와 FULL 중 작은 쪽 / 바이너리면 BYTES 또는 FULL, 동일 → 기록하지 않음
            for (Map.Entry<String, ZipEntry> e : nextEntries.entrySet()) {
                String path = e.getKey();
                byte[] nextBytes = readEntry(nextZip, e.getValue());
                ZipEntry prevEntry = prevEntries.get(path);

                if (prevEntry == null) {
                    // 새로 생긴 파트. 이전 내용이 없으므로 전체를 담는다
                    String entry = "p/" + index++;
                    writeEntry(zos, entry, nextBytes);
                    parts.add(new Part(path, OP_FULL, entry));
                    continue;
                }
                byte[] prevBytes = readEntry(prevZip, prevEntry);
                if (Arrays.equals(prevBytes, nextBytes)) {
                    continue;
                }
                String prevText = prevBytes.length <= MAX_TEXT_BYTES ? decodeStrictUtf8(prevBytes) : null;
                String nextText = nextBytes.length <= MAX_TEXT_BYTES ? decodeStrictUtf8(nextBytes) : null;
                String entry = "p/" + index++;
                if (prevText != null && nextText != null) {
                    // 패치와 통째 중 압축했을 때 작은 쪽을 담는다.
                    // 많이 바뀐 파트의 패치는 "이전 내용 전체 삭제 + 새 내용 전체 추가"가 되어 통째보다 커진다
                    byte[] patch = makePatch(prevText, nextText).getBytes(StandardCharsets.UTF_8);
                    if (deflatedSize(patch) < deflatedSize(nextBytes)) {
                        writeEntry(zos, entry, patch);
                        parts.add(new Part(path, OP_PATCH, entry));
                    } else {
                        writeEntry(zos, entry, nextBytes);
                        parts.add(new Part(path, OP_FULL, entry));
                    }
                } else {
                    // 바이너리 파트: 길이가 같고 몇 바이트만 다르면 그 바이트만 담는다 (예: Word의 포함 글꼴)
                    byte[] sparse = sparsePatch(prevBytes, nextBytes);
                    if (sparse != null) {
                        writeEntry(zos, entry, sparse);
                        parts.add(new Part(path, OP_BYTES, entry));
                    } else {
                        writeEntry(zos, entry, nextBytes);
                        parts.add(new Part(path, OP_FULL, entry));
                    }
                }
            }

            // 이전 본에만 있는 파트: 삭제를 명시한다 (빈 파일로 남기지 않는다)
            for (String path : prevEntries.keySet()) {
                if (!nextEntries.containsKey(path)) {
                    parts.add(new Part(path, OP_DELETE, null));
                }
            }

            Manifest manifest = new Manifest(FORMAT, KIND_OOXML, baseVersion, parts);
            writeEntry(zos, MANIFEST_ENTRY, MAPPER.writeValueAsBytes(manifest));
            return manifest;
        }
    }

    private String makePatch(String prevText, String nextText) {
        diff_match_patch dmp = new diff_match_patch();
        return dmp.patch_toText(dmp.patch_make(prevText, nextText));
    }

    /**
     * 같은 자리끼리 비교해 다른 구간만 담은 바이트 패치를 만든다.
     * 형식: [int 이전 길이] 다음에 ([int 위치][int 길이][바이트들])의 반복 (big-endian).
     * 밀림(삽입·삭제)은 찾지 않는다. 길이가 다르거나 다른 구간이 많으면 null — 호출자는 통째로 담는다.
     */
    static byte[] sparsePatch(byte[] prev, byte[] next) {
        if (prev.length != next.length) {
            return null;
        }
        int n = next.length;
        int limit = n / SPARSE_MAX_FRACTION;
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bos);
        try {
            out.writeInt(n);
            int i = 0;
            while (i < n) {
                if (prev[i] == next[i]) {
                    i++;
                    continue;
                }
                // 다른 바이트가 SPARSE_GAP 이내로 이어지면 한 구간으로 묶는다 (구간마다 머리 8바이트가 붙으므로)
                int start = i;
                int end = i + 1;
                for (int j = end; j < n && j - end < SPARSE_GAP; j++) {
                    if (prev[j] != next[j]) {
                        end = j + 1;
                    }
                }
                out.writeInt(start);
                out.writeInt(end - start);
                out.write(next, start, end - start);
                if (bos.size() > limit) {
                    return null;
                }
                i = end;
            }
        } catch (IOException e) {
            throw new CodecException("바이트 패치 생성 실패", e);
        }
        return bos.toByteArray();
    }

    /** 바이트 패치를 이전 파트에 적용한다. 이전 길이가 다르거나 구간이 범위를 벗어나면 예외. */
    static byte[] applySparsePatch(byte[] base, byte[] patch, String partPath) {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(patch))) {
            if (in.readInt() != base.length) {
                throw new CodecException("바이트 패치가 이전 본의 파트와 맞지 않습니다: " + partPath);
            }
            byte[] result = base.clone();
            while (in.available() > 0) {
                int offset = in.readInt();
                int length = in.readInt();
                if (offset < 0 || length <= 0 || (long) offset + length > result.length) {
                    throw new CodecException("바이트 패치의 구간이 잘못되었습니다: " + partPath);
                }
                in.readFully(result, offset, length);
            }
            return result;
        } catch (IOException e) {
            throw new CodecException("바이트 패치 형식이 잘못되었습니다: " + partPath, e);
        }
    }

    // ------------------------------------------------------------------
    // 번들 적용
    // ------------------------------------------------------------------

    /**
     * base에 번들을 적용한 결과를 out에 쓴다.
     * 패치가 하나라도 적용되지 않거나 번들이 base와 맞지 않으면 CodecException.
     *
     * @return 적용한 manifest
     */
    public Manifest applyBundle(Path base, Path bundleZip, Path out) {
        try (ZipFile bundle = new ZipFile(bundleZip.toFile())) {
            Manifest manifest = readManifest(bundle);
            if (KIND_PLAIN.equals(manifest.kind())) {
                applyPlain(base, bundle, manifest, out);
            } else if (KIND_OOXML.equals(manifest.kind())) {
                applyOoxml(base, bundle, manifest, out);
            } else {
                throw new CodecException("알 수 없는 번들 종류: " + manifest.kind());
            }
            return manifest;
        } catch (IOException e) {
            throw new CodecException("DIFF 번들 적용 실패: " + e.getMessage(), e);
        }
    }

    public Manifest readManifest(Path bundleZip) {
        try (ZipFile bundle = new ZipFile(bundleZip.toFile())) {
            return readManifest(bundle);
        } catch (IOException e) {
            throw new CodecException("번들을 열 수 없습니다: " + e.getMessage(), e);
        }
    }

    private Manifest readManifest(ZipFile bundle) throws IOException {
        ZipEntry entry = bundle.getEntry(MANIFEST_ENTRY);
        if (entry == null) {
            throw new CodecException("번들에 manifest.json이 없습니다.");
        }
        Manifest manifest = MAPPER.readValue(readEntry(bundle, entry), Manifest.class);
        if (manifest.format() != FORMAT) {
            throw new CodecException("지원하지 않는 번들 형식: " + manifest.format());
        }
        if (manifest.parts() == null) {
            throw new CodecException("번들 manifest에 parts가 없습니다.");
        }
        return manifest;
    }

    private void applyPlain(Path base, ZipFile bundle, Manifest manifest, Path out) throws IOException {
        if (manifest.parts().size() != 1) {
            throw new CodecException("PLAIN 번들의 파트는 1개여야 합니다: " + manifest.parts().size());
        }
        Part part = manifest.parts().get(0);
        byte[] payload = readPayload(bundle, part);
        byte[] result;
        if (OP_PATCH.equals(part.op())) {
            String baseText = decodeStrictUtf8(Files.readAllBytes(base));
            if (baseText == null) {
                throw new CodecException("이전 본이 UTF-8 텍스트가 아니어서 패치를 적용할 수 없습니다.");
            }
            result = applyPatch(baseText, payload, part.path()).getBytes(StandardCharsets.UTF_8);
        } else if (OP_FULL.equals(part.op())) {
            result = payload;
        } else {
            throw new CodecException("PLAIN 번들에 쓸 수 없는 연산: " + part.op());
        }
        Files.write(out, result);
    }

    private void applyOoxml(Path base, ZipFile bundle, Manifest manifest, Path out) throws IOException {
        Map<String, Part> ops = new LinkedHashMap<>();
        for (Part part : manifest.parts()) {
            validatePartName(part.path());
            if (ops.put(part.path(), part) != null) {
                throw new CodecException("번들에 같은 파트가 두 번 있습니다: " + part.path());
            }
        }

        try (ZipFile baseZip = new ZipFile(base.toFile());
             ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(out))) {

            Map<String, ZipEntry> baseEntries = readPartEntries(baseZip);

            // 결과에 들어갈 파트 이름: 이전 본 순서(삭제 제외) + 새로 추가된 파트
            List<String> names = new ArrayList<>();
            for (String path : baseEntries.keySet()) {
                Part op = ops.get(path);
                if (op == null || !OP_DELETE.equals(op.op())) {
                    names.add(path);
                }
            }
            for (Part part : manifest.parts()) {
                boolean inBase = baseEntries.containsKey(part.path());
                switch (String.valueOf(part.op())) {
                    case OP_PATCH, OP_BYTES -> {
                        if (!inBase) throw new CodecException("패치할 파트가 이전 본에 없습니다: " + part.path());
                    }
                    case OP_DELETE -> {
                        if (!inBase) throw new CodecException("삭제할 파트가 이전 본에 없습니다: " + part.path());
                    }
                    case OP_FULL -> {
                        if (!inBase) names.add(part.path());
                    }
                    default -> throw new CodecException("알 수 없는 연산: " + part.op());
                }
            }
            // [Content_Types].xml을 맨 앞에 쓴다
            if (names.remove(CONTENT_TYPES_PART)) {
                names.add(0, CONTENT_TYPES_PART);
            }

            for (String path : names) {
                Part op = ops.get(path);
                byte[] content;
                if (op == null) {
                    content = readEntry(baseZip, baseEntries.get(path));
                } else if (OP_FULL.equals(op.op())) {
                    content = readPayload(bundle, op);
                } else if (OP_BYTES.equals(op.op())) {
                    content = applySparsePatch(readEntry(baseZip, baseEntries.get(path)), readPayload(bundle, op), path);
                } else {
                    String baseText = decodeStrictUtf8(readEntry(baseZip, baseEntries.get(path)));
                    if (baseText == null) {
                        throw new CodecException("이전 본의 파트가 UTF-8 텍스트가 아닙니다: " + path);
                    }
                    content = applyPatch(baseText, readPayload(bundle, op), path).getBytes(StandardCharsets.UTF_8);
                }
                // 엔트리 이름은 항상 '/' 구분 (파트 이름을 그대로 쓰므로 OS 경로 구분자가 섞이지 않는다)
                writeEntry(zos, path, content);
            }
        }
    }

    private byte[] readPayload(ZipFile bundle, Part part) throws IOException {
        if (part.entry() == null) {
            throw new CodecException("번들 파트에 내용 위치(entry)가 없습니다: " + part.path());
        }
        ZipEntry entry = bundle.getEntry(part.entry());
        if (entry == null) {
            throw new CodecException("번들에 파트 내용이 없습니다: " + part.entry());
        }
        return readEntry(bundle, entry);
    }

    /** 패치를 적용한다. 패치별 성공 여부를 모두 확인하고 하나라도 실패하면 예외. */
    private String applyPatch(String baseText, byte[] patchBytes, String partPath) {
        String patchText = decodeStrictUtf8(patchBytes);
        if (patchText == null) {
            throw new CodecException("패치 내용이 UTF-8이 아닙니다: " + partPath);
        }
        diff_match_patch dmp = new diff_match_patch();
        LinkedList<diff_match_patch.Patch> patches;
        try {
            patches = new LinkedList<>(dmp.patch_fromText(patchText));
        } catch (IllegalArgumentException e) {
            throw new CodecException("패치 형식이 잘못되었습니다: " + partPath, e);
        }
        Object[] result = dmp.patch_apply(patches, baseText);
        boolean[] applied = (boolean[]) result[1];
        for (int i = 0; i < applied.length; i++) {
            if (!applied[i]) {
                throw new CodecException("패치 적용 실패: " + partPath + " (" + (i + 1) + "/" + applied.length + ")");
            }
        }
        return (String) result[0];
    }

    // ------------------------------------------------------------------
    // 해시
    // ------------------------------------------------------------------

    /**
     * OOXML의 contentHash: 파트 이름순으로 (이름, 파트 SHA-256)을 이어 붙여 다시 해시한 값.
     * 압축 수준이나 엔트리 순서가 달라도 "모든 파트의 이름과 내용"이 같으면 같은 값이 나온다.
     */
    public String contentHash(Path ooxml) {
        try (ZipFile zip = new ZipFile(ooxml.toFile())) {
            Map<String, ZipEntry> sorted = new TreeMap<>(readPartEntries(zip));
            MessageDigest digest = newSha256();
            for (Map.Entry<String, ZipEntry> e : sorted.entrySet()) {
                digest.update(e.getKey().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) '\n');
                digest.update(sha256Hex(readEntry(zip, e.getValue())).getBytes(StandardCharsets.US_ASCII));
                digest.update((byte) '\n');
            }
            return toHex(digest.digest());
        } catch (IOException e) {
            throw new CodecException("contentHash 계산 실패: " + e.getMessage(), e);
        }
    }

    public static String sha256Hex(Path file) {
        MessageDigest digest = newSha256();
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        } catch (IOException e) {
            throw new CodecException("해시 계산 실패: " + file.getFileName(), e);
        }
        return toHex(digest.digest());
    }

    public static String sha256Hex(byte[] bytes) {
        return toHex(newSha256().digest(bytes));
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 알고리즘을 찾을 수 없습니다.", e);
        }
    }

    private static String toHex(byte[] bytes) {
        return HexFormat.of().formatHex(bytes);
    }

    // ------------------------------------------------------------------
    // zip 보조
    // ------------------------------------------------------------------

    /** zip의 파트(디렉터리 엔트리 제외)를 원래 순서대로 모은다. 위험하거나 중복된 이름이 있으면 예외. */
    private Map<String, ZipEntry> readPartEntries(ZipFile zip) {
        Map<String, ZipEntry> entries = new LinkedHashMap<>();
        Enumeration<? extends ZipEntry> en = zip.entries();
        while (en.hasMoreElements()) {
            ZipEntry entry = en.nextElement();
            if (entry.isDirectory()) continue;
            validatePartName(entry.getName());
            if (entries.put(entry.getName(), entry) != null) {
                throw new CodecException("zip에 같은 이름의 파트가 두 번 있습니다: " + entry.getName());
            }
        }
        return entries;
    }

    private void validatePartName(String name) {
        if (name == null || name.isEmpty() || name.startsWith("/") || name.endsWith("/") || name.contains("\\")) {
            throw new CodecException("잘못된 파트 이름: " + name);
        }
        for (String segment : name.split("/")) {
            if (segment.isEmpty() || segment.equals("..") || segment.equals(".")) {
                throw new CodecException("잘못된 파트 이름: " + name);
            }
        }
    }

    private byte[] readEntry(ZipFile zip, ZipEntry entry) throws IOException {
        try (InputStream in = zip.getInputStream(entry)) {
            return in.readAllBytes();
        }
    }

    /** zip에 담겼을 때의 크기(DEFLATE 기본 수준). 파트를 패치로 담을지 통째로 담을지 고르는 데 쓴다. */
    private static int deflatedSize(byte[] content) {
        Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
        try {
            deflater.setInput(content);
            deflater.finish();
            byte[] buffer = new byte[8192];
            int total = 0;
            while (!deflater.finished()) {
                total += deflater.deflate(buffer);
            }
            return total;
        } finally {
            deflater.end();
        }
    }

    private void writeEntry(ZipOutputStream zos, String name, byte[] content) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(content);
        zos.closeEntry();
    }

    /** 여러 파트를 zip으로 쓴다 (엔트리 이름은 주어진 그대로, '/' 구분). 테스트·도구용. */
    public void writeZip(Path out, Map<String, byte[]> parts) throws IOException {
        try (OutputStream os = Files.newOutputStream(out); ZipOutputStream zos = new ZipOutputStream(os)) {
            for (Map.Entry<String, byte[]> e : parts.entrySet()) {
                validatePartName(e.getKey());
                writeEntry(zos, e.getKey(), e.getValue());
            }
        }
    }
}
