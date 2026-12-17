"""Unit tests for offline audio enhancement, hallucination cleaner, and VAD fallback."""

from __future__ import annotations

import math
from pathlib import Path

import numpy as np

from audio_enhance import (
    TARGET_SAMPLE_RATE,
    EnhanceConfig,
    dynamic_compress_and_normalize,
    enhance_audio,
    enhance_audio_file,
    highpass_filter,
    load_audio_16k_mono,
    save_wav_16k,
    spectral_denoise,
)
from transcribe_lecture import (
    build_arg_parser,
    clean_segments,
    collect_audio_files,
    compute_segment_metrics,
    match_hallucination_reason,
    should_fallback_without_vad,
)


def _tone(freq_hz: float, duration_sec: float, amp: float = 0.5, sr: int = TARGET_SAMPLE_RATE) -> np.ndarray:
    t = np.arange(int(round(duration_sec * sr)), dtype=np.float64) / sr
    return (amp * np.sin(2.0 * math.pi * freq_hz * t)).astype(np.float32)


def _rms(x: np.ndarray) -> float:
    return float(np.sqrt(np.mean(x.astype(np.float64) ** 2)))


def test_highpass_attenuates_40hz_and_preserves_1000hz() -> None:
    sr = TARGET_SAMPLE_RATE
    low = _tone(40.0, 2.0, amp=0.5, sr=sr)
    speech = _tone(1000.0, 2.0, amp=0.3, sr=sr)

    low_filtered = highpass_filter(low, sr=sr, cutoff_hz=120.0, order=4)
    speech_filtered = highpass_filter(speech, sr=sr, cutoff_hz=120.0, order=4)

    assert np.all(np.isfinite(low_filtered))
    assert np.all(np.isfinite(speech_filtered))

    # Ignore 0.1 s edge transient when measuring steady-state attenuation.
    margin = int(0.1 * sr)
    low_atten_db = 20.0 * math.log10(_rms(low[margin:-margin]) / max(_rms(low_filtered[margin:-margin]), 1e-12))
    speech_diff_db = abs(
        20.0 * math.log10(_rms(speech_filtered[margin:-margin]) / _rms(speech[margin:-margin]))
    )

    assert low_atten_db > 25.0
    assert speech_diff_db < 0.2


def test_spectral_denoise_improves_snr_without_nan() -> None:
    rng = np.random.default_rng(42)
    sr = TARGET_SAMPLE_RATE
    t = np.arange(int(3.0 * sr), dtype=np.float64) / sr
    # Simulated formants modulated by a speech-like envelope.
    env = 0.5 * (1.0 + np.sin(2.0 * math.pi * 2.5 * t))
    clean = (
        env * (0.25 * np.sin(2.0 * math.pi * 440.0 * t) + 0.15 * np.sin(2.0 * math.pi * 1200.0 * t))
    ).astype(np.float32)
    noise = rng.normal(0.0, 0.06, size=clean.shape).astype(np.float32)
    noisy = (clean + noise).astype(np.float32)

    for method in ("mmse_stsa", "wiener"):
        denoised = spectral_denoise(noisy, sr=sr, gain_floor=0.20, method=method)
        assert denoised.shape == noisy.shape
        assert np.all(np.isfinite(denoised))

        snr_in = 10.0 * math.log10(np.sum(clean ** 2) / np.sum((noisy - clean) ** 2))
        snr_out = 10.0 * math.log10(np.sum(clean ** 2) / np.sum((denoised - clean) ** 2))
        assert snr_out > snr_in + 2.0


def test_compress_normalize_and_silence_safety() -> None:
    sr = TARGET_SAMPLE_RATE
    silence = np.zeros(sr, dtype=np.float32)
    out_silence = dynamic_compress_and_normalize(silence, sr=sr)
    assert np.all(out_silence == 0.0)
    assert np.all(np.isfinite(out_silence))

    # Mix quiet speech (-38 dBFS) and a loud cough spike (0.95).
    quiet_part = _tone(600.0, 1.5, amp=0.015, sr=sr)
    loud_part = _tone(800.0, 0.5, amp=0.95, sr=sr)
    mixed = np.concatenate([quiet_part, loud_part])

    out = dynamic_compress_and_normalize(mixed, sr=sr, target_dbfs=-18.0, peak_limit_dbfs=-1.0)
    assert np.all(np.isfinite(out))

    peak_limit = 10.0 ** (-1.0 / 20.0)
    assert float(np.max(np.abs(out))) <= peak_limit + 1e-5
    out_rms_db = 20.0 * math.log10(_rms(out))
    assert -24.0 <= out_rms_db <= -12.0


def test_wav_roundtrip_and_full_pipeline(tmp_path: Path) -> None:
    sr = TARGET_SAMPLE_RATE
    sig = _tone(50.0, 1.5, amp=0.4, sr=sr) + _tone(800.0, 1.5, amp=0.1, sr=sr)
    in_wav = tmp_path / "sample_raw.wav"
    out_wav = tmp_path / "sample_enhanced.wav"
    save_wav_16k(in_wav, sig, sr=sr)

    loaded = load_audio_16k_mono(in_wav)
    assert loaded.dtype == np.float32
    assert abs(loaded.size - sig.size) <= 2

    enhanced, stats = enhance_audio_file(in_wav, out_wav, EnhanceConfig())
    assert out_wav.is_file()
    assert enhanced.size == loaded.size
    assert np.all(np.isfinite(enhanced))
    assert stats.output_peak_dbfs <= -0.99

    # Also test direct array enhance_audio on empty array.
    empty_out, empty_stats = enhance_audio(np.zeros(0, dtype=np.float32))
    assert empty_out.size == 0
    assert empty_stats.duration_sec == 0.0


def test_hallucination_cleaner_filters_known_phrases_and_preserves_lecture() -> None:
    raw = [
        {"start": 0.0, "end": 4.0, "text": "请不吝点赞 订阅 转发 打赏支持明镜与点点栏目"},
        {"start": 4.2, "end": 9.5, "text": "今天我们接着讲KKT条件和拉格朗日对偶问题。"},
        {"start": 10.0, "end": 12.0, "text": "李宗盛"},
        {"start": 12.5, "end": 14.0, "text": "法定人數不足"},
        {"start": 14.5, "end": 16.0, "text": "響鐘"},
        {"start": 16.5, "end": 19.0, "text": "中文字幕志愿者提供"},
        {"start": 20.0, "end": 25.0, "text": "Slater条件成立时强对偶性一定成立。"},
    ]

    kept, filtered = clean_segments(raw)
    assert len(kept) == 2
    assert "KKT条件" in kept[0]["text"]
    assert "Slater条件" in kept[1]["text"]
    assert len(filtered) == 5
    reasons = {f.reason for f in filtered}
    assert "subscribe_like_share" in reasons
    assert "known_zh_silence_phrase" in reasons
    assert "subtitle_volunteer" in reasons
    assert match_hallucination_reason("最优化方法中的近端梯度法收敛很快。") is None


def test_vad_fallback_trigger_and_dual_track_collection(tmp_path: Path) -> None:
    # Low speech rate triggers fallback.
    trig_low, reason_low = should_fallback_without_vad(duration_sec=100.0, effective_chars=50, max_gap_sec=10.0)
    assert trig_low is True
    assert "low_speech_rate" in reason_low

    # Long silence gap (> 180s) triggers fallback even if overall rate is ok.
    segs = [
        {"start": 0.0, "end": 50.0, "text": "前面讲了很长一段内容" * 30},
        {"start": 260.0, "end": 300.0, "text": "后面又讲了一段内容" * 30},
    ]
    eff, _, max_gap = compute_segment_metrics(segs, duration_sec=300.0)
    assert max_gap == 210.0
    trig_gap, reason_gap = should_fallback_without_vad(duration_sec=300.0, effective_chars=eff, max_gap_sec=max_gap)
    assert trig_gap is True
    assert "long_silence_gap" in reason_gap

    # Normal lecture passes without fallback.
    trig_ok, _ = should_fallback_without_vad(duration_sec=300.0, effective_chars=900, max_gap_sec=20.0)
    assert trig_ok is False

    # Dual-track collection skips *_clean_listen.wav when *_asr_raw.wav exists.
    (tmp_path / "opt_w13_asr_raw.wav").write_bytes(b"0")
    (tmp_path / "opt_w13_clean_listen.wav").write_bytes(b"0")
    (tmp_path / "opt_w13_enhanced.wav").write_bytes(b"0")
    (tmp_path / "solo_clean_listen.wav").write_bytes(b"0")
    (tmp_path / "downloading.m4a.part").write_bytes(b"0")

    selected = [p.name for p in collect_audio_files(tmp_path, include_clean=False)]
    assert selected == ["opt_w13_asr_raw.wav", "solo_clean_listen.wav"]


def test_transcribe_cli_defaults_preserve_asr_audio() -> None:
    args = build_arg_parser().parse_args(["dummy.wav"])
    assert args.asr_denoise is False
    assert args.cutoff == 120.0
    assert args.gain_floor == 0.20
    assert args.vad_mode == "auto"
