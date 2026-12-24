# Fidelis model host (spec R3, C12): a small program around llama.cpp that runs in its own process and
# answers length-prefixed JSON requests on stdin/stdout. A crash or out-of-memory here never reaches playback;
# unloading the model is ending the process.
cmake_minimum_required(VERSION 3.20)
project(fidelis_model_host CXX C)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# llama.cpp, pinned (MIT). LLAMA_DIR points at a checkout of exactly this commit; otherwise it is fetched.
set(LLAMA_COMMIT "830f776cda5508e407b4fe307090337060b7b63e") # tag b13706
set(LLAMA_DIR "" CACHE PATH "llama.cpp source at the pinned commit")
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_CURL OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE) # portable binaries (no -march=native)
if(LLAMA_DIR)
  add_subdirectory(${LLAMA_DIR} llama EXCLUDE_FROM_ALL)
  set(LLAMA_SRC ${LLAMA_DIR})
else()
  include(FetchContent)
  FetchContent_Declare(llama GIT_REPOSITORY https://github.com/ggml-org/llama.cpp GIT_TAG ${LLAMA_COMMIT})
  FetchContent_MakeAvailable(llama)
  set(LLAMA_SRC ${llama_SOURCE_DIR})
endif()

add_executable(fidelis-model-host host.cpp)
target_include_directories(fidelis-model-host PRIVATE ${LLAMA_SRC}/vendor)
target_link_libraries(fidelis-model-host PRIVATE llama)
target_compile_definitions(fidelis-model-host PRIVATE FIDELIS_LLAMA_COMMIT="${LLAMA_COMMIT}")
if(ANDROID)
  # Shipped in the APK's native library folder (the only place apps may execute from), so it is named like a library.
  set_target_properties(fidelis-model-host PROPERTIES OUTPUT_NAME "fidelis_model_host" PREFIX "lib" SUFFIX ".so")
endif()
