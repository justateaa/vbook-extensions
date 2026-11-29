"""ZeroTTS — Vietnamese zero-shot text-to-speech, ONNX + numpy, no PyTorch.

Mirrors the reference implementation shipped by the authors
(github.com/zeroweight-ai/ZeroTTS, `webui/engine.py`): Vietnamese number/date
normalization → punctuation normalization → sentence chunking → one
`ZeroTTS.synthesize` call per segment → join with short gaps. Sampling defaults
are the ones the published benchmark numbers were produced with.

The model is an ONNX graph designed for CPU (RTF ~0.5x with 8 threads), so this
Space runs on cpu-basic — there is no PyTorch/CUDA path to put on a GPU.
"""

from __future__ import annotations

import logging
import os
import shutil
import subprocess
import tempfile
import time

import gradio as gr
import numpy as np

import re

from zerotts import ZeroTTS
from zerotts.chunking import (
    chunk_text,
    clean_segment_punctuation,
    normalize_punctuation,
    split_sentences,
)
from zerotts.text_norm import normalize_vi_text

# Bật access log của uvicorn: cần nhìn TỪNG request HTTP, kể cả lượt tải file
# /gradio_api/file=..., để biết app có quay lại lấy audio hay không. Suy từ bộ
# đếm tổng của tunnel là đoán, không phải đo.
_ah = logging.StreamHandler()
_ah.setFormatter(logging.Formatter("[HTTP] %(message)s"))
for _n in ("uvicorn.access", "uvicorn.error"):
    _lg = logging.getLogger(_n)
    _lg.setLevel(logging.INFO)
    _lg.addHandler(_ah)
    _lg.propagate = False

# Tự encode MP3 thay vì để Gradio/pydub làm, chỉ để bỏ được metadata gapless.
#
# So byte với Google TTS (engine duy nhất chạy thông trên cùng app, cùng chương):
# Google trả luồng khung MP3 trần — byte đầu ff f3, không ID3, không Xing/LAME,
# start_time 0. Bản ffmpeg mặc định của ta gắn ID3 + header Info/LAME và khai
# báo độ trễ encoder 0,023s. Player đọc header LAME để cắt mép gapless sẽ xử lý
# sai với file rất ngắn, và cơ chế này KHÔNG phụ thuộc độ dài — đúng với việc
# đệm mọi clip lên 2 giây trước đó không cứu được gì.
def _encode_mp3_bare(pcm_i16, sample_rate: int) -> str:
    """PCM 16-bit mono -> MP3 trần (không ID3/Xing/LAME/delay) hoặc WAV."""
    os.makedirs("/tmp/zerotts_out", exist_ok=True)
    suffix = ".wav" if OUT_FORMAT == "wav" else ".mp3"
    fd, path = tempfile.mkstemp(suffix=suffix, dir="/tmp/zerotts_out")
    os.close(fd)
    common = [
        "ffmpeg", "-v", "error", "-y",
        "-f", "s16le", "-ar", str(sample_rate), "-ac", "1", "-i", "pipe:0",
        "-ar", str(MP3_RATE),
    ]
    if OUT_FORMAT == "wav":
        args = common + ["-c:a", "pcm_s16le", path]
    else:
        args = common + [
            "-c:a", "libmp3lame", "-b:a", "64k",
            "-write_xing", "0", "-id3v2_version", "0", "-map_metadata", "-1",
            path,
        ]
    subprocess.run(args, input=pcm_i16.tobytes(), check=True)
    return path


MODEL_ID = "zeroweight-ai/ZeroTTS"
MAX_TEXT_CHARS = 1000

# cpu-basic is 2 vCPU. os.cpu_count() reports the host's cores, not the
# cgroup limit, so asking for more intra-op threads than that only adds
# contention — measured slower than 2 on the live Space.
N_THREADS = int(os.environ.get("ZEROTTS_THREADS", "2"))

# Số job tổng hợp chạy song song. Bản gốc cố định 1. Sweep cho thấy ONNX của
# model này không nhanh thêm khi vượt 2 luồng (2 luồng và 4 luồng cùng ~0,85
# RTF), nên chạy 2 worker 2 luồng dùng lõi tốt hơn 1 worker 4 luồng.
N_CONCURRENCY = int(os.environ.get("ZEROTTS_CONCURRENCY", "1"))

# Độ dài tối thiểu của mỗi clip trả về, tính bằng giây.
# Player nối liền của vBook gãy khi gặp clip quá ngắn: đo được nó dừng hẳn ở
# các clip 0,5-1,0s (dòng tượng thanh, thoại một tiếng, mẩu câu bị cắt tại dấu
# ba chấm), trong khi clip 1,4s vẫn chạy. Chèn im lặng vào cuối cho đủ ngưỡng
# là chặn được cả lớp lỗi đó tại một chỗ, thay vì vá theo từng dạng văn bản.
MIN_CLIP_SEC = float(os.environ.get("ZEROTTS_MIN_SEC", "2.0"))

# Sample rate của MP3 xuất ra. Model chạy 48 kHz, nhưng đây là thứ người dùng
# nhận. Cùng app cùng chương: MuMuPlayer (decoder phần mềm trên PC) phát qua
# được đoạn ngắn, điện thoại thật thì dừng — nên vấn đề nằm ở decoder phần cứng
# của máy. Google TTS chạy thông trên đúng máy đó và nó trả 24 kHz (MPEG-2
# Layer III); ta trả 48 kHz (MPEG-1). Đó là khác biệt cấu trúc cuối cùng còn lại.
MP3_RATE = int(os.environ.get("ZEROTTS_MP3_RATE", "24000"))
LOG_TEXT = os.environ.get("ZEROTTS_LOG_TEXT", "0") == "1"

# "mp3" hoặc "wav". WAV để đi vòng hẳn decoder phần cứng của máy: MP3 đã khớp
# Google tới từng byte frame header mà điện thoại vẫn dừng, nên nếu WAV chạy
# được thì lỗi nằm trong đường giải mã MP3 của máy chứ không phải ở file.
OUT_FORMAT = os.environ.get("ZEROTTS_FORMAT", "mp3").lower()

# Độ dài khoảng lặng trả về cho dòng không có gì để đọc.
SILENCE_SEC = float(os.environ.get("ZEROTTS_SILENCE_SEC", "0.6"))

# Thời gian tối thiểu một request phải chiếm trước khi trả về. Mặc định tắt.
#
# Thêm vào cho giả thuyết "khoảng lặng trả về dồn dập làm app sặc"; giả thuyết đó
# đã chết cùng cả nhóm giả thuyết về audio — xem docs/playback-stall.md.
MIN_RESPONSE_SEC = float(os.environ.get("ZEROTTS_MIN_RESPONSE_SEC", "0"))




def _pace(t0: float) -> None:
    remain = MIN_RESPONSE_SEC - (time.time() - t0)
    if remain > 0:
        time.sleep(remain)

print(f"Loading {MODEL_ID} (onnxruntime, {N_THREADS} threads)…", flush=True)
_t0 = time.perf_counter()
tts = ZeroTTS.from_pretrained(MODEL_ID, intra_op_num_threads=N_THREADS)
SAMPLE_RATE = int(tts.sample_rate)
print(f"Loaded in {time.perf_counter() - _t0:.1f}s — voices: {tts.list_voices()}", flush=True)

# ── voices ───────────────────────────────────────────────────────────────────
# The weights ship eight preset voices. A "voice" here is a small array of
# speaker latents; cloning from arbitrary audio is NOT part of this release
# (the voice encoder is unpublished), so the picker is the whole story.

PREVIEW_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "voice_previews")
os.makedirs(PREVIEW_DIR, exist_ok=True)

VOICES: dict[str, dict] = {}
for _name in tts.list_voices():
    _v = tts.load_voice(_name)
    _preview = None
    if _v.preview_path and os.path.isfile(_v.preview_path):
        # Copy out of the HF cache so Gradio can serve it without allowed_paths.
        _preview = os.path.join(PREVIEW_DIR, f"{_name}.wav")
        if not os.path.isfile(_preview):
            shutil.copyfile(_v.preview_path, _preview)
    VOICES[_name] = {
        "label": f"{_v.display_name or _name} — {', '.join(_v.tags)}",
        "display_name": _v.display_name or _name,
        "tags": list(_v.tags),
        "preview": _preview,
    }

VOICE_CHOICES = [(v["label"], k) for k, v in VOICES.items()]
DEFAULT_VOICE = "maichi" if "maichi" in VOICES else next(iter(VOICES))

DEFAULT_TEXT = "Xin chào tất cả mọi người. Giọng nói này được tạo ra bởi ZeroTTS."


def voice_preview(voice: str) -> str | None:
    """Path to the shipped preview clip for a voice, or None.

    Args:
        voice: voice pack id, e.g. "maichi".
    """
    return VOICES.get(voice, {}).get("preview")


# Khoảng nghỉ sau mỗi đoạn. Đoạn kết thúc một câu thì nghỉ theo dấu kết câu;
# đoạn bị cắt giữa câu (câu quá dài) thì nghỉ ngắn như trước. Đo trên maichi:
# nghỉ đều 0,15-0,2s nghe như đọc một mạch; 0,45-0,5s mới ra chỗ ngừng câu.
SEGMENT_GAP_SEC = 0.15
SENTENCE_PAUSE_SEC = {".": 0.45, "!": 0.5, "?": 0.5, "…": 0.5}

_ELLIPSIS_RE = re.compile(r"\.{3,}|…[.…]*")
_HESITATION_RE = re.compile(r"…\s+(?=\w)")
_DASH_RE = re.compile(r"\s*[—–]\s*")
_END_IN_QUOTE_RE = re.compile(r"([.!?…])([\"'])")
# Dấu toàn khổ hay gặp trong truyện dịch từ tiếng Trung. split_sentences chỉ biết
# . ! ? …, còn clean_segment_punctuation đổi các dấu lạ thành dấu phẩy: cả câu
# `Giáo sư！ A！ Ngài…？！` thành một hơi `Giáo sư, A, Ngài…chứ.`
_FULLWIDTH = str.maketrans({"！": "!", "？": "?", "。": ".", "，": ",", "、": ",", "：": ":", "；": ";",
                            "（": "(", "）": ")", "「": '"', "」": '"', "『": '"', "』": '"'})
_MULTI_END_RE = re.compile(r"[?!]{2,}")
_SPACE_BEFORE_END_RE = re.compile(r"\s+(?=[.!?,…])")
# Dấu kết câu dính liền chữ sau (`sư!A!Ngài`): không có khoảng trắng thì
# split_sentences không cắt. Dấu chấm chỉ tính khi chữ sau viết hoa (tránh `3.5`, `v.v`).
_GLUED_END_RE = re.compile(r"([.!?…][\"']?)(?=[^\W\d_])")
# "…" là một token riêng trong vocab của model, và model đọc nó có ngập ngừng (đã
# nghe thử trên maichi, so với đổi thành dấu phẩy/chấm). Nhưng split_sentences cắt
# câu sau nó, và clean_segment_punctuation đổi nó thành "," hoặc "." — nên trong
# lúc tách/làm sạch nó được thay bằng một chữ cái (\w) mà hai hàm đó để yên.
_ELLIPSIS_MARK = "ǂ"


def _fix_punct(text: str) -> str:
    """Giữ các tín hiệu lời thoại mà clean_segment_punctuation sẽ làm mất.

    - Ngoặc kép cong -> thẳng: clean_segment_punctuation giữ " ' nhưng đổi “ ” thành
      dấu phẩy, nên `vọng ra: “Anh` thành `vọng ra:, Anh`.
    - "..." / "…." -> "…" (một token); gạch ngang -> dấu phẩy.
    - Đưa dấu kết câu ra ngoài ngoặc đóng: `à?"` -> `à"?`. Không thế thì câu không
      được tách ở đây (sau ? là ngoặc, không phải khoảng trắng) và ? bị đổi thành
      dấu phẩy, mất giọng hỏi.
    """
    text = text.translate(_FULLWIDTH)
    text = text.replace("“", '"').replace("”", '"').replace("‘", "'").replace("’", "'")
    text = _ELLIPSIS_RE.sub("…", text.replace(_ELLIPSIS_MARK, ""))
    # `chứ?!` -> `chứ?`: clean_segment_punctuation giữ dấu CUỐI nên `?!` mất giọng hỏi.
    text = _MULTI_END_RE.sub(lambda m: "?" if "?" in m.group(0) else "!", text)
    text = _SPACE_BEFORE_END_RE.sub("", text)
    text = _DASH_RE.sub(", ", text)
    text = _END_IN_QUOTE_RE.sub(r"\2\1", text)
    return _GLUED_END_RE.sub(
        lambda m: m.group(1) + " "
        if m.group(1)[0] != "." or m.string[m.end()].isupper()
        else m.group(0),
        text,
    )


def _clean_keep_ellipsis(segment: str) -> str:
    """clean_segment_punctuation, nhưng giữ "…" ở giữa và cuối đoạn."""
    # Trả "…" về trong ngoặc (_fix_punct đưa nó ra ngoài chỉ để tách câu):
    # `"Anh"…` -> `"Anh…"`, giống văn bản gốc.
    segment = re.sub(r"([\"']+)([…" + _ELLIPSIS_MARK + r"])", r"\2\1", segment)
    seg = clean_segment_punctuation(segment.replace("…", _ELLIPSIS_MARK))
    # Mark ở cuối là \w nên hàm trên thêm "." sau nó.
    seg = re.sub(_ELLIPSIS_MARK + r"+\.$", "…", seg).replace(_ELLIPSIS_MARK, "…")
    # Đoạn chỉ còn dấu câu (vd. `"…"`) thì không gửi model: không có chữ, model đọc ra tạp âm.
    return seg if any(c.isalnum() for c in seg) else ""


def _segments(
    text: str, max_chunk_sec: float, normalize_numbers: bool
) -> list[tuple[str, float]]:
    """Exactly the segments that will be sent to the model, each with the pause
    (seconds) to put after it. Mỗi câu là một lượt đọc riêng để model đặt ngữ
    điệu theo đúng dấu kết câu của nó."""
    text = _fix_punct(text)
    if normalize_numbers:
        text = normalize_vi_text(text)
    text = normalize_punctuation(text)
    # "…" giữa câu (chữ sau viết thường) là ngập ngừng, không phải hết câu: che nó
    # khỏi split_sentences, nếu không `Anh… anh về` thành hai câu `Anh…` / `anh về`.
    text = _HESITATION_RE.sub(
        lambda m: _ELLIPSIS_MARK + " " if m.string[m.end()].islower() else m.group(0), text
    )
    out: list[tuple[str, float]] = []
    for sent in split_sentences(text):
        pieces = [p for p in (_clean_keep_ellipsis(x) for x in chunk_text(sent, float(max_chunk_sec))) if p]
        for j, p in enumerate(pieces):
            pause = SENTENCE_PAUSE_SEC.get(p[-1], SEGMENT_GAP_SEC) if j == len(pieces) - 1 else SEGMENT_GAP_SEC
            out.append((p, pause))
    return out


def _pause(sec: float) -> np.ndarray:
    """Khoảng nghỉ ở 48 kHz. Nhiễu ~-66 dBFS thay vì số 0 tuyệt đối, cùng lý do với
    khoảng lặng ở synthesize(): máy xử lý riêng luồng toàn-zero."""
    rng = np.random.default_rng(0)
    return (rng.integers(-16, 17, size=int(sec * SAMPLE_RATE)) / 32767.0).astype(np.float32)


def _join_with_pauses(chunks: list[np.ndarray], pauses: list[float]) -> np.ndarray:
    parts: list[np.ndarray] = []
    for i, c in enumerate(chunks):
        if i:
            parts.append(_pause(pauses[i - 1]))
        parts.append(np.asarray(c, dtype=np.float32).reshape(-1))
    return np.concatenate(parts) if parts else np.zeros(0, dtype=np.float32)


def synthesize(
    text: str,
    voice: str = DEFAULT_VOICE,
    cfg_scale: float = 1.0,
    temperature: float = 0.8,
    top_k: int = 25,
    top_p: float = 0.95,
    repetition_penalty: float = 1.2,
    eoa_extra_frames: int = 1,
    normalize_numbers: bool = True,
    max_chunk_sec: float = 15.0,
    progress=gr.Progress(),
    request: gr.Request | None = None,
) -> tuple[tuple[int, np.ndarray], str]:
    """Synthesize Vietnamese speech from text with one of the shipped voices.

    Args:
        text: Vietnamese text to read aloud (English words may be mixed in).
        voice: voice pack id — one of maichi, baotrang, hamy, kimoanh, giahuy,
            huuduc, quangminh, tiendat.
        cfg_scale: classifier-free guidance toward the voice identity. 1.0 is
            off (one forward pass per frame); above 1.0 costs ~2x.
        temperature: audio-token sampling temperature.
        top_k: audio-token top-k.
        top_p: audio-token nucleus threshold.
        repetition_penalty: per-codebook repetition penalty. 1.2 is the
            benchmarked default; 1.0 measurably raises WER.
        eoa_extra_frames: frames of audio kept past the model's stop signal.
        normalize_numbers: expand Vietnamese dates, times, numbers and acronyms
            to spoken words before synthesis.
        max_chunk_sec: target length of each synthesized segment, in seconds.

    Returns:
        The generated 48 kHz audio, and a one-line report of what was run.
    """
    _req_t = time.time()
    _req_id = f"{_req_t:.3f}"
    # Extension tự khai version qua header. Không có header nghĩa là bản cũ hoặc
    # một client khác (trình duyệt, curl) — biết ngay ai đang gọi, khỏi phải hỏi.
    _ext = "?"
    _ua = "-"
    if request is not None:
        try:
            _ext = request.headers.get("x-zerotts-ext", "-")
            # User-Agent phân biệt được máy thật với giả lập, và phân biệt hai
            # bản cài cùng lúc — đã mất một vòng đo vì tưởng nhầm máy nào gọi.
            _ua = (request.headers.get("user-agent") or "-")[:60]
        except Exception:
            _ext = "?"
    print(
        f"[REQ {_req_id}] ext=v{_ext} ua={_ua!r} len={len(text or '')} text={text!r}",
        flush=True,
    )

    text = (text or "").strip()

    if len(text) > MAX_TEXT_CHARS:
        print(f"[ERR {_req_id}] quá dài: {len(text)}", flush=True)
        raise gr.Error(
            f"Text is too long ({len(text)} characters, max {MAX_TEXT_CHARS} on this demo)."
        )
    if voice not in VOICES:
        voice = DEFAULT_VOICE

    segments = _segments(text, max_chunk_sec, normalize_numbers) if text else []
    if not segments:
        # Dòng chỉ có dấu câu, hoặc rỗng. Trả khoảng lặng đi qua ĐÚNG đường ống
        # encode của giọng, thay vì để extension trả một clip dựng sẵn: mọi clip
        # người dùng nhận phải giống nhau từng thuộc tính, và mọi đoạn phải hiện
        # trong log này. Trước đây mẩu chỉ-dấu-câu không bao giờ gọi tới đây nên
        # là điểm mù.
        print(f"[SIL {_req_id}] không có gì để đọc -> khoảng lặng", flush=True)
        # KHÔNG dùng số 0 tuyệt đối. Tầng âm thanh của máy theo dõi riêng luồng
        # toàn-zero — logcat in thẳng "[audioTrackData][zero] ... mMaxAmplitude 0"
        # kèm bộ đếm số giây. App đứng hình ngay sau một cụm 4 khoảng lặng liên
        # tiếp, nên nhiễu ở mức -66 dBFS: máy thấy có tín hiệu, tai không nghe ra.
        n = int(SILENCE_SEC * SAMPLE_RATE)
        rng = np.random.default_rng(0)
        pcm = rng.integers(-16, 17, size=n, endpoint=False).astype(np.int16)
        out_path = _encode_mp3_bare(pcm, SAMPLE_RATE)
        _pace(_req_t)
        print(f"[SIL {_req_id}] tra ve sau {time.time() - _req_t:.2f}s", flush=True)
        return out_path, "khoảng lặng"

    t0 = time.perf_counter()
    chunks = []
    for i, (segment, _gap_after) in enumerate(segments):
        progress((i, len(segments)), desc=f"Segment {i + 1}/{len(segments)}")
        chunks.append(
            tts.synthesize(
                segment,
                voice=voice,
                cfg_scale=float(cfg_scale),
                audio_temperature=float(temperature),
                audio_topk=int(top_k),
                audio_topp=float(top_p),
                audio_repetition_penalty=float(repetition_penalty),
                eoa_extra_frames=int(eoa_extra_frames),
            )
        )
    progress((len(segments), len(segments)), desc="Decoding")

    audio = _join_with_pauses(chunks, [p for _, p in segments])

    min_samples = int(MIN_CLIP_SEC * SAMPLE_RATE)
    if 0 < audio.shape[0] < min_samples:
        audio = np.concatenate(
            [audio, np.zeros(min_samples - audio.shape[0], dtype=np.float32)]
        )
    elapsed = time.perf_counter() - t0
    seconds = audio.shape[0] / SAMPLE_RATE

    report = (
        f"{VOICES[voice]['display_name']} · {len(segments)} segment(s) · "
        f"{seconds:.1f}s of audio in {elapsed:.1f}s "
        f"(RTF {elapsed / max(seconds, 1e-6):.2f}x on {N_THREADS} CPU threads)"
    )
    pcm = np.clip(audio * 32767.0, -32768, 32767).astype(np.int16)
    out_path = _encode_mp3_bare(pcm, SAMPLE_RATE)
    _pace(_req_t)
    print(
        f"[OK  {_req_id}] {seconds:.2f}s audio, dựng mất {elapsed:.2f}s, "
        f"tổng trong hàm {time.time() - _req_t:.2f}s",
        flush=True,
    )
    return out_path, report


# ── streaming ────────────────────────────────────────────────────────────────
# Đường /synthesize ở trên trả MỘT file sau khi tổng hợp xong cả câu: người nghe
# chờ trọn thời gian render (đo trên máy thật 1,3-5,6s mỗi câu), trong khi tải file
# chỉ mất ~30ms. Đường này phát PCM ngay khi model sinh được vài khung đầu, qua
# synthesize_stream() có sẵn trong zerotts. Gradio không làm được việc này nên nó
# là route FastAPI riêng (xem __main__), chỉ app Android dùng; extension vBook vẫn
# đi đường cũ vì nó cần nguyên file.

import threading

from scipy.signal import firwin, lfilter, lfilter_zi

# Giới hạn job stream chạy cùng lúc, tách khỏi hàng đợi của Gradio. Vượt số này
# thì request chờ, không chen nhau làm chậm tất cả (RTF lên 1,1x khi 3 job song song).
_STREAM_SLOTS = threading.BoundedSemaphore(int(os.environ.get("ZEROTTS_STREAM_CONCURRENCY", str(N_CONCURRENCY))))
STREAM_MAX_FRAMES = int(os.environ.get("ZEROTTS_STREAM_MAX_FRAMES", "4"))


class _Decimator:
    """Hạ sample rate theo hệ số nguyên, giữ trạng thái bộ lọc giữa các mẩu.

    Lọc từng mẩu độc lập (resample_poly) sẽ để lại tiếng tách ở mỗi chỗ nối, vì
    mép mẩu bị coi như kề với số 0.
    """

    def __init__(self, factor: int):
        self.factor = factor
        self.phase = 0
        if factor > 1:
            self.taps = firwin(64 * factor + 1, 0.9 / factor)
            self.zi = lfilter_zi(self.taps, 1.0) * 0.0

    def __call__(self, x: np.ndarray) -> np.ndarray:
        if self.factor == 1:
            return x
        y, self.zi = lfilter(self.taps, 1.0, x, zi=self.zi)
        out = y[self.phase :: self.factor]
        self.phase = (self.phase - len(x)) % self.factor
        return out

    def flush(self) -> np.ndarray:
        """Xả phần đuôi còn nằm trong bộ lọc (độ trễ nhóm ~32 mẫu ở 48 kHz)."""
        if self.factor == 1:
            return np.zeros(0, dtype=np.float32)
        return self(np.zeros(len(self.taps) // 2, dtype=np.float32))


def _to_pcm16(x: np.ndarray) -> bytes:
    return np.clip(x * 32767.0, -32768, 32767).astype("<i2").tobytes()


def _clamp(params: dict, key: str, default, lo, hi, cast=float):
    """Giới hạn đúng khoảng của slider Gradio. Gradio tự chặn ở UI/API của nó;
    /stream thì không, nên không có dòng này là ai trong LAN cũng gửi được
    eoa_extra_frames hay max_chunk_sec khổng lồ để chiếm CPU."""
    try:
        v = cast(params.get(key, default))
    except (TypeError, ValueError):
        v = default
    if v != v:  # NaN
        v = default
    return max(lo, min(hi, v))


# Chỉ các rate chia hết 48 kHz với hệ số nhỏ. Không giới hạn thì rate=1 cho hệ số
# 48000, bộ lọc của _Decimator thành 3 triệu hệ số: một request là đủ chiếm CPU.
STREAM_RATES = {48000, 24000, 16000, 12000, 8000}

STREAM_SLOT_WAIT_SEC = float(os.environ.get("ZEROTTS_STREAM_SLOT_WAIT_SEC", "60"))


def synthesize_pcm_stream(params: dict, req_id: str):
    """Generator trả byte PCM s16le mono theo từng mẩu, ở sample rate yêu cầu."""
    text = str(params.get("text") or "").strip()
    voice = params.get("voice") or DEFAULT_VOICE
    if voice not in VOICES:
        voice = DEFAULT_VOICE
    rate = int(params.get("rate") or MP3_RATE)
    factor = SAMPLE_RATE // rate
    dec = _Decimator(factor)

    segments = _segments(
        text, _clamp(params, "max_chunk_sec", 15.0, 5.0, 25.0), bool(params.get("normalize_numbers", True))
    ) if text else []
    if not segments:
        # Cùng lý do với đường /synthesize: không trả số 0 tuyệt đối.
        n = int(SILENCE_SEC * rate)
        rng = np.random.default_rng(0)
        yield rng.integers(-16, 17, size=n, endpoint=False).astype("<i2").tobytes()
        print(f"[STR {req_id}] không có gì để đọc -> khoảng lặng", flush=True)
        return

    kw = dict(
        voice=voice,
        cfg_scale=_clamp(params, "cfg_scale", 1.0, 1.0, 4.0),
        audio_temperature=_clamp(params, "temperature", 0.8, 0.1, 1.5),
        audio_topk=_clamp(params, "top_k", 25, 1, 200, int),
        audio_topp=_clamp(params, "top_p", 0.95, 0.1, 1.0),
        audio_repetition_penalty=_clamp(params, "repetition_penalty", 1.2, 1.0, 2.0),
        eoa_extra_frames=_clamp(params, "eoa_extra_frames", 1, 0, 4, int),
    )
    # Cỡ mẩu: bắt đầu first_frames khung rồi nhân đôi tới max_frames (mỗi khung
    # 0,08s). Mặc định của thư viện là 1 -> 16; 16 khung = 1,28s về một cục, nên
    # client cần đệm hơn 1s mới không đứt. Mô phỏng với nhịp mẩu thật ở RTF ~0,93:
    # max 4 khung + đệm 0,4s phía app thì 0 lần đứt, max 16 thì 2 lần; RTF như nhau.
    first_frames = _clamp(params, "first_chunk_frames", 1, 1, 64, int)
    max_frames = max(first_frames, _clamp(params, "max_chunk_frames", STREAM_MAX_FRAMES, 1, 64, int))
    t_wait = time.perf_counter()
    # Không chờ vô hạn: hết slot quá lâu thì kết thúc luồng rỗng, client tự thử lại.
    if not _STREAM_SLOTS.acquire(timeout=STREAM_SLOT_WAIT_SEC):
        print(f"[STR {req_id}] hết slot sau {STREAM_SLOT_WAIT_SEC:.0f}s, bỏ request", flush=True)
        return
    t0 = time.perf_counter()
    first = None
    samples = 0
    try:
        for i, (segment, _gap_after) in enumerate(segments):
            if i:
                gap = dec(_pause(segments[i - 1][1]))
                samples += len(gap)
                yield _to_pcm16(gap)
            for chunk in tts.synthesize_stream(
                segment, first_chunk_frames=first_frames, max_chunk_frames=max_frames, **kw
            ):
                out = dec(np.asarray(chunk, dtype=np.float32).reshape(-1))
                if first is None:
                    first = time.perf_counter() - t0
                samples += len(out)
                yield _to_pcm16(out)
        tail = dec.flush()
        samples += len(tail)
        yield _to_pcm16(tail)
    finally:
        _STREAM_SLOTS.release()
        elapsed = time.perf_counter() - t0
        sec = samples / rate
        print(
            f"[STR {req_id}] {len(segments)} đoạn, {sec:.2f}s audio, chờ slot "
            f"{t0 - t_wait:.2f}s, tiếng đầu sau {first if first is not None else -1:.2f}s, "
            f"xong sau {elapsed:.2f}s (RTF {elapsed / max(sec, 1e-6):.2f}x)",
            flush=True,
        )


# Texts are the authors' own web-UI samples (webui/test_samples.txt in the
# ZeroTTS repo, MIT) — plain Vietnamese, code-switched English, numbers/dates,
# narration and a news read.
EXAMPLES = [
    ["Xin chào các bạn, mình là ZeroTTS.", "maichi"],
    ["Chào bạn! Hôm nay bạn khỏe không?", "hamy"],
    ["Chào John, anh khỏe không? Long time no see!", "tiendat"],
    [
        "Giảm giá 25% — nhưng chỉ khi bạn đặt 3/4 số lượng trước 17:00 hôm nay. "
        'Đây là chương trình "mua một tặng một" (có giới hạn), 100% thật, '
        "không phát sinh chi phí.",
        "quangminh",
    ],
    [
        "Anh Peter nói giảm 25% cho đơn hàng trên 3/4 triệu, xong deadline là "
        '5:00 p.m. hôm nay — deal này "hot" lắm đó, check it out ở link '
        "facebook.com/peter_shop nhé!",
        "giahuy",
    ],
    [
        "Ngày xưa, ở một ngôi làng nhỏ ven sông, có một ông lão đánh cá sống một "
        "mình trong túp lều tranh. Mỗi sáng, khi sương còn giăng kín mặt nước, "
        "ông lại chèo thuyền ra khơi, thả lưới rồi kiên nhẫn chờ đợi.",
        "huuduc",
    ],
    [
        "Theo thông báo của OpenAI, từ tuần tới, người dùng miễn phí và gói Go có "
        "thể trò chuyện văn bản thoải mái với ChatGPT. Tuy nhiên, việc tạo hình "
        "ảnh, tải lên tệp và sử dụng công cụ giọng nói trong chatbot vẫn sẽ bị "
        "hạn chế.",
        "baotrang",
    ],
]

CSS = """
#col-container { max-width: 1100px; margin: 0 auto; }
.dark .gradio-container { color: var(--body-text-color); }
"""

# Gradio 6 moved theme/css off the Blocks constructor and onto launch().
with gr.Blocks(title="ZeroTTS — Vietnamese TTS") as demo:
    with gr.Column(elem_id="col-container"):
        gr.Markdown(
            """
# ZeroTTS — Vietnamese text-to-speech

A 202M-parameter ONNX model that reads Vietnamese (and the English words that
show up inside it) with 1.03% WER — about 4x fewer word errors than the next
open Vietnamese system — and runs faster than real time on a plain CPU.

[Model](https://huggingface.co/zeroweight-ai/ZeroTTS) ·
[GitHub](https://github.com/zeroweight-ai/ZeroTTS) ·
[Benchmark](https://huggingface.co/datasets/zeroweight-ai/ZeroBench-TTS) ·
[Blog](https://zeroweight.ai/blog/zero-tts)
"""
        )

        with gr.Row():
            with gr.Column(scale=3):
                text = gr.Textbox(
                    label="Text",
                    value=DEFAULT_TEXT,
                    lines=6,
                    max_lines=16,
                    placeholder="Nhập văn bản tiếng Việt…",
                    info=f"Vietnamese, up to {MAX_TEXT_CHARS} characters. "
                    "Dates, times and numbers are read correctly as written.",
                )
                run = gr.Button("Generate speech", variant="primary")
            with gr.Column(scale=2):
                voice = gr.Dropdown(
                    choices=VOICE_CHOICES,
                    value=DEFAULT_VOICE,
                    label="Voice",
                    info="Eight preset voices ship with the weights.",
                )
                preview = gr.Audio(
                    label="Voice preview",
                    value=voice_preview(DEFAULT_VOICE),
                    interactive=False,
                )

        # format="mp3" là chỗ DUY NHẤT lệch khỏi bản app.py gốc trên HF Space.
        # Mặc định Gradio phục vụ WAV thô 48 kHz, ~350 KB cho một câu. vBook tải
        # về rồi giữ dưới dạng chuỗi base64; với payload cỡ đó thì phát được vài
        # câu là tắt tiếng, trong khi Google TTS (MP3 ~40 KB) chạy bình thường
        # trên cùng app cùng chương. MP3 nhỏ hơn khoảng 12 lần.
        # Cần ffmpeg trong image thì pydub mới encode được — xem Dockerfile.
        audio_out = gr.Audio(label="Output", type="filepath", autoplay=False)
        status = gr.Textbox(label="Run details", interactive=False, lines=1)

        with gr.Accordion("Advanced settings", open=False):
            with gr.Row():
                cfg_scale = gr.Slider(
                    1.0, 4.0, value=1.0, step=0.1,
                    label="CFG scale (voice guidance)",
                    info="1.0 = off. Above 1.0 pushes harder toward the voice "
                         "identity at roughly 2x the cost per frame.",
                )
                temperature = gr.Slider(0.1, 1.5, value=0.8, step=0.05, label="Temperature")
            with gr.Row():
                top_k = gr.Slider(1, 200, value=25, step=1, label="Top-k")
                top_p = gr.Slider(0.1, 1.0, value=0.95, step=0.01, label="Top-p")
            with gr.Row():
                repetition_penalty = gr.Slider(
                    1.0, 2.0, value=1.2, step=0.05, label="Repetition penalty",
                    info="1.2 is the benchmarked default; 1.0 raises WER.",
                )
                eoa_extra_frames = gr.Slider(
                    0, 4, value=1, step=1, label="Tail frames after stop",
                    info="Frames kept past the stop signal (0.08s each).",
                )
            with gr.Row():
                normalize_numbers = gr.Checkbox(
                    value=True, label="Expand Vietnamese numbers, dates and acronyms",
                )
                max_chunk_sec = gr.Slider(
                    5, 25, value=15, step=1, label="Max segment length (seconds)",
                )

        INPUTS = [
            text, voice, cfg_scale, temperature, top_k, top_p,
            repetition_penalty, eoa_extra_frames, normalize_numbers, max_chunk_sec,
        ]

        gr.Examples(
            examples=EXAMPLES,
            inputs=[text, voice],
            outputs=[audio_out, status],
            fn=synthesize,
            cache_examples=True,
            cache_mode="lazy",
            label="Examples (from the ZeroTTS repo's own sample texts)",
        )

        gr.Markdown(
            "Voice cloning from your own reference audio is **not** part of this "
            "release — the voice encoder is unpublished, so the eight preset "
            "voices above are the only speakers available. "
            "Please disclose synthetic speech as synthetic."
        )

    voice.change(fn=voice_preview, inputs=voice, outputs=preview, api_name="voice_preview")
    gr.on(
        triggers=[run.click, text.submit],
        fn=synthesize,
        inputs=INPUTS,
        outputs=[audio_out, status],
        api_name="synthesize",
        concurrency_limit=N_CONCURRENCY,
    )

if __name__ == "__main__":
    # Mount lên FastAPI của mình thay vì demo.launch(), chỉ để cài được middleware
    # ghi TỪNG request HTTP — gồm cả lượt tải /gradio_api/file=..., thứ mà log
    # trong hàm synthesize không thấy. Cần biết app có quay lại lấy audio không.
    import inspect

    import uvicorn
    from fastapi import FastAPI

    fastapi_app = FastAPI()

    # Nhật ký chẩn đoán từ app Android (android/.../Diag.kt). Mỗi sự kiện in ra
    # stdout (`docker logs zerotts | grep DIAG`) và nối vào file trên volume để
    # sống qua restart. Không bao giờ ném lỗi ra client: log hỏng không được
    # làm app đọc truyện hỏng theo.
    from fastapi import Request
    from fastapi.responses import PlainTextResponse

    _DIAG_FILE = os.path.join(os.environ.get("HF_HOME", "/tmp"), "diag.log")
    _DIAG_MAX_BYTES = 5 * 1024 * 1024

    @fastapi_app.post("/diag")
    async def _diag_post(request: Request):
        try:
            raw = await request.body()
            if len(raw) > 512 * 1024:
                return {"ok": False, "error": "quá lớn"}
            import json as _json

            data = _json.loads(raw)
            head = (
                f"sid={str(data.get('session', '?'))[:12]} "
                f"dev={str(data.get('device', '?'))[:40]!r} "
                f"sdk={data.get('sdk', '?')} app={data.get('app', '?')}"
            )
            lines = []
            for ev in (data.get("events") or [])[:2000]:
                ts = time.strftime("%H:%M:%S", time.localtime(float(ev.get("t", 0)) / 1000))
                msg = str(ev.get("msg", "")).replace("\n", "\n    ")
                lines.append(f"[DIAG {head}] {ts} {ev.get('lvl', '?')} {ev.get('tag', '?')}: {msg}")
            for line in lines:
                print(line, flush=True)
            if lines:
                try:
                    if os.path.exists(_DIAG_FILE) and os.path.getsize(_DIAG_FILE) > _DIAG_MAX_BYTES:
                        os.replace(_DIAG_FILE, _DIAG_FILE + ".old")
                    with open(_DIAG_FILE, "a", encoding="utf-8") as f:
                        f.write("\n".join(lines) + "\n")
                except OSError as e:
                    print(f"[DIAG] không ghi được file: {e}", flush=True)
            return {"ok": True, "received": len(lines)}
        except Exception as e:  # noqa: BLE001
            print(f"[DIAG] body lỗi: {e!r}", flush=True)
            return {"ok": False}

    # Bản cập nhật app Android. `./gradlew publishUpdate` (android/) ghi zerotts.apk
    # và latest.json vào backend/releases, thư mục này mount vào /releases. App đọc
    # latest.json lúc mở và lúc engine rảnh, thấy versionCode lớn hơn thì tự tải, so
    # sha256 rồi cài. Android chỉ cho cài đè APK cùng khoá ký, nên một APK lạ trong
    # LAN không thay được app.
    from fastapi.responses import FileResponse, JSONResponse

    _RELEASE_DIR = os.environ.get("ZEROTTS_RELEASE_DIR", "/releases")

    @fastapi_app.get("/app/latest.json")
    async def _app_latest():
        try:
            with open(os.path.join(_RELEASE_DIR, "latest.json"), encoding="utf-8") as f:
                import json as _json

                data = _json.load(f)
        except (OSError, ValueError):
            return JSONResponse({"error": "chưa có bản phát hành"}, status_code=404)
        return JSONResponse(data, headers={"Cache-Control": "no-cache"})

    @fastapi_app.get("/app/zerotts.apk")
    async def _app_apk():
        path = os.path.join(_RELEASE_DIR, "zerotts.apk")
        if not os.path.isfile(path):
            return JSONResponse({"error": "chưa có bản phát hành"}, status_code=404)
        return FileResponse(
            path,
            media_type="application/vnd.android.package-archive",
            headers={"Cache-Control": "no-cache"},
        )

    @fastapi_app.get("/diag", response_class=PlainTextResponse)
    async def _diag_get(n: int = 300):
        """200 dòng log gần nhất, mở bằng trình duyệt cho tiện."""
        try:
            with open(_DIAG_FILE, encoding="utf-8") as f:
                return "".join(f.readlines()[-max(1, min(n, 5000)):])
        except OSError:
            return "(chưa có log nào)"

    from fastapi.responses import JSONResponse, StreamingResponse

    # App riêng cho /stream, KHÔNG qua hai middleware @fastapi_app.middleware("http")
    # bên dưới. Chúng là BaseHTTPMiddleware: client ngắt giữa chừng thì response bên
    # trong kẹt mãi ở send() vào memory stream không ai đọc, generator không bao giờ
    # được đóng và slot tổng hợp bị giữ vĩnh viễn. Đo được: ngắt 4 stream, 2 slot kẹt.
    stream_app = FastAPI()

    @stream_app.post("/stream")
    async def _stream(request: Request):
        """PCM s16le mono, chunked. Body JSON cùng tên tham số với /synthesize,
        thêm "rate" (mặc định ZEROTTS_MP3_RATE, phải chia hết 48000)."""
        try:
            params = await request.json()
        except Exception:  # noqa: BLE001
            return JSONResponse({"error": "body phải là JSON"}, status_code=400)
        if not isinstance(params, dict):
            return JSONResponse({"error": "body phải là JSON object"}, status_code=400)
        text = str(params.get("text") or "")
        if len(text) > MAX_TEXT_CHARS:
            return JSONResponse({"error": f"quá dài ({len(text)} > {MAX_TEXT_CHARS})"}, status_code=413)
        try:
            rate = int(params.get("rate") or MP3_RATE)
        except (TypeError, ValueError):
            rate = -1
        if rate not in STREAM_RATES:
            return JSONResponse({"error": f"rate phải là một trong {sorted(STREAM_RATES)}"}, status_code=400)
        req_id = f"{time.time():.3f}"
        ua = (request.headers.get("user-agent") or "-")[:60]
        # Nội dung truyện chỉ vào log khi bật ZEROTTS_LOG_TEXT=1 (để tra lỗi đọc), và cắt ngắn.
        shown = f" text={text[:80]!r}" if LOG_TEXT else ""
        print(f"[STR {req_id}] ext=v{request.headers.get('x-zerotts-ext', '-')} ua={ua!r} len={len(text)}{shown}", flush=True)
        from starlette.concurrency import run_in_threadpool

        async def body():
            # Không đưa thẳng generator đồng bộ cho StreamingResponse: khi client ngắt
            # (vBook bỏ qua câu), Starlette bỏ dở mà không đóng nó, finally không chạy
            # và slot bị giữ mãi. Đo được: ngắt 4 stream thì 3 slot kẹt, request sau
            # treo vô hạn. Ở đây tự đóng: CancelledError rơi vào chỗ await, rồi
            # gen.close() chạy finally (trả slot). Lúc đó next() trong thread đã xong
            # vì anyio không bỏ ngang thread, nên close() không đụng generator đang chạy.
            gen = synthesize_pcm_stream(params, req_id)
            try:
                while True:
                    chunk = await run_in_threadpool(next, gen, None)
                    if chunk is None:
                        break
                    yield chunk
            finally:
                gen.close()

        return StreamingResponse(
            body(),
            media_type="application/octet-stream",
            headers={
                "X-Sample-Rate": str(rate),
                # Báo proxy (cloudflared, nginx) đừng gom luồng lại rồi mới gửi.
                "Cache-Control": "no-cache, no-transform",
                "X-Accel-Buffering": "no",
            },
        )

    @fastapi_app.middleware("http")
    async def _log_http(request, call_next):
        t0 = time.time()
        response = await call_next(request)
        path = request.url.path
        if len(path) > 70:
            path = path[:34] + "…" + path[-34:]
        print(
            f"[HTTP] {request.method:4} {path} -> {response.status_code} "
            f"{time.time() - t0:.2f}s",
            flush=True,
        )
        return response

    # Gradio chỉ nạp app.api_info khi có ai GET "/" hoặc "/gradio_api/info".
    # demo.launch() tự làm việc đó lúc khởi động, mount_gradio_app thì không.
    # Thiếu nó, POST /gradio_api/call/v2/<api> ném TypeError -> HTTP 500 cho tới
    # khi có người mở Web UI. App Android và extension vBook chỉ gọi v2, nên sau
    # mỗi lần container restart là mất tiếng. Gọi đúng route /info (không tự dựng
    # api_info) để trang "Use via API" vẫn đủ code snippet. Kiểm tra mỗi request
    # chứ không dùng cờ một lần, để tự lành nếu Gradio xoá cache.
    import asyncio

    import httpx
    from starlette.routing import Mount

    _gradio = {}
    _api_info_lock = asyncio.Lock()

    @fastapi_app.middleware("http")
    async def _ensure_api_info(request, call_next):
        g = _gradio.get("app")
        if (
            g is not None
            and "/gradio_api/call/v2/" in request.url.path
            and getattr(g, "api_info", "") is None
        ):
            async with _api_info_lock:
                if g.api_info is None:
                    try:
                        async with httpx.AsyncClient(
                            transport=httpx.ASGITransport(app=g),
                            base_url=str(request.base_url).rstrip("/"),
                        ) as c:
                            r = await c.get("/gradio_api/info")
                        print(f"[HTTP] nạp api_info cho v2 -> {r.status_code}", flush=True)
                    except Exception as e:  # noqa: BLE001
                        print(f"[HTTP] nạp api_info lỗi: {e!r}", flush=True)
        return await call_next(request)

    _queued = demo.queue(default_concurrency_limit=N_CONCURRENCY)
    _kw = {}
    if "css" in inspect.signature(gr.mount_gradio_app).parameters:
        _kw["css"] = CSS
    mounted = gr.mount_gradio_app(fastapi_app, _queued, path="/", **_kw)
    _gradio["app"] = next(
        (r.app for r in mounted.routes if isinstance(r, Mount) and hasattr(r.app, "api_info")),
        None,
    )
    if _gradio["app"] is None:
        print("[HTTP] CẢNH BÁO: không tìm thấy app Gradio đã mount, v2 có thể trả 500", flush=True)
    async def root_app(scope, receive, send):
        if scope["type"] == "http" and scope["path"] == "/stream":
            t0 = time.time()
            status = {}

            async def _send(msg):
                if msg["type"] == "http.response.start":
                    status["code"] = msg["status"]
                await send(msg)

            try:
                await stream_app(scope, receive, _send)
            finally:
                print(
                    f"[HTTP] {scope['method']:4} /stream -> {status.get('code', '?')} "
                    f"(kết thúc sau {time.time() - t0:.2f}s)",
                    flush=True,
                )
            return
        await mounted(scope, receive, send)

    uvicorn.run(
        root_app,
        host=os.environ.get("GRADIO_SERVER_NAME", "127.0.0.1"),
        port=int(os.environ.get("GRADIO_SERVER_PORT", "7860")),
        log_level="warning",
    )
