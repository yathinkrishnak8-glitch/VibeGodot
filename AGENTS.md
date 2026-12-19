# VibeGodot — Strict agy Build Rules

## CRITICAL ARCHITECTURE
- NO LOCAL GRADLE: Do not install JDK or run `./gradlew` on this device.
- All compilation happens in GitHub Actions via `gh run watch`.
- Target: Android 15 (`compileSdk = 35`, `targetSdk = 35`, `minSdk = 26`, `arm64-v8a` split only), under 100 MB, Kotlin + Jetpack Compose (Material 3).
- Dependencies: `org.godotengine:godot:4.3.0.stable` (Maven Central dot notation), Ktor CIO (`3.0.3`), Android WebKit.
- Release builds must keep `isMinifyEnabled = true` with explicit ProGuard/R8 rules for Godot JNI, Ktor, and coroutines.

## CORE MCP CAPABILITIES
Endpoint: `http://127.0.0.1:8765/mcp` (JSON-RPC 2.0)

1. `write_file(path, content)` / `write_gdscript(path, content)` -> Write text/GDScript files into the active project workspace (`filesDir/project`).
2. `upload_asset(path, base64)` -> Decode and write binary assets (e.g., `.glb`, `.png`, `.tres`) into the project workspace.
3. `run_scene(scene_path)` -> Launch isolated `:godot_runner` process (`GodotRunnerActivity`) for the workspace project and requested scene.
4. `get_terminal_logs(lines)` -> Stream Godot runtime logs and errors.
5. `capture_viewport()` -> Request a `PixelCopy` screenshot from the running Godot `SurfaceView` and return it as Base64 PNG for visual self-correction.
6. `list_project_files(dir)` -> List files inside the project workspace.

## PROCESS & SERVICE RULES
- `GodotRunnerActivity` runs in `android:process=":godot_runner"` to isolate native Godot lifecycle/restarts from the MCP server process.
- `McpForegroundService` uses `foregroundServiceType="specialUse"` with `PROPERTY_SPECIAL_USE_FGS_SUBTYPE = "developer_mcp_server"`, holds `PARTIAL_WAKE_LOCK` while enabled, exposes "Trigger Run" and "Stop Server" notification actions, and posts completion notifications deep-linking into Tab 4 (Terminal).

## WORKFLOW
1. Edit files cleanly without introducing local JDK/Gradle builds.
2. Commit and push to GitHub.
3. Watch CI with `gh run watch --exit-status`.
4. Inspect failures with `gh run view --log-failed`, fix, and verify green APK artifact (< 100 MB, `arm64-v8a` only).
