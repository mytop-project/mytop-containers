Name:           mytop-container-agent
Version:        0.1
Release:        %{build_release}.unstable%{?dist}
Summary:        Mytop user-session container service
License:        GPL-3.0-only
URL:            https://github.com/mytop-project/mytop-containers
Source0:        mytop-container-agent.tar.gz
BuildArch:      noarch
BuildRequires:  systemd-rpm-macros
Requires:       java-headless >= 21
Requires:       podman
Requires:       systemd
Suggests:       %{name}-vm

%description
Mytop user-session lifecycle service and client for rootless Podman
containers and optional libvirt QEMU session virtual machines.

%package vm
Summary:        Optional libvirt QEMU support for the Mytop container agent
Requires:       %{name} = %{version}-%{release}
Requires:       python3
Requires:       python3-libvirt
Requires:       libvirt-client
Requires:       (libvirt-daemon-kvm or libvirt-daemon-qemu)

%description vm
Pulls in the local libvirt QEMU providers and virsh for managing virtual
machines in the Mytop user's libvirt session.

%package vm-display
Summary:        Optional view-only Wayland display for Mytop session VMs
Requires:       %{name}-vm = %{version}-%{release}
Requires:       gtk-vnc2
Requires:       gtk3
Requires:       python3-gobject

%description vm-display
Opens the live VNC display of an enrolled VM on a private libvirt socket
while the Mytop container agent confirms the selected execution.

%prep
%setup -q -n mytop-container-agent

%install
install -d %{buildroot}%{_libexecdir}/%{name} %{buildroot}%{_bindir}
cp -a bin lib %{buildroot}%dir %{_libexecdir}/%{name}
%{_libexecdir}/%{name}/bin/
%{_libexecdir}/%{name}/lib/
rm %{buildroot}%{_libexecdir}/%{name}/bin/*.bat
ln -s ../libexec/%{name}/bin/%{name} %{buildroot}%{_bindir}/%{name}
install -d %{buildroot}%{_userunitdir}
sed 's|^ExecStart=[^ ]*|ExecStart=%{_bindir}/%{name}|' \
    share/systemd/user/%{name}.service > %{buildroot}%{_userunitdir}/%{name}.service

install -m 755 share/mytop-container-agent/check-running-compartments.py \
    %{buildroot}%{_bindir}/mytop-check-running-compartments

install -d %{buildroot}%{_libexecdir}/%{name}/viewer
install -m 755 share/mytop-container-agent/view-compartment.py \
    %{buildroot}%{_libexecdir}/%{name}/viewer/view-compartment.py
install -m 644 share/mytop-container-agent/view-compartment-graphics.py \
    %{buildroot}%{_libexecdir}/%{name}/viewer/view-compartment-graphics.py
ln -s ../libexec/%{name}/viewer/view-compartment.py %{buildroot}%{_bindir}/mytop-view-compartment

%check
test -x %{buildroot}%{_bindir}/%{name}
test -x %{buildroot}%{_bindir}/mytop-check-running-compartments
test -x %{buildroot}%{_bindir}/mytop-view-compartment
grep -Fx 'ExecStart=%{_bindir}/%{name} --listen %%t/mytop-container-agent/agent.sock' \
    %{buildroot}%{_userunitdir}/%{name}.service
grep -Fx 'RuntimeDirectory=mytop-container-agent' %{buildroot}%{_userunitdir}/%{name}.service
grep -Fx 'RuntimeDirectoryMode=0700' %{buildroot}%{_userunitdir}/%{name}.service

%files
%license LICENSE
%{_bindir}/%{name}
%{_libexecdir}/%{name}/
%{_userunitdir}/%{name}.service

%files vm
%license LICENSE
%{_bindir}/mytop-check-running-compartments


%files vm-display
%license LICENSE
%{_bindir}/mytop-view-compartment
%{_libexecdir}/%{name}/viewer/
