#!/bin/sh
set -eu
cd "$(dirname "$0")"
fixture=$(mktemp -d)
trap 'rm -rf "$fixture"' EXIT
mkdir "$fixture/shims" "$fixture/home"
make install DESTDIR="$fixture/install"
test -s "$fixture/install/usr/share/icons/hicolor/scalable/apps/rainbow-environment-manager.svg"
entry="$fixture/install/usr/share/applications/mytop-containers.desktop"
grep -Fx 'Icon=rainbow-environment-manager' "$entry"
cat > "$fixture/shims/rainbow-virtd" <<'SH'
#!/bin/sh
case "$1" in
  --help) printf '%s\n' 'compartment-inspect' 'enroll ID NAME BACKEND INSTANCE' ;;
  compartments) printf '[]\n' ;;
  *) exit 2 ;;
esac
SH
cat > "$fixture/shims/kdialog" <<'SH'
#!/bin/sh
printf '%s\n' "$@" >> "$TEST_LOG"
if [ "$3" = --menu ] && [ ! -e "$TEST_SELECTED" ]; then
    touch "$TEST_SELECTED"
    printf '%s\n' help
elif [ "$3" != --msgbox ]; then
    exit 1
fi
SH
chmod +x "$fixture/shims/"*
export HOME="$fixture/home" PATH="$fixture/shims:$PATH" TEST_LOG="$fixture/log" TEST_SELECTED="$fixture/selected"
exec_path=$(sed -n 's/^Exec="\(.*\)"$/\1/p' "$entry")
"$fixture/install$exec_path"
grep -Fx 'Rainbow Environment Manager' "$TEST_LOG"
grep -Fx 'Add an existing environment' "$TEST_LOG"
grep -Fx 'What can I add?' "$TEST_LOG"
grep -F 'It does not create new containers or virtual machines.' "$TEST_LOG"
grep -F 'qemu:///session' "$TEST_LOG"
