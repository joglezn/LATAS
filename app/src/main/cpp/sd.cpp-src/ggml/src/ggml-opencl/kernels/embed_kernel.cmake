# CMake replacement for embed_kernel.py (LATAS: the Windows build machine has no Python).
# Usage: cmake -DIN=<kernel.cl> -DOUT=<kernel.cl.h> -P embed_kernel.cmake
# Wraps the whole kernel source in one raw string literal; the including code only needs a
# string literal expression, same as the per-line R"(...)" output of the Python script.
file(READ "${IN}" KERNEL_SRC)
file(WRITE "${OUT}" "R\"LATASCL(${KERNEL_SRC})LATASCL\"\n")
