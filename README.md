# mytop-containers

Shared code for droidtop, Pythia, Enginehost and droidtop-agent: the OCI image layout, the libpod API and Desktop mode's container stack.

One of the shared libraries of mytop-project/tracker#867, in the split the owner approved on 2026-11-21
(mytop-project/tracker#960, step 1.0). Where its code comes from: new; seeded from droidtop's runtime modules.

**Shared code with versions, not releases** (owner, 2026-11-21: "these libraries aren't standalone… They're shared
code", then "we still make pinned versions, we just don't make releases. We can build them for testing and stuff, we
wanna be able to use versioning"). Programs pin a version tag (vX.Y.Z). CI here builds and tests the library and
builds the programs that pin it against each change; it publishes no releases or release builds.

`engine-contract` holds the container operation types shared by the CLI, API front ends, and host engine. The types
carry intent. The host still checks authorization and backend capabilities before executing an operation.
JVM front ends can depend on `:engine-contract` without including the Linux agent or its providers.
The contract exposes Kotlin serialization's core types so consumers can use its generated serializers.

- **Platform-neutral:** no Android-only code; an Android adapter, where one is needed, is a separate, marked module.
  The programs also target mobile Linux.
- **Replace in place:** code moves here in the change that deletes the copy it replaces in a program.
- Licence: GPL-3.0 (see `LICENSE`).

## Linux container agent

The Fedora Unstable package set builds `rainbow-virtd` with its
systemd user unit. The `mytop-container-tools` package adds the **Mytop
Containers** desktop launcher. After installing the packages, configure
the per-user inventory below or enroll an existing workload in Mytop
Containers. Start the service from the desktop recovery menu or with
`systemctl --user start rainbow-virtd.service`. On agents that
support live reload, apply inventory changes with
`rainbow-virtd reload-inventory`. The Fedora package selects Java
21 or newer.

### Running from source

`container-agent` is an early user-session service. With Java 17 and a user-owned
`XDG_RUNTIME_DIR` set to mode 0700, run `./gradlew :container-agent:installDist` and start
`container-agent/build/install/rainbow-virtd/bin/rainbow-virtd` as the session user.
The process prints the path of its private Unix socket. The listener accepts peers with the same user
identity as the service directory, as reported by the kernel.

For a stable endpoint, pass `--listen "$XDG_RUNTIME_DIR/rainbow-virtd/agent.sock"`.
The service requires the parent directory to exist with mode 0700 and belong to the session user.
An occupied endpoint causes startup to fail. A normal shutdown removes the socket it bound.

For systemd user sessions, install the generated distribution at
`~/.local/lib/rainbow-virtd` and copy its `share/systemd/user/rainbow-virtd.service`
to `~/.config/systemd/user/`. Reload the user manager with `systemctl --user daemon-reload`,
then start the unit with `systemctl --user start rainbow-virtd.service`. Systemd owns
the lifecycle of the socket's parent directory and removes it when the unit stops.
The unit retries after an unexpected failure. A normal `systemctl --user stop`
keeps it stopped.
Query that service with `rainbow-virtd info` from the installed distribution.

Use the same executable as the client. With the path printed by the service in `socket`:

```sh
container-agent/build/install/rainbow-virtd/bin/rainbow-virtd info "$socket"
```

The client checks socket ownership, directory permissions, and the connected peer's kernel user
identity before sending a request. This authenticates the OS account. The client prints one JSON
line on success, exits with status 2 for an unavailable observation, and exits with status 1
for bad input or a connection or protocol error.

The request is one line containing `info`. An `info` reply includes the boot's observable namespaces and
filesystems, whether controllers could be read for the agent's current cgroup, and their names when available. Its execution
identity probe fields are null because this command performs no trial operations. Missing procfs
information produces an `unavailable` reply.

### Resource policy preview

The daemon can preview foreground/background policy for native processes,
containers, VMs and system services without changing any host settings.
For example, `rainbow-virtd resource-policy-preview CONTAINER HIDDEN MANAGED ELEVATED CRITICAL`.
The scenario is supplied by the caller; it cannot authorize or apply changes.
Use `rainbow-virtd resource-observations` for read-only accounting of the
current daemon cgroup. That aggregate is not an individual workload.
Use `rainbow-virtd compartment-resource-observations COMPARTMENT_ID` for a
verified enrolled rootless Podman workload; unsupported providers or changed
execution bindings are unavailable rather than idle. An explicit
`compartment-cpu-plan` / `compartment-cpu-apply` can approve a persistent relative
CPU share for an enrolled rootless container. The separate `compartment-memory-plan` /
`compartment-memory-apply` can approve a finite persistent memory-cap increase
with the existing measured swap-only limit preserved; no reductions or automatic adaptive mutation. See
[resource lifecycle policy](docs/resource-lifecycle-policy.md) for the wire
tokens, safety gates and planned provider boundaries.

### Compartment inventory

Save the JSON array of compartment definitions at
`$XDG_CONFIG_HOME/mytop/compartments.json`, or at
`$HOME/.config/mytop/compartments.json` when `XDG_CONFIG_HOME` is unset
or relative. The service continues with no configured compartments if
the default file is absent. Each definition contains an `id`, a display
`name`, a `runtime` with `backend` and `instanceId`, and an optional
`requiredGuarantees` array. Use `ROOTLESS_PODMAN` with the full Podman container ID, or
`LIBVIRT_QEMU_SESSION` with the canonical lowercase domain UUID from the
service user's local `qemu:///session`. Configure the same user and session
for provisioning and lifecycle operations. The VM provider needs
`/usr/bin/python3`, the distro's `python3-libvirt` binding, and a working
libvirt QEMU session. Each runtime can appear in the inventory only once.
On Fedora, install the optional `rainbow-virtd-vm` RPM from the
Mytop Unstable repository to add VM support. It installs the Python binding,
`virsh`, and a QEMU daemon provider. For hardware acceleration, select
Fedora's `libvirt-daemon-kvm` package. Fedora's `libvirt-daemon-qemu` can
run software-emulated guests. The base `rainbow-virtd` RPM is
sufficient for Podman-only use.

As the same desktop user that runs Environments, check the provider
with `virsh --connect qemu:///session list --all`. Create or import the VM
into this session, then discover it in Environments. VMs defined in
the separate `qemu:///system` connection do not appear in this inventory.

For another location, set `MYTOP_COMPARTMENTS_FILE` in a
`systemctl --user edit rainbow-virtd.service` drop-in. The explicit
path must exist and be absolute. The file must be a regular file owned
by the service user and protected from writes by other users. Its
containing path must also be protected from changes by other users:

```ini
[Service]
Environment=MYTOP_COMPARTMENTS_FILE=%h/.config/mytop/custom-compartments.json
```

Use `rainbow-virtd discover ROOTLESS_PODMAN` or
`rainbow-virtd discover LIBVIRT_QEMU_SESSION` to look up local
workloads. The read-only JSON result includes each workload's name and
full runtime ID. For Podman containers labeled `manager=distrobox`, discovery
returns `"manager":"distrobox"` and the Environment Manager enrolls them as
`INTEGRATED_CONTAINER`. Other workloads have no manager value.

Distrobox is a provider of its own (tracker #994). `rainbow-virtd providers`
lists every provider the service can drive, in alphabetical order with none
marked as a default: Distrobox, libvirt (session) and Podman (you), plus the
system-wide Podman as unsupported until the system service exists
(tracker #1001). libvirt (system) is `AVAILABLE` only when libvirt lets this
user open `qemu:///system`; otherwise it is `UNREACHABLE` with libvirt's reason. Each record has a status (`AVAILABLE`, `NOT_INSTALLED`,
`UNREACHABLE`, `UNSUPPORTED_HERE`), version, isolation word, capabilities, the
probe lines and how many listed environments it runs. Distrobox is available
only when its engine is rootless Podman; a Docker or lilipod setup is reported
as unsupported here, with the reason.

`rainbow-virtd compartment-enter ID INSTANCE` answers the command that opens a
shell in an enrolled container: `distrobox enter --name NAME` for a box
labelled `manager=distrobox` (it also starts a stopped box), `podman exec` for
other running containers. The caller picks the terminal and starts it in its
own user scope. `rainbow-virtd distrobox-create SPEC.json COMPARTMENT_ID`
creates a box with Distrobox (`{"name":"dev","image":"...","home":null}`;
`home` is a separate home folder, null shares yours) and enrolls it.
`container-delete` removes a stopped Distrobox box with `distrobox rm`, which
also removes the apps it exported; it never forces.
`enrolledCompartmentId` is set for entries already in the
saved inventory. The list contains up to 128 records, including stopped
workloads, and reports `truncated` if more were found. You can enter a
runtime ID manually when discovery is unavailable or incomplete.

Enroll an existing workload from your session without editing JSON:

```sh
rainbow-virtd enroll work "Work environment" ROOTLESS_PODMAN CONTAINER_ID
rainbow-virtd enroll dev-vm "Development VM" LIBVIRT_QEMU_SESSION DOMAIN_UUID
```

The system connection is a separate backend, `LIBVIRT_QEMU_SYSTEM`
(`qemu:///system`), with its own discovery, enrollment, lifecycle, console and
metrics; a UUID on it is a different VM from the same UUID on the session. It
uses only libvirt's own authorization (polkit or the `libvirt` group): this
service never runs sudo, starts a service or changes file permissions. When
libvirt refuses you, the request fails with libvirt's reason and nothing is
tried on the session instead. `rainbow-virtd libvirt-capabilities-system`
reports what the system connection offers. A system VM is defined with
`"connection":"SYSTEM"` in its spec. Whole home (`home`) and chosen folders
(`shares`) on the system connection are read and change only, with one explicit
ID mapping. The virtiofs device keeps `accessmode='passthrough'`, which on the
root daemon would otherwise let an unmapped guest root create host-root-owned
(even setuid) files, so each system share carries a single libvirt `<idmap>`:
guest uid 0 and gid 0, count 1, onto the effective uid and gid of the desktop
service. libvirt passes it to virtiofsd as `--uid-map` and `--gid-map`. The
service reads that identity from its own `/proc/self/status`, never from a spec
or a path, and requires real, effective, saved and filesystem IDs to agree. If
it is root, mixed or unknown, validation and `vm-define` refuse and define
nothing. Only the guest's root user is mapped; other guest users are not and may
be unable to use the share. This is stated after creation, along with the fact
that the mapping was defined but not tested with a running guest. No host root
or arbitrary IDs are mapped, and no permission, ACL or label is changed.
Read-only (`home: READ_ONLY`, or any share with `readOnly`) is refused on the
system connection: libvirt documents `<readonly/>` for virtiofs as needing
libvirt 11 and virtiofsd 1.13, and the service does not verify the versions of
the daemon and of the exact virtiofsd binary libvirt would run, so it will not
claim read-only. Use
read and change, or a session VM, which keeps its read-only shares as before. The
sound of a system VM is not offered: libvirt's QEMU account cannot reach your
PipeWire socket, so a spec asking for it is refused rather than created without
sound. Images under your home are reported as needing access you grant yourself.
Nothing here has been run against a live system libvirt.

Use a full ID from `podman ps -a --no-trunc` or a domain UUID from
`virsh --connect qemu:///session list --all --uuid`
(`qemu:///system` for the system backend). The enrollment command
checks the workload through its provider, then adds it to the selected
inventory. It creates missing default directories, or uses an existing
per-user directory for an explicit inventory. It preserves existing
records, rejects duplicate IDs and runtimes, and never starts a workload.
Concurrent inventory edits use a lock and can be retried if busy.

Run `rainbow-virtd unenroll ID BACKEND INSTANCE` to remove an entry.
The ID, backend and runtime ID must still match the saved binding.
Unenrollment works even if the workload is missing. It leaves the
container or VM and its files untouched. Run
`rainbow-virtd reload-inventory` after enrolling, unenrolling or
manually editing the inventory. The service keeps the last valid data if
the reload is rejected. Requests already accepted can finish using their
original binding. Runtime provider locks survive a reload for continuing
workloads and retired workloads with pending requests. Changes to which
file the systemd service uses still need a service restart.
To change a single requirement for an enrolled workload, use the same
binding as enrollment and reload the inventory:

```sh
rainbow-virtd set-requirements dev-vm LIBVIRT_QEMU_SESSION DOMAIN_UUID --add SEPARATE_KERNEL
rainbow-virtd reload-inventory
rainbow-virtd compartment-capabilities dev-vm DOMAIN_UUID
```

The capabilities reply should list the rule under `requiredGuarantees`.
Use `--remove SEPARATE_KERNEL` to clear that rule while keeping any others.
Policy edits take effect on future starts and resumes after reload.

Run `rainbow-virtd check-inventory` before applying changes.
The check reads the invoking user's environment. If you configured a
service-only override, supply the same environment variable when running
the check. Reload the service inventory to apply changes, then run
`rainbow-virtd compartments` to read the loaded inventory. Run
`rainbow-virtd compartment-statuses` for a point-in-time list
with status. It queries Podman and libvirt concurrently and returns a
null state where a provider does not report one. Use
`compartment-inspect` with the durable compartment ID. For
`compartment-start ID --instance INSTANCE` and
`compartment-stop ID --instance INSTANCE`, take the runtime instance ID
from the selected inventory entry. The service rejects a missing or
mismatched instance ID before sending the operation to the provider. Leave the legacy
single-container setting unset when using the inventory. An explicit
legacy container setting takes precedence over the default inventory and
cannot be combined with an explicit inventory override. The service
resolves runtime IDs from the inventory and refuses to start compartments
whose required guarantees it cannot establish. Rootless Podman shares
the host kernel. The libvirt provider recognizes a separate guest kernel
boundary when the enrolled domain's XML describes full-system QEMU or
KVM virtualization. For a start that requires it, the provider checks
the next-start configuration or managed save XML immediately before
invoking libvirt. The check does not establish file, clipboard, service
or window mediation.

Use `compartment-capabilities [SOCKET] ID INSTANCE` to inspect the selected
enrollment and see its effective guarantees, recorded residual authority,
and requirements unmet in the current runtime. An inactive VM can list
`SEPARATE_KERNEL` under `plannedGuarantees` after the next-start check.
Only active VM evidence appears under `effectiveGuarantees`. Libvirt XML
with a direct host directory mount, including a read-only mount, and
Podman with a host bind mount report `HOST_FILESYSTEM_PASSTHROUGH`.
Libvirt filesystem devices backed by an external socket report
`EXTERNAL_FILESYSTEM_SERVICE`. Active evidence appears under
`residualAuthority`, and configured startup access appears under
`plannedResidualAuthority`. A start that requires
`MEDIATED_FILES` refuses a directly mapped host directory and also refuses
when no file mediation has been verified. The report shares no host
directory paths. An empty residual-authority set leaves any other
authority unverified. The report also includes a
point-in-time runtime state or explains why it could not be observed.
Append `--instance INSTANCE` to compartment start, stop, or inspect to
reject a changed runtime binding before the daemon performs the action.

For an active Podman compartment the capabilities reply can include an
opaque `executionId`. The agent combines Podman's process and start
observations with the current Linux boot and live process start tick.
Append `--execution EXECUTION` to `compartment-capabilities` to require a
match with an earlier observation. A stop, restart, or unavailable process
observation causes the comparison to fail. This read-only identifier
correlates observations. It does not convey permission or prove ownership
of a display connection.

A libvirt capability report can also include an `executionId` when the
agent observes the same active domain before and after inspection on its
private read-only connection. The ID includes that connection's epoch
and changes after a provider disconnect or a new domain activation.
Append `--execution EXECUTION` to a VM serial or display preview to
require the observed activation. The helper matches the active domain ID
before capture and the agent checks the observation connection again
before returning bytes. A mismatch returns unavailable. A preview without
an explicit execution ID binds to the active execution observed at request
time. Every successful preview reports the verified execution ID.
The execution ID does not attest a guest OS boot or authorize a connector.

The service can handle four client requests concurrently, with up to two
display or serial previews in flight. Lifecycle calls
against different enrolled runtimes can run in parallel. Each enrolled
VM has a separate libvirt execution observer, retained while that VM is
enrolled or a request still uses its provider. Calls against the
same runtime are serialized by rejecting competing operations. A successful
VM stop means libvirt accepted a graceful shutdown request. Inspect the VM
until its state is `shutoff` to confirm completion. Run
`compartment-pause ID --instance INSTANCE` to pause an enrolled running
container or VM. Pause needs a confirmed runtime binding and leaves its
current isolation policy in place. Run `compartment-resume ID --instance INSTANCE` to unpause an enrolled Podman
container or resume a paused or power-management-suspended libvirt VM.
Resume verifies the expected runtime binding and required isolation before
requesting the provider action. Inspect again to confirm the new state.

For a VM's Stop, Pause, or Resume action, append `--execution EXECUTION`
after `--instance UUID` to require the execution ID from its capability
report. The daemon checks the observation and the provider compares the
active QEMU ID immediately before the operation. Start still targets
the enrolled UUID because a stopped VM has no live execution.

#### Four-workload acceptance

After the four workloads are running, run
`mytop-check-running-compartments ID1 ID2 ID3 ID4` in the same login
session as the installed agent. Fedora installs this command with
`rainbow-virtd-vm`. From a source checkout, the equivalent is
`python3 tools/check-running-compartments.py ID1 ID2 ID3 ID4`. The check reads status and requests
both VM display previews concurrently, followed by both serial previews.
It checks the returned VM and execution identities without writing guest
data to the terminal. To verify that the bytes belong to the expected guest,
add `--expect-serial ID MARKER` twice, once for each VM. Configure each guest
to emit its own distinct marker within every serial sample window.
For the display check, give each guest a different static screen and pass
`--expect-display-sha256 ID SHA256` twice. Compute each digest from the raw
image bytes of an independently identified reference capture in the same
format, with animated elements disabled. This catches swapped display
payloads even when both replies report the expected VM IDs.
For a cold start trial, add `--start-stopped` while all four disposable
workloads are stopped. The verifier sends four start requests concurrently
with the enrolled runtime IDs and waits for all four to report running.
It leaves started workloads running, including any that started before a
partial failure. Check their status before retrying.
With disposable workloads, add `--exercise-lifecycle`
to pause and resume each workload while confirming the other three stay running.
It also pauses three pairs concurrently, one container and one VM, both containers,
and both VMs. For each pair, the other two workloads must stay running.
The check attempts to resume any pause it confirms. Add
`--restart-vm ID` to stop and start one of the two disposable VMs and verify
that an old execution is refused for display, serial, isolation details,
the live-view lease, Stop and Pause. The check pauses the replacement VM to
verify stale Resume and then restores it. It binds the restart to the selected
VM execution from the initial check. If graceful shutdown fails or another
workload changes state, inspect the four workloads before retrying.
Use `--restart-container ID` to stop and start one disposable Podman
container and confirm only its execution changes.

In a Lavender session with Carabiner and the live viewer dependencies below,
add `--open-live-views`. The command leaves two display windows and two
read-only serial windows open. Carabiner confirms that each window mapped
for its selected execution. The verifier then checks all four leases concurrently. Check each window for its guest's marker,
then close one and confirm the other three remain active. To check revocation
on VM exit, share views from both VMs, stop one disposable VM, and confirm
that its two views close and its share ends while the other VM's views and
share keep running. The command itself checks window admission and execution
identity. Guest content and share revocation require observation in the session.

Use four disposable workloads in the same login session as the agent: two
rootless Podman containers that stay running, and two QEMU session VMs
configured for graceful guest shutdown. Configure a graphical display on
each VM and arrange for both serial consoles to emit distinguishable text.
Start with all four workloads stopped.

1. Discover both backends, enroll the workloads with distinct compartment
   IDs, and run `reload-inventory`. Record each compartment ID and full
   runtime ID from `compartments`. Check that each entry points to the
   intended workload. For one VM, use `enroll ID NAME LIBVIRT_QEMU_SESSION
   UUID --require SEPARATE_KERNEL` or choose that requirement in Lavender.
   Compare its planned isolation while stopped with effective isolation once
   it is running.
2. Run `compartment-start ID --instance INSTANCE` for all four in parallel,
   using a separate terminal or job for each request. Save all four replies.
   Poll `compartment-inspect ID --instance INSTANCE` until every workload
   reports `running`. One `compartment-statuses` reply must then show all four
   running together.
3. For each workload in turn, pause it, inspect it, and check that the other
   three still report `running`. Resume it and confirm all four are running.
   Repeat with `compartment-stop` and `compartment-start`. Allow the guest to
   reach `shutoff` after the VM stop acknowledgement before restarting it.
4. Read each VM's execution ID with `compartment-capabilities ID UUID`.
   Request a bound display preview for both VMs concurrently and confirm
   each reply names the intended compartment, UUID and execution ID.
   Repeat with both serial previews. Check the decoded output against the
   two VMs' distinct content.
5. Shut down and restart one VM externally, then retry its preview with the
   old execution ID. Expect an unavailable reply. Verify a preview with the
   other VM's existing execution ID still succeeds. Refresh the restarted
   VM's capabilities and verify a preview works with its new execution ID.
6. Stop one of the two enrolled Podman containers and record its
   compartment ID, name and full runtime ID. Add `SEPARATE_KERNEL` with
   `set-requirements` and reload. Confirm the report identifies the unmet
   requirement, Start is refused, and the other three are still running.
   Unenroll the test container and check in Podman that its original runtime
   ID still exists and remains stopped. Re-enroll that same runtime with
   its original compartment ID and name without the test requirement,
   reload, and restart it. Verify that one status reply shows all four
   workloads running before continuing.
7. With all four running again, pause the VM that already requires
   `SEPARATE_KERNEL`. Add `MEDIATED_FILES` with `set-requirements` and reload.
   Confirm both rules appear in `requiredGuarantees` and that
   `MEDIATED_FILES` is absent from `effectiveGuarantees`. Attempt Resume
   and confirm it is refused, the VM stays paused, and the other three
   still report `running`. Remove only `MEDIATED_FILES`, reload, verify
   `SEPARATE_KERNEL` is still required, and resume the VM. Repeat with the
   same VM shut off to verify that Start is refused while file mediation
   is required and succeeds once that test requirement is cleared.

Save the package revisions, four lifecycle replies and observed states for
each check. This procedure covers local daemon previews. The Carabiner
console and display connector requires its own end-to-end acceptance.

### Rootless Podman lifecycle

Provision a container separately in the session user's rootless Podman store. To opt in,
launch the agent as that user with `--listen SOCKET --podman-container ID`, where `ID` is the
full lowercase 64-character container ID. For the packaged systemd user service, run
`systemctl --user edit rainbow-virtd.service` and add the following drop-in,
replacing `ID` with the full container ID:

```ini
[Service]
Environment=MYTOP_PODMAN_CONTAINER_ID=ID
```

Restart the unit with `systemctl --user restart rainbow-virtd.service`.
The packaged service defaults to engine observations until a container ID is set.
An explicit `--podman-container` argument takes precedence over the environment value.
Use `managed-container [SOCKET]` or `queryManagedContainer()` to discover the
configured ID without starting the container. The reply contains a null ID
when lifecycle management is disabled.
The authenticated client can then run `start [SOCKET] ID`, `inspect [SOCKET] ID`, or
`stop [SOCKET] ID`. Omit `SOCKET` to use the standard user service endpoint.
Only the configured ID is accepted, and local Podman is invoked by
absolute path. The backend does not expose container provisioning, exec or mount operations.

Lifecycle clients print a typed JSON reply. Exit status 0 indicates Podman completed the
operation, 1 indicates invalid input or transport failure, 2 indicates an unavailable backend,
and 3 indicates a failed or timed-out Podman operation. A timeout can leave the state unconfirmed.
The service handles up to four client connections concurrently. Operations on the legacy managed container
run one at a time, so a competing lifecycle request returns a retryable failure.
For details about a rejected operation, see the service log with
`journalctl --user -u rainbow-virtd.service`.

Kotlin consumers can decode replies using `EngineInfoReply` from `engine-contract`.
On Linux, consumers that depend on `container-agent` can call
`queryLinuxEngineInfo()` for the user service or pass the printed socket path
to `queryLinuxEngineInfo(socket)`. Both authenticate the endpoint and return
the typed reply without launching a subprocess.
Use `executeLinuxContainerRequest(request)` for the supported lifecycle
operations, optionally passing a socket path as the second argument.
A successful reply must match the requested operation and container. An inspect
reply must also contain a valid state. The CLI
returns exit status 4 if it receives no complete, valid confirmation after
sending the request. Inspect the container before retrying a start or stop.

### Compartment console and display integration

The agent authorizes lifecycle operations against enrolled runtime IDs.
A successful inspect confirms a runtime lookup at that moment. It does
not identify any Wayland surface, serial device, or still-running guest
session. Keep console and display permissions independent of lifecycle
access.

For window sharing, the existing view-only path starts in the
[Mytop compositor](https://github.com/mytop-project/mytop-compositor/blob/develop/window_capture.c).
The compositor selects one live toplevel, restricts discovery and capture
to that toplevel on a private Wayland connection, and starts a trusted
[Droidtop Agent](https://github.com/mytop-project/droidtop-agent/blob/8df9811e5e47e9cc76ab0c045b2f3dcbed3d6a36/crates/agent/src/granted_windowcast.rs)
with that descriptor. The Agent uses Windowcast's
[GrantedWindowSource](https://github.com/mytop-project/windowcast/blob/develop/agent-linux/src/source.rs)
to serve a single stream. The compositor closes the grant when the window
or desktop session ends or the user revokes it. The grant carries no
remote-input authority.

Carabiner's compartment connector needs a provider-authenticated
connection tied to one live execution of the enrolled workload. The
existing `window_capture_grant` takes an already selected Wayland toplevel
and gives its consumer a private view-only connection. The staged Carabiner
session can run up to four independent grants with separate trusted launchers.
Each grant owns its client and capture interfaces. The compositor still
selects the toplevel using desktop focus and has no workload identity input.

For compartment windows, a session supervisor can hand Carabiner one end
of a fresh private socket and bind the other end to the verified connector
for that execution. Before granting capture, Carabiner can associate each
toplevel with that exact connection. Wayland titles, application IDs,
client-supplied compartment IDs, and Unix user IDs shared by several
workloads cannot establish that association. The connector must bind
each workload execution to its own grant so revoking one leaves the others
active.

To verify the compositor half, open two distinct supported windows on
the same workspace, start a share for each, and verify each trusted client
can see only its own window. Close one and check the second continues.
Reopen the first and confirm the new connection has a fresh grant. Then
use **Ctrl+Super+Shift+S** and verify both clients lose capture. Repeat
with a session lock. The local four-workload acceptance case above can
run independently. To verify routed captures, repeat the isolation checks
using windows that the provider connector binds to their executions.

Each permission must identify the operation, authenticated recipient and
live session. Revoke it on connector disconnect, workload exit, or
session teardown. The next start gets a new connection and grants. A VM
serial console needs its own broker path using the enrolled libvirt UUID,
checking the active domain and opening its configured serial stream on
that authenticated libvirt connection. Console writes need a distinct
permission. Avoid exporting a device path or a reusable connection
credential as a substitute for a live grant.

The optional Fedora package `rainbow-virtd-vm` provides
`mytop-view-compartment ID UUID EXECUTION`. Install `gtk-vnc2` and
`python3-gobject` to enable live viewing. Use the execution ID from the
VM's capability report. The command verifies the enrollment before and
after opening a private libvirt socket and closes the view if a later
verification fails. The VM must expose exactly one VNC graphics backend.
The viewer provides a live view without keyboard, mouse, or clipboard
handoff. Under Lavender, the workload menu requests a fresh private Wayland
connection from Carabiner. The compositor confirms startup when a window maps
on that exact connection. To start a Windowcast share, use the normal share
shortcut while that window has focus.

Use `mytop-view-compartment --serial ID UUID EXECUTION` for live serial
output from the enrolled VM. The viewer renders plain text and sends no
input to the guest. The serial device must support libvirt's safe console
connection. Use `--through-compositor` to request a separate restricted
Wayland connection when running under the Carabiner session.

For local diagnostics, run `rainbow-virtd compartment-console ID UUID`
against an active enrolled libvirt VM with a configured serial console.
Use the expected UUID from the inventory so a changed binding is rejected
before console attachment.
The daemon attempts a non-forcing, exclusive attach to the enrolled UUID
in its local libvirt session. It previews up to 1 KiB over three seconds
and closes the connection. It forwards no keystrokes and leaves an
existing console connection alone. The JSON response identifies both the
compartment and runtime UUID and encodes the bytes as Base64. Empty output
means the console attached but emitted no bytes during the sample.
Display the decoded guest output as untrusted text.

Use `rainbow-virtd compartment-display ID UUID` to capture one
view-only frame of the active enrolled VM's primary screen. Libvirt returns
PNG or binary PPM, and the daemon verifies the selected runtime and active
domain ID before returning the image. The JSON reply contains
`compartmentId`, `instanceId`, `mimeType` and `imageBase64`. A preview
is limited to 8 MiB and at most 4096 × 2160 pixels, with each side at most
4096 pixels. The operation provides no input, continuous capture, guest
compositor metadata, or graphics endpoint.

To bind either preview to the VM execution you inspected, take
`executionId` from `compartment-capabilities ID UUID` and pass it explicitly:

```sh
rainbow-virtd compartment-display ID UUID --execution EXECUTION
rainbow-virtd compartment-console ID UUID --execution EXECUTION
```

In each captured reply, check that `compartmentId`, `instanceId`, and
`executionId` match the corresponding capability report before decoding
the content. If the VM has restarted, refresh its capabilities and use the
new execution ID. Keep each VM's IDs with its own capture files.

Serial and display previews share the enrolled VM's operation lock with
its lifecycle requests. A competing request for that VM receives a
retryable busy response. Operations on another VM can proceed
independently, subject to the service's worker and preview limits.

The existing one-window sharing path covers operator-selected local
windows. Compartment window routing, continuous VM display and interactive
console routing still require a verified connector.
