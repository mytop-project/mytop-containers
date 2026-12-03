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

## Open design questions for the owner's chat (not edited here)

1. Adding fields to `EngineInfoReply.Info` or `CompartmentCapabilitiesReply.Report` breaks clients that use strict `Json`. Slice (a) therefore adds a separate `host-capabilities` reply. If the desktop prefers one report, say so and the probe can be nested with a defaulted field once clients ignore unknown keys.
2. New `CompartmentBackend` values change the enum that `CompartmentRuntime` validates (`Compartment.kt`), a file the owner's branch edits. The next slices keep new kinds in new files where possible and will need that enum change coordinated.
3. VM creation needs a place to put created compartments in the inventory. Proposal: creation returns the UUID and the caller enrolls with the existing command, so inventory writes stay on one path.
4. The agent has no unit tests today and CI runs `./gradlew test` only on `main`, `ci/**` and pull requests. Review branches are therefore not compiled by Actions until a pull request or `ci/` branch exists.

## Slice order

(a) host capabilities, (b) VM spec to domain XML, (c) integrated container kind, (d) concurrency fakes, (e) lifecycle extras.
