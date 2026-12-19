extends Node3D

## VibeGodot MapLoader (v0.2.0):
## - Reads level.json configuration (environment, camera spawn/look_at, primitives, GLB/GLTF/OBJ models)
## - Loads runtime .glb / .gltf via GLTFDocument + GLTFState and .obj via pure GDScript ArrayMesh
## - Auto-generates trimesh collision, supports auto_ground and optional spin_speed
## - Mobile touch fly-cam (1-finger look, 2-finger pinch dolly) + WASD fallback

@export var level_json_path: String = "res://level.json"
@export var look_sensitivity: float = 0.0045
@export var pinch_speed: float = 0.035
@export var move_speed: float = 8.0

@onready var cam: Camera3D = $FlyCam
@onready var world_env: WorldEnvironment = $WorldEnvironment
@onready var sun: DirectionalLight3D = $Sun
@onready var level_root: Node3D = $LevelRoot

var _yaw: float = 0.0
var _pitch: float = -0.32
var _touches: Dictionary = {}
var _prev_pinch_dist: float = 0.0
var _spinners: Array[Dictionary] = []

func _ready() -> void:
	print("[VibeGodot] MapLoader ready — loading ", level_json_path)
	if cam:
		var rot := cam.rotation
		_pitch = rot.x
		_yaw = rot.y
	_load_level_json(level_json_path)
	_apply_camera_rotation()

func _load_level_json(path: String) -> void:
	if not FileAccess.file_exists(path):
		push_warning("[VibeGodot] Level JSON not found: " + path)
		return

	var text := FileAccess.get_file_as_string(path)
	var parser := JSON.new()
	if parser.parse(text) != OK or typeof(parser.data) != TYPE_DICTIONARY:
		push_error("[VibeGodot] Invalid JSON in " + path + ": " + parser.get_error_message())
		return

	var data: Dictionary = parser.data

	# Optional camera spawn / look_at
	if data.has("camera") and typeof(data["camera"]) == TYPE_DICTIONARY and cam:
		var cam_cfg: Dictionary = data["camera"]
		if cam_cfg.has("position"):
			cam.global_position = _vec3_from_array(cam_cfg["position"], cam.global_position)
		if cam_cfg.has("look_at"):
			var target := _vec3_from_array(cam_cfg["look_at"], Vector3.ZERO)
			cam.look_at(target, Vector3.UP)
			_pitch = clamp(cam.rotation.x, deg_to_rad(-85.0), deg_to_rad(85.0))
			_yaw = cam.rotation.y
		else:
			if cam_cfg.has("yaw_deg"):
				_yaw = deg_to_rad(float(cam_cfg["yaw_deg"]))
			if cam_cfg.has("pitch_deg"):
				_pitch = clamp(deg_to_rad(float(cam_cfg["pitch_deg"])), deg_to_rad(-85.0), deg_to_rad(85.0))

	# Optional fog tuning
	if data.has("fog") and typeof(data["fog"]) == TYPE_DICTIONARY and world_env and world_env.environment:
		var fog_cfg: Dictionary = data["fog"]
		var env := world_env.environment
		env.fog_enabled = bool(fog_cfg.get("enabled", true))
		env.fog_density = float(fog_cfg.get("density", env.fog_density))
		if fog_cfg.has("color"):
			env.fog_light_color = Color.html(str(fog_cfg["color"]))

	# Optional sun tuning
	if data.has("sun_energy") and sun:
		sun.light_energy = float(data["sun_energy"])

	# Optional GLB / GLTF / OBJ models
	var models: Array = data.get("models", [])
	for item in models:
		if typeof(item) == TYPE_DICTIONARY:
			_spawn_model_entry(item)

	# Optional primitive props
	var props: Array = data.get("props", [])
	for item in props:
		if typeof(item) == TYPE_DICTIONARY:
			_spawn_primitive(item)

	print("[VibeGodot] Loaded ", models.size(), " models and ", props.size(), " props.")

func _spawn_model_entry(cfg: Dictionary) -> void:
	var model_path := str(cfg.get("path", ""))
	if model_path.is_empty():
		return
	var ext := model_path.get_extension().to_lower()
	var node: Node3D = null
	if ext == "obj":
		node = load_obj_with_collision(model_path, str(cfg.get("color", "#7CE0C3")))
	else:
		node = load_glb_with_collision(model_path)
	if node == null:
		return

	node.name = str(cfg.get("name", model_path.get_file().get_basename()))
	node.position = _vec3_from_array(cfg.get("position", [0, 0, 0]), Vector3.ZERO)
	node.rotation_degrees = _vec3_from_array(cfg.get("rotation_deg", [0, 0, 0]), Vector3.ZERO)
	node.scale = _vec3_from_array(cfg.get("scale", [1, 1, 1]), Vector3.ONE)
	level_root.add_child(node)

	if bool(cfg.get("auto_ground", false)):
		var target_y := float(cfg.get("ground_y", 0.0))
		var aabb := _compute_local_aabb(node)
		if aabb.size.length_squared() > 0.0:
			var bottom_y := aabb.position.y * node.scale.y + node.position.y
			node.position.y += target_y - bottom_y

	var spin := float(cfg.get("spin_speed", 0.0))
	if absf(spin) > 0.0001:
		_spinners.append({"node": node, "speed": spin})

func load_glb_with_collision(path: String) -> Node3D:
	if not FileAccess.file_exists(path):
		push_warning("[VibeGodot] GLB file not found: " + path)
		return null

	var doc := GLTFDocument.new()
	var state := GLTFState.new()
	var bytes := FileAccess.get_file_as_bytes(path)
	var err := doc.append_from_buffer(bytes, path.get_base_dir(), state)
	if err != OK:
		push_error("[VibeGodot] GLTFDocument parse failed (" + str(err) + ") for " + path)
		return null

	var scene_node := doc.generate_scene(state) as Node3D
	if scene_node == null:
		push_error("[VibeGodot] GLTFDocument generated null scene for " + path)
		return null

	_attach_auto_collision(scene_node)
	return scene_node

func load_obj_with_collision(path: String, color_hex: String = "#7CE0C3") -> Node3D:
	if not FileAccess.file_exists(path):
		push_warning("[VibeGodot] OBJ file not found: " + path)
		return null

	var text := FileAccess.get_file_as_string(path)
	var raw_verts := PackedVector3Array()
	var tris := PackedVector3Array()

	for raw_line in text.split("\n"):
		var line := raw_line.strip_edges()
		if line.is_empty() or line.begins_with("#"):
			continue
		var parts := line.split(" ", false)
		if parts.size() < 4:
			continue
		if parts[0] == "v":
			raw_verts.append(Vector3(parts[1].to_float(), parts[2].to_float(), parts[3].to_float()))
		elif parts[0] == "f":
			var face := PackedInt32Array()
			for i in range(1, parts.size()):
				var tok := parts[i].split("/")[0]
				var idx := tok.to_int()
				if idx < 0:
					idx = raw_verts.size() + idx
				else:
					idx -= 1
				if idx >= 0 and idx < raw_verts.size():
					face.append(idx)
			for k in range(1, face.size() - 1):
				tris.append(raw_verts[face[0]])
				tris.append(raw_verts[face[k]])
				tris.append(raw_verts[face[k + 1]])

	if tris.is_empty():
		push_error("[VibeGodot] OBJ has no triangles: " + path)
		return null

	var st := SurfaceTool.new()
	st.begin(Mesh.PRIMITIVE_TRIANGLES)
	for v in tris:
		st.add_vertex(v)
	st.generate_normals()
	var mesh := st.commit()

	var mat := StandardMaterial3D.new()
	mat.albedo_color = Color.html(color_hex)
	mat.roughness = 0.55

	var mesh_inst := MeshInstance3D.new()
	mesh_inst.mesh = mesh
	mesh_inst.material_override = mat
	mesh_inst.create_trimesh_collision()

	var wrapper := Node3D.new()
	wrapper.add_child(mesh_inst)
	return wrapper

func _compute_local_aabb(node: Node) -> AABB:
	var has_any := false
	var combined := AABB()
	if node is MeshInstance3D:
		var mi := node as MeshInstance3D
		if mi.mesh != null:
			combined = mi.get_aabb()
			has_any = true
	for child in node.get_children():
		var sub := _compute_local_aabb(child)
		if sub.size.length_squared() > 0.0:
			if not has_any:
				combined = sub
				has_any = true
			else:
				combined = combined.merge(sub)
	return combined

func _attach_auto_collision(node: Node) -> void:
	if node is MeshInstance3D:
		var mesh_inst := node as MeshInstance3D
		if mesh_inst.mesh != null:
			mesh_inst.create_trimesh_collision()
	for child in node.get_children():
		_attach_auto_collision(child)

func _spawn_primitive(cfg: Dictionary) -> void:
	var shape_type := str(cfg.get("type", "box")).to_lower()
	var size := _vec3_from_array(cfg.get("size", [1, 1, 1]), Vector3.ONE)
	var pos := _vec3_from_array(cfg.get("position", [0, 0.5, 0]), Vector3.ZERO)
	var color_hex := str(cfg.get("color", "#57A5FF"))

	var body := StaticBody3D.new()
	body.name = str(cfg.get("name", shape_type))
	body.position = pos

	var mat := StandardMaterial3D.new()
	mat.albedo_color = Color.html(color_hex)
	mat.roughness = float(cfg.get("roughness", 0.55))
	mat.metallic = float(cfg.get("metallic", 0.1))

	var mesh_inst := MeshInstance3D.new()
	var col := CollisionShape3D.new()

	match shape_type:
		"sphere":
			var mesh := SphereMesh.new()
			mesh.radius = size.x * 0.5
			mesh.height = size.x
			mesh.material = mat
			mesh_inst.mesh = mesh
			var sphere_shape := SphereShape3D.new()
			sphere_shape.radius = size.x * 0.5
			col.shape = sphere_shape
		"cylinder":
			var mesh := CylinderMesh.new()
			mesh.top_radius = size.x * 0.5
			mesh.bottom_radius = size.x * 0.5
			mesh.height = size.y
			mesh.material = mat
			mesh_inst.mesh = mesh
			var cyl_shape := CylinderShape3D.new()
			cyl_shape.radius = size.x * 0.5
			cyl_shape.height = size.y
			col.shape = cyl_shape
		_:
			var mesh := BoxMesh.new()
			mesh.size = size
			mesh.material = mat
			mesh_inst.mesh = mesh
			var box_shape := BoxShape3D.new()
			box_shape.size = size
			col.shape = box_shape

	body.add_child(mesh_inst)
	body.add_child(col)
	level_root.add_child(body)

	var spin := float(cfg.get("spin_speed", 0.0))
	if absf(spin) > 0.0001:
		_spinners.append({"node": body, "speed": spin})

func _unhandled_input(event: InputEvent) -> void:
	if cam == null:
		return

	if event is InputEventScreenTouch:
		var touch := event as InputEventScreenTouch
		if touch.pressed:
			_touches[touch.index] = touch.position
		else:
			_touches.erase(touch.index)
			_prev_pinch_dist = 0.0
	elif event is InputEventScreenDrag:
		var drag := event as InputEventScreenDrag
		_touches[drag.index] = drag.position
		if _touches.size() == 1 and _touches.has(drag.index):
			_yaw -= drag.relative.x * look_sensitivity
			_pitch = clamp(_pitch - drag.relative.y * look_sensitivity, deg_to_rad(-85.0), deg_to_rad(85.0))
			_apply_camera_rotation()
		elif _touches.size() == 2:
			var keys := _touches.keys()
			var p0: Vector2 = _touches[keys[0]]
			var p1: Vector2 = _touches[keys[1]]
			var dist := p0.distance_to(p1)
			if _prev_pinch_dist > 0.0:
				var delta := dist - _prev_pinch_dist
				var forward := -cam.global_transform.basis.z
				cam.global_position += forward * delta * pinch_speed
			_prev_pinch_dist = dist

func _process(delta: float) -> void:
	for entry in _spinners:
		var n: Node3D = entry["node"]
		if is_instance_valid(n):
			n.rotate_y(float(entry["speed"]) * delta)

	if cam == null:
		return
	var dir := Vector3.ZERO
	if Input.is_physical_key_pressed(KEY_W):
		dir -= cam.global_transform.basis.z
	if Input.is_physical_key_pressed(KEY_S):
		dir += cam.global_transform.basis.z
	if Input.is_physical_key_pressed(KEY_A):
		dir -= cam.global_transform.basis.x
	if Input.is_physical_key_pressed(KEY_D):
		dir += cam.global_transform.basis.x
	if dir.length_squared() > 0.0:
		cam.global_position += dir.normalized() * move_speed * delta

func _apply_camera_rotation() -> void:
	if cam:
		cam.rotation = Vector3(_pitch, _yaw, 0.0)

func _vec3_from_array(value: Variant, fallback: Vector3) -> Vector3:
	if typeof(value) == TYPE_ARRAY and (value as Array).size() >= 3:
		var arr := value as Array
		return Vector3(float(arr[0]), float(arr[1]), float(arr[2]))
	return fallback
