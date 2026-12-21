package com.stgd.voice.server.component;

import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;

/**
 * WebSocket 客户端会话状态：昵称、当前所在房间、首次登录时间戳。
 * 仅负责状态存取；加入/离开房间时的成员变更、通知与日志由 ConnectManager 统一协调。
 */
@Component
public class WsSessionManager {

	// wsId -> 昵称（用户在前端自定义设置）
	private final ConcurrentHashMap<String, String> wsUserMap = new ConcurrentHashMap<>();
	// wsId -> 当前房间ID（用于离开时清理）
	private final ConcurrentHashMap<String, Integer> wsRoomMap = new ConcurrentHashMap<>();
	// wsId -> 首次登录时间戳（毫秒），用于展示在线时长
	private final ConcurrentHashMap<String, Long> wsFirstSeenMap = new ConcurrentHashMap<>();

	/** 首次连接时记录时间戳，已存在则保留原值 */
	public void markFirstSeenIfAbsent(String wsId) {
		if (wsId == null) return;
		if (!wsFirstSeenMap.containsKey(wsId)) {
			wsFirstSeenMap.put(wsId, System.currentTimeMillis());
		}
	}

	public Long getFirstSeen(String wsId) {
		return wsId == null ? null : wsFirstSeenMap.get(wsId);
	}

	public void removeFirstSeen(String wsId) {
		if (wsId == null) return;
		wsFirstSeenMap.remove(wsId);
	}

	/**
	 * 设置昵称（去除首尾空白）。
	 * @return 实际生效的昵称；wsId 为空或昵称为空时返回 null
	 */
	public String registerUserName(String wsId, String userName) {
		if (wsId == null || userName == null || userName.trim().isEmpty()) {
			return null;
		}
		String actualName = userName.trim();
		wsUserMap.put(wsId, actualName);
		return actualName;
	}

	public String getUserName(String wsId) {
		return wsId == null ? null : wsUserMap.get(wsId);
	}

	public boolean hasUser(String wsId) {
		return wsId != null && wsUserMap.containsKey(wsId);
	}

	public String removeUserName(String wsId) {
		return wsId == null ? null : wsUserMap.remove(wsId);
	}

	public Integer getRoomId(String wsId) {
		return wsId == null ? null : wsRoomMap.get(wsId);
	}

	public void bindRoom(String wsId, Integer roomId) {
		if (wsId == null || roomId == null) return;
		wsRoomMap.put(wsId, roomId);
	}

	public Integer removeRoomId(String wsId) {
		return wsId == null ? null : wsRoomMap.remove(wsId);
	}

	/** 仅当会话当前绑定的是指定房间时才清除，避免误清已切到其它房间的绑定 */
	public void clearRoomIfMatch(String wsId, Integer roomId) {
		if (wsId == null || roomId == null) return;
		Integer rId = wsRoomMap.get(wsId);
		if (rId != null && rId.equals(roomId)) {
			wsRoomMap.remove(wsId);
		}
	}
}
