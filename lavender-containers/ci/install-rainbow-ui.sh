#!/usr/bin/env bash
# Install mytop-ui's Qt side (the QML module com.oniimediaworks.rainbow.ui, tracker #1034) into /usr for the CI jobs that
# build or run the manager's QML. The manager's package requires a range (rainbow-ui >= 0.7.2, < 0.8); CI tests against the
# lowest version in it, named in ci/rainbow-ui.ref, so a newer release in the range can only add. Fedora with Qt 6.6 or
# newer and KF6 Kirigami; run as root (the job containers are).
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
ref="${RAINBOW_UI_REF:-$(tr -d '[:space:]' < "$here/rainbow-ui.ref")}"
work="$(mktemp -d)"
dnf install -y git cmake ninja-build gcc-c++ qt6-qtbase-devel qt6-qtdeclarative-devel kf6-kirigami
git -c advice.detachedHead=false clone --quiet --depth 1 --branch "$ref" https://github.com/mytop-project/mytop-ui "$work/mytop-ui"
qmldir="$(qmake6 -query QT_INSTALL_QML 2>/dev/null || echo /usr/lib64/qt6/qml)"
cmake -S "$work/mytop-ui/qt" -B "$work/build" -G Ninja -DCMAKE_BUILD_TYPE=Release -DCMAKE_INSTALL_PREFIX=/usr \
    -DBUILD_TESTING=OFF -DRAINBOW_UI_BUILD_GALLERY=OFF -DRAINBOW_UI_QML_INSTALL_DIR="$qmldir"
cmake --build "$work/build"
cmake --install "$work/build"
test -f "$qmldir/com/oniimediaworks/rainbow/ui/qmldir"
echo "rainbow-ui $ref ($(git -C "$work/mytop-ui" rev-parse HEAD)) installed under $qmldir"
