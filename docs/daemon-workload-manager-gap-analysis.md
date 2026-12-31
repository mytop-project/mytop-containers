# Container daemon: gap analysis against a full workload manager

Base: `integration/compartment-lifecycle` @ `d9f16fb`. Paths are relative to the repository root.
Status: **exists** (works and is wired), **partial** (some of it, or only for enrolled workloads), **missing**.
Nothing here was run on a libvirt or Podman host; "exists" means the code is present, not that a live run passed
(see mytop-project/tracker#985 for the live acceptance procedure, which is still pending).

## What the daemon is today

An enroll-only manager. It never creates a workload: it binds a durable compartment ID to an existing rootless
Podman container (full container ID) or libvirt `qemu:///session` domain (UUID), then starts, stops, pauses,
resumes and inspects it, previews VM serial and display, and reports isolation evidence.
Provider calls shell out to `podman` and an embedded `python3 -I -c` libvirt script
(`LibvirtQemuSession.kt` `LIFECYCLE`). The socket protocol is single-line text commands (`Main.kt` `servePeer`),
authenticated by `SO_PEERCRED`.

## Target list

| # | Target | Status | Where / notes |
|---|---|---|---|
| 1 | Persisted compartment inventory, enroll, unenroll, requirements | exists | `CompartmentCatalog.kt`, `Main.kt` `enroll`/`set-requirements`/`unenroll`, `reload-inventory` |
| 2 | Discovery of enrollable workloads | exists | `WorkloadDiscovery.kt` (Podman `ps`, libvirt script); capped at 128 |
| 3 | Lifecycle start/stop/inspect/pause/resume | exists | `ProcessLifecycleBackend.kt`, `RootlessPodman.kt`, `LibvirtQemuSession.kt` |
| 4 | Execution identity (restart detection) | exists | `LibvirtExecutionObserver.kt`, Podman pid + start time in `RootlessPodman.decodeObservation` |
| 5 | Isolation evidence, planned vs effective | partial | `Compartment.kt` guarantees; only `SEPARATE_KERNEL` (VM) and `MEDIATED_FILES` (refusal only, never granted) are produced. `MEDIATED_CLIPBOARD`, `MEDIATED_SERVICES`, `TRUSTED_WINDOW_ORIGIN` are never reported effective |
| 6 | VM serial and display preview | exists | `LibvirtSerialConsole.kt`, `LibvirtDisplayPreview.kt` (bounded snapshot, view only) |
| 7 | **(a) KVM readiness and capability probing** | **exists, this slice** | `HostCapabilityProbe.kt`, `engine-contract/.../HostCapabilities.kt`, command `host-capabilities`. Not folded into `info` or the per-compartment report because the existing clients decode those strictly; see "Open design questions" |
| 8 | **(b) VM creation from a declarative spec** | missing | No domain XML is ever generated; `LibvirtQemuSession` only resolves existing UUIDs. No disk image creation, UEFI, TPM, cloud-init/ignition, virtiofs share or PipeWire audio wiring |
| 9 | **(c) Distrobox-style integrated containers** | missing | `RootlessPodman` has no create/run. `CompartmentBackend` has two values; there is no integrated-container kind, no host-integration policy, no `export-apps`, no NVIDIA CDI. `EngineRequest.Run` in the contract is an Android engine shape and is not honoured by the Linux agent (`LinuxInfo.kt` `dispatch` answers only `Info`) |
| 10 | **(d) Concurrent workloads** | partial | The service is multi-peer with a per-compartment backend map (`RunningInventory.kt`) and preview slots (`Main.kt` `previewSlots`). There are no agent unit tests at all (only `arch/`), no fake-provider seam, and no test of two containers plus two VMs or of one provider failing while others work. `tools/check-running-compartments.py` is the live harness for #985 |
| 11 | Snapshots, backups | missing | |
| 12 | Resource limits (cgroups, CPU/RAM pinning) | missing | `LinuxKernelFacts.cgroup2ControllerPaths` only reads controllers for `info` |
| 13 | Network modes (bridge, isolated, Fibrewall rules) | missing | Contract has `NetworkCreate` shapes, nothing implemented on Linux; no Fibrewall consumer |
| 14 | Image management (pull, verify, prune, signatures) | missing | `EngineRequest.Pull/Images/RemoveImages` unimplemented in the agent |
| 15 | systemd/Quadlet generation | missing | The agent's own user unit exists (`container-agent/src/dist/share/systemd/user/`); no per-workload units |
| 16 | Event stream | missing | Request/reply only; the desktop polls `compartment-statuses` (`CompartmentStatuses.kt`) |
| 17 | Metrics | missing | |
| 18 | Host capability reporting for the desktop to gate UI | partial | Item 7; `EngineFeatures` covers namespaces and cgroups only |

## Other gaps for a Bazzite-like workstation

- **Windows guests**: needs (b) with TPM 2.0 (swtpm), secure-boot OVMF, virtio-win driver ISO, and an unattended-install path. Item 7 already reports the three prerequisites.
- **Android via Waydroid**: an integrated container with a host-integration profile plus binder/ashmem kernel facts. Needs the (c) compartment kind first.
- **GPU**: NVIDIA CDI for containers (`/etc/cdi/nvidia.yaml` from `nvidia-ctk cdi generate`), VFIO passthrough (IOMMU groups, `vfio-pci` binding, which on a four-monitor single-GPU workstation conflicts with the desktop), Venus/virgl for virtio-gpu guests. Not probed yet; the next probe slice should add IOMMU and CDI evidence.
- **Low-latency view for Windowcast**: libvirt SPICE/VNC is present only as a snapshot preview. A shared-memory framebuffer (Looking Glass style, `ivshmem`) needs a spec device and a Windowcast consumer granted by Carabiner.
- **GUI app forwarding with provenance**: the daemon would have to hand Carabiner an authenticated workload-to-window binding. The contract has `TRUSTED_WINDOW_ORIGIN` but nothing produces it (tracker #985 item 3). Owned by the compositor session; this lane only supplies workload identity.
- **Honest isolation for integrated containers**: a distrobox shares home, display socket, PipeWire, devices. It must report `SHARED_HOST_KERNEL` and `HOST_FILESYSTEM_PASSTHROUGH` residual authority, plus new residuals for shared display, audio and device nodes, and must never advertise a requested guarantee it cannot enforce.

## Scope additions from the owner (2026-12-02)

Framing: **full libvirt and QEMU support, cross-architecture emulation, acceleration, and many concurrent workloads**.
Windows guests are an equal first-class use case inside that, not the frame. Use the distro's QEMU and libvirt; keep the
QEMU binary, machine and firmware choice behind data (a `QemuToolchain` seam: binary path, supported arches) so a custom
optimized QEMU can replace it. Rule everywhere: evidence, never claims; a provider that cannot enforce a guarantee does
not get it reported.

### Trust levels (must be reported, never merged)

| Connection | Who runs it | Trust | Today |
|---|---|---|---|
| rootless Podman | the desktop user | shares host kernel; user namespace | exists (enroll only) |
| libvirt `qemu:///session` | the desktop user | separate kernel; QEMU runs as the user; no bridge, no VFIO without extra grants | exists (hard-coded in `LibvirtQemuSession.kt`) |
| libvirt `qemu:///system` | root `libvirtd`, user in `libvirt` group | separate kernel; privileged daemon; the user can reach host devices and bridges | missing; probe reports reachability only |
| rootful Podman | root | host kernel, root namespace: **weaker than rootless**; any enrolled container is root-equivalent | missing; needs a distinct backend value and residual authority `ROOT_ON_HOST` |
| Docker daemon (`docker.sock`) | root (or rootless dockerd) | socket access is root-equivalent when the daemon is rootful | missing; must be a distinct backend, never aliased to Podman |

### Podman

| Item | Status | Notes |
|---|---|---|
| Rootless lifecycle of an enrolled container | exists | `RootlessPodman.kt`, shells out to the `podman` CLI by full container ID |
| Rootful Podman | missing | needs a separate backend and trust label (above) |
| Create / run / rm, exec, logs | missing | `EngineRequest.Run/Exec/Logs/Remove` exist as contract shapes from the Android engine but the Linux agent answers only `Info` (`LinuxInfo.kt` `dispatch`) |
| libpod REST API | partial | `engine-contract/.../EngineHttp.kt` is an HTTP/1.1 parser for an API socket (Android engine); the Linux agent does not serve it and calls the CLI instead. Podman's own socket (`podman.socket`) is the better provider boundary for events, stats and `libpod/containers/json` |
| Pods | missing | `EngineRequest.Pod*` shapes only |
| Volumes | missing | |
| Networks (netavark/aardvark, macvlan/ipvlan) | missing | shapes `NetworkCreate/List/Remove` only; macvlan/ipvlan need rootful, so they inherit the rootful trust label |
| Secrets | missing | |
| Healthchecks | missing | status shows only `State.Status` (`RootlessPodman.kt` inspect format) |
| build / pull / push / commit / save / load | missing | |
| `podman machine`-style remote | missing | `podman --remote` over an SSH or socket URL; would be an enrolled remote provider, reported as a different trust level |
| Quadlet | missing | generate `.container`, `.pod`, `.volume`, `.network`, `.kube` units under `~/.config/containers/systemd`; highest persistence value |
| auto-update | missing | `io.containers.autoupdate` label plus `podman-auto-update.timer`; needs image-verification first |
| kube play / generate kube | missing | useful as an import path for Compose-like pods |
| checkpoint / restore | missing | CRIU; rootless is limited; lowest priority of the set |
| systemd integration | partial | the agent's own user unit only |

### Docker

| Item | Status | Notes |
|---|---|---|
| Engine API and CLI semantics | missing | the agent has none; the contract's `EngineHttp.kt` is the parser half |
| `docker.sock` compatibility layer | missing | Podman already serves a Docker-compatible API at `$XDG_RUNTIME_DIR/podman/podman.sock`. The cheap form is a **supervised `podman system service` socket plus a `docker context`** entry, reported as "Podman-backed, rootless" so Docker tooling works without claiming Docker's trust level. A custom proxy is only needed to filter or label calls |
| Docker contexts | missing | generate and select a context pointing at that socket |
| Compose (`docker compose`, `podman compose`) | missing | map one Compose project to one **compartment group**: each service is a compartment, the project is a label, `depends_on` becomes start order, networks become a pod-or-network, volumes stay provider-owned. The daemon enrolls what Compose created (by label `com.docker.compose.project`); it does not reimplement Compose |
| BuildKit / buildx | missing | defer to `podman build` / `buildah`; expose as a job, not a compartment |
| Swarm | missing | defer |
| Rootful Docker daemon as a provider | missing | allowed only as its own backend with `ROOT_ON_HOST` residual authority |

Docker-vs-Podman behaviours that matter for enrollment: Podman container IDs are 64-hex like Docker's but the daemon
enrolls by ID, so a Docker ID could collide in form with a Podman one (the backend value must disambiguate);
Podman is daemonless, so "running" means a live conmon and process, while Docker's state comes from the daemon; Docker
`--restart` policies belong to the daemon, Podman's to systemd/Quadlet; `network=host` and `--privileged` mean
different things rootless and rootful, so enrollment must record them as residual authority; Docker user-namespace
remapping is off by default.

### Full libvirt

| Item | Status | Notes |
|---|---|---|
| Capability enumeration (`virConnectGetCapabilities`, domcapabilities per arch and machine) | partial | `HostCapabilityProbe.kt` reads files and descriptors, not libvirt. Next probe slice: a python `-I` script like the existing ones that returns `getCapabilities()` and `getDomainCapabilities(arch=, machine=, virttype=)` as typed evidence: for each guest arch/machine, whether it runs under **KVM or only TCG on this host**, which firmware (OVMF, AAVMF, riscv, none) and which devices exist |
| Domain XML for any arch/machine | partial | `LibvirtDomainXml.kt` is x86_64 q35 only. Generalize with an `Arch` + `Machine` model: x86_64 `pc`/`q35`, aarch64 `virt` (AAVMF), riscv64 `virt`, ppc64le `pseries`, s390x `s390-ccw-virtio` (no PCI display, virtio-ccw devices) |
| Domains | exists (existing VMs only) | lifecycle by UUID |
| Storage pools and volumes | missing | needed for disk creation by pool; `qemu-img` commands in `diskCreationCommands` are the interim |
| Networks (nat, bridge, isolated, macvtap) | missing | `session` has only usermode networking unless a bridge helper is set up; `system` can do all four |
| Network filters, nwfilter | missing | `system` only |
| nodedev and hostdev passthrough | partial | One chosen USB node as `<hostdev type='usb'>` on both connections (see `device-selection.md`); no nodedev enumeration, no hot-plug, no PCI or VFIO |
| Secrets | missing | disk encryption and auth |
| Snapshots, checkpoints, backups | missing | libvirt snapshot and backup APIs; qcow2 only |
| Live migration | missing | defer; no second host |
| Domain events | missing | libvirt event loop would feed the event stream; today state is polled |
| QEMU guest agent | partial | the generated XML adds the channel; no agent client |
| Session vs system | partial | session only |
| Swappable QEMU | missing | emulator path and machine lists must come from capabilities, not constants |

### Cross-architecture

| Item | Status | Notes |
|---|---|---|
| Foreign-arch VMs via `qemu-system-<arch>` TCG | missing | `VmSpec.acceleration` has `TCG` but arch is fixed to x86_64. Report emulated vs native per guest arch |
| qemu-user / binfmt for containers | missing | detect `/proc/sys/fs/binfmt_misc/qemu-*` registrations (flag `F`, fix-binary) and `qemu-user-static`; Podman `--arch`/`--platform` and multi-arch images then run emulated. Report as `EMULATED`, never as native, and as a different residual (the emulator parses guest code in the host's user namespace) |

### Acceleration tiers (evidence on this host, available vs enabled)

| Tier | Status | Notes |
|---|---|---|
| KVM, CPU model and `host-passthrough` | partial | `/dev/kvm` probed; XML uses `host-passthrough` |
| Hyper-V enlightenments | partial | relaxed, vapic, spinlocks, hypervclock only; add `vpindex`, `synic`, `stimer`, `frequencies`, `tlbflush`, `ipi` |
| virtio blk/scsi, net, balloon, serial, vsock, fs | partial | blk, net, balloon, rng, serial, channel present; scsi, vsock, vhost-net, vhost-user missing |
| virtiofs and 9p | partial | virtiofs in XML and probed; 9p absent |
| Hugepages, memfd | partial | memfd for virtiofs only |
| iothreads, io_uring | missing | `<iothreads>` and `<driver io='io_uring' iothread=...>` |
| GPU tier 1: virtio-gpu virgl | partial | in the spec (`VIRTIO_3D`); not probed for host Mesa/EGL render node |
| GPU tier 2: Venus (Vulkan), native contexts | missing | needs `blob`/`hostmem` and a QEMU built with it; probe via domcapabilities |
| GPU tier 3: VFIO PCI passthrough, single GPU | missing | needs IOMMU groups, `vfio-pci` binding, `system` connection; **on a single NVIDIA host GPU it takes the desktop display down**, so report it as exclusive and never auto-enable |
| IVSHMEM / Looking-Glass-style display | missing | `ivshmem-plain` device plus a Windowcast consumer authorized by Carabiner |
| Host hardware encode for streaming | missing | NVENC/VAAPI evidence belongs to Windowcast; the daemon only reports `/dev/dri` and NVIDIA node access |
| Podman: NVIDIA CDI, `/dev/dri`, Vulkan/GL | missing | probe `/etc/cdi/*.yaml`, `/var/run/cdi`, `nvidia-ctk`, render nodes |

### WinBoat compatibility (supported avenue, not a subsystem to build now)

WinBoat, as I recall it (from memory, not re-read this session; verify before designing against it): runs Windows in a
Docker or Podman managed KVM container (a dockur-style image), publishes RDP, shows individual apps through FreeRDP
RemoteApp, and uses a small guest server for app discovery, launch and file and clipboard integration.

| Needed by such a compartment | Status | Notes |
|---|---|---|
| Guest provisioning and supervision | partial | VM spec and lifecycle give both a libvirt VM and, later, a container-wrapped KVM guest |
| Agent channel to the guest | partial | `org.qemu.guest_agent.0` channel generated; add a virtio-vsock channel for an app agent |
| Trusted launch provenance for windows | missing | the daemon records which compartment and execution launched an app; Carabiner labels windows from that, **never from guest-reported titles or icons** |
| Handing windows to Windowcast | missing | the daemon only exposes workload identity and the endpoint; Windowcast stays authoritative for RemoteApp and per-window streaming |
| Isolation evidence | rule | a Windows guest reports `SEPARATE_KERNEL` only; clipboard, files and windows are not mediated until Carabiner mediates them |

## Open design questions for the owner's chat (not edited here)

1. Adding fields to `EngineInfoReply.Info` or `CompartmentCapabilitiesReply.Report` breaks clients that use strict `Json`. Slice (a) therefore adds a separate `host-capabilities` reply. If the desktop prefers one report, say so and the probe can be nested with a defaulted field once clients ignore unknown keys.
2. New `CompartmentBackend` values change the enum that `CompartmentRuntime` validates (`Compartment.kt`), a file the owner's branch edits. The next slices keep new kinds in new files where possible and will need that enum change coordinated.
3. VM creation needs a place to put created compartments in the inventory. Proposal: creation returns the UUID and the caller enrolls with the existing command, so inventory writes stay on one path.
4. The agent has no unit tests today and CI runs `./gradlew test` only on `main`, `ci/**` and pull requests. Review branches are therefore not compiled by Actions until a pull request or `ci/` branch exists.

## Slice order

1. (a) host capabilities (done), (b) VM spec to domain XML (done, x86_64 only).
2. (a2) libvirt-backed capability evidence: `getCapabilities` and domcapabilities per arch and machine, KVM vs TCG, firmware, devices, IOMMU, CDI, binfmt (reported as emulated).
3. (b2) generalize domain XML to aarch64, riscv64, ppc64le and s390x behind a `QemuToolchain` seam, and define a created domain in `qemu:///session`.
4. (d) fake-provider seam and concurrency tests for two containers plus two VMs and partial provider failure. This is #985's acceptance case, so it comes before the Docker work.
5. `docker.sock` compatibility (supervised Podman socket plus Docker context) and the Compose-project-to-compartment-group mapping.
6. (c) integrated containers with NVIDIA CDI, then rootful Podman and `qemu:///system` as separately labelled trust levels.
7. (e) Quadlet, snapshots and backups, cgroup and pinning limits, networks, image verify, events and metrics.
8. Later: GPU tiers beyond virgl, VFIO, IVSHMEM, checkpoint/restore, swarm, migration.
