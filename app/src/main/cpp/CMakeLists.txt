# Native side of the agent environment:
#
#   libtubecapullo_agent.so  JNI process spawner (fork/exec with optional PTY, own process group)
#   libproot.so              PRoot (Termux fork) -- really an executable, see "carriers" below
#   libprootloader.so        PRoot's static loader -- ditto
#
# Why executables are shipped as lib*.so: an app that targets SDK >= 29 may only execve()
# files that live in its nativeLibraryDir (apk_data_file); its data dir is mounted/labelled
# no-exec for it (W^X). AGP only packages *shared-library* CMake targets, so each executable
# gets a tiny "carrier" shared library whose output is overwritten by the real executable
# after linking. packaging.jniLibs.useLegacyPackaging = true makes the installer extract them
# to nativeLibraryDir, where they can be exec'd. Guest (Alpine) binaries are never exec'd by
# the kernel: PRoot rewrites every guest execve() into an exec of the loader, which mmap()s
# the guest ELF.
cmake_minimum_required(VERSION 3.22.1)
project(tubecapullo_agent_native C ASM)

set(TUBECAPULLO_PACKAGE "tech.capullo.tubecapullo" CACHE STRING "Application id (libandroid-shmem temp dir)")

set(PROJECT_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../..")
set(PROOT_ROOT "${PROJECT_ROOT}/third_party/proot/src")
set(SHM_ROOT "${PROJECT_ROOT}/third_party/libandroid-shmem")
set(TALLOC_ROOT "${PROJECT_ROOT}/third_party/talloc")

# Every ELF: 16 KiB page-size compatible segments (Android 15+ devices with 16K pages).
set(MAX_PAGE_SIZE "-Wl,-z,max-page-size=16384")

# --- JNI spawner (built for every ABI of the app) -------------------------------------------
add_library(tubecapullo_agent SHARED spawn.c)
target_compile_options(tubecapullo_agent PRIVATE -Wall -Wextra -O2)
target_link_options(tubecapullo_agent PRIVATE "${MAX_PAGE_SIZE}")

# --- PRoot: only where OpenCode has builds ---------------------------------------------------
# The guest is 64-bit (OpenCode is a Bun binary; Bun ships no 32-bit ARM or x86 build), so the
# 32-bit ABIs get the spawner alone and the app reports the agent as unsupported there.
if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(PROOT_LOADER_ADDRESS 0x2000000000)
    set(PROOT_HAS_POKEDATA_WORKAROUND ON)
elseif(ANDROID_ABI STREQUAL "x86_64")
    set(PROOT_LOADER_ADDRESS 0x600000000000)
    set(PROOT_HAS_POKEDATA_WORKAROUND OFF)
else()
    message(STATUS "PRoot is built for arm64-v8a and x86_64 only; ${ANDROID_ABI} gets the spawner alone")
    return()
endif()

# --- PRoot dependencies, linked statically into the proot executable ------------------------
add_library(talloc STATIC "${TALLOC_ROOT}/talloc.c")
target_include_directories(talloc PUBLIC "${TALLOC_ROOT}")
target_compile_definitions(talloc PRIVATE
    _GNU_SOURCE
    __STDC_WANT_LIB_EXT1__=1
    TALLOC_BUILD_VERSION_MAJOR=2
    TALLOC_BUILD_VERSION_MINOR=4
    TALLOC_BUILD_VERSION_RELEASE=3
)
target_compile_options(talloc PRIVATE -w)

add_library(android-shmem STATIC "${SHM_ROOT}/shmem.c")
target_include_directories(android-shmem PUBLIC "${SHM_ROOT}")
target_compile_definitions(android-shmem PRIVATE _PATH_TMP="/data/data/${TUBECAPULLO_PACKAGE}/cache/")
target_compile_options(android-shmem PRIVATE -w "SHELL:-include fcntl.h")

set(PROOT_SOURCES
    cli/cli.c cli/proot.c cli/note.c
    execve/enter.c execve/exit.c execve/shebang.c execve/elf.c
    execve/ldso.c execve/auxv.c execve/aoxp.c
    path/binding.c path/glue.c path/canon.c path/f2fs-bug.c
    path/path.c path/proc.c path/temp.c
    syscall/seccomp.c syscall/syscall.c syscall/chain.c syscall/enter.c
    syscall/exit.c syscall/sysnum.c syscall/socket.c syscall/heap.c
    syscall/rlimit.c syscall/pipe_shadow.c
    tracee/tracee.c tracee/mem.c tracee/reg.c tracee/event.c
    tracee/seccomp.c tracee/statx.c
    ptrace/ptrace.c ptrace/user.c ptrace/wait.c
    extension/extension.c extension/ashmem_memfd/ashmem_memfd.c
    extension/kompat/kompat.c
    extension/fake_id0/chown.c extension/fake_id0/chroot.c
    extension/fake_id0/getsockopt.c extension/fake_id0/sendmsg.c
    extension/fake_id0/socket.c extension/fake_id0/open.c
    extension/fake_id0/unlink.c extension/fake_id0/rename.c
    extension/fake_id0/chmod.c extension/fake_id0/utimensat.c
    extension/fake_id0/access.c extension/fake_id0/exec.c
    extension/fake_id0/link.c extension/fake_id0/symlink.c
    extension/fake_id0/mk.c extension/fake_id0/stat.c
    extension/fake_id0/helper_functions.c extension/fake_id0/fake_id0.c
    extension/hidden_files/hidden_files.c extension/mountinfo/mountinfo.c
    extension/port_switch/port_switch.c extension/sysvipc/sysvipc.c
    extension/sysvipc/sysvipc_msg.c extension/sysvipc/sysvipc_sem.c
    extension/sysvipc/sysvipc_shm.c extension/link2symlink/link2symlink.c
    extension/fix_symlink_size/fix_symlink_size.c
)
list(TRANSFORM PROOT_SOURCES PREPEND "${PROOT_ROOT}/")

file(WRITE "${CMAKE_CURRENT_BINARY_DIR}/build.h" [=[
#ifndef BUILD_H
#define BUILD_H
#define VERSION "5.1.107-tubecapullo"
#define HAVE_PROCESS_VM 1
#define HAVE_SECCOMP_FILTER 1
#endif
]=])

# --- Loader: static, freestanding, mapped at a fixed address in every tracee ----------------
add_executable(prootloader "${PROOT_ROOT}/loader/loader.c" "${PROOT_ROOT}/loader/assembly.S")
target_include_directories(prootloader PRIVATE "${PROOT_ROOT}")
target_compile_options(prootloader PRIVATE -fPIC -ffreestanding -w)
set(LOADER_LINK "-Wl,--build-id=none,--rosegment,-Ttext=${PROOT_LOADER_ADDRESS},-z,noexecstack")
if(PROOT_HAS_POKEDATA_WORKAROUND)
    string(APPEND LOADER_LINK ",-u,pokedata_workaround")
endif()
target_link_options(prootloader PRIVATE -static -nostdlib "${LOADER_LINK}" "${MAX_PAGE_SIZE}")
set_target_properties(prootloader PROPERTIES OUTPUT_NAME "prootloader-bin" SUFFIX "")

set(PROOT_EXTRA_SOURCES "")
if(PROOT_HAS_POKEDATA_WORKAROUND)
    # arm64 only: PRoot needs pokedata_workaround's offset from the loader's _start.
    add_custom_command(
        OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/loader-info.c"
        COMMAND "${CMAKE_COMMAND}"
            "-DREADELF=${CMAKE_READELF}"
            "-DLOADER=$<TARGET_FILE:prootloader>"
            "-DOUTPUT=${CMAKE_CURRENT_BINARY_DIR}/loader-info.c"
            -P "${CMAKE_CURRENT_SOURCE_DIR}/GenerateLoaderInfo.cmake"
        DEPENDS prootloader "${CMAKE_CURRENT_SOURCE_DIR}/GenerateLoaderInfo.cmake"
        VERBATIM
    )
    list(APPEND PROOT_EXTRA_SOURCES "${CMAKE_CURRENT_BINARY_DIR}/loader-info.c")
endif()

# --- PRoot -----------------------------------------------------------------------------------
add_executable(proot ${PROOT_SOURCES} ${PROOT_EXTRA_SOURCES})
target_include_directories(proot PRIVATE
    "${PROOT_ROOT}" "${CMAKE_CURRENT_BINARY_DIR}" "${TALLOC_ROOT}" "${SHM_ROOT}")
target_compile_definitions(proot PRIVATE
    _FILE_OFFSET_BITS=64
    _GNU_SOURCE
    ARG_MAX=131072
    WITH_LIBANDROID_SHMEM
    PROOT_UNBUNDLE_LOADER="."
)
target_compile_options(proot PRIVATE
    -O2 -w
    "SHELL:-include string.h"
    "SHELL:-include ${SHM_ROOT}/shm.h"
)
target_link_options(proot PRIVATE "-Wl,-z,noexecstack" "${MAX_PAGE_SIZE}")
target_link_libraries(proot PRIVATE talloc android-shmem log)
set_target_properties(proot PROPERTIES OUTPUT_NAME "proot-bin" SUFFIX "")

# --- Carriers: make AGP package the two executables as lib*.so ------------------------------
# The stamp source depends on the executable's file, so the carrier relinks (and its POST_BUILD
# copy re-runs) whenever the executable changes; without it a PRoot change would be built but the
# stale copy packaged.
foreach(exe proot prootloader)
    add_custom_command(
        OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/${exe}-carrier-stamp.c"
        COMMAND "${CMAKE_COMMAND}" -E echo "/* $<TARGET_FILE_NAME:${exe}> changed */" > "${CMAKE_CURRENT_BINARY_DIR}/${exe}-carrier-stamp.c"
        DEPENDS ${exe}
        VERBATIM
    )
    add_library(${exe}-carrier SHARED carrier.c "${CMAKE_CURRENT_BINARY_DIR}/${exe}-carrier-stamp.c")
    target_link_options(${exe}-carrier PRIVATE "${MAX_PAGE_SIZE}")
    set_target_properties(${exe}-carrier PROPERTIES OUTPUT_NAME ${exe})
    add_dependencies(${exe}-carrier ${exe})
    add_custom_command(TARGET ${exe}-carrier POST_BUILD
        COMMAND "${CMAKE_COMMAND}" -E copy "$<TARGET_FILE:${exe}>" "$<TARGET_FILE:${exe}-carrier>")
endforeach()
