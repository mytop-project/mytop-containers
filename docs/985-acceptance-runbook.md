# #985 live acceptance runbook: four concurrent workloads on Fedora 45

Purpose: turn the unit-tested daemon into evidence. Nothing in `ci/daemon-*` has run against a real Podman or libvirt;
this procedure does that on a disposable Fedora 45 machine with nested KVM. It follows the acceptance case in
mytop-project/tracker#985 and adds checks for what the daemon work since then introduced. Run it as a normal user, never
as root, and never on the owner's Bazzite host (this machine is a throwaway).

Every step says what it **proves**. A step that cannot be run, or fails, is recorded as such; do not skip it silently.

## 0. Variables to set (nothing here is assumed)

```bash
export GUEST_IMAGE=/path/to/small-guest.qcow2      # a tiny bootable image with a serial console, supplied by you
export GUEST_SERIAL_MARKER='login:'                  # text the guest prints on its serial console when booted
export AGENT=mytop-container-agent                   # the installed client, or the source-tree script
export MYTOP_REPO_FILE=/path/to/mytop-unstable.repo  # the approved Unstable repo definition, from the release owner
```

## 1. The test machine

Use a Fedora 45 host with hardware virtualization (the "L0"), and run the test inside a Fedora 45 guest (the "L1")
so that rootless Podman and libvirt run exactly as a user session would.

```bash
# L0: nested virtualization must be on, or L1 cannot start KVM guests of its own.
cat /sys/module/kvm_intel/parameters/nested /sys/module/kvm_amd/parameters/nested 2>/dev/null   # expect Y or 1
sudo dnf install -y qemu-kvm libvirt virt-install            # on L0 only
# L1: host-passthrough exposes vmx/svm to the guest; 4 vCPUs and 12 GiB hold two containers and two small VMs.
virt-install --name l1-f45 --memory 12288 --vcpus 4 --cpu host-passthrough \
  --disk size=60 --osinfo fedora-unknown --location "$FEDORA45_NETINSTALL_URL" --noautoconsole
```

`$FEDORA45_NETINSTALL_URL` is the Fedora 45 install tree you normally use. Inside L1, as the test user:

```bash
ls -l /dev/kvm && grep -c -E 'vmx|svm' /proc/cpuinfo        # /dev/kvm exists and the CPU flag is visible
sudo dnf install -y podman libvirt-daemon-kvm libvirt-client python3-libvirt swtpm edk2-ovmf virtiofsd
sudo cp "$MYTOP_REPO_FILE" /etc/yum.repos.d/ && sudo dnf install -y mytop-container-agent mytop-container-agent-vm mytop-container-tools
systemctl --user enable --now mytop-container-agent.service
```

**Proves:** nested KVM works (`/dev/kvm` opens inside L1), and the packages from the approved set install and start as a user
service on Fedora 45 (#985 acceptance step 1; package-set verification).

## 2. Host evidence before any workload

```bash
$AGENT info                       # namespaces, cgroup controllers
$AGENT host-capabilities          # KVM, nested, libvirt session/system, swtpm, UEFI, virtiofs, SPICE/VNC, bridge helper, CDI, DRI
$AGENT libvirt-capabilities       # guest arches and whether each is native (KVM) or emulated (TCG)
$AGENT docker-compat              # which Docker-compatible sockets exist and who serves them
```

Record the output. **Proves:** the typed capability evidence matches reality on a real host: `KVM_DEVICE` is `AVAILABLE`,
`libvirt-capabilities` lists `x86_64` under `nativeArches`, and any foreign arch appears only as `EMULATED_TCG`. A mismatch
between a report and `ls /dev/kvm`, `virsh -c qemu:///session capabilities`, or `rpm -q swtpm` is a daemon bug.
These commands also exercise the strict-client negotiation: `info` must print `compartmentKinds` because the CLI declares protocol 2.

## 3. The four disposable workloads

Two rootless containers and two session VMs, all disposable, with distinct names.

```bash
podman create --name acc-ctr-1 registry.fedoraproject.org/fedora:45 sleep infinity
podman create --name acc-ctr-2 registry.fedoraproject.org/fedora:45 sleep infinity

for n in 1 2; do
  cp "$GUEST_IMAGE" "$HOME/acc-vm-$n.qcow2"
  virt-install --connect qemu:///session --name acc-vm-$n --memory 512 --vcpus 1 --import \
    --disk "$HOME/acc-vm-$n.qcow2" --osinfo detect=on,require=off \
    --serial pty --graphics vnc --network user --noautoconsole --print-xml > "$HOME/acc-vm-$n.xml"
  virsh --connect qemu:///session define "$HOME/acc-vm-$n.xml"
done
virsh --connect qemu:///session list --all          # two domains, shut off
```

Alternatively create the VMs with the daemon itself (also exercises `vm-define`): write a `VmSpec` JSON per VM and run
`$AGENT vm-define spec.json`; the reply carries the UUID. Use this route at least once so slice (b) is proven live:

```bash
cat > acc-vm-3.json <<'JSON'
{"name":"acc-vm-3","cpus":1,"memoryMiB":512,"firmware":"BIOS","display":"VNC","video":"VGA",
 "disks":[{"path":"/home/USER/acc-vm-3.qcow2","createSizeGiB":1}]}
JSON
$AGENT vm-define acc-vm-3.json     # expect "defined" with a UUID; refuses if a fact is missing
virsh --connect qemu:///session dumpxml acc-vm-3   # libvirt accepted the generated XML
```

**Proves:** libvirt accepts the XML the daemon generates (the unit tests only parse it); `vm-define` refuses cleanly when it
should and never overwrites an existing image.

## 4. Discovery and enrollment (acceptance step 2)

```bash
$AGENT discover ROOTLESS_PODMAN
$AGENT discover LIBVIRT_QEMU_SESSION
```

Take the four full IDs (64 hex for containers, canonical UUIDs for VMs), then:

```bash
$AGENT enroll ctr-1 "Container 1" ROOTLESS_PODMAN <full-id-1>
$AGENT enroll ctr-2 "Container 2" ROOTLESS_PODMAN <full-id-2>
$AGENT enroll vm-1  "VM 1" LIBVIRT_QEMU_SESSION <uuid-1> --require SEPARATE_KERNEL
$AGENT enroll vm-2  "VM 2" LIBVIRT_QEMU_SESSION <uuid-2>
$AGENT check-inventory && $AGENT reload-inventory
$AGENT compartments                       # four entries, backend and full runtime ID each
$AGENT discover ROOTLESS_PODMAN           # no longer offers the two enrolled containers
```

**Proves:** enrollment verifies the real workload (a wrong ID is refused), the inventory is persisted atomically and reloads
without restarting, and enrolled workloads leave the picker. A fifth enrollment of the same container as another kind
(`enroll box "x" INTEGRATED_CONTAINER <full-id-1>`) must be refused ("already enrolled ... with another kind").

## 5. Four concurrent starts (acceptance step 3)

```bash
./tools/check-running-compartments.py ctr-1 ctr-2 vm-1 vm-2 --start-stopped \
  --expect-serial vm-1 "$GUEST_SERIAL_MARKER" --expect-serial vm-2 "$GUEST_SERIAL_MARKER"
```

If the script is not installed, do it by hand and time it: start all four at once, then inspect each until running.

```bash
for id in ctr-1 ctr-2 vm-1 vm-2; do
  i=$($AGENT compartments | python3 -c "import json,sys;print(next(c['runtime']['instanceId'] for c in json.load(sys.stdin) if c['id']=='$id'))")
  ( $AGENT compartment-start "$id" --instance "$i" ) &
done; wait
$AGENT compartment-statuses                # all four "running"
```

Then stop **one at a time**, wait for its stopped state (a VM only after `shutoff`), confirm the other three stay `running`,
restart it, and move to the next.

**Proves:** four workloads of two providers run and are controlled concurrently and individually; one stop never touches
another; a VM shutdown is complete only when libvirt says `shutoff`. This is the live counterpart of
`ConcurrentWorkloadsTest`, which only proves the inventory does not serialize them. **Observe:** wall time for the concurrent
start, any `unavailable` reply, and the service log (`journalctl --user -u mytop-container-agent`) for exceptions.

## 6. Partial failure (what the fakes only imitate)

While all four run, break one provider and watch the rest:

```bash
virsh --connect qemu:///session destroy acc-vm-2                         # VM disappears under the daemon
$AGENT compartment-statuses                                              # vm-2 shutoff; others unchanged
podman rm -f acc-ctr-2                                                   # container vanishes
$AGENT compartment-inspect ctr-2                                         # a clear "unavailable", not a crash
$AGENT compartment-statuses                                              # still answers for the living workloads
systemctl --user restart mytop-container-agent.service                   # the inventory survives a restart
$AGENT compartments
```

**Proves:** a missing workload degrades only its own row; the service keeps answering; persisted enrollment survives a
restart. Re-create the removed workloads before continuing.

## 7. Previews and independence (acceptance step 4)

```bash
$AGENT compartment-capabilities vm-1 <uuid-1>            # note executionId
$AGENT compartment-console vm-1 <uuid-1> --execution <executionId>
$AGENT compartment-display vm-2 <uuid-2>
$AGENT compartment-inspect ctr-1                         # while both previews run: must complete promptly
$AGENT compartment-display vm-1 11111111-2222-3333-4444-555555555555   # wrong UUID: refused before capture
```

**Proves:** serial and display previews work live on two VMs independently, the daemon rejects a mismatched UUID before
touching the VM, and a container request is not blocked by running previews.

## 8. Isolation evidence (acceptance step 5)

```bash
$AGENT compartment-capabilities vm-1 <uuid-1>     # running: SEPARATE_KERNEL effective, residual authority empty
$AGENT compartment-stop vm-1 --instance <uuid-1>  # wait for shutoff
$AGENT compartment-capabilities vm-1 <uuid-1>     # stopped: planned guarantees only
$AGENT compartment-capabilities ctr-1 <id-1>      # SHARED_HOST_KERNEL only; no effective guarantee
$AGENT set-requirements ctr-1 ROOTLESS_PODMAN <id-1> --require SEPARATE_KERNEL
$AGENT compartment-start ctr-1 --instance <id-1>  # must refuse: a container cannot provide a separate kernel
$AGENT set-requirements ctr-1 ROOTLESS_PODMAN <id-1> --remove SEPARATE_KERNEL
$AGENT unenroll vm-2 LIBVIRT_QEMU_SESSION <uuid-2> && $AGENT reload-inventory
virsh --connect qemu:///session domstate acc-vm-2  # still exists, state unchanged
```

**Proves:** planned versus effective isolation are distinguished, an unmet requirement refuses start, and unenrolling never
touches the workload. The daemon must never print an effective guarantee for the container.

## 9. Integrated container, groups, snapshots, metrics (new work)

```bash
cat > box.json <<'JSON'
{"name":"acc-box","image":"registry.fedoraproject.org/fedora-toolbox:45","pull":"MISSING","acceptUnverifiedImage":true,
 "home":"READ_ONLY","display":true,"audio":true,"gpu":"DRI"}
JSON
$AGENT image-trust registry.fedoraproject.org/fedora-toolbox:45   # what the signature policy requires
$AGENT integrated-create box.json box
$AGENT compartment-capabilities box <container-id>               # residual authority lists home, display, audio, DRI
podman inspect acc-box | grep -E 'Source|Devices|Privileged'     # the real configuration matches the report
$AGENT compartment-metrics ; $AGENT compartment-events 600
$AGENT snapshot-create ctr-1 first && $AGENT snapshot-list ctr-1 && $AGENT snapshot-delete ctr-1 first
$AGENT snapshot-create vm-1 first && $AGENT snapshot-revert vm-1 first --confirm
```

**Proves:** the evidence parsed from `podman inspect` matches what Podman really created (the main risk in
`IntegratedContainerTest`, which uses hand-written JSON); the Podman CLI accepts the create arguments; metrics and events
parse Podman's real output formats (the fields are read leniently because the format varies by version; any field that comes
back null where Podman printed a value is a parser bug to report with the raw output).

**Negotiation, on the live socket:** send a request with and without the declaration and compare.

```bash
python3 - <<'PY'
import os, socket
path = os.path.join(os.environ["XDG_RUNTIME_DIR"], "mytop-container-agent", "agent.sock")
def ask(line):
    s = socket.socket(socket.AF_UNIX); s.connect(path); s.sendall((line + "\n").encode()); return s.makefile().readline()
print("old client:", ask("compartments"))               # no integrated kind listed
print("new client:", ask("@proto=2 compartments"))      # integrated kind listed
print("hello:", ask("daemon-capabilities"))
PY
```

**Proves:** a client that does not declare protocol 2 never sees the integrated kind on the real socket.

## 10. Docker compatibility and Compose

```bash
systemctl --user enable --now podman.socket              # or: $AGENT podman-socket enable
$AGENT docker-context install && docker context use mytop-podman && docker ps
cat > compose.yaml <<'YAML'
services:
  db:  {image: registry.fedoraproject.org/fedora:45, command: [sleep, infinity]}
  web: {image: registry.fedoraproject.org/fedora:45, command: [sleep, infinity], depends_on: [db]}
YAML
docker compose -p acc up -d
$AGENT compose-projects ; $AGENT compose-enroll acc --dry-run ; $AGENT compose-enroll acc
$AGENT compartments            # acc-db then acc-web, each with group "acc"
```

**Proves:** Docker tooling works against the rootless Podman socket, labels read as expected from real Compose output, and the
start order is dependencies first. `docker context use` changes the user's Docker CLI default: do this only on the test machine.

## 11. Recording

For each section record: command, exit status, the JSON reply (or the relevant lines), and the daemon log. File the run as
a comment on #985 with the package set (RPM versions and source SHAs) it ran against. A section that passes proves only what
its **Proves** line says; do not extend it. Items still unproven after this run: four workloads on the owner's Bazzite host,
trusted window provenance through Carabiner, mediated clipboard and file transfer, rootful Podman and `qemu:///system`
(not implemented), Windows guests, VFIO and Looking Glass.

## Cleanup

Unenroll each remaining compartment with the backend and runtime ID that `$AGENT compartments` printed, then remove the
disposable workloads:

```bash
$AGENT unenroll <compartment-id> <BACKEND> <runtime-id>      # once per remaining compartment
$AGENT reload-inventory
podman rm -f acc-ctr-1 acc-ctr-2 acc-box
for n in 1 2 3; do virsh --connect qemu:///session undefine --nvram acc-vm-$n 2>/dev/null; rm -f "$HOME/acc-vm-$n.qcow2"; done
podman rmi $(podman images -q 'localhost/mytop-snapshots/*') 2>/dev/null || true
docker context rm mytop-podman 2>/dev/null || true
```
