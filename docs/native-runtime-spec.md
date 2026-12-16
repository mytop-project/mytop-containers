# Native runtime for the container and virtual machine daemon

Status: draft for review. Nothing in this document is built yet.

## Why

`rainbow-virtd` is Kotlin on the JVM (`container-agent`, `engine-contract`, `arch`). Desktop Linux has no JVM
by design, and OniiDroid needs the same logic on Android without Qt. The daemon and the create model move to
native code so one runtime serves Lavender, Lilac and OniiDroid, each with its own presentation.

## Language rules

- Standard C (C11) is the default. No C++ in the daemon core.
- Rust for security-sensitive code: image trust and signature checks, parsing anything that arrives from outside
  (image metadata, specs, enrollment data, libvirt XML we did not write), and isolation checks.
- C and Rust meet through a small C ABI, one header per Rust component.
- The Qt manager stays C++/QML. Android's UI stays Compose. Neither holds create rules.
- Builds and tests run in CI only. No local builds.

## What stays the same

The Unix socket protocol the Qt client speaks today. The manager must keep working while the daemon behind it is
replaced. Operations present in the Kotlin daemon:

- Desktop: `desktop-capabilities`, `desktop-snapshot`, `desktop-isolation`, `desktop-validate`. `desktop-system-vm` and
  `desktop-rootful-container` are declared and refused.
- Workloads: `compartments`, `compartment-statuses`, `-inspect`, `-start`, `-stop`, `-pause`, `-resume`, `-metrics`,
  `-events`, `-console`, `-display`, `-capabilities`, `-execution-current`.
- Create and manage: `integrated-create`, `integrated-adopt`, `integrated-quadlet`, `vm-define`, `vm-delete`,
  `enroll`, `discover`, `enrolled-keys`, `host-capabilities`, `host-filesystem`, `host-passthrough`.

## The create model moves into the runtime

Request types (`IntegratedSpec`, `VmSpec`), validation, which options each provider offers, defaults and the
Light/Standard/Heavy presets are decided by the runtime, not by each UI. A new operation returns them:

- `create-options`: for a provider, the steps, the options per step, defaults, presets, and why anything is unavailable.
- `desktop-validate` keeps checking a full spec and returns problems in plain words.

The Qt stepper and the Compose screens only render what `create-options` returns. Today these rules live in
`CreateContainerForm.qml`, `CreateVmForm.qml` and `ContainersController`; they move out of those.

## Build progress

The runtime reports build stages as events on the existing event stream (`compartment-events`): stage name,
state, and a log line. The manager's single progress bar plus last line is the fallback for a runtime that does
not report stages.

## Replacement order

Each step is one commit set that passes CI, with the Kotlin daemon still the default until the step is proven.

1. Read-only: `desktop-capabilities`, `desktop-snapshot`, `compartments`, `compartment-statuses`, `host-capabilities`.
2. Validation and the new `create-options` (this is where the create model leaves QML).
3. Isolation and image trust (Rust).
4. Lifecycle: start, stop, pause, resume, metrics, events.
5. Create, define, delete and enroll (real side effects, so last).
6. Remove the JVM from the Fedora package.

A conformance suite replays recorded socket exchanges against both daemons so each step is checked against the
Kotlin behavior until the Kotlin one is removed.

## Android

Android has no KVM. It uses Onii Rainbow's container manager, built with the NDK from the same C core. Where
Android lacks a provider, `create-options` omits that provider; the UI never shows a disabled choice. The earlier
`rainbow-virtd` / `virtd-vm` split was modelled on the Android one and has not been reconciled with it; that
reconciliation is a separate, later piece of work.

## Open questions

1. Where the C and Rust code lives: a new repository, or beside the Kotlin daemon until it is removed.
2. Whether OniiDroid's runtime (also Kotlin today) is replaced by the same core or adapts it.
3. How the Rust components are packaged for Fedora and for the NDK.
