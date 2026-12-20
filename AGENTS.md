# VibeGodot — Strict agy Build Rules

## CRITICAL ARCHITECTURE
- NO LOCAL GRADLE: Do not install JDK or run `./gradlew` on this device.
- All compilation happens in GitHub Actions via `gh run watch`.
- Target: Android 15 (`compileSdk = 35`, `targetSdk = 35`, `minSdk = 26`, `arm64-v8a` split only), under 100 MB, Kotlin + Jetpack Compose (Material 3).
- Dependencies: `org.godotengine:godot:4.3.0.stable`, Ktor CIO (`3.0.3`), Android WebKit.
- Release builds keep `isMinifyEnabled = true` and `isShrinkResources = true` with targeted ProGuard/R8 rules.
- Optional persistent release signing via GitHub Secrets (`VIBEGODOT_KEYSTORE_BASE64`, `VIBEGODOT_STORE_PASSWORD`, `VIBEGODOT_KEY_ALIAS`, `VIBEGODOT_KEY_PASSWORD`), falling back to debug keystore when unset.
- Isolated `:godot_runner` mounts incremental PCK v2 (`GDPC`, 4-byte aligned, SHA-256 manifest cache) via `--main-pack`.

## MCP TOOLS (60 tools + 7 resources + 2 prompts at `http://127.0.0.1:8765/mcp`, JSON-RPC 2.0)
- **Guides & Self-Discovery**: `initialize.instructions`, `resources/list`, `resources/read`, `prompts/list`, `prompts/get` (`build_open_world_map`, `inspect_and_fix_scene`), `get_app_guide(topic)`, `get_ui_map()`
- **Files**: `list_project_files`, `read_file`, `write_file`, `write_gdscript`, `delete_file`, `rename_or_move_file`, `search_project_files`, `upload_asset` (`optimize`, `category`)
- **Projects**: `list_projects`, `create_project`, `switch_project`, `delete_project`, `get_project_info`, `reset_starter_project`
- **Safety**: `validate_project`, `list_snapshots`, `rollback_snapshot`
- **3D Models, Sculpt & CAD**: `inspect_model`, `preview_model`, `sculpt_create`, `sculpt_add_part`, `sculpt_brush`, `sculpt_op`, `sculpt_batch`, `sculpt_undo`, `sculpt_redo`, `sculpt_info`, `sculpt_export`, `sculta_status`, `sculta_eval`, `sculta_inspect`
- **Sandbox, Physics & Rigging**: `run_sandbox`, `runtime_get_physics`, `runtime_set_physics`, `runtime_get_skeleton`, `runtime_set_bone`, `runtime_play_anim`
- **2-Way Sidebar Chat & Feedback**: `get_agent_messages`, `reply_to_agent_chat`, `get_feedback_queue`, `get_latest_feedback`, `ack_feedback`
- **Scenes & Runtime**: `create_scene`, `update_level_json`, `run_scene`, `stop_scene`, `get_terminal_logs`, `clear_terminal_logs`, `navigate_tab`, `capture_app_screen`, `capture_viewport`, `list_captures`
- **Live Godot Bridge (`VibeBridge.gd` v3 on `127.0.0.1:8766`)**: `runtime_scene_tree`, `runtime_stats`, `runtime_get_node`, `runtime_set_node`, `runtime_move_camera`, `runtime_eval`

## PERFORMANCE & EXTENSION DECISION RULES (AI MUST FOLLOW)
Choose the **cheapest, fastest layer** that solves the problem (do **not** jump straight to C++ unless needed or requested):
1. **`.gdshader` (GPU first — zero rebuild)**: Use for all visual/motion work on mobile `gl_compatibility` (triplanar terrain blending, foliage wind sway, animated water, rim light, fog fade, stylized shading). Keep draw calls `< 80–120` and use `512px` compressed textures (`optimize=true`).
2. **Typed `GDScript` + `MultiMeshInstance3D` (default logic)**: Always write strictly typed GDScript (`var x: float`, `Vector3`, `PackedFloat32Array`) so hot loops stay fast *and* port 1-to-1 to C++ if ever needed. Batch trees/rocks/props into `MultiMeshInstance3D`.
3. **Godot 4.3 Asset Library GDScript addons (`res://addons/`)**: Pure GDScript addons/shaders work live with zero APK rebuild. Check compatibility with Godot 4.3 + GL Compatibility first.
4. **C++ / Rust GDExtension (`arm64-v8a` `.so` via GitHub Actions)**: Use **only when explicitly requested** OR when `runtime_stats()` proves a real CPU bottleneck (e.g., open-world chunk streaming, custom vehicle physics, hundreds of AI bots). Android 15 blocks executing new `.so` files from `filesDir`, so native `.so` modules must be cross-compiled in GitHub Actions into `app/src/main/jniLibs/arm64-v8a/`.
5. **3D Asset Selection**: Use **`sculta_eval`** (pure-Rust CAD) for hard-surface vehicles/buildings/archways/weapons/Booleans; use **`sculpt_batch` / `sculpt_*`** for organic rocks/trees/creatures/touch edits.
