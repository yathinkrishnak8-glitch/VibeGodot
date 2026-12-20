extends RefCounted

## PhysicsRig — centralized live physics config loader/applier for VibeGodot.
## Reads/writes res://data/physics_presets.json and updates ProjectSettings / Engine live.

const PRESET_PATH := "res://data/physics_presets.json"

static func defaults() -> Dictionary:
	return {
		"version": 1,
		"world": {
			"gravity": 9.8,
			"time_scale": 1.0,
			"bounce": 0.15,
			"friction": 0.85,
		},
		"character": {
			"move_speed": 6.5,
			"sprint_multiplier": 1.65,
			"jump_velocity": 6.2,
			"acceleration": 18.0,
			"air_control": 0.45,
			"max_slope_deg": 48.0,
			"height": 1.75,
			"radius": 0.35,
		},
		"vehicle": {
			"mass": 1200.0,
			"engine_force": 18.0,
			"max_speed": 26.0,
			"brake_force": 22.0,
			"max_steer_deg": 32.0,
			"turn_speed": 2.6,
			"suspension_stiffness": 34.0,
			"suspension_damping": 4.8,
			"suspension_rest": 0.55,
			"tire_grip": 6.5,
			"center_of_mass_y": -0.25,
			"crash_impulse": 1.35,
		},
		"custom_sliders": [],
	}

static func load_config() -> Dictionary:
	var cfg: Dictionary = defaults()
	if not FileAccess.file_exists(PRESET_PATH):
		return cfg
	var f := FileAccess.open(PRESET_PATH, FileAccess.READ)
	if f == null:
		return cfg
	var txt: String = f.get_as_text()
	f.close()
	var parsed = JSON.parse_string(txt)
	if typeof(parsed) == TYPE_DICTIONARY:
		_deep_merge(cfg, parsed)
	return cfg

static func apply_world(cfg: Dictionary) -> void:
	var world: Dictionary = cfg.get("world", {})
	var g: float = float(world.get("gravity", 9.8))
	var ts: float = clampf(float(world.get("time_scale", 1.0)), 0.05, 3.0)
	Engine.time_scale = ts
	# Update default 3D gravity vector in the physics server
	var ml := Engine.get_main_loop()
	if ml is SceneTree:
		var tree := ml as SceneTree
		if tree.root != null and tree.root.get_world_3d() != null:
			var space_rid: RID = tree.root.get_world_3d().space
			if space_rid.is_valid():
				PhysicsServer3D.area_set_param(space_rid, PhysicsServer3D.AREA_PARAM_GRAVITY, g)
				PhysicsServer3D.area_set_param(space_rid, PhysicsServer3D.AREA_PARAM_GRAVITY_VECTOR, Vector3.DOWN)

static func apply_patch(cfg: Dictionary, patch: Dictionary) -> Dictionary:
	_deep_merge(cfg, patch)
	apply_world(cfg)
	return cfg

static func _deep_merge(target: Dictionary, patch: Dictionary) -> void:
	for k in patch.keys():
		var v = patch[k]
		if typeof(v) == TYPE_DICTIONARY and target.has(k) and typeof(target[k]) == TYPE_DICTIONARY:
			_deep_merge(target[k], v)
		else:
			target[k] = v
