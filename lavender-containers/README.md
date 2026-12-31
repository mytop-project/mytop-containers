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
- The standalone window (`rainbow-environment-manager`, `ManagerWindow.qml`) contains
  Environments, Templates and images, Activity, and Settings. Open the wizard with
  `--create` or a box’s applications with `--environment <id> --section apps`.
  A second launch sends the request to the existing window.
- `plasmoid/`, `kcm/`: thin wrappers (panel applet `org.lavender.containers`, settings module `kcm_lavender_containers`).
- `tests/`: `FakeDaemon` and two QtTest suites.

## Test

```
cmake -S lavender-containers -B build && cmake --build build && ctest --test-dir build --output-on-failure
```

CI runs this in `.github/workflows/ci.yml` (job `desktop-ui`, Ubuntu 24.04, Qt 6.4, offscreen). Do not build it on the workstation.

## Native qualification

The hosted `native-distrobox` job uses a unique disposable Distrobox and rootless Podman.
It exercises the provider code for creation, discovery, entry, application export, listing and
removal, upgrade, refusal to delete a running box, and deletion after stopping. The manual
`CI` workflow also runs `nativeBoxWizard` in `desktop-ui` with the built agent and Qt client.
It tests the direct creation form, inventory reload, runtime identity and typed deletion.
Do not enable either test in a personal session.

The Fedora `installed-manager` job resolves `mytop-containers.desktop` with
`/usr/lib/lavender/share` first in `XDG_DATA_DIRS`. It checks the published manager and the
candidate RPM in a clean container. Its inventory socket is a fixture. The packaged entry
point and the rootless provider are tested separately. These checks do not exercise a real
Lavender login, a graphical terminal emulator, a VM installation or an application launch.

## Distrobox in the manager

Use **Find containers** for existing boxes. The manager matches the full IDs from local
Podman against its `manager=distrobox` label filter. Enrollment is explicit. To create a
new box, open **New environment** and choose **Distrobox** in direct setup. A box shares
the host kernel, home and desktop. Only allow an unverified image when you trust its
source. Changing the image clears that choice. A policy rejection still blocks creation.

Open a box’s full details for **Terminal** or **Upgrade in terminal**. Entry may start a
stopped box. The terminal shows the outcome of an upgrade. Under **Applications**, use
**List exports** to see exported launchers. For **Export** or **Remove launcher**, enter
the absolute path to the guest desktop file. Removal asks for confirmation and leaves
the app installed. These actions may start the box. Stop the box and type its exact name
to delete it. Deletion also removes its Distrobox exports.

The service only manages rootless Podman boxes. Docker, lilipod, rootful engines, fuzzy
app-name matching, binary exports and installing guest packages from this panel are
unsupported. Native actions require an agent that understands `compartment-distrobox`.
A whole OS requires a VM provider. The current VM providers support a full desktop or
no display. They cannot put individual guest app windows on this desktop.

### Whole home and host services in a virtual machine

These are composed from facilities the host reports, never granted by default and never dropped quietly:

| Choice | Made from | Needs (reported by the host probe) |
| --- | --- | --- |
| My whole home folder, to read / to read and change | a virtiofs share tagged `home` with shared memory backing (`memfd`, `shared`) | `VIRTIOFS` (virtiofsd) |
| The internet and services on this computer | a QEMU bridge (`virbr0` or an allowed bridge) | `QEMU_BRIDGE_HELPER` and a bridge its policy allows |

The request carries only the access level (`home`: `READ_ONLY` or `READ_WRITE`). The service resolves the home directory of the
user it runs as when the VM is defined, so no path of this computer is written into a request. If virtiofsd or the bridge helper is
missing, the choice is a conflict that names the missing piece; nothing is weakened for you.

Mounting the share is the guest's part, and the manager does not claim it happened: a Linux guest that runs cloud-init and was given
the seed the service can write (`VmProvisioning.CloudInit` with `mountHome`) mounts it at `/mnt/host-home` at boot and prints a
failure on the guest console. Any other Linux guest needs `sudo mount -t virtiofs home /mnt/host-home`, which is shown after
creation. Windows needs the virtio-win virtiofs driver and WinFsp inside the guest.

On `qemu:///system` the service binds each share to an exact, root-owned virtiofsd that lists
`--translate-uid` and `--translate-gid`. The daemon maps every guest user and group to the desktop
account; guest users are therefore not isolated from one another within the share. A read-only
share additionally needs libvirt 11 or newer and a virtiofsd that lists `--readonly`. The service
never changes host permissions or labels. The libvirt account must still be able to reach the
VM disks, and the daemon must be able to reach the shared folder.

A system VM can route sound over its SPICE display without exposing the desktop's PipeWire socket
to libvirt's account. Sound plays while a SPICE viewer is connected; it is not a persistent host audio
service. Session VMs can continue using the desktop's PipeWire socket directly.

The guest still needs to mount the share. Individual guest app windows through Windowcast and
automatic mounting in an installer-based guest require guest-side integration; do not treat
the attached share as a successful guest mount.

### First run

An empty inventory is not a search result. **Find containers** and **Find virtual machines** use the existing
read-only discovery of this user's rootless Podman and libvirt user-session workloads. Results distinguish
no unenrolled workloads from a failed provider lookup. A failed inventory connection offers retry instead.
Explicit enrollment remains separate from discovery; this does not start or change an unenrolled workload.
Distrobox-backed entries can be identified by the existing provider metadata when available.
