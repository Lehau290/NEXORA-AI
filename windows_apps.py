"""
NEXORA AI - Universal Windows Application Discovery & Launcher
Automatically indexes ALL installed Windows applications (Start Menu shortcuts,
Desktop shortcuts, Microsoft Store / UWP apps via Get-StartApps, built-in Windows tools,
common desktop programs, and popular web apps) so Mipu can open ANY app on command!
"""

import difflib
import json
import os
import re
import shutil
import subprocess
import threading
import unicodedata
import urllib.parse
import webbrowser
from pathlib import Path
from typing import Dict, List, Optional, Tuple


def _strip_accents(text: str) -> str:
    if not text:
        return ""
    s = unicodedata.normalize("NFD", text.lower())
    s = "".join(ch for ch in s if unicodedata.category(ch) != "Mn")
    s = s.replace("đ", "d")
    s = re.sub(r"[^a-z0-9\s]+", " ", s)
    return re.sub(r"\s+", " ", s).strip()


# Built-in Windows system tools & URI schemes (always available, 0ms launch)
BUILTIN_SYSTEM_APPS: List[Dict] = [
    {"name": "Cài đặt Windows", "kind": "uri", "target": "ms-settings:", "aliases": ["cai dat", "settings", "setting", "thiet lap", "cau hinh", "windows settings"]},
    {"name": "Camera", "kind": "uri", "target": "microsoft.windows.camera:", "aliases": ["camera", "may anh", "chup anh", "quay phim", "webcam"]},
    {"name": "Máy tính", "kind": "exe", "target": "calc.exe", "aliases": ["may tinh", "calculator", "calc", "may tinh bo tui"]},
    {"name": "Notepad", "kind": "exe", "target": "notepad.exe", "aliases": ["notepad", "ghi chu", "soan ghi chu", "note pad"]},
    {"name": "Paint", "kind": "exe", "target": "mspaint.exe", "aliases": ["paint", "ve", "ms paint", "phan mem ve"]},
    {"name": "File Explorer", "kind": "exe", "target": "explorer.exe", "aliases": ["file explorer", "explorer", "thu muc", "tep", "quan ly tep", "my computer", "this pc", "o dia"]},
    {"name": "Task Manager", "kind": "exe", "target": "taskmgr.exe", "aliases": ["task manager", "quan ly tac vu", "trinh quan ly tac vu"]},
    {"name": "Control Panel", "kind": "exe", "target": "control.exe", "aliases": ["control panel", "bang dieu khien"]},
    {"name": "Snipping Tool", "kind": "uri", "target": "ms-screenclip:", "aliases": ["snipping tool", "chup man hinh", "cat man hinh"]},
    {"name": "Microsoft Store", "kind": "uri", "target": "ms-windows-store:", "aliases": ["microsoft store", "store", "cua hang", "cho ung dung"]},
    {"name": "Đồng hồ", "kind": "uri", "target": "ms-clock:", "aliases": ["dong ho", "clock", "bao thuc", "hen gio"]},
    {"name": "Ảnh (Photos)", "kind": "uri", "target": "ms-photos:", "aliases": ["photos", "thu vien anh", "xem anh", "anh"]},
    {"name": "Command Prompt", "kind": "exe", "target": "cmd.exe", "aliases": ["cmd", "command prompt", "terminal", "dong lenh"]},
    {"name": "PowerShell", "kind": "exe", "target": "powershell.exe", "aliases": ["powershell", "power shell"]},
    {"name": "WordPad", "kind": "exe", "target": "write.exe", "aliases": ["wordpad", "word pad"]},
]

# Common desktop exe paths (checked locally BEFORE falling back to web!)
COMMON_DESKTOP_CANDIDATES: List[Dict] = [
    {
        "name": "Zalo",
        "aliases": ["zalo", "da lo", "gia lo", "za lo", "zalo pc"],
        "paths": [
            r"%LocalAppData%\Programs\Zalo\Zalo.exe",
            r"%LocalAppData%\ZaloPC\Zalo.exe",
            r"%AppData%\ZaloPC\Zalo.exe",
            r"%ProgramFiles%\Zalo\Zalo.exe",
            r"%ProgramFiles(x86)%\Zalo\Zalo.exe",
        ],
        "web_fallback": "https://chat.zalo.me",
    },
    {
        "name": "Google Chrome",
        "aliases": ["chrome", "google chrome", "cho rom", "crom", "trinh duyet chrome", "trinh duyet"],
        "paths": [
            r"%ProgramFiles%\Google\Chrome\Application\chrome.exe",
            r"%ProgramFiles(x86)%\Google\Chrome\Application\chrome.exe",
            r"%LocalAppData%\Google\Chrome\Application\chrome.exe",
        ],
        "web_fallback": "https://www.google.com",
    },
    {
        "name": "Microsoft Edge",
        "aliases": ["edge", "microsoft edge", "trinh duyet edge"],
        "paths": [
            r"%ProgramFiles(x86)%\Microsoft\Edge\Application\msedge.exe",
            r"%ProgramFiles%\Microsoft\Edge\Application\msedge.exe",
        ],
        "web_fallback": None,
    },
    {
        "name": "Cốc Cốc",
        "aliases": ["coc coc", "trinh duyet coc coc"],
        "paths": [
            r"%LocalAppData%\CocCoc\Browser\Application\browser.exe",
            r"%ProgramFiles%\CocCoc\Browser\Application\browser.exe",
        ],
        "web_fallback": None,
    },
    {
        "name": "Visual Studio Code",
        "aliases": ["vs code", "vscode", "visual studio code", "code", "vi du studio code"],
        "paths": [
            r"%LocalAppData%\Programs\Microsoft VS Code\Code.exe",
            r"%ProgramFiles%\Microsoft VS Code\Code.exe",
        ],
        "web_fallback": None,
    },
    {
        "name": "Microsoft Word",
        "aliases": ["word", "microsoft word", "ms word", "quoc", "quot", "soan thao van ban", "winword"],
        "paths": [
            r"%ProgramFiles%\Microsoft Office\root\Office16\WINWORD.EXE",
            r"%ProgramFiles(x86)%\Microsoft Office\root\Office16\WINWORD.EXE",
        ],
        "web_fallback": "https://www.office.com/launch/word",
    },
    {
        "name": "Microsoft Excel",
        "aliases": ["excel", "microsoft excel", "ms excel", "ich seo", "bang tinh"],
        "paths": [
            r"%ProgramFiles%\Microsoft Office\root\Office16\EXCEL.EXE",
            r"%ProgramFiles(x86)%\Microsoft Office\root\Office16\EXCEL.EXE",
        ],
        "web_fallback": "https://www.office.com/launch/excel",
    },
    {
        "name": "Microsoft PowerPoint",
        "aliases": ["powerpoint", "power point", "microsoft powerpoint", "pao boi", "trinh chieu", "slide"],
        "paths": [
            r"%ProgramFiles%\Microsoft Office\root\Office16\POWERPNT.EXE",
            r"%ProgramFiles(x86)%\Microsoft Office\root\Office16\POWERPNT.EXE",
        ],
        "web_fallback": "https://www.office.com/launch/powerpoint",
    },
    {
        "name": "CapCut",
        "aliases": ["capcut", "cap cat", "cat ghep video"],
        "paths": [
            r"%LocalAppData%\CapCut\Apps\CapCut.exe",
            r"%ProgramFiles%\CapCut\CapCut.exe",
        ],
        "web_fallback": "https://www.capcut.com",
    },
    {
        "name": "Discord",
        "aliases": ["discord", "dit cot", "dis cord"],
        "paths": [
            r"%LocalAppData%\Discord\Update.exe",
        ],
        "web_fallback": "https://discord.com/app",
    },
    {
        "name": "Telegram",
        "aliases": ["telegram", "te le gram", "tele"],
        "paths": [
            r"%AppData%\Telegram Desktop\Telegram.exe",
            r"%LocalAppData%\Telegram Desktop\Telegram.exe",
        ],
        "web_fallback": "https://web.telegram.org",
    },
    {
        "name": "Spotify",
        "aliases": ["spotify", "xi pot ti phai", "spot ti phai"],
        "paths": [
            r"%AppData%\Spotify\Spotify.exe",
        ],
        "web_fallback": "https://open.spotify.com",
    },
    {
        "name": "Steam",
        "aliases": ["steam", "xtim"],
        "paths": [
            r"%ProgramFiles(x86)%\Steam\steam.exe",
            r"%ProgramFiles%\Steam\steam.exe",
        ],
        "web_fallback": "https://store.steampowered.com",
    },
    {
        "name": "Messenger",
        "aliases": ["messenger", "mec sen go", "mess", "nhan tin facebook"],
        "paths": [],
        "web_fallback": "https://www.messenger.com",
    },
    {
        "name": "Facebook",
        "aliases": ["facebook", "phay buc", "fb", "face"],
        "paths": [],
        "web_fallback": "https://www.facebook.com",
    },
    {
        "name": "TikTok",
        "aliases": ["tiktok", "tik tok", "tich toc", "tit toc"],
        "paths": [],
        "web_fallback": "https://www.tiktok.com",
    },
    {
        "name": "YouTube",
        "aliases": ["youtube", "du tup", "yeu tup", "you tube"],
        "paths": [],
        "web_fallback": "https://www.youtube.com",
    },
    {
        "name": "Instagram",
        "aliases": ["instagram", "insta", "in sta gram"],
        "paths": [],
        "web_fallback": "https://www.instagram.com",
    },
    {
        "name": "Gmail",
        "aliases": ["gmail", "email", "thu dien tu", "mail"],
        "paths": [],
        "web_fallback": "https://mail.google.com",
    },
    {
        "name": "Google Maps",
        "aliases": ["google maps", "ban do", "maps", "chi duong"],
        "paths": [],
        "web_fallback": "https://maps.google.com",
    },
    {
        "name": "Google",
        "aliases": ["google", "gu go"],
        "paths": [],
        "web_fallback": "https://www.google.com",
    },
    {
        "name": "Google Drive",
        "aliases": ["google drive", "drive"],
        "paths": [],
        "web_fallback": "https://drive.google.com",
    },
    {
        "name": "Google Docs",
        "aliases": ["google docs", "tai lieu google", "google tai lieu"],
        "paths": [],
        "web_fallback": "https://docs.google.com",
    },
    {
        "name": "Google Dịch",
        "aliases": ["google dich", "google translate", "dich thuat", "translate"],
        "paths": [],
        "web_fallback": "https://translate.google.com",
    },
    {
        "name": "Shopee",
        "aliases": ["shopee", "sop pi", "so pi"],
        "paths": [],
        "web_fallback": "https://shopee.vn",
    },
    {
        "name": "Lazada",
        "aliases": ["lazada", "la da da"],
        "paths": [],
        "web_fallback": "https://www.lazada.vn",
    },
    {
        "name": "Netflix",
        "aliases": ["netflix", "net flix", "xem phim netflix"],
        "paths": [],
        "web_fallback": "https://www.netflix.com",
    },
    {
        "name": "ChatGPT",
        "aliases": ["chatgpt", "chat gpt"],
        "paths": [],
        "web_fallback": "https://chatgpt.com",
    },
    {
        "name": "Gemini",
        "aliases": ["gemini", "google gemini"],
        "paths": [],
        "web_fallback": "https://gemini.google.com",
    },
    {
        "name": "Canva",
        "aliases": ["canva", "can va"],
        "paths": [],
        "web_fallback": "https://www.canva.com",
    },
    {
        "name": "GitHub",
        "aliases": ["github", "git hub"],
        "paths": [],
        "web_fallback": "https://github.com",
    },
    {
        "name": "Zing MP3",
        "aliases": ["zing mp3", "zingmp3", "zing"],
        "paths": [],
        "web_fallback": "https://zingmp3.vn",
    },
    {
        "name": "VnExpress",
        "aliases": ["vnexpress", "bao vnexpress", "doc bao"],
        "paths": [],
        "web_fallback": "https://vnexpress.net",
    },
    {
        "name": "SoundCloud",
        "aliases": ["soundcloud", "sound cloud"],
        "paths": [],
        "web_fallback": "https://soundcloud.com",
    },
    {
        "name": "WhatsApp",
        "aliases": ["whatsapp", "whats app"],
        "paths": [],
        "web_fallback": "https://web.whatsapp.com",
    },
]

_INDEX_LOCK = threading.Lock()
_INSTALLED_APPS: List[Dict] = []  # [{"name": str, "norm": str, "kind": "shortcut"|"uwp"|"exe", "target": str}]
_INDEX_READY = False
_INDEX_STARTED = False

_SKIP_SHORTCUT_KEYWORDS = ("uninstall", "go cai dat", "readme", "release notes", "license", "documentation", "manual", "help")


def _scan_shortcuts() -> List[Dict]:
    items = []
    seen = set()
    roots = [
        os.path.expandvars(r"%ProgramData%\Microsoft\Windows\Start Menu\Programs"),
        os.path.expandvars(r"%AppData%\Microsoft\Windows\Start Menu\Programs"),
        os.path.expandvars(r"%UserProfile%\Desktop"),
        os.path.expandvars(r"%Public%\Desktop"),
    ]
    for base in roots:
        if not base or not os.path.isdir(base):
            continue
        try:
            for p in Path(base).rglob("*"):
                if p.suffix.lower() not in (".lnk", ".url", ".appref-ms"):
                    continue
                name = p.stem.strip()
                norm = _strip_accents(name)
                if not norm or norm in seen:
                    continue
                if any(bad in norm for bad in _SKIP_SHORTCUT_KEYWORDS):
                    continue
                seen.add(norm)
                items.append({
                    "name": name,
                    "norm": norm,
                    "kind": "shortcut",
                    "target": str(p),
                })
        except Exception:
            continue
    return items


def _scan_uwp_start_apps() -> List[Dict]:
    """Query Windows Get-StartApps to discover ALL Store/UWP + registered desktop apps."""
    if os.name != "nt":
        return []
    items = []
    try:
        creationflags = getattr(subprocess, "CREATE_NO_WINDOW", 0x08000000)
        res = subprocess.run(
            ["powershell", "-NoProfile", "-Command", "Get-StartApps | Select-Object Name, AppID | ConvertTo-Json -Compress"],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="ignore",
            timeout=10,
            creationflags=creationflags,
        )
        raw = (res.stdout or "").strip()
        if not raw:
            return items
        data = json.loads(raw)
        if isinstance(data, dict):
            data = [data]
        seen = set()
        for entry in data:
            name = (entry.get("Name") or "").strip()
            app_id = (entry.get("AppID") or "").strip()
            norm = _strip_accents(name)
            if not norm or not app_id or norm in seen:
                continue
            if any(bad in norm for bad in _SKIP_SHORTCUT_KEYWORDS):
                continue
            seen.add(norm)
            items.append({
                "name": name,
                "norm": norm,
                "kind": "uwp",
                "target": app_id,
            })
    except Exception:
        pass
    return items


def build_app_index(include_uwp: bool = True) -> int:
    global _INSTALLED_APPS, _INDEX_READY
    shortcuts = _scan_shortcuts()
    uwp_apps = _scan_uwp_start_apps() if include_uwp else []

    merged: List[Dict] = []
    seen = set()
    # Prefer direct .lnk shortcuts first (fastest launch), then UWP / StartApps for Store & system apps
    for item in shortcuts + uwp_apps:
        if item["norm"] not in seen:
            seen.add(item["norm"])
            merged.append(item)

    with _INDEX_LOCK:
        _INSTALLED_APPS = merged
        _INDEX_READY = True
    return len(merged)


def warmup_index_async():
    global _INDEX_STARTED
    if _INDEX_STARTED:
        return
    _INDEX_STARTED = True
    # Fast shortcut scan immediately (< 30ms), then enrich with full UWP Get-StartApps in background
    def _worker():
        build_app_index(include_uwp=False)
        build_app_index(include_uwp=True)
    threading.Thread(target=_worker, daemon=True).start()


def list_indexed_count() -> int:
    if not _INDEX_READY:
        build_app_index(include_uwp=False)
    with _INDEX_LOCK:
        return len(_INSTALLED_APPS)


def _clean_app_query(raw: str) -> str:
    q = (raw or "").strip()
    q = re.sub(
        r"^(?:(?:hãy|giúp\s+tôi|cho\s+tôi|em\s+ơi|bây\s+giờ|làm\s+ơn)\s+)*"
        r"(?:mở|bật|vào|chạy|khởi\s+chạy|khởi\s+động|open|launch|start)\s+"
        r"(?:ứng\s+dụng\s+|phần\s+mềm\s+|app\s+|trang\s+web\s+|web\s+|trình\s+duyệt\s+)?",
        "",
        q,
        flags=re.I,
    )
    q = re.sub(
        r"\s+(?:lên|ra|đi|nhé|nha|ngay|luôn|với|nào|cho\s+tôi|giúp\s+tôi|hộ\s+tôi|trên\s+máy\s+tính|trên\s+máy)$",
        "",
        q,
        flags=re.I,
    )
    return q.strip(" ,.:;!?-")


def _find_in_installed(norm_q: str) -> Optional[Dict]:
    if not _INDEX_READY:
        build_app_index(include_uwp=False)
    with _INDEX_LOCK:
        apps = list(_INSTALLED_APPS)
    if not apps or not norm_q:
        return None

    # 1. Exact match on normalized name
    for a in apps:
        if a["norm"] == norm_q:
            return a

    # 2. Whole-word / clean prefix match (e.g. "foxit" -> "Foxit PDF Reader", "excel" -> "Excel")
    q_tokens = norm_q.split()
    prefix_hits = []
    substr_hits = []
    for a in apps:
        a_norm = a["norm"]
        a_tokens = a_norm.split()
        if a_norm.startswith(norm_q + " ") or (len(q_tokens) == 1 and q_tokens[0] in a_tokens):
            prefix_hits.append((len(a_norm), a))
        elif len(norm_q) >= 3 and norm_q in a_norm:
            substr_hits.append((len(a_norm), a))
    if prefix_hits:
        prefix_hits.sort(key=lambda x: x[0])
        return prefix_hits[0][1]
    if substr_hits:
        substr_hits.sort(key=lambda x: x[0])
        return substr_hits[0][1]

    # 3. Fuzzy match for minor STT typos (e.g. "power point" -> "PowerPoint", "chrome" -> "Google Chrome")
    if len(norm_q) >= 4:
        norm_map = {a["norm"]: a for a in apps}
        close = difflib.get_close_matches(norm_q, list(norm_map.keys()), n=1, cutoff=0.76)
        if close:
            return norm_map[close[0]]
    return None


def find_app(query: str, allow_web_fallback: bool = True, nexora_url_fn=None) -> Optional[Dict]:
    """Find best matching installed Windows app, system tool, or web app."""
    cleaned = _clean_app_query(query)
    norm_q = _strip_accents(cleaned)
    if not norm_q or len(norm_q) < 2:
        return None

    # 0. NEXORA AI itself
    if norm_q in ("nexora", "nexora ai", "web ai", "trang web ai", "trang chu nexora"):
        url = nexora_url_fn("") if nexora_url_fn else "https://nexora-ai-sprb.onrender.com"
        return {"name": "NEXORA AI", "kind": "web", "target": url}

    # 1. Built-in Windows system apps / URIs
    for sys_app in BUILTIN_SYSTEM_APPS:
        if norm_q in sys_app["aliases"]:
            return sys_app

    # 2. Well-known desktop + web apps (ALWAYS prefer real installed local app before web fallback!)
    for cand in COMMON_DESKTOP_CANDIDATES:
        if norm_q in cand["aliases"]:
            # 2a. Check explicit common exe paths
            for raw_p in cand.get("paths", []):
                expanded = os.path.expandvars(raw_p)
                if os.path.exists(expanded):
                    return {"name": cand["name"], "kind": "exe", "target": expanded}
            # 2b. Check indexed Start Menu / UWP apps (e.g., Store Zalo, Messenger, TikTok, Spotify, Office!)
            installed = _find_in_installed(_strip_accents(cand["name"])) or _find_in_installed(cand["aliases"][0])
            if installed:
                return installed
            # 2c. Fall back cleanly to web version so "Mở Zalo / Facebook / Word" NEVER fails!
            if allow_web_fallback and cand.get("web_fallback"):
                return {"name": cand["name"], "kind": "web", "target": cand["web_fallback"]}
            return None

    # 3. Search ALL installed Windows Start Menu + Desktop + Microsoft Store UWP apps!
    installed = _find_in_installed(norm_q)
    if installed:
        return installed

    # 4. Check PATH executable directly (e.g., "python", "git", "code", "wt", "mspaint")
    if " " not in norm_q and len(norm_q) >= 2:
        exe_in_path = shutil.which(norm_q)
        if exe_in_path:
            return {"name": cleaned, "kind": "exe", "target": exe_in_path}

    return None


def launch_app(query: str, allow_web_fallback: bool = True, opener=None, nexora_url_fn=None) -> Tuple[bool, str, str]:
    """
    Resolve and launch ANY Windows app or web app.
    Returns (success: bool, display_name: str, kind: str).
    """
    app_info = find_app(query, allow_web_fallback=allow_web_fallback, nexora_url_fn=nexora_url_fn)
    if not app_info:
        return False, "", ""

    name = app_info["name"]
    kind = app_info["kind"]
    target = app_info["target"]

    # If a mock opener is injected (for automated testing), use it without spawning real Windows UI
    if opener is not None:
        opener(f"{kind}://{target}" if kind != "web" else target)
        return True, name, kind

    try:
        creationflags = getattr(subprocess, "CREATE_NO_WINDOW", 0x08000000)
        if kind == "web":
            webbrowser.open(target)
        elif kind == "uri":
            os.startfile(target)
        elif kind == "shortcut":
            os.startfile(target)
        elif kind == "uwp":
            subprocess.Popen(["explorer.exe", f"shell:AppsFolder\\{target}"], creationflags=creationflags)
        elif kind == "exe":
            if target.lower().endswith("\\discord\\update.exe"):
                subprocess.Popen([target, "--processStart", "Discord.exe"], creationflags=creationflags)
            elif os.path.exists(target):
                os.startfile(target)
            else:
                subprocess.Popen([target], shell=True, creationflags=creationflags)
        return True, name, kind
    except Exception:
        # Last-resort shell start
        try:
            os.startfile(target)
            return True, name, kind
        except Exception:
            return False, name, kind
