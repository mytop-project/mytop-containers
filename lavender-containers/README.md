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

### Guided creation and host setup

**New environment** opens the guided planner. Choose Container, Virtual machine, or let the
planner select a kind. The questions and provider choices follow the provider contract and
the host's actual reports; Direct setup remains available for an explicit provider.
The review's **Host setup** checks the components needed by the selected configuration.
**Show optional components** expands this into a fuller stack inventory. Missing required
checks block creation, including at the controller boundary. Nothing is installed or
started by the checklist. It can copy a package suggestion, then refresh the probes.

The package hints in `stack/requirements.json` cover Fedora and Debian-family hosts. They are
hints, not a package-availability or installation guarantee. Fedora image-based systems
use rpm-ostree layering and need a reboot; other distributions show checks without a guessed
install command. Hardware, permissions, libvirt authorization, bridge policy, and guest
drivers cannot be fixed by installing a package. An older service that does not report a
required tool leaves the check unverified until the service is updated.

| Layer | Host components | Notes |
| --- | --- | --- |
| Container | rootless Podman; Distrobox if selected | Rootless networking normally needs pasta or slirp4netns. The actual Podman configuration still determines networking. |
| VM core | QEMU, qemu-img, libvirt QEMU driver and Python bindings, UEFI firmware | The user or system libvirt connection must actually be accessible. KVM needs an accessible /dev/kvm; otherwise emulation is slower. |
| Desktop | QEMU SPICE module and GTK/SPICE viewer bindings | Container app windows need the current Wayland socket. VNC is an optional alternative viewer. |
| Sharing | virtiofsd; system connections also need ID translation, and read-only shares need compatible versions | The guest must mount the share. Host-network access additionally needs an allowed QEMU bridge. |
| Windows / first boot | swtpm and tools for Windows 11; xorriso or another supported ISO writer for generated NoCloud media | The QEMU guest agent and filesystem drivers belong inside the guest. A normal installer need not consume NoCloud. |
| Graphics / devices | compatible QEMU virtio GPU module, render node, PipeWire and selected USB/video devices | Hardware and permissions must be checked separately; a package cannot create a device. |

The current manager creates UEFI guests and uses SPICE for its full-desktop flow. Inspect
[libvirt's QEMU driver](https://libvirt.org/drvqemu.html),
[virtiofs requirements](https://libvirt.org/kbase/virtiofs.html) and
[Podman's rootless requirements](https://docs.podman.io/en/stable/markdown/podman.1.html).
Fedora's [libvirt driver](https://packages.fedoraproject.org/pkgs/libvirt/libvirt-daemon-kvm/),
[qemu-img](https://packages.fedoraproject.org/pkgs/qemu/qemu-img/),
[virtiofsd](https://packages.fedoraproject.org/pkgs/virtiofsd/virtiofsd/),
[SPICE viewer](https://packages.fedoraproject.org/pkgs/spice-gtk/spice-gtk3/) and
[UEFI firmware](https://packages.fedoraproject.org/pkgs/edk2/edk2-ovmf/) are packaged separately.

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
