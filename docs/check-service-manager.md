# Does my service use systemd?

The deployment design in [`deploy/`](../deploy) relies on systemd to start Vault Proxy before the app, wait for
the Proxy to log in, restart the app on crashes, and start everything on boot. Check two things first: whether
the VM runs systemd at all, and whether **your app** is actually started by it. Many VMs run systemd while the app
is still started by a `nohup` script.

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
| `systemd` and a `*.service` cgroup | systemd: the `deploy/` design applies as is |
| `supervisord` | Supervisor |
| `containerd-shim`, `conmon`, or a docker/podman cgroup | A container |
| `bash`, `sh`, or PID 1 with no service cgroup | A start script (`nohup`, `start.sh`, cron `@reboot`) |
| `init` with scripts in `/etc/init.d` | SysV init |

Also look at how your current deployment starts the app: the Ansible `service`/`systemd` module means systemd,
while `shell: nohup ...` means a script.

## 2. What changes without systemd

The Vault flow stays the same: Jenkins mints the wrapped secret ID, Vault Proxy logs in, and the app reads through
the Proxy. Only the part that starts and watches the processes changes. systemd did four jobs:

| Job | systemd | Supervisor | Container (Docker/Podman) | Plain start script |
|---|---|---|---|---|
| Start Proxy before the app | `Requires` + `After` | `priority` | Proxy as a sidecar, `depends_on` | Script starts Proxy first |
| Wait until Proxy has logged in | `ExecStartPre` loop | Wait loop in the app's `command` wrapper | Healthcheck + `condition: service_healthy` | Same wait loop |
| Restart the app on crash, not the Proxy | `Restart=on-failure` / `Restart=no` | `autorestart=true` / `false` | Restart policy per container | None (weak point) |
| Start on boot | `systemctl enable` | Supervisor itself must start on boot | Restart policy or a generated systemd unit | cron `@reboot` or an init script |

Consequences:

- With a plain start script, nothing restarts the app after a crash. Add an alert for the Proxy not running, since
  a reboot still needs the Jenkins `REINIT_ONLY` run.
- The Ansible playbook uses the `systemd` module to stop and start services. For another supervisor those tasks
  change (`supervisorctl`, `docker compose`, or your scripts); the minting and file placement stay identical.

## 3. Host has systemd, app doesn't use it

Moving the app to a systemd unit is usually the simplest fix. Without root, systemd user services
(`systemctl --user`, with `loginctl enable-linger` so they start at boot) can do most of the same jobs; check with
your Linux admins whether that is allowed.
