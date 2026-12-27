#!/usr/bin/env python3
"""Lint regression for fatal startup paths returning through main RAII."""
import re
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent


def expect(condition, message):
    if not condition:
        raise AssertionError(message)


def function_body(path, pattern):
    text = (REPO / path).read_text(encoding="utf-8")
    match = re.search(pattern, text)
    expect(match is not None, f"MISSING_FUNCTION {path}: {pattern}")
    start = text.find("{", match.end())
    expect(start >= 0, f"MISSING_BODY {path}: {pattern}")
    depth = 0
    for index in range(start, len(text)):
        if text[index] == "{":
            depth += 1
        elif text[index] == "}":
            depth -= 1
            if depth == 0:
                return text[start:index + 1]
    raise AssertionError(f"UNTERMINATED_BODY {path}: {pattern}")


def main():
    world_h = (REPO / "src/server/game/World/World.h").read_text(encoding="utf-8")
    expect(re.search(r"\[\[nodiscard\]\]\s+bool\s+SetInitialWorldSettings\(\);", world_h) is not None,
           "WORLD_INIT_NOT_NODISCARD_BOOL")
    main_cpp = (REPO / "src/server/worldserver/Main.cpp").read_text(encoding="utf-8")
    expect("if (!sWorld->SetInitialWorldSettings())" in main_cpp,
           "MAIN_IGNORES_WORLD_INIT_RESULT")
    db2_h = (REPO / "src/server/game/DataStores/DB2Stores.h").read_text(encoding="utf-8")
    expect(re.search(r"\[\[nodiscard\]\]\s+bool\s+LoadStores\([^;]*uint32&\s*availableDb2Locales\)",
                     db2_h) is not None, "DB2_LOADER_NOT_NODISCARD_BOOL_OUT")
    dbc_h = (REPO / "src/server/game/DataStores/DBCStores.h").read_text(encoding="utf-8")
    expect(re.search(r"\[\[nodiscard\]\]\s+bool\s+LoadDBCStores\(", dbc_h) is not None,
           "DBC_LOADER_NOT_NODISCARD_BOOL")
    object_h = (REPO / "src/server/game/Globals/ObjectMgr.h").read_text(encoding="utf-8")
    expect(re.search(r"\[\[nodiscard\]\]\s+bool\s+LoadPlayerInfo\(\)", object_h) is not None,
           "OBJECT_LOADER_NOT_NODISCARD_BOOL_PLAYER")
    expect(re.search(r"\[\[nodiscard\]\]\s+bool\s+LoadPetLevelInfo\(\)", object_h) is not None,
           "OBJECT_LOADER_NOT_NODISCARD_BOOL_PET")
    expect("std::remove(pidFile.c_str())" in main_cpp, "MAIN_PID_FILE_CLEANUP_MISSING")
    world_cpp = (REPO / "src/server/game/World/World.cpp").read_text(encoding="utf-8")
    expect(re.search(r"if\s*\(!sDB2Manager\.LoadStores\([^;]*m_availableDbcLocaleMask\)\)",
                     world_cpp) is not None, "WORLD_IGNORES_DB2_RESULT")

    bodies = {
        "World::SetInitialWorldSettings": function_body(
            "src/server/game/World/World.cpp", r"bool\s+World::SetInitialWorldSettings\(\)"),
        "DBCManager::LoadDBCStores": function_body(
            "src/server/game/DataStores/DBCStores.cpp", r"bool\s+DBCManager::LoadDBCStores\("),
        "DB2Manager::LoadStores": function_body(
            "src/server/game/DataStores/DB2Stores.cpp", r"bool\s+DB2Manager::LoadStores\("),
        "ObjectMgr::LoadPlayerInfo": function_body(
            "src/server/game/Globals/ObjectMgr.cpp", r"bool\s+ObjectMgr::LoadPlayerInfo\(\)"),
        "ObjectMgr::LoadPetLevelInfo": function_body(
            "src/server/game/Globals/ObjectMgr.cpp", r"bool\s+ObjectMgr::LoadPetLevelInfo\(\)"),
    }
    forbidden = re.compile(r"\b(?:std::)?(?:exit|abort)\s*\(")
    for name, body in bodies.items():
        expect(forbidden.search(body) is None, f"FATAL_PROCESS_EXIT_IN_STARTUP {name}")
        if name == "World::SetInitialWorldSettings":
            expect(body.count("return false;") >= 6, "WORLD_INIT_RETURN_FALSE_PATHS_MISSING")
        elif name == "DB2Manager::LoadStores":
            expect(body.count("return false;") >= 3, "DB2_LOADER_FAILURE_RETURNS_MISSING")
            expect(body.count("return true;") >= 1, "DB2_LOADER_SUCCESS_RETURN_MISSING")
        else:
            expect(body.count("return false;") >= 1, f"LOADER_FAILURE_RETURN_MISSING {name}")
    print("WORLD_STARTUP_EXIT_CHECK_PASS")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
