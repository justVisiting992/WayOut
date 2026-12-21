#!/usr/bin/env python3
"""Shared seed floor verdict for fetch and packaging.

Mirrors ConfigLinkParser.IsParseable acceptance shape: a line
counts only when it carries a supported scheme, a real host and
port, and the credential shape the parser demands (UUID for
vless/vmess, password for trojan/ss). Scheme-shaped garbage
never counts, so a seed the app would reject on a fresh install
cannot pass packaging. Conservative by design: a line this
check cannot prove parseable does not count toward the floor.
The real list carries far more than the 1000 floor, so
conservatism here cannot fail a healthy seed.
"""
import base64
import json
import re
import uuid
from urllib.parse import unquote, urlsplit

SCHEMES = ("vless://", "vmess://", "trojan://", "ss://",
           "socks5://", "socks://")


def _host_port(parts):
    try:
        host = parts.hostname
        port = parts.port
    except ValueError:
        return False
    return bool(host) and port is not None and 1 <= port <= 65535


def _is_uuid(text):
    try:
        uuid.UUID(text)
        return True
    except (ValueError, AttributeError, TypeError):
        return False


def _b64decode(text):
    text = text.strip()
    text += "=" * (-len(text) % 4)
    return base64.urlsafe_b64decode(text)


def is_parseable(line):
    line = line.strip()
    lower = line.lower()
    if not lower.startswith(SCHEMES):
        return False
    scheme = lower.split("://", 1)[0]
    body = line.split("://", 1)[1].split("#", 1)[0]
    try:
        if scheme == "vmess":
            payload = json.loads(_b64decode(body).decode("utf-8"))
            return (_is_uuid(str(payload.get("id", "")))
                    and bool(payload.get("add"))
                    and 1 <= int(payload.get("port", 0)) <= 65535)
        if scheme == "ss" and "@" not in body:
            # Whole-authority base64 form: method:password@host:port
            body = _b64decode(body).decode("utf-8")
            line = "ss://" + body
        parts = urlsplit(line.split("#", 1)[0])
        if not _host_port(parts):
            return False
        user = unquote(parts.username or "")
        if scheme == "vless":
            return _is_uuid(user)
        if scheme == "trojan":
            return bool(user)
        if scheme == "ss":
            password = unquote(parts.password or "")
            if password:
                return bool(user)
            # Base64 userinfo form: method:password in one blob.
            decoded = _b64decode(user).decode("utf-8")
            method, sep, secret = decoded.partition(":")
            return bool(sep and method and secret)
        return True  # socks5/socks: host and port are the shape
    except Exception:
        return False


def _canonical(line):
    """Config identity without its display remark. The same
    config repeated under a thousand different remarks is
    one config on a fresh install, not a thousand, so the
    floor counts identities: the fragment remark is
    stripped for URI schemes, and the vmess ps remark field
    is removed from its JSON payload."""
    stripped = line.strip()
    if stripped.lower().startswith("vmess://"):
        body = stripped.split("://", 1)[1].split("#", 1)[0]
        try:
            payload = json.loads(
                _b64decode(body).decode("utf-8"))
            if isinstance(payload, dict):
                payload.pop("ps", None)
                return "vmess://" + json.dumps(
                    payload, sort_keys=True,
                    separators=(",", ":"))
        except Exception:
            pass
    return stripped.split("#", 1)[0].strip()


def count_parseable(text):
    return len({_canonical(ln) for ln in text.splitlines()
                if ln.strip() and is_parseable(ln)})


def check_seed_bytes(data, label):
    if len(data) > 16777216:
        return f"{label}: seed over 16 MiB cap"
    count = count_parseable(data.decode("utf-8", "replace"))
    if count < 1000:
        return f"{label}: seed has {count} parseable configs, floor is 1000"
    return None
