Name:           mytop-container-agent
Version:        0.1
Release:        %{build_release}.unstable%{?dist}
Summary:        Mytop user-session container service
License:        GPL-3.0-only
URL:            https://github.com/mytop-project/mytop-containers
Source0:        mytop-container-agent.tar.gz
BuildArch:      noarch
BuildRequires:  systemd-rpm-macros
Requires:       java-21-openjdk-headless
Requires:       podman
Requires:       systemd

%description
Mytop's local container lifecycle service and client for rootless Podman.

%prep
%setup -q -n mytop-container-agent

%install
install -d %{buildroot}%{_libexecdir}/%{name} %{buildroot}%{_bindir}
cp -a bin lib %{buildroot}%{_libexecdir}/%{name}/
rm %{buildroot}%{_libexecdir}/%{name}/bin/*.bat
ln -s ../libexec/%{name}/bin/%{name} %{buildroot}%{_bindir}/%{name}
install -d %{buildroot}%{_userunitdir}
sed 's|^ExecStart=[^ ]*|ExecStart=%{_bindir}/%{name}|' \
    share/systemd/user/%{name}.service > %{buildroot}%{_userunitdir}/%{name}.service

%files
%license LICENSE
%{_bindir}/%{name}
%{_libexecdir}/%{name}/
%{_userunitdir}/%{name}.service
