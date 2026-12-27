"""Unit tests for the PC-side BLE voice recorder receiver."""

from __future__ import annotations

import json
import math
from pathlib import Path
import struct
import sys
import tempfile
import unittest
import wave

# Allow running both via `unittest discover -s tools/ble_recorder_receiver`
# and directly from the repository root.
_THIS_DIR = str(Path(__file__).resolve().parent)
if _THIS_DIR not in sys.path:
    sys.path.insert(0, _THIS_DIR)

from adpcm import (
    AdpcmState,
    FLAG_BOOKMARK,
    FLAG_FIRST,
    FLAG_RESUMED,
    FRAME_PAYLOAD_SIZE,
    FRAME_SIZE,
    MAX_STEP_INDEX,
    SAMPLES_PER_FRAME,
    decode_block,
    decode_frame,
    encode_block,
    encode_frame,
    pack_frame,
    unpack_frame,
)
from receiver import (
    ControlLineBuffer,
    RecorderProtocolHandler,
    build_rec_ack_message,
    build_time_sync_message,
)
from wav_stream import (
    FRAME_PCM_BYTES,
    SAMPLE_RATE,
    StreamingWavSession,
)


def _generate_sine_samples(
    count: int,
    freq_hz: float = 1000.0,
    amplitude: int = 16000,
    sample_rate: int = SAMPLE_RATE,
    offset: int = 0,
) -> list[int]:
    return [
        int(round(amplitude * math.sin(2.0 * math.pi * freq_hz * (offset + i) / sample_rate)))
        for i in range(count)
    ]


class TestImaAdpcm(unittest.TestCase):
    def test_roundtrip_sine_wave(self) -> None:
        samples = _generate_sine_samples(SAMPLES_PER_FRAME * 3, freq_hz=440.0, amplitude=18000)
        encoded, enc_pred, enc_idx = encode_block(samples, predictor=0, step_index=0)
        self.assertEqual(len(encoded), len(samples) // 2)

        decoded, dec_pred, dec_idx = decode_block(encoded, predictor=0, step_index=0)
        self.assertEqual(len(decoded), len(samples))
        self.assertEqual(dec_pred, enc_pred)
        self.assertEqual(dec_idx, enc_idx)

        # Verify waveform fidelity: overall SNR > 20 dB (includes initial step_index=0
        # ramp-up) and steady-state SNR after ramp-up > 30 dB.
        signal_power = sum(s * s for s in samples)
        noise_power = sum((a - b) ** 2 for a, b in zip(samples, decoded))
        self.assertGreater(noise_power, 0)
        snr_db = 10.0 * math.log10(signal_power / noise_power)
        self.assertGreater(snr_db, 20.0)

        steady_sig = sum(s * s for s in samples[64:])
        steady_noise = sum((a - b) ** 2 for a, b in zip(samples[64:], decoded[64:]))
        self.assertGreater(steady_noise, 0)
        steady_snr_db = 10.0 * math.log10(steady_sig / steady_noise)
        self.assertGreater(steady_snr_db, 30.0)

    def test_roundtrip_silence(self) -> None:
        samples = [0] * SAMPLES_PER_FRAME
        encoded, enc_pred, enc_idx = encode_block(samples)
        decoded, dec_pred, dec_idx = decode_block(encoded, predictor=0, step_index=0)
        self.assertEqual(dec_pred, enc_pred)
        self.assertEqual(dec_idx, enc_idx)
        # IMA-ADPCM on all zeros oscillates tightly around 0 within +/- step_table[0] (7)
        self.assertTrue(all(abs(s) <= 7 for s in decoded))

    def test_full_scale_clipping_and_clamping(self) -> None:
        samples = [32767, 32767, -32768, -32768] * (SAMPLES_PER_FRAME // 4)
        encoded, enc_pred, enc_idx = encode_block(samples, predictor=32767, step_index=MAX_STEP_INDEX)
        decoded, dec_pred, dec_idx = decode_block(
            encoded, predictor=32767, step_index=MAX_STEP_INDEX
        )
        self.assertEqual(dec_pred, enc_pred)
        self.assertEqual(dec_idx, enc_idx)
        self.assertTrue(0 <= dec_idx <= MAX_STEP_INDEX)
        self.assertTrue(all(-32768 <= s <= 32767 for s in decoded))


class TestAudioFramePackUnpack(unittest.TestCase):
    def test_pack_unpack_exact_layout(self) -> None:
        payload = bytes(range(FRAME_PAYLOAD_SIZE))
        raw = pack_frame(
            seq=0x1234,
            session_id=0x0007,
            predictor=-12345,
            step_index=42,
            flags=FLAG_FIRST | FLAG_BOOKMARK,
            payload=payload,
        )
        self.assertEqual(len(raw), FRAME_SIZE)
        # Verify little-endian header bytes directly
        self.assertEqual(
            raw[:8],
            struct.pack("<HHhBB", 0x1234, 0x0007, -12345, 42, FLAG_FIRST | FLAG_BOOKMARK),
        )
        self.assertEqual(raw[8:], payload)

        frame = unpack_frame(raw)
        self.assertEqual(frame.seq, 0x1234)
        self.assertEqual(frame.session_id, 0x0007)
        self.assertEqual(frame.predictor, -12345)
        self.assertEqual(frame.step_index, 42)
        self.assertEqual(frame.flags, FLAG_FIRST | FLAG_BOOKMARK)
        self.assertEqual(frame.payload, payload)

    def test_low_nibble_first_ordering(self) -> None:
        # Even sample = +1000, odd sample = -1000
        state = AdpcmState(predictor=0, step_index=10)
        even_code = state.encode_sample(1000)
        odd_code = state.encode_sample(-1000)
        encoded, _, _ = encode_block([1000, -1000], predictor=0, step_index=10)
        self.assertEqual(len(encoded), 1)
        self.assertEqual(encoded[0] & 0x0F, even_code)
        self.assertEqual((encoded[0] >> 4) & 0x0F, odd_code)

    def test_reject_invalid_frames(self) -> None:
        valid_payload = b"\x00" * FRAME_PAYLOAD_SIZE
        valid_frame = pack_frame(0, 1, 0, 0, 0, valid_payload)

        # Too short / too long
        with self.assertRaises(ValueError):
            unpack_frame(valid_frame[:-1])
        with self.assertRaises(ValueError):
            unpack_frame(valid_frame + b"\x00")

        # step_index > 88
        bad_step = bytearray(valid_frame)
        bad_step[6] = 89
        with self.assertRaises(ValueError):
            unpack_frame(bytes(bad_step))

        with self.assertRaises(ValueError):
            pack_frame(0, 1, 0, 89, 0, valid_payload)

        with self.assertRaises(ValueError):
            pack_frame(0, 1, 0, 0, 0, b"\x00" * (FRAME_PAYLOAD_SIZE - 1))


class TestStreamingWavSession(unittest.TestCase):
    def test_packet_loss_silence_insertion_and_lossless_recovery(self) -> None:
        enc_state = AdpcmState(predictor=0, step_index=0)
        frames: list[bytes] = []
        ref_pcm: list[bytes] = []

        for seq in range(5):
            samples = _generate_sine_samples(
                SAMPLES_PER_FRAME,
                freq_hz=800.0,
                amplitude=15000,
                offset=seq * SAMPLES_PER_FRAME,
            )
            raw = encode_frame(
                seq=seq,
                session_id=3,
                samples=samples,
                state=enc_state,
                flags=FLAG_FIRST if seq == 0 else 0,
            )
            frames.append(raw)
            _, pcm = decode_frame(raw)
            ref_pcm.append(pcm)

        with tempfile.TemporaryDirectory() as tmpdir:
            session = StreamingWavSession(tmpdir, session_id=3, filename="loss_test.wav")
            # Deliver seq 0, drop seq 1 & 2, deliver seq 3 & 4
            session.push_frame(frames[0])
            session.push_frame(frames[3])
            session.push_frame(frames[4])
            stats = session.finalize(reason="stop")

            self.assertEqual(stats.rx_frames, 3)
            self.assertEqual(stats.dropped_frames, 2)
            self.assertEqual(stats.inserted_silence_frames, 2)
            self.assertEqual(stats.total_written_frames, 5)
            self.assertEqual(stats.duration_ms, 125)

            with wave.open(str(stats.file_path), "rb") as wf:
                self.assertEqual(wf.getnchannels(), 1)
                self.assertEqual(wf.getsampwidth(), 2)
                self.assertEqual(wf.getframerate(), SAMPLE_RATE)
                self.assertEqual(wf.getnframes(), 5 * SAMPLES_PER_FRAME)
                all_pcm = wf.readframes(5 * SAMPLES_PER_FRAME)

            # Frame 0 matches exactly
            self.assertEqual(all_pcm[0:FRAME_PCM_BYTES], ref_pcm[0])
            # Frames 1 & 2 are pure silence
            self.assertEqual(
                all_pcm[FRAME_PCM_BYTES : 3 * FRAME_PCM_BYTES],
                b"\x00" * (2 * FRAME_PCM_BYTES),
            )
            # Frames 3 & 4 recovered losslessly from frame 3's header predictor/step_index
            self.assertEqual(all_pcm[3 * FRAME_PCM_BYTES : 4 * FRAME_PCM_BYTES], ref_pcm[3])
            self.assertEqual(all_pcm[4 * FRAME_PCM_BYTES : 5 * FRAME_PCM_BYTES], ref_pcm[4])

    def test_huge_bogus_seq_jump_is_capped(self) -> None:
        enc_state = AdpcmState()
        f0 = encode_frame(0, 1, [0] * SAMPLES_PER_FRAME, enc_state)
        f5000 = encode_frame(5000, 1, [0] * SAMPLES_PER_FRAME, enc_state)

        with tempfile.TemporaryDirectory() as tmpdir:
            session = StreamingWavSession(
                tmpdir,
                session_id=1,
                filename="cap.wav",
                max_silence_insert_frames=10,
            )
            session.push_frame(f0)
            session.push_frame(f5000)
            stats = session.finalize(reason="stop")

            self.assertEqual(stats.dropped_frames, 4999)
            self.assertEqual(stats.inserted_silence_frames, 10)
            self.assertEqual(stats.total_written_frames, 12)

    def test_uint16_seq_wrap_around(self) -> None:
        enc_state = AdpcmState()
        seqs = [65534, 65535, 0, 1]
        raw_frames = [
            encode_frame(
                seq=s,
                session_id=9,
                samples=_generate_sine_samples(SAMPLES_PER_FRAME, offset=i * SAMPLES_PER_FRAME),
                state=enc_state,
            )
            for i, s in enumerate(seqs)
        ]

        with tempfile.TemporaryDirectory() as tmpdir:
            session = StreamingWavSession(tmpdir, session_id=9, filename="wrap.wav")
            for raw in raw_frames:
                session.push_frame(raw)
            # Send a duplicate of 65535 (behind expected_seq=2 in uint16 modular space)
            session.push_frame(raw_frames[1])
            stats = session.finalize(reason="stop")

            self.assertEqual(stats.rx_frames, 4)
            self.assertEqual(stats.dropped_frames, 0)
            self.assertEqual(stats.duplicate_or_reordered_frames, 1)
            self.assertEqual(stats.total_written_frames, 4)

    def test_uint16_wrap_around_with_drop(self) -> None:
        enc_state = AdpcmState()
        f_last = encode_frame(65535, 2, [0] * SAMPLES_PER_FRAME, enc_state)
        # Drop seq=0
        f_one = encode_frame(1, 2, [0] * SAMPLES_PER_FRAME, enc_state, flags=FLAG_RESUMED)

        with tempfile.TemporaryDirectory() as tmpdir:
            session = StreamingWavSession(tmpdir, session_id=2, filename="wrap_drop.wav")
            session.push_frame(f_last)
            session.push_frame(f_one)
            stats = session.finalize(reason="stop")

            self.assertEqual(stats.rx_frames, 2)
            self.assertEqual(stats.dropped_frames, 1)
            self.assertEqual(stats.inserted_silence_frames, 1)
            self.assertEqual(stats.total_written_frames, 3)

    def test_abrupt_disconnect_finalizes_playable_wav(self) -> None:
        enc_state = AdpcmState()
        frames = [
            encode_frame(
                seq=i,
                session_id=5,
                samples=_generate_sine_samples(SAMPLES_PER_FRAME, offset=i * SAMPLES_PER_FRAME),
                state=enc_state,
                flags=FLAG_BOOKMARK if i == 2 else 0,
            )
            for i in range(4)
        ]

        with tempfile.TemporaryDirectory() as tmpdir:
            session = StreamingWavSession(tmpdir, session_id=5, filename="disconnect.wav")
            for f in frames:
                session.push_frame(f)
            stats = session.finalize(reason="disconnect")

            self.assertTrue(stats.finalized)
            self.assertEqual(stats.finalize_reason, "disconnect")
            self.assertEqual(len(stats.bookmarks), 1)
            self.assertEqual(stats.bookmarks[0].seq, 2)
            self.assertEqual(stats.bookmarks[0].timestamp_ms, 50)

            # Verify WAV is valid and readable with Python's built-in wave module
            with wave.open(str(stats.file_path), "rb") as wf:
                self.assertEqual(wf.getnchannels(), 1)
                self.assertEqual(wf.getsampwidth(), 2)
                self.assertEqual(wf.getframerate(), SAMPLE_RATE)
                self.assertEqual(wf.getnframes(), 4 * SAMPLES_PER_FRAME)
                pcm = wf.readframes(4 * SAMPLES_PER_FRAME)
                self.assertEqual(len(pcm), 4 * FRAME_PCM_BYTES)


class TestControlFramingAndProtocolHandler(unittest.TestCase):
    def test_control_line_buffer_fragmentation_and_oversize(self) -> None:
        buf = ControlLineBuffer(max_line_bytes=32)
        self.assertEqual(buf.feed(b'{"cmd":"rec/'), [])
        self.assertEqual(
            buf.feed(b'start"}\n{"cmd":"rec/mark"}\r\n'),
            ['{"cmd":"rec/start"}', '{"cmd":"rec/mark"}'],
        )

        # Oversized line is discarded cleanly without breaking the next line
        self.assertEqual(buf.feed(b"x" * 50 + b'\n{"cmd":"ok"}\n'), ['{"cmd":"ok"}'])
        self.assertEqual(buf.oversized_lines, 1)

    def test_message_builders(self) -> None:
        ts = build_time_sync_message(epoch=1797926800, tz_offset=28800)
        self.assertTrue(ts.endswith(b"\n"))
        self.assertEqual(
            json.loads(ts.decode("utf-8")),
            {"cmd": "time/sync", "epoch": 1797926800, "tz_offset": 28800},
        )

        ack = build_rec_ack_message(
            session_id=1,
            ok=True,
            rx_frames=400,
            file="20261222_161000.wav",
            error="",
        )
        self.assertTrue(ack.endswith(b"\n"))
        self.assertEqual(
            json.loads(ack.decode("utf-8")),
            {
                "cmd": "rec/ack",
                "session_id": 1,
                "ok": True,
                "rx_frames": 400,
                "file": "20261222_161000.wav",
                "error": "",
            },
        )

    def test_full_recording_lifecycle_and_rec_ack(self) -> None:
        sent: list[bytes] = []
        enc_state = AdpcmState()

        with tempfile.TemporaryDirectory() as tmpdir:
            handler = RecorderProtocolHandler(
                out_dir=Path(tmpdir),
                send_control=sent.append,
                filename_factory=lambda sid: f"20261222_161000_s{sid}.wav",
            )

            # Fragmented rec/start + device/status
            start_msg = b'{"cmd":"rec/start","session_id":1}\n{"cmd":"device/status","battery":85}\n'
            handler.on_control_data(start_msg[:15])
            handler.on_control_data(start_msg[15:])

            self.assertIsNotNone(handler.active_session)
            self.assertEqual(handler.last_device_status, {"cmd": "device/status", "battery": 85})

            # Stream 3 audio frames + control bookmark
            for seq in range(3):
                frame = encode_frame(
                    seq=seq,
                    session_id=1,
                    samples=_generate_sine_samples(SAMPLES_PER_FRAME, offset=seq * SAMPLES_PER_FRAME),
                    state=enc_state,
                    flags=FLAG_FIRST if seq == 0 else 0,
                )
                handler.on_audio_data(frame)

            handler.on_control_data(b'{"cmd":"rec/mark","seq":2,"label":"important"}\n')
            handler.on_control_data(b'{"cmd":"rec/stop","session_id":1}\n')

            self.assertIsNone(handler.active_session)
            self.assertEqual(len(handler.completed_sessions), 1)
            stats = handler.completed_sessions[0]
            self.assertEqual(stats.rx_frames, 3)
            self.assertEqual(len(stats.bookmarks), 1)
            self.assertEqual(stats.bookmarks[0].label, "important")

            # Verify rec/ack sent to device
            self.assertEqual(len(sent), 1)
            self.assertTrue(sent[0].endswith(b"\n"))
            ack_obj = json.loads(sent[0].decode("utf-8"))
            self.assertEqual(
                ack_obj,
                {
                    "cmd": "rec/ack",
                    "session_id": 1,
                    "ok": True,
                    "rx_frames": 3,
                    "file": "20261222_161000_s1.wav",
                    "error": "",
                },
            )

            # Verify WAV is playable with standard wave module
            with wave.open(str(stats.file_path), "rb") as wf:
                self.assertEqual(wf.getnframes(), 3 * SAMPLES_PER_FRAME)

            # Verify bookmarks sidecar was created
            sidecar = stats.file_path.with_suffix(".bookmarks.json")
            self.assertTrue(sidecar.exists())
            sidecar_data = json.loads(sidecar.read_text(encoding="utf-8"))
            self.assertEqual(sidecar_data["bookmarks"][0]["label"], "important")

    def test_handler_disconnect_finalizes_active_session(self) -> None:
        sent: list[bytes] = []
        enc_state = AdpcmState()

        with tempfile.TemporaryDirectory() as tmpdir:
            handler = RecorderProtocolHandler(
                out_dir=Path(tmpdir),
                send_control=sent.append,
                filename_factory=lambda sid: f"abrupt_s{sid}.wav",
            )
            handler.on_control_data(b'{"cmd":"rec/start","session_id":4}\n')
            handler.on_audio_data(
                encode_frame(0, 4, _generate_sine_samples(SAMPLES_PER_FRAME), enc_state)
            )
            handler.on_audio_data(
                encode_frame(1, 4, _generate_sine_samples(SAMPLES_PER_FRAME), enc_state)
            )

            stats = handler.on_disconnect()
            self.assertIsNotNone(stats)
            assert stats is not None
            self.assertEqual(stats.finalize_reason, "disconnect")
            self.assertEqual(stats.rx_frames, 2)

            with wave.open(str(stats.file_path), "rb") as wf:
                self.assertEqual(wf.getnchannels(), 1)
                self.assertEqual(wf.getsampwidth(), 2)
                self.assertEqual(wf.getframerate(), SAMPLE_RATE)
                self.assertEqual(wf.getnframes(), 2 * SAMPLES_PER_FRAME)


if __name__ == "__main__":
    unittest.main()
