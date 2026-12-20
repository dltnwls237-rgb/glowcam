# GlowCam ✨

BeautyCam 스타일의 안드로이드 뷰티 카메라 앱.

- **얼굴만 보정**: 피부 보정(엣지 보존 블러), 미백, 갸름한 턱, 큰 눈
- **배경은 그대로**: 사람 영역 분할(MediaPipe Selfie Segmentation)로 배경 픽셀은 절대 움직이거나 흐려지지 않음
- **원본 화질 저장**: 미리보기는 실시간(720p급), 촬영은 카메라 최고 해상도(최대 4096px)로 다시 보정해서 저장
- 필터 7종, 전/후면 전환, 원본 비교 버튼(누르고 있기)
- 사진은 `사진/GlowCam` 폴더에 저장

![원본 | 기본 보정 | 강한 보정](docs/before_after.jpg)

## 설치
[**GlowCam.apk 다운로드**](https://github.com/dltnwls237-rgb/glowcam/raw/main/release/GlowCam.apk)를 폰으로 받아서 실행 → "출처를 알 수 없는 앱 설치" 허용.

## 구조
| 파일 | 역할 |
|---|---|
| `assets/shaders/beauty.frag` | 보정 셰이더 (워프 + 스무딩 + 미백 + 필터) — 미리보기/저장 공용 |
| `FaceGeometry.kt` | 얼굴 랜드마크 478개 → 셰이더용 마스크/워프 파라미터 |
| `VisionEngines.kt` | MediaPipe 얼굴 랜드마크 + 사람 분할 |
| `Preview.kt` | 카메라 프레임 → 실시간 렌더링 |
| `StillProcessor.kt` | 고해상도 사진을 오프스크린 GL로 보정 후 저장 |
| `tools/render_test.py` | 데스크톱에서 같은 셰이더를 사진에 돌려보는 테스트 |

## 빌드
```
./gradlew assembleRelease
```
