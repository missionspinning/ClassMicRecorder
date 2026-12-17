"""Offline classroom audio enhancement module for ClassMicRecorder.

Provides zero-extra-weight numpy/scipy DSP pipeline:
1. Decode any audio (.wav/.m4a/.mp3/etc.) to 16 kHz mono Float32 via PyAV.
2. Zero-phase 4th-order Butterworth high-pass filter (default 120 Hz).
3. Offline adaptive spectral subtraction (MMSE-STSA / Wiener) with
   smoothed minimum noise tracking and gain floor (default 0.20).
4. Gentle dynamic range compression + active RMS normalization (-18 dBFS)
   + soft/hard peak limiting (-1 dBFS).
5. Optional plug-in DeepFilterNet backend when installed.
"""

from __future__ import annotations

import argparse
import math
import time
import wave
from dataclasses import dataclass
from pathlib import Path
from typing import Literal

import av
import numpy as np
from scipy import ndimage, signal, special

TARGET_SAMPLE_RATE = 16000

DenoiseMethod = Literal["mmse_stsa", "wiener"]
EnhanceBackend = Literal["spectral", "deepfilternet", "auto"]


@dataclass
class EnhanceConfig:
    """Configuration parameters for offline audio enhancement."""

    sample_rate: int = TARGET_SAMPLE_RATE
    highpass_hz: float = 120.0
    highpass_order: int = 4
    backend: EnhanceBackend = "spectral"
    denoise_method: DenoiseMethod = "mmse_stsa"
    n_fft: int = 512
    hop_length: int = 256
    gain_floor: float = 0.20
    noise_window_sec: float = 1.5
    dd_beta: float = 0.98
    target_dbfs: float = -18.0
    peak_limit_dbfs: float = -1.0
    comp_threshold_dbfs: float = -26.0
    comp_ratio: float = 2.5
    max_gain_db: float = 18.0
    enable_denoise: bool = True
    enable_compress: bool = True


@dataclass
class EnhanceStats:
    """Diagnostic metrics produced during audio enhancement."""

    duration_sec: float
    input_rms_dbfs: float
    output_rms_dbfs: float
    input_peak_dbfs: float
    output_peak_dbfs: float
    backend_used: str
    elapsed_sec: float


def _dbfs(linear_val: float, floor_db: float = -120.0) -> float:
    if linear_val <= 1e-10:
        return floor_db
    return float(max(floor_db, 20.0 * math.log10(linear_val)))


def load_audio_16k_mono(input_path: str | Path, target_sr: int = TARGET_SAMPLE_RATE) -> np.ndarray:
    """Decode any supported audio file to 16 kHz mono Float32 numpy array."""
    path = Path(input_path)
    if not path.is_file():
        raise FileNotFoundError(f"Audio file not found: {path}")

    chunks: list[np.ndarray] = []
    with av.open(str(path)) as container:
        audio_streams = [s for s in container.streams if s.type == "audio"]
        if not audio_streams:
            raise ValueError(f"No audio stream found in file: {path}")

        stream = audio_streams[0]
        resampler = av.AudioResampler(format="flt", layout="mono", rate=target_sr)

        for packet in container.demux(stream):
            for frame in packet.decode():
                resampled_frames = resampler.resample(frame)
                for r_frame in resampled_frames:
                    arr = r_frame.to_ndarray()
                    chunks.append(arr.reshape(-1).astype(np.float32, copy=False))

        # Flush remaining samples buffered inside resampler.
        for r_frame in resampler.resample(None):
            arr = r_frame.to_ndarray()
            chunks.append(arr.reshape(-1).astype(np.float32, copy=False))

    if not chunks:
        return np.zeros(0, dtype=np.float32)

    audio = np.concatenate(chunks).astype(np.float32, copy=False)
    audio = np.nan_to_num(audio, nan=0.0, posinf=0.0, neginf=0.0)
    return np.clip(audio, -1.0, 1.0)


def save_wav_16k(output_path: str | Path, audio: np.ndarray, sr: int = TARGET_SAMPLE_RATE) -> Path:
    """Write mono Float32 audio as a standard 16-bit PCM WAV file."""
    path = Path(output_path)
    path.parent.mkdir(parents=True, exist_ok=True)
    clean = np.nan_to_num(audio, nan=0.0, posinf=1.0, neginf=-1.0)
    clipped = np.clip(clean, -1.0, 1.0)
    pcm16 = np.round(clipped * 32767.0).astype(np.int16)

    with wave.open(str(path), "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(sr)
        wf.writeframes(pcm16.tobytes())
    return path


def highpass_filter(
    audio: np.ndarray,
    sr: int = TARGET_SAMPLE_RATE,
    cutoff_hz: float = 120.0,
    order: int = 4,
) -> np.ndarray:
    """Apply zero-phase Butterworth high-pass filter using sosfiltfilt."""
    if audio.size == 0 or cutoff_hz <= 0.0:
        return audio.astype(np.float32, copy=True)
    if cutoff_hz >= sr * 0.45:
        raise ValueError(f"cutoff_hz ({cutoff_hz}) must be well below Nyquist ({sr / 2})")

    x = np.nan_to_num(audio.astype(np.float64, copy=False), nan=0.0, posinf=0.0, neginf=0.0)
    sos = signal.butter(order, cutoff_hz, btype="highpass", fs=sr, output="sos")
    min_padlen = 3 * (2 * sos.shape[0] + 1)
    if x.size <= min_padlen:
        y = signal.sosfilt(sos, x)
    else:
        y = signal.sosfiltfilt(sos, x)
    return np.nan_to_num(y, nan=0.0, posinf=0.0, neginf=0.0).astype(np.float32)


def _estimate_noise_psd(
    power_spec: np.ndarray,
    sr: int,
    hop_length: int,
    window_sec: float,
) -> np.ndarray:
    """Track stationary/slowly-varying noise floor via smoothed minimum tracking."""
    eps = 1e-12
    _, n_frames = power_spec.shape
    if n_frames == 0:
        return np.full_like(power_spec, eps)

    # Short 5-frame temporal averaging (80 ms) preserves syllable gaps for minimum tracking.
    p_smooth = ndimage.uniform_filter1d(power_spec, size=5, axis=1, mode="nearest")

    win_frames = max(5, int(round(window_sec * sr / max(1, hop_length))))
    win_frames = min(win_frames, max(1, n_frames))

    # Offline minimum tracking across sliding window (covers both past and future).
    p_min = ndimage.minimum_filter1d(p_smooth, size=win_frames, axis=1, mode="nearest")

    # Compensate downward bias of 5-frame minimum operator gently (2.2x preserves weak consonants).
    noise_est = p_min * 2.2

    # Protect sustained harmonic/formant peaks (narrowband speech) from being misclassified as noise.
    freq_median = ndimage.median_filter(noise_est, size=(15, 1), mode="nearest")
    noise_est = np.minimum(noise_est, freq_median * 3.0)

    smooth_len = max(3, win_frames // 4)
    noise_est = ndimage.uniform_filter1d(noise_est, size=smooth_len, axis=1, mode="nearest")
    return np.maximum(noise_est, eps)


def spectral_denoise(
    audio: np.ndarray,
    sr: int = TARGET_SAMPLE_RATE,
    n_fft: int = 512,
    hop_length: int = 256,
    gain_floor: float = 0.20,
    method: DenoiseMethod = "mmse_stsa",
    noise_window_sec: float = 1.5,
    dd_beta: float = 0.98,
) -> np.ndarray:
    """Offline adaptive MMSE-STSA / Wiener spectral subtraction with gain floor."""
    if audio.size == 0:
        return audio.astype(np.float32, copy=True)

    x = np.nan_to_num(audio.astype(np.float64, copy=False), nan=0.0, posinf=0.0, neginf=0.0)
    if float(np.max(np.abs(x))) < 1e-8:
        return np.zeros(audio.size, dtype=np.float32)

    noverlap = n_fft - hop_length
    if x.size < n_fft:
        pad_x = np.pad(x, (0, n_fft - x.size))
    else:
        pad_x = x

    _, _, zxx = signal.stft(
        pad_x,
        fs=sr,
        window="hann",
        nperseg=n_fft,
        noverlap=noverlap,
        nfft=n_fft,
        boundary="zeros",
        padded=True,
    )

    power = np.abs(zxx) ** 2
    noise_psd = _estimate_noise_psd(power, sr=sr, hop_length=hop_length, window_sec=noise_window_sec)
    gamma = np.clip(power / noise_psd, 0.0, 1e4)

    n_freqs, n_frames = gamma.shape
    gain = np.empty((n_freqs, n_frames), dtype=np.float64)
    prev_post_snr = np.maximum(gamma[:, 0] - 1.0, 0.0) if n_frames > 0 else np.zeros(n_freqs)
    floor = float(np.clip(gain_floor, 0.01, 1.0))
    beta = float(np.clip(dd_beta, 0.0, 0.99))
    sqrt_pi_half = math.sqrt(math.pi) * 0.5

    for t in range(n_frames):
        g_t_gamma = gamma[:, t]
        xi = beta * prev_post_snr + (1.0 - beta) * np.maximum(g_t_gamma - 1.0, 0.0)
        xi = np.clip(xi, 1e-4, 1e4)

        if method == "mmse_stsa":
            v = (xi / (1.0 + xi)) * g_t_gamma
            v = np.clip(v, 1e-6, 500.0)
            half_v = 0.5 * v
            bessel_term = (1.0 + v) * special.i0e(half_v) + v * special.i1e(half_v)
            safe_gamma = np.maximum(g_t_gamma, 1e-6)
            g_mmse = sqrt_pi_half * (np.sqrt(v) / safe_gamma) * bessel_term
            # Fall back to Wiener when gamma is near zero to avoid 0/0 instability.
            g_wiener = xi / (1.0 + xi)
            g = np.where(g_t_gamma > 1e-5, g_mmse, g_wiener)
        else:
            g = xi / (1.0 + xi)

        g = np.clip(g, floor, 1.0)
        gain[:, t] = g
        prev_post_snr = np.minimum((g ** 2) * g_t_gamma, 1e4)

    zxx_clean = zxx * gain
    _, y = signal.istft(
        zxx_clean,
        fs=sr,
        window="hann",
        nperseg=n_fft,
        noverlap=noverlap,
        nfft=n_fft,
        boundary=True,
    )
    y = y[: audio.size]
    return np.nan_to_num(y, nan=0.0, posinf=0.0, neginf=0.0).astype(np.float32)


def dynamic_compress_and_normalize(
    audio: np.ndarray,
    sr: int = TARGET_SAMPLE_RATE,
    target_dbfs: float = -18.0,
    peak_limit_dbfs: float = -1.0,
    threshold_dbfs: float = -26.0,
    ratio: float = 2.5,
    max_gain_db: float = 18.0,
) -> np.ndarray:
    """Apply gentle upward/downward loudness leveling, active RMS normalization, and peak limiting."""
    if audio.size == 0:
        return audio.astype(np.float32, copy=True)

    x = np.nan_to_num(audio.astype(np.float64, copy=False), nan=0.0, posinf=0.0, neginf=0.0)
    peak = float(np.max(np.abs(x)))
    if peak < 1e-7:
        return np.zeros(audio.size, dtype=np.float32)

    # Compute block-wise RMS envelope (20 ms blocks) and smooth attack/release.
    hop = max(1, int(round(0.020 * sr)))
    n_blocks = max(1, math.ceil(x.size / hop))
    padded = np.pad(x, (0, n_blocks * hop - x.size))
    blocks = padded.reshape(n_blocks, hop)
    block_rms = np.sqrt(np.mean(blocks ** 2, axis=1) + 1e-12)

    # Fast attack (~40 ms), gentle release (~240 ms) over blocks.
    env_smooth = ndimage.maximum_filter1d(block_rms, size=3, mode="nearest")
    env_smooth = ndimage.uniform_filter1d(env_smooth, size=11, mode="nearest")
    env_db = 20.0 * np.log10(np.maximum(env_smooth, 1e-6))

    # Downward compression above threshold; gentle upward boost for soft speech
    # between -46 dBFS and threshold, tapering off below -50 dBFS so pure silence stays quiet.
    over_db = np.maximum(env_db - threshold_dbfs, 0.0)
    down_gain_db = -over_db * (1.0 - 1.0 / max(1.0, ratio))

    under_db = np.maximum(threshold_dbfs - env_db, 0.0)
    speech_activity = np.clip((env_db - (-42.0)) / 10.0, 0.0, 1.0)
    up_gain_db = np.minimum(under_db * 0.30, 5.0) * speech_activity

    block_gain_db = np.clip(down_gain_db + up_gain_db, -18.0, min(6.0, max_gain_db))
    block_gain = 10.0 ** (block_gain_db / 20.0)

    block_centers = (np.arange(n_blocks) + 0.5) * hop
    sample_idx = np.arange(x.size, dtype=np.float64)
    sample_gain = np.interp(sample_idx, block_centers, block_gain)
    y = x * sample_gain

    # Active RMS normalization to target_dbfs.
    y_padded = np.pad(y, (0, n_blocks * hop - y.size))
    y_block_rms = np.sqrt(np.mean(y_padded.reshape(n_blocks, hop) ** 2, axis=1) + 1e-12)
    rms_thresh = max(float(np.max(y_block_rms)) * 0.05, 1e-5)
    active_blocks = y_block_rms[y_block_rms >= rms_thresh]
    if active_blocks.size > 0:
        active_rms = float(np.sqrt(np.mean(active_blocks ** 2)))
    else:
        active_rms = float(np.sqrt(np.mean(y ** 2)))

    target_rms = 10.0 ** (target_dbfs / 20.0)
    max_linear_gain = 10.0 ** (max_gain_db / 20.0)
    norm_gain = min(target_rms / max(active_rms, 1e-7), max_linear_gain)
    y = y * norm_gain

    # Soft knee + hard peak limiting at peak_limit_dbfs (-1 dBFS).
    limit = 10.0 ** (peak_limit_dbfs / 20.0)
    soft_knee = 0.85 * limit
    abs_y = np.abs(y)
    over_mask = abs_y > soft_knee
    if np.any(over_mask):
        headroom = limit - soft_knee
        excess = abs_y[over_mask] - soft_knee
        compressed_mag = soft_knee + headroom * np.tanh(excess / max(headroom, 1e-6))
        y[over_mask] = np.sign(y[over_mask]) * compressed_mag

    y = np.clip(y, -limit, limit)
    return np.nan_to_num(y, nan=0.0, posinf=0.0, neginf=0.0).astype(np.float32)


def _enhance_with_deepfilternet(audio: np.ndarray, sr: int) -> np.ndarray:
    """Optional plug-in DeepFilterNet backend (requires deepfilternet + torch)."""
    try:
        import torch
        from df.enhance import enhance as df_enhance
        from df.enhance import init_df
    except ImportError as exc:
        raise ImportError(
            "DeepFilterNet backend requested but not installed. "
            "Install optional dependencies with: uv sync --extra deepfilternet"
        ) from exc

    model, df_state, _ = init_df()
    df_sr = int(df_state.sr())
    x = audio.astype(np.float32, copy=False)
    if df_sr != sr:
        num = max(1, int(round(x.size * df_sr / sr)))
        x_df = signal.resample_poly(x, df_sr, sr).astype(np.float32, copy=False)
    else:
        num = x.size
        x_df = x

    tensor = torch.from_numpy(x_df).unsqueeze(0)
    with torch.no_grad():
        out_tensor = df_enhance(model, df_state, tensor)
    out_np = out_tensor.squeeze(0).cpu().numpy().astype(np.float32, copy=False)

    if df_sr != sr:
        out_np = signal.resample_poly(out_np, sr, df_sr).astype(np.float32, copy=False)
        out_np = out_np[: audio.size]
    else:
        out_np = out_np[:num]
    return np.nan_to_num(out_np, nan=0.0, posinf=0.0, neginf=0.0).astype(np.float32)


def enhance_audio(
    audio: np.ndarray,
    config: EnhanceConfig | None = None,
) -> tuple[np.ndarray, EnhanceStats]:
    """Run the full offline audio enhancement chain on a 16 kHz mono Float32 array."""
    t0 = time.perf_counter()
    cfg = config or EnhanceConfig()

    if audio.size == 0:
        stats = EnhanceStats(
            duration_sec=0.0,
            input_rms_dbfs=-120.0,
            output_rms_dbfs=-120.0,
            input_peak_dbfs=-120.0,
            output_peak_dbfs=-120.0,
            backend_used=cfg.backend,
            elapsed_sec=0.0,
        )
        return np.zeros(0, dtype=np.float32), stats

    x = np.nan_to_num(audio.astype(np.float32, copy=False), nan=0.0, posinf=0.0, neginf=0.0)
    in_rms = float(np.sqrt(np.mean(x.astype(np.float64) ** 2)))
    in_peak = float(np.max(np.abs(x)))

    y = highpass_filter(
        x,
        sr=cfg.sample_rate,
        cutoff_hz=cfg.highpass_hz,
        order=cfg.highpass_order,
    )

    backend_used = "highpass_only"
    if cfg.enable_denoise:
        if cfg.backend == "deepfilternet":
            y = _enhance_with_deepfilternet(y, cfg.sample_rate)
            backend_used = "deepfilternet"
        elif cfg.backend == "auto":
            try:
                y = _enhance_with_deepfilternet(y, cfg.sample_rate)
                backend_used = "deepfilternet"
            except ImportError:
                y = spectral_denoise(
                    y,
                    sr=cfg.sample_rate,
                    n_fft=cfg.n_fft,
                    hop_length=cfg.hop_length,
                    gain_floor=cfg.gain_floor,
                    method=cfg.denoise_method,
                    noise_window_sec=cfg.noise_window_sec,
                    dd_beta=cfg.dd_beta,
                )
                backend_used = f"spectral_{cfg.denoise_method}"
        else:
            y = spectral_denoise(
                y,
                sr=cfg.sample_rate,
                n_fft=cfg.n_fft,
                hop_length=cfg.hop_length,
                gain_floor=cfg.gain_floor,
                method=cfg.denoise_method,
                noise_window_sec=cfg.noise_window_sec,
                dd_beta=cfg.dd_beta,
            )
            backend_used = f"spectral_{cfg.denoise_method}"

    if cfg.enable_compress:
        y = dynamic_compress_and_normalize(
            y,
            sr=cfg.sample_rate,
            target_dbfs=cfg.target_dbfs,
            peak_limit_dbfs=cfg.peak_limit_dbfs,
            threshold_dbfs=cfg.comp_threshold_dbfs,
            ratio=cfg.comp_ratio,
            max_gain_db=cfg.max_gain_db,
        )

    out_rms = float(np.sqrt(np.mean(y.astype(np.float64) ** 2)))
    out_peak = float(np.max(np.abs(y)))
    elapsed = time.perf_counter() - t0
    stats = EnhanceStats(
        duration_sec=round(float(x.size / cfg.sample_rate), 3),
        input_rms_dbfs=round(_dbfs(in_rms), 2),
        output_rms_dbfs=round(_dbfs(out_rms), 2),
        input_peak_dbfs=round(_dbfs(in_peak), 2),
        output_peak_dbfs=round(_dbfs(out_peak), 2),
        backend_used=backend_used,
        elapsed_sec=round(elapsed, 3),
    )
    return y, stats


def enhance_audio_file(
    input_path: str | Path,
    output_path: str | Path | None = None,
    config: EnhanceConfig | None = None,
) -> tuple[np.ndarray, EnhanceStats]:
    """Load an audio file, enhance it offline, and optionally save a 16 kHz WAV."""
    cfg = config or EnhanceConfig()
    audio = load_audio_16k_mono(input_path, target_sr=cfg.sample_rate)
    enhanced, stats = enhance_audio(audio, cfg)
    if output_path is not None:
        save_wav_16k(output_path, enhanced, sr=cfg.sample_rate)
    return enhanced, stats


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Offline classroom audio enhancement (16 kHz mono WAV output)."
    )
    parser.add_argument("input", type=Path, help="Input audio file (.wav, .m4a, .mp3, etc.)")
    parser.add_argument(
        "-o",
        "--output",
        type=Path,
        default=None,
        help="Output 16 kHz mono WAV path (default: <input_stem>_enhanced.wav alongside input)",
    )
    parser.add_argument("--cutoff", type=float, default=120.0, help="High-pass cutoff Hz (default: 120)")
    parser.add_argument(
        "--gain-floor",
        type=float,
        default=0.20,
        help="Minimum spectral gain floor (default: 0.20)",
    )
    parser.add_argument(
        "--method",
        choices=["mmse_stsa", "wiener"],
        default="mmse_stsa",
        help="Spectral denoising method (default: mmse_stsa)",
    )
    parser.add_argument(
        "--backend",
        choices=["spectral", "deepfilternet", "auto"],
        default="spectral",
        help="Denoising backend (default: spectral)",
    )
    parser.add_argument(
        "--target-dbfs",
        type=float,
        default=-18.0,
        help="Target active RMS level in dBFS (default: -18.0)",
    )
    parser.add_argument("--no-denoise", action="store_true", help="Disable spectral denoising")
    parser.add_argument("--no-compress", action="store_true", help="Disable dynamic compression/normalization")
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_arg_parser().parse_args(argv)
    out_path = args.output
    if out_path is None:
        out_path = args.input.with_name(f"{args.input.stem}_enhanced.wav")

    cfg = EnhanceConfig(
        highpass_hz=args.cutoff,
        gain_floor=args.gain_floor,
        denoise_method=args.method,
        backend=args.backend,
        target_dbfs=args.target_dbfs,
        enable_denoise=not args.no_denoise,
        enable_compress=not args.no_compress,
    )
    _, stats = enhance_audio_file(args.input, out_path, cfg)
    print(
        f"Enhanced: {args.input.name} -> {out_path} | "
        f"duration={stats.duration_sec:.1f}s | backend={stats.backend_used} | "
        f"RMS {stats.input_rms_dbfs:.1f} -> {stats.output_rms_dbfs:.1f} dBFS | "
        f"Peak {stats.input_peak_dbfs:.1f} -> {stats.output_peak_dbfs:.1f} dBFS | "
        f"time={stats.elapsed_sec:.2f}s"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
