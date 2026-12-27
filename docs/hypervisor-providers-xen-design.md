# Xen as a second hypervisor provider: design

> Historical research snapshot merged for design provenance. This is not a current implementation or
> an approved rbVM architecture. Later Rainbow API/provider decisions supersede any conflicting
> component assumptions; deployment and isolation claims require independent current qualification.

Status: design only. No product code, no host change, no build was made for this document.
Base: `49c8358` (`ci/daemon-runbook`). Date: 2026-12-03. Tracker context: #985, #322.

Read with `docs/daemon-workload-manager-gap-analysis.md` (provider and trust-level model) and
`docs/lavender-containers-desktop-design.md` (desktop side).

Conventions: **[verified]** means observed on the user's machine or in the Fedora 45 repositories during this work.
**[sourced]** means taken from a linked page, most of which are older forum posts or vendor material, so weigh them
accordingly. **[unverified]** means from memory or inference and must be tested before anyone relies on it.

## 0. Summary and recommendation

1. Xen is a real option for Lavender, but it is a different **operating system image**, not a package. dom0 is
   a privileged OS booted by the hypervisor at power-on. KVM keeps working beside stock Bazzite; Xen
   cannot, because there is no `/dev/kvm` in a dom0.
2. Xen's security advantage appears only when dom0 stays small and drivers, network, USB, GPU and device models
   live in separate domains. A full Lavender desktop with the NVIDIA proprietary driver in dom0 would have a trusted
   base no smaller than KVM's. Without the Qubes discipline, Xen is added cost with no gain.
3. Fedora 45 already ships what a dom0 needs: Xen 4.21.3, `xl`, libvirt's Xen driver and a Bazzite kernel built with
   `CONFIG_XEN_DOM0=y` **[verified]**. Nothing here has been booted, so "ships" is not "works".
4. Most of the Qubes *experience* (service VMs, disposables, qrexec-style services, labelled windows) is reachable on
   KVM first, if the host IOMMU is turned on. The part that is not reachable is the Xen-specific isolation story:
   hypervisor without a host kernel, stub-domain device models, driver domains for storage and GPU.
5. Recommended path: keep **Lavender on stock Bazzite with KVM as the default**, build the Qubes-style features on KVM
   first (Stages 0 to 4), prove Xen in a nested lab (Stage 3) and on a spare disk (Stage 5), and only then decide on a
   separate **Lavender Secure** image. Xen-only is rejected.
6. The first slice that adds value without touching the host is Stage 0 and 1: a Xen capability probe plus a new
   backend value and trust row, tested with fakes. All host-level steps are listed in section 9 as user decisions.

## 1. What Xen gives, and what it costs

### 1.1 What Xen gives that KVM does not

| Property | Xen | KVM | Honest caveat |
|---|---|---|---|
| Hypervisor is not a general OS | Xen is a small type-1 hypervisor; dom0 is a guest of it | The hypervisor is the host Linux kernel | Xen's claim is about hypervisor size. Vendor figures (about 79k lines for Xen against 18.3M for Linux) come from a company that builds on Xen, count differently per claim, and ignore dom0, which is a full Linux kernel with hardware drivers and full control over every domain. [sourced: [Edera](https://www.edera.dev/stories/xen-vs-kvm-why-xen-offers-superior-security-in-virtualization)] |
| Where the bugs are | A 2017 study of 191 Xen advisories found 144 in the hypervisor core, not dom0 | Linux bugs reach KVM by definition | Old, and the Xen code base has grown since. [sourced: [NDSS 2017](https://dev.ndss-symposium.org/wp-content/uploads/2017/09/ndss2017_02A-4_Shi_paper.pdf)] |
| Driver domains | NIC, disk and USB controller backends can run in a domU, so a driver or backend compromise does not start in dom0 | Possible only with VFIO plus a service VM, with the host kernel still carrying the VFIO and vhost code | Fedora ships `xendriverdomain.service` **[verified]**. Qubes uses this for network and USB. [sourced: [Xen wiki on Qubes](https://wiki.xen.org/wiki/Xen_in_Qubes_OS)] |
| Device-model isolation (stub domains) | QEMU can run inside a small domain, outside dom0's trust | QEMU runs as a host process, confined by SELinux, seccomp and a uid | Fedora 45 ships xenstore stub domains (`xenstore-stubdom.gz`, `xenstorepvh-stubdom.gz`) but no device-model stub domain files **[verified]**. Qubes carries its own Linux stub domains because upstream stub domains only work with the old qemu-traditional. [sourced: [Qubes talk](https://de.slideshare.net/xen_com_mgr/xpdds18-linuxbased-device-model-stubdomains-in-qubes-os-marek-marczykowskigrecki-invisible-things-lab)] |
| No shared host kernel for dom0 workloads | Not applicable: a dom0 container still shares dom0's kernel | Same | This line from the brief does not hold for containers. Xen helps only for workloads that are *domUs*. Containers in dom0 are exactly as isolated as on KVM and sit in a more privileged place. |
| Disposable-VM density | PV and PVH guests carry no emulated hardware; memory ballooning is mature | KVM microVMs (Firecracker, Cloud Hypervisor) are competitive on start time and size | Not a clear Xen win today. Qubes disposables are known to take seconds, not milliseconds. |
| Mandatory-access policy on the hypervisor | Xen Security Modules (FLASK); Fedora ships `xenpolicy` **[verified]** | sVirt/SELinux on the host | Powerful and rarely tuned. Treat as a later hardening item. |

### 1.2 What it costs

| Cost | Detail |
|---|---|
| Image variant, not a layer | Xen loads before the kernel. Adding it means a second boot entry (hypervisor, then kernel as dom0). On an rpm-ostree host that is a boot-configuration change, and `xen-hypervisor` installs files under `/boot` (`xen-4.21.3.gz`, `flask/xenpolicy-*`) and `/usr/lib64/efi/xen-*.efi` **[verified]**. How those behave on an ostree system with a separate `/boot` is **[unverified]** and is the first thing the lab must answer. |
| No KVM in dom0 | The stock Bazzite VM story (Windows guest, Podman, distrobox) changes: containers still run in dom0, but VMs must be Xen domUs. The same VM *definitions* do not move across unchanged. |
| GPU and gaming | The NVIDIA proprietary driver in dom0 is unsupported by Qubes, and a 2024 report attributes recent breakage to the driver needing Linux's PAT configuration, which upstream Xen does not support. [sourced: [Qubes forum](https://forum.qubes-os.org/t/nvidia-proprietary-driver-installation/18987), [NVIDIA forum](https://forums.developer.nvidia.com/t/nvidia-driver-incompatibility-with-xen-due-to-dependency-on-linux-pat-configuration/311114)] A GeForce card has no FLR, which Xen uses to reset a passed-through device. [sourced: [qubes-users](https://groups.google.com/g/qubes-users/c/ymsmwiGQCF0)] Community guides report secondary-GPU passthrough working for both vendors but needing workarounds and "a lot of debugging". [sourced: [Qubes forum guide](https://forum.qubes-os.org/t/create-a-gaming-hvm/19000)] Performance anecdotes are poor and unmeasured. **No native Linux NVIDIA gaming in a Xen dom0.** |
| Power management | Xen does not support S0ix; newer Intel laptops without S3 do not resume; hibernate is unsupported. [sourced: [Qubes forum on T16](https://forum.qubes-os.org/t/thinkpad-t16-intel-gen-12-does-not-suspend-sleep-in-qubes-os-r4-1-at-all/18054), [Dell thread](https://groups.google.com/g/qubes-users/c/zUYPk0cLDiw/m/0ptizafNAgAJ)] Mostly forum posts from 2021 to 2023; some say newer Xen and kernels improved. For the user's desktop this is a smaller problem than for laptops. For a product aimed at average users it means a **certified hardware list**. |
| Hardware quirks | Qubes has years of per-model workarounds (DSDT overrides, S3 flags). Any Lavender Secure image inherits that class of support work. |
| Desktop integration | Qubes' window virtualization is still X11-specific; Wayland support is a third-party agent. [sourced: [Qubes GUI docs](https://doc.qubes-os.org/en/r4.3/developer/system/gui.html), [qubes-wayland](https://github.com/DemiMarie/qubes-wayland)] Lavender is Wayland (Carabiner), so the window path is new work, not reuse. |
| Security upkeep | Someone must track Xen advisories and rebuild. Fedora's Xen package version moves (4.21.1 at release, 4.21.3 in updates **[verified]**). |

## 2. This machine and this distribution

### 2.1 Hardware and host (read-only queries, 2026-12-03)

| Fact | Value | Source |
|---|---|---|
| OS | Bazzite 45 (Kinoite), image `bazzite-dx-nvidia`, version 45.20261125, rpm-ostree | `rpm-ostree status` **[verified]** |
| Kernel | `7.3.5-ogc3.1.fc45.x86_64` | `/proc/cmdline` **[verified]** |
| CPU | Intel Core i7-10700, 16 threads, VMX present | `/proc/cpuinfo` **[verified]** |
| VT-d | The CPU and the W480 chipset are expected to support it. **Not verified**: it only shows once the IOMMU is enabled. | **[unverified]** |
| Nested KVM | `kvm_intel nested = Y` | **[verified]** |
| IOMMU | Off: `/sys/class/iommu` empty, no `intel_iommu` on the command line, `/sys/kernel/iommu_groups` empty. The kernel has `CONFIG_INTEL_IOMMU=y` but no default-on option was found. | **[verified]** |
| GPUs | NVIDIA GA104 RTX 3060 Ti (`01:00.0`, audio `01:00.1`) and Intel CometLake UHD 630 iGPU (`00:02.0`) | `lspci` **[verified]** |
| USB | One xHCI controller, `00:14.0`, as the only USB host controller | `lspci` **[verified]** |
| Storage | Two NVMe drives (Realtek, Samsung) | `lspci` **[verified]** |
| Firmware | UEFI, Secure Boot **disabled** | `mokutil` **[verified]** |
| Virtualization stack on host | `libvirt-daemon` 12.6, `qemu-kvm` 11.1.3, `swtpm`, `virtiofsd`, `virt-manager`, Podman 6.2; libvirt services currently inactive | `rpm -q`, `systemctl` **[verified]** |
| Xen on host | `xen`, `xen-hypervisor` not installed; `/sys/hypervisor` absent | **[verified]** |

Consequences specific to this machine:

- Having an Intel iGPU **and** a discrete NVIDIA card is the Qubes-recommended shape for GPU work: dom0 on the iGPU,
  the GeForce passed to a gaming domain. Which monitors are cabled to which GPU is unknown and is a user fact.
- The single xHCI controller means a USB service domain would take **all** USB, including keyboard and mouse. Qubes
  handles this with an input proxy or a second controller. A PCIe USB card is the practical fix. IOMMU group
  membership of `00:14.0` can only be read once the IOMMU is on.
- It is a desktop, so the laptop suspend problems do not apply to this machine, but they matter for the product.

### 2.2 Fedora 45 packages (queried in the `lavender-f45` container, read-only)

All from the Fedora 45 and updates repositories **[verified]**:

| Package | Version | Notes |
|---|---|---|
| `xen`, `xen-hypervisor`, `xen-runtime`, `xen-libs` | 4.21.1-11 (release), 4.21.3-2 (updates) | `xen-hypervisor` ships `/boot/xen-4.21.x.gz`, `/boot/flask/xenpolicy-*`, `/usr/lib64/efi/xen-4.21.1.efi`. `xen-runtime` ships `xl`, `xenstored`, `xenconsoled`, `xendriverdomain.service`, `xen-qemu-dom0-disk-backend.service`, `/usr/libexec/xen/boot/xen-shim`, `hvmloader`, xenstore stub domains and a Xen-specific `qemu-system-i386`. |
| `libvirt-daemon-xen` | 12.6.0-2 / -4 | Requires `libvirt-daemon-driver-libxl`; ships `virtxend` (modular daemon) and `/etc/libvirt/libxl.conf`. |
| `grub2-xen-x64-modules`, `grub2-xen_pvh-i386-modules` | present | |
| `firecracker` | 1.13.1 (built for fc44) | |
| `kata-containers` | 3.28.0 | |
| `virtiofsd`, `swtpm` | present | |
| `cloud-hypervisor`, any Qubes package, `xapi` | **absent** from the repositories | Cloud Hypervisor would need packaging or a vendored build. |

Kernel: the installed Bazzite kernel config has `CONFIG_XEN_DOM0=y`, `XEN_PV`, `XEN_PVH`, `XEN_BACKEND`, `XEN_EFI`,
`XEN_SYS_HYPERVISOR`, and the network, block, PCI, SCSI, privcmd and grant-device pieces as modules **[verified from
`/usr/lib/modules/7.3.5-ogc3.1.fc45.x86_64/config`]**. This says the kernel is built *capable* of being a dom0. It
does not say it boots as one with the NVIDIA module, Bazzite's patches or the ostree layout. **[unverified]**

Answer to "does Fedora 45 ship Xen and a dom0-capable kernel today?": **yes for both, as packages and configuration.
Not demonstrated as working together here.** Fedora's wiki coverage of dom0 is old (Fedora 16 era); we should not rely
on it. [sourced: [Xen wiki, Fedora host installation](https://wiki.xen.org/wiki/Fedora_Host_Installation)]

## 3. Toolstack: libvirt `xen:///` versus `xl` versus XenAPI

| | libvirt libxl driver (`xen:///system`) | `xl` (libxl CLI) | XenAPI (xapi) |
|---|---|---|---|
| What it is | Driver `xen` in libvirt on top of libxenlight, single-instance and privileged. Manages Xen 4.6 and later. [sourced: [libvirt docs](https://libvirt.org/drvxen.html)] | Command-line tool over libxl; no daemon, no state | Pool-oriented toolstack with its own authenticated API, used by XenServer and XCP-ng. [sourced: [Xen Project](https://xenproject.org/projects/xapi/)] |
| Packaged in Fedora 45 | Yes (`libvirt-daemon-xen`) **[verified]** | Yes (`xen-runtime`) **[verified]** | No **[verified]** |
| Trust level | `libvirtd`/`virtxend` runs as root in dom0. Access is through the libvirt socket and polkit. Compromise means dom0 root. Same class as `qemu:///system`. | Needs root and the Xen privileged interfaces (`/dev/xen`), so the caller is dom0 root | RBAC and remote auth exist, but it is a heavy root service in dom0 |
| No unprivileged session mode | Right: unlike `qemu:///session`, there is none **[sourced, same libvirt page]**. A Xen domU is never "the user's". | n/a | n/a |
| Fit with the daemon | Same API shape as the KVM provider: domain XML, `virsh`-style calls, events, existing `VmSpec` to XML code | Good for read-only facts and for features libvirt does not expose | Wrong shape: XML-RPC/JSON pool API, unpackaged |
| Pitfall | Domains started with `xl` are invisible to libvirt. [sourced: [SUSE](https://documentation.suse.com/es-es/sles/15-SP5/html/SLES-all/cha-xmtoxl.html)] | Same, in the other direction | Cannot coexist with libvirt managing the same domains |

Recommendation:

- **Primary: libvirt `xen:///system`.** One lifecycle owner per host, one XML model shared with the KVM provider, and
  the daemon already wraps libvirt. The privileged connection must be reached through libvirt's polkit-gated socket
  and never by letting the daemon run as root. A Lavender user is in the same position as with `qemu:///system`, and
  the gap analysis already requires that a distinct trust row.
- **`xl` is read-only only.** Use `xl info`, `xl list`, `xl dmesg` (root) for capability and evidence probing. The daemon
  must **never create domains through `xl`** while libvirt is the owner.
- **XenAPI: not a backend.** Not packaged, wrong shape, and a second toolstack conflicts with libvirt. Revisit only if
  the product ever needs multi-host pools.
- **Things to verify before promising features** (all **[unverified]**): that libvirt 12.6's libxl driver can
  express the disk and NIC `backenddomain` that driver domains need; that it supports PVH and the HVM machine types as
  `xenpvh`/`xenfv`; whether it can start a device-model stub domain at all (Qubes carries its own patches);
  how it behaves with Xen's FLASK policy.

## 4. Fit with the daemon's provider and isolation-evidence model

The model today: `CompartmentBackend` has `ROOTLESS_PODMAN`, `LIBVIRT_QEMU_SESSION` and `INTEGRATED_CONTAINER`;
guarantees include `SEPARATE_KERNEL`, and a requested guarantee that is not effective refuses start. Trust levels
are "reported, never merged" (gap analysis).

Proposed additions. They change `Compartment.kt`, which the daemon lane owns, so they are proposals for that owner.

1. **New backend value `LIBVIRT_XEN_SYSTEM`.** Never aliased to a KVM value, never inferred from a connection URI
   string at runtime. Runtime IDs use the same `backend + runtime-id` pair that already disambiguates Podman and
   Docker.
2. **New row in the trust table** (next to `qemu:///system`): "libvirt `xen:///system`, root `libvirtd` in dom0,
   separate kernel, hypervisor is Xen; the user can reach dom0 devices and bridges only through polkit".
3. **Guarantees and facts the probe can actually support**, reported planned versus effective:
   - `SEPARATE_KERNEL`: effective for a domU. Same meaning as KVM.
   - New residual authorities, each requiring evidence: `HYPERVISOR_XEN_DOM0_BACKENDS` (disk and network backends
     are in dom0, the default), `DEVICE_MODEL_IN_DOM0` (QEMU runs in dom0, the Fedora default today),
     `NO_IOMMU` (PCI devices are not isolated from DMA).
   - Opposite facts that may only be reported when observed: `DEVICE_MODEL_STUBDOMAIN`, `BACKEND_IN_DRIVER_DOMAIN`
     (the domain's xenstore backend id is not 0), `IOMMU_ENFORCED` (`xl dmesg` shows VT-d enabled and the
     domain's devices are assigned to it).
4. **Evidence sources, all read-only:** `/sys/hypervisor/type`, `/sys/hypervisor/properties/capabilities`, `xl info`
   (version, capabilities, `virt_caps` such as `hvm_directio`), `xl dmesg` for IOMMU lines, `xl list`, xenstore
   backend paths for each device, `virsh -c xen:///system capabilities`.
5. **Mismatch rule:** when Xen is the running hypervisor, the KVM provider reports "unavailable: this host is a
   Xen dom0" and the Xen provider reports its capabilities. A KVM and Xen provider never both claim the same
   host. This is a fact of the machine, not a user setting.
6. **Container providers on a dom0** keep their own trust rows, and the desktop must also say "this container is in
   dom0". That is the weakest place to run anything on a Xen host, so a Lavender Secure image should discourage it.

## 5. Product shape

| Option | Description | Verdict |
|---|---|---|
| A. Stock Bazzite, KVM only | Gaming-friendly default; Lavender on the stock desktop; KVM provider plus Qubes-style features built on KVM | **Default and first.** |
| B. A plus a separate **Lavender Secure** image | A distinct image variant, with Xen as the boot hypervisor, dom0 minimal, service domains, a GUI path for domU windows | **Recommended second step, gated.** |
| C. Xen only | Everything on Xen | **Rejected.** NVIDIA gaming and suspend are not credible, and it abandons the existing KVM, Podman and distrobox work. |

Option B in more detail:

- It must be a **separate bootable deployment**, selectable at boot and never the only one. The user can return to
  stock Bazzite at any boot. How the boot entry is made on this host is a user decision (section 9).
- dom0 runs on the Intel iGPU. The GeForce goes to a gaming domain (Windows or Linux) when that is wanted. Users who want
  native NVIDIA gaming boot stock Bazzite. This must be said up front in the product.
- A Lavender desktop in dom0 is only honest if dom0 has no network, no untrusted input handling and no big driver
  set. That is Qubes' discipline and it drives the architecture: dom0 holds Carabiner, the daemon and the policy;
  everything else is a domain. Otherwise Xen adds boot complexity without shrinking the trusted base.
- Window path: Carabiner needs windows from domUs with trusted origin (daemon-supplied workload identity, never
  guest-reported titles, per the gap analysis). Candidates: a Wayland-over-shared-memory or vsock path, or Windowcast.
  This is new work and the main unknown for B.

**What must be true before building B:**

1. Xen 4.21 boots as the hypervisor with the Fedora 45 kernel as dom0 in the nested lab (Stage 3), including the
   ostree `/boot` question.
2. The user turns the IOMMU on in stock Bazzite and the group layout is acceptable (Stage 4 needs this anyway).
3. A bare-metal Xen boot succeeds on a spare disk or removable drive, and dom0 reaches the desktop on the iGPU.
4. A passthrough test of the GeForce to a guest works and resets cleanly across guest restarts. If it does not,
   B's value for this user falls sharply.
5. A story for Xen security updates and image rebuilds on GitHub Actions (no workstation builds).
6. A window path from a domU to Carabiner with trusted origin.
7. A short certified hardware list and a suspend policy (S3 only, or not offered).

## 6. Qubes capabilities: what KVM can do first, what needs Xen

Prerequisite for the VFIO items: **IOMMU enabled on the host** (user decision, section 9).

| Qubes capability | On KVM with IOMMU-isolated service VMs and microVMs | Needs Xen? | Reachability on KVM |
|---|---|---|---|
| Network service domain (`sys-net`, `sys-firewall`) | A VM that owns the NIC through VFIO; guests reach it through isolated libvirt networks or vsock/tap links; a firewall VM in between. VT-d contains the NIC's DMA like it does on Xen. | No. Xen's extra: backend can be a driver domain with no host kernel in the data path. On KVM the host kernel still brokers VFIO and the tap/vhost path. | High, with a weaker base. |
| USB service domain (`sys-usb`) | Pass the USB host controller via VFIO; forward individual devices with a mediated attach policy. | No. | High, but **on this machine** the only controller is `00:14.0`: it takes the keyboard and mouse with it. Needs a PCIe USB card or an input-proxy design. |
| Disposable VMs | A template image plus a transient qcow2 overlay, or a memory snapshot restored for speed; microVMs (Firecracker, Cloud Hypervisor, Kata) for fast, small, shell-only disposables | No | High for CLI and server-style. Disposable *desktop apps* need the window path (below). Firecracker has no PCI passthrough, so no GPU or USB in a Firecracker disposable. [sourced: [Firecracker issue](https://github.com/firecracker-microvm/firecracker/issues/849)] Cloud Hypervisor does VFIO. [sourced: [Cloud Hypervisor docs via comparison](https://northflank.com/blog/firecracker-vs-cloud-hypervisor)] Kata officially supports GPU only with QEMU. [sourced: [Kata hypervisors](https://kata-containers.github.io/kata-containers/hypervisors)] |
| Seamless windows with trust labels | Per-VM Wayland proxy over virtio-gpu cross-domain or vsock (Spectrum's design uses Cloud Hypervisor patched for this). Carabiner labels windows from daemon-supplied origin. [sourced: [Spectrum design](https://www.spectrum-os.org/design.html)] | No. Qubes' own mechanism is Xen grant tables over vchan and X11-bound. | Medium. Real engineering, no packaged answer; overlaps with Windowcast and the compositor lane. |
| qrexec-like services (policy-checked cross-VM RPC, file copy, open-in-disposable) | AF_VSOCK between each guest and the daemon; a policy table (source, target, service, allow/ask/deny) with a Lavender prompt; this is the **mediation** design's domain | No. Qubes uses vchan; vsock is the KVM analogue. | High. Reusing Qubes code would need its license and its vchan assumptions checked **[unverified]**. Protocol and policy ideas are reusable regardless. [sourced: [Qubes disposables](https://qubes-os.org/doc/how-to-use-disposables)] |
| Device-model isolation | QEMU confined by sVirt, seccomp, per-VM uid; or a small Rust VMM with a jailer | **Yes, for the strong form** (QEMU in a stub domain outside dom0) | Partial. |
| Driver domains for storage | NBD or vhost-user-blk served by a storage VM | Xen has a native driver-domain model | Partial. |
| Minimal trusted base | Immutable image, confined daemon, no general apps on the host | **Yes**: a hypervisor that is not the host kernel | No. KVM's base is the host kernel on any design. |
| GUI domain | Not available the same way | Qubes' GUI domain model [sourced: [Qubes news](https://qubes-os.org/news/2020/03/18/gui-domain)] | Low |

Takeaway: the *workflows* a non-expert sees (separate sys-net, disposables, copy and open between domains with
prompts, labelled windows) are mostly reachable on KVM. The *claim* that a compromised host kernel does not own
everything is Xen's and cannot be matched on KVM.

Qubes itself was designed with a hypervisor abstraction layer and has discussed KVM backends since 2013 to 2014, but
the project says Xen is not going away. [sourced: [Qubes R3 notes](https://theinvisiblethings.blogspot.com/2013/06/qubes-os-r3-alpha-preview-odyssey-hal.html), [qubes-devel](https://groups.google.com/g/qubes-devel/c/jEe4pQ2zSKo)] Lavender should never describe itself as "Qubes on KVM"; the
accurate words are "Qubes-style compartments on KVM, with an optional Xen image".

## 7. Staged plan

Each stage is marked **mechanical** (an implementer can do it from this doc) or **design-judgment** (needs a decision
first). No stage touches the host. CI runs only on GitHub Actions, at most one check per 15 minutes.

| Stage | Content | Kind | Value and notes |
|---|---|---|---|
| 0. Capability probe | Extend `host-capabilities` with a Xen section: `/sys/hypervisor`, whether the running kernel config has `XEN_DOM0`, `xl` and `libvirt-daemon-xen` presence, IOMMU state and groups, `intel_iommu` on the command line. All read-only. | mechanical | Answers "what would this host need". Also reports IOMMU state, which helps the KVM provider. **First slice.** |
| 1. Backend value, trust row, evidence names | Add `LIBVIRT_XEN_SYSTEM`, the new residual authorities (section 4), docs table row; fake-based tests | design-judgment (names and semantics) | Needs the daemon owner, because it edits `Compartment.kt`. |
| 2. Xen provider stub with fakes | A `XenProvider` that parses `xl info`, `xl list` and `virsh -c xen:///system` output through a runner interface; fake runner; PVH and HVM domain XML generator beside `VmSpec`; evidence builder | mechanical (after 1) | Real value for tests; nothing runs Xen. |
| 3. Lab: Xen as L1 under nested KVM | In `lavender-f45`, define a Fedora 45 VM with `qemu:///session` and `/dev/kvm`, `-cpu host` (VMX exposed; L0 nested is `Y`). Inside it install `xen-hypervisor`, `xen-runtime`, `libvirt-daemon-xen`, boot Xen with the Fedora kernel as dom0, run `xl list`, create a PVH and an HVM guest. | mechanical to run, design-judgment to read | Settles the ostree `/boot` question, kernel as dom0 and libvirt Xen XML. **Limits:** no real IOMMU, so passthrough, driver-domain DMA containment and GPU questions stay open; nested Xen on KVM has historically needed care with `hap`/`nestedhvm`, so any failure here is not evidence about bare metal. [sourced: [Xen nested wiki](https://wiki.Xen.org/wiki/Xen_nested)] |
| 4. KVM service-VM slice | IOMMU-dependent: `sys-net`-style VM with VFIO NIC, then USB controller, disposable overlays, vsock service policy. Joint with the mediation design. | design-judgment | Delivers most of the Qubes experience before Xen. Needs the IOMMU decision. |
| 5. Bare-metal Xen trial | Spare disk or removable drive; dom0 on iGPU; measure suspend, GPU reset, USB. | design-judgment, host decision | Decides whether B is worth building. |
| 6. Window path for domUs | Trusted-origin windows from a domU to Carabiner | design-judgment | Shared with Windowcast and the compositor lanes. |
| 7. Lavender Secure image | Separate image in Actions with minimal dom0, update and rollback story | design-judgment | Only if 3, 5, 6 succeed. |

**Minimal first slice (Stage 0 plus 1 and 2):** a Xen probe, one backend value and trust row, and a fake-driven
provider test. It changes only daemon code, produces honest "Xen: not running, kernel dom0-capable, packages
available, IOMMU off" output, and requires nothing from the host.

## 8. Open uncertainties

- Whether this kernel boots as dom0 with the ostree layout, with or without the NVIDIA module loaded.
- Whether Xen's EFI binary or its multiboot2 image is the right boot path for Bazzite's bootloader; Secure Boot is off today, so signing is not a current blocker, but it would be for a product.
- Whether libvirt's libxl driver supports the driver-domain and stub-domain features the isolation claims need.
- GeForce passthrough on Xen with an RTX 3060 Ti: community reports only, mostly old; no evidence for this card.
- Nested Xen under KVM behaviour on this CPU.
- Vendor and forum sources in this document are partial. The Xen advisory history was not checked for this document.
- Whether Qubes qrexec code can be reused under the project's licence rules.

## 9. User decisions (none was made or carried out here)

1. **Turn the host IOMMU on in stock Bazzite?** This means a kernel argument (`intel_iommu=on`, usually with
   `iommu=pt`) and a reboot. It is needed for any VFIO service VM and for Xen passthrough. Until then, Stages 4 and 5 are blocked. Not run.
2. **Is a Lavender Secure image wanted at all, and is KVM-first the right order?** (Recommended: yes and yes.)
3. **Where may a bare-metal Xen trial live?** Options: a spare NVMe or USB drive, or a separate deployment. This involves a boot entry and possibly a firmware boot-order change. Not run.
4. **Layering or installing Xen packages on the Bazzite host** (`rpm-ostree`). Recommended: do not, until the nested lab (Stage 3) has run. The lab uses the container only.
5. **Which monitors are connected to the iGPU and which to the RTX 3060 Ti?** Decides whether dom0 can run on the iGPU.
6. **A PCIe USB controller card for a USB service VM**, because `00:14.0` is the only controller.
7. **Gaming policy for the Secure image:** accept that native NVIDIA gaming means booting stock Bazzite, or require a passthrough gaming domain.
8. **Product wording and hardware scope:** certified hardware list, suspend policy (S3 only), and whether the Secure image is for desktops first.
9. **Permission to change the daemon's backend enum and the trust table** (daemon owner).

## 10. Coordination

- Daemon owner: `Compartment.kt` changes (Stage 1) are theirs to accept.
- `mediation-design`: the Qubes-style services, clipboard and file mediation, and the vsock policy (Stage 4) overlap
  its scope. This document only states the Xen versus KVM split and leaves mediation design to that document.
- Windowcast and compositor lanes: Stage 6.

## Sources

- Qubes and Xen: [Xen in Qubes OS](https://wiki.xen.org/wiki/Xen_in_Qubes_OS), [Linux stub domains](https://wiki.Xen.org/wiki/Linux_stub_domains), [Qubes GUI virtualization](https://doc.qubes-os.org/en/r4.3/developer/system/gui.html), [Qubes disposables](https://qubes-os.org/doc/how-to-use-disposables), [Qubes GUI domain](https://qubes-os.org/news/2020/03/18/gui-domain), [Qubes Air](https://qubes-os.org/news/2018/01/22/qubes-air)
- libvirt and toolstacks: [libvirt Xen driver](https://libvirt.org/drvxen.html), [SUSE on xl and libvirt](https://documentation.suse.com/es-es/sles/15-SP5/html/SLES-all/cha-xmtoxl.html), [XAPI](https://xenproject.org/projects/xapi/)
- Xen releases: [Xen 4.21 announcement](https://www.linuxfoundation.org/press/xen-project-delivers-xen-4.21-a-modernized-hypervisor-with-broader-architecture-support-and-improved-performance), [Xen nested](https://wiki.Xen.org/wiki/Xen_nested)
- Security comparison: [NDSS 2017](https://dev.ndss-symposium.org/wp-content/uploads/2017/09/ndss2017_02A-4_Shi_paper.pdf), [Edera (vendor)](https://www.edera.dev/stories/xen-vs-kvm-why-xen-offers-superior-security-in-virtualization), [NIST IR 8221](https://csrc.nist.gov/pubs/ir/8221/final)
- GPU and power: [Qubes gaming HVM](https://forum.qubes-os.org/t/create-a-gaming-hvm/19000), [NVIDIA driver on dom0](https://forum.qubes-os.org/t/nvidia-proprietary-driver-installation/18987), [NVIDIA PAT thread](https://forums.developer.nvidia.com/t/nvidia-driver-incompatibility-with-xen-due-to-dependency-on-linux-pat-configuration/311114), [S3 and S0ix](https://forum.qubes-os.org/t/thinkpad-t16-intel-gen-12-does-not-suspend-sleep-in-qubes-os-r4-1-at-all/18054)
- KVM side: [Spectrum design](https://www.spectrum-os.org/design.html), [Firecracker issue 849](https://github.com/firecracker-microvm/firecracker/issues/849), [Cloud Hypervisor versus Firecracker](https://northflank.com/blog/firecracker-vs-cloud-hypervisor), [Kata hypervisors](https://kata-containers.github.io/kata-containers/hypervisors)
