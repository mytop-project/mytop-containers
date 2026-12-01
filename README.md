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

- **Platform-neutral:** no Android-only code; an Android adapter, where one is needed, is a separate, marked module.
  The programs also target mobile Linux.
- **Replace in place:** code moves here in the change that deletes the copy it replaces in a program.
- Licence: GPL-3.0 (see `LICENSE`).

## Linux container agent

`container-agent` is an early user-session service. With Java 17 and a user-owned
`XDG_RUNTIME_DIR` set to mode 0700, run `./gradlew :container-agent:installDist` and start
`container-agent/build/install/mytop-container-agent/bin/mytop-container-agent` as the session user.
The process prints the path of its private Unix socket. The listener accepts peers with the same user
identity as the service directory, as reported by the kernel.

Use the same executable as the client. With the path printed by the service in `socket`:

```sh
container-agent/build/install/mytop-container-agent/bin/mytop-container-agent info "$socket"
```

The client checks socket ownership, directory permissions, and the connected peer's kernel user
identity before sending a request. This authenticates the OS account. The client prints one JSON
line on success, exits with status 2 for an unavailable observation, and exits with status 1
for bad input or a connection or protocol error.

The request is one line containing `info`. An `info` reply includes the boot's observable namespaces and
filesystems, whether controllers could be read for the agent's current cgroup, and their names when available. Its execution
identity probe fields are null because this command performs no trial operations. Missing procfs
information produces an `unavailable` reply. Workload execution requires a Linux backend and a
per-request authorization boundary.

Kotlin consumers can decode replies using `EngineInfoReply` from `engine-contract`.
On Linux, consumers that depend on `container-agent` can call
`queryLinuxEngineInfo(socket)` to authenticate the endpoint and receive the
typed reply without launching a subprocess.
