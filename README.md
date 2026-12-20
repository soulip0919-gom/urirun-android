# 저스트 런 — Android 앱 (플레이스토어 준비 프로젝트)

`저스트 런` 웹 미니앱(`app/src/main/assets/www/index.html`)을 **WebView 앱**으로 감싸고, 실제 폰에서 테스트하고 플레이스토어 출시까지 이어 갈 수 있도록 네이티브 기능을 붙인 Android Studio 프로젝트입니다.

- 패키지: `com.urirun.app`
- 앱 이름: `저스트 런`
- `compileSdk = 35`, `targetSdk = 35`, `minSdk = 26` (Android 8.0 Oreo 이상)
- Gradle 8.9 · Android Gradle Plugin 8.7.3 · Kotlin 2.0.21 · JDK 17
- Health Connect: `androidx.health.connect:connect-client:1.1.0-beta01` (compileSdk 35 · AGP 8.7.3과 호환되는 최신 1.1.0 계열. 1.1.0 정식은 compileSdk 36·AGP 8.9.1 이상 필요)

> ⚠️ **솔직하게 미리 알려 드립니다**: 이 프로젝트를 만든 작업 환경에는 Java·Gradle·Android SDK가 없어서 **실제 컴파일과 실기기 실행은 아직 확인하지 못했습니다.** 코드·매니페스트·리소스는 정적으로 점검했고, 아래 1번의 **GitHub Actions**(또는 Android Studio)에서 빌드해 `.apk`를 받으면 바로 폰에 설치해 볼 수 있습니다. 첫 빌드에서 문제가 나오면 오류 메시지를 알려 주세요.

---

## 1. 폰에서 바로 테스트하는 2가지 방법

### 방법 A — GitHub Actions로 APK 받기 (PC에 Android Studio 없이) ⭐ 추천

이 프로젝트에는 `.github/workflows/build-apk.yml` 워크플로가 들어 있어서, GitHub에 올리면 **자동으로 `app-debug.apk`를 빌드해 Artifacts로 내려받을 수 있습니다.**

1. [github.com](https://github.com)에 로그인하고 **Private 저장소** 하나를 새로 만듭니다. (예: `urirun-android`)
2. `downloads/urirun-android-project.zip`의 압축을 풉니다.
3. GitHub 저장소 화면에서 **Add file → Upload files**를 열고, 압축을 푼 `urirun-android` 폴더 **안의 내용물 전체**(`app`, `gradle`, `.github`, `build.gradle.kts`, `settings.gradle.kts`, `gradlew`, `gradlew.bat`, `gradle.properties` 등)를 끌어다 놓고 Commit 합니다.
   - 웹 업로드에서 숨김 폴더 `.github`가 빠질 수 있으니, 업로드 후 저장소에 `.github/workflows/build-apk.yml`이 있는지 꼭 확인하세요. 빠졌다면 **Add file → Create new file**로 이름을 `.github/workflows/build-apk.yml`로 입력하고 파일 내용을 붙여 넣습니다.
   - git을 쓸 수 있으면 `git init && git add . && git commit -m "init" && git push`가 가장 확실합니다.
4. 저장소 상단 **Actions** 탭 → 왼쪽 **Build Debug APK** → **Run workflow → Run workflow** (push하면 자동 실행되기도 합니다).
5. 2~4분 기다린 뒤 실행 결과에 들어가면 화면 아래 **Artifacts → `urirun-debug-apk`** 를 내려받습니다. zip 안에 `app-debug.apk`가 있습니다.
6. `app-debug.apk`를 폰으로 옮겨(USB, 드라이브, 메신저 파일 전송 등) 파일 앱에서 열고, **"출처를 알 수 없는 앱 설치"** 를 허용한 뒤 설치합니다.
7. 이후 코드를 고쳤을 때도 같은 방법으로 새 APK를 받아 덮어 설치하면 됩니다(디버그 서명이 같아 업데이트로 설치됩니다).

> 빌드가 실패하면 Actions 실행 로그의 오류 부분을 그대로 알려 주세요. 프로젝트를 고쳐 드릴 수 있습니다.

### 방법 B — Android Studio (PC가 있을 때)

1. **Android Studio** (Ladybug 2024.2 이상 권장)를 설치합니다. 첫 실행에서 SDK Manager로 **Android SDK Platform 35**와 **Build-Tools 35.0.0**을 설치합니다.
2. Android Studio → **File → Open** → 압축을 푼 `urirun-android` 폴더를 선택 → Gradle Sync가 끝날 때까지 기다립니다(처음엔 의존성 다운로드로 5~10분 걸릴 수 있습니다).
3. 폰 설정 → 휴대전화 정보 → 소프트웨어 정보 → **빌드 번호**를 7번 탭해 개발자 옵션을 켜고, **USB 디버깅**을 켭니다. USB로 PC와 연결하고 폰에 뜨는 "USB 디버깅 허용"을 누릅니다.
4. Android Studio 상단 기기 목록에서 연결된 폰을 고르고 **▶ Run** (`Shift+F10`)을 누르면 폰에 바로 설치·실행됩니다.
   - 터미널을 쓸 수 있다면 `./gradlew installDebug` (Windows는 `gradlew.bat installDebug`)도 됩니다.
5. APK 파일만 필요하면 **Build → Build Bundle(s)/APK(s) → Build APK(s)** → `app/build/outputs/apk/debug/app-debug.apk`.
6. 실제 폰 없이 화면만 볼 때는 Android Studio의 **Device Manager → Create Virtual Device**로 에뮬레이터를 만들어 실행할 수 있습니다. (에뮬레이터에는 GPS 이동 시뮬레이션 기능이 있고, Health Connect는 플레이 스토어에서 설치해야 할 수 있습니다.)

### 앱 첫 실행 시 권한

| 기능 | 권한 | 언제 요청하나요 |
|---|---|---|
| GPS 러닝 | 위치(정확한 위치 + 대략적인 위치) | **GPS 러닝 시작**을 처음 누를 때 |
| 측정 알림 | 알림(Android 13+) | GPS 러닝 시작 시 위치와 함께 |
| 인증샷 카메라 | 카메라 | 인증샷 탭에서 "카메라로 찍기"를 누를 때 |
| 삼성헬스 | Health Connect 권한(운동·거리·총 칼로리 읽기/쓰기) | **설정** 탭의 "삼성헬스(Health Connect) 연결 상태 확인 / 권한 허용"을 누를 때 |

- 위치 권한은 **"앱 사용 중 허용"** 을 고르면 됩니다. GPS 러닝을 시작한 동안에는 화면을 꺼도 **포그라운드 서비스**가 측정을 이어 가며, 알림 창에 "GPS 러닝 측정 중" 알림이 표시됩니다.
- `ACCESS_BACKGROUND_LOCATION`은 매니페스트에 안내용으로 선언되어 있지만 앱이 런타임에 요청하지는 않습니다. (아래 "위치 권한 참고" 참고)

---

## 2. 삼성헬스 ↔ Health Connect 연결 방법

삼성헬스는 **Health Connect**를 통해 다른 앱과 운동 기록을 주고받습니다. Android 14 이상은 Health Connect가 OS에 내장되어 있고, Android 13 이하(삼성 폰 포함)는 **Play 스토어의 "Health Connect" 앱**이 설치되어 있어야 합니다.

### 준비

1. **삼성헬스 앱**을 최신 버전으로 업데이트합니다.
2. Android 13 이하라면 Play 스토어에서 **Health Connect** 앱을 설치(또는 업데이트)합니다.

### 삼성헬스 → Health Connect 데이터 권한 켜기

1. **삼성헬스 앱 → 오른쪽 위 ≡ (설정) → Health Connect** (표시 이름이 "Health Connect에서 데이터 액세스"일 수 있음)
2. **저스트 런**를 찾아 **허용/켜기**하고, 삼성헬스가 내보내는 항목에서 **운동(운동 세션)·거리·칼로리**가 허용되어 있는지 확인합니다.
   - 경로를 찾기 어려우면: 삼성헬스 설정 검색창에 `Health Connect` 검색, 또는 휴대전화 **설정 → 보안 및 개인정보 보호 → 개인정보 보호 대시보드 → Health Connect → 앱 권한** (제조사·버전에 따라 "설정 → 앱 → Health Connect"일 수 있음).

### 앱에서 연결·권한 허용

1. 앱 실행 → **설정** 탭(맨 마지막 고정 탭) → **"삼성헬스(Health Connect) 연결 상태 확인 / 권한 허용"** 버튼
2. Health Connect 권한 화면이 뜨면 **운동(세션)·거리·총 칼로리**의 읽기/쓰기 권한을 모두 허용합니다.
3. 상태가 **"연결됨 · 권한 허용 완료 (6/6)"** 로 바뀌면 준비 완료입니다.

### 앱 → 삼성헬스로 기록 보내기

1. **설정** 탭 → **"GPS 러닝 저장 시 삼성헬스(Health Connect)로 기록 보내기"** 토글이 켜져 있는지 확인합니다(기본 켜짐). **러닝 시작** 탭의 **설정 · 자동 전송** 배지에서도 ON/OFF를 확인할 수 있어요.
2. **러닝 시작** 탭 → **START** → 실제로 달리기 → **기록 종료**.
3. 저장되면 자동으로 Health Connect에 `운동 세션(달리기) + 거리 + 총 소모 칼로리` 레코드가 기록됩니다. **러닝 시작** 탭 아래에 **"삼성헬스(Health Connect)로 기록을 보냈어요"** 안내가 뜨고, 목록에 **삼성헬스 전송됨** 배지가 붙습니다.
4. 삼성헬스 앱 → **운동** 탭에서 기록을 확인합니다. (동기화에 수십 초~수 분이 걸릴 수 있습니다.)

### 삼성헬스 → 앱으로 최근 러닝 불러오기

1. **설정** 탭 → **"삼성헬스(Health Connect) 최근 러닝 불러오기"** 버튼
2. 최근 30일 안에 Health Connect에 저장된 **달리기/트레드밀** 세션 중 거리 정보가 있는 것을 앱의 러닝기록으로 추가합니다. 이미 불러온 기록은 자동으로 건너뜁니다. (출처 배지: 삼성헬스)

### 이런 경우에는

| 증상 | 확인할 것 |
|---|---|
| "Health Connect 앱 설치/업데이트 필요" | Android 13 이하에서 Play 스토어의 **Health Connect** 앱 설치/업데이트. 앱의 **"Health Connect 설정 열기"** 버튼이 스토어로 이동합니다. |
| 권한 화면이 뜨지 않음 | 휴대전화 설정 → 앱 → **Health Connect** → 권한에서 저스트 런을 확인하거나, 앱을 껐다가 다시 열어 "연결 상태 확인"을 누릅니다. |
| 삼성헬스에 기록이 안 보임 | 삼성헬스 → 설정 → Health Connect → **데이터 권한**에서 저스트 런이 켜져 있는지 확인하고, 몇 분 뒤 삼성헬스 운동 탭을 새로고침합니다. |
| 불러오기에 삼성헬스 기록이 없음 | 삼성헬스가 Health Connect로 공유하도록 설정되어 있는지, **최근 30일** 안의 달리기 세션인지 확인합니다. (Health Connect는 기본적으로 최근 30일 데이터만 읽을 수 있습니다.) |
| 칼로리가 삼성헬스와 다름 | 앱이 보내는 칼로리는 **체중 70kg 기준 추정치(1km당 약 70kcal)** 입니다. 실제 체중·심박 기반 삼성헬스 값과 다를 수 있습니다. |

---

## 3. 프로젝트 구조

```
urirun-android/
├── .github/workflows/build-apk.yml      # GitHub Actions: JDK 17 + Gradle 8.9로 assembleDebug → APK Artifact
├── README.md
├── PLAY_STORE_CHECKLIST.md              # 플레이스토어 출시 체크리스트
├── PRIVACY_POLICY_TEMPLATE.md           # 개인정보처리방침 템플릿(호스팅해서 URL 등록)
├── build.gradle.kts                     # AGP 8.7.3 · Kotlin 2.0.21
├── settings.gradle.kts
├── gradle.properties
├── gradlew / gradlew.bat / gradle/wrapper/  # Gradle 8.9 Wrapper (jar 포함)
└── app/
    ├── build.gradle.kts                 # compileSdk/targetSdk 35, minSdk 26, 의존성
    ├── proguard-rules.pro
    └── src/main/
        ├── AndroidManifest.xml          # 권한, 런처, Health Connect 사유 화면, 서비스, FileProvider
        ├── java/com/urirun/app/
        │   ├── MainActivity.kt          # WebView + JS 브리지(AndroidHealth) + 권한/파일 선택/뒤로가기
        │   ├── HealthConnectManager.kt  # Health Connect 가용성·권한·쓰기·읽기
        │   ├── RunningForegroundService.kt  # 화면 꺼짐에도 GPS 측정 유지(포그라운드 서비스 + 알림)
        │   └── PermissionsRationaleActivity.kt  # Health Connect 권한 사유(개인정보 안내) 화면
        ├── assets/www/index.html        # 저스트 런 (Health Connect UI 포함, 독립 웹앱용으로 정리)
        └── res/
            ├── drawable/ic_launcher_foreground.xml  # 적응형 아이콘 전경(다크 #0E1116 + 라임 #D8FF3E 러너)
            ├── drawable/ic_notification_run.xml     # 알림 아이콘
            ├── layout/activity_main.xml
            ├── layout/activity_permissions_rationale.xml
            ├── mipmap-anydpi-v26/ic_launcher.xml · ic_launcher_round.xml
            ├── values/colors.xml · strings.xml · themes.xml
            └── xml/file_paths.xml       # 카메라 촬영 임시 파일(FileProvider)
```

### JS ↔ 네이티브 브리지 (`window.AndroidHealth`)

| 메서드 | 동작 |
|---|---|
| `getStatus()` | 동기 상태 JSON: `{available, statusCode, statusText, checked, grantedCount, totalCount, hasPermissions, granted[]}` |
| `refreshStatus()` | 권한 상태를 다시 읽어 `window.__urirunNative.onHealthStatus(status)` 호출 |
| `requestHealthPermissions()` | Health Connect 권한 화면 실행 → 결과를 `onHealthStatus`/`onHealthPermissions`로 전달 |
| `writeRun(payloadJson)` | `ExerciseSessionRecord(RUNNING)` + `DistanceRecord` + `TotalCaloriesBurnedRecord` 저장 → `onHealthWriteResult(result)` |
| `readRecentRuns(days)` | 최근 N일(최대 30) 달리기 세션 읽기 → `onHealthRecentRuns(result)` |
| `openHealthConnectSettings()` | Health Connect 설정 화면(또는 미설치 시 Play 스토어) 열기 |
| `startTracking()` / `stopTracking()` / `isTracking()` | 포그라운드 GPS 서비스 시작/중지/상태 |
| `saveImage(fileName, dataUrl)` | 인증샷 데이터 URL을 갤러리(`Pictures/저스트 런`)에 저장 → `onImageSaved(result)` |
| `toast(message)` | 네이티브 토스트 표시 |

네이티브 → 웹 콜백 (`window.__urirunNative.*`): `onHealthStatus`, `onHealthPermissions`, `onHealthWriteResult`, `onHealthRecentRuns`, `onTrackingState`, `onLocation`, `onImageSaved`.

웹 → 네이티브 뒤로가기: `window.__urirunHandleBack()` — 다른 탭에 있으면 **코스** 탭으로 돌아가고 `true`, 코스 탭이면 `false`(앱 최소화/종료는 MainActivity가 처리).

### Health Connect 레코드 구성

- **쓰기**: GPS 러닝 종료 시
  - `ExerciseSessionRecord` — `EXERCISE_TYPE_RUNNING`, 제목 `저스트 런 · N.NNkm 러닝`, 메모(러닝화·평균 페이스 등)
  - `DistanceRecord` — 이동 거리(m)
  - `TotalCaloriesBurnedRecord` — 체중 70kg 기준 추정 칼로리(kcal)
  - `clientRecordId` = `urirun_<로컬 기록 id>` (다시 보내도 중복 대신 덮어쓰기)
- **읽기**: 최근 30일 `EXERCISE_TYPE_RUNNING` / `EXERCISE_TYPE_RUNNING_TREADMILL` 세션 + 세션 시간 범위의 거리/칼로리 합계

---

## 4. 위치 권한 참고 (`ACCESS_BACKGROUND_LOCATION`)

- 이 앱은 **사용자가 'GPS 러닝 시작'을 누른 동안에만** 위치를 사용하고, 화면이 꺼져도 `RunningForegroundService`(`foregroundServiceType="location"`) + 알림으로 측정을 이어 갑니다. 이 방식은 `ACCESS_BACKGROUND_LOCATION` 없이도 동작합니다.
- 요청하신 구성에 맞춰 매니페스트에 `ACCESS_BACKGROUND_LOCATION`을 주석 안내와 함께 남겨 두었습니다. 이 권한을 **선언만 해도** Google Play Console에서 "백그라운드 위치" 선언(사용 사유 심사)을 요구할 수 있습니다. 앱을 완전히 벗어난 뒤에도 측정하는 기능이 꼭 필요하지 않다면 `AndroidManifest.xml`에서 해당 `<uses-permission>` 한 줄을 지우는 것을 권장합니다. (앱은 런타임에 이 권한을 요청하지 않습니다.)

---

## 5. 웹 화면(`index.html`) 수정 방법

- `app/src/main/assets/www/index.html`은 `mini-apps/running-course/index.html`을 기반으로 다음을 정리한 파일입니다.
  - Pickle 미니앱 전용 `_platform/pictures/*.png` 제거 → 인라인 SVG 아이콘으로 교체
  - `prompt:` 링크 제거
  - Pickle 런타임이 주입하던 SVG 아이콘 심볼을 파일 안에 직접 포함(오프라인에서도 아이콘 표시)
  - **삼성헬스(Health Connect) UI**와 **탭 순서 설정**을 맨 마지막 **설정** 고정 탭으로 통합(웹 미리보기에서는 안내 메시지, Android 앱에서는 `window.AndroidHealth` 호출)
  - GPS 측정을 Android 앱에서는 `RunningForegroundService`(네이티브), 브라우저 미리보기에서는 `navigator.geolocation`으로 분기
- 브라우저에서 `app/src/main/assets/www/index.html`을 그대로 열어 UI를 미리 볼 수 있습니다(Health Connect 버튼은 "웹 미리보기 모드" 안내가 표시됩니다).
- 미니앱 원본을 수정한 뒤에는 `app/src/main/assets/www/index.html`에도 반영해야 합니다. 이때 `_platform`·`prompt:`·아이콘 심볼·`window.__urirunNative` 콜백을 유지해 주세요.

---

## 6. 검증 현황 (정직한 기록)

| 항목 | 결과 |
|---|---|
| `assets/www/index.html` JS 문법 검사 (esprima) | ✅ 통과 |
| QuickJS DOM 시뮬레이션 (브라우저 미리보기 + Android 브리지 목) | ✅ 72건 통과 — Health Connect 상태/권한/읽기/쓰기 UI, GPS 네이티브 분기, 알림 종료 시 저장, 인증샷 저장 브리지, 뒤로가기 |
| 매니페스트 권한·컴포넌트/패키지명 일관성 | ✅ 정적 점검 통과 |
| Kotlin/Gradle 실제 컴파일 | ⚠️ **미검증** (작업 환경에 JDK/Android SDK 없음) — GitHub Actions 또는 Android Studio 첫 빌드에서 확인 필요 |
| 실기기 GPS(화면 꺼짐)·삼성헬스 동기화 | ⚠️ **미검증** — 폰에서 직접 달려 보며 확인 필요 |
| Health Connect API 시그니처 | `connect-client:1.1.0-beta01` AAR의 클래스·메서드 시그니처와 공식 문서(1.1.0)를 대조해 확인 |

---

## 7. 플레이스토어 출시

출시 전 해야 할 일은 **`PLAY_STORE_CHECKLIST.md`**에 순서대로 정리해 두었습니다. 개인정보처리방침은 **`PRIVACY_POLICY_TEMPLATE.md`**를 복사해 내용을 채우고 GitHub Pages 등에 올려 URL을 등록하세요.
