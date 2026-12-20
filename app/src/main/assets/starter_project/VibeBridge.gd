extends Node

## VibeBridge — live loopback runtime bridge (127.0.0.1:8766)
## Allows VibeGodot MCP to inspect & tweak the running Godot scene tree without restarting.
## Protocol: newline-delimited JSON request -> single JSON line response.

const LISTEN_HOST := "127.0.0.1"
const LISTEN_PORT := 8766
const MAX_TREE_DEPTH := 6
const BRIDGE_VERSION := 2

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
