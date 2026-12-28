# Rainbow resource lifecycle policy

A phone still pays for native application processes, runtimes, GPU buffers,
background activity and service dependencies. Isolation and resource management
are independent: the first limits authority; the second controls contention
and process lifetime. Keep one workload manager that accepts visibility hints
from Carabiner and presents information to Lavender, Lilac and OniiDroid. It
must not replace a provider, systemd, or the compositor's rendering policy.

## First slice: policy preview

The existing Kotlin `rainbow-virtd` now has a separate, owner-authenticated
socket command and CLI for hypothetical scenarios:

    rainbow-virtd resource-policy-preview CONTAINER HIDDEN MANAGED ELEVATED CRITICAL

Fields, all uppercase enum tokens:

- Workload: NATIVE_PROCESS, CONTAINER, VIRTUAL_MACHINE, SYSTEM_SERVICE.
- Visibility: FOREGROUND, HIDDEN, UNKNOWN.
- Background policy: UNMANAGED, MANAGED, KEEP_ACTIVE.
- CPU pressure and memory pressure, independently: NORMAL, ELEVATED, CRITICAL,
  UNKNOWN.

The separate response has type `preview`, echoes the scenario, carries
`mode=PREVIEW_ONLY`, a stable reason and zero or more recommendation codes.
There is no runtime identity, numeric budget, cgroup path, PID, unit name or
provider invocation on this interface. Its data is synthetic, not observed
host state or authorization. An older daemon has no such handler; that is
unsupported, not consent. Existing request and reply shapes are unchanged.

Foreground, missing visibility, no opt-in, and explicit background keep-alive
do not receive restrictive recommendations. Hidden, managed workloads can be
considered for a lower relative CPU weight when CPU is strained and
cooperative memory trimming when memory is strained. Neither recommendation
is an instruction to freeze or terminate. Missing pressure data remains
UNKNOWN; one known pressure domain can inform its own recommendation only.
System services always require separate authority, regardless of visibility.
The contract includes native processes and system services as scenario
classes without falsely advertising their provider support.

## Read-only observations

`rainbow-virtd resource-observations` returns a separate typed report with
scope `CURRENT_DAEMON_CGROUP_AGGREGATE` and authority `READ_ONLY`. The client
cannot supply a PID, unit, runtime ID, cgroup or filesystem path. The daemon
derives its current cgroup from its own kernel membership and mountinfo,
accepts only a canonical cgroup v2 filesystem directory, checks identity and
membership around the bounded reads, and refuses traversal or missing
membership rather than falling back to an ancestor. The cgroup may include
the daemon's peers and descendants, so this is aggregate accounting, not
per-daemon resource use or proof of a separate workload.

Each reading independently carries OBSERVED (typed value), UNAVAILABLE
(reason), or UNSUPPORTED (counter or cgroup v2 not exposed). CPU cumulative
microseconds and throttling counters, memory.current bytes, memory.events
counters, and CPU/memory/I/O PSI percentages and cumulative microseconds
remain separate. Optional missing fields are null. Unknown or malformed
counters are never substituted with zero, and an observed zero remains
zero. A change of cgroup membership or identity invalidates the batch.
The current report makes no claim of controller delegation/writability and
is not fed into an automatic policy executor.

The current-daemon aggregate does not establish any individual workload
scope. Use the separate enrolled-workload command below for an identified
container; never use the daemon aggregate as a per-workload policy signal.

## Execution-bound Podman observations

`rainbow-virtd compartment-resource-observations COMPARTMENT_ID` accepts
only a visible enrolled compartment ID, not a PID, cgroup path, systemd unit,
container ID, or arbitrary command. The dedicated socket operation uses the
existing owner authentication, protocol visibility, inventory snapshot and
bounded provider slots. An older daemon or provider may not support this
operation; do not fall back to an arbitrary cgroup. The regular lifecycle
inspection format is unchanged.

For enrolled `ROOTLESS_PODMAN` workloads the internal provider inspection returns
the full enrolled ID, active state, init PID, provider start timestamp and
provider-reported cgroup. The current execution token includes the kernel
boot ID and PID start ticks. The cgroup must be a dedicated scope named by
the full container ID, the init's actual cgroup membership must be that
scope or an exact descendant, and the daemon must not be inside it. A
canonical cgroup v2 filesystem directory is resolved from the kernel
mountinfo (no ancestor or alias guessing). The private PID/path are never
serialized. The provider execution, inventory snapshot, membership and
directory identity are rechecked around the counter batch; a restart, move,
missing evidence, unrecognized scope, changed enrollment or provider failure
discards the readings. This is a point-in-time read-only observation, not an
atomic control/delegation guarantee.

A successful binding returns `bound-readings`, the compartment ID, opaque
execution token, and a report with scope `ENROLLED_PODMAN_CGROUP_AGGREGATE`
and authority `READ_ONLY`. Missing counters retain individual reasons.
A shared scope, vanished or stopped runtime, integrated container, VM, native
process, system service or unverified provider is unavailable rather than an idle zero.
The aggregate may include descendants; it does not establish exclusive
membership or per-application consumption. No control files are opened for
writing; no CPU weight, quota, memory limit, freeze or termination can be
requested here.

## Explicit persistent CPU shares

The existing local rootless Podman provider can change the relative CPU share
configuration of a **running, enrolled ROOTLESS_PODMAN container** after the owner explicitly
approves persistence. This is a manual workload configuration action, not a
visibility-triggered policy, CPU quota, or promise of absolute CPU time.

    rainbow-virtd compartment-cpu-plan COMPARTMENT_ID 512
    rainbow-virtd compartment-cpu-apply COMPARTMENT_ID 512 TOKEN CONFIRM_PERSISTENT_CPU_SHARES

The plan displays the exact enrolled runtime ID, execution ID, current
configured CPU shares and observed kernel weight, requested value, and
`PERSISTS_ACROSS_RESTART`. Available settings are 128, 256, 512, 1024, 2048,
4096. A provider-configured 0 represents its default, not a zero CPU budget.
An equivalent setting is rejected without mutation. Plans are in-memory,
limited in number, single-use, expire after 120 seconds and are invalidated
by an inventory or execution change. The caller must send the exact plan
token, compartment and value with the explicit persistence confirmation.
The result's approval ID is a token fingerprint for correlation, not the
spent token. This records exact intent on the owner-authenticated socket;
it does not authenticate a separate human or provide a durable audit log.

The resource operation holds the existing per-runtime provider lock,
revalidates provider identity, current cgroup scope, baseline shares/weight
and inventory before invoking only `podman container update --cpu-shares`
with the exact full container ID. Readback requires the same execution and
enrollment, exact configured value, and a real kernel weight change in the
expected direction. Controller files are only read by the daemon. Unsupported
providers or missing evidence cannot make a plan. Before mutation a stale
approval is rejected. Once the provider update is issued, timeout, provider
error, changed execution, mismatching readback or lost confirmation means
`unknown`: persistence may already have changed; inspect again, never blindly
retry or automatically roll back. The CLI exit status is 2 for a rejection
and 3 for a returned unknown outcome.

Podman updates durable configuration ([Podman 6.2.1 update documentation](https://docs.podman.io/en/v6.2.1/markdown/podman-update.1.html)).
Its public update operation has no atomic expected-execution compare-and-set.
The before/after execution fence detects but cannot exclude an outside
stop/start race during the operation. Owner approval explicitly authorizes
this durable container's persistent share change; execution token equality
is still required before the call and for a positive acknowledgement. An
execution-only limit or automatic adaptive background weight remains
unsupported until a provider can supply the required atomic authority and
safe lifecycle restoration. No service, VM, native app or quota mutation is
implemented by the CPU-share operation. Integrated containers use a different
provider adapter and are not admitted for this operation.

## Explicit persistent memory-cap increases

A separate owner-authenticated transaction can **raise an existing finite
hard memory limit** on a running, enrolled `ROOTLESS_PODMAN` container. It
uses the same one-use 120-second approval mechanism, but an action-specific
token and explicit persistence acknowledgement:

    rainbow-virtd compartment-memory-plan COMPARTMENT_ID 192
    rainbow-virtd compartment-memory-apply COMPARTMENT_ID 192 TOKEN CONFIRM_PERSISTENT_MEMORY_INCREASE

The requested value is whole MiB, 64–65536. This changes a cap, not a host
memory allocation or guarantee of free RAM. Lowering any running-workload
hard cap or converting unlimited to limited is refused: even an apparently
safe sampled margin does not prove memory use will not spike and an imposed
cap could kill an application. A future reduction needs separately qualified
quiesced/stopped-workload handling. Current usage is sampled again before
mutation; a target at or below it is refused. Existing finite limits,
active execution, exact inventory and current scope identity must be proven.

The plan exposes both the old and requested memory limit, current consumption,
the provider's combined memory+swap limit, and the independently observed
swap-only limit. [Podman update](https://docs.podman.io/en/v6.2.1/markdown/podman-update.1.html)
takes the combined value when setting memory and swap. For a qualified
finite positive swap ceiling the target explicitly computes
`new memory cap + unchanged swap-only cap`. For example, a 128 MiB memory
limit and 256 MiB combined memory+swap limit have a 128 MiB swap ceiling.
Raising memory to 192 MiB requires a visible combined limit of 320 MiB, not
a hidden change to the 128 MiB swap-only ceiling. Unknown, default, zero,
unlimited or inconsistent swap limits are refused in this first slice.

The daemon requires exact matching finite `memory.max` and
`memory.swap.max` at the provider's full-ID scope **and** the kernel-identified
init subgroup. The provider receives only the approved memory and combined
values with the full enrolled ID; the daemon does not write kernel files.
The same execution and baseline limits are checked before mutation; dynamic
usage is observed, not forced to match the preview. Readback checks both
configured values and both kernel groups exactly, with the original swap
ceiling preserved. Approval and result share a fingerprint. After issuing
the update, a lost acknowledgement, restart/rebinding, unexpected readback,
or current usage above the new cap returns `unknown`, not success. No retry
or rollback is attempted. This is a persistent approved durable-container
operation, not an atomic per-execution compare-and-set; external lifecycle
races may still leave a persistent change with an unknown outcome.

Only the normal rootless provider is admitted. This path does not implement
memory pressure adaptation, memory.high throttling, reductions, swap
adjustment, VM or service limits, or a claim that other workloads cannot be
affected by greater memory consumption in the approved container.

## Follow-up enforcement stages

1. Current-daemon and execution-bound Podman read-only observations are available.
   Expand verified observation to other providers and establish actual controller delegation evidence.
   Pressure thresholds and dwell times must be explicit policy with hysteresis,
   not permanent magic numbers. Missing evidence means no control change.
2. Bind native applications and additional managed user workloads to a verified
   execution under the user manager at spawn or enrollment. Do not infer
   management authority from a window title, PID alone, or a cgroup pathname
   supplied by a client. Where systemd owns scopes or services, use its
   authenticated provider/control interfaces. Podman/VM provider limits must
   be written through their respective APIs, not their private cgroup files.
3. The manual Podman persistent-share path is separate from adaptive policy.
   Reserve the foreground budget, then consider relative CPU weights on
   eligible background work. Capability-check controller delegation,
   verify execution identity immediately before applying, and read values
   back. Record what changed and restore on policy transition, restart or
   unmanage. An unsuccessful update is not an applied policy.
4. Provide opt-in background allowances for calls, alarms, notifications,
   active audio, synchronization, downloads and user-requested work. Use
   verified leases with expiry where appropriate. Visibility loss never means
   a safe point. Prefer explicit cooperation for state saving and trimming.
   Freeze must be a separately authorized provider capability and opt-in,
   with bounded thaw latency and explicit recovery; it does not free RAM.
   Do not automatically terminate or freeze arbitrary services.
5. System-wide services remain outside the session daemon's authority.
   Introduce explicitly admitted service definitions and an independently
   authenticated privileged provider (e.g. systemd system-manager API with
   narrowly scoped authorization). No service-name guesses, shell-based
   privileged commands, or automatic changes to boot, telephony, networking
   or other system-critical services. Native desktop/mobile users may choose
   profiles, but neither UI nor Carabiner owns these provider decisions.
6. Port the same contract and matrix to rainbow-virt-daemon before switching
   desktop/mobile to its native runtime. Current native daemon is still at
   the discovery stage; do not advertise an enforcement capability until
   the native provider is implemented and qualified.

## Qualification

The agent JUnit suite checks all 576 policy combinations plus counter parsing,
wire round trips, stale execution/PID, membership changes, inventory replacement
and unsupported scope/command refusal. The installed-service smoke
(`tools/test-resource-policy.py`) runs a private temporary daemon and compares
available aggregate counters with independently sampled kernel values.

For machines with rootless Podman and cgroup v2, explicitly run
`python3 tools/test-enrolled-podman-resources.py PATH_TO_INSTALLED_AGENT --image LOCAL_TEST_IMAGE`.
It uses one disposable, no-network fixture from an already-local image;
verifies independent CPU/memory readings, stopped refusal and a new execution
token after restarting the same fixture; and removes only its own container.
It does not pull images or change resource-controller settings by default.
With explicit `--exercise-persistent-cpu` and/or
`--exercise-persistent-memory` it additionally performs the approved changes
on that same disposable fixture, verifies actual kernel and provider readback
(including independent memory/swap maxima at the init and scope), confirms
restart persistence, and rejects replay, reductions and stale execution approval.
