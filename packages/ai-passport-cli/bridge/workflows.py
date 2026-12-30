#!/usr/bin/env python3
"""Declarative workflow registry and runner for AI Passport.

Loads workflow definitions from `workflows.json` and merges optional gitignored
`workflows.local.json` on each invocation so users can add/rebind workflows
without restarting the daemon or reflashing firmware.

Supported workflow types:
- `builtin`: zero-LLM deterministic Python handler (`book_room`, `today_agenda`, `my_tasks`)
- `codex`:   declarative prompt dispatched to local Codex
- `shell`:   local Studio only (`command` string or list, optional `timeout_sec`)
"""

from __future__ import annotations

import json
import os
import subprocess
from typing import Any, Callable

import bridge_config
from book_room import run_book_room_workflow

HERE = os.path.dirname(os.path.realpath(__file__))
DEFAULT_WORKFLOWS_PATH = os.path.join(HERE, "workflows.json")
LOCAL_WORKFLOWS_PATH = str(bridge_config.passport_home() / "workflows.local.json")
_REMOTE_BLOCKED = (False, "此工作流未获远程执行许可。\nDEVICE: Workflow blocked")


def load_workflow_registry(
    base_path: str = DEFAULT_WORKFLOWS_PATH,
    local_path: str = LOCAL_WORKFLOWS_PATH,
) -> dict[str, dict[str, Any]]:
    registry: dict[str, dict[str, Any]] = {}
    for path in (base_path, local_path):
        if not path or not os.path.isfile(path):
            continue
        try:
            with open(path, "r", encoding="utf-8") as f:
                data = json.load(f)
            wfs = data.get("workflows", data) if isinstance(data, dict) else {}
            if isinstance(wfs, dict):
                for k, v in wfs.items():
                    if isinstance(k, str) and isinstance(v, dict):
                        registry[k.strip().lower()] = v
        except (OSError, json.JSONDecodeError):
            continue
    return registry


def _run_today_agenda() -> tuple[bool, str]:
    proc = subprocess.run(
        ["lark-cli", "calendar", "+agenda", "--as", "user"],
        env=bridge_config.child_env(),
        capture_output=True,
        text=True,
        timeout=25,
        check=False,
    )
    if proc.returncode != 0:
        err = (proc.stderr or proc.stdout or "").strip()[-160:]
        return False, f"查询今日日程失败：{err}\nDEVICE: Agenda err"
    try:
        parsed = json.loads(proc.stdout)
    except json.JSONDecodeError:
        return False, "查询今日日程失败：返回解析异常。\nDEVICE: Agenda parse err"

    data = parsed.get("data", parsed) if isinstance(parsed, dict) else parsed
    if isinstance(data, list):
        events = data
    elif isinstance(data, dict):
        events = data.get("events") or data.get("items") or []
    else:
        events = []
    if not events:
        return True, "今天暂时没有安排的飞书日程。\nDEVICE: 0 events today"

    lines = [f"今天共有 {len(events)} 个日程："]
    for idx, ev in enumerate(events[:4], start=1):
        if not isinstance(ev, dict):
            continue
        title = str(ev.get("summary") or ev.get("title") or "未命名日程").strip()
        raw_start = ev.get("start_time") or ev.get("start") or ""
        if isinstance(raw_start, dict):
            raw_start = (
                raw_start.get("time")
                or raw_start.get("date_time")
                or raw_start.get("datetime")
                or raw_start.get("date")
                or ""
            )
        start = str(raw_start).strip()
        hhmm = start[11:16] if len(start) >= 16 and "T" in start else start[:16]
        lines.append(f"{idx}. {hhmm} {title}" if hhmm else f"{idx}. {title}")
    lines.append(f"DEVICE: {len(events)} events today")
    return True, "\n".join(lines)


def _run_my_tasks() -> tuple[bool, str]:
    proc = subprocess.run(
        ["lark-cli", "task", "+get-my-tasks", "--as", "user", "--complete=false"],
        env=bridge_config.child_env(),
        capture_output=True,
        text=True,
        timeout=25,
        check=False,
    )
    if proc.returncode != 0:
        err = (proc.stderr or proc.stdout or "").strip()[-160:]
        return False, f"查询飞书待办失败：{err}\nDEVICE: Tasks err"
    try:
        parsed = json.loads(proc.stdout)
    except json.JSONDecodeError:
        return False, "查询飞书待办失败：返回解析异常。\nDEVICE: Tasks parse err"

    data = parsed.get("data", parsed) if isinstance(parsed, dict) else parsed
    if isinstance(data, list):
        tasks = data
    elif isinstance(data, dict):
        tasks = data.get("tasks") or data.get("items") or []
    else:
        tasks = []
    if not tasks:
        return True, "当前没有未完成的飞书待办任务。\nDEVICE: 0 open tasks"

    lines = [f"你有 {len(tasks)} 条未完成待办："]
    for idx, item in enumerate(tasks[:4], start=1):
        if not isinstance(item, dict):
            continue
        title = str(item.get("summary") or item.get("title") or "未命名任务").strip()
        lines.append(f"{idx}. {title}")
    lines.append(f"DEVICE: {len(tasks)} open tasks")
    return True, "\n".join(lines)


def run_declared_workflow(
    name: str,
    codex_runner: Callable[[str], tuple[bool, str]],
    workdir: str = "",
    base_path: str = DEFAULT_WORKFLOWS_PATH,
    local_path: str = LOCAL_WORKFLOWS_PATH,
    *,
    remote_allow: frozenset[str] | None = None,
) -> tuple[bool, str]:
    """Only a local Studio call omits remote_allow. An empty allowlist denies all."""
    if remote_allow is not None and (
        not isinstance(remote_allow, frozenset)
        or not isinstance(name, str)
        or not bridge_config.WORKFLOW.fullmatch(name)
        or name not in remote_allow
    ):
        return _REMOTE_BLOCKED
    wf_name = (name or "").strip().lower()
    # Authorize and execute the same definition, including any local override.
    registry = load_workflow_registry(base_path=base_path, local_path=local_path)
    spec = registry.get(wf_name)
    if not spec:
        return False, f"未在 workflows.json 中找到工作流：{wf_name}\nDEVICE: Unknown {wf_name[:16]}"

    if remote_allow is not None and spec.get("type") not in ("builtin", "codex"):
        return _REMOTE_BLOCKED
    wf_type = str(spec.get("type") or "").strip().lower()
    if wf_type == "builtin":
        handler = spec.get("handler", wf_name)
        if remote_allow is not None and (
            not isinstance(handler, str)
            or not bridge_config.WORKFLOW.fullmatch(handler)
            or handler not in remote_allow
        ):
            return _REMOTE_BLOCKED
        handler = str(handler or wf_name).strip().lower()
        print(f"[bridge] Executing builtin workflow: {wf_name} (zero LLM)", flush=True)
        if handler == "book_room":
            res = run_book_room_workflow(repo_root=workdir or os.getcwd())
            return res.ok, res.message
        if handler == "today_agenda":
            return _run_today_agenda()
        if handler == "my_tasks":
            return _run_my_tasks()
        return False, f"未知内置工作流处理器：{handler}\nDEVICE: Bad handler"

    if wf_type == "codex":
        if remote_allow is not None and not isinstance(spec.get("prompt"), str):
            return _REMOTE_BLOCKED
        prompt = str(spec.get("prompt") or "").strip()
        if not prompt:
            return False, f"工作流 {wf_name} 缺少 prompt 配置。\nDEVICE: Empty prompt"
        print(f"[bridge] Executing Codex workflow: {wf_name}", flush=True)
        return codex_runner(prompt)

    if wf_type == "shell":
        cmd = spec.get("command")
        if not cmd:
            return False, f"工作流 {wf_name} 缺少 command 配置。\nDEVICE: Empty cmd"
        timeout_sec = int(spec.get("timeout_sec") or 30)
        print(f"[bridge] Executing shell workflow: {wf_name} (zero LLM)", flush=True)
        try:
            proc = subprocess.run(
                cmd,
                shell=isinstance(cmd, str),
                cwd=workdir or os.getcwd(),
                env=bridge_config.child_env(),
                capture_output=True,
                text=True,
                timeout=max(5, min(timeout_sec, 120)),
                check=False,
            )
            out = (proc.stdout or proc.stderr or "").strip()
            if proc.returncode == 0:
                if "DEVICE:" not in out:
                    out = f"{out or '执行完成'}\nDEVICE: {wf_name[:20]} OK"
                return True, out
            return False, f"工作流 {wf_name} 执行失败：{out[-200:]}\nDEVICE: {wf_name[:18]} ERR"
        except subprocess.TimeoutExpired:
            return False, f"工作流 {wf_name} 执行超时。\nDEVICE: {wf_name[:18]} TMO"

    return False, f"不支持的工作流类型：{wf_type}\nDEVICE: Bad wf type"
