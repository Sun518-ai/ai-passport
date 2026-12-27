# BLE Voice Recorder Receiver & Verification Tool

PC-side Python receiver and test suite for the AI Passport ESP32-C3 BLE dual-channel voice recorder protocol.

## Protocol Overview

- **Service UUID**: `6e400001-b5a3-f393-e0a9-e50e24dcca9e`
- **Control RX** (Write, Host -> Device, `\n`-delimited UTF-8 JSON): `6e400002-b5a3-f393-e0a9-e50e24dcca9e`
- **Control TX** (Notify, Device -> Host, `\n`-delimited UTF-8 JSON): `6e400003-b5a3-f393-e0a9-e50e24dcca9e`
- **Audio Stream TX** (Notify, Device -> Host, 208-byte binary frame): `6e400004-b5a3-f393-e0a9-e50e24dcca9e`

Each 208-byte little-endian audio frame carries 25 ms of 16 kHz mono audio (400 IMA-ADPCM 4-bit nibbles, low nibble first) plus an 8-byte header (`seq`, `session_id`, `predictor`, `step_index`, `flags`) enabling lossless state recovery immediately after any packet drop.

## Files

- `adpcm.py`: Pure-Python IMA-ADPCM encoder/decoder and 208-byte frame packer/unpacker.
- `wav_stream.py`: `StreamingWavSession` with placeholder WAV header, `uint16` sequence wrap-around, silence insertion on packet loss, bookmark tracking, and safe header finalization on stop or abrupt disconnect.
- `receiver.py`: Async `bleak` CLI and transport-independent `RecorderProtocolHandler`.
- `test_receiver.py`: Offline `unittest` verification suite (no BLE hardware or `bleak` required).

## Installation

```bash
python3 -m venv .venv
source .venv/bin/activate
pip install -r tools/ble_recorder_receiver/requirements.txt
```

## Usage

Scan for `PassportRec-*` / `Claude-*` (or any device advertising the NUS service UUID) and save `.wav` recordings into `./recordings`:

```bash
python3 tools/ble_recorder_receiver/receiver.py --out-dir ./recordings
```

Connect to a specific device name or BLE address with verbose logging:

```bash
python3 tools/ble_recorder_receiver/receiver.py \
  --device "PassportRec-1234" \
  --out-dir ./recordings \
  --scan-timeout 15 \
  -v
```

If a recording contains bookmarks (`rec/mark` control events or `FLAG_BOOKMARK` audio frames), a `<recording>.bookmarks.json` sidecar file is written alongside the `.wav` file on finalization.

## Running Tests

```bash
python3 -m unittest discover -s tools/ble_recorder_receiver -v
```
