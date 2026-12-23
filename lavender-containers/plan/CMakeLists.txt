# rainbow-environment-plan: the shared plan, capability and validation model (tracker #1016 section 6). Qt Core only.
# Static for now, linked into the manager; it moves to its own repository and package when one exists for it.
# Everything here, the generated resource objects included, goes into a shared library, so all of it is position independent.
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
add_library(rainbow-environment-plan STATIC src/Contract.cpp src/Planner.cpp src/RainbowEnvironmentPlan.h)
target_include_directories(rainbow-environment-plan PUBLIC src)
target_link_libraries(rainbow-environment-plan PUBLIC Qt6::Core)
qt_add_resources(rainbow-environment-plan rainbow_environment_plan_contract
    PREFIX "/rainbow-environment-plan"
    BASE .
    FILES
        contract/contract.json
        contract/questions.json
        contract/providers.json
        contract/os.json
        contract/images.json
        contract/fields.json
        contract/panels.json
        contract/evidence.json
        contract/errors.json
)

add_executable(tst_plan tests/tst_plan.cpp)
target_link_libraries(tst_plan PRIVATE rainbow-environment-plan Qt6::Test)
target_compile_definitions(tst_plan PRIVATE
    PLAN_CONTRACT_DIR="${CMAKE_CURRENT_SOURCE_DIR}/contract"
    PLAN_SOURCE_DIR="${CMAKE_CURRENT_SOURCE_DIR}"
    SPEC_FIXTURES="${CMAKE_CURRENT_SOURCE_DIR}/../tests/spec-fixtures.json")
add_test(NAME tst_plan COMMAND tst_plan)
set_tests_properties(tst_plan PROPERTIES TIMEOUT 60)

# The contract files against their JSON schema, and the API spec against the header. Skipped (77) when Python's
# jsonschema module is missing; the API check needs only Python.
find_package(Python3 COMPONENTS Interpreter)
if(Python3_Interpreter_FOUND)
    add_test(NAME plan_contract_schema COMMAND ${Python3_EXECUTABLE} -I ${CMAKE_CURRENT_SOURCE_DIR}/tools/check-contract.py ${CMAKE_CURRENT_SOURCE_DIR}/contract)
    set_tests_properties(plan_contract_schema PROPERTIES SKIP_RETURN_CODE 77 TIMEOUT 60)
    add_test(NAME plan_api_spec COMMAND ${Python3_EXECUTABLE} -I ${CMAKE_CURRENT_SOURCE_DIR}/tools/check-api.py
             ${CMAKE_CURRENT_SOURCE_DIR}/src/RainbowEnvironmentPlan.h ${CMAKE_CURRENT_SOURCE_DIR}/api/rainbow-environment-plan.public-api.txt)
    set_tests_properties(plan_api_spec PROPERTIES TIMEOUT 60)
endif()
