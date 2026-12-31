cmake_minimum_required(VERSION 3.21)
project(lavender-containers VERSION 0.1.0 LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_AUTOMOC ON)

find_package(Qt6 6.4 REQUIRED COMPONENTS Core Network Gui Qml Quick QuickControls2 Test)
include(GNUInstallDirs)
enable_testing()
set(LAVENDER_TEST_ENV "QT_QPA_PLATFORM=offscreen;QT_QUICK_BACKEND=software;QT_QUICK_CONTROLS_STYLE=Basic")

# The shared plan, capability and validation model (tracker #1016). Built and tested here; nothing installs it yet.
add_subdirectory(plan)

# The client library: protocol client, models, controller, and the QML views as resources.
add_library(lavendercontainers SHARED
    src/DaemonClient.cpp
    src/WorkloadModel.cpp
    src/WorkloadFilter.cpp
    src/ContainersController.cpp
    src/StackReadiness.cpp
    src/Register.cpp
)
target_include_directories(lavendercontainers PUBLIC src)
target_link_libraries(lavendercontainers PUBLIC Qt6::Core Qt6::Network Qt6::Gui Qt6::Qml Qt6::Quick Qt6::QuickControls2)
target_link_libraries(lavendercontainers PRIVATE rainbow-environment-plan)
qt_add_resources(lavendercontainers lavendercontainers_qml
    PREFIX "/Lavender/Containers"
    BASE qml
    FILES
        qml/LavenderPalette.qml
        qml/qmldir
        qml/EnvironmentsPage.qml
        qml/CreateEnvironmentPage.qml
        qml/EnvironmentDetailsPage.qml
        qml/ContainersView.qml
        qml/WorkloadList.qml
        qml/EnvironmentTable.qml
        qml/EnvironmentToolbar.qml
        qml/IsolationView.qml
        qml/CreateContainerForm.qml
        qml/CreateVmForm.qml
        qml/CreationStatus.qml
        qml/IsoPicker.qml
        qml/PlainComboBox.qml
        qml/LavenderCheckBox.qml
        qml/ManagerWindow.qml
        qml/ManagerNavBar.qml
        qml/ModeNote.qml
        qml/TemplatesPage.qml
        qml/SettingsPage.qml
        qml/PlanCreatePage.qml
        qml/HostStackCheck.qml
        qml/ActivityPage.qml
        qml/ProvidersPage.qml
        qml/TrayPopup.qml
)

qt_add_resources(lavendercontainers rainbow_stack_catalog
    PREFIX "/rainbow-stack" BASE stack FILES stack/requirements.json
)

# The QML module plugin that `import Lavender.Containers` loads in the applet and the settings module.
add_library(lavendercontainersplugin MODULE src/Plugin.cpp)
target_link_libraries(lavendercontainersplugin PRIVATE lavendercontainers Qt6::Qml)

install(TARGETS lavendercontainers LIBRARY DESTINATION ${CMAKE_INSTALL_LIBDIR})
install(TARGETS lavendercontainersplugin LIBRARY DESTINATION ${CMAKE_INSTALL_LIBDIR}/qt6/qml/Lavender/Containers)
install(FILES plugin/qmldir DESTINATION ${CMAKE_INSTALL_LIBDIR}/qt6/qml/Lavender/Containers)
install(DIRECTORY plasmoid/ DESTINATION ${CMAKE_INSTALL_DATADIR}/plasma/plasmoids/org.lavender.containers)
install(DIRECTORY kcm/contents DESTINATION ${CMAKE_INSTALL_DATADIR}/kpackage/kcms/kcm_lavender_containers)
install(FILES kcm/metadata.json DESTINATION ${CMAKE_INSTALL_DATADIR}/kpackage/kcms/kcm_lavender_containers)

# Load the installed module just like Settings does, without requiring a running Settings host.
add_executable(rainbow-environment-manager src/Manager.cpp)
target_link_libraries(rainbow-environment-manager PRIVATE Qt6::Quick Qt6::QuickControls2 Qt6::Network)
target_compile_definitions(rainbow-environment-manager PRIVATE LAVENDER_QML_DIR="${CMAKE_INSTALL_FULL_LIBDIR}/qt6/qml")
qt_add_resources(rainbow-environment-manager manager_qml PREFIX "/manager" BASE qml FILES qml/Manager.qml)
install(TARGETS rainbow-environment-manager RUNTIME DESTINATION ${CMAKE_INSTALL_BINDIR})
# Lavender puts its private data directory first. Keep the pinned system desktop ID and icon.
install(FILES mytop-containers.desktop DESTINATION ${CMAKE_INSTALL_DATADIR}/applications)

# The Settings module needs a compiled KCM plugin; Plasma 6 does not load a data-only package. It needs the KDE
# Frameworks, so it is opt in: the headless tests below do not.
option(LAVENDER_BUILD_KCM "Build the System Settings plugin (needs KF6 KCMUtils)" OFF)
if(LAVENDER_BUILD_KCM)
    find_package(ECM REQUIRED NO_MODULE)
    list(APPEND CMAKE_MODULE_PATH ${ECM_MODULE_PATH})
    find_package(KF6 REQUIRED COMPONENTS CoreAddons KCMUtils)
    add_library(kcm_lavender_containers MODULE kcm/src/LavenderContainersKcm.cpp)
    set_target_properties(kcm_lavender_containers PROPERTIES PREFIX "")
    target_link_libraries(kcm_lavender_containers PRIVATE Qt6::Qml KF6::CoreAddons KF6::KCMUtilsQuick)
    # KQuickConfigModule loads the page from the plugin's own resources at /kcm/<id>/main.qml, not from a data package.
    qt_add_resources(kcm_lavender_containers kcm_lavender_containers_qml
        PREFIX "/kcm/kcm_lavender_containers"
        BASE kcm/contents/ui
        FILES kcm/contents/ui/main.qml
    )
    add_executable(tst_kcm_resource tests/tst_kcm_resource.cpp)
    target_link_libraries(tst_kcm_resource PRIVATE Qt6::Test)
    target_compile_definitions(tst_kcm_resource PRIVATE KCM_PLUGIN_PATH="$<TARGET_FILE:kcm_lavender_containers>")
    add_test(NAME tst_kcm_resource COMMAND tst_kcm_resource)
    set_tests_properties(tst_kcm_resource PROPERTIES ENVIRONMENT "${LAVENDER_TEST_ENV}" TIMEOUT 60)
    install(TARGETS kcm_lavender_containers LIBRARY DESTINATION ${CMAKE_INSTALL_LIBDIR}/qt6/plugins/plasma/kcms/systemsettings)
endif()

# Headless tests against a fake daemon. No Podman, libvirt, KDE libraries or Lavender session.
foreach(name tst_controller tst_views)
    add_executable(${name} tests/${name}.cpp tests/FakeDaemon.cpp tests/FakeDaemon.h)
    target_link_libraries(${name} PRIVATE lavendercontainers Qt6::Test)
    add_test(NAME ${name} COMMAND ${name})
    set_tests_properties(${name} PROPERTIES ENVIRONMENT "${LAVENDER_TEST_ENV}" TIMEOUT 120)
endforeach()
# Pixel checks of the labels, once per style. A style that is not installed skips (the Fedora job installs the Plasma one).
add_executable(tst_render tests/tst_render.cpp tests/FakeDaemon.cpp tests/FakeDaemon.h)
target_link_libraries(tst_render PRIVATE lavendercontainers Qt6::Test)
foreach(style Basic Fusion org.kde.desktop)
    add_test(NAME tst_render_${style} COMMAND tst_render)
    set_tests_properties(tst_render_${style} PROPERTIES ENVIRONMENT "QT_QPA_PLATFORM=offscreen;QT_QUICK_BACKEND=software;QT_QUICK_CONTROLS_STYLE=${style}" TIMEOUT 120)
endforeach()
# The specs the forms build are compared with this file, which the daemon's own tests decode with the real VmSpec and IntegratedSpec.
target_compile_definitions(tst_views PRIVATE KCM_PAGE="${CMAKE_CURRENT_SOURCE_DIR}/kcm/contents/ui/main.qml" SPEC_FIXTURES="${CMAKE_CURRENT_SOURCE_DIR}/tests/spec-fixtures.json")

# Validate the data-driven stack catalog without needing a running hypervisor.
find_package(Python3 COMPONENTS Interpreter)
if(Python3_Interpreter_FOUND)
    add_test(NAME stack_catalog COMMAND ${Python3_EXECUTABLE} ${CMAKE_CURRENT_SOURCE_DIR}/stack/check-catalog.py)
endif()
