# ZeroTTS (Android)

Engine TTS hệ thống cho Android. App đọc truyện (vBook và các app khác) gọi nó qua
Cài đặt > Chuyển văn bản thành giọng nói. Âm thanh lấy từ backend ZeroTTS trong
[`../backend`](../backend/) qua mạng LAN.

App không có trình đọc riêng. Màn chính chỉ dùng để:

- xem ZeroTTS đã là engine mặc định chưa, và mở trang cài đặt TTS của Android;
- chọn giọng;
- nghe thử qua đúng đường mà app đọc truyện dùng.

## Build

`./gradlew assembleDebug` trong thư mục `android/` (JDK 17). APK ra ở
`app/build/outputs/apk/debug/app-debug.apk`.

Điện thoại phải cùng mạng Wi-Fi với máy chạy backend. Trong tab **Cài đặt**, điền địa
chỉ dạng `http://192.168.1.10:7860` rồi bấm **Kiểm tra kết nối**. App cho phép HTTP
thường (`usesCleartextTraffic`), vì backend trong LAN không có HTTPS.

## Tự cập nhật

Phát hành bản mới, chạy trong thư mục `android/`:

```
./gradlew publishUpdate
```

Lệnh này build APK rồi ghi `zerotts.apk` và `latest.json` vào `backend/releases/`. Thư
mục đó được mount vào container ở `/releases`, backend phục vụ ở `/app/latest.json` và
`/app/zerotts.apk`. `versionCode` tự tăng theo phút build, nên không phải sửa tay.

App kiểm tra bản mới ở hai lúc:

- khi mở app;
- khi engine đã rảnh 90 giây, tối đa mỗi 30 phút một lần. App không bao giờ cài lúc
  đang đọc, vì cài sẽ giết tiến trình.

Thấy bản mới, app tải APK, so `sha256` với `latest.json` rồi cài qua `PackageInstaller`.

- Lần đầu phải bấm **Cho phép tự cập nhật** (quyền "Cài ứng dụng không rõ nguồn gốc").
- Lần tự cập nhật đầu tiên vẫn hiện hộp thoại xác nhận của Android.
- Từ lần sau, trên Android 12 trở lên, app đã là bên cài chính nó nên có thể cài không
  cần bấm. Nếu máy vẫn đòi xác nhận (HyperOS có thể làm vậy), app mở hộp thoại cài
  khi đang mở, hoặc đẩy thông báo để bấm khi đang chạy nền. Đã thử ngày 2026-11-29
  trên Xiaomi 22071212AG (HyperOS, Android 15): lần nào cũng phải bấm Cài, kể cả sau
  khi app đã tự cài bản trước. Chưa tìm lý do, vì bấm một lần mỗi bản là chấp nhận được.

Android chỉ cho cài đè APK ký cùng khoá. Vì vậy phải build bằng cùng một máy, tức cùng
`~/.android/debug.keystore`. Nhờ đó một APK lạ trong LAN cũng không thay được app.

## Streaming

`ZeroTtsService` gọi `POST /stream` của backend. Backend trả PCM s16le mono 24 kHz
dạng chunked, ngay khi model sinh xong vài khung đầu. Tiếng đầu ra sau khoảng
0,2 s, đo tại máy chạy backend. Trước đây phải chờ tổng hợp xong cả câu, mất
1,3–5,6 s, rồi mới tải MP3.

- Mỗi câu hệ thống đưa sang được cắt thành đoạn khoảng 8 s (`TextSegmenter`).
- Các đoạn được stream **nối tiếp** vào một channel. `audioAvailable()` chặn theo tốc
  độ phát, còn producer chạy theo tốc độ render (RTF ~0,7), nên producer tự đi trước.
  Không gửi song song, vì nhiều job cùng lúc đẩy RTF lên ~1,1x, chậm hơn tốc độ đọc.
- Engine giữ lại một mẩu để biết mẩu nào là cuối đoạn. Đầu đoạn được vào dần 6 ms.
  Cuối đoạn được cắt im lặng thừa rồi ra dần 30 ms, sau đó chèn khoảng lặng.
- Lỗi trước khi nhận được mẩu nào thì thử lại một lần. Lỗi giữa chừng thì kết thúc
  đoạn sớm, không thử lại để khỏi đọc lặp phần đã phát.
- Backend cũ chưa có `/stream` (trả 404/405) thì engine quay về đường Gradio cũ:
  `POST /gradio_api/call/v2/synthesize`, đọc SSE, tải `/gradio_api/file=<path>`, giải mã MP3.

## Cài đặt

Tab **Cài đặt** có đủ 8 tham số của Gradio UI, cùng khoảng giá trị và mặc định như
`backend/app.py`: CFG scale, Temperature, Top-k, Top-p, Repetition penalty, Tail frames
after stop, đọc số/ngày giờ/viết tắt, độ dài tối đa mỗi đoạn. Thêm khoảng lặng giữa
các đoạn và tuỳ chọn gửi log chẩn đoán.

Tốc độ đọc (`speechRate`) của app gọi chưa được áp dụng.

## Chưa làm

- Chưa có icon app riêng (đang dùng icon mặc định).
- Chưa có test tự động.
