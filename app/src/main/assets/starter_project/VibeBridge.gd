extends Node

## VibeBridge — live loopback runtime bridge (127.0.0.1:8766)
## Allows VibeGodot MCP to inspect & tweak the running Godot scene tree without restarting.
## Protocol: newline-delimited JSON request -> single JSON line response.

const LISTEN_HOST := "127.0.0.1"
const LISTEN_PORT := 8766
const MAX_TREE_DEPTH := 6
const BRIDGE_VERSION := 3

var _server: TCPServer = null
var _clients: Array[StreamPeerTCP] = []
var _buffers: Dictionary = {}

func _ready() -> void:
	process_mode = Node.PROCESS_MODE_ALWAYS
	_server = TCPServer.new()
	var err := _server.listen(LISTEN_PORT, LISTEN_HOST)
	if err == OK:
		print("[VibeBridge] Listening on ", LISTEN_HOST, ":", LISTEN_PORT)
	else:
		push_warning("[VibeBridge] Failed to bind port " + str(LISTEN_PORT) + " err=" + str(err))
		_server = null

func _exit_tree() -> void:
	for client in _clients:
		if client != null:
			client.disconnect_from_host()
	_clients.clear()
	_buffers.clear()
	if _server != null:
		_server.stop()
		_server = null

func _process(_delta: float) -> void:
	if _server == null:
		return
	while _server.is_connection_available():
		var peer := _server.take_connection()
		if peer != null:
			peer.set_no_delay(true)
			_clients.append(peer)
			_buffers[peer.get_instance_id()] = ""

	var dead: Array[StreamPeerTCP] = []
	for client in _clients:
		client.poll()
		var status := client.get_status()
		if status == StreamPeerTCP.STATUS_ERROR or status == StreamPeerTCP.STATUS_NONE:
			dead.append(client)
			continue
		if status != StreamPeerTCP.STATUS_CONNECTED:
			continue
		var avail := client.get_available_bytes()
		if avail > 0:
			var chunk := client.get_utf8_string(avail)
			var key := client.get_instance_id()
			var buf := str(_buffers.get(key, "")) + chunk
			while buf.find("\n") != -1:
				var idx := buf.find("\n")
				var line := buf.substr(0, idx).strip_edges()
				buf = buf.substr(idx + 1)
				if not line.is_empty():
					var reply := _handle_command(line)
					client.put_data((JSON.stringify(reply) + "\n").to_utf8_buffer())
			_buffers[key] = buf

	for d in dead:
		_buffers.erase(d.get_instance_id())
		_clients.erase(d)

func _handle_command(raw: String) -> Dictionary:
	var parser := JSON.new()
	if parser.parse(raw) != OK or typeof(parser.data) != TYPE_DICTIONARY:
		return {"ok": false, "error": "Invalid JSON"}

	var req: Dictionary = parser.data
	var cmd := str(req.get("cmd", ""))
	var root := get_tree().current_scene

	match cmd:
		"scene_tree":
			if root == null:
				return {"ok": false, "error": "No current scene"}
			return {"ok": true, "scene": str(root.scene_file_path), "tree": _serialize_node(root, 0)}

		"stats":
			var node_count := 0
			if root != null:
				node_count = _count_nodes(root)
			var cam_info = null
			var active_cam := get_viewport().get_camera_3d()
			if active_cam != null:
				cam_info = {
					"position": [snappedf(active_cam.global_position.x, 0.01), snappedf(active_cam.global_position.y, 0.01), snappedf(active_cam.global_position.z, 0.01)],
					"rotation_degrees": [snappedf(active_cam.rotation_degrees.x, 0.05), snappedf(active_cam.rotation_degrees.y, 0.05), snappedf(active_cam.rotation_degrees.z, 0.05)],
					"fov": snappedf(active_cam.fov, 0.1),
				}
			return {
				"ok": true,
				"bridge_version": BRIDGE_VERSION,
				"fps": Engine.get_frames_per_second(),
				"draw_calls": Performance.get_monitor(Performance.RENDER_TOTAL_DRAW_CALLS_IN_FRAME),
				"objects_drawn": Performance.get_monitor(Performance.RENDER_TOTAL_OBJECTS_IN_FRAME),
				"primitives": Performance.get_monitor(Performance.RENDER_TOTAL_PRIMITIVES_IN_FRAME),
				"frame_process_ms": snappedf(Performance.get_monitor(Performance.TIME_PROCESS) * 1000.0, 0.05),
				"frame_physics_ms": snappedf(Performance.get_monitor(Performance.TIME_PHYSICS_PROCESS) * 1000.0, 0.05),
				"static_memory_mb": snappedf(Performance.get_monitor(Performance.MEMORY_STATIC) / (1024.0 * 1024.0), 0.01),
				"video_mem_mb": snappedf(Performance.get_monitor(Performance.RENDER_VIDEO_MEM_USED) / (1024.0 * 1024.0), 0.01),
				"texture_mem_mb": snappedf(Performance.get_monitor(Performance.RENDER_TEXTURE_MEM_USED) / (1024.0 * 1024.0), 0.01),
				"buffer_mem_mb": snappedf(Performance.get_monitor(Performance.RENDER_BUFFER_MEM_USED) / (1024.0 * 1024.0), 0.01),
				"active_scene": "" if root == null else str(root.scene_file_path),
				"node_count": node_count,
				"camera": cam_info,
			}

		"get_node":
			var node := _resolve_node(root, str(req.get("path", "")))
			if node == null:
				return {"ok": false, "error": "Node not found: " + str(req.get("path", ""))}
			var info := {"ok": true, "name": node.name, "type": node.get_class(), "path": str(root.get_path_to(node))}
			if node is Node3D:
				var n3 := node as Node3D
				info["position"] = [n3.position.x, n3.position.y, n3.position.z]
				info["rotation_degrees"] = [n3.rotation_degrees.x, n3.rotation_degrees.y, n3.rotation_degrees.z]
				info["scale"] = [n3.scale.x, n3.scale.y, n3.scale.z]
				info["visible"] = n3.visible
			elif node is CanvasItem:
				var ci := node as CanvasItem
				info["visible"] = ci.visible
			var prop := str(req.get("prop", ""))
			if not prop.is_empty():
				info["prop"] = prop
				info["value"] = _to_json_safe(node.get(prop))
			return info

		"set_node":
			var node := _resolve_node(root, str(req.get("path", "")))
			if node == null:
				return {"ok": false, "error": "Node not found: " + str(req.get("path", ""))}
			var prop := str(req.get("prop", ""))
			if prop.is_empty():
				return {"ok": false, "error": "Missing property name"}
			var raw_val = req.get("value")
			var converted = _convert_value_for_prop(node, prop, raw_val)
			node.set(prop, converted)
			return {"ok": true, "path": str(root.get_path_to(node)), "prop": prop, "value": _to_json_safe(node.get(prop))}

		"move_camera":
			var cam := get_viewport().get_camera_3d()
			if cam == null:
				return {"ok": false, "error": "No active Camera3D"}
			if req.has("position") and typeof(req["position"]) == TYPE_ARRAY:
				var p: Array = req["position"]
				if p.size() >= 3:
					cam.global_position = Vector3(float(p[0]), float(p[1]), float(p[2]))
			if req.has("look_at") and typeof(req["look_at"]) == TYPE_ARRAY:
				var t: Array = req["look_at"]
				if t.size() >= 3:
					cam.look_at(Vector3(float(t[0]), float(t[1]), float(t[2])), Vector3.UP)
			elif req.has("rotation_deg") and typeof(req["rotation_deg"]) == TYPE_ARRAY:
				var r: Array = req["rotation_deg"]
				if r.size() >= 3:
					cam.rotation_degrees = Vector3(float(r[0]), float(r[1]), float(r[2]))
			# Sync MapLoader fly-cam yaw/pitch if present
			if root != null and root.has_method("_apply_camera_rotation"):
				root.set("_pitch", cam.rotation.x)
				root.set("_yaw", cam.rotation.y)
			return {
				"ok": true,
				"position": [cam.global_position.x, cam.global_position.y, cam.global_position.z],
				"rotation_degrees": [cam.rotation_degrees.x, cam.rotation_degrees.y, cam.rotation_degrees.z],
			}

		"get_physics":
			if root != null and root.has_method("get_physics_state"):
				var st: Dictionary = root.call("get_physics_state")
				st["ok"] = true
				return st
			return {
				"ok": true,
				"world": {
					"gravity": ProjectSettings.get_setting("physics/3d/default_gravity", 9.8),
					"time_scale": Engine.time_scale,
				},
			}

		"set_physics":
			var patch: Dictionary = req.get("params", {}) if typeof(req.get("params")) == TYPE_DICTIONARY else req
			if patch.has("time_scale"):
				Engine.time_scale = clampf(float(patch["time_scale"]), 0.05, 3.0)
			if root != null and root.has_method("apply_physics_patch"):
				var updated: Dictionary = root.call("apply_physics_patch", patch)
				var res: Dictionary = updated.duplicate(true)
				res["ok"] = true
				return res
			var w: Dictionary = patch.get("world", patch)
			if w.has("gravity"):
				var space_rid: RID = get_viewport().find_world_3d().space
				if space_rid.is_valid():
					PhysicsServer3D.area_set_param(space_rid, PhysicsServer3D.AREA_PARAM_GRAVITY, float(w["gravity"]))
			if w.has("time_scale"):
				Engine.time_scale = clampf(float(w["time_scale"]), 0.05, 3.0)
			return {"ok": true, "time_scale": Engine.time_scale}

		"reset_sandbox":
			if root != null and root.has_method("reset_arena"):
				root.call("reset_arena")
				return {"ok": true, "reset": true}
			return {"ok": false, "error": "Active scene is not a Sandbox arena"}

		"get_skeleton":
			var target_path := str(req.get("path", ""))
			var skel: Skeleton3D = _find_skeleton(root, target_path)
			var anim: AnimationPlayer = _find_anim_player(root, target_path)
			var bones: Array = []
			if skel != null:
				for i in range(skel.get_bone_count()):
					var p: Vector3 = skel.get_bone_pose_position(i)
					var r: Quaternion = skel.get_bone_pose_rotation(i)
					var e: Vector3 = r.get_euler()
					bones.append({
						"index": i,
						"name": skel.get_bone_name(i),
						"parent": skel.get_bone_parent(i),
						"pos": [snappedf(p.x, 0.001), snappedf(p.y, 0.001), snappedf(p.z, 0.001)],
						"rot_deg": [snappedf(rad_to_deg(e.x), 0.1), snappedf(rad_to_deg(e.y), 0.1), snappedf(rad_to_deg(e.z), 0.1)],
					})
			var anims: Array = []
			if anim != null:
				for a_name in anim.get_animation_list():
					anims.append(str(a_name))
			return {
				"ok": skel != null or anim != null,
				"skeleton_path": "" if skel == null else str(root.get_path_to(skel)),
				"bone_count": bones.size(),
				"bones": bones,
				"animation_player": "" if anim == null else str(root.get_path_to(anim)),
				"animations": anims,
				"current_animation": "" if anim == null else str(anim.current_animation),
			}

		"set_bone":
			var skel_b: Skeleton3D = _find_skeleton(root, str(req.get("path", "")))
			if skel_b == null:
				return {"ok": false, "error": "Skeleton3D not found"}
			var b_name := str(req.get("bone", ""))
			var b_idx: int = skel_b.find_bone(b_name) if not b_name.is_empty() else int(req.get("bone_index", -1))
			if b_idx < 0 or b_idx >= skel_b.get_bone_count():
				return {"ok": false, "error": "Bone not found: " + b_name}
			if req.has("position") and typeof(req["position"]) == TYPE_ARRAY:
				var bp: Array = req["position"]
				if bp.size() >= 3:
					skel_b.set_bone_pose_position(b_idx, Vector3(float(bp[0]), float(bp[1]), float(bp[2])))
			if req.has("rotation_deg") and typeof(req["rotation_deg"]) == TYPE_ARRAY:
				var br: Array = req["rotation_deg"]
				if br.size() >= 3:
					var q: Quaternion = Quaternion.from_euler(Vector3(deg_to_rad(float(br[0])), deg_to_rad(float(br[1])), deg_to_rad(float(br[2]))))
					skel_b.set_bone_pose_rotation(b_idx, q)
			if req.has("scale") and typeof(req["scale"]) == TYPE_ARRAY:
				var bs: Array = req["scale"]
				if bs.size() >= 3:
					skel_b.set_bone_pose_scale(b_idx, Vector3(float(bs[0]), float(bs[1]), float(bs[2])))
			return {"ok": true, "bone": skel_b.get_bone_name(b_idx), "bone_index": b_idx}

		"play_anim":
			var ap: AnimationPlayer = _find_anim_player(root, str(req.get("path", "")))
			if ap == null:
				return {"ok": false, "error": "AnimationPlayer not found"}
			var anim_name := str(req.get("animation", ""))
			var action := str(req.get("action", "play")).to_lower()
			if req.has("speed"):
				ap.speed_scale = float(req["speed"])
			if action == "stop":
				ap.stop()
			elif action == "pause":
				ap.pause()
			elif not anim_name.is_empty():
				if not ap.has_animation(anim_name):
					return {"ok": false, "error": "Animation not found: " + anim_name}
				ap.play(anim_name)
			if req.has("seek"):
				ap.seek(float(req["seek"]), true)
			return {"ok": true, "current_animation": str(ap.current_animation), "speed": ap.speed_scale, "playing": ap.is_playing()}

		"eval":
			var expr_text := str(req.get("code", ""))
			if expr_text.is_empty():
				return {"ok": false, "error": "Missing code"}
			var expr := Expression.new()
			var parse_err := expr.parse(expr_text, PackedStringArray(["root", "tree", "cam"]))
			if parse_err != OK:
				return {"ok": false, "error": expr.get_error_text()}
			var cam_ref := get_viewport().get_camera_3d()
			var result = expr.execute([root, get_tree(), cam_ref], self)
			if expr.has_execute_failed():
				return {"ok": false, "error": expr.get_error_text()}
			return {"ok": true, "result": _to_json_safe(result)}

		_:
			return {"ok": false, "error": "Unknown command: " + cmd}

func _resolve_node(root: Node, node_path: String) -> Node:
	if root == null:
		return null
	if node_path.is_empty() or node_path == "." or node_path == root.name:
		return root
	return root.get_node_or_null(NodePath(node_path))

func _serialize_node(node: Node, depth: int) -> Dictionary:
	var out := {"name": node.name, "type": node.get_class()}
	if node is Node3D:
		var n3 := node as Node3D
		out["pos"] = [snappedf(n3.position.x, 0.01), snappedf(n3.position.y, 0.01), snappedf(n3.position.z, 0.01)]
	if depth < MAX_TREE_DEPTH and node.get_child_count() > 0:
		var kids: Array = []
		for child in node.get_children():
			kids.append(_serialize_node(child, depth + 1))
		out["children"] = kids
	return out

func _find_skeleton(root: Node, path_hint: String) -> Skeleton3D:
	if root == null:
		return null
	if not path_hint.is_empty():
		var candidate := _resolve_node(root, path_hint)
		if candidate is Skeleton3D:
			return candidate as Skeleton3D
		if candidate != null:
			var nested := _find_first_of_type(candidate, "Skeleton3D")
			if nested is Skeleton3D:
				return nested as Skeleton3D
	var any_skel := _find_first_of_type(root, "Skeleton3D")
	return any_skel as Skeleton3D if any_skel is Skeleton3D else null

func _find_anim_player(root: Node, path_hint: String) -> AnimationPlayer:
	if root == null:
		return null
	if not path_hint.is_empty():
		var candidate := _resolve_node(root, path_hint)
		if candidate is AnimationPlayer:
			return candidate as AnimationPlayer
		if candidate != null:
			var nested := _find_first_of_type(candidate, "AnimationPlayer")
			if nested is AnimationPlayer:
				return nested as AnimationPlayer
	var any_ap := _find_first_of_type(root, "AnimationPlayer")
	return any_ap as AnimationPlayer if any_ap is AnimationPlayer else null

func _find_first_of_type(node: Node, type_name: String) -> Node:
	if node.get_class() == type_name:
		return node
	for child in node.get_children():
		var found := _find_first_of_type(child, type_name)
		if found != null:
			return found
	return null

func _count_nodes(node: Node) -> int:
	var total := 1
	for child in node.get_children():
		total += _count_nodes(child)
	return total

func _convert_value_for_prop(node: Node, prop: String, val):
	var current = node.get(prop)
	if current is Vector3 and typeof(val) == TYPE_ARRAY and val.size() >= 3:
		return Vector3(float(val[0]), float(val[1]), float(val[2]))
	if current is Vector2 and typeof(val) == TYPE_ARRAY and val.size() >= 2:
		return Vector2(float(val[0]), float(val[1]))
	if current is Color:
		if typeof(val) == TYPE_STRING:
			return Color.html(str(val))
		if typeof(val) == TYPE_ARRAY and val.size() >= 3:
			var a := float(val[3]) if val.size() >= 4 else 1.0
			return Color(float(val[0]), float(val[1]), float(val[2]), a)
	return val

func _to_json_safe(val):
	if val is Vector3:
		return [val.x, val.y, val.z]
	if val is Vector2:
		return [val.x, val.y]
	if val is Color:
		return val.to_html()
	if typeof(val) in [TYPE_NIL, TYPE_BOOL, TYPE_INT, TYPE_FLOAT, TYPE_STRING, TYPE_ARRAY, TYPE_DICTIONARY]:
		return val
	return str(val)
