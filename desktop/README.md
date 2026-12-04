# Mytop Containers desktop launcher

The `mytop-container-tools` package installs this launcher. It was moved here from the OniiDroid repository (`desktop-linux/`) on 2026-12-03. `make install` in this directory installs `mytop-containers` and its menu entry.

**Mytop Containers** lists the configured workloads by name and compartment
ID. With a compatible agent, the list shows a status snapshot for all
workloads and offers **Refresh workload list**. A workload whose provider
does not report its state shows **Status unavailable**. Select one to
inspect it again and request start or stop.
A VM stop requests graceful shutdown. Refresh to see when it finishes.
With a compatible agent, **Pause** is available while a container or VM
is running. **Resume** is available for paused containers and paused or
suspended VMs. The agent checks the selected runtime and
its required isolation before resuming it.
For a running libvirt VM with an available serial console, select
**Sample serial output…** to view a short, read-only sample. The action
requires an agent that supports `compartment-console [SOCKET] ID UUID`.
**Open live display (view only)…** uses the VM package's viewer when
GTK-VNC support is installed and the agent verifies the current VM
execution. It requires an enrolled VM with one VNC display.
**Open live serial output (view only)…** shows a continuous plain-text
serial feed from a running VM with a safe libvirt serial console.
**Capture display snapshot…** shows the primary display of a running or paused VM
with an agent that supports `compartment-display [SOCKET] ID UUID`.
When the installed client advertises execution checks, the menu confirms
the running VM with the service before either preview. If the VM changed
or the service cannot confirm it, refresh the workload and retry.
With an agent that supports `compartment-capabilities`, **View isolation
details** shows verified guarantees, known remaining authority, and any
requirements that are still unmet. For a stopped VM, compatible agents
also report guarantees supported by its startup configuration and known
access such as a filesystem shared directly with the host.

Install KDialog, jq, and a Mytop container agent that supports
`compartments` and the `compartment-*` lifecycle commands. Agents with
default inventory support read `mytop/compartments.json` from the user
configuration directory. Set `MYTOP_COMPARTMENTS_FILE` in the user
service to use a different absolute path or to configure an older agent.
Apply inventory changes with **Reload service inventory** when the agent
supports live reload. The service keeps its last valid inventory if a
reload fails. Older agents need a restart after the file changes.
If workloads cannot be loaded, the launcher can start the service.
Both screens can check the local inventory with a compatible agent. The check uses the desktop
environment. A path override set only in the service may select a different
file. Migrate
any existing `MYTOP_PODMAN_CONTAINER_ID` setting to a `ROOTLESS_PODMAN`
entry in that inventory. The agent configuration lives in
[mytop-containers](https://github.com/mytop-project/mytop-containers#linux-container-agent).
With a compatible agent, choose **Enroll an existing workload** to add
a rootless Podman container or libvirt session VM by its full runtime ID.
An agent with discovery support can list the available workloads for you
to select. You can also enter the full ID manually.
The desktop can restart the user service after saving the enrollment.
Choose **Remove from inventory** to remove only the selected enrollment.
The container or VM stays in its current state.

Refresh the selected workload before retrying an unconfirmed operation.
For details, run `journalctl --user -u mytop-container-agent.service`.
