# lavender-containers

Lavender's native controls for the workloads `container-agent` runs: a panel applet and a Settings module, both based on KDE Plasma,
over one Qt 6 client library. Design: `../docs/lavender-containers-desktop-design.md`.

## Layout

- `src/`: `DaemonClient` (the daemon's line protocol, `@proto=2`), `WorkloadModel`, `ContainersController`, plugin and registration.
- `qml/`: the views (`ContainersView`, `WorkloadList`, `IsolationView`, `CreateContainerForm`) and `LavenderPalette.qml`, the only
  place colors, spacing and type sizes live (swap point for the shared token package). Its colors are system color roles (Breeze
  Light and Dark, accent included), read live; the tests check readability under both. The manager's pages: the list (search,
  group by group, kind or status), the environment page (overview, what it can reach), and Create, which asks what to run, then
  base (images already on this computer first), name, size, network, storage and a review. `WorkloadFilter` only narrows and
  orders what the daemon reported. Images on this computer come from the user's own `podman images`, read only.
- The standalone window (`rainbow-environment-manager`, `ManagerWindow.qml`) follows tracker #1008 section 6: a sidebar of ten
  pages (Environments, Templates, Services, Devices, Policy, Defaults, Updates, Backups, Activity, Providers), a page header, and
  a status bar whose counts filter the table. Below 760 px the sidebar is a drawer. A page whose backend the environment service
  lacks shows what it will do and "Not available with this version of the environment service". Command line: `--page <id>`,
  `--environment <id>`, `--section <name>`, `--create`; anything else prints usage. Ctrl+B collapses the sidebar, Alt+1 to Alt+0
  jump to the pages.
- `plasmoid/`, `kcm/`: thin wrappers (panel applet `org.lavender.containers`, settings module `kcm_lavender_containers`).
- `tests/`: `FakeDaemon` and two QtTest suites.

## Test

```
cmake -S lavender-containers -B build && cmake --build build && ctest --test-dir build --output-on-failure
```

CI runs this in `.github/workflows/ci.yml` (job `desktop-ui`, Ubuntu 24.04, Qt 6.4, offscreen). Do not build it on the workstation.

## Never run against

Everything below was NOT exercised; the tests use a fake daemon that reproduces the reply shapes in the Kotlin sources.

- A real Podman, Docker-compatible socket, distrobox-style container, libvirt/QEMU VM (native or cross-architecture), or a Windows/WinBoat guest.
- A real `container-agent` process: the Kotlin API is unit-tested only, and the real socket framing was not driven by the Qt client.
- A real Lavender or Plasma session: `plasmoid/contents/ui/main.qml` and `kcm/contents/ui/main.qml` import KDE libraries that CI does
  not have, so they were never loaded, not even syntax-checked by the QML engine. The plasmoid and KCM package metadata and install paths
  are unverified against Plasma 6.8.
- `pkcheck` and polkit: only the command line and the decision logic are tested; no policy file ships yet and no operation uses it.
- Viewer launch (`mytop-view-compartment`), exported launcher entries, window-origin badges in Carabiner, desktop notifications on screen,
  the QML plugin load path (`import Lavender.Containers` from an installed module), icons, translations, accessibility, dark/light themes.
- Creation and removal against a real provider: the Environments page can create a container or a virtual machine, and the tests drive that flow
  against the fake daemon only. No create has run against a real Podman or libvirt session yet.

### First run

An empty inventory is not a search result. **Find containers** and **Find virtual machines** use the existing
read-only discovery of this user's rootless Podman and libvirt user-session workloads. Results distinguish
no unenrolled workloads from a failed provider lookup. A failed inventory connection offers retry instead.
Explicit enrollment remains separate from discovery; this does not start or change an unenrolled workload.
Distrobox-backed entries can be identified by the existing provider metadata when available.
