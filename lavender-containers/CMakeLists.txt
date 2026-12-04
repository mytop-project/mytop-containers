cmake_minimum_required(VERSION 3.21)
project(lavender-containers VERSION 0.1.0 LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_AUTOMOC ON)

find_package(Qt6 6.4 REQUIRED COMPONENTS Core Network Gui Qml Quick QuickControls2 Test)
include(GNUInstallDirs)

# The client library: protocol client, models, controller, and the QML views as resources.
add_library(lavendercontainers SHARED
    src/DaemonClient.cpp
    src/WorkloadModel.cpp
    src/ContainersController.cpp
    src/Register.cpp
)
target_include_directories(lavendercontainers PUBLIC src)
target_link_libraries(lavendercontainers PUBLIC Qt6::Core Qt6::Network Qt6::Gui Qt6::Qml Qt6::Quick Qt6::QuickControls2)
qt_add_resources(lavendercontainers lavendercontainers_qml
    PREFIX "/Lavender/Containers"
    BASE qml
    FILES
        qml/LavenderPalette.qml
        qml/qmldir
        qml/ContainersView.qml
        qml/WorkloadList.qml
        qml/IsolationView.qml
        qml/CreateContainerForm.qml
)

# The QML module plugin that `import Lavender.Containers` loads in the applet and the settings module.
add_library(lavendercontainersplugin MODULE src/Plugin.cpp)
target_link_libraries(lavendercontainersplugin PRIVATE lavendercontainers Qt6::Qml)

install(TARGETS lavendercontainers LIBRARY DESTINATION ${CMAKE_INSTALL_LIBDIR})
install(TARGETS lavendercontainersplugin LIBRARY DESTINATION ${CMAKE_INSTALL_LIBDIR}/qt6/qml/Lavender/Containers)
install(FILES plugin/qmldir DESTINATION ${CMAKE_INSTALL_LIBDIR}/qt6/qml/Lavender/Containers)
install(DIRECTORY plasmoid/ DESTINATION ${CMAKE_INSTALL_DATADIR}/plasma/plasmoids/org.lavender.containers)
install(DIRECTORY kcm/ DESTINATION ${CMAKE_INSTALL_DATADIR}/kpackage/kcms/kcm_lavender_containers)

# Headless tests against a fake daemon. No Podman, libvirt, KDE libraries or Lavender session.
enable_testing()
set(LAVENDER_TEST_ENV "QT_QPA_PLATFORM=offscreen;QT_QUICK_BACKEND=software;QT_QUICK_CONTROLS_STYLE=Basic")
foreach(name tst_controller tst_views)
    add_executable(${name} tests/${name}.cpp tests/FakeDaemon.cpp tests/FakeDaemon.h)
    target_link_libraries(${name} PRIVATE lavendercontainers Qt6::Test)
    add_test(NAME ${name} COMMAND ${name})
    set_tests_properties(${name} PROPERTIES ENVIRONMENT "${LAVENDER_TEST_ENV}" TIMEOUT 120)
endforeach()
