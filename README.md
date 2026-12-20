# Trợ lý Elantra

App Android trợ lý giọng nói tiếng Việt: Gemma 4 E2B chạy trên máy (LiteRT-LM), giọng đọc Google TTS offline,
tự lấy tin từ các trang báo và đọc thành tiếng, bỏ qua quảng cáo.

## Tự cập nhật
`config.json` ở nhánh `main` được app đọc mỗi lần mở:
- `versionCode`, `versionName`, `apkUrl`, `notes`: bản APK mới nhất. Nếu `versionCode` lớn hơn bản đang cài, app hỏi rồi tải và mời cài.
- `sources`: danh sách báo mặc định (dùng khi người dùng chưa tự sửa danh sách).
- `settings`: giá trị mặc định cho màn hình Cấu hình (khoá giống trong `AppConfig.kt`); giá trị Duy tự lưu trong app luôn được ưu tiên.
- `rules`: luật lọc quảng cáo bổ sung (từ khoá tiêu đề, link, đoạn văn; CSS selector cần xoá; selector thân bài).

APK nằm ở nhánh `apk` (tải qua raw.githubusercontent.com).

## Build
Cần Android SDK 36 và JDK 17 trở lên. Khoá ký (`release.jks`, `keystore.properties`) không nằm trong kho này.

    ./scripts/fetch-deps.sh   # tải thư viện sherpa-onnx (nghe "Elantra ơi", nhận dạng giọng)
    ./gradlew assembleRelease
