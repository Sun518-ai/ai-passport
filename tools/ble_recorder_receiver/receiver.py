"""PC-side BLE dual-channel voice recorder receiver & verification CLI.

Connects to an AI Passport BLE voice recorder over Nordic UART Service (NUS)
plus a dedicated binary Audio Stream TX characteristic, synchronizes time,
streams incoming IMA-ADPCM frames directly to WAV files, handles bookmarks and
clean/abrupt disconnects, and sends `rec/ack` confirmations.
"""

from __future__ import annotations

import argparse
import asyncio
from datetime import datetime
import json
import logging
from pathlib import Path
import signal
import sys
import time
from typing import Any, Callable, Dict, List, Optional, Sequence, Tuple

try:
    from bleak import BleakClient, BleakScanner
except ImportError:  # pragma: no cover - exercised when bleak is not installed
    BleakClient = None  # type: ignore[assignment]
    BleakScanner = None  # type: ignore[assignment]

from adpcm import unpack_frame
from wav_stream import SessionStats, StreamingWavSession

LOGGER = logging.getLogger("ble_recorder_receiver")

# Canonical BLE Dual-Channel Protocol UUIDs
NUS_SERVICE_UUID = "6e400001-b5a3-f393-e0a9-e50e24dcca9e"
CONTROL_RX_UUID = "6e400002-b5a3-f393-e0a9-e50e24dcca9e"  # Write: Host -> Device
CONTROL_TX_UUID = "6e400003-b5a3-f393-e0a9-e50e24dcca9e"  # Notify: Device -> Host
AUDIO_TX_UUID = "6e400004-b5a3-f393-e0a9-e50e24dcca9e"    # Notify: Device -> Host

DEFAULT_NAME_PREFIXES: Tuple[str, ...] = ("PassportRec-", "Claude-")
MAX_CONTROL_LINE_BYTES = 2048


def build_time_sync_message(
    epoch: Optional[int] = None,
    tz_offset: Optional[int] = None,
) -> bytes:
    """Build a newline-terminated `time/sync` JSON command."""
    if epoch is None:
        epoch = int(time.time())
    if tz_offset is None:
        local_offset = datetime.now().astimezone().utcoffset()
        tz_offset = int(local_offset.total_seconds()) if local_offset is not None else 0
    payload = {
        "cmd": "time/sync",
        "epoch": int(epoch),
        "tz_offset": int(tz_offset),
    }
    return (json.dumps(payload, separators=(",", ":")) + "\n").encode("utf-8")


def build_rec_ack_message(
    session_id: int,
    ok: bool,
    rx_frames: int,
    file: str = "",
    error: str = "",
) -> bytes:
    """Build a newline-terminated `rec/ack` JSON command."""
    payload = {
        "cmd": "rec/ack",
        "session_id": int(session_id),
        "ok": bool(ok),
        "rx_frames": int(rx_frames),
        "file": str(file),
        "error": str(error),
    }
    return (json.dumps(payload, separators=(",", ":")) + "\n").encode("utf-8")


class ControlLineBuffer:
    """Bounded newline-delimited UTF-8 line framer for BLE Control TX notifications."""

    def __init__(self, max_line_bytes: int = MAX_CONTROL_LINE_BYTES) -> None:
        if max_line_bytes <= 0:
            raise ValueError("max_line_bytes must be positive")
        self.max_line_bytes = max_line_bytes
        self._buf = bytearray()
        self._discarding = False
        self.oversized_lines = 0

    def feed(self, chunk: bytes) -> List[str]:
        """Feed raw bytes and return any complete decoded lines (without trailing CR/LF)."""
        lines: List[str] = []
        for b in chunk:
            if b == 0x0A:  # '\n'
                if self._discarding:
                    self._discarding = False
                    self._buf.clear()
                    continue
                raw_line = bytes(self._buf).rstrip(b"\r")
                self._buf.clear()
                if raw_line:
                    lines.append(raw_line.decode("utf-8", errors="replace"))
            else:
                if self._discarding:
                    continue
                if len(self._buf) >= self.max_line_bytes:
                    self._buf.clear()
                    self._discarding = True
                    self.oversized_lines += 1
                    LOGGER.warning(
                        "Discarding oversized control line (>%d bytes)",
                        self.max_line_bytes,
                    )
                    continue
                self._buf.append(b)
        return lines

    def reset(self) -> None:
        self._buf.clear()
        self._discarding = False


class RecorderProtocolHandler:
    """Transport-independent handler for Control JSON + Audio Stream binary frames."""

    def __init__(
        self,
        out_dir: Path,
        send_control: Callable[[bytes], None],
        filename_factory: Optional[Callable[[int], str]] = None,
    ) -> None:
        self.out_dir = Path(out_dir)
        self.out_dir.mkdir(parents=True, exist_ok=True)
        self._send_control = send_control
        self._filename_factory = filename_factory
        self._line_buffer = ControlLineBuffer()
        self.active_session: Optional[StreamingWavSession] = None
        self.completed_sessions: List[SessionStats] = []
        self.last_device_status: Optional[Dict[str, Any]] = None
        self.invalid_json_count = 0
        self.invalid_audio_frame_count = 0
        self._last_closed_session_id: Optional[int] = None

    def _make_filename(self, session_id: int) -> Optional[str]:
        if self._filename_factory is not None:
            return self._filename_factory(session_id)
        stamp = datetime.now().strftime("%Y%m%d_%H%M%S")
        return f"{stamp}.wav"

    def _start_session(self, session_id: int) -> StreamingWavSession:
        if self.active_session is not None:
            if self.active_session.session_id == session_id:
                return self.active_session
            prev = self.active_session.finalize(reason="superseded")
            self.completed_sessions.append(prev)
            self._last_closed_session_id = prev.session_id
            LOGGER.warning(
                "Superseded previous session %d (%d frames) -> %s",
                prev.session_id,
                prev.rx_frames,
                prev.file_path,
            )

        filename = self._make_filename(session_id)
        session = StreamingWavSession(
            out_dir=self.out_dir,
            session_id=session_id,
            filename=filename,
        )
        self.active_session = session
        if self._last_closed_session_id == session_id:
            self._last_closed_session_id = None
        LOGGER.info("Recording started: session=%d file=%s", session_id, session.file_path)
        return session

    def on_control_data(self, data: bytes) -> None:
        """Handle raw bytes from the Control TX notification characteristic."""
        for line in self._line_buffer.feed(data):
            self.handle_control_line(line)

    def handle_control_line(self, line: str) -> None:
        """Parse and dispatch one newline-delimited JSON control message."""
        try:
            msg = json.loads(line)
        except json.JSONDecodeError as exc:
            self.invalid_json_count += 1
            LOGGER.warning("Ignoring malformed control JSON (%s): %r", exc, line)
            return

        if not isinstance(msg, dict):
            self.invalid_json_count += 1
            LOGGER.warning("Ignoring non-object control JSON: %r", msg)
            return

        cmd = msg.get("cmd") or msg.get("event") or msg.get("type")
        if cmd == "rec/start":
            session_id = self._parse_session_id(msg)
            if session_id is None:
                LOGGER.warning("rec/start missing valid session_id: %r", msg)
                return
            self._start_session(session_id)
        elif cmd == "rec/pause":
            LOGGER.info("Recording paused: %s", msg)
        elif cmd == "rec/resume":
            LOGGER.info("Recording resumed: %s", msg)
        elif cmd == "rec/mark":
            seq = msg.get("seq")
            label = str(msg.get("label", ""))
            if self.active_session is not None:
                bm = self.active_session.add_bookmark(
                    seq=int(seq) if isinstance(seq, int) else None,
                    label=label,
                    source="control",
                )
                LOGGER.info(
                    "Bookmark recorded: session=%d t=%dms seq=%s",
                    self.active_session.session_id,
                    bm.timestamp_ms,
                    bm.seq,
                )
            else:
                LOGGER.warning("Received rec/mark with no active session: %r", msg)
        elif cmd == "rec/stop":
            self._handle_rec_stop(msg)
        elif cmd == "device/status":
            self.last_device_status = msg
            LOGGER.info("Device status: %s", msg)
        else:
            LOGGER.debug("Unhandled control message: %s", msg)

    def _parse_session_id(self, msg: Dict[str, Any]) -> Optional[int]:
        raw = msg.get("session_id")
        if isinstance(raw, bool) or not isinstance(raw, int):
            return None
        if not (0 <= raw <= 0xFFFF):
            return None
        return raw

    def _handle_rec_stop(self, msg: Dict[str, Any]) -> None:
        session_id = self._parse_session_id(msg)
        if self.active_session is None:
            sid = session_id if session_id is not None else 0
            ack = build_rec_ack_message(
                session_id=sid,
                ok=False,
                rx_frames=0,
                file="",
                error="no_active_session",
            )
            self._send_control(ack)
            LOGGER.warning("Received rec/stop for session=%d with no active session", sid)
            return

        if session_id is not None and session_id != self.active_session.session_id:
            ack = build_rec_ack_message(
                session_id=session_id,
                ok=False,
                rx_frames=0,
                file="",
                error="session_mismatch",
            )
            self._send_control(ack)
            LOGGER.warning(
                "Received rec/stop for session=%d while active session=%d",
                session_id,
                self.active_session.session_id,
            )
            return

        stats = self.active_session.finalize(reason="stop")
        self.completed_sessions.append(stats)
        self._last_closed_session_id = stats.session_id
        self.active_session = None

        ack = build_rec_ack_message(
            session_id=stats.session_id,
            ok=True,
            rx_frames=stats.rx_frames,
            file=stats.filename,
            error="",
        )
        self._send_control(ack)
        LOGGER.info(
            "Recording stopped: session=%d rx=%d dropped=%d duration=%.2fs file=%s",
            stats.session_id,
            stats.rx_frames,
            stats.dropped_frames,
            stats.duration_ms / 1000.0,
            stats.file_path,
        )

    def on_audio_data(self, data: bytes) -> None:
        """Handle one raw 208-byte binary frame from Audio Stream TX."""
        try:
            frame = unpack_frame(data)
        except ValueError as exc:
            self.invalid_audio_frame_count += 1
            LOGGER.warning("Ignoring invalid audio frame: %s", exc)
            return

        if self.active_session is None:
            if frame.session_id == self._last_closed_session_id:
                LOGGER.debug(
                    "Ignoring trailing audio frame seq=%d for closed session=%d",
                    frame.seq,
                    frame.session_id,
                )
                return
            LOGGER.warning(
                "Audio frame arrived before rec/start (session=%d seq=%d); auto-starting session",
                frame.session_id,
                frame.seq,
            )
            self._start_session(frame.session_id)

        assert self.active_session is not None
        if frame.session_id != self.active_session.session_id:
            LOGGER.warning(
                "Ignoring audio frame for session=%d while active session=%d",
                frame.session_id,
                self.active_session.session_id,
            )
            return

        self.active_session.push_frame(data)

    def on_disconnect(self) -> Optional[SessionStats]:
        """Finalize any active recording cleanly when the BLE link drops."""
        self._line_buffer.reset()
        if self.active_session is None:
            return None
        stats = self.active_session.finalize(reason="disconnect")
        self.completed_sessions.append(stats)
        self._last_closed_session_id = stats.session_id
        self.active_session = None
        LOGGER.warning(
            "Disconnected during recording; finalized partial WAV: session=%d rx=%d file=%s",
            stats.session_id,
            stats.rx_frames,
            stats.file_path,
        )
        return stats


def _matches_device(
    name: Optional[str],
    address: str,
    service_uuids: Sequence[str],
    target_device: Optional[str],
    name_prefixes: Sequence[str],
) -> bool:
    if target_device:
        target_lower = target_device.lower()
        return address.lower() == target_lower or (name or "").lower() == target_lower

    if name:
        for prefix in name_prefixes:
            if name.startswith(prefix):
                return True

    for uuid in service_uuids:
        if uuid.lower() == NUS_SERVICE_UUID:
            return True

    return False


async def scan_for_recorder(
    timeout: float = 10.0,
    target_device: Optional[str] = None,
    name_prefixes: Sequence[str] = DEFAULT_NAME_PREFIXES,
) -> Any:
    """Scan for a matching AI Passport BLE recorder device."""
    if BleakScanner is None:
        raise RuntimeError(
            "bleak is not installed. Install it with: "
            "pip install -r tools/ble_recorder_receiver/requirements.txt"
        )

    LOGGER.info(
        "Scanning for BLE recorder (prefixes=%s, service=%s, timeout=%.1fs)...",
        list(name_prefixes),
        NUS_SERVICE_UUID,
        timeout,
    )
    discovered = await BleakScanner.discover(timeout=timeout, return_adv=True)
    for device, adv in discovered.values():
        name = device.name or getattr(adv, "local_name", None)
        uuids = getattr(adv, "service_uuids", None) or []
        if _matches_device(name, device.address, uuids, target_device, name_prefixes):
            LOGGER.info("Found recorder: name=%r address=%s", name, device.address)
            return device
    return None


async def run_receiver(
    out_dir: Path,
    target_device: Optional[str] = None,
    scan_timeout: float = 10.0,
    name_prefixes: Sequence[str] = DEFAULT_NAME_PREFIXES,
    send_time_sync: bool = True,
) -> int:
    """Scan, connect, subscribe to Control TX + Audio TX, and stream WAV files."""
    if BleakClient is None or BleakScanner is None:
        LOGGER.error(
            "bleak is not installed. Install dependencies with:\n"
            "  pip install -r tools/ble_recorder_receiver/requirements.txt"
        )
        return 2

    device = await scan_for_recorder(
        timeout=scan_timeout,
        target_device=target_device,
        name_prefixes=name_prefixes,
    )
    if device is None:
        LOGGER.error("No matching BLE recorder found within %.1fs.", scan_timeout)
        return 1

    loop = asyncio.get_running_loop()
    stop_event = asyncio.Event()
    control_tx_queue: asyncio.Queue[bytes] = asyncio.Queue()

    def enqueue_control(payload: bytes) -> None:
        loop.call_soon_threadsafe(control_tx_queue.put_nowait, payload)

    handler = RecorderProtocolHandler(out_dir=out_dir, send_control=enqueue_control)

    def on_ble_disconnect(_client: Any) -> None:
        LOGGER.warning("BLE device disconnected.")
        handler.on_disconnect()
        loop.call_soon_threadsafe(stop_event.set)

    for sig in (signal.SIGINT, signal.SIGTERM):
        try:
            loop.add_signal_handler(sig, stop_event.set)
        except NotImplementedError:  # pragma: no cover - Windows fallback
            pass

    async def control_writer_task(client: Any) -> None:
        while not stop_event.is_set():
            try:
                payload = await asyncio.wait_for(control_tx_queue.get(), timeout=0.5)
            except asyncio.TimeoutError:
                continue
            try:
                await client.write_gatt_char(CONTROL_RX_UUID, payload, response=False)
                LOGGER.debug("Sent control: %s", payload.decode("utf-8", errors="replace").strip())
            except Exception as exc:
                LOGGER.error("Failed to write Control RX: %s", exc)

    try:
        async with BleakClient(device, disconnected_callback=on_ble_disconnect) as client:
            LOGGER.info("Connected to %s (%s)", device.name, device.address)

            def handle_control_notify(_sender: Any, data: bytearray) -> None:
                handler.on_control_data(bytes(data))

            def handle_audio_notify(_sender: Any, data: bytearray) -> None:
                handler.on_audio_data(bytes(data))

            await client.start_notify(CONTROL_TX_UUID, handle_control_notify)
            await client.start_notify(AUDIO_TX_UUID, handle_audio_notify)
            LOGGER.info("Subscribed to Control TX and Audio Stream TX.")

            writer = asyncio.create_task(control_writer_task(client))
            try:
                if send_time_sync:
                    enqueue_control(build_time_sync_message())
                    LOGGER.info("Queued time/sync to device.")

                LOGGER.info("Listening for recordings (saving to %s). Press Ctrl+C to stop.", out_dir)
                await stop_event.wait()
            finally:
                writer.cancel()
                try:
                    await writer
                except asyncio.CancelledError:
                    pass
                handler.on_disconnect()
                if client.is_connected:
                    try:
                        await client.stop_notify(AUDIO_TX_UUID)
                        await client.stop_notify(CONTROL_TX_UUID)
                    except Exception:
                        pass
    except Exception as exc:
        handler.on_disconnect()
        LOGGER.error("BLE session error: %s", exc)
        return 1

    return 0


def parse_args(argv: Optional[Sequence[str]] = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="PC-side BLE dual-channel voice recorder receiver for AI Passport."
    )
    parser.add_argument(
        "--out-dir",
        type=Path,
        default=Path("recordings"),
        help="Directory where received .wav files are saved (default: ./recordings)",
    )
    parser.add_argument(
        "--device",
        default=None,
        help="Optional exact BLE device name or MAC/UUID address to connect to",
    )
    parser.add_argument(
        "--name-prefix",
        action="append",
        dest="name_prefixes",
        help="BLE device name prefix to match (repeatable; default: PassportRec-, Claude-)",
    )
    parser.add_argument(
        "--scan-timeout",
        type=float,
        default=10.0,
        help="BLE scan timeout in seconds (default: 10.0)",
    )
    parser.add_argument(
        "--no-time-sync",
        action="store_true",
        help="Do not send time/sync immediately after connecting",
    )
    parser.add_argument(
        "-v",
        "--verbose",
        action="store_true",
        help="Enable debug logging",
    )
    return parser.parse_args(argv)


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = parse_args(argv)
    logging.basicConfig(
        level=logging.DEBUG if args.verbose else logging.INFO,
        format="%(asctime)s %(levelname)s %(name)s: %(message)s",
    )
    prefixes = tuple(args.name_prefixes) if args.name_prefixes else DEFAULT_NAME_PREFIXES
    return asyncio.run(
        run_receiver(
            out_dir=args.out_dir,
            target_device=args.device,
            scan_timeout=args.scan_timeout,
            name_prefixes=prefixes,
            send_time_sync=not args.no_time_sync,
        )
    )


if __name__ == "__main__":
    sys.exit(main())
