#!/usr/bin/env bash
# Report whether this VM runs systemd, and what actually starts and supervises the app.
# Read-only: it changes nothing. Run on the VM as a user who can see the app's process.
#
# Usage: ./check-service-manager.sh '<pattern matching the app command line>'
#   e.g. ./check-service-manager.sh 'my-spring-app.*\.jar'

set -u
PATTERN="${1:-}"
if [ -z "$PATTERN" ]; then
  echo "Usage: $0 '<pattern matching the app command line>'" >&2
  exit 2
fi

echo "== Host init system =="
INIT=$(ps -p 1 -o comm= 2>/dev/null | tr -d ' ')
echo "PID 1: ${INIT:-unknown}"
if command -v systemctl >/dev/null 2>&1 && [ "$INIT" = "systemd" ]; then
  echo "systemd: present ($(systemctl --version | head -1))"
  HOST_SYSTEMD=yes
else
  echo "systemd: not running as init"
  HOST_SYSTEMD=no
fi

echo
echo "== App process =="
PID=""
for p in $(pgrep -f "$PATTERN"); do
  # Skip this script and any shell whose command line contains it (it also matches the pattern).
  [ "$p" = "$$" ] && continue
  tr '\0' ' ' < "/proc/$p/cmdline" 2>/dev/null | grep -q 'check-service-manager' && continue
  PID=$p
  break
done
if [ -z "$PID" ]; then
  echo "No process matches '$PATTERN'. Is the app running? Try a broader pattern."
  exit 1
fi
ps -o pid,ppid,user,etime,cmd -p "$PID"

PPID_OF=$(ps -o ppid= -p "$PID" | tr -d ' ')
PARENT=$(ps -o comm= -p "$PPID_OF" 2>/dev/null | tr -d ' ')
echo "Parent: PID $PPID_OF (${PARENT:-unknown})"

CGROUP=$(cat "/proc/$PID/cgroup" 2>/dev/null)
echo "cgroup:"
echo "$CGROUP" | sed 's/^/  /'

UNIT=""
if [ "$HOST_SYSTEMD" = yes ]; then
  UNIT=$(echo "$CGROUP" | grep -o '[^/]*\.service' | tail -1)
fi

echo
echo "== Verdict =="
if [ -n "$UNIT" ] && [ "$UNIT" != "user@.service" ] && ! echo "$UNIT" | grep -q '^user@'; then
  echo "Managed by systemd unit: $UNIT"
  echo "  Details: systemctl status $UNIT ; systemctl cat $UNIT"
  echo "  -> The aap/ design (systemd unit + EnvironmentFile) applies as is."
elif echo "$CGROUP" | grep -qE 'docker|containerd|libpod|podman' || echo "$PARENT" | grep -qE 'containerd-shim|conmon'; then
  echo "Runs in a container (docker/podman)."
  echo "  -> The systemd unit does not apply; see docs/check-service-manager.md."
elif [ "$PARENT" = "supervisord" ] || ps -o cmd= -p "$PPID_OF" 2>/dev/null | grep -q supervisord; then
  echo "Managed by Supervisor."
  echo "  Details: supervisorctl status"
  echo "  -> Use supervisor programs with priorities; see docs/check-service-manager.md."
elif [ "$INIT" != "systemd" ] && [ -d /etc/init.d ]; then
  echo "SysV init host. Check /etc/init.d for a script that starts the app."
  echo "  -> The systemd unit does not apply; see docs/check-service-manager.md."
else
  echo "Started by a script or by hand (parent: ${PARENT:-unknown}), not supervised."
  [ "$HOST_SYSTEMD" = yes ] && echo "  The host has systemd, so moving the app to a systemd unit is the simplest fix."
  echo "  -> Nothing restarts the app after a crash; see docs/check-service-manager.md."
fi
