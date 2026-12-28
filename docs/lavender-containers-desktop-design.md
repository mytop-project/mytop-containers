# Lavender native containerization controls: design

Status: first slice built on `review/lavender-containers-ui`. Base: `49c8358` (the daemon lane's newest green tip, `ci/daemon-runbook`).
Lavender is the Mytop Linux desktop, based on KDE Plasma. No package or user-visible name of ours uses the word
"plasma"; packages are `lavender-*` (mobile: `lilac-*`).

The desktop itself manages what `container-agent` runs. There is no separate app: the surfaces below are a panel applet,
a Settings module, viewer launch, launcher entries and notifications, all talking to the one daemon.

## What the daemon already provides (read from the code, not assumed)

- A per-user Unix socket (`$XDG_RUNTIME_DIR/rainbow-virtd/agent.sock`), one request line (at most 224 bytes) and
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
| Console and display | existing `compartment-console`, `compartment-display`; viewer launch via `mytop-view-compartment` and `mytop-view-compartment-graphics` (package `rainbow-virtd-vm`) | designed; applet only shows availability |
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
`$XDG_RUNTIME_DIR/rainbow-virtd/specs/NAME.json` (mode 0600) and calls `desktop-validate vm|container NAME`, which decodes it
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

The native export design applies to `INTEGRATED_CONTAINER` only. Until the daemon provides discovery,
export and the launch shim, every workload reports `exportable: false`. The Applications view can
read existing Distrobox-exported desktop entries independently. Those entries are not an installed-package inventory.
A future native entry is `lavender-containers-<compartment>-<app>.desktop` with
`Exec=lavender-containers-launch <compartment> <app>`, `StartupWMClass=<app>` (so the launcher groups windows by the app's own class),
`X-Lavender-Compartment=<id>` (so the shell can mark origin), and an `Icon` name from the container's icon theme. Names are validated
(no paths, no control characters). Not yet built: discovering a container's applications, installing the entries, the launch shim,
and the Carabiner side of window-origin badges (`TRUSTED_WINDOW_ORIGIN` is a guarantee no provider proves today).

Package management needs a separate provider contract. It must identify the selected enrolled compartment
and its exact current runtime, query only the package manager inside that environment, and distinguish unavailable,
unsupported and empty inventories. Package installation or removal must use a scoped, authorized operation in that
environment, never fall back to the host package manager or execute arbitrary commands supplied by the desktop.
There is no such provider operation in this daemon yet.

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

## Proposal: editing an existing workload (`desktop-describe`, not built)

Status: proposal only. Nothing in the UI edits an existing VM or container today, and nothing re-defines a domain to fake an edit.
Defining a second domain with the same name is not an edit: libvirt keeps one domain per UUID, so a re-define under a new UUID makes a different VM.

**Provider readback.** An edit form must start from what the provider has, not from what the UI once submitted.

- `desktop-describe ID INSTANCE` (new, read-only, no polkit). It answers with the same `VmSpec` or `IntegratedSpec` JSON the create forms
  send, built from the provider: for a VM, the persistent (inactive) domain XML parsed back into `VmSpec` fields (`virsh dumpxml --inactive`
  semantics); for a container, `podman inspect` mapped onto `IntegratedSpec`.
- Every field the daemon cannot read back is listed in `unreadable: [...]` with a reason, so the form shows it as unknown and never submits a default for it.
- The reply carries `revision`: a hash of the persistent definition. An edit sends it back; the daemon refuses with `stale` if it changed meanwhile.

**Applying an edit.** `desktop-update VM-UUID SPEC-NAME REVISION` (staged spec, as `desktop-validate`):

- VM: only fields libvirt can change on the persistent definition of a stopped domain (CPUs, memory, firmware, network, display, shares, devices, extra disks).
  The domain keeps its UUID, so the enrollment, the inventory and the persisted pending record keep pointing at it. Existing disk files are never recreated or resized by an edit.
  A running VM gets the change at its next start and the form says so.
- Container: Podman cannot change most settings of an existing container. The honest edit is create-new-then-switch: create a second container from the edited spec,
  verify it, then unenroll the old one (kept, never deleted). The form says that this is what happens.
- After any edit: provider readback again (`desktop-describe`), shown next to what was asked, with any difference highlighted. The UUID shown before and after must match.

**Tests (fake daemon):** readback shapes, stale revision refusal, same UUID after reopen, a field the provider cannot read shown as unknown,
and no call to `vm-define` from any edit path.

## Force stop (built)

`compartment-force-stop ID INSTANCE EXECUTION` powers a VM off without the guest (libvirt `destroy`). It exists only for VMs, is bound to
the execution the daemon reported, and is refused without one. `desktop-snapshot` offers `FORCE_STOP` only for a VM that exists as a running,
paused, suspended, blocked or shutting-down domain. The UI asks for confirmation first and says unsaved guest work is lost.
Stop keeps the observed-state wording: Shutdown requested, Shutting down, Stopped only when seen shut off, Shutdown not confirmed after the timeout
(90 seconds by default, with a hint to use Force stop).

For libvirt VMs, the daemon waits up to 15 seconds after requesting graceful shutdown. A completed reply has state `shutoff` only after the enrolled domain was observed inactive and shut off. A timeout or a crash returns a failure, and a replaced or missing execution is reported as unavailable. Force stop remains a separate operation and requires the observed execution ID. The desktop event journal starts a new history when a workload ID has been reused for a different runtime instance.
