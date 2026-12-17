"""Anti-hallucination, anti-VAD-drop, multi-worker RTX 4090 Whisper CLI.

Supports:
- Automatic loading of locally cached Systran/faster-whisper-large-v3 (CUDA FP16).
- Optional offline audio enhancement via audio_enhance.py (--keep-enhanced to save WAV).
- Smart VAD fallback (--vad-mode auto|on|off): automatically reruns with
  vad_filter=False, no_speech_threshold=0.85, condition_on_previous_text=False,
  and repetition_penalty=1.08 if speech rate < 1.5 chars/s or gap > 180 s.
- Silence hallucination cleaner with full JSON provenance of removed segments.
- Multi-process GPU concurrency (--workers N) for batching long lectures on 16 GB VRAM.
- Outputs .txt, .json, and _obsidian_draft.md.
"""

from __future__ import annotations

import argparse
import concurrent.futures
import json
import multiprocessing
import os
import re
import sys
import time
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Any, Literal

import numpy as np

from audio_enhance import (
    TARGET_SAMPLE_RATE,
    EnhanceConfig,
    EnhanceStats,
    enhance_audio,
    load_audio_16k_mono,
    save_wav_16k,
)

DEFAULT_MODEL_ID = "Systran/faster-whisper-large-v3"
AUDIO_EXTENSIONS = {".wav", ".m4a", ".mp3", ".flac", ".ogg", ".aac", ".opus"}
PROMPTS_DIR = Path(__file__).resolve().parent / "prompts"

VadMode = Literal["auto", "on", "off"]

# Patterns evaluated against punctuation-stripped normalized text (case-insensitive).
HALLUCINATION_PATTERNS: list[tuple[str, re.Pattern[str]]] = [
    ("subscribe_like_share", re.compile(r"请?不吝点赞|点赞.*订阅|订阅.*点赞|订阅.*转发|转发.*打赏|一键三连")),
    ("subscribe_prompt", re.compile(r"请?订阅(我的)?频道|欢迎订阅|感谢订阅|别忘了订阅|喜欢请订阅")),
    ("thanks_watching", re.compile(r"感谢(您的)?收看|谢谢收看|感谢观看|谢谢观看|下期再见|我们下期见")),
    ("subtitle_volunteer", re.compile(r"(中文)?字幕志愿者|字幕组|字幕提供|字幕制作|amara\.org|优优独播剧场")),
    ("known_zh_silence_phrase", re.compile(r"李宗盛|法定人[数數]不足|[響响][鐘钟]|明镜与点点|明鏡與點點")),
    ("english_outro", re.compile(r"^(thanks|thankyou)forwatching|pleasesubscribe|likeandsubscribe$")),
]

# Detect short phrase repeated >= 5 times consecutively within one segment.
_REPEAT_PHRASE_RE = re.compile(r"(.{2,14}?)\1{4,}")
_STRIP_PUNCT_RE = re.compile(r"[\s\W_]+", re.UNICODE)


def register_windows_cuda_dlls() -> list[Path]:
    """Register nvidia-cublas / nvidia-cudnn bin directories on Windows if installed."""
    added: list[Path] = []
    if sys.platform != "win32":
        return added

    candidate_roots: list[Path] = []
    for p in sys.path:
        if p:
            candidate_roots.append(Path(p))
    candidate_roots.append(Path(sys.prefix) / "Lib" / "site-packages")

    seen: set[Path] = set()
    for root in candidate_roots:
        for pkg in ("cublas", "cudnn"):
            bin_dir = (root / "nvidia" / pkg / "bin").resolve()
            if bin_dir.is_dir() and bin_dir not in seen:
                seen.add(bin_dir)
                try:
                    os.add_dll_directory(str(bin_dir))
                except OSError:
                    pass
                current_path = os.environ.get("PATH", "")
                if str(bin_dir) not in current_path:
                    os.environ["PATH"] = f"{bin_dir}{os.pathsep}{current_path}"
                added.append(bin_dir)
    return added


def resolve_model_source(model_name_or_path: str) -> tuple[str, bool]:
    """Resolve local HuggingFace snapshot if cached so offline loading requires no network.

    Returns (model_source, local_files_only).
    """
    explicit = Path(model_name_or_path)
    if explicit.exists():
        return str(explicit), True

    hub_candidates: list[Path] = []
    if os.environ.get("HF_HUB_CACHE"):
        hub_candidates.append(Path(os.environ["HF_HUB_CACHE"]))
    if os.environ.get("HF_HOME"):
        hub_candidates.append(Path(os.environ["HF_HOME"]) / "hub")
    hub_candidates.append(Path.home() / ".cache" / "huggingface" / "hub")

    repo_folder = "models--" + model_name_or_path.replace("/", "--")
    for hub_dir in hub_candidates:
        snapshots_dir = hub_dir / repo_folder / "snapshots"
        if snapshots_dir.is_dir():
            snapshots = sorted(
                [p for p in snapshots_dir.iterdir() if p.is_dir() and (p / "model.bin").is_file()],
                key=lambda p: p.stat().st_mtime,
                reverse=True,
            )
            if snapshots:
                return str(snapshots[0]), True

    return model_name_or_path, False


def format_timestamp(seconds: float, use_hours: bool) -> str:
    """Format seconds as [MM:SS] or [HH:MM:SS]."""
    total = max(0, int(round(seconds)))
    hrs, rem = divmod(total, 3600)
    mins, secs = divmod(rem, 60)
    if use_hours or hrs > 0:
        return f"[{hrs:02d}:{mins:02d}:{secs:02d}]"
    return f"[{mins:02d}:{secs:02d}]"


def format_duration_hms(seconds: float) -> str:
    """Format duration as HH:MM:SS."""
    total = max(0, int(round(seconds)))
    hrs, rem = divmod(total, 3600)
    mins, secs = divmod(rem, 60)
    return f"{hrs:02d}:{mins:02d}:{secs:02d}"


def normalize_for_hallucination_check(text: str) -> str:
    """Strip whitespace and punctuation for robust regex matching."""
    return _STRIP_PUNCT_RE.sub("", text).lower()


def match_hallucination_reason(text: str) -> str | None:
    """Return matching hallucination category name if text is a known Whisper hallucination."""
    stripped = text.strip()
    if not stripped:
        return "empty"

    norm = normalize_for_hallucination_check(stripped)
    if not norm:
        return "punctuation_only"

    for name, pattern in HALLUCINATION_PATTERNS:
        if pattern.search(norm):
            # Only drop if the segment is predominantly the hallucination (short or boilerplate).
            if len(norm) <= 45 or name in {"subscribe_like_share", "subtitle_volunteer", "known_zh_silence_phrase"}:
                return name

    # Check if the entire normalized segment is a pure repetition loop.
    m = _REPEAT_PHRASE_RE.fullmatch(norm)
    if m:
        return "pure_repetition_loop"

    return None


def trim_tail_repetition(text: str) -> tuple[str, bool]:
    """Collapse runaway phrase repetition (>= 5 consecutive repeats) inside an otherwise valid segment."""
    def _repl(match: re.Match[str]) -> str:
        return match.group(1) * 2

    cleaned, count = _REPEAT_PHRASE_RE.subn(_repl, text)
    return cleaned.strip(), count > 0


@dataclass
class FilteredSegment:
    start: float
    end: float
    raw_text: str
    reason: str


def clean_segments(
    raw_segments: list[dict[str, Any]],
) -> tuple[list[dict[str, Any]], list[FilteredSegment]]:
    """Filter Whisper silence hallucinations and runaway repetitions while preserving provenance."""
    kept: list[dict[str, Any]] = []
    filtered: list[FilteredSegment] = []

    for seg in raw_segments:
        start = round(float(seg["start"]), 3)
        end = round(float(seg["end"]), 3)
        raw_text = str(seg["text"]).strip()

        reason = match_hallucination_reason(raw_text)
        if reason is not None:
            filtered.append(FilteredSegment(start=start, end=end, raw_text=raw_text, reason=reason))
            continue

        trimmed_text, was_trimmed = trim_tail_repetition(raw_text)
        if was_trimmed and not trimmed_text:
            filtered.append(FilteredSegment(start=start, end=end, raw_text=raw_text, reason="repetition_trimmed_empty"))
            continue

        if was_trimmed:
            filtered.append(
                FilteredSegment(
                    start=start,
                    end=end,
                    raw_text=raw_text,
                    reason="repetition_collapsed_inline",
                )
            )

        kept.append({"start": start, "end": end, "text": trimmed_text})

    return kept, filtered


def compute_segment_metrics(segments: list[dict[str, Any]], duration_sec: float) -> tuple[int, float, float]:
    """Compute (effective_char_count, chars_per_sec, max_gap_sec) for VAD fallback checks."""
    effective_chars = sum(len(normalize_for_hallucination_check(s["text"])) for s in segments)
    chars_per_sec = effective_chars / max(duration_sec, 1e-6)

    if not segments:
        return effective_chars, chars_per_sec, duration_sec

    max_gap = max(0.0, float(segments[0]["start"]))
    prev_end = float(segments[0]["end"])
    for seg in segments[1:]:
        gap = max(0.0, float(seg["start"]) - prev_end)
        if gap > max_gap:
            max_gap = gap
        prev_end = max(prev_end, float(seg["end"]))

    tail_gap = max(0.0, duration_sec - prev_end)
    max_gap = max(max_gap, tail_gap)
    return effective_chars, chars_per_sec, max_gap


def should_fallback_without_vad(
    duration_sec: float,
    effective_chars: int,
    max_gap_sec: float,
    min_chars_per_sec: float = 1.5,
    max_gap_threshold_sec: float = 180.0,
) -> tuple[bool, str]:
    """Decide whether auto-VAD missed substantial classroom speech."""
    if duration_sec < 10.0:
        return False, ""

    chars_per_sec = effective_chars / max(duration_sec, 1e-6)
    reasons: list[str] = []
    if chars_per_sec < min_chars_per_sec:
        reasons.append(f"low_speech_rate({chars_per_sec:.2f} chars/s < {min_chars_per_sec})")
    if max_gap_sec > max_gap_threshold_sec:
        reasons.append(f"long_silence_gap({max_gap_sec:.1f}s > {max_gap_threshold_sec}s)")

    if reasons:
        return True, "; ".join(reasons)
    return False, ""


def load_prompt_text(prompt_name: str, prompt_file: Path | None) -> str | None:
    """Resolve initial_prompt string from custom file or built-in prompts directory."""
    if prompt_file is not None:
        if not prompt_file.is_file():
            raise FileNotFoundError(f"Prompt file not found: {prompt_file}")
        text = prompt_file.read_text(encoding="utf-8").strip()
        return text or None

    if prompt_name == "none":
        return None

    candidate = PROMPTS_DIR / f"{prompt_name}.txt"
    if not candidate.is_file():
        raise FileNotFoundError(f"Built-in prompt '{prompt_name}' not found at {candidate}")
    text = candidate.read_text(encoding="utf-8").strip()
    return text or None


def collect_audio_files(input_path: Path, include_clean: bool = False) -> list[Path]:
    """Collect target audio files from a single file or directory."""
    if input_path.is_file():
        return [input_path]
    if not input_path.is_dir():
        raise FileNotFoundError(f"Input path does not exist: {input_path}")

    all_files = sorted(
        p
        for p in input_path.iterdir()
        if p.is_file()
        and p.suffix.lower() in AUDIO_EXTENSIONS
        and not p.name.endswith(".part")
        and not p.stem.endswith("_enhanced")
    )

    if include_clean:
        return all_files

    # When dual-track recordings exist in one folder, skip *_clean_listen if *_asr_raw exists.
    raw_prefixes = {
        p.stem[: -len("_asr_raw")] for p in all_files if p.stem.endswith("_asr_raw")
    }
    selected: list[Path] = []
    for p in all_files:
        if p.stem.endswith("_clean_listen"):
            prefix = p.stem[: -len("_clean_listen")]
            if prefix in raw_prefixes:
                continue
        selected.append(p)
    return selected


def _run_whisper_pass(
    model: Any,
    audio_input: np.ndarray,
    language: str | None,
    initial_prompt: str | None,
    beam_size: int,
    use_vad: bool,
) -> tuple[list[dict[str, Any]], str]:
    """Execute one faster-whisper transcribe pass and materialize segments."""
    kwargs: dict[str, Any] = {
        "language": language,
        "initial_prompt": initial_prompt,
        "beam_size": beam_size,
        "vad_filter": use_vad,
        "condition_on_previous_text": False,
        "repetition_penalty": 1.05,
    }
    if use_vad:
        kwargs["vad_parameters"] = {
            "min_silence_duration_ms": 500,
            "speech_pad_ms": 300,
        }
    else:
        kwargs["no_speech_threshold"] = 0.85
        kwargs["repetition_penalty"] = 1.08

    segments_iter, info = model.transcribe(audio_input, **kwargs)
    raw_segments = [
        {"start": float(seg.start), "end": float(seg.end), "text": str(seg.text)}
        for seg in segments_iter
    ]
    detected_lang = str(getattr(info, "language", language or "zh"))
    return raw_segments, detected_lang


def _build_txt_output(segments: list[dict[str, Any]], duration_sec: float) -> str:
    use_hours = duration_sec >= 3600.0
    lines = [f"{format_timestamp(s['start'], use_hours)} {s['text']}" for s in segments]
    return "\n".join(lines) + ("\n" if lines else "")


def _build_obsidian_draft(metadata: dict[str, Any]) -> str:
    """Create a ready-to-paste Obsidian markdown draft skeleton."""
    src_name = Path(metadata["source_file"]).name
    use_hours = metadata["duration_sec"] >= 3600.0
    lines = [
        f"## 课堂录音整理：{Path(src_name).stem}",
        "",
        "> [!info] 录音源文件信息",
        f"> - 源文件：`{src_name}`",
        f"> - 时长：`{metadata['duration_hms']}`（{metadata['duration_sec']:.1f}秒）",
        f"> - 有效字数：{metadata['effective_char_count']}字（平均{metadata['chars_per_sec']:.2f}字/秒）",
        f"> - 转录参数：`{metadata['model']}`，VAD模式 `{metadata['vad_mode']}`（实际启用VAD：{metadata['vad_filter_used']}）",
        "",
        "### 核心内容摘要（待补充）",
        "",
        "- 知识点一：",
        "- 知识点二：",
        "- 作业与考试提醒：",
        "",
        "### 术语听辨核查表（待补充）",
        "",
        "| 时间戳 | 原始转写 | 核正内容 | 备注 |",
        "|---|---|---|---|",
        "| `[00:00]` |  |  |  |",
        "",
        "> [!abstract]- 课堂录音完整时间轴实录",
    ]
    if metadata["segments"]:
        for seg in metadata["segments"]:
            ts = format_timestamp(seg["start"], use_hours)
            lines.append(f"> - `{ts}` {seg['text']}")
    else:
        lines.append("> 暂无有效语音段落。")
    lines.append("")
    return "\n".join(lines)


def create_whisper_model(
    model_name: str,
    device: str,
    compute_type: str,
    allow_download: bool,
) -> tuple[Any, str, str, str]:
    """Initialize faster-whisper WhisperModel with local cache preference."""
    register_windows_cuda_dlls()
    from faster_whisper import WhisperModel

    resolved_model, is_local = resolve_model_source(model_name)
    local_only = is_local and not allow_download

    target_device = device
    target_compute = compute_type
    if target_device == "auto":
        # Probe CUDA availability safely via ctranslate2.
        import ctranslate2

        cuda_count = ctranslate2.get_cuda_device_count()
        if cuda_count > 0:
            target_device = "cuda"
            if target_compute == "auto":
                target_compute = "float16"
        else:
            target_device = "cpu"
            if target_compute == "auto":
                target_compute = "int8"
    elif target_compute == "auto":
        target_compute = "float16" if target_device == "cuda" else "int8"

    model = WhisperModel(
        resolved_model,
        device=target_device,
        compute_type=target_compute,
        local_files_only=local_only,
    )
    return model, resolved_model, target_device, target_compute


def transcribe_single_file(
    audio_path: Path,
    output_dir: Path,
    model: Any,
    model_label: str,
    device: str,
    compute_type: str,
    vad_mode: VadMode = "auto",
    language: str | None = "zh",
    initial_prompt: str | None = None,
    beam_size: int = 5,
    enhance: bool = True,
    keep_enhanced: bool = False,
    enhance_config: EnhanceConfig | None = None,
    skip_existing: bool = False,
) -> dict[str, Any]:
    """Enhance (optional) and transcribe one audio file, writing .txt, .json, and _obsidian_draft.md."""
    output_dir.mkdir(parents=True, exist_ok=True)
    stem = audio_path.stem
    txt_path = output_dir / f"{stem}.txt"
    json_path = output_dir / f"{stem}.json"
    md_path = output_dir / f"{stem}_obsidian_draft.md"

    if skip_existing and txt_path.is_file() and json_path.is_file() and txt_path.stat().st_size > 0 and json_path.stat().st_size > 0:
        return {
            "file": audio_path.name,
            "skipped": True,
            "txt_path": str(txt_path),
            "json_path": str(json_path),
        }

    t0 = time.perf_counter()
    audio = load_audio_16k_mono(audio_path, target_sr=TARGET_SAMPLE_RATE)
    duration_sec = round(float(audio.size / TARGET_SAMPLE_RATE), 3)

    enhance_stats: EnhanceStats | None = None
    if enhance:
        cfg = enhance_config or EnhanceConfig(enable_denoise=False)
        audio_for_asr, enhance_stats = enhance_audio(audio, cfg)
        if keep_enhanced:
            enhanced_wav_path = output_dir / f"{stem}_enhanced.wav"
            save_wav_16k(enhanced_wav_path, audio_for_asr, sr=TARGET_SAMPLE_RATE)
    else:
        audio_for_asr = audio

    vad_fallback_triggered = False
    vad_fallback_reason = ""

    if vad_mode == "off":
        raw_segs, detected_lang = _run_whisper_pass(
            model, audio_for_asr, language, initial_prompt, beam_size, use_vad=False
        )
        segments, filtered = clean_segments(raw_segs)
        vad_filter_used = False
    elif vad_mode == "on":
        raw_segs, detected_lang = _run_whisper_pass(
            model, audio_for_asr, language, initial_prompt, beam_size, use_vad=True
        )
        segments, filtered = clean_segments(raw_segs)
        vad_filter_used = True
    else:
        # Auto mode: try VAD first, then check speech rate and silence gaps.
        raw_vad, detected_lang = _run_whisper_pass(
            model, audio_for_asr, language, initial_prompt, beam_size, use_vad=True
        )
        segs_vad, filt_vad = clean_segments(raw_vad)
        eff_vad, _, gap_vad = compute_segment_metrics(segs_vad, duration_sec)
        trigger, reason = should_fallback_without_vad(duration_sec, eff_vad, gap_vad)

        if trigger:
            vad_fallback_triggered = True
            vad_fallback_reason = reason
            raw_novad, detected_lang_novad = _run_whisper_pass(
                model, audio_for_asr, language, initial_prompt, beam_size, use_vad=False
            )
            segs_novad, filt_novad = clean_segments(raw_novad)
            eff_novad, _, _ = compute_segment_metrics(segs_novad, duration_sec)
            if eff_novad >= eff_vad:
                segments, filtered = segs_novad, filt_novad
                detected_lang = detected_lang_novad
                vad_filter_used = False
            else:
                segments, filtered = segs_vad, filt_vad
                vad_filter_used = True
        else:
            segments, filtered = segs_vad, filt_vad
            vad_filter_used = True

    eff_chars, chars_per_sec, max_gap_sec = compute_segment_metrics(segments, duration_sec)
    elapsed_sec = round(time.perf_counter() - t0, 3)

    metadata: dict[str, Any] = {
        "source_file": str(audio_path),
        "duration_sec": duration_sec,
        "duration_hms": format_duration_hms(duration_sec),
        "language": detected_lang,
        "model": model_label,
        "device": device,
        "compute_type": compute_type,
        "vad_mode": vad_mode,
        "vad_filter_used": vad_filter_used,
        "vad_fallback_triggered": vad_fallback_triggered,
        "vad_fallback_reason": vad_fallback_reason,
        "enhanced": enhance,
        "enhance_stats": asdict(enhance_stats) if enhance_stats else None,
        "segment_count": len(segments),
        "effective_char_count": eff_chars,
        "chars_per_sec": round(chars_per_sec, 3),
        "max_gap_sec": round(max_gap_sec, 3),
        "elapsed_sec": elapsed_sec,
        "filtered_hallucination_count": len(filtered),
        "filtered_hallucinations": [asdict(f) for f in filtered],
        "segments": segments,
    }

    txt_path.write_text(_build_txt_output(segments, duration_sec), encoding="utf-8")
    json_path.write_text(json.dumps(metadata, ensure_ascii=False, indent=2), encoding="utf-8")
    md_path.write_text(_build_obsidian_draft(metadata), encoding="utf-8")

    return {
        "file": audio_path.name,
        "skipped": False,
        "duration_hms": metadata["duration_hms"],
        "chars": eff_chars,
        "chars_per_sec": metadata["chars_per_sec"],
        "segments": len(segments),
        "filtered": len(filtered),
        "vad_fallback": vad_fallback_triggered,
        "elapsed_sec": elapsed_sec,
        "txt_path": str(txt_path),
        "json_path": str(json_path),
        "md_path": str(md_path),
    }


# Worker globals for multi-process GPU batching.
_WORKER_STATE: dict[str, Any] = {}


def _init_worker(worker_cfg: dict[str, Any]) -> None:
    model, resolved_model, device, compute_type = create_whisper_model(
        model_name=worker_cfg["model"],
        device=worker_cfg["device"],
        compute_type=worker_cfg["compute_type"],
        allow_download=worker_cfg["allow_download"],
    )
    _WORKER_STATE["model"] = model
    _WORKER_STATE["model_label"] = resolved_model
    _WORKER_STATE["device"] = device
    _WORKER_STATE["compute_type"] = compute_type
    _WORKER_STATE["cfg"] = worker_cfg


def _run_worker_task(file_str: str) -> dict[str, Any]:
    cfg = _WORKER_STATE["cfg"]
    enhance_cfg = EnhanceConfig(**cfg["enhance_cfg"])
    return transcribe_single_file(
        audio_path=Path(file_str),
        output_dir=Path(cfg["output_dir"]),
        model=_WORKER_STATE["model"],
        model_label=_WORKER_STATE["model_label"],
        device=_WORKER_STATE["device"],
        compute_type=_WORKER_STATE["compute_type"],
        vad_mode=cfg["vad_mode"],
        language=cfg["language"],
        initial_prompt=cfg["initial_prompt"],
        beam_size=cfg["beam_size"],
        enhance=cfg["enhance"],
        keep_enhanced=cfg["keep_enhanced"],
        enhance_config=enhance_cfg,
        skip_existing=cfg["skip_existing"],
    )


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Offline classroom audio enhancement and RTX 4090 Whisper large-v3 transcription CLI."
    )
    parser.add_argument("input", type=Path, help="Audio file or directory of audio files")
    parser.add_argument(
        "-o",
        "--output-dir",
        type=Path,
        default=None,
        help="Directory for .txt/.json/_obsidian_draft.md outputs (default: <input_dir>/transcripts)",
    )
    parser.add_argument(
        "--model",
        default=DEFAULT_MODEL_ID,
        help=f"Whisper model name or local directory (default: {DEFAULT_MODEL_ID})",
    )
    parser.add_argument(
        "--device",
        choices=["auto", "cuda", "cpu"],
        default="auto",
        help="Inference device (default: auto)",
    )
    parser.add_argument(
        "--compute-type",
        default="auto",
        help="CTranslate2 compute_type: auto, float16, int8_float16, int8 (default: auto)",
    )
    parser.add_argument(
        "--vad-mode",
        choices=["auto", "on", "off"],
        default="auto",
        help="VAD strategy: auto (fallback if <1.5 chars/s or >180s gap), on, or off (default: auto)",
    )
    parser.add_argument("--language", default="zh", help="Spoken language code (default: zh)")
    parser.add_argument("--beam-size", type=int, default=5, help="Whisper beam size (default: 5)")
    parser.add_argument(
        "--prompt",
        choices=["optimization", "general_sjtu", "none"],
        default="general_sjtu",
        help="Built-in domain glossary prompt (default: general_sjtu)",
    )
    parser.add_argument(
        "--prompt-file",
        type=Path,
        default=None,
        help="Custom prompt text file path (overrides --prompt)",
    )
    parser.add_argument("--workers", type=int, default=1, help="Parallel GPU worker processes (default: 1)")
    parser.add_argument("--no-enhance", action="store_true", help="Disable offline audio enhancement")
    parser.add_argument(
        "--asr-denoise",
        action="store_true",
        help="Enable spectral subtraction before Whisper (off by default to preserve far-field acoustic features)",
    )
    parser.add_argument("--keep-enhanced", action="store_true", help="Save enhanced 16 kHz WAV alongside outputs")
    parser.add_argument("--cutoff", type=float, default=120.0, help="High-pass cutoff Hz (default: 120)")
    parser.add_argument("--gain-floor", type=float, default=0.20, help="Spectral gain floor (default: 0.20)")
    parser.add_argument(
        "--enhance-backend",
        choices=["spectral", "deepfilternet", "auto"],
        default="spectral",
        help="Audio enhancement backend (default: spectral)",
    )
    parser.add_argument("--skip-existing", action="store_true", help="Skip files with existing .txt and .json")
    parser.add_argument(
        "--include-clean",
        action="store_true",
        help="Also transcribe *_clean_listen files when *_asr_raw exists in the same folder",
    )
    parser.add_argument(
        "--allow-download",
        action="store_true",
        help="Allow downloading model weights if not found in local HuggingFace cache",
    )
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_arg_parser().parse_args(argv)
    files = collect_audio_files(args.input, include_clean=args.include_clean)
    if not files:
        print(f"No audio files found at: {args.input}", file=sys.stderr)
        return 1

    if args.output_dir is not None:
        output_dir = args.output_dir
    elif args.input.is_file():
        output_dir = args.input.parent / "transcripts"
    else:
        output_dir = args.input / "transcripts"

    initial_prompt = load_prompt_text(args.prompt, args.prompt_file)
    enhance_cfg = EnhanceConfig(
        highpass_hz=args.cutoff,
        gain_floor=args.gain_floor,
        backend=args.enhance_backend,
        enable_denoise=args.asr_denoise,
    )
    lang = None if args.language.lower() == "auto" else args.language

    if args.skip_existing:
        pending = [
            f
            for f in files
            if not (
                (output_dir / f"{f.stem}.txt").is_file()
                and (output_dir / f"{f.stem}.json").is_file()
                and (output_dir / f"{f.stem}.txt").stat().st_size > 0
                and (output_dir / f"{f.stem}.json").stat().st_size > 0
            )
        ]
        skipped_count = len(files) - len(pending)
        if skipped_count > 0:
            print(f"Skipping {skipped_count} already transcribed file(s).")
        if not pending:
            print("All target files are already transcribed.")
            return 0
    else:
        pending = files

    workers = max(1, min(args.workers, len(pending)))
    results: list[dict[str, Any]] = []

    if workers == 1:
        model, resolved_model, device, compute_type = create_whisper_model(
            model_name=args.model,
            device=args.device,
            compute_type=args.compute_type,
            allow_download=args.allow_download,
        )
        print(f"Loaded model={resolved_model} on device={device} ({compute_type})")
        for idx, audio_path in enumerate(pending, 1):
            print(f"[{idx}/{len(pending)}] Processing {audio_path.name}...")
            res = transcribe_single_file(
                audio_path=audio_path,
                output_dir=output_dir,
                model=model,
                model_label=resolved_model,
                device=device,
                compute_type=compute_type,
                vad_mode=args.vad_mode,
                language=lang,
                initial_prompt=initial_prompt,
                beam_size=args.beam_size,
                enhance=not args.no_enhance,
                keep_enhanced=args.keep_enhanced,
                enhance_config=enhance_cfg,
                skip_existing=args.skip_existing,
            )
            results.append(res)
            print(
                f"  Done: {res['duration_hms']} | {res['chars']} chars ({res['chars_per_sec']:.2f}/s) | "
                f"segments={res['segments']} | filtered={res['filtered']} | "
                f"vad_fallback={res['vad_fallback']} | time={res['elapsed_sec']}s"
            )
    else:
        worker_cfg = {
            "model": args.model,
            "device": args.device,
            "compute_type": args.compute_type,
            "allow_download": args.allow_download,
            "output_dir": str(output_dir),
            "vad_mode": args.vad_mode,
            "language": lang,
            "initial_prompt": initial_prompt,
            "beam_size": args.beam_size,
            "enhance": not args.no_enhance,
            "keep_enhanced": args.keep_enhanced,
            "enhance_cfg": asdict(enhance_cfg),
            "skip_existing": args.skip_existing,
        }
        print(f"Starting {workers} GPU worker processes for {len(pending)} file(s)...")
        ctx = multiprocessing.get_context("spawn")
        with concurrent.futures.ProcessPoolExecutor(
            max_workers=workers,
            mp_context=ctx,
            initializer=_init_worker,
            initargs=(worker_cfg,),
        ) as executor:
            futures = {executor.submit(_run_worker_task, str(p)): p for p in pending}
            for fut in concurrent.futures.as_completed(futures):
                res = fut.result()
                results.append(res)
                print(
                    f"  Done {res['file']}: {res['duration_hms']} | {res['chars']} chars | "
                    f"filtered={res['filtered']} | vad_fallback={res['vad_fallback']} | time={res['elapsed_sec']}s"
                )

    print(f"Completed {len(results)} file(s). Outputs saved in: {output_dir}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
