Name:           rainbow-virtd
Version:        0.2
Release:        %{build_release}.unstable%{?dist}
Summary:        Onii Rainbow virtualization daemon (containers and virtual machines)
License:        GPL-3.0-only
URL:            https://github.com/mytop-project/mytop-containers
Source0:        rainbow-virtd.tar.gz
BuildArch:      noarch
BuildRequires:  systemd-rpm-macros
Requires:       java-headless >= 21
Requires:       podman
Requires:       systemd
Suggests:       %{name}-vm
# Renamed from mytop-container-agent (2026-12). The old command, user unit and socket path stay as links for one release.
Provides:       mytop-container-agent = %{version}-%{release}
Obsoletes:      mytop-container-agent < 0.2

%description
Onii Rainbow user-session daemon and client for environments: rootless
Podman containers and, optionally, libvirt QEMU session virtual machines.
Formerly mytop-container-agent.

%package vm
Summary:        Optional libvirt QEMU support for rainbow-virtd
Provides:       mytop-container-agent-vm = %{version}-%{release}
Obsoletes:      mytop-container-agent-vm < 0.2
Requires:       %{name} = %{version}-%{release}
Requires:       python3
Requires:       python3-libvirt
Requires:       libvirt-client
Requires:       (libvirt-daemon-kvm or libvirt-daemon-qemu)
# The private viewer (mytop-view-compartment) is a GTK 3 program written against GObject Introspection, and the planner's
# default display is SPICE, so these are needed with weak dependencies off (dnf --setopt=install_weak_deps=False):
# spice-gtk3 ships the SpiceClientGtk 3.0 typelib and pulls spice-glib for SpiceClientGLib 2.0, which the viewer's
# SPICE audio (playback, and the opt-in microphone record channel) also goes through.
Requires:       gtk3
Requires:       python3-gobject
Requires:       spice-gtk3
# Shared folders and the home share are virtiofs; the agent looks for the daemon at /usr/libexec/virtiofsd and refuses a VM
# that asks for a share without it.
Requires:       virtiofsd
# VNC displays are the alternative a person must pick; viewing them needs gtk-vnc2, which is not needed for SPICE.
Recommends:     gtk-vnc2

%description vm
Pulls in the local libvirt QEMU providers and virsh for managing virtual
machines in the user's libvirt session.

%prep
%setup -q -n rainbow-virtd

%install
install -d %{buildroot}%{_libexecdir}/%{name} %{buildroot}%{_bindir}
cp -a bin lib %{buildroot}%{_libexecdir}/%{name}/
rm %{buildroot}%{_libexecdir}/%{name}/bin/*.bat
ln -s ../libexec/%{name}/bin/%{name} %{buildroot}%{_bindir}/%{name}
# Pre-rename compatibility, one release.
ln -s %{name} %{buildroot}%{_bindir}/mytop-container-agent
install -d %{buildroot}%{_userunitdir}
sed 's|^ExecStart=[^ ]*|ExecStart=%{_bindir}/%{name}|' \
    share/systemd/user/%{name}.service > %{buildroot}%{_userunitdir}/%{name}.service
# A user's old `systemctl --user enable` link points at the old unit name; as an alias it starts the new unit.
ln -s %{name}.service %{buildroot}%{_userunitdir}/mytop-container-agent.service

install -m 755 share/rainbow-virtd/check-running-compartments.py \
    %{buildroot}%{_bindir}/mytop-check-running-compartments

install -d %{buildroot}%{_libexecdir}/%{name}/viewer
install -m 755 share/rainbow-virtd/view-compartment.py \
    %{buildroot}%{_libexecdir}/%{name}/viewer/view-compartment.py
install -m 644 share/rainbow-virtd/view-compartment-graphics.py \
    %{buildroot}%{_libexecdir}/%{name}/viewer/view-compartment-graphics.py
ln -s ../libexec/%{name}/viewer/view-compartment.py %{buildroot}%{_bindir}/mytop-view-compartment

%check
test -x %{buildroot}%{_bindir}/%{name}
test -x %{buildroot}%{_bindir}/mytop-check-running-compartments
test -x %{buildroot}%{_bindir}/mytop-view-compartment
grep -Fx 'ExecStart=%{_bindir}/%{name} --listen %%t/rainbow-virtd/agent.sock' \
    %{buildroot}%{_userunitdir}/%{name}.service
grep -Fx 'RuntimeDirectory=rainbow-virtd mytop-container-agent' %{buildroot}%{_userunitdir}/%{name}.service
grep -Fx 'RuntimeDirectoryMode=0700' %{buildroot}%{_userunitdir}/%{name}.service

%post
%systemd_user_post %{name}.service
# On upgrade the OLD package's %postun runs, not ours, so builds that shipped
# without %postun are bridged here: mark the unit from the new RPM so running
# agents restart at transaction end instead of keeping the replaced jars loaded.
if [ "$1" -gt 1 ] && [ -x "%{_systemd_util_dir}/systemd-update-helper" ]; then
    %{_systemd_util_dir}/systemd-update-helper mark-restart-user-units %{name}.service || :
fi

%preun
%systemd_user_preun %{name}.service

# A package that obsoletes the old name restarts nothing by itself: the old package's uninstall scriptlet stops
# mytop-container-agent.service, so mark the new unit (an old enable link resolves to it through the alias above).
%triggerpostun -- mytop-container-agent < 0.2
if [ -x "%{_systemd_util_dir}/systemd-update-helper" ]; then
    %{_systemd_util_dir}/systemd-update-helper mark-restart-user-units %{name}.service || :
fi

%postun
# Upgrade ($1 >= 1): mark the user unit for restart at the end of the
# transaction (systemd's file trigger restarts it for every logged-in user).
%systemd_user_postun_with_restart %{name}.service

%files
%license LICENSE
%{_bindir}/%{name}
%dir %{_libexecdir}/%{name}
%{_libexecdir}/%{name}/bin/
%{_libexecdir}/%{name}/lib/
%{_userunitdir}/%{name}.service
%{_bindir}/mytop-container-agent
%{_userunitdir}/mytop-container-agent.service

%files vm
%license LICENSE
%{_bindir}/mytop-check-running-compartments
%{_bindir}/mytop-view-compartment
%{_libexecdir}/%{name}/viewer/
