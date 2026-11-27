# 第一阶段：测试二进制只编译、不执行（遵守「不擅自测试」的约定）。
add_executable(test_math test_math.cpp)
target_link_libraries(test_math PRIVATE hrtf_engine)

add_executable(test_api_compile test_api_compile.cpp)
target_link_libraries(test_api_compile PRIVATE hrtf_engine)
