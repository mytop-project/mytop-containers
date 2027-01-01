# Installed manager acceptance

Use a new branch from the intended develop revision. Apply the exported patch
with git am, then push the candidate only. For example, from a clean checkout

    git switch -c candidate/rainbow-atspi-6b008012 origin/develop
    git am /path/to/rainbow-acceptance.patch
    git push origin HEAD
    gh run list --workflow rainbow-acceptance.yml --commit "$(git rev-parse HEAD)"

For subsequent UI changes use a fresh candidate/rainbow-atspi-* branch and
cherry-pick the test commit. The push trigger works before this workflow
exists on the default branch. No release or product jobs are required.

Each Fedora job installs the CMake output, checks dynamic Qt linkage and
launches the desktop ID through GIO in an isolated X11 session. Only use
the disposable hosted container. No host sockets, credentials or devices.
The desktop binary and KDE palette are real. All inventory, capabilities
errors and rejected actions come from a temporary Unix socket. PATH guards
detect accidental shell-outs to common tools, not absolute paths.

Compare evidence/revision to the Actions head SHA. Review checks.jsonl,
mock.log, screenshots and matching AT-SPI JSON together. Missing evidence
or a setup failure means the scenario is unverified. Both jobs collect
assertion failures before exiting. A second persistent window should fail
the handoff assertion. Theme changes must affect the same running window.

The current provider checks cover the three entries present in the client.
The probe does not validate real providers, other scopes, future providers,
all isolation semantics, or completion of enrollment, review, clone, backup
and dependency-sensitive deletion. Page navigation checks do not certify
page functionality. Inspect screenshots for clipping and contrast.
