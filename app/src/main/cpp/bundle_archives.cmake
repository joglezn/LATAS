# Merges all static archives (.a) inside BUILD_DIR into a single static library OUT_BUNDLE
file(GLOB_RECURSE ARCHIVES "${BUILD_DIR}/*.a")
list(REMOVE_ITEM ARCHIVES "${OUT_BUNDLE}")

set(EXTRACT_DIR "${BUILD_DIR}/_bundle_objs")
file(REMOVE_RECURSE "${EXTRACT_DIR}")
file(MAKE_DIRECTORY "${EXTRACT_DIR}")

set(IDX 0)
foreach(ARCH IN LISTS ARCHIVES)
    math(EXPR IDX "${IDX} + 1")
    set(SUB_DIR "${EXTRACT_DIR}/a_${IDX}")
    file(MAKE_DIRECTORY "${SUB_DIR}")
    execute_process(
        COMMAND "${AR_TOOL}" x "${ARCH}"
        WORKING_DIRECTORY "${SUB_DIR}"
        RESULT_VARIABLE RES
    )
    file(GLOB OBJS "${SUB_DIR}/*.o")
    foreach(OBJ IN LISTS OBJS)
        get_filename_component(OBJ_NAME "${OBJ}" NAME)
        file(RENAME "${OBJ}" "${EXTRACT_DIR}/p${IDX}_${OBJ_NAME}")
    endforeach()
endforeach()

file(GLOB ALL_OBJS "${EXTRACT_DIR}/*.o")
file(REMOVE "${OUT_BUNDLE}")
if(ALL_OBJS)
    execute_process(
        COMMAND "${AR_TOOL}" rcs "${OUT_BUNDLE}" ${ALL_OBJS}
        RESULT_VARIABLE PACK_RES
    )
    if(NOT PACK_RES EQUAL 0)
        message(FATAL_ERROR "Failed to pack static bundle ${OUT_BUNDLE}")
    endif()
endif()
