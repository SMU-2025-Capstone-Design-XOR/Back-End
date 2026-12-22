<div align="center">
  <h1>XOR Backend</h1>
  <h3>
    여러 기기의 로컬 폴더를 서버와 동기화하고,<br>
    파일이 바뀔 때마다 <strong>변경분(diff)만 저장해 버전을 관리하는</strong><br>
    파일 동기화·버전 관리 서비스의 백엔드입니다.
  </h3>
  <h4>
    XOR은 사용자가 등록한 싱크 폴더의 파일을 S3에 올리고, 수정될 때마다 새 버전을 기록합니다.<br>
    일반 텍스트는 텍스트 패치로, Word·Excel·PowerPoint 같은 OOXML 문서는 내부 파트 단위로 비교해<br>
    바뀐 부분만 저장하며, 원하는 시점의 버전을 언제든 복원할 수 있습니다.
  </h4>
  <p>
    데스크톱 클라이언트(Electron): <a href="https://github.com/SMU-2025-Capstone-Design-XOR/Front-End">SMU-2025-Capstone-Design-XOR/Front-End</a>
  </p>
</div>

## 주요 기능

| 기능 | 설명 |
|---|---|
| 싱크 폴더 | 사용자별로 동기화할 폴더를 등록·조회·삭제합니다. 폴더는 이름으로 식별해 기기마다 로컬 경로가 달라도 같은 폴더로 다룹니다. |
| 파일 업로드 | 폴더 기준 상대 경로로 파일을 식별하고, 내용이 같으면 저장하지 않습니다(`UNCHANGED`). |
| 버전 관리 | 버전마다 `SNAPSHOT`(전체본) 또는 `DIFF`(변경분 번들)로 저장하고, 기기·메모·충돌 정보를 함께 기록합니다. |
| 버전 복원 | 가장 가까운 스냅샷에서 DIFF 번들을 차례로 적용해 원하는 버전을 다시 만듭니다. |
| 다기기 동기화 | 폴더 단위 일련번호(`changeSeq`) 커서로 다른 기기에서 생긴 변경만 가져갑니다. |
| 충돌 감지 | 업로드·삭제 시 `baseVersion`을 서버 현재 버전과 비교해, 다르면 `409 Conflict`와 서버 쪽 최신 상태를 돌려줍니다. |
| 툼스톤 삭제 | 삭제해도 행·버전 기록·S3 객체를 남겨, 영구 삭제하기 전까지 삭제된 파일의 옛 버전도 복원할 수 있습니다. |
| 영구 삭제 | 삭제한 지 30일이 지나면 S3 객체와 버전 기록을 자동으로 지웁니다. 사용자가 그 전에 직접 영구 삭제할 수도 있습니다. |

## 기술 스택

| 영역 | 기술 |
|---|---|
| Language | Java 17 |
| Framework | Spring Boot 3.4.4 |
| Security | Spring Security, JWT (jjwt 0.11.5) |
| Persistence | Spring Data JPA, Hibernate |
| Database | MySQL 8.4 (AWS RDS), H2 (테스트 전용) |
| Storage | AWS S3 (AWS SDK for Java 1.x) |
| Diff | google diff-match-patch, 자체 번들 코덱(`VersionCodec`) |
| Build/Local | Gradle, Docker Compose (로컬 MySQL) |
| Experiment | Node.js·PowerShell 측정 스크립트 (`experiments/`) |

## 시스템 아키텍쳐

```mermaid
flowchart LR
    subgraph Devices["사용자 기기"]
        C1["데스크톱 클라이언트 A"]
        C2["데스크톱 클라이언트 B"]
    end

    subgraph Server["XOR Backend (Spring Boot)"]
        F["JWT Filter"]
        CT["Controller"]
        SV["Service<br/>FileService · DiffService"]
        VC["VersionCodec<br/>diff 번들 생성·적용"]
    end

    DB[("MySQL<br/>AWS RDS")]
    S3[("AWS S3<br/>latest · versions")]

    C1 -- "REST + Bearer Token<br/>X-Device-Id" --> F
    C2 -- "REST + Bearer Token<br/>X-Device-Id" --> F
    F --> CT --> SV
    SV <--> VC
    SV -- "메타데이터 · 버전 기록" --> DB
    SV -- "파일 원본 · 번들" --> S3
```

### S3 저장 구조

```text
users/{userId}/sync-folders/{folderId}/{relativePath}/
├── latest/{fileName}          # 최신 전체본 (다운로드와 diff의 기준, 압축하지 않음)
└── versions/
    ├── v1.full                # SNAPSHOT 전체본 (OOXML·바이너리)
    ├── v2.diff.zip            # DIFF 번들 (manifest.json + 파트별 패치 p/0, p/1, …)
    ├── …
    └── v6.full                # 주기 K=5이면 v1, v6, v11, … 이 SNAPSHOT
```

일반 텍스트 파일의 SNAPSHOT은 gzip이 원본보다 작을 때 `v{N}.full.gz`로 저장합니다. `storedSize`는 압축된 크기이고, `hash`·`originalSize`는 원본 기준입니다.

## 주요 데이터 흐름

### 1 인증된 API 요청

```mermaid
sequenceDiagram
    autonumber
    actor Client
    participant Filter as JwtAuthenticationFilter
    participant Controller
    participant Service
    participant Repository
    participant DB as MySQL

    Client->>Filter: REST API + Bearer Token
    Filter->>Filter: JWT 서명, 만료 검증
    Filter->>Controller: Authentication 설정 후 요청 전달
    Controller->>Controller: 경로의 userId와 토큰 사용자 일치 확인
    Controller->>Service: 요청 파라미터 + userId
    Service->>Repository: 폴더 소유자 확인 후 조회·변경
    Repository->>DB: JPA SQL
    DB-->>Repository: 결과
    Repository-->>Service: Entity
    Service-->>Controller: DTO
    Controller-->>Client: JSON Response
```

토큰이 없거나 만료된 요청은 `401`이 아니라 `403`을 받습니다.

### 2 파일 업로드와 버전 저장

```mermaid
sequenceDiagram
    autonumber
    actor Client
    participant API as FileController
    participant Service as FileService
    participant Codec as VersionCodec
    participant S3 as AWS S3
    participant DB as MySQL

    Client->>API: 파일 + relativePath(디렉터리) + baseVersion + hash
    API->>Service: 업로드 요청
    Service->>Service: 임시 디렉터리에 저장, SHA-256 계산
    Service->>Service: 클라이언트 hash와 다르면 400 (전송 오류)
    Service->>DB: 싱크 폴더 행 잠금 (SELECT ... FOR UPDATE)
    Service->>DB: (폴더, 상대 경로)로 FileMeta 조회

    alt 새 파일
        Service->>S3: versions/v1.full(.gz) + latest 저장
    else 같은 해시
        Service-->>Client: UNCHANGED
    else baseVersion ≠ 서버 현재 버전
        Service-->>Client: 409 Conflict + 서버 쪽 최신 상태
    else 새 버전 저장
        Service->>S3: latest 다운로드 (이전 본)
        Service->>Codec: DIFF 번들 생성
        Codec-->>Service: bundle.zip
        Service->>Codec: 자기 검증 (이전 본 + 번들 = 새 본?)
        alt 검증 성공 & 스냅샷 규칙 미해당
            Service->>S3: versions/vN.diff.zip 저장
        else 검증 실패 / 스냅샷 규칙 해당
            Service->>S3: versions/vN.full(.gz) 저장
        end
        Service->>S3: latest 교체
    end
    Service->>DB: changeSeq 증가, FileMeta · FileVersion 저장
    Service-->>Client: CREATED / UPDATED + 새 버전 번호
```

**스냅샷 규칙** — 아래 중 하나라도 해당하면 DIFF 대신 전체본으로 저장해, 복원 비용과 저장 크기를 함께 묶어 둡니다.

| 규칙 | 조건 |
|---|---|
| 첫 버전 / 되살리기 | 새 파일의 v1, 또는 삭제된 파일에 다시 올라온 버전 |
| 주기 K | 마지막 스냅샷 이후 DIFF가 `K-1`개 쌓임 (`xor.snapshot.interval`, 기본 5, 0 이하면 끔) |
| 누적 크기 | 마지막 스냅샷 이후 DIFF 크기 합 + 이번 번들 ≥ 이번 버전을 스냅샷으로 저장할 때의 크기 (텍스트는 gzip 크기) |
| 안전 장치 | latest가 없거나 해시가 DB와 다름, diff 대상이 아님(바이너리·UTF-8이 아닌 텍스트·유형 변경), 번들 자기 검증 실패 |

### 3 버전 복원

```mermaid
sequenceDiagram
    autonumber
    actor Client
    participant API as FileVersionController
    participant Diff as DiffService
    participant Codec as VersionCodec
    participant DB as MySQL
    participant S3 as AWS S3

    Client->>API: GET .../files/{fileId}/{version}
    API->>Diff: restoreFileToVersion(fileId, version)
    Diff->>DB: 대상 버전 이하의 가장 가까운 SNAPSHOT 조회
    Diff->>S3: 스냅샷 다운로드 (.full.gz면 압축 해제)
    loop 스냅샷 다음 버전 ~ 대상 버전
        Diff->>S3: DIFF 번들 다운로드
        Diff->>Codec: applyBundle(이전 본, 번들)
    end
    Diff->>Diff: 복원 결과 해시 검증 (OOXML DIFF는 contentHash)
    Diff-->>API: 복원된 파일
    API-->>Client: 파일 스트림 (원래 파일명)
    API->>API: 응답 후 임시 디렉터리 정리
```

OOXML의 DIFF 버전은 zip을 다시 묶어 만들기 때문에, 바이트가 아니라 내부 파트 내용이 원본과 같습니다.

### 4 다기기 동기화

```mermaid
sequenceDiagram
    autonumber
    actor A as 기기 A
    participant API as XOR Backend
    participant DB as MySQL
    actor B as 기기 B

    A->>API: 파일 업로드 / 삭제
    API->>DB: 폴더 changeSeq + 1, FileMeta.changeSeq 갱신
    B->>API: GET .../changes?since={마지막 cursor}
    API->>DB: changeSeq > since 인 파일을 순서대로 조회
    DB-->>API: 변경된 파일의 현재 상태 (삭제는 deleted=true)
    API-->>B: { cursor, changes[] }
    B->>API: 필요한 파일 다운로드
    B->>B: 다음 요청에 cursor 사용
```

폴더 안의 변경은 폴더 행 잠금 아래에서 일련번호 순서대로 커밋되므로, 클라이언트는 `cursor` 이하의 변경을 빠짐없이 받습니다.

## API 요약

| Method | URI | 설명 |
|---|---|---|
| `POST` | `/auth/signup` | 회원가입 |
| `POST` | `/auth/login` | 로그인, JWT 발급 |
| `POST` | `/users/{userId}/sync-folders` | 싱크 폴더 등록 (이름 중복 시 409 + 기존 폴더) |
| `GET` | `/users/{userId}/sync-folders` | 싱크 폴더 목록 |
| `DELETE` | `/users/{userId}/sync-folders/{folderId}` | 싱크 폴더 삭제 (S3 접두사 통째로 삭제) |
| `POST` | `/users/{userId}/sync-folders/{folderId}/upload` | 파일 업로드 (multipart `file`, `relativePath`, `baseVersion`, `hash`, `conflictWith`) |
| `GET` | `/users/{userId}/sync-folders/{folderId}/changes?since=` | 변경 목록 (커서 기반) |
| `GET` | `/users/{userId}/sync-folders/{folderId}/files` | 폴더의 파일 목록 (삭제된 파일 제외) |
| `GET` | `/users/{userId}/sync-folders/{folderId}/files/meta?path=` | 파일 메타데이터 |
| `GET` | `/users/{userId}/sync-folders/{folderId}/files/download?path=` | 최신본 다운로드 |
| `DELETE` | `/users/{userId}/sync-folders/{folderId}/files/{fileId}?baseVersion=` | 파일 삭제 (툼스톤) |
| `DELETE` | `/users/{userId}/sync-folders/{folderId}/files/{fileId}/purge?baseVersion=` | 삭제된 파일의 영구 삭제 (삭제된 파일이 아니면 409) |
| `GET` | `/users/{userId}/files/search?keyword=` | 상대 경로(파일명 포함) 검색 |
| `GET` | `/users/{userId}/sync-folders/{folderId}/files/{fileId}/versions` | 버전 목록 |
| `PUT` | `/users/{userId}/sync-folders/{folderId}/files/{fileId}/versions/{version}/note` | 버전 메모 수정 (500자 이하, 빈 값이면 삭제) |
| `GET` | `/users/{userId}/sync-folders/{folderId}/files/{fileId}/{version}` | 특정 버전 복원·다운로드 (삭제된 파일 포함) |
| `GET` | `/s3/presigned-download?key=&expire=` | S3 presigned 다운로드 URL (본인 키만, 1~1440분) |

- 공통 헤더: `Authorization: Bearer {token}`, `X-Device-Id`(64자 이하), `X-Device-Name`(퍼센트 인코딩 허용)
- 업로드의 `relativePath`는 파일명을 뺀 **디렉터리 부분**이고(루트면 생략), 파일명은 multipart의 파일 이름에서 가져옵니다. `hash`는 전송 검증용이며 서버가 계산한 SHA-256과 다르면 400입니다. 업로드 한도는 200MB이며 넘으면 413입니다.
- 다운로드 응답에는 `X-File-Version`, `X-File-Hash`, `Content-Disposition`(원래 파일명)이 붙습니다. 메타 조회와 본문 사이에 새 버전이 올라올 수 있으므로, 클라이언트는 본문의 SHA-256을 `X-File-Hash`와 비교합니다.
- 오류 응답은 `{ status, error, message }` 형식이고, 409에는 서버 쪽 현재 상태(`current`)가 함께 옵니다.

## 패키지 구조

```text
com.capstone.xor
├── XorApplication.java
├── config
│   └── S3 클라이언트, Spring Security, Tomcat(인코딩된 '/' 허용) 설정
├── controller
│   └── 인증, 싱크 폴더, 파일, 파일 버전, S3 presigned URL API
├── dto
│   └── 요청·응답 DTO (업로드 결과, 변경 목록, 버전 정보 등)
├── entity
│   └── User, SyncFolder, FileMeta, FileVersion, VersionType
├── exception
│   └── 전역 예외 처리 (400 / 403 / 404 / 409 / 413 / 500)
├── repository
│   └── JPA 리포지토리, 폴더 행 잠금 쿼리
├── security
│   └── JWT 생성·검증, 인증 필터, 인증 프로바이더
├── service
│   ├── FileService       업로드, 변경 목록, 다운로드, 툼스톤 삭제, 영구 삭제
│   ├── TrashPurgeScheduler  보관 기한이 지난 삭제 파일의 자동 영구 삭제
│   ├── DiffService       스냅샷 + DIFF 체인으로 버전 복원
│   ├── VersionCodec      파일 유형 판정, 번들 생성·적용, 해시
│   ├── SyncFolderService 싱크 폴더 관리
│   ├── UserService       회원가입, 로그인
│   ├── CustomUserDetailsService  Spring Security 사용자 조회
│   └── S3Service         presigned URL 발급
└── util
    └── S3 입출력·임시 디렉터리, 기기 헤더 처리

name.fraser.neil.plaintext
└── diff_match_patch.java   google diff-match-patch (텍스트 패치)
```

### 패키지 설계 특징

| 구분 | 설명 |
|---|---|
| 계층 분리 | API, 비즈니스 로직, 영속성 책임을 `controller`, `service`, `repository`로 나눕니다. |
| 코덱 분리 | diff 번들의 형식(manifest, 파트별 연산)은 `VersionCodec`이 전담하고, `FileService`·`DiffService`는 저장 정책과 흐름만 다룹니다. `VersionCodec`은 S3·DB를 쓰지 않아 단독으로 테스트합니다. |
| 유형별 diff | 확장자가 아니라 파일 내용으로 `OOXML` / `TEXT` / `BINARY`를 판정합니다. OOXML은 zip 내부 파트마다 `PATCH`·`FULL`·`BYTES`·`DELETE` 중 가장 작은 연산을 고릅니다. |
| 검증 우선 | 번들을 저장하기 전에 직접 적용해 새 본과 같은지 확인하고, 실패하면 전체본으로 저장합니다. diff는 최적화일 뿐 정확성을 해치지 않습니다. |
| 동시성 제어 | 폴더 행 비관적 잠금으로 폴더 안 변경을 직렬화하고, `baseVersion`으로 기기 간 수정 충돌을 감지합니다. |
| 실패 복구 | S3 쓰기 → DB 커밋 순서로 처리하고, 중간에 실패해 latest가 DB와 어긋나면 다음 업로드에서 스냅샷으로 체인을 새로 시작합니다. |

## ERD

```mermaid
erDiagram
    users ||--o{ sync_folder : "owns"
    users ||--o{ files : "uploads"
    sync_folder ||--o{ files : "contains"
    files ||--o{ file_versions : "has"

    users {
        bigint id PK
        varchar username UK
        varchar email UK
        varchar password
        datetime created_at
    }
    sync_folder {
        bigint id PK
        bigint user_id FK
        varchar name "user 안에서 유일"
        varchar folder_path
        bigint change_seq
        datetime created_at
    }
    files {
        bigint id PK
        bigint user_id FK
        bigint sync_folder_id FK
        varchar relative_path "folder 안에서 유일"
        varchar original_name
        varchar s3_key "latest"
        varchar hash "SHA-256"
        bigint size
        int current_version
        boolean deleted
        datetime deleted_at
        datetime purge_due_at "자동 영구 삭제 예정"
        datetime purged_at "영구 삭제한 시각"
        bigint change_seq
        varchar last_device_id
        datetime last_modified
    }
    file_versions {
        bigint id PK
        bigint file_id FK "ON DELETE CASCADE"
        int version_number
        varchar type "SNAPSHOT | DIFF"
        varchar s3_key
        varchar hash
        varchar content_hash "OOXML"
        bigint original_size
        bigint stored_size
        bigint process_millis
        varchar device_id
        varchar device_name
        int conflict_with
        varchar note
        datetime created_at
    }
```

- `SyncFolder`는 사용자 안에서 이름으로 유일하며, 기기별 로컬 경로는 서버에서 판단에 쓰지 않습니다.
- `SyncFolder.changeSeq`는 폴더 안에서 업로드·삭제가 일어날 때마다 1씩 증가하는 일련번호로, 동기화 커서의 기준입니다.
- `FileMeta`는 `(sync_folder_id, relative_path)`로 유일하며, 최신본의 S3 키·해시·현재 버전을 가집니다. MySQL 기본 콜레이션이 대소문자를 구분하지 않으므로 `A.txt`와 `a.txt`는 같은 파일입니다.
- `FileMeta.deleted`·`deletedAt`은 툼스톤 표시로, 삭제 후에도 버전 기록이 남고 같은 경로로 다시 올리면 버전 번호를 이어 갑니다.
- `FileMeta.purgedAt`은 영구 삭제한 시각입니다. S3 객체와 `FileVersion` 행은 지우지만 `FileMeta` 행은 남겨, 오래 꺼져 있던 기기도 변경 목록에서 삭제를 받습니다.
- `FileVersion`은 버전 1개당 1행이며, `(file_id, version_number)`로 유일합니다.
- `FileVersion.storedSize`·`processMillis`는 실제 저장 크기와 처리 시간을 남겨 스냅샷 규칙 판단과 성능 실험에 사용합니다.
- `FileVersion.conflictWith`·`note`는 충돌을 거쳐 저장된 버전과 사용자가 남긴 버전 메모를 기록합니다.

## 실행 방법

### 요구 사항

- JDK 17 (Gradle 래퍼가 더 높은 JDK에서는 실행되지 않을 수 있습니다)
- Docker (로컬 MySQL)
- 개발용 S3 버킷과 접근 키

### 로컬 개발 (Docker MySQL)

```bash
# 1. 로컬 MySQL 8.4 실행 (127.0.0.1:3306)
docker compose up -d

# 2. 환경 변수 설정 (로컬 프로필은 운영 버킷을 쓰지 않도록 버킷 기본값이 없습니다)
export XOR_S3_BUCKET=<개발용 버킷>
export AWS_ACCESS_KEY_ID=<access key>
export AWS_SECRET_ACCESS_KEY=<secret key>

# 3. local 프로필로 실행 (:8080)
./gradlew bootRun --args='--spring.profiles.active=local'
```

Windows PowerShell에서는 `$env:XOR_S3_BUCKET="<개발용 버킷>"`처럼 설정하고 `.\gradlew.bat bootRun --args='--spring.profiles.active=local'`로 실행합니다.

### 환경 변수

| 이름 | 설명 | 기본값 |
|---|---|---|
| `DB_PASSWORD` | RDS 비밀번호 (기본 프로필) | - |
| `JWT_SECRET` | JWT 서명 키 | local 프로필만 개발용 기본값 |
| `AWS_ACCESS_KEY_ID` / `AWS_SECRET_ACCESS_KEY` | S3 접근 키 (모든 프로필에서 필수) | - |
| `XOR_S3_BUCKET` | S3 버킷 이름 | 기본 프로필만 `xor-server-s3-bucket` |
| `XOR_DDL_AUTO` | Hibernate DDL 모드. `create`로 한 번 띄우면 테이블을 모두 새로 만듭니다(S3 객체는 남음). | `update` |
| `XOR_TRASH_RETENTION_DAYS` | 삭제된 파일의 보관 기간(일). 지나면 자동으로 영구 삭제합니다. 0 이하면 자동으로 지우지 않습니다. | `30` |

### 테스트

```bash
# RDS·S3 없이 도는 테스트만
./gradlew test --tests "com.capstone.xor.service.*" --tests "com.capstone.xor.controller.*" --tests "com.capstone.xor.repository.*"
```

위 테스트는 H2 메모리 DB와 인메모리 S3 대역(`InMemoryStorageTestBase`)으로 실행됩니다. 필터 없이 `./gradlew test`를 돌리면 `XorApplicationTests`(`@SpringBootTest`)도 함께 실행되는데, 이 테스트는 기본 프로필의 DB와 AWS 환경 변수가 필요하고 스키마를 다시 만듭니다.

## 실험

`experiments/`와 실험용 테스트에는 졸업 논문용 저장 효율·복원 성능 측정 도구가 있습니다.

| 파일 | 설명 |
|---|---|
| `gen-dataset.mjs`, `gen-office.ps1` | 텍스트·Office 문서 수정 이력 데이터셋 생성 (Office는 Word·Excel·PowerPoint COM으로 저장) |
| `gen-scenarios.mjs`, `gen-office-scenarios.ps1` | 그림 넣기·빼기·바꾸기, 표·도형·차트, 시트 추가·삭제 시나리오 데이터셋 생성 |
| `run-storage.mjs` | 실행 중인 로컬 서버에 업로드해 저장 크기·업로드 시간·복원 정확도·복원 시간 측정 |
| `summarize.mjs` | 측정 CSV를 논문용 마크다운 표로 정리 |
| `bundle-summary.mjs` | 버전별 차분 번들 구성(파트별 연산) 집계 |
| `rsync-delta.mjs` | rsync 방식 블록 단위 delta와의 비교 (재구성으로 검증) |
| `SnapshotIntervalExperiment` (test) | 스냅샷 주기 K에 따른 저장 크기·복원 비용 절충 측정 (`XOR_EXP_DATASET`이 있을 때만 실행) |
| `BundleCompositionExperiment` (test) | 연속한 모든 버전 쌍의 번들과 파트별 연산 기록 (`XOR_EXP_BUNDLE_DATASETS`가 있을 때만 실행) |

데이터셋은 `<series>/v01.<ext> … vNN.<ext>`와 `meta.json`으로 이루어진 폴더라서, 실제 문서를 저장해 둔 사본도 같은 방식으로 측정할 수 있습니다.

## 커밋 컨벤션

`type(scope): 설명` 형식을 사용합니다.

| 커밋 타입 | 설명 | 예시 커밋 메시지 |
|:---:|---|---|
| `feat` | 새로운 기능 추가 | `feat(sync): 변경 목록 API 추가 (changes?since= 커서)` |
| `fix` | 버그 수정 | `fix(security): presigned URL 키 소유자 확인` |
| `refactor` | 기능 변경 없는 구조 개선 | `refactor(storage): S3 경로 구조 정리` |
| `test` | 테스트 코드 추가 및 개선 | `test(upload): 스냅샷 규칙 테스트 추가` |
| `docs` | 문서 수정 | `docs: README 시스템 구조 추가` |
| `chore` | 빌드, 설정, 실험 스크립트 변경 | `chore(config): 비밀값 환경변수화` |
