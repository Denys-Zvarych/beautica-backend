#!/usr/bin/env bash
# canonical: Beautifier/scripts/forbid_gnu_only.sh
# GNU-only / non-portable script guard (phase 659 D6). Scripts, hooks and dev tooling must run on Ubuntu AND on
# macOS (BSD userland, /bin/bash 3.2, python3 3.9). A new GNU-ism fails CI in every repo, permanently.
#
# WHAT IT SCANS (relative to the repo root = the parent of the directory this file lives in)
#   * every *.sh file and every extension-less file whose first line is a bash shebang   -> all rules
#   * .claude/settings.json hook commands                                                 -> all rules
#   * *.py, *.mjs, .claude/**, CLAUDE.md, ARCHITECTURE-*.md                                               -> absolute home paths only
#   Skipped: comment lines and trailing comments, `adb shell` lines (/proc is the device's), scripts/_portable.sh (the
#   one file allowed to branch on the OS), this guard, its test and portable.test.sh (tests of the OS-branch lib), nested repos (a dir with its own .git), build dirs, and (inside a git work tree) every git-ignored path.
#
# WHAT IT FLAGS (id in brackets; every id has a planted line in --self-test)
#   sed-i  sed -i without an attached suffix / --in-place        date-d  date -d / --date        readlink-f  readlink -f
#   script-ce  script -c / -e (util-linux only; use pt_pty)   realpath  any realpath            grep-P  grep -P (any cluster with P)   grep-z  grep -z       stat-c  stat -c / --format
#   xargs-r  xargs -r/-d/--no-run-if-empty   timeout  a bare `timeout`   sha-md5sum  sha256sum/md5sum/sha1sum/sha512sum
#   base64  base64 -d / -w            nproc  free  ps-sort  proc (/proc/)   find-printf  mv-cp-T  head-neg (head -n -N)
#   mktemp-t  mktemp -t / --long      getent  fuser  ip  apt (a file holding `command -v <cmd>` is exempt for that cmd: capability check)   utf8 (C.UTF-8)
#   uname  shebang (#!/bin/bash)      regex-esc  \s \d \w \+ \? \| in grep/sed without -E/-F
#   regex-bound  a regex repeat bound above 255 (BSD regcomp limit)
#   sed-zero-addr  sed '0,/re/' address   sed-repl-newline  \n in an s/…/…/ replacement ('/' delimiter only)   touch-d  touch -d / --date
#   awk-slash-class  `/` inside [...] in an awk /regex/ literal (escape as \/)   grep-Z  grep -Z (BSD: decompress; use --null)
#   home-path  /home/<user> or /Users/<user> literal
#   bash4  declare -A/-n, local -n, mapfile, readarray, ${x,,} ${x^^}, &>>, |&, wait -n, coproc, ${x@Q}, ${a[-1]}
#          in a file that does not call pt_require_bash4 / _require_bash4, or that is listed in scripts/.bash32_manifest
#
# ALLOW-LIST  scripts/.gnu_only_allow : one entry per line  <path>:<line>:<fingerprint>   (rationale in `#` lines above).
#   The fingerprint is a substring that must appear on that exact line; an entry whose line moved/changed or no longer
#   holds a hit FAILS as STALE. Exact line numbers only: a `*` line is reported MALFORMED (no wildcards, phase 659 R2).
# MANIFEST    scripts/.bash32_manifest : files (repo-relative) that must run under macOS /bin/bash 3.2 (D5).
#
# Usage:
#   scripts/forbid_gnu_only.sh                 scan; exit 1 with FILE:LINE:[id] text per violation
#   scripts/forbid_gnu_only.sh --report        list every hit (allow-listed ones marked), exit 0   (phase WP0 inventory)
#   scripts/forbid_gnu_only.sh --root DIR      scan another repo root (allow-list/manifest from DIR/scripts/)
#   scripts/forbid_gnu_only.sh --self-test     plant one line per rule in a temp tree, prove each fails, clean tree passes
#
# Bash 3.2-safe wrapper; the scanner is python3 (3.9-compatible), as in the mobile forbid_*.sh guards.

set -euo pipefail
export LC_ALL=C

here="$(cd -P "$(dirname "$0")" && pwd -P)"
exec python3 - "$here" "$@" <<'PY'
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile

HERE = sys.argv[1]
ARGS = sys.argv[2:]

SKIP_DIRS = {".git", "node_modules", "build", ".dart_tool", "Pods", "dist", ".gradle", ".idea", ".venv", "venv",
             "__pycache__", ".astro", ".wrangler", "worktrees", ".pub-cache", "DerivedData"}
SKIP_BASENAMES = {"_portable.sh", "forbid_gnu_only.sh", "forbid_gnu_only.test.sh", "portable.test.sh"}
SCRIPT_EXT = {".sh"}
HOME_ONLY_EXT = {".py", ".mjs"}

# ---------------------------------------------------------------- line helpers


def strip_comment(line):
    """Drop a trailing `# comment` (outside quotes, # at start or after whitespace). Returns '' for comment lines."""
    s = line.lstrip()
    if s.startswith("#"):
        return ""
    sq = dq = False
    for i, c in enumerate(line):
        if c == "\\" and not sq:
            continue
        if c == "'" and not dq:
            sq = not sq
        elif c == '"' and not sq:
            dq = not dq
        elif c == "#" and not sq and not dq and (i == 0 or line[i - 1] in " \t"):
            return line[:i]
    return line


def tokens(rest):
    """Quote-aware split of the remainder of a command; stops at an unquoted | ; & ) < > or backtick."""
    out, cur, i, n = [], "", 0, len(rest)
    sq = dq = False
    while i < n:
        c = rest[i]
        if c == "\\" and not sq and i + 1 < n:
            cur += c + rest[i + 1]
            i += 2
            continue
        if sq:
            cur += c
            if c == "'":
                sq = False
        elif dq:
            cur += c
            if c == '"':
                dq = False
        elif c == "'":
            sq = True
            cur += c
        elif c == '"':
            dq = True
            cur += c
        elif c in "|;&)<>`":
            break
        elif c in " \t":
            if cur:
                out.append(cur)
                cur = ""
        else:
            cur += c
        i += 1
    if cur:
        out.append(cur)
    return out


CP = (r"(?:^|[;&|(`{!]|\$\(|\b(?:then|do|else|if|while|until|exec|command|sudo|env|time|nohup|xargs)\b)"
      r"\s*(?:[A-Za-z_][A-Za-z0-9_]*=\S*\s+)*")


def cmd_calls(line, name):
    """Token lists following each command-position occurrence of `name`."""
    res = []
    for m in re.finditer(CP + r"(?:/\S*/)?" + name + r"(?=[\s;&|)]|$)", line):
        res.append(tokens(line[m.end():]))
    return res


def is_opt(t):
    return len(t) > 1 and t[0] == "-" and t[1] not in "\"'$"


def lead_opts(toks, argopts=""):
    """Options before the first operand; options in `argopts` (letters) consume the next token."""
    res, i = [], 0
    while i < len(toks) and is_opt(toks[i]):
        t = toks[i]
        res.append(t)
        if re.fullmatch(r"-[%s]" % argopts, t) if argopts else False:
            i += 1
        i += 1
    return res


def any_call(line, name, pred):
    return any(pred(t) for t in cmd_calls(line, name))


def anyre(pattern, tl):
    return any(re.search(pattern, t) for t in tl)


# ---------------------------------------------------------------- rules: (id, check(line)->bool, planted line)
RULES = []


def rule(rid, plant):
    def deco(fn):
        RULES.append((rid, fn, plant))
        return fn
    return deco


@rule("sed-i", "sed -i 's/a/b/' file.txt")
def r_sed_i(line):
    return any_call(line, "sed", lambda tl: any(
        re.fullmatch(r"-[A-Za-z]*i", t) or re.fullmatch(r"-i(''|\"\")", t) or t.startswith("--in-place")
        for t in tl if is_opt(t)))


@rule("date-d", "x=$(date -d '2026-01-01' +%s)")
def r_date_d(line):
    return any_call(line, "date", lambda tl: any(
        re.fullmatch(r"-d([\"'$@].*)?", t) or re.fullmatch(r"--date(=.*)?", t) for t in tl))


@rule("sed-zero-addr", "sed '0,/a/s//b/' file.txt")
def r_sed_zero_addr(line):
    # GNU-only `0,/re/` first-match address; BSD sed rejects address 0. Line-level: also catches `sed` inside an eval'd string.
    return bool(re.search(r"\bsed\b", line) and re.search(r"""(?:^|[\s'"{;])0,\s*[/\\]""", line))


@rule("sed-repl-newline", "sed 's/a/b\\nc/' file.txt")
def r_sed_repl_newline(line):
    # `\n` in the replacement half of s/…/…/ is a newline on GNU sed, a literal `n` on BSD sed. Only the `/` delimiter is covered.
    return bool(re.search(r"\bsed\b", line) and re.search(r"\bs/(?:[^/\\]|\\.)*/[^/]*?\\+n", line))


@rule("touch-d", "touch -d '30 days ago' file.txt")
def r_touch_d(line):
    return any_call(line, "touch", lambda tl: any(
        re.fullmatch(r"-[A-Za-z]*d([\"'$@].*)?", t) or re.fullmatch(r"--date(=.*)?", t) for t in tl))


@rule("awk-slash-class", "awk '$0 ~ /^[/][/]/ { next }' f")
def r_awk_slash_class(line):
    # one-true-awk (macOS) ends a /regex/ literal at a `/` inside `[...]`; gawk/mawk accept it. Fix: escape it as `\\/`.
    return bool(re.search(r"(?:~\s|\(\s*|,\s*|^\s*)/[^/\s']*?\[\^?[^\]\s\\]*?/[^\]\s]*?\][^/\s]*?/", line))


@rule("grep-Z", "grep -rlZ x .")
def r_grep_z(line):
    # BSD grep -Z means decompress (GNU: --null). `git grep`, zgrep and rg are not command-position `grep`.
    return any_call(line, "e?grep", lambda tl: any(re.fullmatch(r"-[A-Za-z]*Z[A-Za-z]*", t) for t in tl))


@rule("readlink-f", "p=$(readlink -f /tmp/x)")
def r_readlink_f(line):
    return any_call(line, "readlink", lambda tl: any(
        re.fullmatch(r"-[A-Za-z]*f[A-Za-z]*", t) or t.startswith("--canonicalize") for t in tl))


@rule("realpath", "p=$(realpath -m /tmp/x)")
def r_realpath(line):
    return bool(cmd_calls(line, "realpath"))


@rule("grep-P", "grep -oP 'a\\K\\d' file")
def r_grep_p(line):
    return any_call(line, "e?grep", lambda tl: any(
        re.fullmatch(r"-[A-Za-z0-9]*P[A-Za-z0-9]*", t) or t == "--perl-regexp" for t in tl))


@rule("grep-z", "grep -z foo file")
def r_grep_z(line):
    return any_call(line, "e?grep", lambda tl: any(
        re.fullmatch(r"-[A-Za-z0-9]*z[A-Za-z0-9]*", t) or t == "--null-data" for t in tl))


@rule("stat-c", "stat -c %s file")
def r_stat_c(line):
    return any_call(line, "stat", lambda tl: any(
        re.fullmatch(r"-c([\"'$%].*)?", t) or t.startswith("--format") or t.startswith("--printf") for t in tl))


@rule("xargs-r", "find . | xargs -r rm")
def r_xargs(line):
    return any_call(line, "xargs", lambda tl: any(
        re.fullmatch(r"-[A-Za-z0-9]*[rd]", t) or t.startswith("--no-run-if-empty") or t.startswith("--delimiter")
        for t in lead_opts(tl, "nILPsEdaJS")))


@rule("script-ce", "script -qec 'echo hi' /dev/null")
def r_script_ce(line):
    return any_call(line, "script", lambda tl: any(
        re.fullmatch(r"-[A-Za-z]*[ce][A-Za-z]*", t) or t.startswith("--command") or t.startswith("--return")
        for t in tl if is_opt(t)))


@rule("timeout", "timeout 5 sleep 1")
def r_timeout(line):
    return bool(cmd_calls(line, "timeout"))


@rule("sha-md5sum", "sha256sum file")
def r_sha(line):
    return bool(re.search(r"(?<![\w./-])(?:sha256sum|sha1sum|sha512sum|md5sum)(?![\w-])", line))


@rule("base64", "base64 -d < in")
def r_base64(line):
    return any_call(line, "base64", lambda tl: any(
        re.fullmatch(r"-[dw]\d*", t) or t.startswith("--decode") or t.startswith("--wrap") for t in tl))


@rule("nproc", "n=$(nproc)")
def r_nproc(line):
    return bool(cmd_calls(line, "nproc"))


@rule("free", "free -m")
def r_free(line):
    return any_call(line, "free", lambda tl: any(is_opt(t) for t in tl[:1]))


@rule("ps-sort", "ps -eo pid --sort=-rss")
def r_ps_sort(line):
    return any_call(line, "ps", lambda tl: any(t.startswith("--sort") for t in tl))


@rule("proc", "cat /proc/1/cmdline")
def r_proc(line):
    return bool(re.search(r"(?<![\w])/proc/", line))


@rule("find-printf", "find . -printf '%p\\n'")
def r_find_printf(line):
    return any_call(line, "find", lambda tl: "-printf" in tl)


@rule("mv-cp-T", "mv -T a b")
def r_mv_cp_t(line):
    chk = lambda tl: any(re.fullmatch(r"-[A-Za-z]*T[A-Za-z]*", t) or t == "--no-target-directory"
                         for t in lead_opts(tl, "St"))
    return any_call(line, "mv", chk) or any_call(line, "cp", chk)


@rule("head-neg", "head -n -1 file")
def r_head_neg(line):
    def chk(tl):
        for i, t in enumerate(tl):
            if re.fullmatch(r"-[nc]-\d+", t):
                return True
            if t in ("-n", "-c") and i + 1 < len(tl) and re.fullmatch(r"-\d+", tl[i + 1]):
                return True
        return False
    return any_call(line, "head", chk)


@rule("mktemp-t", "mktemp -t foo")
def r_mktemp(line):
    return any_call(line, "mktemp", lambda tl: any(
        re.fullmatch(r"-[A-Za-z]*t[A-Za-z]*", t) or (t.startswith("--") and len(t) > 2) for t in tl if is_opt(t)))


@rule("getent", "getent passwd root")
def r_getent(line):
    return bool(cmd_calls(line, "getent"))


@rule("fuser", "fuser -k 8080/tcp")
def r_fuser(line):
    return bool(cmd_calls(line, "fuser"))


@rule("ip", "ip route show")
def r_ip(line):
    return any_call(line, "ip", lambda tl: any(
        t in ("route", "addr", "address", "link", "neigh", "rule", "tuntap") for t in tl))


@rule("apt", "apt-get install -y jq")
def r_apt(line):
    return bool(cmd_calls(line, "apt(?:-get)?"))


@rule("utf8", "export LC_ALL=C.UTF-8")
def r_utf8(line):
    return "C.UTF-8" in line


@rule("uname", "os=$(uname -s)")
def r_uname(line):
    return bool(re.search(r"(?<![\w./-])uname(?=\s|$|\)|;)", line))


@rule("regex-esc", "grep 'a\\+b' file")
def r_regex_esc(line):
    def chk(tl):
        if any(is_opt(t) and (re.fullmatch(r"-[A-Za-z0-9]*[ErFP][A-Za-z0-9]*", t) or t == "--regexp-extended")
               for t in tl):
            return False
        return any(not is_opt(t) and re.search(r"\\[sdw+?|]", t) for t in tl)
    return any_call(line, "e?grep", chk) or any_call(line, "sed", chk)


@rule("regex-bound", "[[ \"$t\" =~ ^[a-z]{8,4096}$ ]]")
def r_regex_bound(line):
    # BSD/macOS regcomp rejects a repeat bound above 255 (RE_DUP_MAX): use `+` and a length test instead.
    return any(int(m.group(1)) > 255 for m in re.finditer(r"\{(?:[0-9]*,)?([0-9]+)\}", line))


HOME_RE = re.compile(r"(?<![\w])/(?:home|Users)/(?!runner\b)[A-Za-z_][\w.-]*")


@rule("home-path", "cd /home/someuser/proj")
def r_home(line):
    return bool(HOME_RE.search(line))


BASH4_RES = [
    re.compile(r"(?<![\w-])(?:declare|typeset|local)\s+-[A-Za-z]*[An]"),
    re.compile(r"(?<![\w-])(?:mapfile|readarray)(?![\w-])"),
    re.compile(r"\$\{[A-Za-z_][A-Za-z0-9_]*(?:,,?|\^\^?)[^}]*\}"),
    re.compile(r"&>>"),
    re.compile(r"\|&"),
    re.compile(r"(?<![\w-])wait\s+-[A-Za-z]*n"),
    re.compile(r"(?<![\w-])coproc(?![\w-])"),
    re.compile(r"\$\{[A-Za-z_][A-Za-z0-9_]*@[A-Za-z]\}"),
    re.compile(r"\$\{[A-Za-z_][A-Za-z0-9_]*\[\s*-[^\]]*\]"),   # negative subscript ${a[-1]} (bash 4.3+)
]


def r_bash4(line):
    return any(r.search(line) for r in BASH4_RES)


BASH4_PLANT = "declare -A m=()"
ADB_SHELL = re.compile(r"\badb\b.*\bshell\b")
CAP_RULES = {"getent": "getent", "fuser": "fuser", "ip": "ip", "apt": "apt"}   # exempt when the file has `command -v <cmd>`
BASH4_CALL = re.compile(r"^\s*(?:pt_require_bash4|_require_bash4)\b", re.M)
SHEBANG_BAD = re.compile(r"^#!\s*/bin/bash\b")

# ---------------------------------------------------------------- scanning


def is_bash_file(path, name):
    ext = os.path.splitext(name)[1]
    if ext in SCRIPT_EXT:
        return True
    if ext:
        return False
    try:
        with open(path, "rb") as f:
            first = f.readline(200)
    except OSError:
        return False
    return first.startswith(b"#!") and b"bash" in first


def git_files(root):
    """Inside a git work tree: tracked + untracked-but-not-ignored files (`git ls-files -co --exclude-standard`), so
    gitignored generated files (e.g. ios/Flutter/flutter_export_environment.sh) are never scanned. None = not a work tree."""
    if not os.path.exists(os.path.join(root, ".git")):
        return None
    try:
        r = subprocess.run(["git", "-C", root, "ls-files", "-z", "-co", "--exclude-standard"],
                           stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, check=False)
    except OSError:
        return None
    if r.returncode != 0:
        return None
    return sorted(set(os.fsdecode(x) for x in r.stdout.split(b"\0") if x))


def walk(root):
    listed = git_files(root)
    if listed is not None:
        for rel in listed:
            if any(part in SKIP_DIRS for part in rel.split("/")[:-1]):
                continue
            path = os.path.join(root, rel)
            if os.path.isfile(path):
                yield path
        return
    for dp, dns, fns in os.walk(root):
        keep = []
        for d in sorted(dns):
            if d in SKIP_DIRS:
                continue
            if os.path.exists(os.path.join(dp, d, ".git")):
                continue  # nested repo: scanned on its own
            keep.append(d)
        dns[:] = keep
        for fn in sorted(fns):
            yield os.path.join(dp, fn)


def read_lines(path):
    try:
        with open(path, "r", encoding="utf-8", errors="replace") as f:
            return f.read().replace("\r\n", "\n").split("\n")
    except OSError:
        return []


def scan_shell(rel, lines, manifest):
    """Yield (lineno, rule-id, text) for a bash file."""
    text = "\n".join(lines)
    capped = set(r for r, c in CAP_RULES.items() if re.search(r"command\s+-v\s+" + c + r"\b|which\s+" + c + r"\b", text))
    calls_req4 = bool(BASH4_CALL.search(text))
    flag_bash4 = (rel in manifest) or not calls_req4
    for i, raw in enumerate(lines, 1):
        if i == 1 and SHEBANG_BAD.match(raw):
            yield i, "shebang", raw
            continue
        if ADB_SHELL.search(raw):
            continue
        line = strip_comment(raw)
        if not line.strip():
            continue
        for rid, fn, _ in RULES:
            if rid in capped:
                continue
            try:
                hit = fn(line)
            except Exception:  # a scanner bug must not hide as a pass
                hit = True
            if hit:
                yield i, rid, raw
        if flag_bash4 and r_bash4(line):
            yield i, "bash4", raw


def scan_home_only(rel, lines, skip_hash_comments):
    for i, raw in enumerate(lines, 1):
        if skip_hash_comments and raw.lstrip().startswith("#"):
            continue
        if HOME_RE.search(raw):
            yield i, "home-path", raw


def scan_settings(root, rel, manifest):
    path = os.path.join(root, rel)
    lines = read_lines(path)
    try:
        data = json.loads("\n".join(lines))
    except ValueError:
        return
    cmds = []

    def rec(o):
        if isinstance(o, dict):
            if isinstance(o.get("command"), str):
                cmds.append(o["command"])
            for v in o.values():
                rec(v)
        elif isinstance(o, list):
            for v in o:
                rec(v)
    rec(data.get("hooks", {}))
    for c in cmds:
        ln = next((i for i, l in enumerate(lines, 1) if c[:40] in l.replace("\\\"", "\"")), 1)
        for rid, fn, _ in RULES:
            if rid in ("regex-esc",):
                continue
            if fn(c):
                yield ln, rid, lines[ln - 1].strip()


def collect(root):
    """All hits: list of (rel, lineno, id, text). Also returns the manifest list."""
    man_path = os.path.join(root, "scripts", ".bash32_manifest")
    manifest = []
    for raw in read_lines(man_path):
        s = raw.strip()
        if s and not s.startswith("#"):
            manifest.append(s)
    manifest_set = set(manifest)
    hits = []
    for path in walk(root):
        rel = os.path.relpath(path, root).replace(os.sep, "/")
        name = os.path.basename(path)
        if name in SKIP_BASENAMES or name == "settings.local.json":
            continue
        ext = os.path.splitext(name)[1]
        if rel == ".claude/settings.json":
            for ln, rid, text in scan_settings(root, rel, manifest_set):
                hits.append((rel, ln, rid, text))
            for ln, rid, text in scan_home_only(rel, read_lines(path), False):
                if not any(h[0] == rel and h[1] == ln and h[2] == rid for h in hits):
                    hits.append((rel, ln, rid, text.strip()))
            continue
        if is_bash_file(path, name):
            for ln, rid, text in scan_shell(rel, read_lines(path), manifest_set):
                hits.append((rel, ln, rid, text.strip()))
        elif ext in HOME_ONLY_EXT:
            for ln, rid, text in scan_home_only(rel, read_lines(path), True):
                hits.append((rel, ln, rid, text.strip()))
        elif rel.startswith(".claude/") or rel == "CLAUDE.md" or (rel.startswith("ARCHITECTURE-") and ext == ".md"):
            if ext in (".md", ".json", ".txt", ".yml", ".yaml", ".toml", ".sh", ".py", ".mjs", ""):
                for ln, rid, text in scan_home_only(rel, read_lines(path), False):
                    hits.append((rel, ln, rid, text.strip()))
    return hits, manifest


def parse_allow(path):
    entries = []
    for raw in read_lines(path):
        line = raw.rstrip("\n")
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        parts = line.split(":", 2)
        if len(parts) != 3:
            entries.append((line, None, ""))
            continue
        p, ln, fp = parts
        entries.append((p, ln.strip(), fp.strip()))
    return entries


def _covers(rid, text, fp):
    """True when the fingerprint is what triggers hit kind `rid` on this line: removing it makes that rule stop firing.
    A fingerprint that merely sits on the line (another construct, a comment) therefore exempts nothing."""
    probe = text.replace(fp, "")
    if rid == "shebang":
        return not SHEBANG_BAD.match(probe)
    if rid == "home-path":
        return not HOME_RE.search(probe)
    line = strip_comment(probe)
    if rid == "bash4":
        return not r_bash4(line)
    for r, fn, _ in RULES:
        if r == rid:
            try:
                return not fn(line)
            except Exception:
                return False
    return False


def evaluate(root, allow_path=None, manifest_check=True):
    """Returns (violations, stale, hits, allowed_set). violations: list of hits not allow-listed."""
    hits, manifest = collect(root)
    allow_path = allow_path or os.path.join(root, "scripts", ".gnu_only_allow")
    entries = parse_allow(allow_path)
    stale, allowed = [], set()
    by_line = {}
    for h in hits:
        by_line.setdefault((h[0], h[1]), []).append(h)
    for p, ln, fp in entries:
        if ln is None:
            stale.append("MALFORMED allow-list entry %r (want <path>:<line>:<fingerprint>)" % p)
            continue
        src = read_lines(os.path.join(root, p))
        try:
            n = int(ln)
        except ValueError:
            stale.append("MALFORMED allow-list entry %s:%s:%s" % (p, ln, fp))
            continue
        if not fp:
            stale.append("MALFORMED allow-list entry %s:%s: (empty fingerprint would exempt every hit on the line)" % (p, ln))
            continue
        text = src[n - 1] if 0 < n <= len(src) else ""
        # An entry exempts ONLY the hits its fingerprint is responsible for (per hit kind), never every hit on the line.
        exempt = [h for h in by_line.get((p, n), []) if fp in text and _covers(h[2], text, fp)]
        if not exempt:
            stale.append("STALE allow-list entry %s:%d (fingerprint %r): line is now %r" % (p, n, fp, text.strip()))
        elif len(set(h[2] for h in exempt)) > 1:
            # one entry = ONE hit kind: a short fingerprint matching several kinds is ambiguous and exempts nothing.
            stale.append("MALFORMED (ambiguous) allow-list entry %s:%d (fingerprint %r matches hit kinds %s; use one entry per kind)"
                         % (p, n, fp, sorted(set(h[2] for h in exempt))))
        else:
            for h in exempt:
                allowed.add((h[0], h[1], h[2]))
    if manifest_check:
        for m in manifest:
            if not os.path.isfile(os.path.join(root, m)):
                stale.append("STALE .bash32_manifest entry %s: file does not exist" % m)
    violations = [h for h in hits if (h[0], h[1], h[2]) not in allowed]
    return violations, stale, hits, allowed


# ---------------------------------------------------------------- modes


def fmt(h):
    return "%s:%d:[%s] %s" % (h[0], h[1], h[2], h[3])


def run_scan(root, report):
    violations, stale, hits, allowed = evaluate(root)
    if report:
        for h in sorted(hits):
            print(("ALLOWED  " if (h[0], h[1], h[2]) in allowed else "") + fmt(h))
        print("forbid_gnu_only report: %d hit(s), %d allow-listed, %d stale entr%s"
              % (len(hits), len([h for h in hits if (h[0], h[1], h[2]) in allowed]), len(stale), "y" if len(stale) == 1 else "ies"))
        return 0
    bad = False
    for s in stale:
        print(s, file=sys.stderr)
        bad = True
    if violations:
        print("FORBIDDEN: GNU-only / non-portable construct (must run on Ubuntu and macOS BSD userland + bash 3.2):",
              file=sys.stderr)
        for h in sorted(violations):
            print("  " + fmt(h), file=sys.stderr)
        print("Fix with the portable form (scripts/_portable.sh pt_* or the D1 idiom in .claude/reference/portable-scripts.md); "
              "a justified exception goes in scripts/.gnu_only_allow as <path>:<line>:<fingerprint>.", file=sys.stderr)
        bad = True
    if bad:
        return 1
    print("forbid_gnu_only: OK (%d allow-listed hit(s))" % len(allowed))
    return 0


def self_test():
    tmp = tempfile.mkdtemp(prefix="gnu-only-selftest.")
    fails = []
    try:
        sd = os.path.join(tmp, "scripts")
        os.makedirs(sd)

        def w(rel, body, mode=None):
            p = os.path.join(tmp, rel)
            os.makedirs(os.path.dirname(p), exist_ok=True)
            with open(p, "w", encoding="utf-8") as f:
                f.write(body)
            return p

        open(os.path.join(sd, ".gnu_only_allow"), "w").close()

        # 1. clean file passes (portable idioms + things that must NOT be flagged)
        clean = "\n".join([
            "#!/usr/bin/env bash",
            "# sed -i 's/a/b/' commented; /proc/1; timeout 5 x; C.UTF-8; /home/someuser",
            "sed -i.bak -e 's/a/b/' f; rm -f f.bak",
            "sed -n '10,/re/p' f; sed '/a/,/b/d' f; sed 's/\\n/ /' f",
            "perl -pi -e 's/a/b\\nc/' f",
            "awk '$0 ~ /^\\/\\// { next }' f; grep '[/]' f; sed 's|[^/]*$||' f",
            "grep --null -l x .; git grep -z x; zgrep -l x f.gz",
            "touch -t 202001010000 f; touch f; perl -e 'utime 1,1,$ARGV[0]' f",
            "tr '[:upper:]' '[:lower:]' <<<\"$x\"",
            "d=$(mktemp \"${TMPDIR:-/tmp}/x.XXXXXX\")",
            "grep -E '[[:space:]]+x|y' f; grep -F 'a\\+b' f; sed -E 's/a|b/c/' f",
            "pt_timeout 5 sleep 1; pt_sha256sum f; pt_stat_size f",
            "adb shell cat /proc/meminfo",
            "mv -f -- a b; find . -exec stat {} \\;",
            "echo 'sed -i is GNU'  # trailing: date -d x",
            "arr=(); declare -a plain=(a b)",
            "xargs rm -rf",
            "if command -v apt-get >/dev/null 2>&1; then apt-get install -y jq; fi",
            "echo /home/runner/work",
            ""])
        w("scripts/clean.sh", clean)
        v, st, _, _ = evaluate(tmp)
        if v or st:
            fails.append("clean file flagged: %s %s" % ([fmt(x) for x in v], st))

        # 2. one planted line per rule, each in its own file; every rule must fire on its own line
        planted = 0
        for rid, _, plant in RULES:
            rel = "scripts/plant_%s.sh" % rid
            w(rel, "#!/usr/bin/env bash\n" + plant + "\n")
            v, _, _, _ = evaluate(tmp)
            ids = {x[2] for x in v if x[0] == rel}
            planted += 1
            if rid not in ids:
                fails.append("rule %s did not fire on its planted line %r (got %s)" % (rid, plant, sorted(ids)))
            os.remove(os.path.join(tmp, rel))
        # apt behind command -v is the clean case above; shebang + bash4 + python/md home paths separately
        w("scripts/plant_shebang.sh", "#!/bin/bash\necho hi\n")
        v, _, _, _ = evaluate(tmp)
        planted += 1
        if not any(x[2] == "shebang" for x in v):
            fails.append("rule shebang did not fire")
        os.remove(os.path.join(sd, "plant_shebang.sh"))
        w("scripts/plant_bash4.sh", "#!/usr/bin/env bash\n" + BASH4_PLANT + "\n")
        v, _, _, _ = evaluate(tmp)
        planted += 1
        if not any(x[2] == "bash4" for x in v):
            fails.append("rule bash4 did not fire")
        for i, extra in enumerate(["mapfile -t a < f", "x=${v,,}", "x=${v^^}", "a &>> f", "a |& b", "wait -n",
                                   "coproc X { :; }", "local -n r=x", "readarray a", "y=${v@Q}", "x=${a[-1]}"]):
            w("scripts/plant_bash4.sh", "#!/usr/bin/env bash\n" + extra + "\n")
            v, _, _, _ = evaluate(tmp)
            planted += 1
            if not any(x[2] == "bash4" for x in v):
                fails.append("bash4 variant %r did not fire" % extra)
        w("scripts/plant_bash4.sh", "#!/usr/bin/env bash\nx=${a[$((${#a[@]}-1))]}\n")
        v, _, _, _ = evaluate(tmp)
        if any(x[2] == "bash4" for x in v):
            fails.append("bash4 fired on the 3.2-safe last-element index")
        # a bash-4 file that calls pt_require_bash4 is fine ... unless it is in the 3.2 manifest
        w("scripts/plant_bash4.sh", "#!/usr/bin/env bash\npt_require_bash4\n" + BASH4_PLANT + "\n")
        v, _, _, _ = evaluate(tmp)
        if any(x[2] == "bash4" for x in v):
            fails.append("bash4 flagged although the file calls pt_require_bash4")
        with open(os.path.join(sd, ".bash32_manifest"), "w") as f:
            f.write("scripts/plant_bash4.sh\n")
        v, _, _, _ = evaluate(tmp)
        planted += 1
        if not any(x[2] == "bash4" for x in v):
            fails.append("bash4 not flagged for a .bash32_manifest file that calls pt_require_bash4")
        os.remove(os.path.join(sd, ".bash32_manifest"))
        os.remove(os.path.join(sd, "plant_bash4.sh"))
        # git work tree: a gitignored file holding a hit is NOT reported; un-ignored it IS (the walk is `git ls-files -co`)
        if shutil.which("git"):
            gt = tempfile.mkdtemp(prefix="gnu_only_git_")
            try:
                os.makedirs(os.path.join(gt, "scripts"))
                subprocess.run(["git", "-C", gt, "init", "-q"], check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                open(os.path.join(gt, "scripts", ".gnu_only_allow"), "w").close()
                with open(os.path.join(gt, "scripts", "gen.sh"), "w") as f:
                    f.write("#!/usr/bin/env bash\ncd /home/someuser/proj\n")
                with open(os.path.join(gt, ".gitignore"), "w") as f:
                    f.write("scripts/gen.sh\n")
                v, _, _, _ = evaluate(gt)
                planted += 1
                if any(x[0] == "scripts/gen.sh" for x in v):
                    fails.append("gitignored file with a hit was reported")
                os.remove(os.path.join(gt, ".gitignore"))
                v, _, _, _ = evaluate(gt)
                if not any(x[0] == "scripts/gen.sh" and x[2] == "home-path" for x in v):
                    fails.append("un-ignored file with a hit was not reported")
            finally:
                shutil.rmtree(gt, ignore_errors=True)
        # extension-less bash-shebang file is scanned
        w("scripts/noext", "#!/usr/bin/env bash\ntimeout 5 x\n")
        v, _, _, _ = evaluate(tmp)
        planted += 1
        if not any(x[0] == "scripts/noext" and x[2] == "timeout" for x in v):
            fails.append("extension-less bash-shebang file not scanned")
        os.remove(os.path.join(sd, "noext"))
        # home paths in py / md; settings.json hook command
        w("scripts/x.py", "ROOT = '/home/someuser/Projects'\n")
        w(".claude/agents/a.md", "see /Users/someuser/Projects\n")
        w("ARCHITECTURE-x.md", "cd /home/someuser/Projects/B\n")
        w(".claude/settings.json", json.dumps({"hooks": {"PostToolUse": [{"hooks": [{"type": "command",
            "command": "/home/someuser/Projects/B/scripts/x.sh --quiet"}]}]}}, indent=2))
        v, _, _, _ = evaluate(tmp)
        for rel in ("scripts/x.py", ".claude/agents/a.md", ".claude/settings.json", "ARCHITECTURE-x.md"):
            planted += 1
            if not any(x[0] == rel and x[2] == "home-path" for x in v):
                fails.append("home-path not flagged in %s" % rel)
        for rel in ("scripts/x.py", ".claude/agents/a.md", ".claude/settings.json", "ARCHITECTURE-x.md"):
            os.remove(os.path.join(tmp, rel))
        # 3. clean again
        v, st, _, _ = evaluate(tmp)
        if v or st:
            fails.append("tree not clean after removing plants: %s %s" % ([fmt(x) for x in v], st))

        # 4. allow-list: exact entry honoured, moved line = STALE, `*` entry MALFORMED, malformed rejected
        w("scripts/a.sh", "#!/usr/bin/env bash\necho one\nnproc\n")
        allow = os.path.join(sd, ".gnu_only_allow")
        with open(allow, "w") as f:
            f.write("# rationale\nscripts/a.sh:3:nproc\n")
        v, st, _, _ = evaluate(tmp)
        if v or st:
            fails.append("allow-list entry not honoured: %s %s" % (v, st))
        w("scripts/a.sh", "#!/usr/bin/env bash\necho one\necho two\nnproc\n")  # the hit moved to line 4
        v, st, _, _ = evaluate(tmp)
        if not st or not v:
            fails.append("moved line not detected as STALE + unallowed (v=%s st=%s)" % (v, st))
        w("scripts/a.sh", "#!/usr/bin/env bash\necho one\nnproc\n")
        with open(allow, "w") as f:
            f.write("scripts/a.sh:*:nproc\n")
        v, st, _, _ = evaluate(tmp)
        if not v or not any("MALFORMED" in x for x in st):
            fails.append("a `*` allow-list entry was not reported MALFORMED (v=%s st=%s)" % (v, st))
        with open(allow, "w") as f:
            f.write("garbage-line\n")
        v, st, _, _ = evaluate(tmp)
        if not st:
            fails.append("malformed allow entry accepted")
        # an empty fingerprint is MALFORMED and exempts nothing
        with open(allow, "w") as f:
            f.write("scripts/a.sh:3:\n")
        v, st, _, _ = evaluate(tmp)
        if not v or not any("MALFORMED" in x for x in st):
            fails.append("an empty-fingerprint allow-list entry was not MALFORMED + unexempt (v=%s st=%s)" % (v, st))
        # a fingerprint exempts only the hit it triggers: `nproc` must not also exempt a second hit on the same line
        w("scripts/b.sh", "#!/usr/bin/env bash\nnproc; sed -i 's/a/b/' f\n")
        with open(allow, "w") as f:
            f.write("scripts/b.sh:2:nproc\n")
        v, st, _, _ = evaluate(tmp)
        kinds = sorted(x[2] for x in v if x[0] == "scripts/b.sh")
        if kinds != ["sed-i"] or st:
            fails.append("allow entry exempted more than its own hit kind (violations=%s stale=%s)" % (kinds, st))
        with open(allow, "w") as f:
            f.write("scripts/b.sh:2:nproc\nscripts/b.sh:2:sed -i\n")
        v, st, _, _ = evaluate(tmp)
        v = [x for x in v if x[0] == "scripts/b.sh"]
        if v or st:
            fails.append("two exact per-kind entries on one line did not exempt both hits (v=%s st=%s)" % (v, st))
        # a 1-char fingerprint matching several hit kinds on its line is MALFORMED (ambiguous) and exempts nothing
        w("scripts/c.sh", "#!/usr/bin/env bash\nsed -i 's/a/b/' f; readlink -f x; date -d tomorrow\n")
        with open(allow, "w") as f:
            f.write("scripts/c.sh:2:-\n")
        v, st, _, _ = evaluate(tmp)
        vc = [x for x in v if x[0] == "scripts/c.sh"]
        if len(vc) < 3 or not any("ambiguous" in x for x in st):
            fails.append("a multi-kind 1-char fingerprint was not MALFORMED + unexempt (v=%s st=%s)" % (vc, st))
        os.remove(os.path.join(sd, "c.sh"))
        # a fingerprint that sits on the line but triggers no hit there is STALE
        with open(allow, "w") as f:
            f.write("scripts/b.sh:2:echo\n")
        v, st, _, _ = evaluate(tmp)
        if not st:
            fails.append("a fingerprint triggering no hit was not reported STALE")
        os.remove(os.path.join(sd, "b.sh"))
        with open(allow, "w") as f:
            f.write("")
        # manifest entry pointing at a missing file is stale
        with open(os.path.join(sd, ".bash32_manifest"), "w") as f:
            f.write("scripts/missing.sh\n")
        v, st, _, _ = evaluate(tmp)
        if not st:
            fails.append("missing manifest file not reported")
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
    if fails:
        for f in fails:
            print("SELF-TEST FAIL: " + f, file=sys.stderr)
        return 1
    print("forbid_gnu_only --self-test: OK (%d planted patterns all failed as expected; clean tree, allow-list, "
          "stale-line, `*`-is-MALFORMED, manifest cases passed)" % planted)
    return 0


def main():
    args = list(ARGS)
    if args[:1] == ["--self-test"]:
        return self_test()
    report = False
    root = os.path.dirname(HERE)
    while args:
        a = args.pop(0)
        if a == "--report":
            report = True
        elif a == "--root" and args:
            root = os.path.abspath(args.pop(0))
        elif a in ("-h", "--help"):
            print("usage: forbid_gnu_only.sh [--report] [--root DIR] | --self-test")
            return 0
        else:
            print("unknown argument: %s" % a, file=sys.stderr)
            return 2
    return run_scan(root, report)


sys.exit(main())
PY
