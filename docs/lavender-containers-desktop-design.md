# Lavender native containerization controls: design

Status: first slice built on `review/lavender-containers-ui`. Base: `49c8358` (the daemon lane's newest green tip, `ci/daemon-runbook`).
Lavender is the Mytop Linux desktop, based on KDE Plasma. No package or user-visible name of ours uses the word
"plasma"; packages are `lavender-*` (mobile: `lilac-*`).

The desktop itself manages what `container-agent` runs. There is no separate app: the surfaces below are a panel applet,
a Settings module, viewer launch, launcher entries and notifications, all talking to the one daemon.

## What the daemon already provides (read from the code, not assumed)

- A per-user Unix socket (`$XDG_RUNTIME_DIR/mytop-container-agent/agent.sock`), one request line (at most 224 bytes) and
  one reply line per connection, owner-only through `SO_PEERCRED`. Clients declare `@proto=N`; the newest is 2.
- Inventory of **compartments** (`compartments`, `compartment-statuses`, `reload-inventory`), kinds `ROOTLESS_PODMAN`,
  `INTEGRATED_CONTAINER` (distrobox-style, protocol 2) and `LIBVIRT_QEMU_SESSION`.
- Lifecycle `compartment-start|stop|pause|resume|inspect`, VM display and serial previews, and `compartment-capabilities`,
  the **isolation evidence**: effective guarantees, planned guarantees and residual authority per instance.
- CLI-only provisioning: `vm-define SPEC.json`, `integrated-create SPEC.json ID`, `enroll`, `unenroll`, `compose-enroll`,
  `docker-context`, `podman-socket`, snapshots, `host-capabilities`, `libvirt-capabilities` (native KVM versus emulated per
  architecture), `compartment-metrics`, `compartment-events`.

## Surfaces and the daemon API each needs

| Surface | Daemon API it uses | State |
| --- | --- | --- |
| Panel applet: live state, start/stop/pause/resume | `desktop-snapshot [SINCE]` (new), then the existing `compartment-*` verbs | slice built |
| Notifications | `events` inside `desktop-snapshot` (new journal) | slice built |
| Isolation panel | `desktop-isolation ID INSTANCE` (new) over `compartment-capabilities` | slice built |
| Settings module: list, create, edit, remove | `desktop-validate KIND NAME` (new), staged spec, then `vm-define` / `integrated-create` / `enroll` / `unenroll` + `reload-inventory` | list and validate built; create/edit/remove designed |
| Console and display | existing `compartment-console`, `compartment-display`; viewer launch via `mytop-view-compartment` and `mytop-view-compartment-graphics` (package `mytop-container-agent-vm`) | designed; applet only shows availability |
| App export to the launcher | `ExportedApp` entry generator (new, pure) plus a launch shim | generator built; discovery and shim designed |
| Acceleration, devices and networking pickers | `host-capabilities`, `libvirt-capabilities` | designed |

### Transport: the existing local socket, not D-Bus

A JVM D-Bus binding would be a new dependency in a daemon that has none, and the Qt side already has a local-socket client.
The desktop speaks the same line protocol, declaring `@proto=2`. All new commands are named `desktop-*`, so no existing
client can send them by accident. `desktop-capabilities` returns `{apiVersion, operations, authorization}`.
A D-Bus facade (for sandboxed clients) can be a thin adapter later; it needs no daemon change.

### Authorization

The socket is owner-only, so every user-level request is already the user's own. Privileged operations (system libvirt,
rootful engines) are a different trust level and need polkit:

- Actions: `org.lavender.containers.system-vm`, `org.lavender.containers.rootful-container`
  (policy file belongs to the packaging spec; not shipped in this slice).
- The JDK does not expose the peer's PID on a Unix socket, so the daemon asks polkit (`pkcheck --process PID,STARTTIME
  --allow-user-interaction`) about its own process. That is a confirmation and administrator gate, not proof of which
  client asked; the owner-only socket is what identifies the user.
- Both operations are declared and **refused as unsupported** (before any polkit prompt) because no backend exists. The
  UI must show them as unavailable, never as a toggle that does nothing.

### Events

The daemon keeps a bounded journal. Each `desktop-snapshot` observes states, diffs them with the previous observation
(appeared, removed, state changed) and records lifecycle failures. A failed observation never generates an event and does
not replace the last known state. Clients pass the last cursor; a stale or future cursor (daemon restarted, events dropped)
returns `reset: true` and the client relies on the workload list alone. No cursor means "from now". Polling every 3 seconds
is the first slice; a streaming connection is a later change that does not alter the event shape.

### Specs and request size

Requests are limited to 224 bytes, so a spec cannot ride in a request. The settings module writes the spec to
`$XDG_RUNTIME_DIR/mytop-container-agent/specs/NAME.json` (mode 0600) and calls `desktop-validate vm|container NAME`, which decodes it
with the same constructors creation uses and, for VMs, checks `unmetHostRequirements` against the host probe. Creation in
this slice still goes through the existing CLI verbs run by the settings module, followed by `reload-inventory`. A
service-side `desktop-create` (so the UI needs no CLI) is the next daemon change; it reuses `VmProvisioner` and
`IntegratedProvisioner` and adds no new rules.

### Isolation panel: what may be shown

The panel is generated by the daemon, not by the UI. Rules, enforced in `IsolationPanel.kt` and its tests:

1. A guarantee is **proven** only if the daemon observed it on the running instance (`effectiveGuarantees`, instance observed).
2. Everything else is **not proven**, with the reason (planned for next start, not observed, no evidence). Not proven is not
   "unsafe" and not "safe"; the panel says the guarantee is not claimed.
3. Residual authority (shared kernel, home, display, audio, GPU, device nodes, engine socket, privileged mode...) is listed in plain
   text, with planned entries labelled as such. Every enum value has text; a test fails if one is added without it.
4. A provider the daemon cannot observe (VM not running, libvirt unreachable) proves nothing.
5. The UI never adds a claim of its own, and uses no word such as "secure" or "sandboxed".

### Export to the launcher (distrobox-style)

Only `INTEGRATED_CONTAINER` is exportable. An entry is `lavender-containers-<compartment>-<app>.desktop` with
`Exec=lavender-containers-launch <compartment> <app>`, `StartupWMClass=<app>` (so the launcher groups windows by the app's own class),
`X-Lavender-Compartment=<id>` (so the shell can mark origin), and an `Icon` name from the container's icon theme. Names are validated
(no paths, no control characters). Not yet built: discovering a container's applications, installing the entries, the launch shim,
and the Carabiner side of window-origin badges (`TRUSTED_WINDOW_ORIGIN` is a guarantee no provider proves today).

### Settings module contents (create/edit/remove)

Container and VM forms map one-to-one onto `IntegratedSpec` and `VmSpec` fields (image and pull policy, limits, shared folders,
devices, GPU tier, network; for VMs: architecture, machine, acceleration native or emulated, firmware, TPM, disks, shares, display,
bridge). Windows and WinBoat-style guests are VM specs with `guest=WINDOWS`, a TPM and UEFI. Each acceleration choice is shown with the
probe's evidence and refused when the probe says it is unavailable. Removal confirms and says whether disks are kept.

### Palette and naming

Colors are in one file, `lavender-containers/qml/LavenderPalette.qml` (Onii Lavender `#AAA4E6` family; Lilac is the mobile variant).
When the shared token package exists, swapping that single file is the whole change.
Plasmoid and KCM IDs are `org.lavender.containers`, `kcm_lavender_containers`. The package is `lavender-containers`.

## Layout in this repository

- `container-agent/.../Desktop*.kt`, `IsolationPanel.kt`, `ExportedApps.kt`: daemon API and tests (`DesktopApiTest`).
- `lavender-containers/`: Qt 6 client library and QML (`src/`, `qml/`), applet package (`plasmoid/`), settings module package (`kcm/`),
  and tests with a fake daemon (`tests/`). Packaging, when needed, is a separate spec under `packaging/`, not the session scripts.

## What this slice does not do

See `lavender-containers/README.md`, section "Never run against".
