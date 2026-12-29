#!/usr/bin/env python3
"""Deterministic one-click meeting room booking workflow (zero LLM / zero Codex).

Finds an available meeting room on the specified building + floor for right now
using `lark-cli calendar +room-find`, picks the most compact room on that floor,
and books it via `lark-cli calendar +create`.
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
import json
import os
import re
import subprocess
import sys
from typing import Optional

DEFAULT_CITY = ""
DEFAULT_BUILDING = ""
DEFAULT_FLOOR = ""
DEFAULT_DURATION_MIN = 30
DEFAULT_SUMMARY = "临时讨论"

CN_TZ = timezone(timedelta(hours=8))
ROOM_CODE_RE = re.compile(r"(F\d+-[A-Za-z0-9]+)", re.IGNORECASE)


def _load_local_properties(repo_root: str) -> dict[str, str]:
    home_dir = os.environ.get("AI_PASSPORT_HOME") or os.path.join(os.path.expanduser("~"), ".ai-passport")
    candidates = [
        os.path.join(repo_root, "android-companion", "local.properties"),
        os.path.join(home_dir, "config.properties"),
    ]
    result: dict[str, str] = {}
    for props_path in candidates:
        if not os.path.isfile(props_path):
            continue
        try:
            with open(props_path, "r", encoding="utf-8") as f:
                for raw_line in f:
                    line = raw_line.strip()
                    if not line or line.startswith("#") or "=" not in line:
                        continue
                    k, v = line.split("=", 1)
                    result[k.strip()] = v.strip().replace("\\:", ":").replace("\\=", "=")
        except OSError:
            continue
    return result


@dataclass(frozen=True)
class RoomCandidate:
    room_id: str
    room_name: str
    capacity: int


@dataclass(frozen=True)
class BookRoomResult:
    ok: bool
    message: str
    device_summary: str
    room_name: str = ""
    room_id: str = ""
    start_iso: str = ""
    end_iso: str = ""
    event_id: str = ""


def _lark_env() -> dict[str, str]:
    env = os.environ.copy()
    env["LARK_CLI_NO_PROXY"] = "1"
    path = env.get("PATH", "")
    for p in ("/opt/homebrew/bin", "/usr/local/bin"):
        if p not in path:
            path = f"{p}:{path}"
    env["PATH"] = path
    return env


def compute_now_slot(
    now: Optional[datetime] = None,
    duration_min: int = DEFAULT_DURATION_MIN,
) -> tuple[str, str, str]:
    """Computes `(start_iso, end_iso, hhmm_range)` for booking immediately."""
    dt = now.astimezone(CN_TZ) if now is not None else datetime.now(CN_TZ)
    start_dt = dt.replace(second=0, microsecond=0)
    end_dt = start_dt + timedelta(minutes=max(15, min(duration_min, 120)))
    start_iso = start_dt.strftime("%Y-%m-%dT%H:%M:%S+08:00")
    end_iso = end_dt.strftime("%Y-%m-%dT%H:%M:%S+08:00")
    hhmm = f"{start_dt.strftime('%H:%M')}-{end_dt.strftime('%H:%M')}"
    return start_iso, end_iso, hhmm


def extract_short_room_code(room_name: str, floor: str) -> str:
    m = ROOM_CODE_RE.search(room_name or "")
    if m:
        return m.group(1)
    return f"{floor}-Room"


def choose_best_room(rooms: list[RoomCandidate], target_floor: str) -> Optional[RoomCandidate]:
    """Prefers rooms matching `target_floor` and smallest capacity (to avoid hogging large rooms)."""
    if not rooms:
        return None
    floor_upper = target_floor.strip().upper()

    def _score(r: RoomCandidate) -> tuple[int, int, str]:
        on_floor = 0 if (floor_upper and floor_upper in r.room_name.upper()) else 1
        cap = r.capacity if r.capacity > 0 else 999
        return (on_floor, cap, r.room_name)

    return sorted(rooms, key=_score)[0]


def find_available_rooms(
    building: str,
    floor: str,
    start_iso: str,
    end_iso: str,
    city: str = "",
) -> tuple[list[RoomCandidate], Optional[str]]:
    cmd = [
        "lark-cli",
        "calendar",
        "+room-find",
        "--slot",
        f"{start_iso}~{end_iso}",
        "--building",
        building,
        "--floor",
        floor,
        "--as",
        "user",
    ]
    if city:
        cmd.extend(["--city", city])
    proc = subprocess.run(cmd, env=_lark_env(), capture_output=True, text=True, timeout=30, check=False)
    if proc.returncode != 0:
        err = (proc.stderr or proc.stdout or "").strip()[-200:]
        return [], f"查询会议室失败: {err}"
    try:
        parsed = json.loads(proc.stdout)
    except json.JSONDecodeError as exc:
        return [], f"会议室查询响应解析失败: {exc}"
    if not parsed.get("ok"):
        return [], f"查询会议室失败: {parsed.get('error', {}).get('message', 'unknown')}"

    slots = parsed.get("data", {}).get("time_slots", [])
    if not slots:
        return [], None
    raw_rooms = slots[0].get("meeting_rooms", []) or []
    candidates: list[RoomCandidate] = []
    for item in raw_rooms:
        rid = str(item.get("room_id") or "").strip()
        rname = str(item.get("room_name") or "").strip()
        cap = int(item.get("capacity") or 0)
        if rid and rname:
            candidates.append(RoomCandidate(room_id=rid, room_name=rname, capacity=cap))
    return candidates, None


def create_room_booking(
    room: RoomCandidate,
    start_iso: str,
    end_iso: str,
    summary: str = DEFAULT_SUMMARY,
    dry_run: bool = False,
) -> tuple[bool, str, str]:
    cmd = [
        "lark-cli",
        "calendar",
        "+create",
        "--summary",
        summary,
        "--start",
        start_iso,
        "--end",
        end_iso,
        "--attendee-ids",
        room.room_id,
        "--as",
        "user",
    ]
    if dry_run:
        cmd.append("--dry-run")

    proc = subprocess.run(cmd, env=_lark_env(), capture_output=True, text=True, timeout=30, check=False)
    if proc.returncode != 0:
        err = (proc.stderr or proc.stdout or "").strip()[-200:]
        return False, "", f"预定会议室失败: {err}"
    try:
        parsed = json.loads(proc.stdout)
    except json.JSONDecodeError:
        return True, "", ""
    if not parsed.get("ok", True):
        return False, "", f"预定会议室失败: {parsed.get('error', {}).get('message', 'unknown')}"
    event_id = str(
        parsed.get("data", {}).get("event_id")
        or parsed.get("data", {}).get("event", {}).get("event_id")
        or ""
    ).strip()
    return True, event_id, ""


def run_book_room_workflow(
    building: str = DEFAULT_BUILDING,
    floor: str = DEFAULT_FLOOR,
    duration_min: int = DEFAULT_DURATION_MIN,
    summary: str = DEFAULT_SUMMARY,
    dry_run: bool = False,
    now: Optional[datetime] = None,
    repo_root: str = "",
    city: str = DEFAULT_CITY,
) -> BookRoomResult:
    """Executes the full deterministic workflow: find free room -> book immediately."""
    props = _load_local_properties(repo_root or os.getcwd())
    eff_city = city or os.environ.get("AI_PASSPORT_CITY", "").strip() or props.get("workflow.city", "")
    eff_building = building or os.environ.get("AI_PASSPORT_BUILDING", "").strip() or props.get("workflow.building", "")
    eff_floor = floor or os.environ.get("AI_PASSPORT_FLOOR", "").strip() or props.get("workflow.floor", "")
    if not eff_building or not eff_floor:
        return BookRoomResult(
            ok=False,
            message="未配置会议室楼宇/楼层（请在 android-companion/local.properties 设置 workflow.building 与 workflow.floor）。",
            device_summary="Missing room config",
        )
    start_iso, end_iso, hhmm = compute_now_slot(now=now, duration_min=duration_min)
    rooms, find_err = find_available_rooms(
        building=eff_building,
        floor=eff_floor,
        start_iso=start_iso,
        end_iso=end_iso,
        city=eff_city,
    )
    if find_err:
        return BookRoomResult(
            ok=False,
            message=f"预定失败：{find_err}",
            device_summary=f"Book failed ({eff_floor})",
            start_iso=start_iso,
            end_iso=end_iso,
        )
    chosen = choose_best_room(rooms, target_floor=eff_floor)
    if chosen is None:
        return BookRoomResult(
            ok=False,
            message=f"{eff_building} {eff_floor} 在 {hhmm} 暂时没有空闲会议室。",
            device_summary=f"No free room on {eff_floor}",
            start_iso=start_iso,
            end_iso=end_iso,
        )

    ok, event_id, create_err = create_room_booking(
        room=chosen,
        start_iso=start_iso,
        end_iso=end_iso,
        summary=summary,
        dry_run=dry_run,
    )
    short_code = extract_short_room_code(chosen.room_name, eff_floor)
    if not ok:
        return BookRoomResult(
            ok=False,
            message=f"找到 {short_code} 但预定失败：{create_err}",
            device_summary=f"Book err {short_code}",
            room_name=chosen.room_name,
            room_id=chosen.room_id,
            start_iso=start_iso,
            end_iso=end_iso,
        )

    prefix = "【演练】已找到可预定" if dry_run else "已为你一键预定"
    msg = (
        f"{prefix}会议室：{short_code}（{chosen.capacity}人）\n"
        f"时间：{hhmm}\n"
        f"完整名称：{chosen.room_name}\n"
        f"DEVICE: {short_code} {hhmm}"
    )
    return BookRoomResult(
        ok=True,
        message=msg,
        device_summary=f"{short_code} {hhmm}",
        room_name=chosen.room_name,
        room_id=chosen.room_id,
        start_iso=start_iso,
        end_iso=end_iso,
        event_id=event_id,
    )


def main() -> int:
    parser = argparse.ArgumentParser(description="One-click book a free meeting room right now via lark-cli.")
    parser.add_argument("--building", default=DEFAULT_BUILDING)
    parser.add_argument("--floor", default=DEFAULT_FLOOR)
    parser.add_argument("--duration", type=int, default=DEFAULT_DURATION_MIN)
    parser.add_argument("--summary", default=DEFAULT_SUMMARY)
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()

    res = run_book_room_workflow(
        building=args.building,
        floor=args.floor,
        duration_min=args.duration,
        summary=args.summary,
        dry_run=args.dry_run,
    )
    print(res.message)
    return 0 if res.ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
