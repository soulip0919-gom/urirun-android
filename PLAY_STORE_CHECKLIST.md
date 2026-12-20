# 플레이스토어 출시 체크리스트 — 우리동네 러닝코스

> 기준: 2026년 12월 · 개인 개발자 계정 · Android 앱(`com.urirun.app`)
> Play Console 정책과 요구 사항은 바뀔 수 있으므로, 실제 제출 화면의 안내를 함께 확인하세요.

---

## 0. 출시 전에 코드·리소스에서 바꿀 것

- [ ] `app/src/main/res/values/strings.xml`
  - [ ] `privacy_policy_url` — 본인이 호스팅한 **개인정보처리방침 URL**(`https://...`)로 변경 (현재 `https://YOUR-DOMAIN.example/urirun/privacy` 자리표시자)
  - [ ] `rationale_contact_body` — 문의 이메일(`YOUR_EMAIL@example.com`)을 본인 이메일로 변경
- [ ] `app/src/main/res/values/strings.xml`의 `rationale_*` 문구가 실제 개인정보처리방침과 같은 내용인지 확인
- [ ] `app/build.gradle.kts`
  - [ ] `versionCode` / `versionName` 올리기 (출시할 때마다 `versionCode`는 반드시 증가)
  - [ ] Play Console이 요구하는 **target API 레벨** 확인 — 2026년 시점에 API 36 이상을 요구한다면 `compileSdk`/`targetSdk`를 그에 맞게 올리고 다시 빌드 (현재 35)
- [ ] `AndroidManifest.xml`의 `ACCESS_BACKGROUND_LOCATION` — **쓰지 않는다면 삭제 권장** (아래 5번 참고)
- [ ] 앱 아이콘(`res/drawable/ic_launcher_foreground.xml`, 다크 `#0E1116` + 라임 `#D8FF3E`)이 마음에 드는지 기기에서 확인 — 바꾸려면 벡터 path 수정 또는 이미지로 교체
- [ ] 앱 이름·설명·스크린샷 준비 (아래 7번)
- [ ] 실제 폰에서 GPS·화면 꺼짐 측정·삼성헬스 저장/읽기를 **먼저 테스트**

---

## 1. 개인정보처리방침 URL 준비 (필수)

Google Play는 모든 앱에 **공개 접근 가능한 개인정보처리방침 URL**을 요구합니다. Health Connect(건강 데이터)를 쓰므로 내용이 실제 동작과 일치해야 합니다.

1. `PRIVACY_POLICY_TEMPLATE.md`를 복사해 `[ ]` 부분을 모두 채웁니다(앱 이름, 개발자명, 이메일, 시행일, URL).
2. 무료 호스팅 방법 중 하나:
   - **GitHub Pages**: 공개 저장소에 `privacy.md` 또는 `index.html`을 올리고 Settings → Pages 활성화 → `https://<아이디>.github.io/<저장소>/privacy.html`
   - **Notion 공개 페이지** / **Google Sites** / **Google Docs(웹에 게시)** 도 가능하지만, 로그인 없이 누구나 열리는지 시크릿 창에서 확인하세요.
3. 확인:
   - [ ] 시크릿(비로그인) 브라우저에서 URL이 열림
   - [ ] 앱 이름·패키지명·개발자 연락처가 실제와 일치
   - [ ] Health Connect로 **읽고 쓰는 데이터 종류(운동 세션·거리·총 칼로리)** 와 **사용 목적**, **외부 전송 없음**, **권한 철회 방법**이 적혀 있음
4. `strings.xml`의 `privacy_policy_url`에도 같은 URL을 넣고 다시 빌드합니다.

---

## 2. Play Console 앱 만들기

1. [play.google.com/console](https://play.google.com/console) → **앱 만들기**
   - 앱 이름: `우리동네 러닝코스`
   - 기본 언어: 한국어
   - 앱 여부: 앱 / 무료
   - 선언: "개발자 프로그램 정책에 동의" 등 체크
2. **앱 설정 → 앱 무결성** 등 초기 안내를 따라 진행
3. **앱 콘텐츠**의 필수 섹션을 모두 채워야 출시할 수 있습니다:
   - [ ] 개인정보처리방침 URL 등록
   - [ ] 데이터 보안(Data safety) 양식 (4번)
   - [ ] 건강 앱 선언 / Health Connect 권한 (3번)
   - [ ] 광고 없음(광고를 넣지 않는다면 "아니요")
   - [ ] 콘텐츠 등급 설문 (운동·피트니스 앱 → 전체 연령)
   - [ ] 타깃층(만 13세 이상 권장 — 건강/위치 데이터를 다루므로 아동 대상 아님으로 설정)
   - [ ] 정부 승인 앱 아님
   - [ ] 뉴스 앱 아님
   - [ ] 금융 기능 아님(앱 내 결제·광고 없음)
   - [ ] 앱 액세스 권한 없음(로그인 없는 앱)

---

## 3. Health Connect 권한 선언 (Play Console)

Health Connect를 사용하는 앱은 Play Console에서 **건강 앱 선언 + 사용 권한별 사유**를 제출해야 합니다.

1. **앱 콘텐츠 → 건강(Health) → Health Connect** 섹션에서 "Health Connect를 사용합니다" 선택
2. 요청한 권한과 사유를 입력합니다(매니페스트와 정확히 일치해야 함):

| 매니페스트 권한 | 사용 사유 예시(한국어) |
|---|---|
| `READ_EXERCISE` / `WRITE_EXERCISE` | 사용자가 앱에서 측정한 러닝 운동 세션을 저장하고, 삼성헬스 등 Health Connect에 저장된 달리기 기록을 앱의 러닝기록 통계에 불러오기 위해 사용합니다. |
| `READ_DISTANCE` / `WRITE_DISTANCE` | 러닝 거리(미터)를 운동 세션과 함께 저장·조회하기 위해 사용합니다. |
| `READ_TOTAL_CALORIES_BURNED` / `WRITE_TOTAL_CALORIES_BURNED` | 러닝 중 소모한 총 칼로리를 운동 세션과 함께 저장·조회하기 위해 사용합니다. |

3. 안내에 따라 **화면 녹화/시연** 또는 스크린샷을 요구받을 수 있습니다. 앱에서 "권한 허용 → GPS 러닝 저장 → 삼성헬스에서 확인 → 최근 러닝 불러오기" 흐름을 녹화해 두면 수월합니다.
4. 매니페스트에 있는 모든 Health Connect 권한이 Play Console 선언과 일치하는지 확인하세요. (개발용/출시용 모두)

---

## 4. 데이터 보안(Data safety) 양식

현재 앱은 **모든 데이터를 기기 안에만 저장**하고 외부 서버로 전송하지 않습니다. (인터넷 권한은 있으나 앱이 서버로 데이터를 보내는 코드가 없고, 마라톤 링크는 기본 브라우저로만 엽니다.)

- [ ] **데이터 수집 및 공유**: "앱이 사용자 데이터를 수집하거나 공유하나요?" → **아니요** (서버 전송·분석 SDK 없음)
  - ⚠️ 광고·분석(GA/Firebase 등) SDK를 나중에 추가하면 양식을 반드시 업데이트해야 합니다.
- 앱이 기기 내에서 접근/처리하는 데이터 유형(참고용, 수집 아님):
  - 위치: GPS 러닝 측정 중에만 사용
  - 건강 및 피트니스: Health Connect를 통한 운동·거리·칼로리
  - 사진/동영상: 인증샷 합성·저장
- [ ] 보안 관련: "전송 중 데이터 암호화" — 외부 전송이 없으므로 해당 없음
- [ ] "사용자가 데이터 삭제를 요청할 수 있나요?" — 앱에서 기록 삭제·앱 삭제로 가능(양식의 안내에 맞게 선택)

> Play Console 화면의 정확한 문구는 버전마다 다를 수 있으니, "수집"의 정의(기기 밖으로 전송)를 화면 안내에서 확인하고 답하세요.

---

## 5. 위치 권한 관련

- 앱은 **"앱 사용 중" 위치 권한 + 포그라운드 서비스(`foregroundServiceType="location"`)** 로만 동작하도록 만들어져 있습니다. 사용자가 측정을 시작한 동안 화면이 꺼져도 알림과 함께 측정이 유지됩니다.
- 매니페스트에 `ACCESS_BACKGROUND_LOCATION`이 **선언만** 되어 있습니다(런타임 요청은 하지 않음).
  - 이 권한을 선언하면 Play Console에서 **"백그라운드 위치" 선언 양식**과 심사가 필요하며, 핵심 기능으로 인정되지 않으면 거절될 수 있습니다.
  - **권장**: `app/src/main/AndroidManifest.xml`에서 아래 한 줄을 삭제하고 출시하세요. (현재 기능에는 영향 없음)
    ```xml
    <uses-permission android:name="android.permission.ACCESS_BACKGROUND_LOCATION" />
    ```
- [ ] 최종 매니페스트에 `ACCESS_BACKGROUND_LOCATION`이 남아 있는지 확인하고, 남겼다면 Play Console 선언도 작성

---

## 6. 서명 키 생성 & AAB 빌드

Play 스토어는 **AAB(Android App Bundle)** 를 요구합니다. 출시용 키는 한 번 만들면 분실 시 업데이트가 불가능하니 안전하게 백업하세요.

### 6-1. 키 저장소(keystore) 만들기 (PC 터미널)

JDK가 설치되어 있어야 합니다(Android Studio에 포함된 JDK 사용 가능).

```bash
keytool -genkeypair -v -keystore urirun-release.jks -alias urirun -keyalg RSA -keysize 2048 -validity 10000
```

- 비밀번호와 키 정보(이름/조직 등)를 묻습니다. 비밀번호는 따로 안전하게 보관하세요.
- 생성된 `urirun-release.jks`는 **절대 GitHub/공개 저장소에 올리지 마세요.** (`*.jks`, `*.keystore`, `keystore.properties`는 `.gitignore`에 이미 포함되어 있습니다.)

### 6-2. Gradle에 서명 설정 연결

프로젝트 루트에 `keystore.properties` 파일을 만들고:

```properties
storeFile=/절대/경로/urirun-release.jks
storePassword=본인_비밀번호
keyAlias=urirun
keyPassword=본인_비밀번호
```

`app/build.gradle.kts`에 아래를 추가합니다(파일이 있을 때만 적용되도록):

```kotlin
import java.util.Properties

val keystoreProperties = Properties()
val keystorePropertiesFile = rootProject.file("keystore.properties")
if (keystorePropertiesFile.exists()) {
    keystoreProperties.load(keystorePropertiesFile.inputStream())
}

android {
    // ... 기존 설정 ...

    signingConfigs {
        if (keystorePropertiesFile.exists()) {
            create("release") {
                storeFile = file(keystoreProperties["storeFile"] as String)
                storePassword = keystoreProperties["storePassword"] as String
                keyAlias = keystoreProperties["keyAlias"] as String
                keyPassword = keystoreProperties["keyPassword"] as String
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (keystorePropertiesFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
}
```

### 6-3. AAB 빌드

```bash
./gradlew bundleRelease
# 결과물: app/build/outputs/bundle/release/app-release.aab
```

- Android Studio에서는 **Build → Generate Signed App Bundle / APK → Android App Bundle** 로도 만들 수 있습니다.
- GitHub Actions에서 AAB를 만들고 싶다면 keystore를 GitHub Secret(base64)으로 넣고 워크플로에 `./gradlew bundleRelease` 단계를 추가하면 됩니다. (키가 노출되지 않도록 반드시 Secrets 사용)

### 6-4. Play App Signing

- Play Console에 처음 AAB를 올리면 **Play 앱 서명**을 켤 수 있습니다. 업로드 키(위 keystore)로 서명한 AAB를 올리면 Google이 앱 서명 키를 관리해 줍니다. 업로드 키와 비밀번호는 안전하게 보관하세요.

---

## 7. 스토어 등록정보 준비

- [ ] **앱 이름**: 우리동네 러닝코스 (30자 이내)
- [ ] **간단한 설명** (80자 이내) 예: `동네 러닝 코스 추천부터 GPS 러닝 기록·삼성헬스 연동·오운완 인증샷까지 한 앱에!`
- [ ] **자세한 설명** (4000자 이내) — 코스 탐색(시·도/시·군·구/동), 마라톤 대회 일정, 대회 준비, GPS 러닝, 러닝기록·엠블럼, 러닝화 마일리지, 인증샷, 삼성헬스(Health Connect) 연동을 사실 위주로 설명
  - ⚠️ 코스 거리·고도·대회 일정은 **참고용 정보**이며 현장 안내와 다를 수 있다는 문구를 넣으세요.
  - ⚠️ "최고", "1등", "완벽" 같은 단정 표현이나 타 앱 비방은 피하세요.
- [ ] **앱 아이콘** 512×512 PNG (스토어용, 코드의 적응형 아이콘과 같은 느낌으로)
- [ ] **그래픽 이미지** 1024×500 PNG(선택이지만 권장)
- [ ] **휴대전화 스크린샷** 최소 2장, 최대 8장 (권장: 코스 탭 / GPS 탭 / 기록·Health Connect / 인증샷)
  - 실제 앱 화면으로 찍은 스크린샷 사용
- [ ] **카테고리**: 건강 및 피트니스
- [ ] **태그**: 러닝, 피트니스, 건강
- [ ] **연락처 이메일**: 개인정보처리방침과 같은 이메일
- [ ] 외부 마라톤 링크(`http://marathon.pe.kr/...`)는 앱에서 기본 브라우저로 열립니다. 스토어 설명에 외부 사이트 이용 안내를 적어 두면 좋습니다.

---

## 8. 테스트 트랙 & 개인 개발자 12명·14일 요건

2023년 11월 이후 만든 **개인 개발자 계정**은 프로덕션 출시 전에 **비공개 테스트(Closed testing)** 를 거쳐야 합니다.

- [ ] **내부 테스트(Internal testing)** — 본인 계정으로 먼저 AAB 업로드 → 설치 링크로 본인 폰 테스트 (심사 없이 수 분 내 설치 가능)
- [ ] **비공개 테스트(Closed testing)**
  - 요건: **테스터 12명 이상이 14일 이상** 비공개 테스트에 참여(실제로 앱을 설치하고 사용)
  - 방법: Play Console → **테스트 및 출시 → 테스트 → 비공개 테스트 → 새 트랙 만들기** → 테스터 이메일 목록 또는 Google 그룹에 초대 → **웹에서 테스트 참여 링크**를 테스터에게 공유 → 테스터가 링크에서 "테스트 참여" 후 Play 스토어로 앱 설치
  - 14일은 **테스터 옵트인 이후 실제 참여 기간**으로 계산되므로 일찍 시작하세요. 테스터는 가족·친구·러닝 동호회 등 실제로 설치할 수 있는 사람이어야 합니다.
  - 14일이 지나면 Play Console의 **프로덕션 출시 신청** 버튼이 열립니다. (테스터 수·참여 현황은 콘솔의 "프로덕션 액세스" 화면에서 확인)
  - 요건 충족 전에도 **내부 테스트**로 본인 폰 테스트는 얼마든지 가능합니다.
- [ ] 테스터가 iPhone만 있으면 안 됩니다(Android 폰 필요). 테스터용 APK 배포는 내부 테스트 트랙 링크를 쓰는 것이 가장 간편합니다.
- [ ] **프로덕션(Production)** 트랙 출시 → 심사 대기(보통 1~7일)

---

## 9. 출시 전 최종 확인 (실기기)

- [ ] 첫 실행 시 앱이 정상 로딩되고 7개 탭(코스·대회·준비·기록·러닝화·인증샷·GPS)이 모두 보인다
- [ ] GPS 러닝 시작 → 위치 권한 허용 → 실외에서 거리·경로·페이스가 누적된다
- [ ] 화면을 끈 상태에서도 거리·경로가 계속 누적되고, 알림 바에 "GPS 러닝 측정 중"이 보인다 (알림의 "기록 종료" 버튼도 동작)
- [ ] 기록 종료 → 기록에 저장되고, 토글이 켜져 있으면 **"삼성헬스(Health Connect)로 기록을 보냈어요"** 안내가 뜬다
- [ ] 삼성헬스 앱 → 운동 기록에서 방금 러닝이 보인다
- [ ] 기록 탭 → "삼성헬스(Health Connect) 최근 러닝 불러오기" → 삼성헬스에 있던 달리기 기록이 앱에 추가된다 (중복 없음)
- [ ] 인증샷 탭 → 카메라 촬영/앨범 선택 → 미리보기 합성 → 저장 → 갤러리 `Pictures/우리동네 러닝코스`에서 확인
- [ ] 외부 링크(마라톤 일정 등)를 누르면 기본 브라우저에서 열린다
- [ ] 뒤로가기 버튼: 다른 탭 → 코스 탭, 코스 탭에서 측정 중 → 앱이 백그라운드로 이동하며 측정 유지
- [ ] 앱을 최근 사용 목록에서 지우면 측정이 종료된다 (알림도 사라짐)
- [ ] Android 13 이하 기기(있다면)에서 Health Connect 앱 미설치 시 "설치/업데이트 필요" 안내와 설정 버튼이 동작한다

---

## 10. 출시 후

- [ ] Play Console **Android vitals**(크래시·ANR) 확인
- [ ] 사용자 리뷰·문의 이메일 확인
- [ ] 코스·대회 정보는 3일 주기 업데이트 원본(`scheduled-actions/🏃-마라톤-대회·소식-업데이트`)을 참고해 새 버전 `assets/www/index.html`로 갱신
- [ ] 새 버전마다 `versionCode` +1, 같은 keystore로 서명
