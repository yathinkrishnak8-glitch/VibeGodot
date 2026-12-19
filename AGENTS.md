# VibeGodot — Strict agy Build Rules

## CRITICAL ARCHITECTURE
- NO LOCAL GRADLE: Do not install JDK or run `./gradlew` on this device.
- All compilation happens in GitHub Actions via `gh run watch`.
- Target: Android 15 (`compileSdk = 35`, `targetSdk = 35`, `minSdk = 26`, `arm64-v8a` split only), under 100 MB, Kotlin + Jetpack Compose (Material 3).
- Dependencies: `org.godotengine:godot:4.3.0.stable` (Maven Central dot notation), Ktor CIO (`3.0.3`), Android WebKit.
- Release builds must keep `isMinifyEnabled = true` with explicit ProGuard/R8 rules.
- Godot runner (`GodotRunnerActivity` in `android:process=":godot_runner"`) packs `filesDir/project` into `filesDir/project.pck` (PCK v2 `GDPC`) and boots via `--main-pack`.

## MCP TOOLS (`http://127.0.0.1:8765/mcp`, JSON-RPC 2.0)
- **Workspace**: `list_project_files(dir)`, `read_file(path)`, `write_file(path, content)`, `write_gdscript(path, content)`, `delete_file(path)`, `rename_or_move_file(from_path, to_path)`, `search_project_files(query, dir)`, `upload_asset(path, base64)`, `get_project_info()`, `reset_starter_project()`
- **3D Models & Viewer**: `inspect_model(path)` (GLB v2 / OBJ bounds, verts, tris, mesh/material names), `preview_model(path)` (opens Tab 3 native 3D viewer)
- **Scenes & Runtime**: `create_scene(...)`, `update_level_json(...)`, `run_scene(scene_path)`, `stop_scene()`, `get_terminal_logs(lines)`, `clear_terminal_logs()`, `capture_viewport()`

## VIEWER (TAB 3)
- Native Jetpack Compose `Canvas` 3D viewer (`GlbPreviewPane` + `GlbParser`) supporting `.glb` v2 and `.obj` sculpted models, SAF phone file import (`OpenDocument`), delete, Inspector (`Info`), `Shaded` / `Wire` / `Both` / `Normals`, `Grid`, `Axes`, `Spin`, and `Iso` / `Front` / `Side` / `Top` camera presets.
- Secondary `SculptGL` WebView with progress bar, error overlay, retry, and external browser fallback.
