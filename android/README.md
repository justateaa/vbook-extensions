# ZeroTTS Đọc truyện (Android)

App Android tiếng Việt, gọi backend ZeroTTS trong [`../backend`](../backend/) qua mạng
LAN và phát liền mạch, có đủ các Advanced settings của Gradio UI.

> **Chưa được build hay chạy thử.** Máy viết code không có JDK/Android SDK, nên mọi
> thứ ở đây mới qua đọc code, chưa qua trình biên dịch hay thiết bị thật. Lần build
> đầu có thể còn lỗi biên dịch nhỏ.

## Build

Mở thư mục `android/` bằng Android Studio (Koala trở lên, JDK 17), chờ Gradle sync
rồi Run. Hoặc dòng lệnh, nếu có Gradle 8.9: `gradle wrapper` một lần để sinh
`gradlew`, sau đó `./gradlew assembleDebug`.

Điện thoại phải cùng mạng Wi-Fi với máy chạy backend. Trong tab **Cài đặt** điền địa
chỉ dạng `http://192.168.1.10:7860` rồi bấm **Kiểm tra kết nối**. App cho phép HTTP
thường (`usesCleartextTraffic`) vì backend trong LAN không có HTTPS.

## Cách phát để không giật, không "bụp"

Backend trả cả file MP3 cho mỗi request (Gradio không phát từng khung), nên "streaming"
ở đây là streaming theo câu: tiếng đầu ra ngay khi câu đầu xong, các câu sau được
tổng hợp trước trong lúc đang phát.

| Nguồn gây lỗi | Cách xử lý | File |
|---|---|---|
| Tạo/dừng player giữa các câu cho ra tiếng nổ | Một `AudioTrack` sống suốt phiên, một luồng ghi liên tục | `PcmPlayer.kt` |
| Hết dữ liệu thì track underrun | Hết hàng đợi thì ghi im lặng, không để cạn | `PcmPlayer.kt` |
| Bước nhảy biên độ khi tạm dừng, nhảy câu, dừng | Giảm/tăng âm lượng 20 ms ngay trong dữ liệu, bộ đệm track chỉ ~250 ms | `PcmPlayer.kt` |
| Chỗ nối hai câu | Vào dần 6 ms, ra dần 30 ms mỗi câu, rồi chèn khoảng lặng cấu hình được | `AudioShaper.kt` |
| Backend đệm clip ngắn lên 2,0 s bằng im lặng (`ZEROTTS_MIN_SEC`) | Cắt phần im lặng cuối, chừa 40 ms | `AudioShaper.kt` |
| Câu đến sai thứ tự khi gọi song song | Hàng đợi có thứ tự, chỉ nạp vào player theo đúng chỉ số câu | `PlaybackEngine.kt` |
| Một câu hỏng làm đứng cả chương | Thử 2 lần, vẫn hỏng thì bỏ qua câu đó; 3 câu hỏng liền thì báo lỗi rõ | `PlaybackEngine.kt` |
| Rò rỉ `MediaCodec` (xem `docs/playback-stall.md`) | Mỗi MP3 một codec, luôn `release()` trong `finally`, tối đa một codec sống cùng lúc | `Mp3Decoder.kt` |
| Tắt màn hình thì dừng | Foreground service + wake lock + nút trên thông báo | `PlaybackService.kt` |

Câu đầu tiên được cắt ngắn (~110 ký tự) để tiếng đầu ra sớm. Các câu sau dài tới
`Độ dài tối đa mỗi đoạn × 15` ký tự, khớp `chunking.py` của backend, nên mỗi request
đúng một segment và không có chỗ nối 0,15 s nằm trong file mà app không kiểm soát được.

## Cài đặt

Tab **Cài đặt** có đủ 8 tham số của Gradio UI, cùng khoảng giá trị và mặc định như
`backend/app.py`, mỗi cái kèm mô tả ngắn bằng tiếng Việt và nút **Mặc định**:
CFG scale, Temperature, Top-k, Top-p, Repetition penalty, Tail frames after stop, đọc số/ngày
giờ/viết tắt, độ dài tối đa mỗi đoạn. Thêm 4 cái riêng của app: tốc độ đọc, đệm trước,
số câu tổng hợp song song, khoảng lặng giữa câu.

Nếu RTF của backend gần hoặc trên 1,0 thì hàng đệm sẽ cạn dần; app hiện RTF gần nhất
trên màn hình đọc và gợi ý tăng "Đệm trước". Số luồng/worker chỉnh ở phía backend
(`ZEROTTS_THREADS`, `ZEROTTS_CONCURRENCY`, xem README của extension).

## Dùng

- Dán hoặc gõ văn bản rồi bấm **Đọc**. Từ app khác (trình duyệt, app đọc truyện) có thể
  dùng **Chia sẻ → ZeroTTS Đọc truyện**.
- Khi đang đọc: chạm vào một câu để nhảy tới đó; có nút Trước/Tiếp, Tạm dừng, Dừng.
- Tự tạm dừng khi có cuộc gọi hoặc app khác giành âm thanh, tự tiếp tục nếu chỉ là gián đoạn ngắn.

## Giao thức backend

Giống extension vBook (`extensions/zerotts/src/tts.js`): `POST /gradio_api/call/v2/synthesize`
với body JSON có tên trường, đọc SSE ở `/gradio_api/call/synthesize/{event_id}`, rồi tải
`/gradio_api/file=<path>`. Đã thử tay ba bước này với container đang chạy.

## Chưa làm

- Chưa có icon app riêng (đang dùng icon mặc định).
- Chưa lưu vị trí đọc dở giữa các lần mở app.
- Chưa có test tự động.
