# Toolchain per l'host tool "vulkan-shaders-gen" di ggml, necessario quando si
# cross-compila per Android (il generatore di shader e' un eseguibile dell'host).
#
# Su Windows usa MSVC (cl.exe) tramite l'ambiente di vcvars64.bat; su Linux/macOS
# usa il compilatore di sistema.
if(CMAKE_HOST_WIN32)
    find_program(VSWHERE_EXE
        NAMES vswhere
        HINTS
            "C:/Program Files (x86)/Microsoft Visual Studio/Installer"
            "C:/Program Files/Microsoft Visual Studio/Installer"
    )
    set(VS_INSTALL_DIR "")
    if(VSWHERE_EXE)
        # Preferisce Visual Studio 2022 (v17), noto compatibile con CMake 3.22.
        execute_process(COMMAND "${VSWHERE_EXE}" -latest -version "[17.0,18.0)" -products *
            -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
            OUTPUT_VARIABLE VS_INSTALL_DIR OUTPUT_STRIP_TRAILING_WHITESPACE)
    endif()
    if(NOT VS_INSTALL_DIR OR NOT EXISTS "${VS_INSTALL_DIR}/VC/Auxiliary/Build/vcvars64.bat")
        foreach(_cand
                "C:/Program Files (x86)/Microsoft Visual Studio/2022/BuildTools"
                "C:/Program Files/Microsoft Visual Studio/2022/Community"
                "C:/Program Files/Microsoft Visual Studio/2022/Professional"
                "C:/Program Files/Microsoft Visual Studio/2022/Enterprise")
            if(EXISTS "${_cand}/VC/Auxiliary/Build/vcvars64.bat")
                set(VS_INSTALL_DIR "${_cand}")
                break()
            endif()
        endforeach()
    endif()
    if(NOT VS_INSTALL_DIR OR NOT EXISTS "${VS_INSTALL_DIR}/VC/Auxiliary/Build/vcvars64.bat")
        message(FATAL_ERROR "vulkan-shaders-gen: MSVC Build Tools 2022 (vcvars64.bat) non trovati.")
    endif()

    # L'import si fa una sola volta: il marcatore d'ambiente viene ereditato dai
    # processi figli (try_compile), dove PATH/LIB sono gia' pronti.
    if(NOT DEFINED ENV{QWEN_VC_ENV_IMPORTED})
        # Un piccolo .bat evita i problemi di quoting di cmd /c con le virgolette annidate.
        # vcvars64.bat usa vswhere.exe (cartella Installer), che va aggiunto al PATH.
        set(_vs_installer "C:/Program Files (x86)/Microsoft Visual Studio/Installer")
        set(_vc_bat "${CMAKE_BINARY_DIR}/qwen-host-env.bat")
        file(WRITE "${_vc_bat}"
            "@echo off\r\nset \"PATH=${_vs_installer};%PATH%\"\r\ncall \"${VS_INSTALL_DIR}/VC/Auxiliary/Build/vcvars64.bat\" >nul\r\nset\r\n")
        file(TO_NATIVE_PATH "${_vc_bat}" _vc_bat_native)
        execute_process(COMMAND cmd /c "${_vc_bat_native}" OUTPUT_VARIABLE _vc_env RESULT_VARIABLE _vc_rc)
        if(NOT _vc_rc EQUAL 0 OR NOT _vc_env)
            message(FATAL_ERROR "Import ambiente MSVC fallito (rc=${_vc_rc})")
        endif()

        # Importa INCLUDE, LIB, PATH, ... nel processo CMake.
        # Niente liste CMake qui: i ';' sono protetti e le righe si separano a mano
        # (una riga che finisce con '\' fonderebbe due elementi di una lista).
        string(REPLACE ";" "@@SEMI@@" _vc_env "${_vc_env}")
        string(REPLACE "\r\n" "@@NL@@" _vc_env "${_vc_env}")
        string(REPLACE "\n" "@@NL@@" _vc_env "${_vc_env}")
        while(_vc_env)
            string(FIND "${_vc_env}" "@@NL@@" _nl)
            if(_nl EQUAL -1)
                set(_line "${_vc_env}")
                set(_vc_env "")
            else()
                string(SUBSTRING "${_vc_env}" 0 ${_nl} _line)
                math(EXPR _nl_next "${_nl} + 6")
                string(SUBSTRING "${_vc_env}" ${_nl_next} -1 _vc_env)
            endif()
            if(_line MATCHES "^([A-Za-z_][A-Za-z0-9_()]*)=(.+)$")
                set(_name "${CMAKE_MATCH_1}")
                set(_value "${CMAKE_MATCH_2}")
                string(REPLACE "@@SEMI@@" ";" _value "${_value}")
                set(ENV{${_name}} "${_value}")
            endif()
        endwhile()

        # PATH: aggiunge la cartella di CMake dell'SDK (contiene ninja.exe).
        get_filename_component(_cmake_bin "${CMAKE_COMMAND}" DIRECTORY)
        set(ENV{PATH} "${_cmake_bin};$ENV{PATH}")
        set(ENV{QWEN_VC_ENV_IMPORTED} "1")
    endif()

    # Il build del tool (ExternalProject -> ninja) non eredita INCLUDE/LIB impostati qui:
    # li passiamo esplicitamente come /I e /LIBPATH.
    function(_qwen_dirs_to_flags out_var env_value prefix)
        string(REPLACE ";" "@@NL@@" _rest "${env_value}")
        set(_flags "")
        while(_rest)
            string(FIND "${_rest}" "@@NL@@" _pos)
            if(_pos EQUAL -1)
                set(_d "${_rest}")
                set(_rest "")
            else()
                string(SUBSTRING "${_rest}" 0 ${_pos} _d)
                math(EXPR _nxt "${_pos} + 6")
                string(SUBSTRING "${_rest}" ${_nxt} -1 _rest)
            endif()
            string(STRIP "${_d}" _d)
            if(_d)
                string(APPEND _flags " ${prefix}\"${_d}\"")
            endif()
        endwhile()
        set(${out_var} "${_flags}" PARENT_SCOPE)
    endfunction()
    _qwen_dirs_to_flags(_qwen_inc_flags "$ENV{INCLUDE}" "/I")
    _qwen_dirs_to_flags(_qwen_lib_flags "$ENV{LIB}" "/LIBPATH:")
    set(CMAKE_C_FLAGS_INIT "${_qwen_inc_flags}")
    set(CMAKE_CXX_FLAGS_INIT "${_qwen_inc_flags}")
    set(CMAKE_EXE_LINKER_FLAGS_INIT "${_qwen_lib_flags}")

    set(CMAKE_C_COMPILER "cl.exe")
    set(CMAKE_CXX_COMPILER "cl.exe")
    set(CMAKE_BUILD_TYPE Release CACHE STRING "" FORCE)
else()
    set(CMAKE_BUILD_TYPE Release CACHE STRING "" FORCE)
endif()
