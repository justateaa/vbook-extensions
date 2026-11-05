# vbook-extensions

Extension cho [vBook](https://vbook.app).

## Thêm repo vào vBook

Trong phần quản lý nguồn/extension của app, chọn thêm nguồn từ link rồi dán:

```
https://raw.githubusercontent.com/justateaa/vbook-extensions/main/plugin.json
```

## Danh sách

| Extension | Loại | Mô tả |
|-----------|------|-------|
| [zerotts](extensions/zerotts/) | `tts` | TTS tiếng Việt bằng [ZeroTTS](https://huggingface.co/zeroweight-ai/ZeroTTS), 8 giọng dựng sẵn |

### ZeroTTS — đọc trước khi cài

Extension này **không tự chạy được một mình**. ZeroTTS không có API công khai của nhà
phát hành; mô hình chạy local qua Python/ONNX. Extension nói chuyện với một Gradio app
phơi `api_name="synthesize"`.

Mặc định trỏ vào một HF Space cộng đồng — dùng thử thì được, nhưng phần cứng
`cpu-basic` dùng chung cho RTF ~1,8× (chậm hơn thời gian thực). Nghe truyện dài thì
phải tự host. Thư mục [`backend/`](backend/) có sẵn `docker compose`
dựng backend trong một lệnh.

Bản vBook thực tế không có mục `timeout` nào để chỉnh — các timeout duy nhất có tác
dụng nằm trong `extensions/zerotts/src/tts.js`. Chi tiết trong [`extensions/zerotts/README.md`](extensions/zerotts/README.md).

## Cấu trúc repo

```
plugin.json          # index vBook đọc — phải nằm ở root, do scripts/build.py sinh
backend/             # Gradio + ZeroTTS trong Docker, dùng chung cho mọi client
extensions/zerotts/  # extension TTS cho vBook (src/, test/, plugin.zip)
android/             # app Android phát TTS từ backend (xem android/README.md, chưa build thử)
docs/                # ghi chép điều tra, chứng cứ logcat
scripts/build.py     # đóng gói extension + dựng index
```

## Build

`plugin.json` ở root là file index vBook đọc, và các `plugin.zip` đều do script sinh ra
— đừng sửa tay:

```bash
python scripts/build.py
```

Script đọc `metadata` từ `plugin.json` của từng extension, đóng gói `plugin.json` +
`icon.png` + `src/` thành zip phẳng, rồi dựng lại index.

## Ghi công

- [`zeroweight-ai/ZeroTTS`](https://huggingface.co/zeroweight-ai/ZeroTTS) — mô hình và
  thư viện, MIT. Codec MOSS-Audio-Tokenizer đi kèm là Apache-2.0.
- [`backend/app.py`](backend/app.py) — chép nguyên từ Space
  [`hugging-apps/zerotts-vietnamese-demo`](https://huggingface.co/spaces/hugging-apps/zerotts-vietnamese-demo),
  MIT. Giữ nguyên byte có chủ đích: đó chính là bản đã xác minh có endpoint
  `synthesize` mà extension dựa vào.
