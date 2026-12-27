"""Streaming WAV writer with packet-loss concealment and safe finalization.

Writes a 44-byte placeholder PCM WAV header on session start, appends decoded
16 kHz / 16-bit / mono PCM frames as BLE audio notifications arrive, handles
uint16 sequence wrap-around and missing-frame silence insertion, tracks
bookmarks, and finalizes the RIFF/data sizes cleanly on stop or abrupt
disconnect.
"""

from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime
import json
from pathlib import Path
import struct
from typing import BinaryIO, List, Optional, Tuple, Union

from adpcm import (
    AudioFrame,
    FLAG_BOOKMARK,
    SAMPLES_PER_FRAME,
    decode_frame,
)

SAMPLE_RATE = 16000
CHANNELS = 1
BITS_PER_SAMPLE = 16
BYTES_PER_SAMPLE = BITS_PER_SAMPLE // 8
FRAME_PCM_BYTES = SAMPLES_PER_FRAME * BYTES_PER_SAMPLE  # 800 bytes (25 ms)
FRAME_DURATION_MS = (SAMPLES_PER_FRAME * 1000) // SAMPLE_RATE  # 25 ms
WAV_HEADER_SIZE = 44

# Cap silence insertion per single sequence gap so a corrupted/bogus seq jump
# cannot fill the disk (400 frames = 10 seconds).
DEFAULT_MAX_SILENCE_INSERT_FRAMES = 400
_SILENCE_FRAME = b"\x00" * FRAME_PCM_BYTES


def build_wav_header(
    data_size: int,
    sample_rate: int = SAMPLE_RATE,
    channels: int = CHANNELS,
    bits_per_sample: int = BITS_PER_SAMPLE,
) -> bytes:
    """Build a standard 44-byte PCM WAV header for the given data byte count."""
    if data_size < 0 or data_size > 0xFFFFFFFF - 36:
        raise ValueError(f"WAV data_size out of 32-bit RIFF range: {data_size}")
    byte_rate = sample_rate * channels * (bits_per_sample // 8)
    block_align = channels * (bits_per_sample // 8)
    riff_size = 36 + data_size
    return struct.pack(
        "<4sI4s4sIHHIIHH4sI",
        b"RIFF",
        riff_size,
        b"WAVE",
        b"fmt ",
        16,  # PCM fmt chunk size
        1,  # PCM audio format
        channels,
        sample_rate,
        byte_rate,
        block_align,
        bits_per_sample,
        b"data",
        data_size,
    )


@dataclass(frozen=True)
class Bookmark:
    """Bookmark recorded during a streaming audio session."""

    seq: Optional[int]
    frame_index: int
    timestamp_ms: int
    source: str
    label: str = ""

    def to_dict(self) -> dict:
        return {
            "seq": self.seq,
            "frame_index": self.frame_index,
            "timestamp_ms": self.timestamp_ms,
            "source": self.source,
            "label": self.label,
        }


@dataclass(frozen=True)
class SessionStats:
    """Summary of a recording session."""

    session_id: int
    file_path: Path
    filename: str
    rx_frames: int
    dropped_frames: int
    duplicate_or_reordered_frames: int
    inserted_silence_frames: int
    total_written_frames: int
    data_bytes: int
    duration_ms: int
    bookmarks: Tuple[Bookmark, ...]
    finalized: bool
    finalize_reason: Optional[str]


class StreamingWavSession:
    """Streams decoded BLE IMA-ADPCM frames directly to a `.wav` file."""

    def __init__(
        self,
        out_dir: Union[str, Path],
        session_id: int,
        filename: Optional[str] = None,
        sample_rate: int = SAMPLE_RATE,
        max_silence_insert_frames: int = DEFAULT_MAX_SILENCE_INSERT_FRAMES,
        save_bookmarks_file: bool = True,
    ) -> None:
        if not (0 <= session_id <= 0xFFFF):
            raise ValueError(f"Invalid session_id {session_id}: must be in 0..65535")
        if max_silence_insert_frames < 0:
            raise ValueError("max_silence_insert_frames must be >= 0")

        self.out_dir = Path(out_dir)
        self.out_dir.mkdir(parents=True, exist_ok=True)
        self.session_id = session_id
        self.sample_rate = sample_rate
        self.max_silence_insert_frames = max_silence_insert_frames
        self.save_bookmarks_file = save_bookmarks_file

        if filename is None:
            stamp = datetime.now().strftime("%Y%m%d_%H%M%S")
            filename = f"{stamp}_s{session_id}.wav"
        self.filename = filename
        self.file_path = self.out_dir / self.filename

        self._fh: Optional[BinaryIO] = open(self.file_path, "wb")
        self._fh.write(build_wav_header(0, sample_rate=self.sample_rate))
        self._fh.flush()

        self._expected_seq: Optional[int] = None
        self._last_rx_seq: Optional[int] = None
        self.rx_frames = 0
        self.dropped_frames = 0
        self.duplicate_or_reordered_frames = 0
        self.inserted_silence_frames = 0
        self.total_written_frames = 0
        self.data_bytes = 0
        self._bookmarks: List[Bookmark] = []
        self._finalized = False
        self._finalize_reason: Optional[str] = None

    @property
    def finalized(self) -> bool:
        return self._finalized

    @property
    def bookmarks(self) -> List[Bookmark]:
        return list(self._bookmarks)

    def __enter__(self) -> "StreamingWavSession":
        return self

    def __exit__(self, exc_type, exc, tb) -> None:
        if not self._finalized:
            self.finalize(reason="disconnect")

    def push_frame(self, raw_frame: bytes) -> AudioFrame:
        """Decode and append one 208-byte BLE audio frame.

        Handles uint16 seq wrap-around, inserts silence for missing frames
        (capped by `max_silence_insert_frames`), ignores duplicate/reordered
        frames behind `expected_seq`, and records FLAG_BOOKMARK markers.
        """
        if self._finalized or self._fh is None:
            raise RuntimeError("Cannot push audio frame to a finalized session")

        frame, pcm_bytes = decode_frame(raw_frame)
        if frame.session_id != self.session_id:
            raise ValueError(
                f"Frame session_id {frame.session_id} does not match "
                f"active session {self.session_id}"
            )

        if self._expected_seq is None:
            self._expected_seq = (frame.seq + 1) & 0xFFFF
        else:
            delta = (frame.seq - self._expected_seq) & 0xFFFF
            if delta == 0:
                self._expected_seq = (frame.seq + 1) & 0xFFFF
            elif delta < 0x8000:
                # Forward jump: `delta` frames were dropped before this frame.
                self.dropped_frames += delta
                silence_frames = min(delta, self.max_silence_insert_frames)
                if silence_frames > 0:
                    self._fh.write(_SILENCE_FRAME * silence_frames)
                    self.inserted_silence_frames += silence_frames
                    self.total_written_frames += silence_frames
                    self.data_bytes += silence_frames * FRAME_PCM_BYTES
                self._expected_seq = (frame.seq + 1) & 0xFFFF
            else:
                # Backward jump in modular uint16 arithmetic: duplicate or late packet.
                self.duplicate_or_reordered_frames += 1
                return frame

        frame_index = self.total_written_frames
        self._fh.write(pcm_bytes)
        self.rx_frames += 1
        self.total_written_frames += 1
        self.data_bytes += len(pcm_bytes)
        self._last_rx_seq = frame.seq

        if frame.flags & FLAG_BOOKMARK:
            self._bookmarks.append(
                Bookmark(
                    seq=frame.seq,
                    frame_index=frame_index,
                    timestamp_ms=frame_index * FRAME_DURATION_MS,
                    source="frame_flag",
                )
            )

        return frame

    def add_bookmark(
        self,
        seq: Optional[int] = None,
        label: str = "",
        source: str = "control",
    ) -> Bookmark:
        """Record a bookmark at the current stream position (e.g. on `rec/mark`)."""
        bm = Bookmark(
            seq=seq if seq is not None else self._last_rx_seq,
            frame_index=self.total_written_frames,
            timestamp_ms=self.total_written_frames * FRAME_DURATION_MS,
            source=source,
            label=label,
        )
        self._bookmarks.append(bm)
        return bm

    def stats(self) -> SessionStats:
        return SessionStats(
            session_id=self.session_id,
            file_path=self.file_path,
            filename=self.filename,
            rx_frames=self.rx_frames,
            dropped_frames=self.dropped_frames,
            duplicate_or_reordered_frames=self.duplicate_or_reordered_frames,
            inserted_silence_frames=self.inserted_silence_frames,
            total_written_frames=self.total_written_frames,
            data_bytes=self.data_bytes,
            duration_ms=self.total_written_frames * FRAME_DURATION_MS,
            bookmarks=tuple(self._bookmarks),
            finalized=self._finalized,
            finalize_reason=self._finalize_reason,
        )

    def finalize(self, reason: str = "stop") -> SessionStats:
        """Rewrite the 44-byte WAV header with final sizes and close the file.

        Idempotent: calling finalize() more than once returns the finalized stats.
        """
        if self._finalized:
            return self.stats()

        try:
            if self._fh is not None:
                self._fh.flush()
                self._fh.seek(0)
                self._fh.write(
                    build_wav_header(self.data_bytes, sample_rate=self.sample_rate)
                )
                self._fh.flush()
                self._fh.close()
        finally:
            self._fh = None
            self._finalized = True
            self._finalize_reason = reason

        if self.save_bookmarks_file and self._bookmarks:
            sidecar = self.file_path.with_suffix(".bookmarks.json")
            payload = {
                "session_id": self.session_id,
                "wav_file": self.filename,
                "finalize_reason": reason,
                "duration_ms": self.total_written_frames * FRAME_DURATION_MS,
                "bookmarks": [bm.to_dict() for bm in self._bookmarks],
            }
            sidecar.write_text(json.dumps(payload, indent=2) + "\n", encoding="utf-8")

        return self.stats()
