# Changelog

## Unreleased

- `engine-contract` and `container-agent`: recover the typed package-provider transaction boundary and durable reservations for unresolved synthetic operations. No live package-provider service or mutation socket is enabled.

- `engine-contract`: extract the typed request, port, and restart-policy models from Droidtop.
- `engine-contract`: share managed folder and guest path translation across the CLI and APIs.
- `engine-contract`: share kernel feature snapshots and Linux procfs and cgroup parsing.
- `engine-contract`: share Docker and Podman option syntax and classify observed kernel prerequisites.
- `container-agent`: serve read-only Linux engine observations over a private same-user Unix socket.
- `container-agent info SOCKET`: query observations with the built-in client and verify the server's peer credentials.
- `container-agent`: report controllers from the agent's current unified cgroup.
- `engine-contract`: expose the container agent's typed info replies to consumers.
- `container-agent`: expose the authenticated Linux info query as a Kotlin function.
- `container-agent info`: use the standard systemd user service socket when no path is supplied.

## 0.1.0

- `arch`: a container's architecture (arm64, x86_64, x86) and the translator its foreign programs run through
  (FEX or Box64), with the default choice and the settings lines a container keeps them in (mytop-project/tracker#962).

- The repository, holding the OCI image layout, the libpod API and Desktop mode's container stack.
