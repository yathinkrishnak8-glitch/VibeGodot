extends Node3D

## SandboxManager — Isolated 3-mode Test Lab (character | vehicle | prop)
## Reads res://data/sandbox_session.json and res://data/physics_presets.json.
## All parameters, physics engines/profiles, and loaded GLB skeleton bones are live-editable via VibeBridge v3.

const SESSION_PATH := "res://data/sandbox_session.json"
const PhysicsRig := preload("res://scripts/core/PhysicsRig.gd")

var mode: String = "character"
var asset_path: String = ""
var physics_cfg: Dictionary = {}
var active_engine: String = "arcade_default"

var _cam: Camera3D = null
var _actor: Node3D = null
var _prop_root: Node3D = null
var _crash_root: Node3D = null
var _moving_plat: Node3D = null
var _plat_time: float = 0.0

# Input state (updated by touch HUD or external scripts)
var input_move: Vector2 = Vector2.ZERO
var input_jump: bool = false
var input_sprint: bool = false
var input_throttle: float = 0.0
var input_steer: float = 0.0
var input_brake: bool = false

# Vehicle state (arcade raycast suspension rig)
var _veh_pos: Vector3 = Vector3(0.0, 1.2, 0.0)
var _veh_vel: Vector3 = Vector3.ZERO
var _veh_yaw: float = 0.0
var _veh_body: RigidBody3D = null
var _veh_wheels: Array[MeshInstance3D] = []

# Character state
var _char_body: CharacterBody3D = null
var _char_yaw: float = 0.0
var _char_cam_yaw: float = 0.0
var _char_cam_pitch: float = -0.25
var _drag_look_id: int = -1
var _prop_spin_yaw: float = 0.4

func _ready() -> void:
	physics_cfg = PhysicsRig.load_config()
	active_engine = str(physics_cfg.get("active_engine", "arcade_default"))
	PhysicsRig.apply_world(physics_cfg)
	_load_session()
	_build_lighting()
	_build_mode_arena()
	_build_touch_hud()
	print("[Sandbox] Ready mode=", mode, " engine=", active_engine, " asset=", asset_path)

func _load_session() -> void:
	if not FileAccess.file_exists(SESSION_PATH):
		return
	var f := FileAccess.open(SESSION_PATH, FileAccess.READ)
	if f == null:
		return
	var parsed = JSON.parse_string(f.get_as_text())
	f.close()
	if typeof(parsed) == TYPE_DICTIONARY:
		mode = str(parsed.get("mode", mode)).to_lower()
		asset_path = str(parsed.get("asset_path", ""))
		var override_phys = parsed.get("physics", null)
		if typeof(override_phys) == TYPE_DICTIONARY:
			PhysicsRig.apply_patch(physics_cfg, override_phys)
		if parsed.has("engine"):
			active_engine = str(parsed.get("engine", active_engine))

func _build_lighting() -> void:
	var env_node := WorldEnvironment.new()
	var env := Environment.new()
	var sky := Sky.new()
	var mat := ProceduralSkyMaterial.new()
	mat.sky_top_color = Color(0.14, 0.24, 0.42)
	mat.sky_horizon_color = Color(0.45, 0.56, 0.68)
	mat.ground_bottom_color = Color(0.12, 0.14, 0.18)
	mat.ground_horizon_color = Color(0.32, 0.38, 0.45)
	sky.sky_material = mat
	env.sky = sky
	env.background_mode = Environment.BG_SKY
	env.ambient_light_source = Environment.AMBIENT_SOURCE_SKY
	env.ambient_light_energy = 0.7
	env.fog_enabled = true
	env.fog_density = 0.0045
	env.fog_light_color = Color(0.42, 0.52, 0.64)
	env_node.environment = env
	add_child(env_node)

	var sun := DirectionalLight3D.new()
	sun.rotation_degrees = Vector3(-48.0, 38.0, 0.0)
	sun.light_energy = 1.3
	sun.shadow_enabled = false
	add_child(sun)

	_cam = Camera3D.new()
	_cam.current = true
	_cam.fov = 60.0
	_cam.far = 300.0
	add_child(_cam)

func _build_mode_arena() -> void:
	# Shared static ground plane with crisp grid material
	var floor_body := StaticBody3D.new()
	floor_body.name = "Ground"
	var floor_mesh := MeshInstance3D.new()
	var plane := PlaneMesh.new()
	plane.size = Vector2(140.0, 140.0)
	floor_mesh.mesh = plane
	var floor_mat := StandardMaterial3D.new()
	floor_mat.albedo_color = Color(0.18, 0.22, 0.28) if mode != "prop" else Color(0.14, 0.16, 0.20)
	floor_mat.roughness = 0.85
	floor_mesh.material_override = floor_mat
	floor_body.add_child(floor_mesh)
	var floor_col := CollisionShape3D.new()
	var box_sh := BoxShape3D.new()
	box_sh.size = Vector3(140.0, 1.0, 140.0)
	floor_col.shape = box_sh
	floor_col.position = Vector3(0.0, -0.5, 0.0)
	floor_body.add_child(floor_col)
	add_child(floor_body)

	# Visual meter grid lines (single lightweight mesh)
	_add_grid_lines(60.0, 2.0, Color(0.28, 0.45, 0.65, 0.35))

	match mode:
		"vehicle":
			_build_vehicle_course()
			_spawn_vehicle()
		"prop":
			_build_prop_studio()
		_:
			mode = "character"
			_build_character_course()
			_spawn_character()

func _add_grid_lines(extent: float, step: float, col: Color) -> void:
	var im := ImmediateMesh.new()
	var mi := MeshInstance3D.new()
	var m := StandardMaterial3D.new()
	m.shading_mode = BaseMaterial3D.SHADING_MODE_UNSHADED
	m.albedo_color = col
	m.transparency = BaseMaterial3D.TRANSPARENCY_ALPHA
	mi.material_override = m
	im.surface_begin(Mesh.PRIMITIVE_LINES)
	var x: float = -extent
	while x <= extent:
		im.surface_add_vertex(Vector3(x, 0.02, -extent))
		im.surface_add_vertex(Vector3(x, 0.02, extent))
		im.surface_add_vertex(Vector3(-extent, 0.02, x))
		im.surface_add_vertex(Vector3(extent, 0.02, x))
		x += step
	im.surface_end()
	mi.mesh = im
	add_child(mi)

func _add_static_box(label: String, pos: Vector3, size: Vector3, color: Color, rot_deg: Vector3 = Vector3.ZERO) -> StaticBody3D:
	var sb := StaticBody3D.new()
	sb.name = label
	sb.position = pos
	sb.rotation_degrees = rot_deg
	var mi := MeshInstance3D.new()
	var bm := BoxMesh.new()
	bm.size = size
	mi.mesh = bm
	var mat := StandardMaterial3D.new()
	mat.albedo_color = color
	mat.roughness = 0.72
	mi.material_override = mat
	sb.add_child(mi)
	var cs := CollisionShape3D.new()
	var sh := BoxShape3D.new()
	sh.size = size
	cs.shape = sh
	sb.add_child(cs)
	add_child(sb)
	return sb

func _add_scale_dummy(pos: Vector3) -> void:
	var root := Node3D.new()
	root.name = "ScaleDummy_175cm"
	root.position = pos
	var body := MeshInstance3D.new()
	var cap := CapsuleMesh.new()
	cap.radius = 0.24
	cap.height = 1.75
	body.mesh = cap
	body.position = Vector3(0.0, 0.875, 0.0)
	var mat := StandardMaterial3D.new()
	mat.albedo_color = Color(0.95, 0.55, 0.22)
	mat.roughness = 0.6
	body.material_override = mat
	root.add_child(body)
	add_child(root)

func _build_character_course() -> void:
	_add_scale_dummy(Vector3(2.8, 0.0, 0.0))
	# Stairs
	for i in range(6):
		var h: float = 0.28 * float(i + 1)
		_add_static_box("Step_%d" % i, Vector3(-5.0, h * 0.5, -3.0 - float(i) * 0.9), Vector3(3.0, h, 0.9), Color(0.32, 0.42, 0.55))
	# Jump ledges
	_add_static_box("LedgeLow", Vector3(5.5, 0.5, -5.0), Vector3(3.2, 1.0, 3.0), Color(0.28, 0.55, 0.48))
	_add_static_box("LedgeMid", Vector3(5.5, 1.0, -9.5), Vector3(3.2, 2.0, 3.0), Color(0.25, 0.48, 0.62))
	_add_static_box("LedgeHigh", Vector3(5.5, 1.5, -14.5), Vector3(3.2, 3.0, 3.0), Color(0.45, 0.35, 0.62))
	# Angled ramp
	_add_static_box("Ramp", Vector3(-10.0, 1.1, -6.0), Vector3(4.0, 0.4, 9.0), Color(0.55, 0.46, 0.30), Vector3(16.0, 0.0, 0.0))
	# Moving platform
	_moving_plat = _add_static_box("MovingPlatform", Vector3(0.0, 1.2, -11.0), Vector3(3.6, 0.4, 3.6), Color(0.35, 0.78, 0.92))

func _spawn_character() -> void:
	var ccfg: Dictionary = physics_cfg.get("character", {})
	var ch: float = float(ccfg.get("height", 1.75))
	var cr: float = float(ccfg.get("radius", 0.35))
	var cb := CharacterBody3D.new()
	cb.name = "TestCharacter"
	cb.position = Vector3(0.0, 0.2, 4.0)
	cb.floor_max_angle = deg_to_rad(float(ccfg.get("max_slope_deg", 48.0)))

	var col := CollisionShape3D.new()
	var cap := CapsuleShape3D.new()
	cap.radius = cr
	cap.height = ch
	col.shape = cap
	col.position = Vector3(0.0, ch * 0.5, 0.0)
	cb.add_child(col)

	var loaded := _try_load_glb(asset_path)
	if loaded != null:
		loaded.name = "CharacterModel"
		cb.add_child(loaded)
	else:
		var mi := MeshInstance3D.new()
		var cm := CapsuleMesh.new()
		cm.radius = cr
		cm.height = ch
		mi.mesh = cm
		mi.position = Vector3(0.0, ch * 0.5, 0.0)
		var mat := StandardMaterial3D.new()
		mat.albedo_color = Color(0.28, 0.85, 0.72)
		mi.material_override = mat
		cb.add_child(mi)
		# Visor so facing direction is obvious
		var visor := MeshInstance3D.new()
		var vb := BoxMesh.new()
		vb.size = Vector3(0.42, 0.14, 0.2)
		visor.mesh = vb
		visor.position = Vector3(0.0, ch * 0.78, -cr * 0.75)
		cb.add_child(visor)

	_char_body = cb
	_actor = cb
	add_child(cb)

func _build_vehicle_course() -> void:
	_add_scale_dummy(Vector3(5.0, 0.0, 2.0))
	# Launch ramp
	_add_static_box("LaunchRamp", Vector3(0.0, 0.65, -18.0), Vector3(6.5, 0.4, 8.0), Color(0.75, 0.55, 0.22), Vector3(14.0, 0.0, 0.0))
	# Speed bumps
	for i in range(3):
		_add_static_box("Bump_%d" % i, Vector3(-9.0, 0.18, -8.0 - float(i) * 4.5), Vector3(5.0, 0.36, 1.0), Color(0.9, 0.75, 0.18))
	# Slalom cones
	for i in range(4):
		var cone := MeshInstance3D.new()
		var cm := CylinderMesh.new()
		cm.top_radius = 0.05
		cm.bottom_radius = 0.35
		cm.height = 0.9
		cone.mesh = cm
		cone.position = Vector3(8.0 + (1.8 if i % 2 == 0 else -1.8), 0.45, -6.0 - float(i) * 5.0)
		var mat := StandardMaterial3D.new()
		mat.albedo_color = Color(0.96, 0.35, 0.16)
		cone.material_override = mat
		add_child(cone)
	_build_crash_wall()

func _build_crash_wall() -> void:
	if _crash_root != null:
		_crash_root.queue_free()
	_crash_root = Node3D.new()
	_crash_root.name = "CrashWall"
	add_child(_crash_root)
	var vcfg: Dictionary = physics_cfg.get("vehicle", {})
	var mass_val: float = maxf(2.0, float(vcfg.get("mass", 1200.0)) * 0.025)
	for row in range(4):
		for col_i in range(5):
			var rb := RigidBody3D.new()
			rb.name = "Crate_%d_%d" % [row, col_i]
			rb.mass = mass_val
			rb.position = Vector3(-3.2 + float(col_i) * 1.6, 0.6 + float(row) * 1.25, -36.0)
			var cs := CollisionShape3D.new()
			var sh := BoxShape3D.new()
			sh.size = Vector3(1.2, 1.2, 1.2)
			cs.shape = sh
			rb.add_child(cs)
			var mi := MeshInstance3D.new()
			var bm := BoxMesh.new()
			bm.size = Vector3(1.2, 1.2, 1.2)
			mi.mesh = bm
			var mat := StandardMaterial3D.new()
			mat.albedo_color = Color(0.85, 0.48, 0.25) if (row + col_i) % 2 == 0 else Color(0.32, 0.60, 0.85)
			mi.material_override = mat
			rb.add_child(mi)
			_crash_root.add_child(rb)

func _spawn_vehicle() -> void:
	var vcfg: Dictionary = physics_cfg.get("vehicle", {})
	var vb := RigidBody3D.new()
	vb.name = "TestVehicle"
	vb.mass = maxf(50.0, float(vcfg.get("mass", 1200.0)))
	vb.position = Vector3(0.0, 1.1, 4.0)
	vb.center_of_mass_mode = RigidBody3D.CENTER_OF_MASS_MODE_CUSTOM
	vb.center_of_mass = Vector3(0.0, float(vcfg.get("center_of_mass_y", -0.25)), 0.0)
	vb.linear_damp = 0.25
	vb.angular_damp = 1.6

	var col := CollisionShape3D.new()
	var sh := BoxShape3D.new()
	sh.size = Vector3(2.0, 1.1, 4.2)
	col.shape = sh
	col.position = Vector3(0.0, 0.65, 0.0)
	vb.add_child(col)

	var loaded := _try_load_glb(asset_path)
	if loaded != null:
		loaded.name = "VehicleModel"
		vb.add_child(loaded)
	else:
		var chassis := MeshInstance3D.new()
		var bm := BoxMesh.new()
		bm.size = Vector3(2.0, 0.72, 4.2)
		chassis.mesh = bm
		chassis.position = Vector3(0.0, 0.55, 0.0)
		var mat := StandardMaterial3D.new()
		mat.albedo_color = Color(0.22, 0.62, 0.96)
		mat.metallic = 0.45
		mat.roughness = 0.32
		chassis.material_override = mat
		vb.add_child(chassis)
		var cabin := MeshInstance3D.new()
		var cbm := BoxMesh.new()
		cbm.size = Vector3(1.75, 0.55, 2.0)
		cabin.mesh = cbm
		cabin.position = Vector3(0.0, 1.12, 0.15)
		var cmat := StandardMaterial3D.new()
		cmat.albedo_color = Color(0.10, 0.14, 0.20)
		cmat.roughness = 0.18
		cabin.material_override = cmat
		vb.add_child(cabin)

	_veh_wheels.clear()
	var w_offsets: Array[Vector3] = [
		Vector3(-1.05, 0.38, -1.35),
		Vector3(1.05, 0.38, -1.35),
		Vector3(-1.05, 0.38, 1.35),
		Vector3(1.05, 0.38, 1.35),
	]
	for off in w_offsets:
		var wm := MeshInstance3D.new()
		var cyl := CylinderMesh.new()
		cyl.top_radius = 0.38
		cyl.bottom_radius = 0.38
		cyl.height = 0.28
		wm.mesh = cyl
		wm.position = off
		wm.rotation_degrees = Vector3(0.0, 0.0, 90.0)
		var wmat := StandardMaterial3D.new()
		wmat.albedo_color = Color(0.10, 0.11, 0.13)
		wmat.roughness = 0.9
		wm.material_override = wmat
		vb.add_child(wm)
		_veh_wheels.append(wm)

	_veh_body = vb
	_actor = vb
	add_child(vb)

func _build_prop_studio() -> void:
	_add_scale_dummy(Vector3(2.0, 0.0, 0.0))
	var plinth := _add_static_box("Turntable", Vector3(0.0, 0.12, 0.0), Vector3(3.0, 0.24, 3.0), Color(0.22, 0.27, 0.35))
	plinth.name = "Turntable"
	_prop_root = Node3D.new()
	_prop_root.name = "PropContainer"
	_prop_root.position = Vector3(0.0, 0.25, 0.0)
	add_child(_prop_root)
	var loaded := _try_load_glb(asset_path)
	if loaded != null:
		_prop_root.add_child(loaded)
	else:
		var mi := MeshInstance3D.new()
		var tm := TorusMesh.new()
		tm.inner_radius = 0.45
		tm.outer_radius = 0.95
		mi.mesh = tm
		mi.position = Vector3(0.0, 0.95, 0.0)
		var mat := StandardMaterial3D.new()
		mat.albedo_color = Color(0.42, 0.85, 0.72)
		mat.metallic = 0.2
		mat.roughness = 0.35
		mi.material_override = mat
		_prop_root.add_child(mi)
	_cam.position = Vector3(3.8, 2.2, 4.4)
	_cam.look_at(Vector3(0.4, 1.0, 0.0), Vector3.UP)

func _try_load_glb(path: String) -> Node3D:
	if path.is_empty():
		return null
	var full: String = path if path.begins_with("res://") else "res://" + path
	if not FileAccess.file_exists(full):
		return null
	var doc := GLTFDocument.new()
	var state := GLTFState.new()
	var err := doc.append_from_file(full, state)
	if err != OK:
		push_warning("[Sandbox] GLTF load failed for " + full + " err=" + str(err))
		return null
	var root := doc.generate_scene(state)
	if root is Node3D:
		return root as Node3D
	return null

func apply_physics_patch(patch: Dictionary) -> Dictionary:
	PhysicsRig.apply_patch(physics_cfg, patch)
	if patch.has("active_engine"):
		active_engine = str(patch.get("active_engine", active_engine))
	if _char_body != null:
		var ccfg: Dictionary = physics_cfg.get("character", {})
		_char_body.floor_max_angle = deg_to_rad(float(ccfg.get("max_slope_deg", 48.0)))
	if _veh_body != null:
		var vcfg: Dictionary = physics_cfg.get("vehicle", {})
		_veh_body.mass = maxf(50.0, float(vcfg.get("mass", 1200.0)))
		_veh_body.center_of_mass = Vector3(0.0, float(vcfg.get("center_of_mass_y", -0.25)), 0.0)
	return physics_cfg

func get_physics_state() -> Dictionary:
	var out: Dictionary = physics_cfg.duplicate(true)
	out["active_engine"] = active_engine
	out["mode"] = mode
	out["asset_path"] = asset_path
	return out

func reset_arena() -> void:
	if mode == "vehicle":
		if _veh_body != null:
			_veh_body.global_position = Vector3(0.0, 1.1, 4.0)
			_veh_body.rotation = Vector3.ZERO
			_veh_body.linear_velocity = Vector3.ZERO
			_veh_body.angular_velocity = Vector3.ZERO
		_build_crash_wall()
	elif mode == "character" and _char_body != null:
		_char_body.global_position = Vector3(0.0, 0.2, 4.0)
		_char_body.velocity = Vector3.ZERO
	elif mode == "prop" and _prop_root != null:
		_prop_spin_yaw = 0.4

func _physics_process(delta: float) -> void:
	var wcfg: Dictionary = physics_cfg.get("world", {})
	var gravity: float = float(wcfg.get("gravity", 9.8))

	if _moving_plat != null:
		_plat_time += delta
		_moving_plat.position.x = sin(_plat_time * 1.1) * 4.5

	if mode == "character" and _char_body != null:
		_step_character(delta, gravity)
	elif mode == "vehicle" and _veh_body != null:
		_step_vehicle(delta)
	elif mode == "prop" and _prop_root != null:
		_prop_spin_yaw += delta * 0.45
		_prop_root.rotation.y = _prop_spin_yaw

func _step_character(delta: float, gravity: float) -> void:
	var ccfg: Dictionary = physics_cfg.get("character", {})
	var speed: float = float(ccfg.get("move_speed", 6.5))
	if input_sprint:
		speed *= float(ccfg.get("sprint_multiplier", 1.65))
	var jump_v: float = float(ccfg.get("jump_velocity", 6.2))
	var accel: float = float(ccfg.get("acceleration", 18.0))

	if not _char_body.is_on_floor():
		_char_body.velocity.y -= gravity * delta
	elif input_jump:
		_char_body.velocity.y = jump_v
		input_jump = false

	var move_dir := Vector3(input_move.x, 0.0, input_move.y)
	if move_dir.length_squared() > 0.001:
		move_dir = move_dir.rotated(Vector3.UP, _char_cam_yaw).normalized()
		_char_yaw = lerp_angle(_char_yaw, atan2(-move_dir.x, -move_dir.z), clampf(delta * 10.0, 0.0, 1.0))
		_char_body.rotation.y = _char_yaw

	var target_vx: float = move_dir.x * speed
	var target_vz: float = move_dir.z * speed
	var rate: float = accel if _char_body.is_on_floor() else accel * float(ccfg.get("air_control", 0.45))
	_char_body.velocity.x = move_toward(_char_body.velocity.x, target_vx, rate * delta)
	_char_body.velocity.z = move_toward(_char_body.velocity.z, target_vz, rate * delta)
	_char_body.move_and_slide()

	# Smooth 3rd-person follow cam
	var focus: Vector3 = _char_body.global_position + Vector3(0.0, 1.4, 0.0)
	var offset: Vector3 = Vector3(0.0, 0.0, 6.2).rotated(Vector3.RIGHT, _char_cam_pitch).rotated(Vector3.UP, _char_cam_yaw)
	_cam.global_position = _cam.global_position.lerp(focus + offset, clampf(delta * 8.0, 0.0, 1.0))
	_cam.look_at(focus, Vector3.UP)

func _step_vehicle(delta: float) -> void:
	var vcfg: Dictionary = physics_cfg.get("vehicle", {})
	var mass_v: float = maxf(50.0, _veh_body.mass)
	var engine: float = float(vcfg.get("engine_force", 18.0))
	var max_spd: float = float(vcfg.get("max_speed", 26.0))
	var turn_spd: float = float(vcfg.get("turn_speed", 2.6))
	var grip: float = float(vcfg.get("tire_grip", 6.5))
	var brake: float = float(vcfg.get("brake_force", 22.0))
	var k_susp: float = float(vcfg.get("suspension_stiffness", 34.0))
	var k_damp: float = float(vcfg.get("suspension_damping", 4.8))
	var rest: float = float(vcfg.get("suspension_rest", 0.55))

	var space := get_world_3d().direct_space_state
	var up: Vector3 = _veh_body.global_transform.basis.y
	var fwd: Vector3 = -_veh_body.global_transform.basis.z
	var right: Vector3 = _veh_body.global_transform.basis.x
	var grounded: int = 0

	# 4-corner raycast spring-damper suspension (smooth on mobile)
	var corners: Array[Vector3] = [
		Vector3(-0.9, 0.4, -1.3),
		Vector3(0.9, 0.4, -1.3),
		Vector3(-0.9, 0.4, 1.3),
		Vector3(0.9, 0.4, 1.3),
	]
	for i in range(4):
		var start_w: Vector3 = _veh_body.to_global(corners[i])
		var end_w: Vector3 = start_w - up * (rest + 0.45)
		var q := PhysicsRayQueryParameters3D.create(start_w, end_w)
		q.exclude = [_veh_body.get_rid()]
		var hit: Dictionary = space.intersect_ray(q)
		if not hit.is_empty():
			grounded += 1
			var dist: float = start_w.distance_to(hit["position"])
			var comp: float = clampf((rest + 0.45) - dist, 0.0, rest + 0.45)
			var pt_vel: Vector3 = _veh_body.linear_velocity + _veh_body.angular_velocity.cross(start_w - _veh_body.global_position)
			var vel_up: float = pt_vel.dot(up)
			var force_mag: float = maxf(0.0, comp * k_susp - vel_up * k_damp) * mass_v * 0.25
			_veh_body.apply_force(up * force_mag, start_w - _veh_body.global_position)
			if i < _veh_wheels.size():
				_veh_wheels[i].position.y = corners[i].y - dist + 0.38

	if grounded > 0:
		var fwd_spd: float = _veh_body.linear_velocity.dot(fwd)
		if absf(input_throttle) > 0.01 and absf(fwd_spd) < max_spd:
			_veh_body.apply_central_force(fwd * input_throttle * engine * mass_v)
		if input_brake:
			_veh_body.apply_central_force(-_veh_body.linear_velocity.normalized() * brake * mass_v)
		# Lateral tire grip
		var lat_spd: float = _veh_body.linear_velocity.dot(right)
		_veh_body.apply_central_force(-right * lat_spd * grip * mass_v * 0.3)
		# Steering torque scaled by speed
		if absf(input_steer) > 0.01:
			var steer_sign: float = -1.0 if fwd_spd >= -0.2 else 1.0
			_veh_body.apply_torque(up * input_steer * steer_sign * turn_spd * mass_v * clampf(absf(fwd_spd) / 6.0, 0.25, 1.0))

	# Chase camera
	var target_cam: Vector3 = _veh_body.global_position - fwd * 9.0 + Vector3(0.0, 4.2, 0.0)
	_cam.global_position = _cam.global_position.lerp(target_cam, clampf(delta * 6.0, 0.0, 1.0))
	_cam.look_at(_veh_body.global_position + Vector3(0.0, 1.0, 0.0), Vector3.UP)

func _build_touch_hud() -> void:
	if mode == "prop":
		return
	var layer := CanvasLayer.new()
	layer.name = "SandboxControls"
	add_child(layer)

	var root_ui := Control.new()
	root_ui.set_anchors_preset(Control.PRESET_FULL_RECT)
	root_ui.mouse_filter = Control.MOUSE_FILTER_IGNORE
	layer.add_child(root_ui)

	if mode == "character":
		_make_hold_btn(root_ui, "◀", Vector2(24, -140), Vector2(68, 68), func(d): input_move.x = -1.0 if d else 0.0)
		_make_hold_btn(root_ui, "▶", Vector2(168, -140), Vector2(68, 68), func(d): input_move.x = 1.0 if d else 0.0)
		_make_hold_btn(root_ui, "▲", Vector2(96, -212), Vector2(68, 68), func(d): input_move.y = -1.0 if d else 0.0)
		_make_hold_btn(root_ui, "▼", Vector2(96, -68), Vector2(68, 68), func(d): input_move.y = 1.0 if d else 0.0)
		_make_hold_btn(root_ui, "JUMP", Vector2(-120, -110), Vector2(88, 68), _on_jump_btn, true)
		_make_hold_btn(root_ui, "RUN", Vector2(-216, -110), Vector2(84, 68), func(d): input_sprint = d, true)
	else:
		_make_hold_btn(root_ui, "◀", Vector2(24, -115), Vector2(78, 74), func(d): input_steer = -1.0 if d else 0.0)
		_make_hold_btn(root_ui, "▶", Vector2(114, -115), Vector2(78, 74), func(d): input_steer = 1.0 if d else 0.0)
		_make_hold_btn(root_ui, "GAS", Vector2(-118, -115), Vector2(90, 78), func(d): input_throttle = 1.0 if d else 0.0, true)
		_make_hold_btn(root_ui, "REV", Vector2(-216, -115), Vector2(86, 78), func(d): input_throttle = -0.8 if d else 0.0, true)
		_make_hold_btn(root_ui, "BRK", Vector2(-168, -198), Vector2(86, 62), func(d): input_brake = d, true)

func _on_jump_btn(pressed: bool) -> void:
	if pressed:
		input_jump = true

func _make_hold_btn(parent: Control, label: String, offset: Vector2, size_px: Vector2, on_toggle: Callable, right_anchor: bool = false) -> void:
	var btn := Button.new()
	btn.text = label
	btn.custom_minimum_size = size_px
	if right_anchor:
		btn.anchor_left = 1.0
		btn.anchor_right = 1.0
	btn.anchor_top = 1.0
	btn.anchor_bottom = 1.0
	btn.offset_left = offset.x
	btn.offset_top = offset.y
	btn.offset_right = offset.x + size_px.x
	btn.offset_bottom = offset.y + size_px.y
	btn.modulate = Color(1.0, 1.0, 1.0, 0.72)
	btn.button_down.connect(func(): on_toggle.call(true))
	btn.button_up.connect(func(): on_toggle.call(false))
	parent.add_child(btn)

func _unhandled_input(event: InputEvent) -> void:
	if mode != "character":
		return
	if event is InputEventScreenTouch:
		var st := event as InputEventScreenTouch
		if st.pressed and st.position.x > get_viewport().get_visible_rect().size.x * 0.35:
			_drag_look_id = st.index
		elif not st.pressed and st.index == _drag_look_id:
			_drag_look_id = -1
	elif event is InputEventScreenDrag:
		var sd := event as InputEventScreenDrag
		if sd.index == _drag_look_id:
			_char_cam_yaw -= sd.relative.x * 0.006
			_char_cam_pitch = clampf(_char_cam_pitch - sd.relative.y * 0.005, -1.1, 0.25)
