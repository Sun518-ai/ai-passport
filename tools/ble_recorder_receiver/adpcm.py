"""Pure-Python IMA-ADPCM codec and 208-byte BLE audio frame packer/unpacker.

Implements the canonical AI Passport BLE dual-channel audio frame format:
  - 25 ms @ 16 kHz mono = 400 PCM int16 samples per frame
  - 208-byte little-endian binary frame:
      0..1   (uint16): seq (0..65535, wraps)
      2..3   (uint16): session_id
      4..5   (int16):  predictor (state BEFORE encoding the 400 samples)
      6      (uint8):  step_index (0..88, state BEFORE encoding this frame)
      7      (uint8):  flags (0x01=FIRST, 0x02=BOOKMARK, 0x04=RESUMED)
      8..207 (uint8[200]): 400 4-bit IMA-ADPCM nibbles, low nibble first
                           (byte & 0x0F = even sample, (byte >> 4) & 0x0F = odd sample)
"""

from __future__ import annotations

from dataclasses import dataclass
import struct
from typing import List, Sequence, Tuple

FRAME_HEADER_FORMAT = "<HHhBB"
FRAME_HEADER_SIZE = struct.calcsize(FRAME_HEADER_FORMAT)  # 8 bytes
FRAME_PAYLOAD_SIZE = 200
FRAME_SIZE = FRAME_HEADER_SIZE + FRAME_PAYLOAD_SIZE  # 208 bytes
SAMPLES_PER_FRAME = FRAME_PAYLOAD_SIZE * 2  # 400 samples
MAX_STEP_INDEX = 88

FLAG_FIRST = 0x01
FLAG_BOOKMARK = 0x02
FLAG_RESUMED = 0x04

# Standard 89-entry IMA-ADPCM step size table (7..32767)
STEP_TABLE: Tuple[int, ...] = (
    7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
    19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
    50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
    130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
    337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
    876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
    2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
    5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
    15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767,
)

# Standard 16-entry IMA-ADPCM index adjustment table
INDEX_TABLE: Tuple[int, ...] = (
    -1, -1, -1, -1, 2, 4, 6, 8,
    -1, -1, -1, -1, 2, 4, 6, 8,
)


def _clamp_int16(value: int) -> int:
    if value > 32767:
        return 32767
    if value < -32768:
        return -32768
    return value


def _clamp_step_index(index: int) -> int:
    if index < 0:
        return 0
    if index > MAX_STEP_INDEX:
        return MAX_STEP_INDEX
    return index


def _validate_step_index(step_index: int) -> None:
    if not (0 <= step_index <= MAX_STEP_INDEX):
        raise ValueError(
            f"Invalid IMA-ADPCM step_index {step_index}: must be in 0..{MAX_STEP_INDEX}"
        )


def _validate_predictor(predictor: int) -> None:
    if not (-32768 <= predictor <= 32767):
        raise ValueError(
            f"Invalid IMA-ADPCM predictor {predictor}: must be in -32768..32767"
        )


@dataclass(frozen=True)
class AudioFrame:
    """Unpacked 208-byte BLE audio stream frame."""

    seq: int
    session_id: int
    predictor: int
    step_index: int
    flags: int
    payload: bytes


@dataclass
class AdpcmState:
    """Mutable IMA-ADPCM encoder/decoder state."""

    predictor: int = 0
    step_index: int = 0

    def __post_init__(self) -> None:
        _validate_predictor(self.predictor)
        _validate_step_index(self.step_index)

    def encode_sample(self, sample: int) -> int:
        """Encode one signed 16-bit PCM sample into a 4-bit IMA-ADPCM nibble."""
        sample = _clamp_int16(sample)
        diff = sample - self.predictor
        if diff < 0:
            code = 8
            diff = -diff
        else:
            code = 0

        step = STEP_TABLE[self.step_index]
        vpdiff = step >> 3

        if diff >= step:
            code |= 4
            diff -= step
            vpdiff += step
        step_half = step >> 1
        if diff >= step_half:
            code |= 2
            diff -= step_half
            vpdiff += step_half
        step_quarter = step >> 2
        if diff >= step_quarter:
            code |= 1
            vpdiff += step_quarter

        if code & 8:
            self.predictor = _clamp_int16(self.predictor - vpdiff)
        else:
            self.predictor = _clamp_int16(self.predictor + vpdiff)

        self.step_index = _clamp_step_index(self.step_index + INDEX_TABLE[code])
        return code

    def decode_sample(self, code: int) -> int:
        """Decode one 4-bit IMA-ADPCM nibble into a signed 16-bit PCM sample."""
        code &= 0x0F
        step = STEP_TABLE[self.step_index]
        vpdiff = step >> 3
        if code & 4:
            vpdiff += step
        if code & 2:
            vpdiff += step >> 1
        if code & 1:
            vpdiff += step >> 2

        if code & 8:
            self.predictor = _clamp_int16(self.predictor - vpdiff)
        else:
            self.predictor = _clamp_int16(self.predictor + vpdiff)

        self.step_index = _clamp_step_index(self.step_index + INDEX_TABLE[code])
        return self.predictor


def encode_block(
    samples: Sequence[int],
    predictor: int = 0,
    step_index: int = 0,
) -> Tuple[bytes, int, int]:
    """Encode an even number of int16 PCM samples into packed IMA-ADPCM bytes.

    Low nibble holds the even sample, high nibble holds the odd sample.
    Returns (encoded_bytes, new_predictor, new_step_index).
    """
    if len(samples) % 2 != 0:
        raise ValueError(f"Sample count must be even, got {len(samples)}")

    state = AdpcmState(predictor=predictor, step_index=step_index)
    out = bytearray(len(samples) // 2)
    for i in range(0, len(samples), 2):
        low = state.encode_sample(samples[i])
        high = state.encode_sample(samples[i + 1])
        out[i // 2] = (low & 0x0F) | ((high & 0x0F) << 4)
    return bytes(out), state.predictor, state.step_index


def decode_block(
    payload: bytes,
    predictor: int,
    step_index: int,
) -> Tuple[List[int], int, int]:
    """Decode packed IMA-ADPCM bytes (low nibble first) into int16 PCM samples.

    Returns (samples, new_predictor, new_step_index).
    """
    state = AdpcmState(predictor=predictor, step_index=step_index)
    samples: List[int] = []
    append = samples.append
    for byte in payload:
        append(state.decode_sample(byte & 0x0F))
        append(state.decode_sample((byte >> 4) & 0x0F))
    return samples, state.predictor, state.step_index


def decode_block_pcm16(payload: bytes, predictor: int, step_index: int) -> bytes:
    """Decode packed IMA-ADPCM bytes directly into little-endian int16 PCM bytes."""
    samples, _, _ = decode_block(payload, predictor, step_index)
    return struct.pack(f"<{len(samples)}h", *samples)


def pack_frame(
    seq: int,
    session_id: int,
    predictor: int,
    step_index: int,
    flags: int,
    payload: bytes,
) -> bytes:
    """Pack a validated 208-byte BLE audio stream frame."""
    if not (0 <= seq <= 0xFFFF):
        raise ValueError(f"Invalid seq {seq}: must be in 0..65535")
    if not (0 <= session_id <= 0xFFFF):
        raise ValueError(f"Invalid session_id {session_id}: must be in 0..65535")
    _validate_predictor(predictor)
    _validate_step_index(step_index)
    if not (0 <= flags <= 0xFF):
        raise ValueError(f"Invalid flags {flags}: must be in 0..255")
    if len(payload) != FRAME_PAYLOAD_SIZE:
        raise ValueError(
            f"Invalid payload length {len(payload)}: expected {FRAME_PAYLOAD_SIZE} bytes"
        )

    header = struct.pack(
        FRAME_HEADER_FORMAT,
        seq,
        session_id,
        predictor,
        step_index,
        flags,
    )
    return header + bytes(payload)


def encode_frame(
    seq: int,
    session_id: int,
    samples: Sequence[int],
    state: AdpcmState,
    flags: int = 0,
) -> bytes:
    """Encode 400 PCM samples into a 208-byte frame, advancing `state` in place.

    The frame header stores `state.predictor` and `state.step_index` BEFORE
    encoding the 400 samples, matching the firmware contract.
    """
    if len(samples) != SAMPLES_PER_FRAME:
        raise ValueError(
            f"Expected {SAMPLES_PER_FRAME} samples per frame, got {len(samples)}"
        )

    start_predictor = state.predictor
    start_step_index = state.step_index
    payload, new_predictor, new_step_index = encode_block(
        samples,
        predictor=start_predictor,
        step_index=start_step_index,
    )
    state.predictor = new_predictor
    state.step_index = new_step_index
    return pack_frame(
        seq=seq,
        session_id=session_id,
        predictor=start_predictor,
        step_index=start_step_index,
        flags=flags,
        payload=payload,
    )


def unpack_frame(data: bytes) -> AudioFrame:
    """Unpack and validate a 208-byte BLE audio stream frame."""
    if len(data) != FRAME_SIZE:
        raise ValueError(
            f"Invalid audio frame length {len(data)}: expected {FRAME_SIZE} bytes"
        )
    seq, session_id, predictor, step_index, flags = struct.unpack_from(
        FRAME_HEADER_FORMAT, data, 0
    )
    _validate_step_index(step_index)
    payload = bytes(data[FRAME_HEADER_SIZE:])
    return AudioFrame(
        seq=seq,
        session_id=session_id,
        predictor=predictor,
        step_index=step_index,
        flags=flags,
        payload=payload,
    )


def decode_frame(data: bytes) -> Tuple[AudioFrame, bytes]:
    """Unpack a 208-byte audio frame and decode it into 800 bytes of int16 LE PCM."""
    frame = unpack_frame(data)
    pcm_bytes = decode_block_pcm16(frame.payload, frame.predictor, frame.step_index)
    return frame, pcm_bytes
