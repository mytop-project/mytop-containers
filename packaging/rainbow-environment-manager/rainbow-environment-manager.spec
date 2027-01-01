%global lavender_prefix /usr/lib/lavender
%global lavender_libdir %{lavender_prefix}/lib64
%global controls_datadir %{lavender_prefix}/share
%global controls_licensedir %{controls_datadir}/rainbow-environment-manager
%global controls_qmldir %{lavender_libdir}/qt6/qml/Lavender/Containers

Name:           rainbow-environment-manager
Version:        0.2.0
Release:        0.%{?build_release}%{!?build_release:1}.review%{?dist}
Summary:        Rainbow Environment Manager: containers, virtual machines and their desktop controls
License:        GPL-3.0-only
URL:            https://github.com/mytop-project/mytop-containers
Source0:        %{name}-%{version}.tar.gz

BuildRequires:  cmake
BuildRequires:  desktop-file-utils
BuildRequires:  gcc-c++
BuildRequires:  pkgconfig(Qt6Core) >= 6.4
BuildRequires:  pkgconfig(Qt6Gui)
BuildRequires:  pkgconfig(Qt6DBus)
BuildRequires:  pkgconfig(Qt6Network)
BuildRequires:  pkgconfig(Qt6Qml)
BuildRequires:  pkgconfig(Qt6Quick)
BuildRequires:  pkgconfig(Qt6QuickControls2)
BuildRequires:  pkgconfig(Qt6Test)
BuildRequires:  extra-cmake-modules
BuildRequires:  cmake(KF6CoreAddons)
BuildRequires:  cmake(KF6KCMUtils)
# Formerly lavender-containers (tracker #1016 step 5): same files, same paths, same settings.
Provides:       lavender-containers = %{version}-%{release}
Obsoletes:      lavender-containers < 0.2.0
Requires:       (rainbow-virtd >= 0.3 with rainbow-virtd < 0.4)
Requires:       rainbow-environment-tools
Requires:       (qt6-qtbase >= 6.12 with qt6-qtbase < 6.13)
Requires:       (qt6-qtdeclarative >= 6.12 with qt6-qtdeclarative < 6.13)
Requires:       qt6-qtsvg
Requires:       kf6-kcmutils
# mytop-ui's Qt side (com.oniimediaworks.rainbow.ui, tracker #1034): check boxes, combo boxes, tone colours, measures.
Requires:       (rainbow-ui >= 0.7.3 with rainbow-ui < 0.8)

%description
The Rainbow Environment Manager: the native manager window, panel applet, Settings module and Qt client for managing workloads
through the Lavender desktop's container service.

%prep
%autosetup

%build
%cmake -S lavender-containers \
    -DCMAKE_INSTALL_LIBDIR:PATH=%{lavender_libdir} \
    -DCMAKE_INSTALL_DATADIR:PATH=%{controls_datadir} \
    -DLAVENDER_BUILD_KCM:BOOL=ON \
    -DCMAKE_INSTALL_RPATH:STRING=%{lavender_libdir}
%cmake_build

%install
%cmake_install
install -Dpm 0644 LICENSE %{buildroot}%{controls_licensedir}/LICENSE

%check
desktop-file-validate %{buildroot}%{controls_datadir}/applications/mytop-containers.desktop

%files
%{_bindir}/rainbow-environment-manager
%dir %{controls_datadir}/applications
%{controls_datadir}/applications/mytop-containers.desktop
%dir %{lavender_libdir}
%{lavender_libdir}/liblavendercontainers.so
%dir %{lavender_libdir}/qt6
%dir %{lavender_libdir}/qt6/qml
%dir %{lavender_libdir}/qt6/qml/Lavender
%dir %{controls_qmldir}
%{controls_qmldir}/liblavendercontainersplugin.so
%{controls_qmldir}/qmldir
%dir %{lavender_libdir}/qt6/plugins
%dir %{lavender_libdir}/qt6/plugins/plasma
%dir %{lavender_libdir}/qt6/plugins/plasma/kcms
%dir %{lavender_libdir}/qt6/plugins/plasma/kcms/systemsettings
%{lavender_libdir}/qt6/plugins/plasma/kcms/systemsettings/kcm_lavender_containers.so
%dir %{controls_datadir}
%dir %{controls_licensedir}
%license %{controls_licensedir}/LICENSE
%dir %{controls_datadir}/plasma
%dir %{controls_datadir}/plasma/plasmoids
%{controls_datadir}/plasma/plasmoids/org.lavender.containers/
%dir %{controls_datadir}/kpackage
%dir %{controls_datadir}/kpackage/kcms
%{controls_datadir}/kpackage/kcms/kcm_lavender_containers/
