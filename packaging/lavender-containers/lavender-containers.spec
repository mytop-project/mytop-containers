%global lavender_prefix /usr/lib/lavender
%global lavender_libdir %{lavender_prefix}/lib64
%global controls_datadir %{lavender_prefix}/share
%global controls_licensedir %{controls_datadir}/lavender-containers
%global controls_qmldir %{lavender_libdir}/qt6/qml/Lavender/Containers

# The build links against whatever Qt the builder has, and RPM turns that into a hard
# libQt6*.so.6(Qt_6.NN) requirement on the same minor release. The code needs only Qt 6.4 API
# (CMake asks for 6.4) and builds unchanged on 6.11, so drop the per-minor symbol-version
# requirements and state the supported floor explicitly instead. Plain Qt_6 and any _PRIVATE_API requirement stay, since those are real ABI pins.
%global __requires_exclude ^libQt6[A-Za-z0-9]+\\.so\\.6\\(Qt_6\\.[0-9]+\\)\\(64bit\\)$

Name:           lavender-containers
Version:        0.1.0
Release:        1%{?dist}
Summary:        Lavender desktop controls for container workloads
License:        GPL-3.0-only
URL:            https://github.com/mytop-project/mytop-containers
Source0:        %{name}-%{version}.tar.gz

BuildRequires:  cmake
BuildRequires:  gcc-c++
BuildRequires:  pkgconfig(Qt6Core) >= 6.4
BuildRequires:  pkgconfig(Qt6Gui)
BuildRequires:  pkgconfig(Qt6Network)
BuildRequires:  pkgconfig(Qt6Qml)
BuildRequires:  pkgconfig(Qt6Quick)
BuildRequires:  pkgconfig(Qt6QuickControls2)
BuildRequires:  pkgconfig(Qt6Test)
BuildRequires:  extra-cmake-modules
BuildRequires:  cmake(KF6CoreAddons)
BuildRequires:  cmake(KF6KCMUtils)
Requires:       rainbow-virtd
Requires:       qt6-qtbase >= 6.11
Requires:       qt6-qtdeclarative >= 6.11
Requires:       kf6-kcmutils

%description
Panel applet, Settings module, and Qt client for managing workloads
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

%files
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
