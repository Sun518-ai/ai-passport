"""macOS Tingting Chinese TTS -> 16 kHz mono IMA-ADPCM (208-byte frames) encoder.

Produces the exact 208-byte little-endian frame format decoded by ESP32-C3's
`recorder_adpcm_decode_frame()` (400 samples = 25 ms per frame, 8 KB/s).
"""

from __future__ import annotations

import os
import re
import struct
import subprocess
import sys
import tempfile
import wave
from typing import Optional

FRAME_SAMPLES = 400
FRAME_HEADER_BYTES = 8
FRAME_PAYLOAD_BYTES = 200
FRAME_BYTES = FRAME_HEADER_BYTES + FRAME_PAYLOAD_BYTES

IMA_INDEX_TABLE = (
    -1, -1, -1, -1, 2, 4, 6, 8,
    -1, -1, -1, -1, 2, 4, 6, 8,
)

IMA_STEP_TABLE = (
    7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31,
    34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143,
    157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658,
    724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024,
    3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
    15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767,
)

DEVICE_LINE_RE = re.compile(r"(?im)^\s*DEVICE\s*[:：].*$")
AUDIO_KEY_RE = re.compile(r"(?im)^\s*AUDIO_KEY\s*[:：].*$")
URL_RE = re.compile(r"https?://\S+")
CODE_BLOCK_RE = re.compile(r"```.*?```", re.DOTALL)
MARKDOWN_RE = re.compile(r"[`*_#>\[\]|~]+")


def clean_text_for_tts(reply_text: str, max_chars: int = 240) -> str:
    """Strips markdown, URLs, and control lines so Tingting reads naturally."""
    text = reply_text or ""
    text = text.replace("🤖 [Codex]", "")
    text = DEVICE_LINE_RE.sub("", text)
    text = AUDIO_KEY_RE.sub("", text)
    text = CODE_BLOCK_RE.sub(" 代码片段已省略 ", text)
    text = URL_RE.sub("", text)
    text = MARKDOWN_RE.sub(" ", text)
    text = re.sub(r"\s+", " ", text).strip()
    if len(text) > max_chars:
        text = text[:max_chars].rstrip("，。；、 ") + "，完整内容请看飞书。"
    return text


def encode_pcm16_to_adpcm_frames(
    pcm_bytes: bytes,
    session_id: int = 1,
    target_peak: float = 0.76,
) -> bytes:
    """Encodes 16-bit little-endian mono PCM into concatenated 208-byte IMA-ADPCM frames.

    Peak-normalizes speech to `target_peak` (default 0.76, matching the onboard cheer_audio
    reference level) so 4-bit IMA-ADPCM keeps maximum SNR without clipping the speaker PA.
    """
    sample_count = len(pcm_bytes) // 2
    if sample_count == 0:
        return b""
    raw_samples = struct.unpack(f"<{sample_count}h", pcm_bytes[: sample_count * 2])
    peak = max((abs(s) for s in raw_samples), default=0)
    if peak > 0 and target_peak > 0.0:
        gain = min(3.0, (target_peak * 32767.0) / float(peak))
        samples = [max(-32768, min(32767, int(round(s * gain)))) for s in raw_samples]
    else:
        samples = list(raw_samples)
    rem = sample_count % FRAME_SAMPLES
    if rem != 0:
        samples.extend([0] * (FRAME_SAMPLES - rem))

    predictor = 0
    step_index = 0
    out = bytearray()
    seq = 0

    for offset in range(0, len(samples), FRAME_SAMPLES):
        flags = 1 if seq == 0 else 0
        out.extend(struct.pack("<HHhBB", seq & 0xFFFF, session_id & 0xFFFF, predictor, step_index, flags))

        for i in range(FRAME_PAYLOAD_BYTES):
            nibbles = [0, 0]
            for k in range(2):
                sample = samples[offset + i * 2 + k]
                step = IMA_STEP_TABLE[step_index]
                diff = sample - predictor
                nibble = 0
                if diff < 0:
                    nibble = 8
                    diff = -diff
                delta = step >> 3
                if diff >= step:
                    nibble |= 4
                    diff -= step
                    delta += step
                step >>= 1
                if diff >= step:
                    nibble |= 2
                    diff -= step
                    delta += step
                step >>= 1
                if diff >= step:
                    nibble |= 1
                    delta += step
                predictor = predictor - delta if (nibble & 8) else predictor + delta
                if predictor > 32767:
                    predictor = 32767
                elif predictor < -32768:
                    predictor = -32768
                step_index += IMA_INDEX_TABLE[nibble]
                if step_index < 0:
                    step_index = 0
                elif step_index > 88:
                    step_index = 88
                nibbles[k] = nibble
            out.append((nibbles[0] & 0x0F) | ((nibbles[1] & 0x0F) << 4))
        seq += 1

    return bytes(out)


def _synthesize_with_edge_tts(
    spoken: str,
    tmpdir: str,
    edge_voice: str = "zh-CN-XiaoxiaoNeural",
    edge_rate: str = "+5%",
) -> Optional[str]:
    """Synthesizes natural Mandarin speech via `edge_tts` (MP3 -> 16 kHz mono WAV)."""
    mp3_path = os.path.join(tmpdir, "speech.mp3")
    wav_path = os.path.join(tmpdir, "speech_16k.wav")
    cmd = [
        sys.executable,
        "-m",
        "edge_tts",
        "--voice",
        edge_voice,
        "--rate",
        edge_rate,
        "--text",
        spoken,
        "--write-media",
        mp3_path,
    ]
    proc = subprocess.run(cmd, capture_output=True, timeout=25, check=False)
    if proc.returncode != 0 or not os.path.isfile(mp3_path) or os.path.getsize(mp3_path) == 0:
        return None

    conv_cmd = [
        "afconvert",
        "-f", "WAVE",
        "-d", "LEI16@16000",
        "-c", "1",
        mp3_path,
        wav_path,
    ]
    if subprocess.run(conv_cmd, capture_output=True, timeout=25, check=False).returncode != 0:
        return None
    return wav_path


def _synthesize_with_macos_say(
    spoken: str,
    tmpdir: str,
    voice: str = "Tingting",
    rate_wpm: int = 205,
) -> Optional[str]:
    aiff_path = os.path.join(tmpdir, "speech.aiff")
    wav_path = os.path.join(tmpdir, "speech_16k.wav")
    say_cmd = ["say", "-v", voice, "-r", str(rate_wpm), "-o", aiff_path, spoken]
    if subprocess.run(say_cmd, capture_output=True, timeout=30, check=False).returncode != 0:
        return None

    conv_cmd = [
        "afconvert",
        "-f", "WAVE",
        "-d", "LEI16@16000",
        "-c", "1",
        aiff_path,
        wav_path,
    ]
    if subprocess.run(conv_cmd, capture_output=True, timeout=30, check=False).returncode != 0:
        return None
    return wav_path


def synthesize_tts_adpcm(
    reply_text: str,
    edge_voice: str = "zh-CN-XiaoxiaoNeural",
    fallback_voice: str = "Tingting",
    rate_wpm: int = 205,
    max_chars: int = 240,
) -> Optional[bytes]:
    """Synthesizes Chinese speech (edge-tts XiaoxiaoNeural, falling back to macOS Tingting)
    into 208-byte IMA-ADPCM frames for ESP32-C3 speaker playback.
    """
    spoken = clean_text_for_tts(reply_text, max_chars=max_chars)
    if not spoken:
        return None

    with tempfile.TemporaryDirectory(prefix="codex_tts_") as tmpdir:
        wav_path = _synthesize_with_edge_tts(spoken, tmpdir, edge_voice=edge_voice)
        if wav_path is None:
            wav_path = _synthesize_with_macos_say(
                spoken, tmpdir, voice=fallback_voice, rate_wpm=rate_wpm
            )
        if wav_path is None:
            return None

        with wave.open(wav_path, "rb") as wf:
            pcm_bytes = wf.readframes(wf.getnframes())
        return encode_pcm16_to_adpcm_frames(pcm_bytes)
