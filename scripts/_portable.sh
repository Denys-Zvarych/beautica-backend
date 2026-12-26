# canonical: Beautifier/scripts/_portable.sh
# shellcheck shell=bash
# ================================================
# scripts/_portable.sh — phase 659 (D2)
#
# Library — `source` it, do not execute. No shebang. Bash 3.2-safe (macOS /bin/bash): no ${x,,}, no
# declare -A, no mapfile. It sets NO shell options (sourced by scripts that own `set -euo pipefail`).
# It defines only pt_* functions and is the ONLY file in the repo that runs `uname`; every other script
# branches on capabilities (`command -v …`), never on the OS name.
#
# D3: the Linux branch of each function is the command it replaces, moved verbatim with the same flags.
# The Darwin branches cannot run on Linux; they are proven by the macOS CI job (phase 659 D7).
#
#   pt_os (reads cached $_PT_OS)  linux | darwin | <uname -s lower-cased>
#   pt_require_os <os> <why>    exit 2 with the message unless pt_os == <os>
#   pt_require_bash4 [major]    exit 2 (brew hint) when bash < 4; `major` exists only so tests can simulate bash 3
#   pt_timeout [--kill | --kill-after <s>] <secs> cmd…   exit 124 on TERM-timeout, 137 on --kill / KILL-escalation (run_all.sh depends on both)
#   pt_sha256sum [file…]        prints "<hash>  <file>" (stdin when no file)
#   pt_stat_size|pt_stat_mtime|pt_stat_mode|pt_stat_uid [-L] <path>   bytes | epoch s | octal (like %a) | numeric uid
#   pt_have_sha256              true when a SHA-256 tool exists
#   pt_date_from_epoch <epoch> <+fmt>          e.g. pt_date_from_epoch 0 +%H:%M
#   pt_date_offset <YYYY-MM-DD> <days> <+fmt>  base date + N days (honours TZ), e.g. TZ=Europe/Kyiv pt_date_offset 2026-03-28 1 '+%F %u'
#   pt_date_parse <ISO-8601 timestamp> <+fmt>  e.g. pt_date_parse 2026-12-15T10:00:00+02:00 +%s
#   pt_realpath [-m] <path>     resolved absolute path; -m = the path need not exist
#   pt_mv_T <src> <dst>         mv -fT: <dst> is never treated as a directory to move INTO (fails instead)
#   pt_nproc                    CPU count
#   pt_base64_decode            stdin -> stdout
#   pt_proc_list                "<pid> <command line>" per process
#   pt_proc_list_ppid           "<pid> <ppid> <command line>" per process
#   pt_proc_cwd <pid>           that process's working directory (empty when unreadable)
#   pt_proc_exe <pid>           that process's resolved executable path (empty when unreadable)
#   pt_port_pids <port>         pids listening on the TCP port, one per line (empty when none)
#   pt_pty <cmd…>               run a command under a pseudo-terminal ([[ -t 0 ]] true); returns the command's exit status
#   pt_utf8_locale              a UTF-8 locale name that exists on this OS
# ================================================

# _PT_OS is computed ONCE at source time (zero forks on the common path: bash's own $OSTYPE; `uname` only when
# $OSTYPE is unusual). Every pt_* reads the variable — no per-call `$(uname | tr)` subshells (perf, phase 659).
case "${OSTYPE:-}" in
    linux*) _PT_OS=linux ;;
    darwin*) _PT_OS=darwin ;;
    *) _PT_OS="$(uname -s 2>/dev/null | tr '[:upper:]' '[:lower:]')"; : "${_PT_OS:=unknown}" ;;
esac

pt_os() { printf '%s\n' "$_PT_OS"; }

pt_require_os() {
    local want="${1:?pt_require_os <os> <why>}" why="${2:-}"
    if [ "$_PT_OS" != "$want" ]; then
        echo "${0##*/} needs ${want} (${why})" >&2
        exit 2
    fi
    return 0
}

pt_require_bash4() {
    local major="${1:-${BASH_VERSINFO[0]:-0}}"
    if [ "$major" -lt 4 ]; then
        echo "bash >= 4 required (found ${BASH_VERSION:-unknown}). Run: brew install bash (or: brew bundle — see Brewfile) — then re-run (Homebrew bash must be first on PATH, e.g. /opt/homebrew/bin/bash scripts/${0##*/})" >&2
        exit 2
    fi
    return 0
}

# pt_timeout [--kill | --kill-after <s>] <secs> cmd… — GNU timeout / gtimeout, else a perl watchdog (exit codes identical).
# --kill-after <s>: TERM at <secs>, then KILL <s> seconds later if the child is still alive (exit 124 when TERM was enough).
pt_timeout() {
    local kill=0 ka=""
    while :; do
        case "${1:-}" in
            --kill) kill=1; shift ;;
            --kill-after) ka="${2:?pt_timeout --kill-after <s> <secs> cmd…}"; shift 2 ;;
            *) break ;;
        esac
    done
    local secs="${1:?pt_timeout [--kill | --kill-after <s>] <secs> cmd…}"
    shift
    if [ "$_PT_OS" = "linux" ]; then
        # --preserve-status: uutils timeout (ubuntu-26.04) exits 124 on a KILL otherwise; GNU already returns 137 (R26)
        if [ "$kill" = 1 ]; then timeout --preserve-status --signal=KILL "$secs" "$@"
        elif [ -n "$ka" ]; then timeout --kill-after="$ka" "$secs" "$@"
        else timeout "$secs" "$@"; fi
        return $?
    fi
    if command -v gtimeout >/dev/null 2>&1; then
        if [ "$kill" = 1 ]; then gtimeout --preserve-status --signal=KILL "$secs" "$@"
        elif [ -n "$ka" ]; then gtimeout --kill-after="$ka" "$secs" "$@"
        else gtimeout "$secs" "$@"; fi
        return $?
    fi
    perl -e '
        my ($sig, $ka, $secs, @cmd) = @ARGV;
        my $pid = fork();
        defined $pid or exit 125;
        # child leads its own process group so a timeout reaches grandchildren too (GNU timeout does the same)
        if (!$pid) { setpgrp(0, 0); exec { $cmd[0] } @cmd; exit 127; }
        setpgrp($pid, $pid);
        my $timed_out = 0; my $killed = 0;
        my $fwd = sub { kill "TERM", -$pid; kill "TERM", $pid; exit 143; };
        $SIG{TERM} = $fwd; $SIG{INT} = sub { kill "INT", -$pid; kill "INT", $pid; exit 130; };
        $SIG{ALRM} = sub {
            if (!$timed_out) {
                $timed_out = 1; kill $sig, -$pid; kill $sig, $pid;
                if ($sig eq "TERM" && $ka ne "") { alarm $ka; }
            } else { $killed = 1; kill "KILL", -$pid; kill "KILL", $pid; }
        };
        alarm $secs;
        while (waitpid($pid, 0) < 0) { last unless $!{EINTR}; }
        my $st = $?;
        if ($timed_out) { exit($sig eq "KILL" || $killed ? 137 : 124); }
        exit($st & 127 ? 128 + ($st & 127) : $st >> 8);
    ' "$([ "$kill" = 1 ] && echo KILL || echo TERM)" "$ka" "$secs" "$@"
}

pt_sha256sum() {
    if [ "$_PT_OS" = "darwin" ]; then shasum -a 256 "$@"; else sha256sum "$@"; fi
}

# pt_stat_<field> [-L] <path> — -L follows a symlink (stat -L).
_pt_stat() { # <gnu-fmt> <bsd-fmt> [-L] <path>
    local g="$1" b="$2" l=""
    shift 2
    if [ "${1:-}" = "-L" ]; then l="-L"; shift; fi
    if [ "$_PT_OS" = "darwin" ]; then stat ${l:+"$l"} -f "$b" -- "$1"; else stat ${l:+"$l"} -c "$g" -- "$1"; fi
}
pt_stat_size()  { _pt_stat %s %z "$@"; }
pt_stat_mtime() { _pt_stat %Y %m "$@"; }
pt_stat_mode()  { _pt_stat %a %Lp "$@"; }
pt_stat_uid()   { _pt_stat %u %u "$@"; }

# pt_have_sha256: true when a SHA-256 tool is installed (sha256sum on Linux, shasum on macOS).
pt_have_sha256() {
    if [ "$_PT_OS" = "darwin" ]; then command -v shasum >/dev/null 2>&1; else command -v sha256sum >/dev/null 2>&1; fi
}

pt_date_from_epoch() {
    if [ "$_PT_OS" = "darwin" ]; then date -r "$1" "$2"; else date -d "@$1" "$2"; fi
}

pt_date_offset() {
    local base="$1" n="$2" fmt="$3"
    if [ "$_PT_OS" = "darwin" ]; then
        # Noon anchor: date-only input would take the current wall time and can skip a DST edge.
        case "$n" in -*) n="${n}" ;; *) n="+${n}" ;; esac
        date -j -v"${n}d" -f '%Y-%m-%d %H:%M:%S' "$base 12:00:00" "$fmt"
    else
        case "$n" in -*) date -d "$base $n day" "$fmt" ;; *) date -d "$base +$n day" "$fmt" ;; esac
    fi
}

pt_date_parse() {
    local ts="$1" fmt="$2"
    if [ "$_PT_OS" = "darwin" ]; then
        # BSD strptime wants %z as +hhmm: drop fractional seconds, Z -> +0000, +hh:mm -> +hhmm.
        ts="$(printf '%s' "$ts" | sed -E -e 's/\.[0-9]+//' -e 's/Z$/+0000/' -e 's/([+-][0-9]{2}):([0-9]{2})$/\1\2/')"
        date -j -f '%Y-%m-%dT%H:%M:%S%z' "$ts" "$fmt"
    else
        date -d "$ts" "$fmt"
    fi
}

# pt_realpath [-m] <path>
pt_realpath() {
    local m=0
    if [ "${1:-}" = "-m" ]; then m=1; shift; fi
    local p="${1:?pt_realpath [-m] <path>}"
    if [ "$_PT_OS" != "darwin" ]; then
        if [ "$m" = 1 ]; then realpath -m -- "$p"; else readlink -f -- "$p"; fi
        return $?
    fi
    if [ -e "$p" ]; then
        local hops=0 dir base
        while [ -L "$p" ] && [ "$hops" -lt 40 ]; do
            base="$(readlink "$p")"
            case "$base" in /*) p="$base" ;; *) p="$(dirname "$p")/$base" ;; esac
            hops=$((hops + 1))
        done
        if [ -d "$p" ]; then
            (cd -P "$p" && pwd -P)
        else
            dir="$(cd -P "$(dirname "$p")" && pwd -P)" || return 1
            printf '%s/%s\n' "$dir" "$(basename "$p")"
        fi
        return $?
    fi
    python3 -c 'import os,sys; print(os.path.realpath(sys.argv[1]))' "$p"
}

pt_mv_T() {
    if [ "$_PT_OS" = "darwin" ]; then
        # rename(2) onto an existing directory fails (EISDIR/ENOTEMPTY) — the -T guarantee, atomically.
        perl -e 'rename($ARGV[0], $ARGV[1]) or do { print STDERR "mv: cannot move to $ARGV[1]: $!\n"; exit 1 }' -- "$1" "$2"
    else
        mv -fT -- "$1" "$2"
    fi
}

pt_nproc() {
    if [ "$_PT_OS" = "darwin" ]; then sysctl -n hw.ncpu; else nproc; fi
}

pt_base64_decode() {
    if [ "$_PT_OS" = "darwin" ]; then base64 -D; else base64 -d; fi
}

pt_proc_list() {
    ps axww -o pid= -o command=
}

# pt_proc_list_ppid: "<pid> <ppid> <command line>" per process (one read for ancestry walks, no per-pid `ps -p`).
pt_proc_list_ppid() {
    ps axww -o pid= -o ppid= -o command=
}

pt_proc_cwd() {
    if [ "$_PT_OS" = "darwin" ]; then
        lsof -a -d cwd -Fn -p "$1" 2>/dev/null | sed -n 's/^n//p' | head -n 1
    else
        readlink "/proc/$1/cwd" 2>/dev/null || true
    fi
}

pt_proc_exe() {
    if [ "$_PT_OS" = "darwin" ]; then
        ps -o comm= -p "$1" 2>/dev/null
    else
        readlink -f "/proc/$1/exe" 2>/dev/null || true
    fi
}

pt_port_pids() {
    local port="${1:?pt_port_pids <port>}"
    if command -v lsof >/dev/null 2>&1; then
        lsof -t -iTCP:"$port" -sTCP:LISTEN 2>/dev/null | sort -u
    else
        fuser "${port}/tcp" 2>/dev/null | tr -s '[:space:]' '\n' | sed '/^$/d' | sort -u
    fi
    return 0
}

# pt_pty <cmd…> — run a command under a pseudo-terminal (`[[ -t 0 ]]` true) and return its exit status. Linux:
# util-linux `script -qec`. Darwin: a python3 stdlib `pty` runner (BSD `script` injects ^D ahead of piped stdin; phase 659 R22).
# The runner forwards stdin to the pty (the CHILD clears echo on the slave before exec when stdin is not a tty, like
# util-linux script; the parent writes no stdin byte until the child signals that over a pipe; R22(c)), sends ^D at stdin EOF
# (twice when the last byte was not a newline, to flush the partial line first), copies pty output to stdout, and exits
# with the child's status (a signal death N -> 128+N). Python 3.9 compatible, stdlib only.
pt_pty() {
    if [ "$_PT_OS" != "darwin" ]; then
        local q="" a
        for a in "$@"; do q="$q$(printf '%q ' "$a")"; done
        script -qec "$q" /dev/null
        return $?
    fi
    python3 -I -c '
import os, pty, select, sys, termios
argv = sys.argv[1:]
if not argv:
    sys.exit(2)
piped = not os.isatty(0)
rd, wr = os.pipe()
pid, fd = pty.fork()
if pid == 0:
    os.close(rd)
    try:
        if piped:
            attrs = termios.tcgetattr(0)
            attrs[3] &= ~termios.ECHO
            termios.tcsetattr(0, termios.TCSANOW, attrs)
    except Exception:
        pass
    os.write(wr, b"1")
    try:
        os.execvp(argv[0], argv)
    except Exception as exc:
        sys.stderr.write("pt_pty: cannot run %s: %s\n" % (argv[0], exc))
    os._exit(127)
os.close(wr)
os.read(rd, 1)
os.close(rd)
def put(dst, data):
    while data:
        n = os.write(dst, data)
        data = data[n:]
watch = [fd, 0]
last = b"\n"
while fd in watch:
    ready, _, _ = select.select(watch, [], [])
    if 0 in ready and 0 in watch:
        data = os.read(0, 4096)
        if data:
            last = data[-1:]
            try:
                put(fd, data)
            except OSError:
                watch.remove(0)
        else:
            watch.remove(0)
            try:
                put(fd, b"\x04" if last == b"\n" else b"\x04\x04")
            except OSError:
                pass
    if fd in ready:
        try:
            data = os.read(fd, 4096)
        except OSError:
            data = b""
        if not data:
            break
        put(1, data)
_, status = os.waitpid(pid, 0)
code = os.waitstatus_to_exitcode(status)
sys.exit(128 - code if code < 0 else code)
' "$@"
}

pt_utf8_locale() {
    if [ "$_PT_OS" = "darwin" ]; then
        if locale -a 2>/dev/null | grep -qx 'C.UTF-8'; then echo C.UTF-8; else echo en_US.UTF-8; fi
    else
        echo C.UTF-8
    fi
}
