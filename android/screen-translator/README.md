# Dịch màn hình (Screen Translator) – Android

App Android dịch chữ đang hiển thị trong mọi ứng dụng và vẽ bản dịch đè lên đúng chỗ; lướt tới đâu dịch tới đó.

- Đọc chữ bằng Accessibility Service (chữ thật của giao diện, không phải OCR).
- Bộ dịch mặc định: Google Dịch online (gửi theo lô, câu tự nhiên). Dự phòng/tuỳ chọn: ML Kit offline trên máy (~30 MB mỗi cặp ngôn ngữ).
- Tiếng Trung, Nhật, Hàn nhận theo bộ chữ; màn hình có chữ kana thì Hán tự được coi là tiếng Nhật.
- Bản dịch bám sát từng dòng chữ gốc (vị trí từng ký tự), dùng lại màu nền và màu chữ lấy từ ảnh chụp màn hình (Android 11+), cỡ chữ theo chữ gốc.
- Tự nhận diện tiếng Trung, Nhật, Hàn, Anh… (có dự phòng theo bộ chữ khi chuỗi quá ngắn).
- Chữ trong ảnh và chữ vẽ riêng (logo, nhãn, ảnh sản phẩm) được đọc bằng ML Kit Text Recognition (Trung hoặc Nhật + Latin, mô hình lấy qua Google Play services) từ ảnh chụp màn hình, sau khi dừng lướt.
- Lớp phủ không chặn chạm; ẩn khi đang lướt và vẽ lại khi dừng.
- Nút tròn nổi: chạm để bật/tắt, kéo để dời, nhấn giữ để mở cài đặt.

Tải bản mới nhất: https://github.com/sontugn15/studio-apps/releases/latest/download/ScreenTranslator.apk

Build: GitHub Actions (`.github/workflows/screen-translator.yml`) chạy `gradle assembleRelease` mỗi khi thư mục này thay đổi.

Giới hạn: không dịch chữ trong ảnh, video, game hoặc app vẽ chữ bằng canvas; một số app ngân hàng chặn dịch vụ trợ năng.
