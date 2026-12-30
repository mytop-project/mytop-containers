# Package provider transaction boundary

Rainbow's existing legacy environment manager and daemon own environment
creation/lifecycle; providers choose actual package mechanisms. This adds an
in-process, typed transaction coordinator and synthetic conformance tests.
It is **not a production install service, an enabled socket endpoint, or a
new package database**.

## Existing authority and why this is not wired to the socket

The coordinator and contract were recovered from candidate 5327628852fc9dd00bdd57b8248c6104b22ff163
onto canonical develop 049fd7e78f5393932e0492bf4e665f09582a0ff7. The earlier standalone ATL inventory
candidate 443dfcc37df802684dd425a7e5481acbb581754d is historical context only and is not
included here; current native inventory and resource-control implementations remain unchanged.

- `Compartment` and `CompartmentRuntime` already hold durable IDs and full
  Podman instance IDs/libvirt UUIDs. `RunningInventory` owns provider instances,
  borrows snapshots and checks `stillBound(id, runtime, provider)` (instance
  equality). The provider registry for real package work must use that
  authority and maintain a current activation and binding revision.
- `DesktopAuthorizer` distinguishes unprivileged and privileged operations;
  the legacy owner-only Unix socket does not give the JVM the client's PID.
  Its polkit check is an admin/confirmation guard, not proof that a caller
  originates in the host versus a container. The native replacement's
  policy-filtered hello/provider-capabilities at bb17926 has no real
  package provider or qualified caller-class adapter. Do not add a mutation
  command to either socket merely because a client requests it.
- The earlier local ATL inventory candidate was explicitly local-default, read-only and not
  complete: upstream fork skips malformed APKs. It must not authorize an
  install/delete, infer host identity, or act as a guest package provider.
  `compartment-enter` returns a shell command plan for a terminal, not an
  authoritative package service.

## Typed boundary

`engine-contract/PackageTransactions.kt` supplies the shared request/reply
types. The target binds provider ID, provider instance, installation, opaque
package/offer ID, and exact environment (logical compartment ID, full
runtime, current activation, or a verified local execution binding).
Reviewed revision is required. Local and compartment are distinct typed
variants; no ambiguous "default" destination. The trusted provider registry,
not the client's strings, resolves and proves this identity.

`PackageTransactionCoordinator` consumes the existing authority pattern
through *internal*, non-wire interfaces:
- trusted caller principal/session from the future authenticated ingress;
- current scope/operation policy, checked before preview, after preview,
  before starting, again at provider admission, and for status/cancel;
- current scope lease and provider binding revision, checked at preparation
  and re-resolved upon execution (lease must remain current);
- noninteractive, bounded confirmation verifier that consumes an actual
  user's one-use proof bound to exact principal/session/immutable plan.
  The UI must display the entire reviewed change set and obtain consent via
  an authenticated broker. There is no caller-supplied "confirmed=true".
  Until a real confirmation broker exists, there is no production mutation.

## Plan and asynchronous transaction

1. Preview only: authorized resolver obtains a provider-owned lease, asks its
   nonmutating preview for the exact request, and validates that the reviewed
   request is unchanged. Change set contains all affected package identities
   and action/data effects within one provider/installation/environment. Reject
   duplicate, oversized, empty, invalid, or cross-scope change sets. The
   opaque provider plan token stays internal. A bounded UUID plan ID,
   immutable reviewed changes, expiry, and confirmation requirement are
   returned. An incomplete plan must be refused, not silently truncated.
2. Start: ownership/session and current authority are checked. The plan is
   single-use on the owner's attempt; proof is verified against the same
   stored plan (not modified client data). All mutations, including installs,
   require actual confirmation. Review expiry limits admission, then
   operation duration is separately bounded.
3. Queue: one in-flight operation per logical environment/provider
   installation. A rebind/activation change cannot evade a reservation.
   Provider registry resolves the exact scope again, checks live binding,
   provider binding revision and current auth. The real provider must
   atomically validate expected package/offer revision, exact provider-issued
   plan token, and current scope before accepting its own transaction; it
   must call the admission guard immediately before accepting. The coordinator
   refuses to report success if the provider never invoked successful
   admission. This is a trusted-provider contract, **not** proof that an
   arbitrary provider implementation is safe. Do not wire a provider without
   verified atomic admission and conformance.
4. Status: owner/session and current read policy are checked. Each status includes the exact reviewed request (provider/installation/environment/activation/package/revision) and never a provider plan token or confirmation proof. Queued, running,
   cancel requested, confirmed succeeded/refused/failed/canceled, and
   outcome unknown are distinct. Progress is monotonic, bounded, and
   only after provider admission. A provider-confirmed failure is a failure,
   not a rollback guarantee. Cancel while queued prevents execution; running
   cancellation is only confirmed if the provider proves it. Timeout,
   transport loss or exception after possible acceptance cannot claim no
   mutation. A late positive result cannot overwrite terminal unknown.
5. Unknown reserves the logical environment/provider installation across
   provider/runtime reactivation and coordinator restart. Unknown
   statuses are not aged out to regain capacity. Real production operation
   identity, persistent status, reconciliation and scoped cancellation
   must be implemented before enabling mutations. No automatic retry.

Bounds: 2 worker threads, 4 queue entries, 32 stored plans, 64 retained
operations by default (bounded configurable ranges). Plan preview 10 seconds,
60-second review TTL, 120-second operation timeout, five-minute confirmed
terminal status retention. Provider callbacks must obey local, bounded
noninteractive policy/confirmation and preview/execute cancellation/deadline
contracts; Java interruption cannot forcibly stop arbitrary external work,
so slow noncooperative providers consume bounded workers, never cause
unbounded spawning, and may reduce availability. No retry on uncertain
side effects. Plans and statuses live in memory.

### Restart exclusion

The daemon must supply a stable, pre-created private directory on a local
filesystem supporting exclusive creation and file and directory sync. All
coordinators for the same installations must use it. Protect the directory
and its ancestors against replacement, cleanup and untrusted writers.
Changing or restoring its contents can invalidate exclusion.

Before entering RUNNING, the coordinator exclusively creates a v1 marker
and forces both file and directory to disk. Its name hashes the NUL-separated
UTF-8 environment kind, logical ID, provider ID and installation ID. Its
only content is the operation UUID. No session, proof or token is persisted.
The first definitive completion removes the marker and syncs the directory.
Creation or sync failure prevents provider execution. Lost responses, crash
and running timeout leave the marker in place. Even an empty marker blocks
reuse before provider resolution. This can conservatively block an operation
that never reached admission. A confirmed result followed by a cleanup error
is reported as unknown in memory. Filesystem calls under the coordinator
lock assume responsive local storage and may delay timers.

There is no automatic clearance or replay. A future trusted provider must
establish the outcome independently before releasing an unresolved scope.
This step supplies neither a provider receipt nor a recovery command. Markers
can accumulate across restarts and require operational monitoring.

## Dedicated app containers and actual platform integration

Offer install destination first; for a new dedicated environment, use the
existing Rainbow create/enrollment/provider lifecycle, then retrieve and
verify its exact runtime activation and policy. Creation of a container,
package installation, and deletion of a whole environment are separate
operations; never imply that uninstall deletes the environment or other
apps. A package offer identifies a provider-owned installation or intended
installation in that admitted scope. No provider claims apply merely
because an environment is visible or because a translated app runs.

For guest distro packages, a qualified guest service must expose typed
inventory/plan/transaction/reconciliation under a scoped authenticated
lease, enforce package revision and dependency effects at its native
transaction boundary, and retain actual provider transaction IDs. Discover
may run inside the guest or use an environment-specific backend; never
forward host PackageKit DBus, Flatpak system helper, package DB, credentials
or arbitrary shell/sudo. Native host and ATL package authorities are distinct
from guest providers; never fall back to host when a guest request is
unsupported. The earlier ATL local-default list was qualified only for its synthetic observation
slice; signature/file descriptor/provenance and transaction handling are
still needed before installation/removal.

A real adapter must test identity collisions, provider/environment
reassignment, shared installation aliases, revoked access, replay, expired
approval, provider/lease rebind, exact reviewed revision, partial failure,
cancel, crash/restart and durable transaction reconciliation. At present
no production provider registry, confirmation broker, package socket
handler, external mutation, or UI integration is supplied. No actual
package was installed or removed.

## Original qualification before restart exclusion (synthetic cloud fixture)

Using the pinned Kotlin 2.2.21 compiler, serialization plugin and JVM17
target from the locally cached official Maven artifacts qualified in the
ATL slice, compiled the complete engine-contract and container-agent as
separate modules. The Gradle wrapper remains unavailable; this is direct
compiler/JUnit qualification, not CI or release. Existing VmDeletion.kt
redundant Json construction warning only.

87/87 actual JUnit tests passed: 13 new PackageTransactionCoordinatorTest
cases and the 74 existing ATL/DesktopApi/DistroboxProvider/VmDeletion/
ClientNegotiation regressions. New cases exercised:
- permission denial before provider resolution; all scope, runtime, activation,
  provider instance and installation mismatch combinations;
- invalid/duplicate/cross-scope/oversized effects and reviewed revision;
- one-use exact confirmation for install and removal, wrong sessions,
  immutable preview and private token/proof-free wire round trip;
- exact provider binding rebind and authorization revocation, atomic
  provider-side stale package revision refusal, no false success without
  admission;
- real asynchronous queue/status/cancellation, bounded plans/statuses,
  expiry, timeout-after-admission unknown, no late-success overwrite,
  retained scope reservation across new runtime/activation/provider instance.

Only synthetic providers were permitted. No actual package manager, APK,
host DBus service, root command, user data, live daemon, public push, or
deployment was used. The tests qualify this state machine and its fixture
provider contract, not a future real provider's atomic implementation or
durable process-restart reconciliation.
