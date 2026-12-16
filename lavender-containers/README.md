# lavender-containers

Lavender's native controls for the workloads `container-agent` runs: a panel applet and a Settings module, both based on KDE Plasma,
over one Qt 6 client library. Design: `../docs/lavender-containers-desktop-design.md`.

## Layout

- `src/`: `DaemonClient` (the daemon's line protocol, `@proto=2`), `WorkloadModel`, `ContainersController`, plugin and registration.
- `qml/`: the views (`ContainersView`, `WorkloadList`, `IsolationView`, `CreateContainerForm`) and `LavenderPalette.qml`, the only
  place colors, spacing and type sizes live (swap point for the shared token package).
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
- Creation, editing and removal: the settings page only stages and validates specs today.


### First run

An empty daemon inventory is not a search result. **Find containers** and
**Find virtual machines** perform read-only discovery of this user's rootless
Podman and `qemu:///session` environments without requiring a separate enrollment
screen first. The results distinguish no unenrolled workloads from a failed
provider lookup; a failed inventory connection offers retry instead. One can
then explicitly enroll a listed environment without starting or changing its
runtime. This is not Distrobox-specific detection or support for creating,
entering, exporting, or starting an unenrolled workload.
