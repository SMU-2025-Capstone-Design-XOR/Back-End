// experiments/gen-dataset.mjs
// 실험(docs/design.md 5장)용 데이터셋 생성기. 시드가 고정돼 있어 다시 돌려도 같은 파일이 나온다.
//
// 실행:  node experiments/gen-dataset.mjs <데이터셋 폴더>
//        (이어서 Office 문서는  powershell -File experiments/gen-office.ps1 -Dataset <데이터셋 폴더>)
//
// 만드는 것 (계열마다 <폴더>/<계열>/v01.<확장자> … v20.<확장자> 와 meta.json):
//   - txt / csv / json  × 수정 비율 1·10·50%   (약 300KB)
//   - txt 크기 변화: 10KB, 1MB, 5MB (수정 비율 1%)
//   - png × 수정 비율 1·10·50% (800×600, 바뀐 면적 기준)
//   - git 이력: 이 프로젝트 두 저장소에서 커밋이 많은 파일의 커밋별 내용 (실제 수정 이력)
//   - _office/<계열>/vNN.json : gen-office.ps1이 Word/Excel/PowerPoint에 넣을 내용 (문단·행·슬라이드 글)
//
// "수정 비율 r"의 뜻: 버전마다 단위(줄·행·객체·문단·슬라이드 글머리)의 r 만큼을 골라 고친다.
//   텍스트 계열: 고른 단위의 70%는 일부 낱말·칸을 바꾸고, 15%는 지우고, 15%는 뒤에 새 단위를 끼워 넣는다.
//   Office 계열: 고른 단위의 일부 낱말·칸을 바꾼다(추가·삭제 없음).
//   png: 그림 면적의 r 만큼을 사각형으로 다시 칠한다.
import fs from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const OUT = process.argv[2];
if (!OUT) {
  console.error('사용법: node experiments/gen-dataset.mjs <데이터셋 폴더>');
  process.exit(2);
}
const VERSIONS = 20;
const RATIOS = [1, 10, 50];
const HERE = path.dirname(fileURLToPath(import.meta.url));
const XOR_ROOT = path.resolve(HERE, '..', '..'); // Back-End와 Front-end가 나란히 있는 폴더

// ───────── 난수 (시드 고정) ─────────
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

const KO = ['동기화', '버전', '복원', '스냅샷', '차분', '저장소', '파일', '폴더', '기기', '충돌', '서버', '클라이언트', '업로드',
  '다운로드', '해시', '검증', '백업', '문서', '수정', '삭제', '변경', '목록', '기록', '주기', '크기', '시간', '결과', '실험',
  '측정', '비율', '방식', '구조', '설계', '구현', '시험', '사용자', '요청', '응답', '처리', '상태', '오류', '재시도', '대기',
  '확인', '비교', '적용', '생성', '누적', '기준', '전체본', '압축', '전송', '경로', '이름', '내용', '원본', '사본', '최신'];
const EN = ['sync', 'version', 'restore', 'snapshot', 'delta', 'storage', 'file', 'folder', 'device', 'conflict', 'server',
  'client', 'upload', 'download', 'hash', 'verify', 'backup', 'document', 'change', 'cursor', 'bundle', 'patch', 'queue',
  'retry', 'state', 'latency', 'size', 'ratio', 'baseline', 'result', 'request', 'response', 'manifest', 'part', 'chain'];
const NAMES = ['김민준', '이서연', '박도윤', '최지우', '정하준', '강서윤', '조시우', '윤하은', '장주원', '임지호', '한예린', '오건우'];
const DEPTS = ['개발', '기획', '디자인', '영업', '인사', '재무', '운영', '품질'];

const word = (r) => (r() < 0.7 ? pick(r, KO) : pick(r, EN));
const sentence = (r, lo = 6, hi = 14) => Array.from({ length: int(r, lo, hi) }, () => word(r));
const date = (r) => `2026-${String(int(r, 1, 12)).padStart(2, '0')}-${String(int(r, 1, 28)).padStart(2, '0')}`;

// ───────── 유형별 "단위" (낱말·칸의 배열) ─────────
// newUnit: 새 단위를 만든다.  render: 단위 배열을 파일 내용으로 만든다.
const KINDS = {
  txt: {
    ext: 'txt',
    newUnit: (r) => sentence(r, 8, 18),
    editToken: (r) => word(r),
    render: (units) => units.map((u) => u.join(' ')).join('\n') + '\n',
  },
  csv: {
    ext: 'csv',
    newUnit: (r, id) => [String(id), pick(r, NAMES), pick(r, DEPTS), date(r), String(int(r, 1000, 9999999)),
      (r() * 100).toFixed(2), sentence(r, 2, 5).join(' ')],
    editField: (r, unit, i) => KINDS.csv.newUnit(r, unit[0])[i],
    keepFirst: true,
    render: (units) => 'id,name,dept,date,amount,score,memo\n' + units.map((u) => u.join(',')).join('\n') + '\n',
  },
  json: {
    ext: 'json',
    newUnit: (r, id) => [String(id), pick(r, NAMES), pick(r, DEPTS), date(r), String(int(r, 1000, 9999999)),
      (r() * 100).toFixed(2), sentence(r, 2, 5).join(' '), r() < 0.5 ? 'true' : 'false'],
    editField: (r, unit, i) => KINDS.json.newUnit(r, unit[0])[i],
    keepFirst: true,
    render: (units) => '[\n' + units.map((u) => '  {\n'
      + `    "id": ${u[0]},\n    "name": "${u[1]}",\n    "dept": "${u[2]}",\n    "date": "${u[3]}",\n`
      + `    "amount": ${u[4]},\n    "score": ${u[5]},\n    "memo": "${u[6]}",\n    "active": ${u[7]}\n  }`).join(',\n') + '\n]\n',
  },
};

// 단위 하나의 일부(약 30%, 최소 1개)를 바꾼다
function editUnit(r, kind, unit) {
  const out = unit.slice();
  const from = kind.keepFirst ? 1 : 0;
  const count = Math.max(1, Math.round((out.length - from) * 0.3));
  for (let n = 0; n < count; n++) {
    const i = int(r, from, out.length - 1);
    out[i] = kind.editField ? kind.editField(r, out, i) : kind.editToken(r);
  }
  return out;
}

// 다음 버전의 단위 배열. structural=true면 삭제·삽입도 섞는다
function nextVersion(r, kind, units, ratio, structural, nextId) {
  const count = Math.max(1, Math.round(units.length * ratio / 100));
  const chosen = new Set();
  while (chosen.size < Math.min(count, units.length)) chosen.add(int(r, 0, units.length - 1));
  const out = [];
  units.forEach((unit, i) => {
    if (!chosen.has(i)) { out.push(unit); return; }
    const roll = structural ? r() : 0;
    if (roll < 0.7) out.push(editUnit(r, kind, unit));
    else if (roll < 0.85) { /* 삭제 */ }
    else { out.push(unit); out.push(kind.newUnit(r, nextId.value++)); }
  });
  return out;
}

function writeSeries(name, meta, contents) {
  const dir = path.join(OUT, name);
  fs.rmSync(dir, { recursive: true, force: true });
  fs.mkdirSync(dir, { recursive: true });
  contents.forEach((buf, i) => fs.writeFileSync(path.join(dir, `v${String(i + 1).padStart(2, '0')}.${meta.ext}`), buf));
  fs.writeFileSync(path.join(dir, 'meta.json'), JSON.stringify({ series: name, versions: contents.length, ...meta }, null, 2));
  console.log(`${name}: ${contents.length}개 버전, v1 ${contents[0].length}바이트`);
}

function textSeries(name, kindName, ratio, targetBytes) {
  const kind = KINDS[kindName];
  const r = rng(seedOf(name));
  const nextId = { value: 1 };
  let units = [];
  let bytes = 0;
  while (bytes < targetBytes) {
    const unit = kind.newUnit(r, nextId.value++);
    units.push(unit);
    bytes += Buffer.byteLength(kind.render([unit]));
  }
  const contents = [];
  for (let v = 1; v <= VERSIONS; v++) {
    if (v > 1) units = nextVersion(r, kind, units, ratio, true, nextId);
    contents.push(Buffer.from(kind.render(units)));
  }
  writeSeries(name, { type: kindName, ext: kind.ext, ratio, group: 'generated',
    how: `Node 생성 (${kindName}, 버전마다 단위의 ${ratio}%를 수정·삭제·삽입)` }, contents);
}

// ───────── PNG (의존성 없이 직접 부호화) ─────────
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
  for (let y = 0; y < h; y++) rgb.copy(raw, y * (w * 3 + 1) + 1, y * w * 3, (y + 1) * w * 3); // 필터 0
  const ihdr = Buffer.alloc(13); ihdr.writeUInt32BE(w, 0); ihdr.writeUInt32BE(h, 4); ihdr[8] = 8; ihdr[9] = 2;
  return Buffer.concat([Buffer.from([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A]),
    chunk('IHDR', ihdr), chunk('IDAT', zlib.deflateSync(raw, { level: 6 })), chunk('IEND', Buffer.alloc(0))]);
}
// 사각형 영역을 "사진 비슷하게"(부드러운 색 변화 + 잡음) 칠한다
function paint(r, rgb, w, x0, y0, rw, rh) {
  const base = [int(r, 0, 255), int(r, 0, 255), int(r, 0, 255)];
  const slope = [r() - 0.5, r() - 0.5, r() - 0.5];
  for (let y = y0; y < y0 + rh; y++) for (let x = x0; x < x0 + rw; x++) for (let c = 0; c < 3; c++) {
    const v = base[c] + slope[c] * (x - x0 + y - y0) * 0.5 + (r() - 0.5) * 24;
    rgb[(y * w + x) * 3 + c] = Math.max(0, Math.min(255, Math.round(v)));
  }
}
function makeImage(seedText, w, h) {
  const r = rng(seedOf(seedText));
  const rgb = Buffer.alloc(w * h * 3);
  for (let y = 0; y < h; y += 100) for (let x = 0; x < w; x += 100) paint(r, rgb, w, x, y, Math.min(100, w - x), Math.min(100, h - y));
  return { r, rgb };
}
function pngSeries(name, ratio) {
  const w = 800, h = 600;
  const { r, rgb } = makeImage(name, w, h);
  const contents = [];
  for (let v = 1; v <= VERSIONS; v++) {
    if (v > 1) {
      const rw = Math.max(8, Math.round(w * Math.sqrt(ratio / 100)));
      const rh = Math.max(6, Math.round(h * Math.sqrt(ratio / 100)));
      paint(r, rgb, w, int(r, 0, w - rw), int(r, 0, h - rh), rw, rh);
    }
    contents.push(encodePng(w, h, rgb));
  }
  writeSeries(name, { type: 'png', ext: 'png', ratio, group: 'generated',
    how: `Node 생성 (800×600 PNG, 버전마다 면적의 ${ratio}%를 다시 칠함)` }, contents);
}

// ───────── git 이력 (실제 수정 이력) ─────────
function gitSeries(name, repoDir, filePath) {
  const repo = path.join(XOR_ROOT, repoDir);
  let hashes;
  try {
    hashes = execFileSync('git', ['-C', repo, 'log', '--format=%H', '--reverse', '--', filePath], { encoding: 'utf8' })
      .split('\n').filter(Boolean);
  } catch (e) {
    console.log(`${name}: git 이력을 읽지 못해 건너뜀 (${e.message.split('\n')[0]})`);
    return;
  }
  const contents = [];
  for (const hash of hashes) {
    let buf;
    try { buf = execFileSync('git', ['-C', repo, 'show', `${hash}:${filePath}`], { maxBuffer: 64 * 1024 * 1024 }); } catch { continue; } // 그 커밋에서 지워진 경우
    if (contents.length && contents[contents.length - 1].equals(buf)) continue;
    contents.push(buf);
    if (contents.length === VERSIONS) break;
  }
  if (contents.length < 2) { console.log(`${name}: 버전이 2개 미만이라 건너뜀`); return; }
  writeSeries(name, { type: 'git', ext: path.extname(filePath).slice(1) || 'txt', ratio: null, group: 'real',
    how: `${repoDir} 저장소 ${filePath}의 커밋별 내용 (처음 ${contents.length}개 커밋)` }, contents);
}

// ───────── Office에 넣을 내용 (gen-office.ps1이 읽는다) ─────────
function officePlan(name, kind, ratio, options = {}) {
  const r = rng(seedOf(name));
  const dir = path.join(OUT, '_office', name);
  fs.rmSync(dir, { recursive: true, force: true });
  fs.mkdirSync(dir, { recursive: true });
  let units;
  const english = options.english;
  const para = () => (english ? Array.from({ length: int(r, 30, 60) }, () => pick(r, EN)) : sentence(r, 30, 60));
  const editor = {
    newUnit: () => para(),
    editToken: () => (english ? pick(r, EN) : word(r)),
  };
  if (kind === 'docx') units = Array.from({ length: 150 }, () => para());
  else if (kind === 'pptx') units = Array.from({ length: 100 }, () => (english ? Array.from({ length: int(r, 6, 12) }, () => pick(r, EN)) : sentence(r, 6, 12)));
  else units = Array.from({ length: 2000 }, (_, i) => KINDS.csv.newUnit(r, i + 1)); // xlsx: 행
  const unitKind = kind === 'xlsx' ? KINDS.csv : editor;
  for (let v = 1; v <= VERSIONS; v++) {
    if (v > 1) units = nextVersion(r, unitKind, units, ratio, false, { value: 0 });
    const data = kind === 'xlsx'
      ? units.map((u) => [Number(u[0]), u[1], u[2], u[3], Number(u[4]), Number(u[5]), u[6]])
      : units.map((u) => u.join(' '));
    fs.writeFileSync(path.join(dir, `v${String(v).padStart(2, '0')}.json`), JSON.stringify(data));
  }
  fs.writeFileSync(path.join(dir, 'plan.json'), JSON.stringify({ series: name, kind, ratio, versions: VERSIONS, ...options }));
  console.log(`_office/${name}: ${kind} 내용 ${VERSIONS}개 버전`);
}

// ───────── 실행 ─────────
fs.mkdirSync(OUT, { recursive: true });
for (const kindName of ['txt', 'csv', 'json']) for (const ratio of RATIOS) {
  textSeries(`${kindName}-r${String(ratio).padStart(2, '0')}`, kindName, ratio, 300 * 1024);
}
textSeries('txt-10k-r01', 'txt', 1, 10 * 1024);
textSeries('txt-1m-r01', 'txt', 1, 1024 * 1024);
textSeries('txt-5m-r01', 'txt', 1, 5 * 1024 * 1024);
for (const ratio of RATIOS) pngSeries(`png-r${String(ratio).padStart(2, '0')}`, ratio);

gitSeries('git-FileService.java', 'Back-End', 'src/main/java/com/capstone/xor/service/FileService.java');
gitSeries('git-Home.jsx', 'Front-end', 'src/pages/Home.jsx');
gitSeries('git-FolderPage.jsx', 'Front-end', 'src/pages/FolderPage.jsx');
gitSeries('git-main.js', 'Front-end', 'main.js');
gitSeries('git-README.md', 'Front-end', 'README.md');

// Office 문서에 넣을 그림 (docx-img, pptx-img 계열)
const imgDir = path.join(OUT, '_office', '_images');
fs.mkdirSync(imgDir, { recursive: true });
for (let i = 1; i <= 10; i++) {
  const { rgb } = makeImage(`office-image-${i}`, 640, 480);
  fs.writeFileSync(path.join(imgDir, `img${String(i).padStart(2, '0')}.png`), encodePng(640, 480, rgb));
}
for (const kind of ['docx', 'xlsx', 'pptx']) for (const ratio of RATIOS) {
  officePlan(`${kind}-r${String(ratio).padStart(2, '0')}`, kind, ratio, { pdf: kind === 'docx' });
}
officePlan('docx-img-r01', 'docx', 1, { images: 3 });
officePlan('pptx-img-r10', 'pptx', 10, { images: 10 });
officePlan('docx-fontfull-r01', 'docx', 1, { english: true, embedFonts: 'full' });
officePlan('docx-fontsubset-r01', 'docx', 1, { english: true, embedFonts: 'subset' });
console.log('완료:', OUT);
