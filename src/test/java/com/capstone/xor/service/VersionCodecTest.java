package com.capstone.xor.service;

import com.capstone.xor.service.VersionCodec.CodecException;
import com.capstone.xor.service.VersionCodec.ContentKind;
import com.capstone.xor.service.VersionCodec.Manifest;
import com.capstone.xor.service.VersionCodec.Part;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * VersionCodec 단위 테스트. 임시 디렉터리만 쓰고 S3·DB가 필요 없다.
 * (docs/design.md 4장의 T1~T15 가운데 핵심 경로. 나머지는 3단계에서 채운다)
 */
class VersionCodecTest {

    private final VersionCodec codec = new VersionCodec();

    @TempDir
    Path tmp;

    private int seq = 0;

    // ---------- 보조 ----------

    private Path file(byte[] content) throws IOException {
        Path p = tmp.resolve("f" + (seq++));
        Files.write(p, content);
        return p;
    }

    private Path file(String text) throws IOException {
        return file(text.getBytes(StandardCharsets.UTF_8));
    }

    private Path ooxml(Map<String, byte[]> parts) throws IOException {
        Path p = tmp.resolve("f" + (seq++));
        codec.writeZip(p, parts);
        return p;
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** 최소한의 docx 모양 파트 묶음 */
    private Map<String, byte[]> docxParts(String body) {
        Map<String, byte[]> parts = new LinkedHashMap<>();
        parts.put("[Content_Types].xml", utf8("<?xml version=\"1.0\"?><Types/>"));
        parts.put("_rels/.rels", utf8("<?xml version=\"1.0\"?><Relationships/>"));
        parts.put("word/document.xml", utf8("<?xml version=\"1.0\"?><w:document><w:body>" + body + "</w:body></w:document>"));
        return parts;
    }

    /** 서로 다른 문단 n개. 패치가 통째보다 작아지려면 본문이 어느 정도 길어야 한다. */
    private static String paragraphs(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append("<w:p w:id=\"").append(Integer.toHexString(i * 0x9E3779B1)).append("\">문단 ")
                    .append(i).append(" 내용 ").append(Long.toString(i * 7919L + 104729L, 36)).append("</w:p>");
        }
        return sb.toString();
    }

    private static final byte[] PNG_1 = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, (byte) 0xFF, (byte) 0xFE, 0x00, 0x01};
    private static final byte[] PNG_2 = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, (byte) 0xC0, (byte) 0xC1, 0x7F, 0x02};

    private Map<String, byte[]> readParts(Path zip) throws IOException {
        Map<String, byte[]> parts = new LinkedHashMap<>();
        try (ZipFile zf = new ZipFile(zip.toFile())) {
            for (ZipEntry e : Collections.list(zf.entries())) {
                parts.put(e.getName(), zf.getInputStream(e).readAllBytes());
            }
        }
        return parts;
    }

    /** prev → next 번들을 만들어 prev에 적용한 결과 파일을 돌려준다. */
    private Path roundTrip(Path prev, Path next, String fileName) {
        Path bundle = tmp.resolve("b" + (seq++) + ".zip");
        Manifest manifest = codec.buildBundle(prev, next, fileName, 1, bundle);
        assertNotNull(manifest, "번들이 만들어져야 한다");
        Path out = tmp.resolve("o" + (seq++));
        codec.applyBundle(prev, bundle, out);
        return out;
    }

    private void assertSameBytes(Path expected, Path actual) throws IOException {
        assertArrayEquals(Files.readAllBytes(expected), Files.readAllBytes(actual));
        assertEquals(VersionCodec.sha256Hex(expected), VersionCodec.sha256Hex(actual));
    }

    // ---------- 판정 ----------

    @Test
    void classify_내용으로_판정한다() throws IOException {
        assertEquals(ContentKind.TEXT, codec.classify(file("# 제목\n본문"), "README.md"));
        assertEquals(ContentKind.TEXT, codec.classify(file("확장자 없음"), "Makefile"));
        assertEquals(ContentKind.TEXT, codec.classify(file(new byte[0]), "empty.txt"));
        assertEquals(ContentKind.BINARY, codec.classify(file(PNG_1), "a.png"));
        // 확장자가 txt여도 UTF-8이 아니면 텍스트로 보지 않는다
        assertEquals(ContentKind.BINARY, codec.classify(file("한글".getBytes(Charset.forName("EUC-KR"))), "a.txt"));
        assertEquals(ContentKind.OOXML, codec.classify(ooxml(docxParts("<w:p/>")), "a.docx"));
        // 손상된(zip이 아닌) docx는 OOXML이 아니다
        assertEquals(ContentKind.BINARY, codec.classify(file(PNG_1), "broken.docx"));
        assertEquals(ContentKind.TEXT, codec.classify(file("zip이 아닌 텍스트"), "broken.docx"));
    }

    // ---------- 일반 텍스트 ----------

    @Test
    void 텍스트_수정_왕복() throws IOException {
        Path v1 = file("첫째 줄\n둘째 줄\n셋째 줄\n");
        Path v2 = file("첫째 줄\n둘째 줄 (수정)\n셋째 줄\n");
        Path v3 = file("첫째 줄\n둘째 줄 (수정)\n셋째 줄\n넷째 줄 추가\n");
        Path v4 = file("둘째 줄 (수정)\n셋째 줄\n넷째 줄 추가\n");

        // v1에 번들을 순서대로 적용하면 각 버전이 바이트 단위로 같아야 한다
        Path r2 = roundTrip(v1, v2, "a.txt");
        assertSameBytes(v2, r2);
        Path r3 = roundTrip(r2, v3, "a.txt");
        assertSameBytes(v3, r3);
        Path r4 = roundTrip(r3, v4, "a.txt");
        assertSameBytes(v4, r4);
    }

    @Test
    void 텍스트_번들의_manifest_형식() throws IOException {
        Path bundle = tmp.resolve("bundle.zip");
        Manifest manifest = codec.buildBundle(file("a\nb\n"), file("a\nc\n"), "a.txt", 4, bundle);

        assertEquals(VersionCodec.FORMAT, manifest.format());
        assertEquals(VersionCodec.KIND_PLAIN, manifest.kind());
        assertEquals(4, manifest.base());
        assertEquals(List.of(new Part("a.txt", VersionCodec.OP_PATCH, "p/0")), manifest.parts());
        // 파일로 쓴 manifest를 다시 읽어도 같다
        assertEquals(manifest, codec.readManifest(bundle));
        assertTrue(readParts(bundle).containsKey("manifest.json"));
    }

    @Test
    void 빈_파일_왕복() throws IOException {
        Path empty = file(new byte[0]);
        Path filled = file("내용이 생겼다\n");

        // 빈 파일 → 내용 추가
        assertSameBytes(filled, roundTrip(empty, filled, "a.txt"));
        // 내용 → 다시 빈 파일 (0바이트)
        Path back = roundTrip(filled, empty, "a.txt");
        assertEquals(0, Files.size(back));
        assertSameBytes(empty, back);
    }

    @Test
    void BOM과_줄바꿈이_보존된다() throws IOException {
        byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
        byte[] body1 = utf8("이름,값\r\n가,1\n나,2\r\n다,3");      // CRLF·LF 혼합, 끝 줄바꿈 없음
        byte[] body2 = utf8("이름,값\r\n가,1\n나,22\r\n다,3\r\n");  // 끝 줄바꿈 생김
        Path v1 = file(concat(bom, body1));
        Path v2 = file(concat(bom, body2));

        assertSameBytes(v2, roundTrip(v1, v2, "a.csv"));
    }

    @Test
    void UTF8이_아닌_텍스트는_번들을_만들지_않는다() throws IOException {
        Charset eucKr = Charset.forName("EUC-KR");
        Path v1 = file("이름,값\n가,1\n".getBytes(eucKr));
        Path v2 = file("이름,값\n가,2\n".getBytes(eucKr));

        // null = 호출자가 전체본(SNAPSHOT)으로 저장한다
        assertNull(codec.buildBundle(v1, v2, "a.csv", 1, tmp.resolve("b.zip")));
    }

    @Test
    void 바이너리와_유형이_다른_경우는_번들을_만들지_않는다() throws IOException {
        Path out = tmp.resolve("b.zip");
        assertNull(codec.buildBundle(file(PNG_1), file(PNG_2), "a.png", 1, out));
        // 텍스트 → 바이너리
        assertNull(codec.buildBundle(file("text"), file(PNG_1), "a.txt", 1, out));
        // 정상 docx → 손상된 docx
        assertNull(codec.buildBundle(ooxml(docxParts("<w:p/>")), file(PNG_1), "a.docx", 1, out));
    }

    // ---------- OOXML ----------

    @Test
    void OOXML_본문_수정은_PATCH로_담긴다() throws IOException {
        Path v1 = ooxml(docxParts(paragraphs(60) + "<w:p>안녕하세요</w:p>"));
        Path v2 = ooxml(docxParts(paragraphs(60) + "<w:p>안녕하세요, 반갑습니다</w:p>"));

        Path bundle = tmp.resolve("b.zip");
        Manifest manifest = codec.buildBundle(v1, v2, "a.docx", 1, bundle);

        assertEquals(VersionCodec.KIND_OOXML, manifest.kind());
        // 바뀐 파트만 기록된다
        assertEquals(1, manifest.parts().size());
        assertEquals("word/document.xml", manifest.parts().get(0).path());
        assertEquals(VersionCodec.OP_PATCH, manifest.parts().get(0).op());

        Path out = tmp.resolve("out.docx");
        codec.applyBundle(v1, bundle, out);
        assertEquals(codec.contentHash(v2), codec.contentHash(out));
        assertNotEquals(codec.contentHash(v1), codec.contentHash(out));
    }

    @Test
    void OOXML_많이_바뀐_텍스트_파트는_패치보다_작은_FULL로_담긴다() throws IOException {
        // 본문이 통째로 다른 내용이 되면 패치는 "이전 전체 삭제 + 새 전체 추가"라서 통째보다 크다
        Path v1 = ooxml(docxParts(paragraphs(60)));
        Path v2 = ooxml(docxParts("<w:p>전혀 다른 짧은 본문</w:p>"));

        Path bundle = tmp.resolve("b.zip");
        Manifest manifest = codec.buildBundle(v1, v2, "a.docx", 1, bundle);
        assertEquals(List.of(new Part("word/document.xml", VersionCodec.OP_FULL, "p/0")), manifest.parts());

        Path out = tmp.resolve("out.docx");
        codec.applyBundle(v1, bundle, out);
        assertEquals(codec.contentHash(v2), codec.contentHash(out));
    }

    /** 포함 글꼴을 흉내 낸 바이너리 (UTF-8로 해독되지 않는 값) */
    private static byte[] fontLike(int size, long seed) {
        byte[] bytes = new byte[size];
        new Random(seed).nextBytes(bytes);
        bytes[0] = (byte) 0xFF;
        return bytes;
    }

    @Test
    void OOXML_앞부분만_바뀐_바이너리_파트는_BYTES로_담긴다() throws IOException {
        // Word는 저장할 때마다 포함 글꼴의 앞 32바이트를 바꾼다
        byte[] font1 = fontLike(20_000, 1);
        byte[] font2 = font1.clone();
        for (int i = 0; i < 32; i++) font2[i] ^= 0x5A;
        Map<String, byte[]> p1 = docxParts("<w:p/>");
        p1.put("word/fonts/font1.odttf", font1);
        Map<String, byte[]> p2 = docxParts("<w:p/>");
        p2.put("word/fonts/font1.odttf", font2);
        Path v1 = ooxml(p1);
        Path v2 = ooxml(p2);

        Path bundle = tmp.resolve("b.zip");
        Manifest manifest = codec.buildBundle(v1, v2, "a.docx", 1, bundle);
        assertEquals(List.of(new Part("word/fonts/font1.odttf", VersionCodec.OP_BYTES, "p/0")), manifest.parts());
        // 이전 길이(4) + 구간 머리(8) + 32바이트
        assertEquals(44, readParts(bundle).get("p/0").length);

        Path out = tmp.resolve("out.docx");
        codec.applyBundle(v1, bundle, out);
        assertArrayEquals(font2, readParts(out).get("word/fonts/font1.odttf"));
        assertEquals(codec.contentHash(v2), codec.contentHash(out));
    }

    @Test
    void OOXML_떨어진_여러_곳이_바뀐_바이너리_파트도_BYTES로_복원된다() throws IOException {
        byte[] a = fontLike(50_000, 2);
        byte[] b = a.clone();
        for (int pos : new int[]{0, 5, 40, 12_345, 12_350, 49_999}) b[pos] ^= 0x01;
        Map<String, byte[]> p1 = docxParts("<w:p/>");
        p1.put("word/media/data.bin", a);
        Map<String, byte[]> p2 = docxParts("<w:p/>");
        p2.put("word/media/data.bin", b);
        Path v1 = ooxml(p1);

        Path bundle = tmp.resolve("b.zip");
        Manifest manifest = codec.buildBundle(v1, ooxml(p2), "a.docx", 1, bundle);
        assertEquals(VersionCodec.OP_BYTES, manifest.parts().get(0).op());

        Path out = tmp.resolve("out.docx");
        codec.applyBundle(v1, bundle, out);
        assertArrayEquals(b, readParts(out).get("word/media/data.bin"));
    }

    @Test
    void OOXML_길이가_다르거나_많이_바뀐_바이너리_파트는_FULL() throws IOException {
        byte[] a = fontLike(20_000, 3);
        byte[] longer = Arrays.copyOf(a, a.length + 1);      // 길이가 다름 (밀림은 찾지 않는다)
        byte[] different = fontLike(20_000, 4);               // 길이는 같지만 거의 전부 다름
        for (byte[] next : List.of(longer, different)) {
            Map<String, byte[]> p1 = docxParts("<w:p/>");
            p1.put("word/fonts/font1.odttf", a);
            Map<String, byte[]> p2 = docxParts("<w:p/>");
            p2.put("word/fonts/font1.odttf", next);
            Path v1 = ooxml(p1);

            Path bundle = tmp.resolve("b" + (seq++) + ".zip");
            Manifest manifest = codec.buildBundle(v1, ooxml(p2), "a.docx", 1, bundle);
            assertEquals(VersionCodec.OP_FULL, manifest.parts().get(0).op());

            Path out = tmp.resolve("o" + (seq++));
            codec.applyBundle(v1, bundle, out);
            assertArrayEquals(next, readParts(out).get("word/fonts/font1.odttf"));
        }
    }

    @Test
    void BYTES_번들을_길이가_다른_이전_본에_적용하면_예외() throws IOException {
        byte[] font1 = fontLike(20_000, 5);
        byte[] font2 = font1.clone();
        font2[3] ^= 0x10;
        Map<String, byte[]> p1 = docxParts("<w:p/>");
        p1.put("word/fonts/font1.odttf", font1);
        Map<String, byte[]> p2 = docxParts("<w:p/>");
        p2.put("word/fonts/font1.odttf", font2);
        Map<String, byte[]> other = docxParts("<w:p/>");
        other.put("word/fonts/font1.odttf", fontLike(19_000, 6));

        Path bundle = tmp.resolve("b.zip");
        codec.buildBundle(ooxml(p1), ooxml(p2), "a.docx", 1, bundle);
        assertThrows(CodecException.class, () -> codec.applyBundle(ooxml(other), bundle, tmp.resolve("out.docx")));
    }

    @Test
    void OOXML_파트_추가() throws IOException {
        Map<String, byte[]> p1 = docxParts(paragraphs(60) + "<w:p>본문</w:p>");
        Map<String, byte[]> p2 = docxParts(paragraphs(60) + "<w:p>본문</w:p><w:drawing/>");
        p2.put("word/media/image1.png", PNG_1);               // 바이너리 파트 추가
        p2.put("word/footer1.xml", utf8("<w:ftr>바닥글</w:ftr>")); // 텍스트 파트 추가 (기존 코드에서 patch_make(null, …) 예외가 나던 경우)
        Path v1 = ooxml(p1);
        Path v2 = ooxml(p2);

        Path bundle = tmp.resolve("b.zip");
        Manifest manifest = codec.buildBundle(v1, v2, "a.docx", 1, bundle);
        Map<String, String> ops = new HashMap<>();
        manifest.parts().forEach(p -> ops.put(p.path(), p.op()));
        assertEquals(VersionCodec.OP_FULL, ops.get("word/media/image1.png"));
        assertEquals(VersionCodec.OP_FULL, ops.get("word/footer1.xml"));
        assertEquals(VersionCodec.OP_PATCH, ops.get("word/document.xml"));

        Path out = tmp.resolve("out.docx");
        codec.applyBundle(v1, bundle, out);
        Map<String, byte[]> restored = readParts(out);
        assertArrayEquals(PNG_1, restored.get("word/media/image1.png"));
        assertArrayEquals(p2.get("word/footer1.xml"), restored.get("word/footer1.xml"));
        assertEquals(codec.contentHash(v2), codec.contentHash(out));
        // 이전 버전(v1)에는 추가된 파트가 없다
        assertFalse(readParts(v1).containsKey("word/media/image1.png"));
    }

    @Test
    void OOXML_파트_삭제() throws IOException {
        Map<String, byte[]> p1 = docxParts("<w:p>본문</w:p><w:drawing/>");
        p1.put("word/media/image1.png", PNG_1);
        p1.put("word/footer1.xml", utf8("<w:ftr>바닥글</w:ftr>"));
        Map<String, byte[]> p2 = docxParts("<w:p>본문</w:p>");
        Path v1 = ooxml(p1);
        Path v2 = ooxml(p2);

        Path bundle = tmp.resolve("b.zip");
        Manifest manifest = codec.buildBundle(v1, v2, "a.docx", 1, bundle);
        assertTrue(manifest.parts().contains(new Part("word/media/image1.png", VersionCodec.OP_DELETE, null)));
        assertTrue(manifest.parts().contains(new Part("word/footer1.xml", VersionCodec.OP_DELETE, null)));

        Path out = tmp.resolve("out.docx");
        codec.applyBundle(v1, bundle, out);
        Map<String, byte[]> restored = readParts(out);
        // 삭제된 파트는 결과에 아예 없어야 한다 (빈 파일로도 남지 않는다)
        assertFalse(restored.containsKey("word/media/image1.png"));
        assertFalse(restored.containsKey("word/footer1.xml"));
        assertEquals(p2.keySet(), restored.keySet());
        assertEquals(codec.contentHash(v2), codec.contentHash(out));
    }

    @Test
    void OOXML_바이너리_파트_교체는_FULL() throws IOException {
        Map<String, byte[]> p1 = docxParts("<w:p/>");
        p1.put("word/media/image1.png", PNG_1);
        Map<String, byte[]> p2 = docxParts("<w:p/>");
        p2.put("word/media/image1.png", PNG_2);
        Path v1 = ooxml(p1);
        Path v2 = ooxml(p2);

        Path bundle = tmp.resolve("b.zip");
        Manifest manifest = codec.buildBundle(v1, v2, "a.docx", 1, bundle);
        assertEquals(List.of(new Part("word/media/image1.png", VersionCodec.OP_FULL, "p/0")), manifest.parts());

        Path out = tmp.resolve("out.docx");
        codec.applyBundle(v1, bundle, out);
        assertArrayEquals(PNG_2, readParts(out).get("word/media/image1.png"));
    }

    @Test
    void OOXML_재압축_엔트리_이름은_슬래시이고_ContentTypes가_맨_앞이다() throws IOException {
        // [Content_Types].xml이 맨 앞이 아닌 원본
        Map<String, byte[]> p1 = new LinkedHashMap<>();
        p1.put("word/document.xml", utf8("<w:document>하나</w:document>"));
        p1.put("word/media/image1.png", PNG_1);
        p1.put("[Content_Types].xml", utf8("<Types/>"));
        Map<String, byte[]> p2 = new LinkedHashMap<>(p1);
        p2.put("word/document.xml", utf8("<w:document>하나 둘</w:document>"));
        p2.put("customXml/item1.xml", utf8("<item/>"));
        Path v1 = ooxml(p1);
        Path v2 = ooxml(p2);

        Path out = roundTrip(v1, v2, "a.docx");
        List<String> names = new ArrayList<>(readParts(out).keySet());
        assertEquals("[Content_Types].xml", names.get(0));
        assertTrue(names.stream().noneMatch(n -> n.contains("\\")), "엔트리 이름에 역슬래시가 없어야 한다");
        assertTrue(names.contains("word/media/image1.png"));
        assertTrue(names.contains("customXml/item1.xml"));
        assertEquals(codec.contentHash(v2), codec.contentHash(out));
    }

    @Test
    void contentHash는_엔트리_순서와_무관하고_내용에는_민감하다() throws IOException {
        Map<String, byte[]> ordered = docxParts("<w:p>같은 내용</w:p>");
        Map<String, byte[]> reversed = new LinkedHashMap<>();
        List<String> keys = new ArrayList<>(ordered.keySet());
        Collections.reverse(keys);
        keys.forEach(k -> reversed.put(k, ordered.get(k)));

        Path a = ooxml(ordered);
        Path b = ooxml(reversed);
        assertEquals(codec.contentHash(a), codec.contentHash(b));
        assertNotEquals(VersionCodec.sha256Hex(a), VersionCodec.sha256Hex(b)); // 바이트는 다르다

        Path c = ooxml(docxParts("<w:p>다른 내용</w:p>"));
        assertNotEquals(codec.contentHash(a), codec.contentHash(c));
    }

    // ---------- 조용히 틀리지 않는다 ----------

    @Test
    void 맞지_않는_이전_본에_적용하면_예외() throws IOException {
        Path v1 = file("가나다라마바사\n아자차카타파하\n");
        Path v2 = file("가나다라마바사\n아자차카타파하 수정\n");
        Path bundle = tmp.resolve("b.zip");
        codec.buildBundle(v1, v2, "a.txt", 1, bundle);

        // 전혀 다른 내용에는 패치가 붙지 않는다 → 깨진 결과 대신 예외
        Path wrongBase = file("0123456789 completely different content 0123456789\n");
        assertThrows(CodecException.class, () -> codec.applyBundle(wrongBase, bundle, tmp.resolve("out")));
    }

    @Test
    void 이전_본에_없는_파트를_지우거나_패치하면_예외() throws IOException {
        Map<String, byte[]> p1 = docxParts("<w:p/>");
        p1.put("word/media/image1.png", PNG_1);
        Path v1 = ooxml(p1);
        Path v2 = ooxml(docxParts("<w:p/>"));
        Path bundle = tmp.resolve("b.zip");
        codec.buildBundle(v1, v2, "a.docx", 1, bundle);

        // 이미지가 없는 본(v2)에 "이미지 삭제" 번들을 적용
        assertThrows(CodecException.class, () -> codec.applyBundle(v2, bundle, tmp.resolve("out.docx")));
    }

    @Test
    void manifest가_없는_zip은_예외() throws IOException {
        Path notBundle = tmp.resolve("x.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(notBundle))) {
            zos.putNextEntry(new ZipEntry("p/0"));
            zos.write(1);
            zos.closeEntry();
        }
        Path base = file("abc");
        assertThrows(CodecException.class, () -> codec.applyBundle(base, notBundle, tmp.resolve("out")));
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }
}
