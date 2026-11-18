// experiments/gen-scenarios.mjs
// 추가 시나리오 실험(결과.md 8장)의 계획 파일과 그림을 만든다. 시드가 고정돼 있어 다시 돌려도 같은 파일이 나온다.
// 실제 문서 저장은 gen-office-scenarios.ps1이 이 계획을 읽어 Word / Excel / PowerPoint(COM)로 한다.
//
// 실행:  node experiments/gen-scenarios.mjs <시나리오 데이터셋 폴더>
//        powershell -ExecutionPolicy Bypass -File experiments\gen-office-scenarios.ps1 -Dataset <같은 폴더>
//
// 만드는 것:
//   <폴더>/_plans/<계열>.json  계열마다 처음 문서(base)와 v2…v20에서 할 일(ops) 목록
//   <폴더>/_plans/_images/     서로 다른 그림 48장. 짝수 번호는 PNG(400~480 픽셀 폭, 약 300~500KB),
//                             홀수 번호는 960~1088 픽셀 폭 PNG를 gen-office-scenarios.ps1이 JPEG(품질 85)로 바꿔 쓴다
//
// 계열 (모두 20버전, 버전마다 아래 일을 한 번 하고 저장):
//   docx-imgadd-end  글 40문단. 버전마다 문서 끝에 그림 1장 넣기
//   docx-imgadd-mid  글 40문단. 버전마다 임의의 문단 앞에 그림 1장 넣기
//   docx-imgdel      글 40문단 + 그림 20장. 버전마다 임의의 그림 1장 빼기
//   docx-imgswap     글 40문단 + 그림 5장. 버전마다 그림 1장을 같은 자리에서 다른 그림으로 바꾸기
//   docx-table-shape 글 30문단 + 표 25행×5열 + 도형 4개. 버전마다 표 칸 6개의 글과 도형 1개의 위치·크기·색 바꾸기
//   pptx-shape       슬라이드 15장 × 도형 6개. 버전마다 도형 5개의 위치·크기·색 바꾸기
//   pptx-imgaddel    슬라이드 15장(제목 + 글머리) + 그림 5장. 버전마다 그림 1장 넣기 또는 빼기
//   xlsx-chart       240행×4열 숫자 + 차트 2개(꺾은선, 세로 막대). 버전마다 칸 15개의 값 바꾸기
//   xlsx-sheets      시트 3장(200행×6열). 버전마다 시트 1장 추가 또는 삭제
import fs from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';

const OUT = process.argv[2];
if (!OUT) {
  console.error('사용법: node experiments/gen-scenarios.mjs <시나리오 데이터셋 폴더>');
  process.exit(2);
}
const VERSIONS = 20;
const IMAGE_COUNT = 48;

// ───────── 난수 (gen-dataset.mjs와 같은 생성기) ─────────
function rng(seed) {
  let a = seed >>> 0;
  return () => {
    a = (a + 0x6D2B79F5) >>> 0;
    let t = a;
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}
const seedOf = (text) => [...text].reduce((h, c) => (Math.imul(h, 31) + c.charCodeAt(0)) >>> 0, 7);
const pick = (r, list) => list[Math.floor(r() * list.length)];
const int = (r, lo, hi) => lo + Math.floor(r() * (hi - lo + 1));
function shuffle(r, list) {
  const a = list.slice();
  for (let i = a.length - 1; i > 0; i--) { const j = int(r, 0, i); [a[i], a[j]] = [a[j], a[i]]; }
  return a;
}

const KO = ['동기화', '버전', '복원', '스냅샷', '차분', '저장소', '파일', '폴더', '기기', '충돌', '서버', '클라이언트', '업로드',
  '다운로드', '해시', '검증', '백업', '문서', '수정', '삭제', '변경', '목록', '기록', '주기', '크기', '시간', '결과', '실험',
  '측정', '비율', '방식', '구조', '설계', '구현', '시험', '사용자', '요청', '응답', '처리', '상태', '오류', '재시도', '대기',
  '확인', '비교', '적용', '생성', '누적', '기준', '전체본', '압축', '전송', '경로', '이름', '내용', '원본', '사본', '최신'];
const sentence = (r, lo, hi) => Array.from({ length: int(r, lo, hi) }, () => pick(r, KO)).join(' ');
const color = (r) => int(r, 0, 0xFFFFFF); // COM의 RGB 값(0xBBGGRR)

// ───────── 그림 (gen-dataset.mjs와 같은 PNG 부호화) ─────────
const CRC = (() => {
  const t = new Uint32Array(256);
  for (let n = 0; n < 256; n++) { let c = n; for (let k = 0; k < 8; k++) c = c & 1 ? 0xEDB88320 ^ (c >>> 1) : c >>> 1; t[n] = c >>> 0; }
  return t;
})();
function crc32(buf) { let c = 0xFFFFFFFF; for (const b of buf) c = CRC[(c ^ b) & 0xFF] ^ (c >>> 8); return (c ^ 0xFFFFFFFF) >>> 0; }
function chunk(type, data) {
  const len = Buffer.alloc(4); len.writeUInt32BE(data.length);
  const body = Buffer.concat([Buffer.from(type, 'ascii'), data]);
  const crc = Buffer.alloc(4); crc.writeUInt32BE(crc32(body));
  return Buffer.concat([len, body, crc]);
}
function encodePng(w, h, rgb) {
  const raw = Buffer.alloc((w * 3 + 1) * h);
  for (let y = 0; y < h; y++) rgb.copy(raw, y * (w * 3 + 1) + 1, y * w * 3, (y + 1) * w * 3);
  const ihdr = Buffer.alloc(13); ihdr.writeUInt32BE(w, 0); ihdr.writeUInt32BE(h, 4); ihdr[8] = 8; ihdr[9] = 2;
  return Buffer.concat([Buffer.from([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A]),
    chunk('IHDR', ihdr), chunk('IDAT', zlib.deflateSync(raw, { level: 6 })), chunk('IEND', Buffer.alloc(0))]);
}
// 사각형마다 부드러운 색 변화 + 잡음 (사진 비슷한 그림. 잡음 때문에 PNG로는 거의 압축되지 않는다)
function makeImage(seedText, w, h) {
  const r = rng(seedOf(seedText));
  const rgb = Buffer.alloc(w * h * 3);
  for (let y0 = 0; y0 < h; y0 += 80) for (let x0 = 0; x0 < w; x0 += 80) {
    const base = [int(r, 0, 255), int(r, 0, 255), int(r, 0, 255)];
    const slope = [r() - 0.5, r() - 0.5, r() - 0.5];
    for (let y = y0; y < Math.min(h, y0 + 80); y++) for (let x = x0; x < Math.min(w, x0 + 80); x++) for (let c = 0; c < 3; c++) {
      const v = base[c] + slope[c] * (x - x0 + y - y0) + (r() - 0.5) * 24;
      rgb[(y * w + x) * 3 + c] = Math.max(0, Math.min(255, Math.round(v)));
    }
  }
  return encodePng(w, h, rgb);
}
// 그림 번호 → 파일 이름. 홀수는 JPEG(gen-office-scenarios.ps1이 같은 PNG를 JPEG로 바꿔 둔다)
const imageName = (i) => `scn${String(i).padStart(2, '0')}.${i % 2 ? 'jpg' : 'png'}`;

// ───────── 계획 ─────────
const plans = [];
function plan(series, kind, how, base, ops) {
  if (ops.length !== VERSIONS - 1) throw new Error(`${series}: ops 수가 ${ops.length}`);
  plans.push({ series, kind, versions: VERSIONS, how, base, ops });
}
const paragraphs = (r, n) => Array.from({ length: n }, () => ({ t: 'p', text: sentence(r, 30, 60) }));

// docx 그림 시나리오. items = 문단 목록(글 또는 그림 한 장짜리 문단). 위치는 1부터 센 문단 번호
function docxImages(series, how, { initial, step }) {
  const r = rng(seedOf(series));
  const pool = shuffle(r, Array.from({ length: IMAGE_COUNT }, (_, i) => i + 1));
  let nextPic = 1;
  const newPic = () => ({ t: 'img', id: `pic-${nextPic++}`, image: imageName(pool.shift()) });
  const items = paragraphs(r, 40);
  for (let n = 0; n < initial; n++) items.splice(int(r, 0, items.length - 1), 0, newPic()); // 마지막 문단은 늘 글
  const base = { items: items.map((x) => ({ ...x })) };
  const ops = [];
  for (let v = 2; v <= VERSIONS; v++) ops.push([step(r, items, newPic)]);
  plan(series, 'docx', how, base, ops);
}

docxImages('docx-imgadd-end', 'Word(COM)로 저장. 글 40문단, 버전마다 문서 끝에 그림 1장을 넣음', {
  initial: 0,
  step: (r, items, newPic) => { const p = newPic(); items.push(p); return { op: 'addImage', at: items.length, id: p.id, image: p.image }; },
});
docxImages('docx-imgadd-mid', 'Word(COM)로 저장. 글 40문단, 버전마다 임의의 문단 앞에 그림 1장을 넣음', {
  initial: 0,
  step: (r, items, newPic) => {
    const p = newPic();
    const at = int(r, 1, items.length); // 이 번호의 문단 앞에 넣는다(마지막 글 문단 앞까지)
    items.splice(at - 1, 0, p);
    return { op: 'addImage', at, id: p.id, image: p.image };
  },
});
docxImages('docx-imgdel', 'Word(COM)로 저장. 글 40문단 + 그림 20장으로 시작해 버전마다 임의의 그림 1장을 뺌', {
  initial: 20,
  step: (r, items) => {
    const pics = items.filter((x) => x.t === 'img');
    const victim = pick(r, pics);
    items.splice(items.indexOf(victim), 1);
    return { op: 'delImage', id: victim.id };
  },
});
docxImages('docx-imgswap', 'Word(COM)로 저장. 글 40문단 + 그림 5장, 버전마다 그림 1장을 같은 자리에서 다른 그림으로 바꿈', {
  initial: 5,
  step: (r, items, newPic) => {
    const pics = items.filter((x) => x.t === 'img');
    const victim = pick(r, pics);
    const p = newPic();
    items[items.indexOf(victim)] = p;
    return { op: 'swapImage', id: victim.id, newId: p.id, image: p.image };
  },
});

// docx 표·도형
{
  const series = 'docx-table-shape';
  const r = rng(seedOf(series));
  const items = [...paragraphs(r, 15), { t: 'table' }, ...paragraphs(r, 15)];
  const rows = 25, cols = 5;
  const cells = Array.from({ length: rows }, () => Array.from({ length: cols }, () => sentence(r, 1, 4)));
  const shapes = Array.from({ length: 4 }, (_, i) => ({
    name: `shape-${i + 1}`, type: pick(r, [1, 5, 9]), left: int(r, 40, 380), top: int(r, 60, 600),
    width: int(r, 80, 180), height: int(r, 40, 120), color: color(r), text: sentence(r, 2, 4),
  }));
  const ops = [];
  for (let v = 2; v <= VERSIONS; v++) {
    const list = [];
    for (let n = 0; n < 6; n++) list.push({ op: 'cell', row: int(r, 1, rows), col: int(r, 1, cols), text: sentence(r, 1, 4) });
    list.push({ op: 'shape', name: pick(r, shapes).name, left: int(r, 40, 380), top: int(r, 60, 600),
      width: int(r, 80, 180), height: int(r, 40, 120), color: color(r) });
    ops.push(list);
  }
  plan(series, 'docx', 'Word(COM)로 저장. 글 30문단 + 표 25행×5열 + 도형 4개, 버전마다 표 칸 6개의 글과 도형 1개의 위치·크기·색을 바꿈',
    { items, table: { at: 16, rows, cols, cells }, shapes }, ops);
}

// pptx 도형
{
  const series = 'pptx-shape';
  const r = rng(seedOf(series));
  const slides = Array.from({ length: 15 }, (_, s) => ({
    title: `슬라이드 ${s + 1} ${sentence(r, 2, 4)}`,
    shapes: Array.from({ length: 6 }, (_, k) => ({
      name: `s${s + 1}-${k + 1}`, type: pick(r, [1, 5, 7, 9]), left: int(r, 20, 560), top: int(r, 90, 380),
      width: int(r, 60, 200), height: int(r, 40, 140), color: color(r), text: sentence(r, 1, 3),
    })),
  }));
  const ops = [];
  for (let v = 2; v <= VERSIONS; v++) {
    const list = [];
    for (let n = 0; n < 5; n++) {
      const s = int(r, 1, slides.length);
      list.push({ op: 'shape', slide: s, name: `s${s}-${int(r, 1, 6)}`, left: int(r, 20, 560), top: int(r, 90, 380),
        width: int(r, 60, 200), height: int(r, 40, 140), color: color(r) });
    }
    ops.push(list);
  }
  plan(series, 'pptx', 'PowerPoint(COM)로 저장. 슬라이드 15장 × 도형 6개, 버전마다 도형 5개의 위치·크기·색을 바꿈', { slides }, ops);
}

// pptx 그림 넣기·빼기
{
  const series = 'pptx-imgaddel';
  const r = rng(seedOf(series));
  const pool = shuffle(r, Array.from({ length: IMAGE_COUNT }, (_, i) => i + 1));
  let nextPic = 1;
  const slides = Array.from({ length: 15 }, (_, s) => ({
    title: `슬라이드 ${s + 1}`, body: Array.from({ length: 5 }, () => sentence(r, 6, 12)),
  }));
  const place = () => ({ left: int(r, 300, 520), top: int(r, 150, 330), width: 240, height: 180 });
  const pics = [];
  const newPic = (slide) => ({ slide, id: `pic-${nextPic++}`, image: imageName(pool.shift()), ...place() });
  for (let n = 0; n < 5; n++) pics.push(newPic(int(r, 1, slides.length)));
  const base = { slides, pictures: pics.map((p) => ({ ...p })) };
  const ops = [];
  for (let v = 2; v <= VERSIONS; v++) {
    const add = pics.length <= 2 ? true : pics.length >= 10 ? false : r() < 0.55;
    if (add) { const p = newPic(int(r, 1, slides.length)); pics.push(p); ops.push([{ op: 'addImage', ...p }]); }
    else { const p = pick(r, pics); pics.splice(pics.indexOf(p), 1); ops.push([{ op: 'delImage', slide: p.slide, id: p.id }]); }
  }
  plan(series, 'pptx', 'PowerPoint(COM)로 저장. 슬라이드 15장(제목 + 글머리 5줄) + 그림 5장, 버전마다 그림 1장을 넣거나 뺌', base, ops);
}

// xlsx 차트
{
  const series = 'xlsx-chart';
  const r = rng(seedOf(series));
  const rows = 240;
  const data = Array.from({ length: rows }, (_, i) => [`R${i + 1}`, ...Array.from({ length: 4 }, () => int(r, 100, 9999))]);
  const ops = [];
  for (let v = 2; v <= VERSIONS; v++) {
    ops.push([{ op: 'cells', changes: Array.from({ length: 15 }, () => [int(r, 1, rows), int(r, 2, 5), int(r, 100, 9999)]) }]);
  }
  plan(series, 'xlsx', 'Excel(COM)로 저장. 240행×4열 숫자 + 차트 2개(전체 꺾은선, 앞 24행 세로 막대), 버전마다 칸 15개의 값을 바꿈',
    { header: ['label', 'a', 'b', 'c', 'd'], data, charts: [{ type: 4, rows }, { type: 51, rows: 24 }] }, ops);
}

// xlsx 시트 추가·삭제
{
  const series = 'xlsx-sheets';
  const r = rng(seedOf(series));
  let nextSheet = 1;
  const DEPTS = ['개발', '기획', '디자인', '영업', '인사', '재무', '운영', '품질'];
  const sheetData = () => Array.from({ length: 200 }, (_, i) => [i + 1, pick(r, DEPTS), int(r, 1000, 999999),
    Math.round(r() * 10000) / 100, sentence(r, 1, 3), int(r, 0, 1)]);
  const newSheet = () => ({ name: `S${nextSheet++}`, data: sheetData() });
  const sheets = [newSheet(), newSheet(), newSheet()];
  const base = { header: ['id', 'dept', 'amount', 'score', 'memo', 'flag'], sheets: sheets.map((s) => ({ ...s })) };
  const ops = [];
  for (let v = 2; v <= VERSIONS; v++) {
    const add = sheets.length <= 2 ? true : sheets.length >= 8 ? false : r() < 0.6;
    if (add) { const s = newSheet(); sheets.push(s); ops.push([{ op: 'addSheet', ...s }]); }
    else { const s = pick(r, sheets); sheets.splice(sheets.indexOf(s), 1); ops.push([{ op: 'delSheet', name: s.name }]); }
  }
  plan(series, 'xlsx', 'Excel(COM)로 저장. 시트 3장(200행×6열)으로 시작해 버전마다 시트 1장을 추가하거나 삭제(추가는 맨 뒤)', base, ops);
}

// ───────── 쓰기 ─────────
const planDir = path.join(OUT, '_plans');
const imgDir = path.join(planDir, '_images');
fs.mkdirSync(imgDir, { recursive: true });
for (let i = 1; i <= IMAGE_COUNT; i++) {
  // 홀수(JPEG가 될 것)는 크게 만든다. 같은 크기면 JPEG가 20KB 남짓으로 너무 작아진다(960폭 품질 85 → 약 150~250KB)
  const w = i % 2 ? [960, 1024, 1088][i % 3] : [400, 440, 480][i % 3];
  fs.writeFileSync(path.join(imgDir, `scn${String(i).padStart(2, '0')}.png`), makeImage(`scenario-image-${i}`, w, w * 3 / 4));
}
for (const p of plans) {
  fs.writeFileSync(path.join(planDir, `${p.series}.json`), JSON.stringify(p));
  console.log(`_plans/${p.series}.json: ${p.kind}, ops ${p.ops.length}개`);
}
console.log(`그림 ${IMAGE_COUNT}장 → ${imgDir}`);
