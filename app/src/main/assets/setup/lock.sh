# One setup job of a kind at a time, for install.sh and droid-install-engine, which source this (POSIX sh: Android's
# shell runs one, Alpine's bash the other).
# Without root, Droid's helper carries on with a job after the app that started it is gone (the owner closed Droid
# mid-setup, say), and the reopened app starts it again. The second waits for the first, showing the first one's
# progress, then does what is left, which is quick once the first has done the work.

# lock FILE: holds FILE (flock, on fd 9) until this script ends, waiting first while another job holds it. The kernel
# lets go when the holder ends, so a job that was killed leaves nothing to clear up. The holder keeps what it's doing
# in FILE, for a job waiting on it to show.
lock() {
  LOCK=$1
  exec 9>>"$LOCK"
  if ! _take; then
    echo "step: waiting"
    _seen= _still=0
    until _take; do
      _now=$(cat "$LOCK" 2>/dev/null) || _now=
      case "$_now" in ''|'step: done'|"$_seen") _still=$((_still + 1)) ;; *) echo "$_now"; _seen=$_now _still=0 ;; esac
      # Ten minutes without a word from it: it's stuck (on a download that stalled, say), and waiting on helps nobody.
      [ $_still -lt 300 ] || { echo "step: stuck"; echo "An earlier setup is stuck" >&2; exit 1; }
      sleep 2
    done
  fi
  : > "$LOCK"
}
# (flock is handed the file as fd 8: Android's shell keeps fds it opened with exec, such as 9, from what it runs)
_take() { flock -n 8 8>&9; }

# What the job is doing, for the app (which shows it in the owner's language) and for a job waiting on this one.
step() { _say "step: $*"; }
progress() { _say "progress: $1"; }  # megabytes downloaded so far
_say() { echo "$1"; [ -z "${LOCK:-}" ] || echo "$1" > "$LOCK" 2>/dev/null || true; }

# watch PATH PID: progress lines while PID runs, as PATH (the file or folder it downloads into) grows.
watch() {
  _last=
  while kill -0 "$2" 2>/dev/null; do
    _mb=$(du -sm "$1" 2>/dev/null | cut -f1) || _mb=
    case "$_mb" in ''|0|"$_last") ;; *) progress "$_mb"; _last=$_mb ;; esac
    sleep 2
  done
}
