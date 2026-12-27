# Qubes-class mediation for the Lavender desktop: design

> Historical research snapshot merged for design provenance. This is not a current implementation or
> an approved rbVM architecture. Later Rainbow API/provider decisions supersede any conflicting
> component assumptions; deployment and isolation claims require independent current qualification.

Status: **design only**. Nothing in this document is implemented unless a row says **exists**, and each such row names the
file it was read from. Nothing here was compiled or run. Where a mechanism needs a kernel, PipeWire, libvirt or Podman
behaviour I could not confirm from source on this workstation, it is marked **to verify**.

Tracker context: mytop-project/tracker #985 (compartments), #919, #987. Companion documents:

- `docs/daemon-workload-manager-gap-analysis.md` (this repo): what the daemon does today and the trust-level table.
- `docs/carabiner-protocol-notes.md` and `docs/kwin-dependency-audit.md` on `review/kwin-dependency-audit`
  (workspace repo): the trust-tier rule for Carabiner globals.
- Windowcast `docs/SECURITY.md`, `docs/BACKENDS.md`, `docs/WHOLE-DESKTOP.md`: the streaming side.
- The Xen provider design is written by another session as `docs/hypervisor-providers-xen-design.md`; this document
  names the Xen tier but does not depend on that file.

Naming: product-facing names below are **Lavender** and **Lilac** names only. The mediation component is called
"the mediator" in this document; its user-visible name is a decision for the owner (see "Decisions that need the owner").

## 0. The model in one page

Three kinds of component, each doing one job:

| Plane | Component | Job | Why it is the right place |
| --- | --- | --- | --- |
| Identity and policy | `container-agent` (the daemon) | Knows which compartment exists, its provider tier, its execution identity, its isolation evidence; stores policy; keeps the audit log; decides allow, ask or deny | It already owns durable compartment IDs and execution identity (`LibvirtExecutionObserver.kt`, Podman pid plus start time in `RootlessPodman.kt`) |
| Display and input | Carabiner (compositor) | Knows which Wayland client belongs to which compartment; draws labels; owns the seat, clipboard and drag state; sees real user gestures | It is the only component that sees physical input and every surface, and it already gates Wayland globals per client (`filter_global`, `main.c:5096`) |
| Prompts | The shell (Lavender panel and Lilac prompt surfaces) | Shows ask-prompts, indicators and settings; never decides | A prompt is a window; it must be drawn by a client the guests cannot reach |

**Rule that everything else follows from: enforcement and evidence travel together.** A guarantee is reported effective
only when (a) the daemon has inspected the provider configuration and found nothing that bypasses it, **and** (b) the
enforcing component has attested a live binding for the same execution identity. Otherwise the UI shows the
requirement as unmet. This is the existing planned-versus-effective rule (`CompartmentCapabilitiesReply.Report`,
`plannedGuarantees`, `unmetGuarantees` in `Compartment.kt`) extended; it is not a new idea.

### 0.1 What exists today (read from source)

| Fact | Where |
| --- | --- |
| Five guarantee names exist: `SEPARATE_KERNEL`, `MEDIATED_CLIPBOARD`, `MEDIATED_FILES`, `MEDIATED_SERVICES`, `TRUSTED_WINDOW_ORIGIN`. Only `SEPARATE_KERNEL` (VM) is produced as effective; `MEDIATED_FILES` is only ever reported unmet | `Compartment.kt`, `LibvirtQemuSession.kt:149,196-202`, `Main.kt:1144` |
| Residual-authority names exist for integrated containers (shared home, runtime dir, display socket, audio socket, device nodes, GPU, engine socket, host namespaces, privileged, relaxed confinement, unverified) | `Compartment.kt` |
| An integrated container is created with the host Wayland socket, X11 socket and PipeWire socket mounted directly, `--userns=keep-id`, optional `--network host` | `IntegratedCreate.kt:36-63` |
| Carabiner gates globals per client. Compartment views (viewer clients started by the compositor on a socketpair) get only `wl_compositor`, `wl_subcompositor`, `wl_shm`, `wl_output`, `wl_seat`, `xdg_wm_base`, xdg-decoration, xdg-output, viewporter, fractional-scale. Everything not listed for another private client **falls through to `return true`**, so any new global is public to every ordinary client unless listed | `main.c:5083-5159` |
| A compartment view is started on request with id, uuid and execution; the sender is checked by `SCM_CREDENTIALS` uid only | `main.c:5201-5330` |
| The seat clipboard is session-wide and any local client may create a layer overlay with exclusive keyboard focus. README says to use such a configuration only for mutually trusted clients and that cross-compartment display "requires authenticated filtering of privileged globals" | compositor `README.md` |
| Xwayland is optional and lazy (`--xwayland on`), one server for all X11 clients | compositor `README.md:52` |
| Capture is private to the portal backend and the Windowcast grant; a capture outline indicator exists | `main.c:5469`, `window_capture.c` |
| Daemon peer authentication is `SO_PEERCRED` uid; every same-uid process is a valid client | gap analysis, `Main.kt` `servePeer` |
| Snapshots, image-trust verdicts, integrated-container creation and `vm-define` exist in the daemon source on this branch | `Snapshots.kt`, `ImageTrust.kt`, `IntegratedCreate.kt`, `LibvirtDomainManager.kt` |

Everything in sections 1 to 7 that is not in that table is **proposed**.

### 0.2 Common threat model

Adversaries, strongest first:

1. **Malicious or compromised guest userland** in a compartment (a web page exploiting a browser, a trojaned package,
   a hostile Windows application). Controls everything its compartment contains, including the protocol bytes it sends
   to every channel the host exposes to it.
2. **Guest with a kernel exploit.** Container guest: owns the host kernel. VM guest: owns the guest kernel only.
3. **Host-side parser compromise.** Windowcast viewer, qemu process, any helper that decodes guest-controlled bytes.
4. **Another compartment** reaching it through shared state (clipboard, X11, files, network, audio, GPU).
5. **A compromised host application** running as the user (a stock desktop app, a downloaded binary). Out of scope as
   an adversary to defend against: see 0.3.

Assets: contents of other compartments, host files, the user's attention and consent (prompts), the credentials the
user types, the audit trail, the policy.

### 0.3 Trusted computing base, stated plainly

The host userland of the Lavender session (Carabiner, the daemon, the shell, the stock desktop apps, anything the user
runs as host) is **inside the TCB**. Everything runs as one uid. A compromised host app can talk to the daemon socket,
edit the user's policy file and read the compositor's public socket. Qubes keeps dom0 free of applications; Lavender
cannot, because the point is a usable desktop. So:

- Mediation protects compartments from each other and the host from compartments.
- It does **not** protect the host from compromised host apps. Anything that matters here is a compartment, not a host
  app. The UI encourages that (section 3, "open in a compartment").
- Section 4.6 lists the hardening that narrows this gap (policy edits through a path guests and ordinary host apps
  cannot reach) without pretending to close it.

### 0.4 Provider tiers used throughout

| Tier | Meaning | Trust today |
| --- | --- | --- |
| **P1** rootless Podman container, daemon-created or enrolled | Shared kernel; user namespace; not integrated | exists (lifecycle, enroll) |
| **P1i** integrated container (distrobox-style) | P1 plus shared home, display, audio, devices | exists (create) |
| **P2** rootful Podman, Docker daemon | Shared kernel, root namespace; root-equivalent | missing; distinct backend and `ROOT_ON_HOST` residual authority required |
| **V1** libvirt `qemu:///session` VM | Separate kernel; QEMU runs as the user | exists |
| **V2** libvirt `qemu:///system` VM | Separate kernel; privileged `libvirtd`; bridges, nwfilter, PCI hostdev possible | missing (probe reports reachability only) |
| **X** Xen domU | Separate kernel under a type-1 hypervisor | later; separate design |

Facts about the owner's workstation that shape defaults: KVM and nested virtualization present, **IOMMU off**, so PCI
passthrough (V2 hostdev, VFIO GPU) is unavailable and must be reported as such; USB assignment does not need an IOMMU.

---

## 1. Workload-aware windows and unforgeable labels

### 1.1 Threat model

| | |
| --- | --- |
| Goal of the guest | Make the user act on the wrong belief: "this is my bank window", "this is a host dialog", "this came from Work". Also steal focus, hide a label, cover the panel, or reach a host-only Wayland global. |
| Assets | Correct attribution of every pixel to a compartment; the user's trust decisions made from the label. |
| In scope | Window attribution, label drawing, focus and fullscreen handling, which Wayland and X11 surfaces a guest can touch. |
| Out of scope | What a guest draws inside its own rectangle (it can always draw a fake login form there); the label is what the user is trained to read, not the content. Shared-kernel escape. |
| Assumption | Carabiner itself is not compromised, and the socket a guest connects through is the only one it can reach. |

### 1.2 How Carabiner learns which compartment owns a window

Principle: **attribution is a property of the connection, never of anything the client says.** No app id, title, pid,
cgroup name, or label string supplied by a guest is used to decide ownership. This is the rule Carabiner already uses
for its trusted clients ("provenance is the file descriptor, not a claim by the client", protocol notes, "Accepted
decision: who may see and change outputs").

Mechanism **M-socket** (proposed): for every compartment execution, the daemon asks Carabiner to open one dedicated
Wayland listening socket (or a socketpair for a viewer). Carabiner records `wl_client -> {compartment id, uuid,
execution id}` the moment the client is accepted on that socket. The daemon makes only that socket visible to the
workload. Execution id is part of the binding, so a restarted workload cannot inherit a stale label (the existing
`start_compartment_view` already carries id, uuid and a 64-hex execution and rejects duplicates, `main.c:5201-5240`).

The per-case wiring:

| Workload | How its windows arrive | Who the `wl_client` is | Label source |
| --- | --- | --- | --- |
| **Native Wayland app in a P1 container** | Daemon bind-mounts the compartment socket into the container as `WAYLAND_DISPLAY` and does **not** mount the host's `$XDG_RUNTIME_DIR` socket | The app itself | M-socket binding |
| **Xwayland in a container** | A per-compartment Xwayland runs **inside** the container and is a Wayland client of the compartment socket. All X11 clients of that compartment become one Wayland client | The container's own Xwayland | M-socket binding. X11 itself offers no isolation between X clients **inside** a compartment (keylogging, screen reads); that is accepted: they are the same trust domain |
| **Host Xwayland** (`--xwayland on`) | One server for host apps | Host Xwayland | Never given to a compartment. `xwayland_shell_v1` is already restricted to the Xwayland client (`main.c:5128-5133`); compartment sockets must not receive an X11 socket either, see abstract-socket note below |
| **VM or Windows guest via Windowcast** | Windowcast viewer started by Carabiner/daemon on a socketpair (as the existing compartment viewer is). Each guest window is an `xdg_toplevel` of that one viewer client | The viewer | Viewer's socketpair binding. The guest chooses pixels, title and size only |
| **VM console/preview** | Existing compartment viewer | Viewer | exists (`attach_compartment_view`) |
| **Integrated container (P1i)** | Today: host Wayland socket mounted straight in (`IntegratedCreate.kt:54`) | Indistinguishable from any host app | **None.** Cannot be attributed. See 1.6 |

Alternative **M-secctx**: use `wp_security_context_v1` so a sandbox gets a socket whose clients are tagged. Carabiner does
not implement it (protocol notes: "Not present: wp_security_context_v1"). M-socket reaches the same property with code
Carabiner already has (socketpair and listening-fd handling). Recommended: M-socket; decision D1.

**Abstract socket caveat.** Abstract AF_UNIX sockets (such as `@/tmp/.X11-unix/X0`) live in the network namespace. A
container running with `--network host` can reach the host's Xwayland through the abstract name even if no file was
mounted. `IntegratedNetwork.HOST` exists in `IntegratedCreate.kt:39`. Therefore a workload with `HOST_NAMESPACES`
residual authority or host networking can **never** be reported `TRUSTED_WINDOW_ORIGIN`, and Carabiner should bind its
own X socket as file-only when the compartment feature is enabled (to verify: whether wlroots' Xwayland launch can
disable the abstract socket; Xwayland has a `-nolisten local`-style option, version-dependent).

### 1.3 Client classes and which globals each may bind

Today the classes are implicit in `filter_global`. Make them an explicit table; the last line `return true` becomes
`return host_public_global(global)` and **new globals are denied unless listed**:

| Class | Created by | Example | Globals (proposed) |
| --- | --- | --- | --- |
| **T0 shell** | compositor socketpair | panel, prompt surface | layer-shell, foreign-toplevel, workspace, shell-lock, new mediation globals (1.5) |
| **T0 helper** | compositor socketpair | locker, portal backend, capture clients, settings client | exact lists, exists |
| **T1 host app** | public socket | any host app | today everything public; unchanged by this design except new mediation globals are not public |
| **T2 compartment app** | per-compartment socket (new) | container app, Xwayland, Windowcast viewer | the existing `compartment_view_global` list, plus data-device (clipboard scoped, section 2), `wp_cursor_shape`, text-input/input-method if needed for typing, `zwp_linux_dmabuf` **only** if the compartment's GPU setting allows it (section 5). **Never**: layer-shell, foreign-toplevel, screencopy/image-capture, virtual-keyboard, virtual-pointer, data-control, pointer-constraints (until granted per window), session-lock, output management |
| T2 view | compositor socketpair | existing compartment view | same as T2, exists |

Note: today the existing list has **no data-device manager**, so a compartment view cannot copy or paste at all. That is a
safe default, and it is why clipboard mediation (section 2) is an addition, not a loosening.

Headless test for the filter: a wlroots headless Carabiner plus a stub client on each class that enumerates the registry
and compares against a golden list. This is a mechanical test once the table is frozen.

### 1.4 Unforgeable labels

What the user sees on every compartment window:

1. **Frame**: a 3 px compositor-drawn border in the compartment's colour, **outside** the client surface in the scene
   graph. Client-side decorations are overridden: xdg-decoration is forced to server-side for T2 clients, and if a
   client insists on CSD the compositor still draws its frame around the client's whole geometry. The client cannot
   paint over it because it is not part of the client's buffer.
2. **Title tag**: compositor-drawn strip text `[Work] ` prefix in the title bar, followed by the guest title in a
   separate slot. The guest title is sanitized (section 1.7), truncated, and rendered in a fixed font and size with
   bidi isolation, so it cannot imitate the tag. The tag text is the compartment's display name set by the user in the
   daemon, never by the guest.
3. **Shape glyph** beside the colour (colour-blind safe). The glyph encodes the provider tier, not a free choice:
   one shape for "separate kernel" (V1, V2, X), another for "shares host kernel" (P1, P2), another for "shares your
   files and devices" (P1i). Colour is the user's; glyph is the evidence. A user can therefore see "green, but this
   green is a container".
4. **Shell indicators** (proposed, later): the task manager and window switcher show a chip with colour and glyph.
   First version needs no shell change: Carabiner prefixes the title it hands to `zwlr_foreign_toplevel_manager_v1`
   (`main.c:266`), so unmodified shell code displays `[Work]` already. A later shell-only global
   (`mytop_window_origin_v1`, T0 only, same rule as the other proposed globals in the protocol notes) carries
   structured data so the shell can draw chips.
5. **Host windows are unframed**; the shell and prompts use a distinct frame no compartment can obtain because only
   T0 surfaces get it.
6. **Secure-attention shortcuts**: a small set of compositor shortcuts (show overview, release pointer lock, open the
   transfer tray, answer a prompt) are consumed by Carabiner and never delivered to any T2 client.

Palette: eight colours plus one reserved colour for the host/shell. The user picks from the eight when creating a
compartment (default assigned by creation order). **Red-family default for disposables and for any compartment created
from an untrusted template**. Colour choices live in the daemon's inventory, not on the guest.

### 1.5 Fullscreen, overlays, focus, pointer

| Attack | Defence (proposed) | Enforced by |
| --- | --- | --- |
| Guest goes fullscreen and draws a fake desktop or login | Carabiner keeps a small always-on-top label badge (colour, glyph, name) in a scene layer above fullscreen surfaces, and the secure-attention shortcut always works | Carabiner |
| Fake panel/prompt inside the window | Cannot be prevented; mitigated by the badge and by one house rule: **Lavender never asks for a password or key inside a labelled compartment frame.** Auth surfaces are T0 only | Product rule plus Carabiner |
| Create a layer-shell overlay with exclusive keyboard focus (README admits any local client can today) | T2 clients do not see layer-shell | Carabiner `filter_global` |
| Steal focus on map | A T2 window only takes focus if a real input event in the same compartment happened in the last N ms (decision D8: N); xdg-activation tokens from a T2 client are honoured only for its own compartment | Carabiner |
| Flood windows | Cap per compartment (default 64 toplevels, 16 popups) | Carabiner |
| Hide/replace cursor to mimic host cursor | Cursor image is rendered with the compartment glyph tint when over a T2 surface; pointer locks end on the secure-attention shortcut | Carabiner |
| Urgent/flash spam | Rate-limited, no raise | Carabiner |

### 1.6 What a malicious guest can and cannot spoof

| Can spoof | Cannot spoof |
| --- | --- |
| Pixels inside its window, including a fake "dialog" | The border, title tag, glyph, badge |
| Its own title string (sanitized, shown in a separate slot) | Which compartment a window belongs to |
| Its own app id and icon (shown only inside the compartment slot, never as a host icon; default to generic icon) | A host prompt or any T0 surface |
| Cursor image shape within limits | Input events of other compartments; host shortcuts |
| In a **P1i** integrated container: nothing is labelled, so it **looks exactly like a host app** | (P1i is the case where the guest wins. The daemon must not report `TRUSTED_WINDOW_ORIGIN`, and the shell must show the "unlabelled: has your files" state) |
| In a **P1/P2 container with a kernel exploit**: anything, because it owns Carabiner's host | Nothing. This is the cost of shared-kernel containers |

### 1.7 Sanitizing guest strings

One function, used for every guest-supplied string that is shown anywhere (titles, app names, file names in prompts,
device names from a guest agent): strip C0/C1 controls and bidirectional overrides, collapse whitespace, cap at 80
scalar values for titles and 120 for file names, wrap in bidi isolates when rendered, and show a visible ellipsis when
truncated. Confusable-script handling (homoglyph warnings) is a decision (D10). Mechanical, with a table of test
vectors; the vectors are the work.

### 1.8 Decisions (section 1)

| # | Decision | Recommendation |
| --- | --- | --- |
| 1.a | M-socket or `wp_security_context_v1` | M-socket (reuses existing code paths) |
| 1.b | Integrated containers: refuse to run on the compartment desktop unless they get a compartment socket, or show as host-trust | Show as **unlabelled host-trust** with a permanent warning chip; offer "re-create with a compartment socket" (new creation mode that mounts the compartment socket instead of the host one). Never pretend |
| 1.c | Titles: prefix only, or also chip | Prefix first, chip later |
| 1.d | Palette size and reserved colours | 8 plus reserved host colour; red family for disposable |
| 1.e | Per-compartment Xwayland inside the container vs one host Xwayland | Inside the container |
| 1.f | Permitted guest app icon | Only inside the title slot |

### 1.9 What each provider can and cannot enforce (windows)

| Tier | Attribution (M-socket) | Why it can hold | What it cannot enforce |
| --- | --- | --- | --- |
| P1 | Yes, provided the container config has no host display mount, no host network namespace, no host runtime dir. The daemon checks these the same way it derives residual authority for integrated containers (`IntegratedContainer.kt`) | Guest has no path to any other socket | A guest kernel exploit; effective only while the container sandbox holds. Label shows the shared-kernel glyph |
| P1i | No, unless re-created with a compartment socket | Host socket is mounted | Everything |
| P2 / Docker | Same as P1 mechanically; marked root-equivalent | A root container with a mounted socket is trivially a host compromise | Same, stronger: **`ROOT_ON_HOST`** shown |
| V1 | Yes: viewer on a socketpair | The guest talks to QEMU, and QEMU/viewer talks to Carabiner on a socketpair only | Compromise of the viewer or QEMU (host parsers, 0.2 item 3). Viewer must be sandboxed, section 1.10 |
| V2 | Yes, same | Same | Same; plus host devices assigned to the guest |
| X | Via a GUI domain or viewer (later design) | | |

### 1.10 The viewer is a host-side parser

Windowcast RDP/bitmap decoding of guest-controlled data runs in a host process as the user. That is the weakest edge in
the VM design, and it is where Qubes' small shared-memory GUI protocol is stronger. Mitigations, in order of cost:
(1) run the viewer under a sandbox profile (no home access, no network except the stream endpoint, seccomp/landlock;
**to verify** what the workstation kernel allows); (2) prefer the raw shared-memory framebuffer path (ivshmem, gap
analysis "IVSHMEM / Looking-Glass-style display") for guests the user cares about, because it removes the codec parser;
(3) one viewer process per compartment, never shared. Decision D6. Until (1) exists, a V1/V2 compartment's
`TRUSTED_WINDOW_ORIGIN` evidence must carry a `viewer unsandboxed` residual so the shell can show it.

---

## 2. Mediated clipboard and drag-and-drop

### 2.1 Threat model

| | |
| --- | --- |
| Goal of the guest | Read what the user copied elsewhere (passwords, tokens); push data into other compartments (a malicious URL, a script, an oversized blob); learn which compartments exist; exhaust memory. |
| Assets | Clipboard contents of every compartment and the host; the integrity of what the user pastes. |
| Adversaries | 1, 3 and 4 of section 0.2. A guest that **times** its own copy to coincide with the user's paste is in scope. |
| Out of scope | A user who deliberately pastes a secret into a hostile compartment (that is what the prompt and label are for); side channels through clipboard timing. |

### 2.2 Model

- **One clipboard per compartment plus one for the host.** Carabiner owns `wl_data_device` for T2 clients and scopes the
  selection to the focused client's compartment. A copy inside a compartment is visible only to that compartment's
  clients. The existing session-wide seat clipboard stays host-only and is **not** offered to T2 clients. Primary
  selection (middle click) is likewise per compartment and never crosses. `wlr-data-control` is not given to T2 clients;
  host clipboard managers (to verify whether the shell's clipboard widget uses data-control) see the host clipboard
  only and must not see the transfer buffer.
- **Cross-compartment transfer is a two-step explicit user gesture**, as in Qubes' copy-to-global-buffer then paste-into:
  1. `Super+Shift+C` (decision D2; the Ctrl+Shift+C chord that Qubes uses is the terminal copy chord) with the source
     window focused: Carabiner reads the source compartment's current selection and moves it to the **transfer buffer**
     held in compositor memory, tagged with source compartment, time and type. The shortcut is consumed by Carabiner
     and never delivered to the client, and only a real seat event (not any client request) triggers it.
  2. `Super+Shift+V` with a destination window focused: Carabiner asks the mediator for a decision on
     `(source, destination, mytop.Clipboard)`. On `allow`, Carabiner makes the buffer the destination compartment's
     selection **for one paste**, then clears the buffer. On `ask`, the shell shows the prompt (4.3). On `deny`, a short
     visible "blocked by policy" toast is drawn by the compositor.
- The gesture **is** the consent for the default policy: with the default "Everyday" profile the transfer between two
  non-disposable compartments is `allow` after both gestures, with no prompt. Prompts are for the cases in 4.4.
- Host to compartment and compartment to host use the same chords. The host side is just another "compartment" in
  rules (`@host`).

### 2.3 Limits and filtering (decision D3 for the numbers)

| Limit | Default | Notes |
| --- | --- | --- |
| Allowed types | `text/plain;charset=utf-8` always. `image/png` and `text/uri-list`-as-files are opt-in rules. Everything else (html, rtf, application/*) is dropped, never "best-effort converted" | Fewer parsers on the destination side |
| Text size | 1 MiB | Over limit: refuse and show size |
| Image size | 16 MiB, `image/png` only, magic-byte check, no decode on the broker | Destination apps parse it; accepted risk, off in Strict profile |
| Text cleanup | Strip NUL and C0 controls except `\n` `\t`; normalise line endings; optional "paste as plain single line" toggle | Defence against terminal-injection pastes; terminals still need bracketed paste |
| Files | Never through the clipboard. `text/uri-list` of file paths is **converted to a file-transfer request** (section 3), never passed as paths | A path from one compartment is meaningless and dangerous in another |
| Rate | At most one transfer per 2 s per source without a fresh gesture; buffer expires in 60 s | |
| Concurrency | One buffer, last writer wins; the previous content is cleared, not queued | |

### 2.4 Drag-and-drop

Phase 1 (recommended first): **cross-compartment DnD is blocked.** A drag that enters a window of another compartment
shows a "not allowed, use Transfer" cursor and delivers no offers. Offers are not shown to the destination during
hover, because the destination (not the source) could probe the offer types and contents before the drop.

Phase 2 (later, optional; decision D9): a drop onto another compartment becomes a transfer request, offered through the
same broker. The drop is the gesture; the compositor shows a confirmation chip anchored to the drop point with source
colour, destination colour, type and size; content moves only after a click on the chip. The drag icon the source
supplies is drawn tinted and clipped by Carabiner, never full-size.

### 2.5 Audit log (see 4.7 for the format)

Per transfer: time, source compartment id and execution, destination, service, mime type, byte count, gesture or
rule id, decision, and an HMAC of the content keyed with a per-install secret (**not** a plain hash: a plain hash of a
short secret such as a password is reversible by guessing). Content itself is never logged. Denied and expired
transfers are logged too.

### 2.6 Windowcast and guest clipboard channels

A VM or Windows guest has its own clipboard integration through the stream protocol (RDP clipboard channel, SPICE
agent). That channel terminates in the **viewer**, a T2 client. It therefore lands in the compartment's own clipboard
scope and is inside the trust domain: a guest app can see what the user transferred in, and the user can transfer out
only through the gesture. Enforcement is in Carabiner (the viewer cannot bypass the data-device scoping), not in the
viewer. What this does **not** cover is a viewer that writes files or runs commands directly: it is a host process
(1.10). The viewer must also have RDP drive redirection and clipboard file transfer **off**, because those are separate
channels that would bypass the broker. That is a Windowcast requirement for its lane.

### 2.7 What each provider can and cannot enforce (clipboard)

| Tier | Enforced by | Cannot enforce |
| --- | --- | --- |
| P1, P2 | Carabiner scoping, provided the container only has the compartment socket (1.2). Clipboard evidence = attestation from Carabiner for this execution | Anything via a host path the container has (a shared clipboard tool through `/run/user` mount, an X11 socket) |
| P1i | Nothing: shares the host session socket | `MEDIATED_CLIPBOARD` must not be reported |
| V1, V2 | Carabiner scoping at the viewer, **plus** viewer config with no host-side clipboard sync of its own | The guest-internal clipboard (inside the trust domain by definition). A QEMU/SPICE agent configured for direct host clipboard (not through the viewer) must be absent from domain XML; the daemon checks XML |
| X | Later | |

---

## 3. Mediated file copy and "open in another compartment"

### 3.1 Threat model

| | |
| --- | --- |
| Goal of the guest | Plant a file on the host or in another compartment that executes (autostart, `.bashrc`, a script with an exec bit, a `.desktop`), escape through path tricks (symlink, `..`, hard link, device node, FIFO), exhaust disk, or read files it should not (by asking the broker for a path). |
| Goal of a destination | Same, in reverse: a hostile destination returns a symlink where the broker expects a directory. |
| Assets | Host filesystem, other compartments' data, disk. |
| Out of scope | A malicious file that exploits the app that opens it. That is why "open in a disposable" exists; it limits the damage, it does not parse the file safely. |

### 3.2 Principles

1. **No standing shared filesystem.** A directory shared between host and compartment, or between compartments, is the
   exact thing `MEDIATED_FILES` refuses today (`LibvirtQemuSession.kt:196-202`). Transfers are copies of a single
   named object, initiated by the user.
2. **The daemon never resolves a guest-supplied path on the host.** Bytes arrive as a stream (or tar of one regular file
   or one directory tree), are written under a daemon-generated name into a daemon-owned staging directory, and the
   original name is only metadata, sanitized (1.7, plus: no leading dot, no `/`, no NUL, 120 chars).
3. **Only regular files and directories.** Refuse symlinks, hard-link tricks, devices, sockets, FIFOs. Directory
   transfers: depth at most 16 and 10,000 entries; no archive is auto-extracted anywhere. The path-guard slice in
   `mytop-archives` (`review/archive-path-guard`) is the donor for the traversal rules; this design relies on its
   behaviour only after it is reviewed.
4. **Write with `openat2(RESOLVE_BENEATH | RESOLVE_NO_SYMLINKS)` on a directory file descriptor the daemon holds.** Never
   `open("dest/" + name)`.
5. **The destination cannot race the broker.** A directory a compartment can write is never written by the daemon. The
   inbox is a read-only mount in the destination (for containers: a bind mount with `ro`; for VMs: a read-only disk or an agent
   push). The user or app copies out of it.

### 3.3 Mechanisms per provider

| Direction | P1 / P2 (containers) | V1 / V2 (VMs) | Windows guest without an agent |
| --- | --- | --- | --- |
| **Export from compartment** | Daemon reads one path through a helper in the container (`podman exec` of a fixed, daemon-supplied static binary writing a tar to a pipe) or `podman cp` (to verify its symlink behaviour on the installed Podman); output is treated as hostile bytes | **Preferred:** virtio-vsock agent channel (the gap analysis already proposes it) running a small guest agent. **Fallback:** user saves into a per-VM "outbox" virtual disk the daemon later reads read-only | The viewer's RDP file channel is off (2.6). Export is therefore unavailable unless an agent is installed. Say so in the UI |
| **Import into compartment** | Daemon writes into staging, mounts the staging dir `ro` at `/home/<user>/Incoming/<source>/` (a new mount needs the container to be running with the inbox dir already mounted; **create it empty at start**, fill it later) | vsock push, or a hot-plugged read-only ISO/raw disk built by the daemon (works for any OS, needs no agent) | ISO hot-plug. The Windows guest sees a CD drive |
| **Host side** | Same broker; host file chooser integration: a context-menu action "Open in compartment…" in the file manager (an overlay on the stock file manager's service menu, a Lilac-named action) | | |

Per-provider limit: rootless Podman cannot add a bind mount or a device to a **running** container. Therefore the
inbox mount exists from creation and the daemon records its presence as part of the compartment definition. Existing
containers enrolled by ID that lack the inbox mount get "file import requires re-creating this container" instead of a
silent failure.

### 3.4 "Open this in a disposable" flow

1. The user right-clicks a file in any compartment's file manager (or the host's) and chooses **Open in disposable**.
   Exports require the daemon to see the file leave: the source side of the broker applies `mytop.FileTransfer` to
   `(source, @disposable-new)`. In the default profile this is `allow` after the user's explicit menu action (the
   action is the gesture) for sources that are not `@host`-trusted-sensitive tagged compartments, and `ask` if the
   source carries tag `sensitive`.
2. The daemon creates a disposable (section 6.3) from the compartment's configured *disposable template*, with network
   **none** (decision D4 default: no network), no devices, no audio input, and a fresh colour from the red family.
3. File goes into the disposable's inbox (read-only). The disposable template carries its own opener table
   (MIME to program). **The host never decides which program opens the file from guest-controlled strings**; the MIME type
   is determined by the daemon from the content (magic bytes, a short allow-listed table) and passed to the opener table
   inside the disposable.
4. The window appears with the disposable label (1.4). Closing the last window of the opener destroys the disposable.
5. "Save changes back" is an explicit second action, creates a **new** file in the source inbox (never overwrites) and
   is `ask` by default.
6. The audit log records source, file name (sanitized), size, template, disposable id, and destruction.

### 3.5 Compartment to host

The dangerous direction, because the host is trusted. Defaults: destination is only `~/Downloads/From <Name>/`; files are
written mode 0644 (no exec bits, no setuid), with an origin attribute (`user.xdg.origin.url` set to a `compartment:`
URI; to verify the file manager shows it), no overwrite, name collision gets a numeric suffix. Never into
`$HOME` root or any dot-directory. The shell offers "reveal in file manager" only. `ask` by default even after the
gesture when the destination is the host and the source is a disposable or red-family compartment.

### 3.6 Limits

2 GiB per transfer (`ask` above 256 MiB, because it fills disk), per-compartment inbox quota 4 GiB, progress and cancel
visible in the transfer tray, partial files removed on failure or restart. Decision D3.

### 3.7 What each provider can and cannot enforce (files)

| Tier | Can enforce | Cannot |
| --- | --- | --- |
| P1 | Staging, `ro` inbox, name and type rules at the broker. Provided no other host path is mounted | A guest that already mounts the home (P1i) bypasses this entirely; report `MEDIATED_FILES` unmet with `SHARED_HOME_DIRECTORY` |
| P1i | Nothing | Everything |
| P2 | As P1, but a root container with a mount can write wherever the mount lets it; the inbox must still be `ro` | Root-equivalence |
| V1/V2 | Broker rules, read-only disk, vsock agent | The guest's own agent behaviour (it is untrusted); hence bytes are hostile |
| Windows without agent | ISO import only | Export |

---

## 4. Policy engine and prompt model

### 4.1 Threat model

| | |
| --- | --- |
| Goal of the guest | Get a request approved by confusing the user (prompt spoofing, fatigue, misleading text), edit the policy, make a request that looks like it comes from a more trusted source, or deny service by flooding prompts. |
| Assets | The integrity of decisions; the user's attention. |
| Adversaries | 1 and 4 in 0.2. A compromised host app (5) is out of scope but 4.6 lists what is cheap to do. |

### 4.2 Services and requests

A **service** is a named, typed capability with a fixed argument schema, as in qrexec (names invented here; **proposed**):

| Service | Argument | Typical initiator |
| --- | --- | --- |
| `mytop.Clipboard` | mime, size | user gesture |
| `mytop.FileTransfer` | name, size, type | user gesture or workload |
| `mytop.OpenInDisposable` | name, mime | user gesture |
| `mytop.Device.Usb` | vendor:product, class | user (device tray) |
| `mytop.Audio.Out`, `mytop.Audio.In` | none | workload |
| `mytop.Camera` | none | workload |
| `mytop.ScreenCapture` | target (own window, a host window, a monitor, another compartment's window) | workload |
| `mytop.Gpu.Accel` | tier | creation-time |
| `mytop.Net.Attach` | network compartment | creation-time |
| `mytop.Update.Check`, `mytop.Template.Update` | template id | schedule |

A request carries: **source** (compartment id, or `@host`), **target** (compartment id, `@host`, or `@disposable-new`),
**service**, **argument**, **initiator** (`user` when it came from a Carabiner/shell action backed by a real input event,
`workload` when it came from inside), and the execution ids of both ends. The daemon records the evidence snapshot
for source and target at decision time.

### 4.3 Rule language and evaluation

Ordered rules, first match wins, last rule is the default. One rule per line, `key=value`, selectors in the style of
qrexec but with our names:

```
# decision  source           target           service               extra
allow   src=@host        dst=@any         svc=mytop.Clipboard   initiator=user
allow   src=@any         dst=@any         svc=mytop.Clipboard   initiator=user  unless=tag:disposable
ask     src=@any         dst=@host        svc=mytop.FileTransfer
deny    src=@any         dst=@any         svc=*
```

- Selectors: a compartment id, `@host`, `@any`, `@disposable-new`, `tag:<tag>`, `template:<id>`, `tier:<P1|P1i|P2|V1|V2|X>`.
- `ask` accepts options: `default=deny|allow`, `timeout=60`, `remember=session|forever|never`.
- `allow` may carry `limit=size:1MiB`, `types=text/plain`.
- A rule never **widens what the provider can enforce** (4.5).
- Evaluation is a pure function `(rules, request, evidence) -> decision + reason + matched rule id`. It is deliberately
  simple (no scripting, no includes except a numbered directory merge) so a lower-capability agent can implement it from
  this description and test it from a table of 40 request/rule pairs.

### 4.4 Defaults an average person can live with

Three shipped profiles; the user picks one at first run and sees plain-language text, not rules:

| Profile | Clipboard | Files | Devices | Mic/camera | Screen capture | Network | Disposables |
| --- | --- | --- | --- | --- | --- | --- | --- |
| **Everyday** (default) | Gesture allows, no prompt | User-initiated allows; workload-initiated asks; to host asks | Every plug asks once with remember-for-this-device | Asks on first use per compartment per session; indicator always | Asks every time; own window default | Compartment's own profile | Always allowed, no network |
| **Strict** | Gesture allows text only, asks for images | All ask | Every use asks | Asks every time | Denied except own window | none unless set | none network, no devices |
| **Relaxed** (opt-in, with a warning) | Allow among non-red compartments | Allow among non-red | Ask | Remember per compartment | Ask | as set | as Everyday |

Prompts never exceed one decision: "Allow Work to receive `report.pdf` (1.2 MB) from Personal?", with the two compartments'
colour chips and the file name sanitized. Buttons: **Allow once**, **Always allow Personal to send to Work** (creates a
rule), **Deny**, **Never**. Default focus is Deny. Prompt rules:

- Drawn by the shell on a T0 surface; Carabiner marks it with the reserved host frame, and a compartment cannot
  take focus from it (focus rule 1.5) or move it.
- Source and target chips come from the daemon's inventory, not from the request text.
- Free-form text from the guest appears only as the sanitized name field.
- At most 3 outstanding prompts per source; after 3 denials within 10 minutes the source is throttled (no new prompts
  for 5 minutes, logged). This blunts prompt fatigue.
- Timeout resolves as the rule's `default` (deny unless stated).
- "Always allow" is visible and revocable in settings and is logged as a policy change.

### 4.5 The policy cannot grant what the provider cannot enforce

`decision = rule(request) AND enforceable(service, source_tier, target_tier, evidence)`. If a rule says `allow` for
`mytop.Clipboard` between two compartments that the daemon cannot show as mediated, the engine returns
`unavailable: <reason from evidence>` and the UI says so. This keeps the isolation-evidence rule and avoids the common
failure where a permissive rule silently routes through an unmediated path.

### 4.6 Storage and who can edit

| Aspect | Design |
| --- | --- |
| Location | `~/.config/mytop/policy.d/*.rules`, merged in numeric order; shipped defaults in `/usr/share/mytop/policy/` (immutable, package-owned). User and shell write only the user directory |
| Writer | The daemon only, through an atomic temp-file rename with a version header. Hand edits are allowed and re-validated on reload; a file that fails to parse is ignored **entirely** (fail closed to the next valid layer or built-in deny) and a persistent notice is shown |
| Readers | Daemon, `policy check` CLI |
| Guests | The policy directory is never mounted or exposed to any compartment |
| Edit authority | **Honest statement:** any same-uid host process can write the file and talk to the daemon socket (`SO_PEERCRED` uid check only). Hardening, in increasing cost: (a) policy-edit requests on the daemon socket require a capability fd that only the shell and the settings helper get, passed by Carabiner's launcher mechanism (the same provenance-by-socketpair idea as the protocol notes' settings client); (b) a compositor-drawn confirmation for rule changes, which no client can click because it is Carabiner's own surface; (c) an optional polkit-style authentication for raising permissions to `allow` on `@host` sinks. Decision D5 |
| Roles | One role today: the desktop user. No per-compartment admin. A future "guardian" profile for a parent or administrator is not designed here |
| Tooling | `policy check` (dry run of one request), `policy explain` (why was this decision made), `policy lint`. All headless |

### 4.7 Audit log

Daemon-written, append-only JSON Lines, one record per decision and per policy edit, each carrying the hash of the
previous record (a simple chain) and rotated at 16 MiB with the last hash carried into the next file. Fields: time,
request id, source and target ids with execution ids, service, argument metadata (never content), initiator, rule id or
prompt id, decision, reason, evidence snapshot ids. Readable to the user through the settings UI. A guest cannot read or
write it (not mounted). A compromised host process **can** truncate it; the chain makes silent edits detectable,
not impossible. Decision D7 on retention.

### 4.8 What each provider can and cannot enforce (policy)

Policy is evaluated in the daemon, so it works for every tier. The enforcement edge differs: Carabiner enforces
clipboard, drag, window attribution for any tier that has a compartment socket; the daemon enforces files, devices,
network config; guest agents enforce nothing (they are untrusted).

---

## 5. Device assignment, audio and screencast

### 5.1 Threat model

| | |
| --- | --- |
| Goal of the guest | Get a device it should not have (a camera, a mic, a drive with other data), or abuse an assigned device (a USB device that is also a keyboard, a storage device with a hostile partition table the host parses on attach). |
| Assets | Camera and microphone privacy, host storage and input, GPU attack surface. |
| Out of scope | BadUSB against the **host** when the user plugs a hostile device in. That is the same problem as with no mediation; optional integration with a host USB allow-list is noted, not designed. Hardware side channels. |

### 5.2 Rules that apply to every device

1. **Nothing is assigned automatically.** A plug event produces a tray item "New USB device: <vendor product>
   (<class>)", never a prompt that blocks other work and never auto-attaches.
2. Device names and descriptors are **device-controlled strings**: sanitized (1.7), and the class and vendor:product ids
   are shown next to them. A device claiming HID class (keyboard, mouse) carries a warning, because an attacker device
   can pretend to be one.
3. The host does not mount storage that is assigned: auto-mount rules (udisks) must be suppressed for devices the user
   just chose to assign. **To verify** on Bazzite: the udev rule or udisks ignore flag that makes this reliable.
4. An assigned device is shown in the compartment's chip tooltip and in a tray list with a one-click detach.
5. All assign/detach events are audited.

### 5.3 Device classes

| Device | Mechanism (proposed) | Tier support |
| --- | --- | --- |
| **USB** | V1/V2: libvirt `<hostdev type='usb'>` hot-plug, or usbredir through a QEMU `-chardev` for session mode if hostdev needs `/dev/bus/usb` permissions that the user does not have (to verify; a udev rule for the user's group is the usual route). P1: **not hot-assignable** (rootless Podman cannot add a device to a running container); offered as "restart with this device" at creation; P1i has `--device` at creation (`IntegratedCreate.kt:63`) | V1 yes, V2 yes, P1 creation-time only, P1i creation-time, X later |
| **Microphone, speakers** | Per-compartment PipeWire access: a separate socket per compartment whose node permissions are managed by the session manager, the same sandbox access model Flatpak uses (**to verify** the exact PipeWire/WirePlumber version on the host and how to set per-client defaults). VMs: libvirt `<audio type='pipewire'>` with an input element present only when permitted; hot enable/disable by linking and unlinking the QEMU node to the microphone node in the graph | P1 yes (own socket), P1i no (host PipeWire socket mounted, `IntegratedCreate.kt:59`), V1/V2 yes via QEMU node |
| **Camera** | Through PipeWire and the camera portal, behind the same per-compartment socket. VMs: USB webcam via USB assignment only, so the camera is simply a USB assignment prompt | as above |
| **Screen capture / screencast** | Compartment apps use the standard portal API. Each compartment gets a **portal proxy** (a filtered D-Bus proxy exposing only the portal names, one per compartment, so the host portal backend learns the compartment from which bus it came) and the host portal backend (T0) draws the prompt. Choices default to **its own windows only**. Sharing a host monitor or a host window is a different `mytop.ScreenCapture` argument and is `ask` with a strong warning ("this reveals windows of other compartments"); sharing another compartment's window is `deny` by default. Carabiner's capture outline indicator (`mytop_portal_capture_indicator_v1`, exists) stays on | V1/V2 and P1 with a compartment socket and proxy; P1i uses the host's portals directly: no mediation |
| **GPU** | A creation-time setting with a plain-language risk label: *none* (software rendering), *shared GPU* (virgl/Venus for VMs, `/dev/dri` render node for containers: widens host driver attack surface), *dedicated GPU* (VFIO, V2 only, **unavailable on this host: IOMMU is off**, and on a single-GPU host it would take the desktop down, so never offered as enabled automatically). `zwp_linux_dmabuf` is bound by a T2 client only when the setting is not *none* | V1 virgl, V2 virgl/VFIO, P1 render node only when set, P1i `--device /dev/dri` exists |
| **Block devices** | USB mass storage as above; PCI/NVMe not supported without V2 and an IOMMU | |

### 5.4 Indicators

A tray indicator shows "microphone in use by <colour chip + name>", "camera", "screen being shared", "USB device
assigned", drawn by the shell from the daemon's event stream (to be built; the daemon has no event stream for these
today, only `compartment-events` for lifecycle). Carabiner's capture outline is already independent of the shell, which is
the right property: a guest cannot turn it off.

### 5.5 What each provider can and cannot enforce (devices)

| Tier | Can enforce | Cannot |
| --- | --- | --- |
| P1 | Which sockets and device nodes exist at creation; PipeWire per-client permission (to verify) | Hot-plug; a kernel exploit escaping to all devices |
| P1i | Nothing at runtime: it has what was granted | Report `HOST_DEVICE_NODES`, `HOST_GPU_DRI`, `SHARED_AUDIO_SOCKET` as residual (exists) |
| P2 | As P1 plus the root caveat | |
| V1 | USB hostdev/usbredir, audio link gating, GPU none/virgl | PCI passthrough (no IOMMU) |
| V2 | Plus nwfilter and PCI hostdev where an IOMMU exists | |
| Windows guests | Emulated devices that need no drivers (HDA audio, USB tablet) | virtio-snd and other virtio devices need drivers installed in the guest |

---

## 6. Disposable and template compartments, update flows

### 6.1 Threat model

| | |
| --- | --- |
| Goal of the attacker | Persist across sessions (a file, a modified template), turn a template compromise into compromise of everything derived from it, or recover data from a destroyed disposable. |
| Assets | Template integrity; the guarantee that "disposable" means nothing survives. |
| Out of scope | Hardware residue (RAM remanence, SSD wear-levelling) beyond "deleted"; a hostile host. |

### 6.2 Object model

| Object | Meaning | Containers (P1/P2) | VMs (V1/V2) |
| --- | --- | --- | --- |
| **Template** | Read-only base, updated deliberately | A signature-checked image generation | A read-only qcow2 generation |
| **Compartment** | Persistent, derived from a template; private state only in its own volume | Container from the image, `/home` and chosen paths in a named volume; root filesystem recreated from the template generation at each start | qcow2 overlay with the template generation as backing file; user data on its own disk or in the overlay |
| **Disposable** | Created from a template, no persistent state, destroyed when done | `podman run --rm`, home on tmpfs, anonymous volumes removed; no named volumes | Libvirt **transient** domain over a temporary overlay in a tmpfs/ephemeral directory, deleted at shutdown |
| **Generation** | An immutable version of a template | Image digest | qcow2 file named by digest |

Compartments remember which generation they started from; a new generation takes effect on the next start. The previous
two generations are kept for rollback. Snapshots (exists, `Snapshots.kt`) remain the per-compartment undo.

### 6.3 Disposable lifecycle and honesty

- Creation request is a service call (`mytop.OpenInDisposable`, or "New disposable browser" from the launcher), with a
  template chosen in the daemon's inventory (`disposable-ok` tag required, because not every template is suitable).
- Default: no network (`none`), no devices, no audio input, no clipboard out (Strict) or gesture-only (Everyday), red
  family colour, window labelled "Disposable: <template>".
- "Destroyed" means: the compartment's runtime object is removed, its overlay/volume deleted, the inbox deleted. The
  daemon reports `DISPOSABLE_NO_RESIDUE` **only** when it verified the provider-side objects are gone (for containers:
  `podman` shows no container, volume or anonymous layer; for VMs: no domain and no overlay file). It does not claim
  anything about blocks on disk.
- Windows disposables need a sysprepped golden image per template; licensing and activation are outside this design and
  are decision D11. Linux disposables are first.
- A one-deep warm pool (one pre-started disposable per template, off by default) is later: memory cost, and the warm
  guest has not yet seen a hostile file, so it is safe to start early.

### 6.4 Update flows

1. **Updates are a template operation, not a compartment operation.** A scheduled job (idle, on mains power, once a day by
   default) or a user "Update now" action starts the template in maintenance mode, with network only through the **update
   proxy** (7.4), which allow-lists the distribution mirrors and nothing else.
2. A container template update = pull a newer signed image and verify per the user's policy (`ImageTrust.kt`: it classifies
   a reference as `SIGNATURE_REQUIRED`, `ACCEPT_ANYTHING`, `REJECTED` or `UNKNOWN`; the updater treats
   `ACCEPT_ANYTHING` and `UNKNOWN` as "needs a user decision" and never as verified), or build one from a recipe through `podman build`.
   A VM template update = start the template, run the guest's package manager, shut down, store the disk as a new
   generation with a recorded digest.
3. The new generation is **not** used by running compartments. The shell shows a quiet "restart Work to use updated
   software" chip. Compartments pick it up at next start; the user can roll back one click.
4. An untrusted template (red) cannot update a trusted template, and a compartment cannot update the template it is based
   on. The only process that writes a template is the template-maintenance job.

### 6.5 What each provider can and cannot enforce (disposables and updates)

| Tier | Can enforce | Cannot |
| --- | --- | --- |
| P1 | `--rm`, tmpfs home, no named volumes, image digest pinning | Isolation beyond shared kernel; a disposable in P1 is still a container, so its label shows the shared-kernel glyph |
| P1i | Nothing meaningful: shares `$HOME`; "disposable integrated container" must not be offered | |
| P2 | As P1; disposable only if root caveat is shown | |
| V1/V2 | Transient domain, overlay, backing-file immutability (`qemu-img` locks; to verify), separate kernel | Guest firmware residue; Windows licensing |
| Template-compromise containment | **None for anyone**: every compartment derived from a compromised template is compromised, same as Qubes | |

---

## 7. Network compartments and firewalls

### 7.1 Threat model

| | |
| --- | --- |
| Goal of the guest | Reach hosts or LAN devices it should not (the router admin page, other compartments, the host's loopback services), exfiltrate over an unexpected path, or bypass a VPN. |
| Assets | LAN and host services; the user's traffic privacy (VPN must not leak). |
| Out of scope | Traffic analysis; a hostile upstream network. |

### 7.2 Network profiles (what the user chooses)

| Profile | Meaning | Enforced where |
| --- | --- | --- |
| **Offline** | no network device | Provider config (`--network none`, libvirt without interface). Strongest and cheapest; default for disposables and templates outside maintenance |
| **Direct** | shares the host's uplink through the provider's user-mode networking | Provider; **no filtering**. Label says "uses your network directly" |
| **Filtered** | Direct plus an allow-list (hosts or CIDRs and ports), and a default-deny for LAN ranges | P1: rules applied in the container's own network namespace by the daemon from outside (e.g. `nsenter` into the container's netns under `podman unshare`; **to verify**), with container root having no `CAP_NET_ADMIN` (Podman's default drops it; the daemon must check the effective cap set before reporting). V2: libvirt nwfilter. V1: **not available** (session libvirt has no nwfilter) |
| **Via <network compartment>** | traffic routed through another compartment (a firewall or a VPN) | V2 or P2 for bridged chains; P1-in-rootless-netns chains need a spike (7.3) |

### 7.3 Network compartments

A **network compartment** is an ordinary compartment (container or VM) flagged as a gateway. Typical chain: apps →
firewall → VPN → uplink (the host's real network, or a separate USB NIC assigned to it).

What each tier can really do:

- **V2 / P2 (privileged)**: libvirt isolated networks or rootful netavark networks between compartments and a gateway,
  with nwfilter or nftables on the bridge. This is the Qubes shape and the intended long-term home of "network
  compartments". It needs `libvirtd` running as root and the user in the `libvirt` group (decision D12: this is a
  privilege-escalation boundary the user must accept).
- **P1 (rootless)**: a gateway container with two networks may forward between them inside rootless Podman's own
  network namespace (`--network a --network b`, `net.ipv4.ip_forward=1` in the gateway's netns); an app container on
  network `a` then needs a route that sends non-local traffic to the gateway. Whether the app's default route can be set
  without giving it `CAP_NET_ADMIN`, and whether rootless networks are isolated from each other well enough to rely on,
  **has not been verified here**; this is a spike (piece N7.2b) and the doc makes no claim until it passes.
- **V1**: virtio NICs can be connected VM-to-VM through libvirt `<interface type='udp'>` or socket netdev in session mode,
  which could carry a gateway VM chain; a gateway VM for every user is heavy. Spike, not a promise.
- **VPN compartment**: a container or VM running WireGuard. A rootless container can create a WireGuard interface in its
  own netns if it holds `CAP_NET_ADMIN` there; **to verify**. Leak protection (kill-switch) is the gateway's default
  route plus a default-deny on the apps' side; with `Via` profiles the apps have no other route, so a VPN crash means
  no traffic, not leaked traffic.
- **Fibrewall**: Carabiner's README names Fibrewall as the network enforcer outside the display server. Its interface
  was not read for this design; the integration point is the profile-to-rules translation in 7.5 and its feasibility is
  left to its owner.

### 7.4 Update proxy

A tiny network compartment (one container) running a forward proxy with a fixed allow-list of mirror hostnames, used by
template maintenance only (6.4). It is the one place that has a hostname allow-list; app compartments use profiles.
Hostname allow-lists are not IP allow-lists: DNS rebinding and CDNs mean the proxy must resolve and validate itself.

### 7.5 What each provider can and cannot enforce (network)

| Tier | Offline | Direct | Filtered | Via gateway |
| --- | --- | --- | --- | --- |
| P1 | enforced | provider only | enforced from outside while caps drop holds (to verify) | spike |
| P1i | enforced if created offline; **host network option exists** (`IntegratedNetwork.HOST`) and then Filtered/Via are not possible; reports `HOST_NAMESPACES` | | | |
| P2 | enforced | provider | enforced (nft rootful) | enforced (bridges) |
| V1 | enforced | provider | **unavailable** | spike |
| V2 | enforced | provider | enforced (nwfilter) | enforced |
| X | later | | | |

Windows guests: the same rules apply; Windows telemetry is the user's problem and the default is Offline for templates.

---

## 8. Honest degradation per provider tier

### 8.1 Evidence rule, extended

For each requirement the daemon computes `effective`, `unmet(reason)` or `unknown`, and the shell renders **only**
`effective` as a guarantee. A feature that is unmet is shown as a plain sentence ("Windows from this container have
no label because it uses your desktop's display connection"), never as a hidden toggle and never as a green tick.

Proposed new guarantee names (additions to `CompartmentGuarantee`; **breaks strict clients**, so gated by the existing
client negotiation in `ClientNegotiation.kt`, decision D13):
`MEDIATED_DRAG_DROP`, `MEDIATED_DEVICES`, `MEDIATED_AUDIO`, `MEDIATED_CAPTURE`, `NETWORK_POLICY_ENFORCED`,
`DISPOSABLE_NO_RESIDUE`. New residual authority names: `UNSANDBOXED_VIEWER`, `ROOT_ON_HOST` (already required by the gap
analysis), `HOST_NETWORK_NAMESPACE` (extends `HOST_NAMESPACES`), `GUEST_AGENT_UNTRUSTED` (informational).

Xen cross-reference: the Xen design (`docs/hypervisor-providers-xen-design.md`, branch `review/xen-design`) proposes the residual
names `HYPERVISOR_XEN_DOM0_BACKENDS`, `DEVICE_MODEL_IN_DOM0`, `NO_IOMMU` and the observed-only facts
`DEVICE_MODEL_STUBDOMAIN`, `BACKEND_IN_DRIVER_DOMAIN`, `IOMMU_ENFORCED`. None collides with the names here: those describe
the hypervisor's own backends, ours describe mediation. The Xen design owns the hypervisor split and service domains
(`sys-usb`); this document owns mediation semantics and does not restate them. A Xen domU is still `SEPARATE_KERNEL`
only; it earns any `MEDIATED_*` guarantee by the same attestation rule as a KVM guest.

### 8.2 The matrix

Cells: **E** enforced (by whom), **L** labelled only (no enforcement, shown honestly), **X** refused/unavailable, **S** spike/unverified.

| Capability | P1 container | P1i integrated | P2 rootful/Docker | V1 session VM | V2 system VM | X Xen (later) |
| --- | --- | --- | --- | --- | --- | --- |
| Separate kernel | X (shared host kernel) | X | X | E | E | E |
| Window attribution | E (Carabiner, M-socket) | **X** (host socket mounted) | E, root-labelled | E (viewer) | E | later |
| Label glyph says "shares kernel" | E | E, plus "has your files" | E, plus "root" | E, "separate kernel" | E | |
| Clipboard scoping | E (Carabiner) | X | E | E | E | |
| Drag-and-drop block | E | X | E | E | E | |
| File mediation | E (staging, `ro` inbox) | X | E (root caveat) | E (agent or disk) | E | |
| Device hot-plug | X (creation only) | creation only | creation only | E (USB) | E (USB; PCI if IOMMU) | |
| Audio/camera gating | E (own PipeWire socket, to verify) | X | E | E (graph link) | E | |
| Screen capture mediation | E (portal proxy) | X | E | E | E | |
| GPU gating | E (render node or none) | granted at creation | same | E virgl/none | E plus VFIO (unavailable here) | |
| Disposable | E, shows shared-kernel | not offered | E, root-labelled | E | E | |
| Template + generations | E | not offered | E | E | E | |
| Network profile Filtered | E from outside (to verify) | X if host net | E | **X** | E | |
| Gateway compartments | S | X | E | S | E | |
| Policy engine | E (daemon) | E | E | E | E | E |
| Audit log | E | E | E | E | E | E |

### 8.3 Labels the person sees

Use words, not enum names:

- "Separate computer" (V1, V2, X): its own operating system kernel.
- "Contained" (P1): its own space, shares your computer's core. A bug in the core can get out.
- "Integrated" (P1i): works on your files and devices. Not separated from the desktop. **No label can be trusted here.**
- "Administrator-level" (P2).
- Modifiers: "windows labelled", "network filtered", "clipboard guarded". Each appears only when effective.

Decision D14 on exact wording; the rule that these are produced from evidence is not negotiable.

### 8.4 Behaviour when evidence is missing or goes stale

- `unknown` renders as unmet. An execution restart (new execution id) clears effective status until Carabiner and the
  daemon re-attest.
- If Carabiner dies, all compartment windows disappear with it (their Wayland connections are to it); no stale labels
  can persist.
- If the daemon dies, Carabiner keeps existing labels but denies every mediated request (clipboard, transfer) until the
  daemon is back, and logs locally. It does not auto-allow.
- If the audit log cannot be written, mediated transfers stop (fail closed), with a visible notice.

---

## 9. Comparison with Qubes OS

| Area | Qubes | Lavender (this design) | Honest assessment |
| --- | --- | --- | --- |
| Compartment isolation | Xen domU, one hypervisor, small dom0 | V1/V2: separate kernel under KVM, host is a full desktop. P1/P2: shared kernel | **Weaker.** Xen plus a minimal dom0 has a smaller TCB than a full desktop host plus KVM and a rootless container stack. Shared-kernel containers are strictly weaker than a VM; one kernel bug ends their isolation. We do not hide that: the label shows it |
| Window labels | Compositor draws coloured frame, dom0 owns decorations | Same idea, compositor-drawn border, tag, glyph | **Match** for attribution; our glyph adds the tier, which Qubes does not need because all domains are VMs |
| GUI protocol | Tiny GUI daemon with shared-memory framebuffers, hardened as the main boundary | Wayland clients on a per-compartment socket (containers); Windowcast viewer parsing a stream (VMs) | **Weaker for VMs** until the viewer is sandboxed and a raw-framebuffer path exists (1.10). Containers speak a full Wayland protocol, more attack surface than Qubes' GUI protocol |
| Clipboard | Two-step, explicit key, size limit | Two-step, explicit key, limits, per-compartment scoping | **Match.** Qubes' chord conflicts with terminals; ours differs (D2) |
| Drag-and-drop | Not supported | Blocked first; confirmed drop later | **Match**, then optional improvement |
| Files | `qvm-copy`, always a prompt | Gesture-driven copy, read-only inbox, rules | **Match, with weaker guest-side tooling at first** (no guest agent for Windows) |
| Open in disposable | Built in, with a pre-started pool | Same flow; pool later | **Match**, slower start at first |
| Policy | qrexec rules, ask/allow/deny, per source/target/service | Same shape | **Match in design**; **weaker** in editing authority: Qubes keeps policy in dom0, ours is in the user's host session (0.3, 4.6) |
| Device assignment | Hot-plug USB through PCI-isolated USB qube | USB hostdev/usbredir; no PCI isolation on this host | **Weaker**: a USB qube in Qubes isolates the USB controller itself via IOMMU, which we cannot do here (IOMMU off). Our USB stack is the host's |
| Audio/camera | Per-qube, prompts for mic | Same, via per-compartment PipeWire and portals | **Match** if the PipeWire spike works; unverified |
| Network | sys-net, sys-firewall, sys-vpn, one NIC per netvm | Profiles; gateway chains only at V2/P2 | **Weaker** (no isolated NIC driver domain; host kernel drives the NIC) |
| Updates | Templates, update proxy, qubes restart | Same shape, generations | **Match in design** |
| Windows guests | Supported but second class (no integration without tools) | First-class goal via Windowcast RemoteApp; needs a guest agent for files | **Better UX potential**, with the attack surface of an agent and codecs |
| Daily-use UX | Powerful, steep | Gesture-driven, plain-language tiers, profiles, a prompt design that does not require rule literacy | **Better for non-experts**: defaults, evidence in words, "contained" vs "separate computer" |
| Hardware | Needs IOMMU and Xen-supported hardware | Runs on ordinary hardware with KVM | **Better reach**; the price is the weaker TCB |
| Maturity | A decade of hardening | Nothing in this document is implemented | **Qubes wins by a wide margin** until pieces ship and are tested |

What we match: attribution by connection, explicit gestures for data movement, rule-based policy with prompts,
disposables, templates. What is weaker because of shared-kernel containers: every container-tier guarantee reduces to
"holds while the Linux kernel and the container runtime hold", and an attacker with a kernel exploit owns Carabiner,
the daemon and all other compartments. What is better: ordinary hardware, an average-user flow, evidence rendered as
sentences, Windows guests as a design goal.

---

## 10. Staged implementation plan

Conventions:

- **J** = needs design judgment (an agent must make or revisit security-relevant choices; send to a strong agent or
  the owner).
- **M** = mechanical (the decision is made in this document; implement against the spec and its test vectors; suitable
  for a lower-capability agent). M pieces still require review before merge.
- All tests are **headless**: unit tests, golden files, wlroots headless backend, libvirt/Podman fakes (the daemon has
  no fake-provider seam yet; piece S0.5 creates it). Anything that needs a real libvirt or Podman is marked *live*
  and is only the final acceptance, not CI.
- Pieces are ordered by dependency; those in the same stage are independent unless a "needs" column says so.
- Ownership notes: UI pieces overlap the `lavender-containers-ui` lane and must be handed to it; Carabiner pieces
  overlap the `carabiner-kwin-gaps` and `lavender-wiring` lanes' files and must be sequenced with their owners.
  This document does not edit those files.

### Stage 0: contracts and pure logic (no desktop needed)

| ID | Piece | Repo / area | Needs | Headless test | Kind |
| --- | --- | --- | --- | --- | --- |
| S0.1 | Rule grammar, parser and pure evaluator (4.3), including selectors and `unless=` | container-agent, new file | none | 60 request/rule table tests, malformed-file tests (fail closed) | **M** |
| S0.2 | Hash-chained JSONL audit log: append, verify, rotate, HMAC field helper | container-agent, new file | none | chain break detection, rotation boundary, crash mid-write | **M** |
| S0.3 | Guest-string sanitizer (1.7) | engine-contract, new file | none | test-vector table (bidi, controls, long strings, empty) | **M** (confusables policy is D10) |
| S0.4 | Service catalogue and request/decision types, serialization, version negotiation | engine-contract | D13 | serialization round trip, old-client hiding | **J** |
| S0.5 | Fake-provider seam for tests (already the #985 concurrency-test item) | container-agent | none | two containers, two VMs, one provider failing | **J** |
| S0.6 | Evidence computation: pure function from provider configuration facts to effective/unmet per guarantee, including abstract-socket and host-network cases (1.2, 8) | container-agent | S0.4 | config fixtures per tier; every unmet reason has a test | **J** |
| S0.7 | `policy check/explain/lint` CLI over S0.1 | container-agent | S0.1 | golden outputs | **M** |
| S0.8 | Shipped profiles Everyday/Strict/Relaxed as rule files (4.4) | packaging data | S0.1 | each profile decides a 30-case table as documented | **J** (content) |

### Stage 1: window attribution and labels

| ID | Piece | Repo / area | Needs | Headless test | Kind |
| --- | --- | --- | --- | --- | --- |
| W1.1 | Carabiner: client class table; deny-by-default for new globals; `compartment_app_global` list (1.3) | mytop-compositor `main.c` | D1 | wlroots headless: registry enumeration per class equals golden | **J** |
| W1.2 | Carabiner: per-compartment socket and `wl_client -> compartment` binding with execution id; attestation reply to the daemon | mytop-compositor | W1.1 | stub client connects; wrong execution refused; restart clears | **J** |
| W1.3 | Daemon: `compartment-socket` command; container create variant mounting only that socket; verify mounts for TRUSTED_WINDOW_ORIGIN | container-agent | W1.2, S0.6 | fake provider; config fixtures reject host socket, host net | **J** |
| W1.4 | Carabiner: server-side decoration and border/tag/glyph drawing from a label record | mytop-compositor | W1.2 | headless render to image; pixel checks for border and tag | **M** |
| W1.5 | Carabiner: foreign-toplevel title prefix for T2 windows | mytop-compositor | W1.2 | stub shell client reads titles | **M** |
| W1.6 | Carabiner: fullscreen badge layer and secure-attention shortcut set | mytop-compositor | W1.4 | headless: badge present over fullscreen; shortcut not delivered | **J** |
| W1.7 | Carabiner: toplevel and popup caps, focus-steal rule, urgency rate limit | mytop-compositor | W1.2 | stub client floods; asserts caps | **M** |
| W1.8 | Per-compartment Xwayland in the container spec (1.2) | container-agent | W1.3 | spec generation test; *live* check of abstract socket behaviour | **J** |
| W1.9 | Windowcast viewer started on a compartment socketpair; viewer sandbox profile | windowcast + daemon | W1.2; owner: Windowcast lane | viewer cannot open a socket other than its own (seccomp/landlock test, to verify kernel support) | **J** |
| W1.10 | Shell chip via `mytop_window_origin_v1` | shell overlay; **UI lane** | W1.2 | protocol golden; shell tests by that lane | **J** |

### Stage 2: clipboard and drag-drop

| ID | Piece | Repo / area | Needs | Headless test | Kind |
| --- | --- | --- | --- | --- | --- |
| C2.1 | Carabiner: per-compartment `wl_data_device` scoping and primary selection scoping | mytop-compositor | W1.2 | two stub compartments cannot see each other's selection | **J** |
| C2.2 | Transfer buffer, limits, mime allow-list, text cleanup (2.3) as a pure library | mytop-compositor or shared C unit | none | table tests: oversize, bad mime, controls, expiry | **M** |
| C2.3 | Transfer chords, gesture detection from real seat events, daemon decision call, toast | mytop-compositor | C2.1, C2.2, S0.1 | scripted seat events; stub daemon replies allow/ask/deny | **J** |
| C2.4 | Block cross-compartment DnD, no offers during hover, cursor feedback | mytop-compositor | C2.1 | headless drag between two stub clients delivers no offer | **M** |
| C2.5 | Audit records for clipboard decisions | container-agent | S0.2, C2.3 | records appear with HMAC, no content | **M** |
| C2.6 | Confirmed drop (Phase 2) | mytop-compositor + shell | D9 | later | **J** |

### Stage 3: files

| ID | Piece | Repo / area | Needs | Headless test | Kind |
| --- | --- | --- | --- | --- | --- |
| F3.1 | Staging store, `openat2` safe writer, name rules, type refusals, depth/entry/size limits | container-agent | S0.3 | symlink, `..`, FIFO, huge tree, long names | **M** |
| F3.2 | Container export/import: tar stream out, `ro` inbox mounted at creation, enrolled-container refusal text | container-agent | F3.1, W1.3 | fake provider; *live* with Podman | **J** |
| F3.3 | Host export rules (`~/Downloads/From <Name>/`, mode 0644, origin attribute, collision) | container-agent | F3.1 | tmpdir tests | **M** |
| F3.4 | VM import via daemon-built read-only ISO and hot-plug | container-agent | F3.1 | ISO builder tests; *live* attach | **M** (ISO) / **J** (attach) |
| F3.5 | VM vsock guest agent and protocol | new repo or module | decision D11 | protocol fuzz tests | **J** |
| F3.6 | Open-in-disposable orchestration (3.4) | container-agent | F3.1, T6.2 | fake provider end-to-end: create, import, open, destroy | **J** |
| F3.7 | File manager "Open in compartment" actions | shell/overlay; **UI lane** | F3.2 | that lane | **M** |

### Stage 4: policy runtime and prompts

| ID | Piece | Repo / area | Needs | Headless test | Kind |
| --- | --- | --- | --- | --- | --- |
| P4.1 | Daemon mediator: request intake, evidence snapshot, decision, ask queue with timeout, throttling, daemon-socket `ask`/`answer` events | container-agent | S0.1, S0.2, S0.6 | fake clock: timeouts, 3-denial throttle, concurrency | **J** |
| P4.2 | Capability-fd for policy edits (4.6 a) and Carabiner launcher hook | daemon + compositor | D5 | peer without fd refused | **J** |
| P4.3 | Prompt surface in the shell | shell; **UI lane** | P4.1 | that lane (screenshots offscreen) | **J** |
| P4.4 | Settings: rules list, profile picker, revoke "always allow" | shell; **UI lane** | P4.1 | that lane | **M** |
| P4.5 | Compositor-drawn confirmation for rule changes (4.6 b), optional | mytop-compositor | D5 | headless | **J** |

### Stage 5: devices, audio, capture

| ID | Piece | Repo / area | Needs | Headless test | Kind |
| --- | --- | --- | --- | --- | --- |
| D5.1 | USB enumeration and classification from sysfs (class, HID warning), plug/unplug events | container-agent | S0.3 | fake sysfs trees | **M** |
| D5.2 | libvirt USB attach/detach script, session and system | container-agent | D5.1 | fake libvirt script; *live* | **M** |
| D5.3 | Per-compartment PipeWire socket and permission policy | daemon + packaging | spike | *live* spike first | **J** |
| D5.4 | VM microphone link gating via PipeWire graph | daemon | D5.3 | graph fake | **J** |
| D5.5 | Per-compartment portal proxy and capture-argument policy | daemon + portal backend owner | W1.2 | proxy filter golden; *live* | **J** |
| D5.6 | Device/audio/capture indicators in the shell | shell; **UI lane** | P4.1, event stream | that lane | **M** |
| D5.7 | GPU setting model, risk text and enforcement (dmabuf gate, render node, none) | daemon + compositor | S0.6 | config fixtures | **J** |
| D5.8 | Daemon event stream for device and mediation events | container-agent | gap analysis item 16 | event schema tests | **J** |

### Stage 6: templates, disposables, updates

| ID | Piece | Repo / area | Needs | Headless test | Kind |
| --- | --- | --- | --- | --- | --- |
| T6.1 | Template/generation/compartment data model and on-disk layout, retention of two generations | container-agent | S0.4 | model tests | **J** |
| T6.2 | Container disposable lifecycle (`--rm`, tmpfs home) and residue verification | container-agent | T6.1 | fake provider asserts no leftover objects | **M** |
| T6.3 | VM disposable via transient domain over temp overlay | container-agent | T6.1 | fake libvirt; *live* | **J** |
| T6.4 | Template update runner: maintenance start, update proxy, verify, new generation, rollback | container-agent | T6.1, N7.4, ImageTrust | fake provider | **J** |
| T6.5 | Update scheduling (idle, mains) and the "restart to apply" state | container-agent + shell | T6.4 | fake clock | **M** |

### Stage 7: network

| ID | Piece | Repo / area | Needs | Headless test | Kind |
| --- | --- | --- | --- | --- | --- |
| N7.1 | Profiles Offline/Direct as provider config plus evidence | container-agent | S0.6 | config fixtures | **M** |
| N7.2a | Filtered profile for containers: rule generation and application from outside; cap-set check | container-agent | N7.1; spike | rule text golden; *live* | **J** |
| N7.2b | Spike: rootless gateway chain feasibility (routes, caps, isolation between rootless networks) | research | none | written result, no product claim | **J** |
| N7.3 | System-tier gateway compartments (V2/P2) | container-agent | tier availability | fake provider | **J** |
| N7.4 | Update proxy container recipe and allow-list file | packaging | none | proxy config tests | **M** |
| N7.5 | Fibrewall translation of profiles | Fibrewall owner | N7.1 | that owner | **J** |

### Suggested first milestone (smallest honest slice that is demonstrable)

S0.1, S0.2, S0.3, S0.6, then W1.1 to W1.5 and W1.3. The result is the thing a person can see: a container window with a
compositor-drawn coloured frame and a tag that no guest can paint, and an evidence line that says labelling is effective
only for containers that really have no host display mount. Clipboard (C2.1 to C2.3) is the second milestone. Files are the
third. Nothing else needs to wait for them except UI overlap.

---

## 11. Decisions that need the owner

| # | Decision | Why it needs the owner | Recommendation |
| --- | --- | --- | --- |
| D1 | M-socket (per-compartment listening socket) or `wp_security_context_v1` | Shapes Carabiner's client model | M-socket |
| D2 | Transfer chords. Ctrl+Shift+C/V clashes with terminals | User-visible | `Super+Shift+C` and `Super+Shift+V`; configurable |
| D3 | Numbers: text 1 MiB, image 16 MiB, file 2 GiB, inbox 4 GiB, caps 64 windows, 60 s buffer | Trade-off between safety and annoyance | As listed here |
| D4 | Disposable network default | Usability vs safety | Offline; per-template override |
| D5 | Who may edit policy: same-uid host process (today), capability-fd (4.6 a), compositor-confirmed (b), or polkit-style (c) | Defines the TCB boundary | (a) now, (b) as a later hardening |
| D6 | Viewer hardening: sandbox first, raw-framebuffer path for important VMs | Windowcast lane cost | Sandbox first |
| D7 | Audit log retention and whether it is visible in settings | Privacy vs accountability | 90 days, visible |
| D8 | Focus-steal window N | UX | 500 ms |
| D9 | Drag-and-drop: block permanently, or confirmed drop later | UX | Block first, decide after use |
| D10 | Confusable-script warnings in names | UX and false positives | Off by default, shown in details |
| D11 | Install a guest agent in Windows/Linux VMs (file transfer, app discovery) | Adds attack surface and maintenance; WinBoat-style apps need it | Agent for Linux templates first; Windows later and optional; document the loss of features without it |
| D12 | Accept `qemu:///system` and rootful Podman for gateway compartments (root helper, `libvirt` group) | Privilege boundary | Offer as an explicit opt-in "advanced networking", off by default |
| D13 | Add new `CompartmentGuarantee` and residual names (8.1), gated by client negotiation | Contract change touching a file other lanes edit | Yes, as one reviewed change |
| D14 | User-facing wording ("Separate computer", "Contained", "Integrated") and the mediator's product name (a Lavender or Lilac name; nothing containing the KDE trademark) | Product voice | Wording as in 8.3; name to be chosen |
| D15 | Integrated containers: show as host-trust, or require re-creation with a compartment socket for use on the compartment desktop | Compatibility with distrobox habits | Host-trust with warning, plus a re-create offer |
| D16 | Is the host userland in the TCB (0.3) acceptable to state publicly | Public claims | Yes; do not claim more |

## 12. Things I did not verify and the honest limits of this document

- No Carabiner, daemon, PipeWire, libvirt or Podman code ran for this design. Every claim about existing behaviour is
  read from source (files named in 0.1). Every **to verify** is a claim I could not check.
- I did not read Fibrewall, the shell's clipboard widget, the portal backend sources, or Windowcast's viewer code for
  this document beyond the docs named at the top.
- The Windowcast docs were read for the security and backend model only; the viewer's process and sandbox state are
  unknown to me.
- The abstract-socket behaviour (1.2) and the rootless network chain (7.3) are exactly the kind of claim that fails on
  contact with a real kernel; the plan puts a spike before each.
- This document does not promise that any piece will meet Qubes' security level. Section 9 states where it does not.
