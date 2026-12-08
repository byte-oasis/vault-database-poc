# Does my service use systemd?

The deployment design in [`aap/`](../aap) runs the app as a systemd unit. systemd reads the Secret ID file as root
and passes it to the JVM (`EnvironmentFile=`), restarts the app after a crash, and starts it on boot. Check two
things first: whether the VM runs systemd at all, and whether **your app** is actually started by it. Many VMs run
systemd while the app is still started by a `nohup` script.

## 1. Run the check

```bash
./scripts/check-service-manager.sh 'my-spring-app.*\.jar'
```

The script is read-only. It prints the host's init system, the app process, its parent and cgroup, and a verdict.

Manual equivalent:

```bash
ps -p 1 -o comm=                     # "systemd" means the host uses systemd; "init" usually means SysV
systemctl --version                  # works only if systemd is present

PID=$(pgrep -f 'my-spring-app.*\.jar' | head -1)
systemctl status "$PID"              # if a unit runs it, this names it
cat /proc/$PID/cgroup                # ".../system.slice/<name>.service" means a systemd unit
ps -o pid,ppid,user,cmd -p "$PID"
ps -o comm= -p "$(ps -o ppid= -p "$PID" | tr -d ' ')"   # the parent process
```

| Parent / cgroup shows | Your app is run by |
|---|---|
| `systemd` and a `*.service` cgroup | systemd: the `aap/` design applies as is |
| `systemd` but no `*.service` cgroup (often `session-N.scope`) | A `nohup` script whose shell exited: **not supervised** |
| `supervisord` | Supervisor |
| `containerd-shim`, `conmon`, or a docker/podman cgroup | A container |
| `init` with scripts in `/etc/init.d` | SysV init |

## 2. Moving from `nohup` to the unit

When the host has systemd but the app runs under `nohup`, the `aap/` role does the move for you:

1. It installs `start.sh` (checks, then `exec java`) and `/etc/systemd/system/<app>.service`.
2. If `app_process_pattern` is set, it stops the running `nohup` copy once (graceful `SIGTERM`, up to 60 s).
3. It enables and restarts the unit, then waits for `/actuator/health` to report `UP`.

Remove any other way of starting the app (cron `@reboot`, `rc.local`, old deploy tasks), or two copies will
compete for the port. The new `start.sh` refuses to run outside systemd, which catches most leftovers.

Check in DEV afterwards:

```bash
./scripts/check-service-manager.sh 'my-spring-app.*\.jar'   # should say: Managed by systemd unit
sudo systemctl kill -s KILL <app>                            # should come back after ~15 s (long-lived Secret ID only)
journalctl -u <app> -n 50
```

Installing a system unit needs root. Without it, ask your Linux admins about a user service
(`systemctl --user` with `loginctl enable-linger`).

## 3. If the host has no systemd

The Vault flow is unchanged; only the part that starts and watches the JVM changes. Replace each job the unit does:

| Job | systemd unit | Without systemd |
|---|---|---|
| Keep the Secret ID file unreadable by the app account | `EnvironmentFile=` read by root | A root-owned wrapper that reads the file and drops privileges (for example `runuser`) before `exec java` |
| Restart after a crash | `Restart=on-failure` | Supervisor `autorestart=true`, a container restart policy, or nothing (plain script) |
| Stop retrying on an expired Secret ID | `StartLimitBurst=3` | Supervisor `startretries=3` |
| Start on boot | `systemctl enable` | Supervisor started on boot, a container restart policy, or an init script |
