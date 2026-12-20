package com.vibegodot.app.mcp

import android.content.Context
import com.vibegodot.app.core.AppScreenCapture
import com.vibegodot.app.core.ProjectManager
import com.vibegodot.app.core.ProjectWorkspace
import org.json.JSONArray
import org.json.JSONObject

/**
 * Self-documentation, UI layout map, MCP resources, and reusable workflow prompts
 * so any AI client immediately understands VibeGodot's architecture, mobile Godot
 * constraints, and best-practice loop for complex tasks (like building an HQ open-world map).
 */
object McpGuide {

    const val INSTRUCTIONS_TEXT = """
VibeGodot is an Android 15 (arm64-v8a) Godot 4.3 studio with an isolated :godot_runner process and an embedded MCP server at http://127.0.0.1:8765/mcp.

Key rules:
- Rendering backend is GL Compatibility (OpenGL ES 3.2 mobile). Keep draw calls modest, avoid heavy desktop-only volumetric fog/SDFGI/SSAO, and prefer baked/simple DirectionalLight3D + exponential fog + ProceduralSkyMaterial.
- Every run_scene() packs the active project into a Godot 4.3 PCK v2 (incremental cache) and launches :godot_runner via --main-pack. Run buttons automatically honor `run/main_scene` from `project.godot`.
- When the user clicks the in-run **CAP** overlay pill inside :godot_runner, it saves a clean PixelCopy frame + note + camera + stats to the feedback queue. Check `get_feedback_queue()` / `get_latest_feedback()` and call `ack_feedback(id)` once addressed.
- For large textures, pass `optimize=true, max_size=512` to `upload_asset` to shrink PCK size and startup decode time.
- **Hard-Surface CAD (`Forma` / `Sculta` Rust)**: Call `sculta_status()` first. When available, prefer `sculta_eval(script, category?, output_path?, render_preview?)` for **cars, buildings, archways, weapons, gears, Boolean cuts/bevels/shells** (3–10× fewer tokens, watertight manifold GLB v2!). Use `sculpt_*` for organic rocks/trees/creatures and touch sculpting.
- **Sandbox Test Lab & Live Physics**: Launch isolated testing with `run_sandbox(mode="character|vehicle|prop", asset_path?)`. Tune ANY physics value live via `runtime_set_physics(params, save_preset?)` (world `gravity`, `time_scale` slow-mo, `character`, `vehicle`, switchable `active_engine`, and AI-editable `custom_sliders` that auto-appear in the user's in-run **LAB -> PHYS** sidebar!).
- **Skeleton / Bone / Animation Control**: Inspect and edit any loaded GLB rig live via `runtime_get_skeleton()`, `runtime_set_bone(bone, position?, rotation_deg?, scale?)`, and `runtime_play_anim(animation, action?, speed?, seek?)`.
- **2-Way In-Run Sidebar Chat**: Read user requests sent from the collapsible **LAB -> CHAT** drawer with `get_agent_messages()` and answer directly back inside the runner UI with `reply_to_agent_chat(text, status)`.
- **Godot Folder Convention**: Use `category` on `upload_asset`/`sculpt_export` (`character|vehicle|prop|env|texture|audio|shader|script|scene|data`) to keep `res://` organized cleanly.
- **Performance & Extension Rule**: Prefer `.gdshader` for GPU visuals (terrain, wind, water), strictly typed `GDScript` + `MultiMeshInstance3D` for logic/scatter, and GDScript `res://addons/` for helpers. Only port/translate a hot loop to C++ GDExtension (`arm64-v8a` via GitHub Actions) when explicitly requested or when `runtime_stats()` proves a CPU bottleneck.
- Call get_app_guide(topic="performance") or get_app_guide(topic="sandbox") or get_app_guide(topic="sculpting") or get_app_guide(topic="open_world") or get_ui_map() before large tasks.
- Standard build loop: get_project_info -> validate_project -> edit scripts/level.json/models -> run_scene -> wait ~3-4s -> get_terminal_logs -> runtime_stats / runtime_scene_tree -> runtime_move_camera + capture_viewport from multiple angles -> fix errors -> runtime_set_node for live tweaks.
- To inspect the VibeGodot app UI itself (MCP, Editor, Viewer GLES3/Canvas, Terminal), use navigate_tab(tab) and capture_app_screen(tab).
"""

    fun buildResourcesList(): JSONArray = JSONArray()
        .put(resource("vibegodot://guide/overview", "VibeGodot App Layout & Architecture", "4-tab UI, isolated :godot_runner, PCK v2 packing, and hardware constraints.", "text/markdown"))
        .put(resource("vibegodot://guide/workflows", "AI Build & Visual Debug Workflows", "Step-by-step loops for scripts, scenes, models, and live runtime inspection.", "text/markdown"))
        .put(resource("vibegodot://guide/schemas", "level.json, MapLoader.gd & VibeBridge Schemas", "Exact JSON formats and GDScript hooks supported out of the box.", "text/markdown"))
        .put(resource("vibegodot://guide/open_world", "HQ Open-World Map Playbook", "How to build a high-quality mobile open-world map in Godot 4.3 GL Compatibility.", "text/markdown"))
        .put(resource("vibegodot://guide/sculpting", "Native 3D Sculpting Playbook", "How to sculpt detailed multi-material GLB v2 props offline via sculpt_* MCP tools.", "text/markdown"))
        .put(resource("vibegodot://guide/sandbox", "Sandbox Test Lab, Physics, Skeletons & Sidebar Guide", "How to test characters/vehicles/props, switch physics engines, add custom sidebar sliders, edit bones/animations, and use 2-way chat.", "text/markdown"))
        .put(resource("vibegodot://guide/performance", "Performance, gdshader & Extension Decision Guide", "When to use .gdshader, typed GDScript, Godot 4.3 addons, or C++/Rust GDExtension on Android 15.", "text/markdown"))

    fun readResource(uri: String): JSONObject {
        val topic = when (uri.trim()) {
            "vibegodot://guide/overview" -> "overview"
            "vibegodot://guide/workflows" -> "workflows"
            "vibegodot://guide/schemas" -> "schemas"
            "vibegodot://guide/open_world" -> "open_world"
            "vibegodot://guide/sculpting" -> "sculpting"
            "vibegodot://guide/sandbox" -> "sandbox"
            "vibegodot://guide/performance" -> "performance"
            else -> throw IllegalArgumentException("Unknown resource URI: $uri")
        }
        return JSONObject().put(
            "contents",
            JSONArray().put(
                JSONObject()
                    .put("uri", uri)
                    .put("mimeType", "text/markdown")
                    .put("text", getGuideMarkdown(topic))
            )
        )
    }

    fun buildPromptsList(): JSONArray = JSONArray()
        .put(
            JSONObject()
                .put("name", "build_open_world_map")
                .put("description", "Design, generate, validate, run, and visually verify an HQ mobile open-world map in VibeGodot.")
                .put(
                    "arguments",
                    JSONArray()
                        .put(JSONObject().put("name", "theme").put("description", "Biome/theme, e.g. misty highland valley, desert canyon, neon city").put("required", false))
                        .put(JSONObject().put("name", "size").put("description", "World size in meters (default 300)").put("required", false))
                )
        )
        .put(
            JSONObject()
                .put("name", "inspect_and_fix_scene")
                .put("description", "Validate project, launch main scene, inspect logs + live stats + multi-angle screenshots, and fix issues.")
                .put("arguments", JSONArray())
        )

    fun getPrompt(name: String, args: JSONObject): JSONObject {
        val messageText = when (name) {
            "build_open_world_map" -> {
                val theme = args.optString("theme", "misty alpine valley with central tower, lakes, boulders, and pine forests")
                val size = args.optString("size", "300")
                """
Build an HQ mobile-optimized open-world map in VibeGodot.
Theme: $theme
World size: ${size}m x ${size}m

Follow this exact sequence:
1. Call `get_project_info()` and `get_app_guide(topic="open_world")`.
2. Create a dedicated project (`create_project`) or work in the active project; never lose existing files (auto-snapshots protect overwrites).
3. Write a procedural terrain + MultiMeshInstance3D foliage/rock scatter GDScript (e.g. `res://OpenWorldGen.gd`) using FastNoiseLite, vertex colors/standard mobile materials, height-aligned water plane, and exponential fog matched to sky horizon.
4. Wire it into a clean scene via `create_scene` (or `res://main.tscn`) with `WorldEnvironment`, `DirectionalLight3D`, `Camera3D` (touch fly-cam + pinch dolly + optional joystick/orbit), and collision.
5. Call `validate_project()` and fix any errors/warnings.
6. Call `run_scene(...)`, wait 4s, check `get_terminal_logs(lines=60)` and `runtime_stats()`.
7. Visually inspect from at least 3 angles using `runtime_move_camera` + `capture_viewport` (hero overview, low ground-level shot, opposite angle). Fix floating props, horizon seams, lighting flatness, or FPS drops.
8. Tune live lighting/fog/positions with `runtime_set_node` if needed, then persist final values back to scripts/level.json.
""".trimIndent()
            }
            "inspect_and_fix_scene" -> """
Run a full diagnostic pass on the active VibeGodot project:
1. Call `get_project_info()` and `validate_project()`.
2. Clear logs (`clear_terminal_logs`), call `run_scene("res://main.tscn")`, wait 4s.
3. Check `get_terminal_logs(lines=80)`, `runtime_stats()`, and `runtime_scene_tree()`.
4. Call `capture_viewport()` and inspect visually for framing, clipping, black bars, or lighting issues.
5. Check Tab 3 viewer via `capture_app_screen(tab="viewer")` if 3D models exist.
6. Fix every issue found, re-validate, and re-verify with a fresh screenshot.
""".trimIndent()
            else -> throw IllegalArgumentException("Unknown prompt: $name")
        }
        return JSONObject()
            .put("description", "VibeGodot workflow prompt: $name")
            .put(
                "messages",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("content", JSONObject().put("type", "text").put("text", messageText))
                )
            )
    }

    fun getUiMapJson(context: Context): JSONObject {
        val state = McpState.state.value
        val tabs = JSONArray()
            .put(JSONObject().put("index", 0).put("id", "mcp").put("title", "MCP Control")
                .put("features", JSONArray(listOf("Server toggle (:8765)", "WakeLock switch", "Copy endpoint", "Multi-project switcher/create/import/export zip", "Reset starter (with confirm dialog)", "Feedback Inbox card (unread badge + copy prompt)", "Recent viewport capture strip", "60 MCP tools summary"))))
            .put(JSONObject().put("index", 1).put("id", "editor").put("title", "Script Editor")
                .put("features", JSONArray(listOf("Dynamic editable file chips", "Validate button + banner", "Undo last snapshot button", "Refresh", "Monospace editor with line count", "Reload / Save / Run"))))
            .put(JSONObject().put("index", 2).put("id", "viewer").put("title", "Model Viewer")
                .put("features", JSONArray(listOf("Local 3D (GLES3 default + Canvas fallback)", "Native Offline Sculpt (touch ray-brush, Mirror X, Undo/Redo, Subdiv, Noise, Ground, Export GLB)", "SculptGL WebView fallback", "Open GLB/OBJ from phone (SAF)", "Delete model", "Shaded/Wire/Both/Normals", "Spin/Grid/Axes/Cull/Info inspector", "Iso/Front/Side/Top camera presets"))))
            .put(JSONObject().put("index", 3).put("id", "terminal").put("title", "Live Terminal")
                .put("features", JSONArray(listOf("Filter chips (All/Errors/MCP/Godot)", "Scroll lock", "Search box", "Run shortcut", "Copy filtered logs", "Clear logs"))))

        return JSONObject()
            .put("ok", true)
            .put("activeProject", ProjectManager.activeSlug(context))
            .put("activeScene", state.activeScene)
            .put("isServerRunning", state.isServerRunning)
            .put("isGodotRunning", state.isGodotRunning)
            .put("mainActivityVisible", AppScreenCapture.hasActiveActivity())
            .put("mcpEndpoint", "http://${state.host}:${state.port}/mcp")
            .put("vibeBridgeEndpoint", "tcp://127.0.0.1:8766")
            .put("tabs", tabs)
            .put("processes", JSONArray(listOf("com.vibegodot.app (UI + MCP server)", "com.vibegodot.app:godot_runner (Godot 4.3 + VibeBridge.gd v2 + in-run CAP/FPS overlay)")))
            .put("pendingFeedbackCount", state.pendingFeedbackCount)
            .put("tip", "Use navigate_tab(tab) + capture_app_screen(tab) for app UI inspection, and runtime_move_camera + capture_viewport for Godot 3D inspection.")
    }

    fun getGuideMarkdown(topic: String): String {
        val normalized = topic.trim().lowercase().ifBlank { "all" }
        val overview = """
# VibeGodot App Layout & Architecture
- **Main Process (`com.vibegodot.app`)**: Hosts the 4-tab Jetpack Compose UI (`mcp`, `editor`, `viewer`, `terminal`), Ktor CIO MCP server (`127.0.0.1:8765/mcp`), `ProjectManager` (`filesDir/projects/<slug>/`), `SnapshotStore` (30 pre-write backups/project), `ProjectValidator`, and `AppScreenCapture`.
- **Runner Process (`:godot_runner`)**: Runs `GodotRunnerActivity` (`org.godotengine:godot:4.3.0.stable`). On launch, `PckPacker` incrementally builds `filesDir/project.pck` (PCK v2 `GDPC`, SHA-256 cached) and mounts it via `--main-pack`.
- **Live Runtime Bridge (`VibeBridge.gd`)**: Autoload TCP JSON server on `127.0.0.1:8766`, proxied by MCP `runtime_*` tools so AI can inspect/tweak live nodes and camera without restarting.
- **Mobile Constraints**: Android 15 `arm64-v8a`, `gl_compatibility` (OpenGL ES 3.2). Keep draw calls reasonable (< 150–250 on mid-range Adreno), prefer `MultiMeshInstance3D` for foliage/rocks, avoid SDFGI/SSAO/volumetric fog.
""".trimIndent()

        val workflows = """
# AI Workflows
1. **Before Editing**: Call `get_project_info()` and `list_project_files()`. Never overwrite blind—read key files with `read_file` or inspect models with `inspect_model`.
2. **Safety**: Every `write_file`/`write_gdscript`/`delete_file` auto-snapshots the old file (`list_snapshots`, `rollback_snapshot`). Run `validate_project()` before `run_scene()`.
3. **3D Asset Inspection**: Upload `.glb` v2 or `.obj` via `upload_asset`, check bounds/tris/materials with `inspect_model(path)`, and show it to the user with `preview_model(path)` + `capture_app_screen(tab="viewer")`.
4. **Live Godot Visual Loop**: `run_scene("res://main.tscn")` -> wait 3.5–4.5s -> `get_terminal_logs(60)` -> `runtime_stats()` -> `runtime_move_camera(position, look_at)` + `capture_viewport()` from multiple angles -> tweak live with `runtime_set_node` -> persist winning values into scripts/`level.json`.
5. **App UI Verification**: Use `navigate_tab("mcp"|"editor"|"viewer"|"terminal")` + `capture_app_screen()`.
""".trimIndent()

        val schemas = """
# Schemas
## `res://level.json` (read by `MapLoader.gd`)
```json
{
  "name": "World Name",
  "sun_energy": 1.35,
  "fog": { "enabled": true, "density": 0.014, "color": "#47668F" },
  "camera": { "position": [0, 8, 22], "look_at": [0, 1.5, 0] },
  "models": [
    { "name": "Tower", "path": "res://assets/tower.glb", "position": [0,0,0], "rotation_deg": [0,0,0], "scale": [1,1,1], "auto_ground": true, "ground_y": 0.0, "spin_speed": 0.0 }
  ],
  "props": [
    { "name": "Crate", "type": "box|sphere|cylinder", "position": [2,1,0], "size": [1,1,1], "color": "#FFB74D", "metallic": 0.1, "roughness": 0.55, "spin_speed": 0.0 }
  ]
}
```
## `VibeBridge` live commands (proxied via `runtime_*` MCP tools)
- `runtime_scene_tree()`: hierarchy with `name`, `type`, `pos`, `children`.
- `runtime_stats()`: `fps`, `draw_calls`, `objects_drawn`, `primitives`, `frame_process_ms`, `frame_physics_ms`, `static_memory_mb`, `video_mem_mb`, `texture_mem_mb`, `buffer_mem_mb`, `node_count`, `camera`.
- Feedback Inbox: `get_feedback_queue()`, `get_latest_feedback(id?)`, `ack_feedback(id)`.
- `runtime_get_node(path, prop?)` / `runtime_set_node(path, prop, value)`.
- `runtime_move_camera(position, look_at | rotation_deg)`.
- `runtime_eval(code)`: GDScript `Expression` with variables `(root, tree, cam)`.
""".trimIndent()

        val openWorld = """
# HQ Open-World Map Playbook (Godot 4.3 Mobile GL Compatibility)
1. **Terrain**: Build a procedural `ArrayMesh` heightfield via `FastNoiseLite` (`TYPE_SIMPLEX_SMOOTH`, 4–5 octaves, ridged mask for mountains, flat center clearing for HQ/spawn). Grid resolution `96x96`–`128x128` across `240m–360m` gives great silhouette with low vertex cost. Compute smooth vertex normals, apply **vertex colors** by elevation + slope (sand/water edge -> lush grass -> rocky cliff -> snow peak), and attach `create_trimesh_collision()`.
2. **Sky, Lighting & Atmosphere**: Use `ProceduralSkyMaterial` (warm horizon, deeper zenith), one `DirectionalLight3D` (warm sun, `shadow_enabled = false` or low-res if needed), `ambient_light_source = 3` (sky), and **exponential fog** (`fog_mode = 0`, `fog_density = 0.004–0.01`) whose `fog_light_color` closely matches `sky_horizon_color` so terrain dissolves naturally with zero boxy edge.
3. **Water**: Large semi-transparent/reflective-looking plane at sea level (`y = water_y`) with subtle animated normal/color drift via a lightweight GL Compatibility shader or `StandardMaterial3D` (`roughness = 0.12`, `metallic = 0.2`, `transparency = ALPHA`).
4. **Foliage & Props via `MultiMeshInstance3D`**: Batch 200–600 trees (layered cone/sphere trunks + canopy), rocks, grass tufts, and ruins in **3–6 `MultiMeshInstance3D` nodes** instead of hundreds of individual `MeshInstance3D` nodes! This keeps draw calls tiny (< 30) and FPS locked at 60 on Adreno 612.
5. **Landmarks & Composition**: Place 1–3 clear focal landmarks (watchtower, ruin arch, shrine, village huts, campfire glow via 1–2 `OmniLight3D`s) plus a winding dirt path mask leading the eye from spawn.
6. **Camera & Feel**: Touch fly-cam (1-finger look, 2-finger pinch dolly) starting at a dramatic elevated hero vantage looking across the valley toward the main landmark. Add subtle ambient motion (floating clouds/birds/water shimmer/rotating beacon).
7. **Verification**: Run `validate_project()`, launch with `run_scene()`, inspect `runtime_stats()` (check FPS & draw calls) and `get_terminal_logs()`. Capture at least 3 angles using `runtime_move_camera` + `capture_viewport()`:
   - Hero overview shot
   - Ground-level player perspective (check terrain grounding & tree placement)
   - High top-down / opposite side (check seams, water height, sky horizon)
   Fix any visual flaws before finishing!
""".trimIndent()

        val sculpting = """
# Native 3D Sculpting Playbook (Offline GLB v2)
Use `sculpt_batch` to build an entire detailed, multi-material `.glb` prop in **one MCP call**!
- **Base & constructive parts (`primitive`)**:
  - `sphere`, `icosphere` (`subdivisions: 0..4`), `box` (`size_x/y/z`, `subdivisions`), `cylinder` (`radius_top/bottom`, `height`), `cone`, `torus` (`major_radius`, `minor_radius`), `capsule`, `plane`
  - `lathe`: `profile: [[r, y], ...]` spun around Y (great for pillars, cauldrons, pagodas, lanterns, vases, bottles)
  - `tube`: `pts: [[x,y,z], ...]`, `radii: [r0, r1, ...]` (great for dragon coils, branches, horns, handles, cables)
- **PBR Materials per part**: `material_name`, `color` (`#hex`), `metallic`, `roughness`, `emissive`, `emissive_strength`, `alpha`, `double_sided`.
- **Organic sculpting**: `sculpt_brush` (`inflate|deflate|push|grab|smooth|flatten|pinch|crease|clay`, `symmetry_x/y/z`) and `sculpt_op` (`subdivide`, `noise_displace`, `smooth_all`, `auto_ground`, `center`, `scale`, `rotate`, `translate`, `set_material`).
- **Starter templates**: `rock`, `pillar`, `lantern`, `cauldron`, `tree_trunk` (plus `sphere`, `icosphere`, `box`, `cylinder`, `cone`, `torus`, `capsule`, `plane`, `lathe`, `tube`).
- **When to use `sculta_*` vs `sculpt_*`**:
  - Use **`sculta_eval`** (pure-Rust B-rep CAD) for hard-surface **vehicles, buildings, windows, archways, weapons, mechanical parts** with real Boolean cuts/bevels/shells (`box(4,2,0.4) | cut(cyl(0.5,1))`).
  - Use **`sculpt_batch` / `sculpt_*`** for organic **rocks, boulders, tree trunks, terrain props, creatures**, and live touch sculpting.
- **Limits**: Safe mobile cap of `60,000` triangles (`sculpt_info` reports current verts/tris/bounds/materials).
- **Export**: `sculpt_export(path="res://assets/my_prop.glb", preview=true)` writes a compact, multi-material GLB v2 straight into the project and refreshes Tab 3!
""".trimIndent()

        val sandbox = """
# Sandbox Test Lab, Switchable Physics, Skeletons & 2-Way Sidebar
## 1. Isolated Sandbox (`res://scenes/sandbox/test_arena.tscn`)
- `run_sandbox(mode="character"|"vehicle"|"prop", asset_path="res://assets/models/...", engine="arcade_default|low_grav_wuxia|heavy_sim")`
- **character**: grid floor, stairs, jump ledges, ramp, moving platform, `1.75m` scale dummy, touch D-pad + Jump/Run.
- **vehicle**: tuned arcade raycast suspension rig, launch ramp, speed bumps, slalom cones, rigidbody **crash wall**, gas/brake/steer pedals.
- **prop**: studio turntable + `1.75m` human scale dummy for scale & normal checks.

## 2. Live Editable & Switchable Physics (`res://data/physics_presets.json`)
- Read live state: `runtime_get_physics()`
- Patch live (no restart!): `runtime_set_physics(params={...}, save_preset=true)`
- Editable groups: `world` (`gravity`, `time_scale`, `bounce`, `friction`), `character` (`move_speed`, `sprint_multiplier`, `jump_velocity`, `acceleration`, `air_control`, `max_slope_deg`, `height`, `radius`), `vehicle` (`mass`, `engine_force`, `max_speed`, `brake_force`, `max_steer_deg`, `turn_speed`, `suspension_stiffness`, `suspension_damping`, `suspension_rest`, `tire_grip`, `center_of_mass_y`, `crash_impulse`), `active_engine`.
- **Custom Sidebar Sliders**: Add items to `custom_sliders` in `res://data/physics_presets.json` (`[{"label":"Drift Boost","group":"vehicle","key":"engine_force","min":5,"max":45,"value":22}]`) and they auto-render inside the user's **LAB -> PHYS** sidebar!
- **Custom Physics Engines / C++**: For custom GDScript engines, extend `res://scripts/core/PhysicsRig.gd` or `res://scripts/actors/SandboxManager.gd` and register a new `active_engine` mode. Native C++/GDExtension physics engines can be compiled via GitHub Actions for `arm64-v8a` in Phase 2.

## 3. Skeleton, Bone & Animation Live Editing
- `runtime_get_skeleton(path?)` -> returns all `Skeleton3D` bones (`name`, `index`, `parent`, `pos`, `rot_deg`) and `AnimationPlayer` clip names.
- `runtime_set_bone(bone, position?, rotation_deg?, scale?)` -> live pose tweak.
- `runtime_play_anim(animation, action="play|pause|stop", speed?, seek?)` -> live animation preview.

## 4. 2-Way In-Run Sidebar Chat
- `get_agent_messages(unread_only=true, include_image=true, mark_read=false)` -> reads notes (+ optional PNG/camera/stats) sent from the **LAB -> CHAT** sidebar inside `:godot_runner`.
- `reply_to_agent_chat(text="Lowered center_of_mass_y to -0.45", status="applied")` -> posts reply straight back to the sidebar.

## 5. Godot Folder Convention
```text
res://scenes/ (main.tscn, sandbox/)
res://scripts/ (core/, actors/, world/)
res://assets/models/ (characters/, vehicles/, props/, env/)
res://assets/textures/ | res://assets/audio/
res://shaders/ | res://data/ (level.json, physics_presets.json, sandbox_session.json)
```
""".trimIndent()

        val performance = """
# Performance, `.gdshader` & Extension Decision Guide (Android 15)
Pick the **lightest layer** that hits target FPS on low-end mobile (Adreno 612, `gl_compatibility`):

1. **`.gdshader` (GPU first — zero rebuild)**:
   - Best for terrain triplanar blending, wind-sway foliage cards, animated water/foam, rim light, atmospheric fog, stylized shading.
   - Store under `res://shaders/`. Avoid desktop-only features (SDFGI, SSAO, volumetric fog).
2. **Typed `GDScript` + `MultiMeshInstance3D` (default)**:
   - Always use explicit static types (`var x: float`, `Vector3`, `PackedFloat32Array`) so code runs fast *and* translates 1-to-1 to C++ if a bottleneck ever appears.
   - Target `< 80–120` draw calls, `100k–250k` visible tris, `512px` compressed textures (`upload_asset(optimize=true, max_size=512)`).
3. **Godot 4.3 Asset Library Addons (`res://addons/`)**:
   - Pure GDScript plugins/shaders hot-load with zero APK rebuild. Check Godot 4.3 + `gl_compatibility` support before using.
4. **C++ / Rust GDExtension (`arm64-v8a` `.so` via GitHub Actions)**:
   - **Only use when explicitly requested OR when `runtime_stats()` proves a CPU bottleneck** (e.g., open-world chunk streaming, custom vehicle/destruction physics, hundreds of AI bots).
   - Port only the hot loop (50–150 lines), never the whole engine. On Android 15, native `.so` modules must be compiled in GitHub Actions into `app/src/main/jniLibs/arm64-v8a/` (never executed from `filesDir`).
5. **3D Asset Selection**:
   - `sculta_eval` (Rust CAD) -> hard-surface cars, buildings, archways, weapons, Booleans.
   - `sculpt_batch` / `sculpt_*` -> organic rocks, boulders, tree trunks, creatures, touch edits.
""".trimIndent()

        return when (normalized) {
            "overview" -> overview
            "workflows" -> workflows
            "schemas" -> schemas
            "open_world", "openworld", "hq", "map" -> openWorld
            "sculpting", "sculpt", "model", "glb" -> sculpting
            "sandbox", "physics", "skeleton", "lab", "chat" -> sandbox
            "performance", "shader", "gdshader", "cpp", "extension", "extensions" -> performance
            else -> listOf(overview, workflows, schemas, openWorld, sculpting, sandbox, performance).joinToString("\n\n---\n\n")
        }
    }

    private fun resource(uri: String, name: String, desc: String, mime: String): JSONObject =
        JSONObject()
            .put("uri", uri)
            .put("name", name)
            .put("description", desc)
            .put("mimeType", mime)
}
