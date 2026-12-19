# VibeGodot — Strict agy Build Rules

## CRITICAL ARCHITECTURE
- NO LOCAL GRADLE: Do not install JDK or run `./gradlew` on this device.
- All compilation happens in GitHub Actions via `gh run watch`.
- Target: Android 15 (`compileSdk = 35`, `targetSdk = 35`, `minSdk = 26`, `arm64-v8a` split only), under 100 MB, Kotlin + Jetpack Compose (Material 3).
- Dependencies: `org.godotengine:godot:4.3.0.stable`, Ktor CIO (`3.0.3`), Android WebKit.
- Release builds keep `isMinifyEnabled = true` and `isShrinkResources = true` with targeted ProGuard/R8 rules.
- Optional persistent release signing via GitHub Secrets (`VIBEGODOT_KEYSTORE_BASE64`, `VIBEGODOT_STORE_PASSWORD`, `VIBEGODOT_KEY_ALIAS`, `VIBEGODOT_KEY_PASSWORD`), falling back to debug keystore when unset.
- Isolated `:godot_runner` mounts incremental PCK v2 (`GDPC`, 4-byte aligned, SHA-256 manifest cache) via `--main-pack`.

## MCP TOOLS (37 tools + 4 resources + 2 prompts at `http://127.0.0.1:8765/mcp`, JSON-RPC 2.0)
- **Guides & Self-Discovery**: `initialize.instructions`, `resources/list`, `resources/read`, `prompts/list`, `prompts/get` (`build_open_world_map`, `inspect_and_fix_scene`), `get_app_guide(topic)`, `get_ui_map()`
- **Files**: `list_project_files`, `read_file`, `write_file`, `write_gdscript`, `delete_file`, `rename_or_move_file`, `search_project_files`, `upload_asset`
- **Projects**: `list_projects`, `create_project`, `switch_project`, `delete_project`, `get_project_info`, `reset_starter_project`
- **Safety**: `validate_project`, `list_snapshots`, `rollback_snapshot`
- **3D Models & Viewer**: `inspect_model`, `preview_model` (GLES 3.0 default + Canvas fallback, GLB v2 + OBJ + embedded baseColor textures)
- **Scenes & Runtime**: `create_scene`, `update_level_json`, `run_scene`, `stop_scene`, `get_terminal_logs`, `clear_terminal_logs`, `navigate_tab`, `capture_app_screen`, `capture_viewport`, `list_captures`
- **Live Godot Bridge (`VibeBridge.gd` on `127.0.0.1:8766`)**: `runtime_scene_tree`, `runtime_stats`, `runtime_get_node`, `runtime_set_node`, `runtime_move_camera`, `runtime_eval`
